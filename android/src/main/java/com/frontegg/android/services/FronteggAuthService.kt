package com.frontegg.android.services

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.lifecycle.MutableLiveData
import androidx.annotation.VisibleForTesting
import androidx.credentials.PublicKeyCredential
import com.frontegg.android.AuthenticationActivity
import com.frontegg.android.EmbeddedAuthActivity
import com.frontegg.android.FronteggAuth
import com.frontegg.android.dpop.DPoPProvider
import com.frontegg.android.exceptions.CanceledByUserException
import com.frontegg.android.exceptions.FailedToAuthenticateException
import com.frontegg.android.exceptions.GoogleSignInNotConfiguredException
import com.frontegg.android.exceptions.MfaRequiredException
import com.frontegg.android.exceptions.RefreshTokenRetryLaterException
import com.frontegg.android.exceptions.WebAuthnAlreadyRegisteredInLocalDeviceException
import com.frontegg.android.exceptions.isWebAuthnRegisteredBeforeException
import com.frontegg.android.models.Entitlement
import com.frontegg.android.models.EntitledToOptions
import com.frontegg.android.models.User
import com.frontegg.android.regions.RegionConfig
import com.frontegg.android.utils.AppIdHeaderHelper
import com.frontegg.android.utils.Constants
import com.frontegg.android.utils.NetworkGate
import com.frontegg.android.utils.CredentialKeys
import com.frontegg.android.utils.JWTHelper
import com.frontegg.android.utils.RequestQueue
import com.frontegg.android.utils.RequestPriority
import com.frontegg.android.utils.SessionTracker
import com.frontegg.android.utils.calculateTimerOffset
import com.frontegg.android.utils.generateErrorPage
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration

@OptIn(DelicateCoroutinesApi::class)
@SuppressLint("CheckResult")
class FronteggAuthService(
    val credentialManager: CredentialManager,
    appLifecycle: FronteggAppLifecycle,
    val refreshTokenTimer: FronteggRefreshTokenTimer,
    private val enableOfflineMode: Boolean = false,
    private val networkMonitoringIntervalSeconds: Int = 10,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val disableAutoRefresh: Boolean = false
) : FronteggAuth {
    internal enum class RefreshInvocationSource {
        MANUAL_USER,
        INTERNAL_AUTO,
    }
    // use a dedicated scope instead of GlobalScope
    private val bgScope = CoroutineScope(ioDispatcher + SupervisorJob())
    
    // Network quality gate for refresh token operations
    private val networkGate = NetworkGate
    
    // Request queue for poor network conditions
    private val requestQueue = RequestQueue()
    
    // Reconnecting state
    val isReconnecting = MutableLiveData<Boolean>()
    
    private val maxWaitTimeMs = 60_000L
    private val refreshRetryBaseDelayMs = 10_000L
    private val refreshRetryMaxDelayMs = 300_000L
    private val consecutiveRefreshRetries = AtomicInteger(0)
    @VisibleForTesting
    @Volatile
    internal var refreshRetryNotBeforeMs = 0L
    private val authStateSettleTimeoutMs = 20_000L
    private val authStateSettlePollIntervalMs = 200L
    private val backgroundRefreshWaitTimeoutMs = 10_000L
    private val minimumAccessTokenValiditySeconds = 15L
    @Volatile private var isNetworkMonitoringRunning: Boolean = false
    private val monitoringIntervalMs: Long
        get() = (networkMonitoringIntervalSeconds.coerceAtLeast(1) * 1000L)

    private fun setOfflineMode(value: Boolean) {
        if (!enableOfflineMode) {
            FronteggState.isOfflineMode.value = false
            return
        }
        FronteggState.isOfflineMode.value = value
    }


    companion object {
        private val TAG = FronteggAuth::class.java.simpleName
        private const val FAILED_EXCHANGE_RELOGIN_WINDOW_MS = 30_000L
    }

    override val accessToken = FronteggState.accessToken
    override val refreshToken = FronteggState.refreshToken
    override val user = FronteggState.user
    override val isAuthenticated = FronteggState.isAuthenticated
    override val isLoading = FronteggState.isLoading
    override val webLoading = FronteggState.webLoading
    override val initializing = FronteggState.initializing
    override val showLoader = FronteggState.showLoader
    override val refreshingToken = FronteggState.refreshingToken
    override val isOfflineMode = FronteggState.isOfflineMode
    override val isStepUpAuthorization = FronteggState.isStepUpAuthorization

    private val api = ApiProvider.getApi(credentialManager)
    private val storage = StorageProvider.getInnerStorage()
    private val sessionTracker = SessionTracker(credentialManager.context)
    override val entitlements: EntitlementsService =
        EntitlementsService(api, storage.entitlementsEnabled)
    override val sessions: SessionsService by lazy { SessionsService(api, ioDispatcher) }

    private val exchangeTokenDedupLock = Any()
    @Volatile private var inFlightExchangeCode: String? = null
    private val recentlyHandledExchangeCodes: LinkedHashSet<String> = LinkedHashSet()
    @Volatile private var lastFailedExchangeReloginAt: Long? = null
    
    init {
        networkGate.setFronteggBaseUrl(api.getServerUrl())
        
        val enableSessionPerTenant = storage.enableSessionPerTenant
        credentialManager.setEnableSessionPerTenant(enableSessionPerTenant)
        sessionTracker.setEnableSessionPerTenant(enableSessionPerTenant)
    }

    private fun cacheLastTenantForUser(user: User?, tenantId: String?) {
        if (user == null || tenantId.isNullOrBlank()) return
        try {
            credentialManager.saveLastTenantIdForUser(user.id, tenantId)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist last tenant for user", e)
        }
    }

    private val multiFactorAuthenticator =
        MultiFactorAuthenticatorProvider.getMultiFactorAuthenticator()
    private val isGoogleSignInRunning = AtomicBoolean(false)
    private val stepUpAuthenticator =
        StepUpAuthenticatorProvider.getStepUpAuthenticator(credentialManager)

    override val isMultiRegion: Boolean
        get() = regions.isNotEmpty()
    override val baseUrl: String
        get() = storage.baseUrl
    override val clientId: String
        get() = storage.clientId
    override val applicationId: String?
        get() = storage.applicationId
    override val regions: List<RegionConfig>
        get() = storage.regions
    override val selectedRegion: RegionConfig?
        get() = storage.selectedRegion
    override val isEmbeddedMode: Boolean
        get() = storage.isEmbeddedMode
    override val useAssetsLinks: Boolean
        get() = storage.useAssetsLinks
    override val useChromeCustomTabs: Boolean
        get() = storage.useChromeCustomTabs
    override val mainActivityClass: Class<*>?
        get() = storage.mainActivityClass
    
    override var webview: WebView? = null
    override val featureFlags: com.frontegg.android.services.FeatureFlags = com.frontegg.android.services.FeatureFlags.getInstance()


    init {
        setOfflineMode(false)
        if (!isMultiRegion || selectedRegion !== null) {
            this.initializeSubscriptions()
        }

        appLifecycle.startApp.addCallback {
            recoverTokensFromStorageIfNeeded()
            refreshTokenWhenNeeded()
        }

        appLifecycle.stopApp.addCallback {
            refreshTokenWhenNeeded()
        }

        refreshTokenTimer.refreshTokenIfNeeded.addCallback {
            refreshTokenIfNeededInternal(source = RefreshInvocationSource.INTERNAL_AUTO)
        }

        // Load feature flags on initialization
        bgScope.launch {
            try {
                featureFlags.loadFlags(this@FronteggAuthService)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load feature flags during initialization", e)
            }
        }
    }


    override fun login(
        activity: Activity,
        loginHint: String?,
        organization: String?,
        callback: ((Exception?) -> Unit)?,
    ) {
        val resolvedOrg = organization?.trim()?.takeIf { it.isNotBlank() }
            ?: storage.tenantResolver?.resolve()?.tenant?.trim()?.takeIf { it.isNotBlank() }
        if (isEmbeddedMode) {
            EmbeddedAuthActivity.authenticate(activity, loginHint, resolvedOrg, callback)
        } else {
            AuthenticationActivity.authenticate(activity, loginHint, resolvedOrg, callback)
        }
    }

    override fun logout(
        callback: () -> Unit,
    ) {
        isLoading.value = true
        refreshTokenTimer.cancelLastTimer()
        resetRefreshRetryBackoff()

        bgScope.launch {
            val logoutRefreshToken = refreshToken.value
            if (isEmbeddedMode && logoutRefreshToken != null) {
                api.logout(logoutRefreshToken)
            }

            isAuthenticated.value = false
            accessToken.value = null
            refreshToken.value = null
            user.value = null
            entitlements.clear()
            credentialManager.clearAllTokens()
            credentialManager.clearOfflineUser()
            credentialManager.setCurrentTenantId(null)
            DPoPProvider.rotateKeyIfEnabled()

            // Clear any `fe_refresh_*` cookies the process-wide CookieManager
            // is holding for this tenant's baseUrl. Two reasons:
            //   1) The embedded login WebView writes them during /oauth/account/social/success.
            //   2) AdminPortalActivity bridges the SDK refresh token into them.
            // Either way, a stale cookie left after logout would silently
            // resurrect the session next time the user opens the admin portal.
            clearRefreshCookiesForBaseUrl(baseUrl)

            withContext(mainDispatcher) {
                isLoading.value = false
                setOfflineMode(false)
                callback()
            }

        }
    }

    /**
     * Removes every cookie in the process-wide [CookieManager] whose name
     * starts with `fe_refresh` and whose URL matches [baseUrl]'s host.
     *
     * Implementation note: Android's [CookieManager] doesn't expose a "list
     * cookies for URL" API like iOS's `WKHTTPCookieStore`, so we can't
     * iterate-and-delete. Instead we read the cookie header for the URL,
     * parse it for `fe_refresh_*` entries, and expire each one by setting it
     * with `Max-Age=0` scoped to the same URL.
     */
    @VisibleForTesting
    internal fun clearRefreshCookiesForBaseUrl(baseUrl: String) {
        val cookieManager = CookieManager.getInstance()
        val cookieHeader = cookieManager.getCookie(baseUrl) ?: return
        if (cookieHeader.isEmpty()) return

        val refreshNames = cookieHeader.split(';')
            .map { it.trim() }
            .mapNotNull { entry ->
                val eq = entry.indexOf('=')
                if (eq <= 0) null else entry.substring(0, eq)
            }
            .filter { it.startsWith("fe_refresh") }
            .distinct()

        if (refreshNames.isEmpty()) return

        for (name in refreshNames) {
            // Setting `Max-Age=0` expires the cookie immediately. Path=/
            // matches what AdminPortalActivity.buildRefreshCookieValue sets,
            // and what the auth server typically sets via Set-Cookie.
            cookieManager.setCookie(baseUrl, "$name=; Path=/; Max-Age=0")
        }
        cookieManager.flush()
        Log.i(TAG, "Cleared ${refreshNames.size} refresh cookie(s) on logout: $refreshNames")
    }


    override fun directLoginAction(
        activity: Activity,
        type: String,
        data: String,
        additionalQueryParams: Map<String, String>,
        callback: ((Exception?) -> Unit)?
    ) {
        if (isEmbeddedMode) {
            EmbeddedAuthActivity.directLoginAction(activity, type, data, additionalQueryParams, callback)
        } else {
            Log.w(TAG, "Direct login action is not supported in non-embedded mode")
        }
    }


    override fun switchTenant(
        tenantId: String,
        callback: (Boolean) -> Unit,
    ) {
        
        bgScope.launch {
            val handler = Handler(Looper.getMainLooper())

            isLoading.value = true
            
            val enableSessionPerTenant = storage.enableSessionPerTenant
            val currentUser = user.value
            if (enableSessionPerTenant && currentUser != null) {
                val currentTenantId = currentUser.activeTenant.tenantId
                if (currentTenantId != tenantId) {
                    val currentAccessToken = accessToken.value
                    val currentRefreshToken = refreshToken.value
                    if (currentAccessToken != null && currentRefreshToken != null) {
                        credentialManager.save(CredentialKeys.ACCESS_TOKEN, currentAccessToken, currentTenantId)
                        credentialManager.save(CredentialKeys.REFRESH_TOKEN, currentRefreshToken, currentTenantId)
                    }
                }
            }
            
            try {
                api.switchTenant(tenantId)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send switch tenant request", e)
                handler.post {
                    isLoading.value = false
                    callback(false)
                }
                return@launch
            }

            if (enableSessionPerTenant) {
                credentialManager.setCurrentTenantId(tenantId)

                // IMPORTANT: do NOT restore the destination tenant's *stored* refresh
                // token here. Frontegg refresh tokens are single-use / rotating, and
                // `api.switchTenant(tenantId)` above re-scopes the CURRENT live session
                // to `tenantId`. The live refresh token already in refreshToken.value is
                // therefore the only valid token to refresh — refreshing it yields the
                // new tenant's tokens.
                //
                // A per-tenant *stored* refresh token was already consumed (and
                // invalidated by rotation) the first time we switched away from that
                // tenant, so restoring it here made the 2nd+ switch back refresh a dead
                // token → 401 "Refresh token is not valid"
                // (refreshTokensAfterTenantSwitch → api.refreshToken). Keeping the live
                // token avoids that; refreshTokensAfterTenantSwitch persists the freshly
                // rotated result under `tenantId`.
            }

            val success = refreshTokensAfterTenantSwitch(tenantId, enableSessionPerTenant)

            handler.post {
                isLoading.value = false
                callback(success)
            }
        }
    }

    /**
     * Re-mints access/refresh tokens after a server-side tenant switch.
     * Uses a direct OAuth refresh (not [refreshIdempotent]) so we never skip refresh when
     * the access token TTL has not elapsed, and we do not treat an in-flight auto-refresh
     * as success while tokens are still bound to the previous tenant.
     */
    private suspend fun refreshTokensAfterTenantSwitch(
        tenantId: String,
        enableSessionPerTenant: Boolean,
    ): Boolean {
        val refreshToken = this.refreshToken.value
        if (refreshToken.isNullOrBlank()) {
            Log.e(TAG, "No refresh token available after tenant switch")
            return false
        }
        return try {
            api.evictIdleConnections()
            val data = api.refreshToken(refreshToken)
            val scopedTenantId = if (enableSessionPerTenant) tenantId else null
            credentialManager.save(CredentialKeys.REFRESH_TOKEN, data.refresh_token, scopedTenantId)
            credentialManager.save(CredentialKeys.ACCESS_TOKEN, data.access_token, scopedTenantId)
            if (enableSessionPerTenant) {
                credentialManager.setCurrentTenantId(tenantId)
            }
            val user = api.me() ?: run {
                Log.e(TAG, "User is null after token refresh during tenant switch")
                return false
            }
            if (enableSessionPerTenant) {
                val storedTenant = user.tenants.find { it.tenantId == tenantId }
                if (storedTenant != null) {
                    user.activeTenant = storedTenant
                }
                if (user.activeTenant.tenantId != tenantId) {
                    Log.w(
                        TAG,
                        "Token refresh after tenant switch returned tenant ${user.activeTenant.tenantId}, expected $tenantId"
                    )
                    return false
                }
                cacheLastTenantForUser(user, tenantId)
            }
            updateStateWithCredentials(data.access_token, data.refresh_token, user)
            this.initializing.value = false
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to refresh token after tenant switch", e)
            false
        }
    }

    private val refreshMutex = Mutex()
    @Volatile
    private var refreshingInProgress = false
    private val sendRefreshLock = Any()
    private fun isAutoRefreshBlocked(source: RefreshInvocationSource): Boolean {
        return disableAutoRefresh && source == RefreshInvocationSource.INTERNAL_AUTO
    }

    /**
     * Decides whether an in-flight [refreshIdempotent] call should treat the token as
     * already refreshed by a *concurrent* caller and skip its own network refresh.
     *
     * The signal is **token identity**, not remaining TTL: a caller snapshots the access
     * token before contending for [refreshMutex]; if, after acquiring the lock, the live
     * token differs from that snapshot, some other caller refreshed it while we waited and
     * we can safely skip.
     *
     * Keying this off remaining TTL (the previous `calculateTimerOffset() > 0` check) was
     * the bug: the refresh timer is scheduled at 80% of TTL, so it fires with ~20% of the
     * TTL still on the clock. For any TTL > 100s that remaining 20% is still > the 20s
     * refresh floor, so a healthy, not-yet-refreshed token looked "already refreshed" and
     * the scheduled refresh was skipped — and never rescheduled, since the next timer is
     * only armed after a real refresh in [sendRefreshTokenInternal]. Auto-refresh died and
     * the session silently expired.
     */
    internal fun wasRefreshedConcurrently(tokenAtRequest: String?, currentToken: String?): Boolean {
        return tokenAtRequest != null && currentToken != null && tokenAtRequest != currentToken
    }
    /**
     * Idempotent refresh token with network quality check.
     * Uses a coroutine Mutex so that concurrent callers suspend and wait for the
     * in-progress refresh instead of silently returning. After acquiring the lock
     * each caller re-checks token validity to avoid redundant API calls.
     *
     * Set [force] = true for callers (like tenant switch) that need a real refresh
     * even when the current access token has time on its TTL. Frontegg access tokens
     * are tenant-bound (tenantId is in the JWT claims), so after switching tenants
     * the existing token is "still valid" by TTL but stale by tenant — skipping
     * the refresh would leave the SDK acting as the previous tenant.
     */
    private suspend fun refreshIdempotent(
        source: RefreshInvocationSource = RefreshInvocationSource.MANUAL_USER,
        processQueueAfterSuccess: Boolean = true,
        force: Boolean = false
    ): Boolean {
        if (isAutoRefreshBlocked(source)) {
            Log.d(TAG, "Skipping auto refresh (FRONTEGG_DISABLE_AUTO_REFRESH=true)")
            return false
        }
        // Snapshot the access token before contending for the mutex, so that after we
        // acquire it we can tell whether a *concurrent* caller refreshed while we waited
        // (token changed) versus this being the refresh we were scheduled to perform
        // (token unchanged). See [wasRefreshedConcurrently] for why identity, not TTL.
        val tokenAtRequest = accessToken.value
        val success = refreshMutex.withLock {
            if (!force && wasRefreshedConcurrently(tokenAtRequest, accessToken.value)) {
                Log.d(TAG, "refreshIdempotent: token already refreshed by concurrent call, skipping")
                return@withLock true
            }

            try {
                isReconnecting.postValue(true)

                val startTime = System.currentTimeMillis()
                var networkOk = false

                while (System.currentTimeMillis() - startTime < maxWaitTimeMs) {
                    networkOk = networkGate.isNetworkLikelyGood(credentialManager.context)
                    if (networkOk) {
                        break
                    }

                    delay(2000)
                }

                if (!networkOk) {
                    Log.w(TAG, "Network quality check timeout (offline/bad network), keeping tokens for retry")
                    isReconnecting.postValue(false)
                    return@withLock false
                }

                isReconnecting.postValue(false)
                api.evictIdleConnections()
                try {
                    sendRefreshTokenInternal(source)
                } catch (first: Exception) {
                    if (!isRetryableRefreshFailure(first)) throw first
                    Log.w(TAG, "Refresh failed, retrying once after evicting connections", first)
                    api.evictIdleConnections()
                    sendRefreshTokenInternal(source)
                }
            } catch (e: CancellationException) {
                isReconnecting.postValue(false)
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to perform idempotent refresh", e)
                isReconnecting.postValue(false)
                if (e is FailedToAuthenticateException) {
                    // The refresh token itself was rejected, so no retry can ever succeed.
                    // End the session here instead of re-enqueueing, matching
                    // RefreshTokenJobService and RefreshTokenAlarmReceiver.
                    Log.w(TAG, "Refresh token rejected, clearing credentials")
                    clearCredentials()
                    return@withLock false
                }
                if (enableOfflineMode && e !is RefreshTokenRetryLaterException) {
                    requestQueue.enqueue(
                        requestId = "refresh_token_retry_${System.currentTimeMillis()}",
                        request = {
                            refreshIdempotent(
                                source = source,
                                processQueueAfterSuccess = false
                            )
                        },
                        priority = RequestPriority.HIGH
                    )
                    startNetworkMonitoring()
                } else {
                    scheduleRefreshRetry(e)
                }
                return@withLock false
            }
        }

        if (success && processQueueAfterSuccess) {
            val processedCount = requestQueue.processAll()
            Log.d(TAG, "Processed $processedCount queued requests")
        }
        return success
    }

    override fun processQueuedRequests() {
        bgScope.launch {
            try {
                val processedCount = requestQueue.processAll()
                Log.d(TAG, "Processed $processedCount queued requests")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to process queued requests", e)
            }
        }
    }
    
    private fun startNetworkMonitoring() {
        if (isNetworkMonitoringRunning) return
        isNetworkMonitoringRunning = true
        bgScope.launch {
            try {
                while (requestQueue.hasQueuedRequests()) {
                    if (isNetworkGood()) {
                        val processedCount = requestQueue.processAll()
                        Log.d(TAG, "Processed $processedCount queued requests")
                        break
                    } else {
                        delay(monitoringIntervalMs)
                    }
                }
            } finally {
                isNetworkMonitoringRunning = false
            }
        }
    }
    
    private fun startUserDataMonitoring() {
        bgScope.launch {
            val enableSessionPerTenant = storage.enableSessionPerTenant
            val storedTenantId = if (enableSessionPerTenant) {
                credentialManager.getCurrentTenantId()
            } else {
                null
            }
            
            while (user.value == null && isAuthenticated.value == true) {
                if (isNetworkGood()) {
                    try {
                        val userData = api.me()
                        if (userData != null) {
                            if (enableSessionPerTenant && storedTenantId != null) {
                                val storedTenant = userData.tenants.find { it.tenantId == storedTenantId }
                                if (storedTenant != null) {
                                    userData.activeTenant = storedTenant
                                }
                            }
                            this@FronteggAuthService.user.value = userData
                            this@FronteggAuthService.isLoading.value = false
                            this@FronteggAuthService.setOfflineMode(false)
                            break
                        }
                    } catch (e: FailedToAuthenticateException) {
                        try {
                            val refreshSuccess = sendRefreshTokenInternal(RefreshInvocationSource.INTERNAL_AUTO)
                            if (refreshSuccess) {
                                val userData = api.me()
                                if (userData != null) {
                                    if (enableSessionPerTenant && storedTenantId != null) {
                                        val storedTenant = userData.tenants.find { it.tenantId == storedTenantId }
                                        if (storedTenant != null) {
                                            userData.activeTenant = storedTenant
                                        }
                                    }
                                    this@FronteggAuthService.user.value = userData
                                    this@FronteggAuthService.isLoading.value = false
                                    this@FronteggAuthService.setOfflineMode(false)
                                    break
                                }
                            } else {
                                break
                            }
                        } catch (refreshException: Exception) {
                            Log.e(TAG, "Failed to refresh token during user data monitoring", refreshException)
                            break
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to load user data after network improvement", e)
                    }
                } else {
                    delay(monitoringIntervalMs)
                }
            }
        }
    }

    override fun refreshTokenIfNeeded(): Boolean {
        return refreshTokenIfNeededInternal(source = RefreshInvocationSource.MANUAL_USER)
    }

    internal fun refreshTokenIfNeededInternal(source: RefreshInvocationSource): Boolean {
        if (isAutoRefreshBlocked(source)) {
            Log.d(TAG, "Skipping auto refresh (FRONTEGG_DISABLE_AUTO_REFRESH=true)")
            return false
        }
        // The network-quality probe (isNetworkGoodSync -> NetworkGate) performs blocking
        // OkHttp I/O. Run the whole decision on the background dispatcher so this method
        // honours its "returns immediately" contract and never throws
        // NetworkOnMainThreadException when called from the main thread (FR-25932).
        bgScope.launch {
            if (!isNetworkGoodSync()) {
                if (enableOfflineMode) {
                    setOfflineMode(true)
                    requestQueue.enqueue(
                        requestId = "refresh_token_${System.currentTimeMillis()}",
                        request = {
                            refreshIdempotent(
                                source = source,
                                processQueueAfterSuccess = false
                            )
                        },
                        priority = RequestPriority.HIGH
                    )
                    startNetworkMonitoring()
                }
                return@launch
            }
            setOfflineMode(false)
            refreshIdempotent(source = source)
        }

        return true
    }

    override suspend fun refreshTokenAndWait(force: Boolean): Boolean {
        return refreshIdempotent(source = RefreshInvocationSource.MANUAL_USER, force = force)
    }

    internal suspend fun refreshTokenAndWaitInternal(source: RefreshInvocationSource): Boolean {
        return refreshIdempotent(source = source)
    }

    override suspend fun getOrRefreshAccessToken(): String? {
        if (isMultiRegion && selectedRegion == null) {
            return null
        }
        return withContext(ioDispatcher) { awaitValidAccessToken() }
    }

    private suspend fun awaitValidAccessToken(): String? {
        val settled = withTimeoutOrNull(authStateSettleTimeoutMs) {
            while (isAuthStateSettling()) {
                delay(authStateSettlePollIntervalMs)
            }
        }
        if (settled == null) {
            throw FailedToAuthenticateException(error = "Timed out waiting for authentication state to settle")
        }

        restoreTokensFromStorageIfMissing()
        if (refreshToken.value == null) {
            return null
        }

        validCurrentAccessToken()?.let { return it }

        if (!isNetworkGoodSync()) {
            return cachedAccessTokenOrThrow(refreshFailure = null)
        }
        val refreshErrorBeforeRefresh = lastRefreshError
        refreshAndGetValidAccessToken()?.let { return it }
        if (refreshToken.value == null) {
            return null
        }
        return cachedAccessTokenOrThrow(lastRefreshError.takeIf { it !== refreshErrorBeforeRefresh })
    }

    private suspend fun refreshAndGetValidAccessToken(): String? {
        if (!refreshTokenAndWait()) {
            return null
        }
        validCurrentAccessToken()?.let { return it }

        withTimeoutOrNull(backgroundRefreshWaitTimeoutMs) {
            while (refreshingToken.value) {
                delay(authStateSettlePollIntervalMs)
            }
        }
        validCurrentAccessToken()?.let { return it }

        return if (refreshTokenAndWait()) validCurrentAccessToken() else null
    }

    private fun validCurrentAccessToken(): String? {
        return accessToken.value?.takeIf { hasMoreThanMinimumValidity(it) }
    }

    private fun cachedAccessTokenOrThrow(refreshFailure: Exception?): String? {
        val failure = refreshFailure ?: IOException("Network unavailable, access token was not refreshed")
        if (enableOfflineMode && failure is IOException) {
            setOfflineMode(true)
            return accessToken.value
        }
        throw failure
    }

    override fun getOrRefreshAccessToken(callback: (accessToken: String?, error: Exception?) -> Unit) {
        bgScope.launch {
            var validAccessToken: String? = null
            var failure: Exception? = null
            try {
                validAccessToken = getOrRefreshAccessToken()
            } catch (e: Exception) {
                failure = e
            }
            withContext(mainDispatcher) {
                callback(validAccessToken, failure)
            }
        }
    }

    private fun isAuthStateSettling(): Boolean {
        val loadingOnline = isLoading.value && !isOfflineMode.value
        return initializing.value || refreshingToken.value || loadingOnline
    }

    private fun restoreTokensFromStorageIfMissing() {
        if (refreshToken.value != null) return
        val tenantId = if (storage.enableSessionPerTenant) credentialManager.getCurrentTenantId() else null
        val storedRefreshToken = credentialManager.get(CredentialKeys.REFRESH_TOKEN, tenantId) ?: return
        refreshToken.value = storedRefreshToken
        if (accessToken.value == null) {
            accessToken.value = credentialManager.get(CredentialKeys.ACCESS_TOKEN, tenantId)
        }
    }

    private fun hasMoreThanMinimumValidity(token: String): Boolean {
        return try {
            val secondsLeft = JWTHelper.decode(token).exp - Instant.now().epochSecond
            secondsLeft > minimumAccessTokenValiditySeconds
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decode access token expiry, refreshing", e)
            false
        }
    }

    internal fun isAutoRefreshDisabled(): Boolean = disableAutoRefresh

    /**
     * With disableAutoRefresh=true reconnect should still exit offline UI mode once
     * a validated network is back, even though no auto refresh is executed.
     */
    internal fun clearOfflineModeOnReconnectIfAutoRefreshDisabled() {
        if (enableOfflineMode && disableAutoRefresh) {
            setOfflineMode(false)
        }
    }

    override fun loginWithPasskeys(
        activity: Activity,
        callback: ((error: Exception?) -> Unit)?,
    ) {

        val passkeyManager = CredentialManagerHandlerProvider.getCredentialManagerHandler(
            activity
        )
        ScopeProvider.mainScope.launch {
            try {

                val webAuthnPreloginRequest = withContext(ioDispatcher) { api.webAuthnPrelogin() }

                val result = passkeyManager.getPasskey(webAuthnPreloginRequest.jsonChallenge)

                val challengeResponse =
                    (result.credential as PublicKeyCredential).authenticationResponseJson

                isLoading.value = true
                val webAuthnPostLoginResponse = withContext(ioDispatcher) {
                    api.webAuthnPostlogin(webAuthnPreloginRequest.cookie, challengeResponse)
                }

                
                withContext(ioDispatcher) {
                    setCredentials(
                        webAuthnPostLoginResponse.access_token,
                        webAuthnPostLoginResponse.refresh_token
                    )
                }

                callback?.invoke(null)
            } catch (e: MfaRequiredException) {
                Log.e(TAG, "failed to login with passkeys", e)
                multiFactorAuthenticator.start(activity, callback, e.mfaRequestData)
            } catch (e: Exception) {
                Log.e(TAG, "failed to login with passkeys", e)
                callback?.invoke(e)
            }
        }
    }

    override fun loginWithGoogle(
        activity: Activity,
        callback: ((error: Exception?) -> Unit)?,
    ) {
        if (!isGoogleSignInRunning.compareAndSet(false, true)) {
            Log.i(TAG, "Google sign-in is already running, canceling this call")
            callback?.invoke(CanceledByUserException())
            return
        }
        val finished = AtomicBoolean(false)
        // A callback that throws on success is caught below; only the first result reaches the caller.
        val finish: (Exception?) -> Unit = { error ->
            if (finished.compareAndSet(false, true)) {
                isGoogleSignInRunning.set(false)
                callback?.invoke(error)
            }
        }
        ScopeProvider.mainScope.launch {
            var startedLoading = false
            try {
                val googleIdTokenSource = GoogleIdTokenSourceProvider.getGoogleIdTokenSource(activity)
                val googleConfig = withContext(ioDispatcher) { api.getGoogleSocialLoginOption() }
                val serverClientId = googleConfig?.clientId
                val usesOwnGoogleApp = googleConfig?.customised == true
                if (googleConfig?.active != true || serverClientId.isNullOrBlank() || !usesOwnGoogleApp) {
                    throw GoogleSignInNotConfiguredException()
                }

                val idToken = googleIdTokenSource.getIdToken(serverClientId)

                isLoading.value = true
                startedLoading = true
                val authResponse = withContext(ioDispatcher) {
                    api.googleSsoPostLogin(idToken, defaultSocialLoginRedirectUri())
                }
                val authenticated = withContext(ioDispatcher) {
                    setCredentials(authResponse.access_token, authResponse.refresh_token)
                }
                if (!authenticated) {
                    throw FailedToAuthenticateException(error = "Failed to load the user after Google sign-in")
                }

                isLoading.value = false
                finish(null)
            } catch (e: CanceledByUserException) {
                Log.i(TAG, "Google sign-in canceled by user")
                finish(e)
            } catch (e: MfaRequiredException) {
                Log.i(TAG, "Google sign-in requires MFA")
                isLoading.value = false
                try {
                    multiFactorAuthenticator.start(activity, finish, e.mfaRequestData, continueInLoginBox = true)
                } catch (mfaError: Exception) {
                    Log.e(TAG, "Failed to start MFA after Google sign-in", mfaError)
                    finish(mfaError)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to login with Google", e)
                if (startedLoading) {
                    isLoading.value = false
                }
                finish(e)
            }
        }
    }

    override fun registerPasskeys(
        activity: Activity,
        callback: ((error: Exception?) -> Unit)?,
    ) {

        val passkeyManager = CredentialManagerHandlerProvider.getCredentialManagerHandler(activity)
        val scope = ScopeProvider.mainScope
        scope.launch {
            try {

                val webAuthnRegsiterRequest = withContext(ioDispatcher) {
                    api.getWebAuthnRegisterChallenge()
                }

                val result = passkeyManager.createPasskey(webAuthnRegsiterRequest.jsonChallenge)

                val challengeResponse = result.registrationResponseJson

                withContext(ioDispatcher) {
                    api.verifyWebAuthnDevice(webAuthnRegsiterRequest.cookie, challengeResponse)
                }

                callback?.invoke(null)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to login with passkeys", e)
                Log.e(TAG, "Failed to login with passkeys", e)
                if (isWebAuthnRegisteredBeforeException(e)) {
                    callback?.invoke(WebAuthnAlreadyRegisteredInLocalDeviceException())
                } else {
                    callback?.invoke(e)
                }
            }
        }
    }

    override suspend fun requestAuthorizeAsync(
        refreshToken: String,
        deviceTokenCookie: String?
    ): User {
        isLoading.value = true
        try {
            // Call API to authorize with tokens
            val authResponse = withContext(ioDispatcher) {
                api.authorizeWithTokens(refreshToken, deviceTokenCookie)
            }

            // Set credentials and return the user
            setCredentials(authResponse.access_token, authResponse.refresh_token)
            user.value?.let {
                return it
            }

            throw FailedToAuthenticateException(error = "Failed to authenticate")
        } catch (e: Exception) {
            isLoading.value = false
            throw e
        }
    }

    override fun requestAuthorize(
        refreshToken: String,
        deviceTokenCookie: String?,
        callback: (Result<User>) -> Unit
    ) {
        bgScope.launch {
            try {
                val user = requestAuthorizeAsync(refreshToken, deviceTokenCookie)
                withContext(mainDispatcher) {
                    callback(Result.success(user))
                }
            } catch (e: Exception) {
                withContext(mainDispatcher) {
                    callback(Result.failure(e))
                }
            }
        }
    }

    //region Step Up functionality

    override fun isSteppedUp(maxAge: Duration?): Boolean {
        return stepUpAuthenticator.isSteppedUp(maxAge)
    }

    override fun stepUp(
        activity: Activity,
        maxAge: Duration?,
        callback: ((error: Exception?) -> Unit)?,
    ) {
        stepUpAuthenticator.stepUp(
            activity,
            maxAge,
            callback
        )
    }

//endregion

    fun reinitWithRegion() {
        this.initializeSubscriptions()
    }


    private fun setCredentials(accessToken: String, refreshToken: String): Boolean {
        val enableSessionPerTenant = storage.enableSessionPerTenant
        val initialTenantId = if (enableSessionPerTenant) {
            user.value?.activeTenant?.tenantId ?: credentialManager.getCurrentTenantId()
        } else {
            null
        }

        if (credentialManager.save(CredentialKeys.REFRESH_TOKEN, refreshToken, initialTenantId)
            && credentialManager.save(CredentialKeys.ACCESS_TOKEN, accessToken, initialTenantId)
        ) {
            this.accessToken.value = accessToken
            this.refreshToken.value = refreshToken
            
            try {
                var user: User = api.me() ?: run {
                    this.isLoading.value = false
                    this.initializing.value = false
                    return false
                }

                var finalAccessToken = accessToken
                var finalRefreshToken = refreshToken

                if (enableSessionPerTenant) {
                    val serverTenantId = user.activeTenant.tenantId
                    // Trust the server's active tenant on a fresh login (initialTenantId == null).
                    // The per-user "last tenant" cache used to override server here, but that yanked
                    // users back to a stale tenant after logout-then-relogin under a different
                    // tenant — see FR-24632. The cache is still written below for diagnostic/host-app
                    // use; callers who want "remember last tenant" should re-issue switchTenant.
                    val desiredTenantId = initialTenantId ?: serverTenantId

                    if (desiredTenantId.isNotBlank() && desiredTenantId != serverTenantId) {
                        try {
                            // initialTenantId differs from server (e.g. mid-session token refresh
                            // for the user's currently-selected tenant). Realign server-side.
                            api.switchTenant(desiredTenantId)

                            // Tokens are tenant-dependent; refresh to get tokens for the desired tenant.
                            val refreshed = api.refreshToken(finalRefreshToken)
                            finalAccessToken = refreshed.access_token
                            finalRefreshToken = refreshed.refresh_token

                            // Persist refreshed tokens unscoped so api.me() can authorize before CURRENT_TENANT_ID is set.
                            credentialManager.save(CredentialKeys.REFRESH_TOKEN, finalRefreshToken, null)
                            credentialManager.save(CredentialKeys.ACCESS_TOKEN, finalAccessToken, null)

                            api.me()?.let { user = it }
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to reconcile tenant during login; falling back to server active tenant", e)
                        }
                    }

                    val finalTenantId = desiredTenantId.ifBlank { user.activeTenant.tenantId }
                    credentialManager.setCurrentTenantId(finalTenantId)
                    credentialManager.save(CredentialKeys.REFRESH_TOKEN, finalRefreshToken, finalTenantId)
                    credentialManager.save(CredentialKeys.ACCESS_TOKEN, finalAccessToken, finalTenantId)

                    val storedTenant = user.tenants.find { it.tenantId == finalTenantId }
                    if (storedTenant != null) {
                        user.activeTenant = storedTenant
                    }

                    cacheLastTenantForUser(user, finalTenantId)
                }

                updateStateWithCredentials(finalAccessToken, finalRefreshToken, user)
                if (enableOfflineMode) {
                    credentialManager.saveOfflineUser(user)
                }
                return true
            } catch (e: Exception) {
                this.isLoading.value = false
                this.initializing.value = false
                return false
            }
        } else {
            clearCredentials()
            return false
        }
    }

    private fun setCredentials(authResponse: com.frontegg.android.models.AuthResponse): Boolean {
        val accessToken = authResponse.access_token
        val refreshToken = authResponse.refresh_token
        val enableSessionPerTenant = storage.enableSessionPerTenant
        val initialTenantId = if (enableSessionPerTenant) {
            user.value?.activeTenant?.tenantId ?: credentialManager.getCurrentTenantId()
        } else {
            null
        }

        if (credentialManager.save(CredentialKeys.REFRESH_TOKEN, refreshToken, initialTenantId)
            && credentialManager.save(CredentialKeys.ACCESS_TOKEN, accessToken, initialTenantId)
        ) {
            this.accessToken.value = accessToken
            this.refreshToken.value = refreshToken
            
            // Note: We don't set currentTenantId here if initialTenantId is null (e.g., after logout).
            // The token is saved with non-tenant-scoped key when initialTenantId is null,
            // so api.me() should be able to find it. We'll set the tenant ID after getting the user.
            
            try {
                var user: User = api.me() ?: run {
                    this.isLoading.value = false
                    this.initializing.value = false
                    return false
                }

                var finalAccessToken = accessToken
                var finalRefreshToken = refreshToken

                if (enableSessionPerTenant) {
                    val serverTenantId = user.activeTenant.tenantId
                    // Trust the server's active tenant on a fresh login (initialTenantId == null).
                    // The per-user "last tenant" cache used to override server here, but that yanked
                    // users back to a stale tenant after logout-then-relogin under a different
                    // tenant — see FR-24632. The cache is still written below for diagnostic/host-app
                    // use; callers who want "remember last tenant" should re-issue switchTenant.
                    val desiredTenantId = initialTenantId ?: serverTenantId

                    if (desiredTenantId.isNotBlank() && desiredTenantId != serverTenantId) {
                        try {
                            // initialTenantId differs from server (e.g. mid-session token refresh
                            // for the user's currently-selected tenant). Realign server-side.
                            api.switchTenant(desiredTenantId)

                            // Tokens are tenant-dependent; refresh to get tokens for the desired tenant.
                            val refreshed = api.refreshToken(finalRefreshToken)
                            finalAccessToken = refreshed.access_token
                            finalRefreshToken = refreshed.refresh_token

                            // Persist refreshed tokens unscoped so api.me() can authorize before CURRENT_TENANT_ID is set.
                            credentialManager.save(CredentialKeys.REFRESH_TOKEN, finalRefreshToken, null)
                            credentialManager.save(CredentialKeys.ACCESS_TOKEN, finalAccessToken, null)

                            api.me()?.let { user = it }
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to reconcile tenant during login; falling back to server active tenant", e)
                        }
                    }

                    val finalTenantId = desiredTenantId.ifBlank { user.activeTenant.tenantId }
                    credentialManager.setCurrentTenantId(finalTenantId)
                    credentialManager.save(CredentialKeys.REFRESH_TOKEN, finalRefreshToken, finalTenantId)
                    credentialManager.save(CredentialKeys.ACCESS_TOKEN, finalAccessToken, finalTenantId)

                    val storedTenant = user.tenants.find { it.tenantId == finalTenantId }
                    if (storedTenant != null) {
                        user.activeTenant = storedTenant
                    }

                    cacheLastTenantForUser(user, finalTenantId)
                }

                updateStateWithCredentials(finalAccessToken, finalRefreshToken, user)
                if (enableOfflineMode) {
                    credentialManager.saveOfflineUser(user)
                }
                return true
            } catch (e: Exception) {
                this.isLoading.value = false
                this.initializing.value = false
                return false
            }
        } else {
            clearCredentials()
            return false
        }
    }

    private fun updateStateWithCredentials(accessToken: String, refreshToken: String, user: User) {
        this.refreshToken.value = refreshToken
        this.accessToken.value = accessToken
        this.user.value = user
        this.isAuthenticated.value = true
        setOfflineMode(false)

        val enableSessionPerTenant = storage.enableSessionPerTenant
        val tenantId = if (enableSessionPerTenant) {
            credentialManager.getCurrentTenantId() ?: user.activeTenant.tenantId
        } else {
            null
        }

        if (sessionTracker.getSessionStartTime(tenantId) == 0L) {
            sessionTracker.trackSessionStart(tenantId)
        }

        refreshTokenTimer.cancelLastTimer()
        resetRefreshRetryBackoff()

        val decoded = JWTHelper.decode(accessToken)
        if (decoded.exp > 0) {
            val offset = decoded.exp.calculateTimerOffset()
            refreshTokenTimer.scheduleTimer(offset)
        }
        // Drop any cached entitlements before kicking off the new load. Without this:
        //   * during the in-flight reload, getFeatureEntitlements() keeps returning the
        //     PREVIOUS tenant's verdict (state and hasLoadedOnce are unchanged until the
        //     load finishes);
        //   * if the reload fails (api.getUserEntitlements returns null on network/server
        //     error — EntitlementsService.load returns false without touching _state),
        //     the cache stays pinned to the previous tenant forever.
        // For login/init paths the cache is already empty (in-memory, no persistence),
        // so clear() is a no-op. The behavior change is scoped to switchTenant, where
        // updateStateWithCredentials runs with a populated cache from the prior tenant.
        entitlements.clear()
        loadEntitlements(forceRefresh = true)
    }

    private fun resolveAccessTokenForCurrentUser(): String? {
        accessToken.value?.takeIf { it.isNotBlank() }?.let { return it }
        val enableSessionPerTenant = storage.enableSessionPerTenant
        if (enableSessionPerTenant) {
            user.value?.activeTenant?.tenantId?.let { tenantId ->
                credentialManager.get(com.frontegg.android.utils.CredentialKeys.ACCESS_TOKEN, tenantId)?.let { return it }
            }
        }
        return credentialManager.get(com.frontegg.android.utils.CredentialKeys.ACCESS_TOKEN)
    }

    override fun loadEntitlements(forceRefresh: Boolean, completion: ((Boolean) -> Unit)?) {
        if (!forceRefresh && isAuthenticated.value && entitlements.hasLoadedOnce) {
            bgScope.launch(mainDispatcher) {
                if (isAuthenticated.value) {
                    completion?.invoke(true)
                } else {
                    entitlements.clear()
                    completion?.invoke(false)
                }
            }
            return
        }
        bgScope.launch {
            val token = resolveAccessTokenForCurrentUser()
            if (token == null) {
                withContext(mainDispatcher) { completion?.invoke(false) }
                return@launch
            }
            val success = entitlements.load(token)
            if (!isAuthenticated.value) {
                entitlements.clear()
                withContext(mainDispatcher) { completion?.invoke(false) }
                return@launch
            }
            withContext(mainDispatcher) { completion?.invoke(success) }
        }
    }

    override fun getFeatureEntitlements(featureKey: String, customAttributes: Map<String, Any?>?): Entitlement {
        if (user.value == null) return Entitlement(
            isEntitled = false,
            justification = com.frontegg.android.models.NotEntitledJustification.NOT_AUTHENTICATED
        )
        return entitlements.checkFeature(featureKey, attributesForEvaluation(customAttributes))
    }

    override fun getPermissionEntitlements(permissionKey: String, customAttributes: Map<String, Any?>?): Entitlement {
        if (user.value == null) return Entitlement(
            isEntitled = false,
            justification = com.frontegg.android.models.NotEntitledJustification.NOT_AUTHENTICATED
        )
        return entitlements.checkPermission(permissionKey, attributesForEvaluation(customAttributes))
    }

    override fun getEntitlements(options: EntitledToOptions, customAttributes: Map<String, Any?>?): Entitlement {
        return when (options) {
            is EntitledToOptions.FeatureKey -> getFeatureEntitlements(options.key, customAttributes)
            is EntitledToOptions.PermissionKey -> getPermissionEntitlements(options.key, customAttributes)
        }
    }

    /**
     * Builds the attribute bag rule conditions are evaluated against — JWT claims
     * from the current access token plus any host-app `customAttributes`. The
     * downstream [com.frontegg.android.entitlements.AttributesPreparer] adds the
     * `frontegg.` and `jwt.` prefixes (e.g. `frontegg.tenantId`, `jwt.email`) so a
     * server-emitted rule like `attribute = "frontegg.tenantId"` can look the value
     * up directly.
     *
     * Decoding the JWT inline keeps each entitlement check honest against the
     * current token — if the SDK just switched tenants and the JWT now carries
     * `tenantId = "B"`, the check sees `B` immediately, without waiting for the
     * entitlements reload to settle.
     */
    private fun attributesForEvaluation(
        customAttributes: Map<String, Any?>?
    ): com.frontegg.android.entitlements.Attributes {
        val jwtClaims = accessToken.value
            ?.takeIf { it.isNotBlank() }
            ?.let { com.frontegg.android.utils.JWTHelper.decodeClaims(it) }
            ?: emptyMap()
        return com.frontegg.android.entitlements.Attributes(
            custom = customAttributes,
            jwt = jwtClaims
        )
    }

    override fun updateCredentials(accessToken: String, refreshToken: String) {
        if (accessToken.isBlank() || refreshToken.isBlank()) {
            throw IllegalArgumentException("Access token and refresh token must not be blank")
        }
        // setCredentials performs blocking network (api.me()); offload it so this does not
        // run network on the caller's thread and crash with NetworkOnMainThreadException
        // (FR-25932). Blank-token validation above stays synchronous.
        bgScope.launch {
            setCredentials(accessToken, refreshToken)
        }
    }

    override fun getSessionStartTime(): Long {
        val enableSessionPerTenant = storage.enableSessionPerTenant
        val tenantId = if (enableSessionPerTenant) {
            user.value?.activeTenant?.tenantId ?: credentialManager.getCurrentTenantId()
        } else {
            null
        }
        return sessionTracker.getSessionStartTime(tenantId)
    }

    override fun getSessionDuration(): Long {
        val enableSessionPerTenant = storage.enableSessionPerTenant
        val tenantId = if (enableSessionPerTenant) {
            user.value?.activeTenant?.tenantId ?: credentialManager.getCurrentTenantId()
        } else {
            null
        }
        return sessionTracker.getSessionDuration(tenantId)
    }

    override fun hasSessionData(): Boolean {
        val enableSessionPerTenant = storage.enableSessionPerTenant
        val tenantId = if (enableSessionPerTenant) {
            user.value?.activeTenant?.tenantId ?: credentialManager.getCurrentTenantId()
        } else {
            null
        }
        return sessionTracker.hasSessionData(tenantId)
    }

    fun clearCredentials() {
        val enableSessionPerTenant = storage.enableSessionPerTenant
        val tenantId = if (enableSessionPerTenant) {
            user.value?.activeTenant?.tenantId ?: credentialManager.getCurrentTenantId()
        } else {
            null
        }

        this.refreshToken.value = null
        this.accessToken.value = null
        this.user.value = null
        this.isAuthenticated.value = false
        this.isLoading.value = false
        setOfflineMode(false)
        credentialManager.clearOfflineUser()

        sessionTracker.clearSessionData(tenantId)
        credentialManager.clear(tenantId)
        refreshTokenTimer.cancelLastTimer()
        resetRefreshRetryBackoff()
        // Other tenants' sessions stay signed in and their tokens are bound to the current key.
        if (!enableSessionPerTenant) DPoPProvider.rotateKeyIfEnabled()

        bgScope.launch {
            requestQueue.clear()
        }

        isReconnecting.postValue(false)
    }

    /**
     * Recovery on app wake / cold start:
     * If tokens are present in storage but missing from in-memory state, restore them and
     * validate with a lightweight check instead of immediately logging the user out.
     */
    private fun recoverTokensFromStorageIfNeeded() {
        bgScope.launch {
            val memoryAccess = accessToken.value
            val memoryRefresh = refreshToken.value

            if (memoryAccess != null && memoryRefresh != null) {
                // Already consistent in memory
                return@launch
            }

            val storedAccess = credentialManager.get(CredentialKeys.ACCESS_TOKEN)
            val storedRefresh = credentialManager.get(CredentialKeys.REFRESH_TOKEN)

            if (storedAccess == null || storedRefresh == null) {
                // Nothing to restore
                return@launch
            }

            Log.d(TAG, "Recovering tokens from storage on app wake")

            accessToken.value = storedAccess
            refreshToken.value = storedRefresh

            // Try to verify with a lightweight /me call; if it fails, we handle gracefully:
            // - Network errors (offline/bad connection): assume authenticated, keep tokens
            // - Auth errors (401): let normal flow handle (don't clear eagerly)
            // This supports offline mode - user stays logged in even when offline
            try {
                val userData = api.me()
                if (userData != null) {
                    user.value = userData
                    isAuthenticated.value = true
                    isLoading.value = false
                    Log.d(TAG, "Recovered tokens validated successfully")
                }
            } catch (e: com.frontegg.android.exceptions.FailedToAuthenticateException) {
                // Auth error (401) - access token is likely expired; trigger a refresh using
                // the stored refresh token that was just restored to memory above.
                Log.w(TAG, "Recovered tokens failed auth check (401), triggering token refresh")
                refreshTokenWhenNeeded()
            } catch (e: Exception) {
                // Network error (offline/bad connection) - assume authenticated and keep tokens
                // This ensures offline mode works: user stays logged in when offline
                if (enableOfflineMode && isNetworkError()) {
                    Log.d(TAG, "Recovered tokens - network error (offline mode), keeping tokens and assuming authenticated")
                    isAuthenticated.value = true
                    credentialManager.getOfflineUser()?.let { user.value = it }
                    setOfflineMode(true)
                    isLoading.value = true // Still loading until network recovers
                } else {
                    // Other errors - don't clear tokens, trigger refresh to re-validate
                    Log.w(TAG, "Recovered tokens - non-network error, triggering token refresh: ${e.message}", e)
                    refreshTokenWhenNeeded()
                }
            }
        }
    }

    fun handleHostedLoginCallback(
        code: String,
        webView: WebView? = null,
        activity: Activity? = null,
        callback: (() -> Unit)? = null,
        redirectUrlOverride: String? = null,
        state: String? = null,
    ): Boolean {
        if (stepUpAuthenticator.handleHostedLoginCallback(activity)) {
            return false
        }
        
        // Deduplicate same code to avoid "Invalid code" (401) on the second exchange attempt.
        synchronized(exchangeTokenDedupLock) {
            if (code == inFlightExchangeCode || recentlyHandledExchangeCodes.contains(code)) {
                Log.d(TAG, "Ignoring duplicate OAuth code exchange attempt")
                return true
            }
            inFlightExchangeCode = code
        }

        val codeVerifier = credentialManager.resolveCodeVerifier(state)
        val redirectUrl = redirectUrlOverride ?: Constants.oauthCallbackUrl(baseUrl)

        if (codeVerifier == null) {
            synchronized(exchangeTokenDedupLock) {
                if (inFlightExchangeCode == code) inFlightExchangeCode = null
            }
            return false
        }

        bgScope.launch {
            try {
                val data = api.exchangeToken(code, redirectUrl, codeVerifier)
                if (data != null) {
                    lastFailedExchangeReloginAt = null
                    setCredentials(data.access_token, data.refresh_token)

                    if (callback != null) {
                        withContext(mainDispatcher) {
                            callback()
                        }
                    }
                } else {
                    Log.e(TAG, "Failed to exchange token")
                    handleFailedTokenExchange(webView, activity, callback)
                }
            } catch (e: Exception) {
                Log.e(TAG, "handleHostedLoginCallback failed", e)
                handleFailedTokenExchange(webView, activity, callback)
            } finally {
                credentialManager.clearPendingOAuth(state)
                synchronized(exchangeTokenDedupLock) {
                    if (inFlightExchangeCode == code) inFlightExchangeCode = null
                    recentlyHandledExchangeCodes.add(code)
                    // Keep the set bounded (small LRU-like behavior).
                    while (recentlyHandledExchangeCodes.size > 20) {
                        val it = recentlyHandledExchangeCodes.iterator()
                        if (it.hasNext()) {
                            it.next()
                            it.remove()
                        } else {
                            break
                        }
                    }
                }
            }
        }

        return true
    }

    private suspend fun handleFailedTokenExchange(
        webView: WebView?,
        activity: Activity?,
        callback: (() -> Unit)?
    ) {
        if (webView != null) {
            val reloginAllowed = claimFailedExchangeRelogin()
            val authorizeUrl =
                AuthorizeUrlGeneratorProvider.getAuthorizeUrlGenerator(credentialManager.context)
            val url = authorizeUrl.generate()
            withContext(mainDispatcher) {
                if (reloginAllowed) {
                    webView.loadUrl(url.first, AppIdHeaderHelper.getHeaders())
                } else {
                    Log.w(TAG, "Token exchange failed again; showing the error page instead of restarting login")
                    showFailedExchangeErrorPage(webView, url.first)
                }
            }
        } else if (activity != null && callback == null && claimFailedExchangeRelogin()) {
            login(activity)
        }
    }

    private fun claimFailedExchangeRelogin(): Boolean {
        synchronized(exchangeTokenDedupLock) {
            val now = SystemClock.elapsedRealtime()
            val previousRelogin = lastFailedExchangeReloginAt
            if (previousRelogin != null && now - previousRelogin < FAILED_EXCHANGE_RELOGIN_WINDOW_MS) {
                return false
            }
            lastFailedExchangeReloginAt = now
            return true
        }
    }

    private fun showFailedExchangeErrorPage(webView: WebView, retryUrl: String) {
        val errorPage = generateErrorPage(
            "Sign-in could not be completed. Please try again.",
            url = retryUrl,
            autoRetry = false,
        )
        val encodedPage = Base64.encodeToString(errorPage.toByteArray(), Base64.NO_PADDING)
        webView.loadData(encodedPage, "text/html", "base64")
    }

    private fun getDomainCookie(siteName: String): String? {
        val cookieManager = CookieManager.getInstance()
        return cookieManager.getCookie(siteName)
    }


    @VisibleForTesting
    internal fun initializeSubscriptions() {
        FronteggState.bindDerivedState()

        bgScope.launch {
            val enableSessionPerTenant = storage.enableSessionPerTenant
            val tenantId = if (enableSessionPerTenant) {
                credentialManager.getCurrentTenantId()
            } else {
                null
            }

            val accessTokenSaved = credentialManager.get(CredentialKeys.ACCESS_TOKEN, tenantId)
            val refreshTokenSaved = credentialManager.get(CredentialKeys.REFRESH_TOKEN, tenantId)            

            if (accessTokenSaved != null && refreshTokenSaved != null) {
                // We have tokens, let's validate them
                accessToken.value = accessTokenSaved
                refreshToken.value = refreshTokenSaved
                
                // Check network quality before attempting any network operations
                if (!isNetworkGoodSync()) {
                    Log.w(TAG, "Network quality is poor during initialization, keeping tokens")
                    // A transient probe failure (e.g., FCM cold start while the radio is
                    // resuming from doze) is not an auth failure. Keep the cached session
                    // optimistically — a real auth failure will be surfaced when the next
                    // /me or /oauth/token call returns 401, not by a 5-second probe.
                    this@FronteggAuthService.isAuthenticated.value = true
                    if (enableOfflineMode) {
                        credentialManager.getOfflineUser()?.let { this@FronteggAuthService.user.value = it }
                        this@FronteggAuthService.setOfflineMode(true)
                        this@FronteggAuthService.isLoading.value = true
                        initializing.value = false
                        startUserDataMonitoring()
                    } else {
                        isLoading.value = false
                        initializing.value = false
                    }
                    return@launch
                }
                
                // First, try to use the existing access token
                try {
                    val user = api.me()
                    if (user != null) {
                        if (enableSessionPerTenant) {
                            val storedTenantId = credentialManager.getCurrentTenantId()
                            if (storedTenantId != null) {
                                credentialManager.setCurrentTenantId(storedTenantId)
                                val storedAccessToken = credentialManager.get(CredentialKeys.ACCESS_TOKEN, storedTenantId)
                                val storedRefreshToken = credentialManager.get(CredentialKeys.REFRESH_TOKEN, storedTenantId)
                                if (storedAccessToken != null && storedRefreshToken != null) {
                                    accessToken.value = storedAccessToken
                                    refreshToken.value = storedRefreshToken
                                }
                                val storedTenant = user.tenants.find { it.tenantId == storedTenantId }
                                if (storedTenant != null) {
                                    user.activeTenant = storedTenant
                                }
                            } else {
                                val apiTenantId = user.activeTenant.tenantId
                                credentialManager.setCurrentTenantId(apiTenantId)
                            }
                        }
                        // Access token is valid, user is authenticated
                        this@FronteggAuthService.user.value = user
                        this@FronteggAuthService.isAuthenticated.value = true
                        this@FronteggAuthService.setOfflineMode(false)
                        Log.d(TAG, "Access token is valid, user authenticated")
                        initializing.value = false
                        isLoading.value = false
                        return@launch
                    }
                } catch (e: FailedToAuthenticateException) {
                    // Access token is invalid (401), try to refresh
                    Log.d(TAG, "Access token invalid (401), attempting refresh")
                } catch (e: Exception) {
                    // Network error, keep tokens for later retry
                    Log.w(TAG, "Network error during token validation, keeping tokens", e)
                    if (enableOfflineMode && isNetworkError()) {
                        // Offline mode, assume authenticated until network returns
                        this@FronteggAuthService.isAuthenticated.value = true
                        credentialManager.getOfflineUser()?.let { this@FronteggAuthService.user.value = it }
                        this@FronteggAuthService.setOfflineMode(true)
                        this@FronteggAuthService.isLoading.value = true
                        initializing.value = false
                        return@launch
                    }
                }
                
                // Try to refresh the token
                try {
                    if (enableSessionPerTenant && tenantId != null) {
                        val storedRefreshToken = credentialManager.get(CredentialKeys.REFRESH_TOKEN, tenantId)
                        if (storedRefreshToken != null && storedRefreshToken != refreshToken.value) {
                            refreshToken.value = storedRefreshToken
                        }
                    }
                    
                    val success = sendRefreshTokenInternal(RefreshInvocationSource.INTERNAL_AUTO)
                    if (success) {
                        if (enableSessionPerTenant && tenantId != null) {
                            credentialManager.setCurrentTenantId(tenantId)
                        }
                        initializing.value = false
                        isLoading.value = false
                    } else {
                        // Refresh failed - check if it's a network error
                        Log.d(TAG, "Token refresh failed during initialization")
                        if (isNetworkError()) {
                            // Network error, keep tokens and assume authenticated until network returns
                            Log.w(TAG, "Network error during token refresh, keeping tokens for retry")
                            // Transient network/server error: keep cached tokens regardless of
                            // offline mode. The access token may still be valid; even if not, a
                            // future refresh tick will retry. Clearing on a 5xx is wrong.
                            this@FronteggAuthService.isAuthenticated.value = true
                            if (enableOfflineMode) {
                                credentialManager.getOfflineUser()?.let { this@FronteggAuthService.user.value = it }
                                this@FronteggAuthService.setOfflineMode(true)
                                this@FronteggAuthService.isLoading.value = true
                            } else {
                                isLoading.value = false
                            }
                        } else {
                            // Non-network error, logout
                            Log.e(TAG, "Non-network error during token refresh, clearing credentials")
                            clearCredentials()
                        }
                        initializing.value = false
                    }
                } catch (e: FailedToAuthenticateException) {
                    // Refresh token is also invalid, logout
                    Log.e(TAG, "Refresh token is invalid during initialization, clearing credentials", e)
                    clearCredentials()
                    initializing.value = false
                    isLoading.value = false
                } catch (e: Exception) {
                    // Network error during refresh
                    Log.e(TAG, "Failed to refresh token during initialization", e)
                    if (isNetworkError()) {
                        // Transient network/server error: keep cached tokens regardless of
                        // offline mode. A 5xx or socket error is not an auth failure.
                        this@FronteggAuthService.isAuthenticated.value = true
                        scheduleRefreshRetry(e)
                        if (enableOfflineMode) {
                            credentialManager.getOfflineUser()?.let { this@FronteggAuthService.user.value = it }
                            this@FronteggAuthService.setOfflineMode(true)
                            this@FronteggAuthService.isLoading.value = true
                        } else {
                            isLoading.value = false
                        }
                    } else {
                        // Other error, logout
                        clearCredentials()
                    }
                    initializing.value = false
                }

            } else {
                // No tokens, show login screen
                Log.d(TAG, "No tokens found, showing login screen")
                initializing.value = false
                isLoading.value = false
            }
        }
    }

    /**
     * Sends a refresh token to the server to obtain a new access token.
     *
     *  @return true if the refresh token was successfully sent and a new access token was obtained, false otherwise.
     * @throws Exception if an error occurs during the process.
     */
    @Throws(IllegalArgumentException::class, IOException::class)
    internal fun sendRefreshTokenInternal(source: RefreshInvocationSource): Boolean {
        if (isAutoRefreshBlocked(source)) {
            Log.d(TAG, "Skipping auto refresh (FRONTEGG_DISABLE_AUTO_REFRESH=true)")
            return false
        }

        val alreadyInProgress = synchronized(sendRefreshLock) {
            if (refreshingInProgress) {
                true
            } else {
                refreshingInProgress = true
                false
            }
        }
        if (alreadyInProgress) {
            Log.d(TAG, "Refresh already in progress, skipping duplicate call")
            return true
        }

        val refreshToken = this.refreshToken.value ?: run {
            synchronized(sendRefreshLock) { refreshingInProgress = false }
            return false
        }
        this.refreshingToken.value = true
        try {
            val data = api.refreshToken(refreshToken)
            lastRefreshError = null
            resetRefreshRetryBackoff()

            val enableSessionPerTenant = storage.enableSessionPerTenant
            val tenantId = if (enableSessionPerTenant) {
                // Prioritize getCurrentTenantId() as it's the source of truth for the current tenant context
                // (especially important during tenant switching when user.value might be stale)
                credentialManager.getCurrentTenantId() ?: user.value?.activeTenant?.tenantId
            } else {
                null
            }
            
            credentialManager.save(CredentialKeys.REFRESH_TOKEN, data.refresh_token, tenantId)
            credentialManager.save(CredentialKeys.ACCESS_TOKEN, data.access_token, tenantId)
            
            this.refreshToken.value = data.refresh_token
            this.accessToken.value = data.access_token
            
            if (enableSessionPerTenant && tenantId != null) {
                credentialManager.setCurrentTenantId(tenantId)
            }
            
            try {
                val user = api.me()
                if (user != null) {
                    if (enableSessionPerTenant) {
                        val currentStoredTenantId = credentialManager.getCurrentTenantId()
                        if (currentStoredTenantId != null) {
                            credentialManager.setCurrentTenantId(currentStoredTenantId)
                            credentialManager.save(CredentialKeys.REFRESH_TOKEN, data.refresh_token, currentStoredTenantId)
                            credentialManager.save(CredentialKeys.ACCESS_TOKEN, data.access_token, currentStoredTenantId)
                            sessionTracker.trackTokenRefresh(currentStoredTenantId)
                            
                            val storedTenant = user.tenants.find { it.tenantId == currentStoredTenantId }
                            if (storedTenant != null) {
                                user.activeTenant = storedTenant
                            }
                        } else {
                            val apiTenantId = user.activeTenant.tenantId
                            credentialManager.setCurrentTenantId(apiTenantId)
                            credentialManager.save(CredentialKeys.REFRESH_TOKEN, data.refresh_token, apiTenantId)
                            credentialManager.save(CredentialKeys.ACCESS_TOKEN, data.access_token, apiTenantId)
                            sessionTracker.trackTokenRefresh(apiTenantId)
                        }
                    } else {
                        sessionTracker.trackTokenRefresh(null)
                    }
                    this.user.value = user
                    this.isAuthenticated.value = true
                    setOfflineMode(false)
                } else {
                    Log.w(TAG, "User is null after successful token refresh")
                    this.isAuthenticated.value = false
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to fetch user info after token refresh", e)
                this.isAuthenticated.value = false
                this.isLoading.value = true
            }
            
            try {
                refreshTokenTimer.cancelLastTimer()
                val decoded = JWTHelper.decode(data.access_token)
                if (decoded.exp > 0) {
                    val offset = decoded.exp.calculateTimerOffset()
                    refreshTokenTimer.scheduleTimer(offset)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to reschedule timer after refresh", e)
            }
            
            // Always set initializing to false after successful token refresh
            this.initializing.value = false
            this.isLoading.value = false
            
            return true
        } catch (e: Exception) {
            lastRefreshError = e
            throw e
        } finally {
            synchronized(sendRefreshLock) {
                refreshingInProgress = false
            }
            this.refreshingToken.value = false
        }
    }

    @Throws(IllegalArgumentException::class, IOException::class)
    fun sendRefreshToken(isManualCall: Boolean = false): Boolean {
        val source = if (isManualCall) {
            RefreshInvocationSource.MANUAL_USER
        } else {
            RefreshInvocationSource.INTERNAL_AUTO
        }
        return sendRefreshTokenInternal(source)
    }

    private fun maskToken(token: String?): String {
        if (token.isNullOrBlank()) return "<null>"
        val head = token.take(6)
        val tail = token.takeLast(4)
        return "$head…$tail"
    }

    private var lastRefreshError: Exception? = null

    private fun isNetworkError(): Boolean {
        return when (lastRefreshError) {
            is java.net.SocketTimeoutException,
            is java.net.ConnectException,
            is java.net.UnknownHostException,
            is IOException -> true
            is FailedToAuthenticateException -> false
            else -> false
        }
    }

    /** Transient failures where a second attempt after evicting the pool may succeed. */
    private fun isRetryableRefreshFailure(e: Exception): Boolean {
        return when (e) {
            is RefreshTokenRetryLaterException -> false
            is java.net.SocketTimeoutException,
            is java.net.ConnectException,
            is java.net.UnknownHostException,
            is IOException -> true
            is FailedToAuthenticateException -> false
            else -> false
        }
    }

    /** Re-arms the refresh timer after a failure that kept the session: 10s doubling to 5min, or Retry-After. */
    private fun scheduleRefreshRetry(failure: Exception?) {
        if (disableAutoRefresh) return
        val attempt = consecutiveRefreshRetries.incrementAndGet().coerceAtMost(6)
        val backoffMs = refreshRetryBaseDelayMs shl (attempt - 1)
        val retryAfterMs = (failure as? RefreshTokenRetryLaterException)?.retryAfterMillis ?: 0L
        val delayMs = maxOf(backoffMs.coerceAtMost(refreshRetryMaxDelayMs), retryAfterMs)
        Log.w(TAG, "Scheduling refresh retry in $delayMs ms (attempt $attempt)")
        refreshRetryNotBeforeMs = System.currentTimeMillis() + delayMs
        try {
            refreshTokenTimer.cancelLastTimer()
            refreshTokenTimer.scheduleTimer(delayMs)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to schedule refresh retry", e)
        }
    }

    private fun resetRefreshRetryBackoff() {
        consecutiveRefreshRetries.set(0)
        refreshRetryNotBeforeMs = 0L
    }

    internal fun evictSharedHttpConnectionPool() {
        api.evictIdleConnections()
    }

    internal fun applyOfflineUiAfterDefaultNetworkLost() {
        if (!enableOfflineMode) return
        if (refreshToken.value == null) return
        setOfflineMode(true)
    }

    /**
     * Checks if the current network quality is good enough for refresh token requests.
     * Uses NetworkGate to perform actual network quality testing.
     */
    private suspend fun isNetworkGood(): Boolean {
        return try {
            val isGood = networkGate.isNetworkLikelyGood(credentialManager.context)
            Log.d(TAG, "Network quality check: $isGood")
            isGood
        } catch (e: Exception) {
            Log.w(TAG, "Network quality check failed, assuming poor network", e)
            false
        }
    }
    
    /**
     * Synchronous version for compatibility
     */
    private fun isNetworkGoodSync(): Boolean {
        return try {
            val isGood = networkGate.isNetworkLikelyGood(credentialManager.context)
            Log.d(TAG, "Network quality check (sync): $isGood")
            isGood
        } catch (e: Exception) {
            Log.w(TAG, "Network quality check (sync) failed, assuming poor network", e)
            false
        }
    }

    @VisibleForTesting
    internal fun refreshTokenWhenNeeded() {
        if (disableAutoRefresh) {
            return
        }
        
        val accessToken = this.accessToken.value

        if (this.refreshToken.value == null) {
            return
        }

        refreshTokenTimer.cancelLastTimer()

        val pendingRetryWaitMs = refreshRetryNotBeforeMs - System.currentTimeMillis()
        if (pendingRetryWaitMs > 0) {
            refreshTokenTimer.scheduleTimer(pendingRetryWaitMs)
            return
        }
        val isRefreshRetryDue = refreshRetryNotBeforeMs > 0L

        if (accessToken == null) {
            // Check network quality before attempting refresh
            bgScope.launch {
                if (!isNetworkGood()) {
                    Log.w(TAG, "Network quality is poor, queuing refresh token request")
                    if (enableOfflineMode) {
                        setOfflineMode(true)
                        requestQueue.enqueue(
                            requestId = "refresh_token_no_access_${System.currentTimeMillis()}",
                            request = {
                                refreshIdempotent(
                                    source = RefreshInvocationSource.INTERNAL_AUTO,
                                    processQueueAfterSuccess = false
                                )
                            },
                            priority = RequestPriority.HIGH
                        )
                        startNetworkMonitoring()
                    }
                    return@launch
                }
                setOfflineMode(false)
                
                // when we have valid refreshToken without accessToken => failed to refresh in background
                refreshIdempotent(source = RefreshInvocationSource.INTERNAL_AUTO)
            }
            return
        }

        val decoded = JWTHelper.decode(accessToken)
        if (decoded.exp > 0) {
            val offset = decoded.exp.calculateTimerOffset()
            if (offset <= 0 || isRefreshRetryDue) {
                // Check network quality before attempting refresh
                bgScope.launch {
                    if (!isNetworkGood()) {
                        Log.w(TAG, "Network quality is poor, queuing refresh token request")
                        if (enableOfflineMode) {
                            setOfflineMode(true)
                            requestQueue.enqueue(
                                requestId = "refresh_token_expired_${System.currentTimeMillis()}",
                                request = {
                                    refreshIdempotent(
                                        source = RefreshInvocationSource.INTERNAL_AUTO,
                                        processQueueAfterSuccess = false
                                    )
                                },
                                priority = RequestPriority.HIGH
                            )
                            startNetworkMonitoring()
                        }
                        return@launch
                    }
                    setOfflineMode(false)
                    
                    refreshIdempotent(source = RefreshInvocationSource.INTERNAL_AUTO)
                }
            } else {
                refreshTokenTimer.scheduleTimer(offset)
            }
        }
    }

    /**
     * Handle social login callback from custom scheme or redirect URL
     * @param url The callback URL
     * @return URL to redirect to after successful callback processing, or null if failed
     */
    fun handleSocialLoginCallback(url: String): String? {  
        return try {
            val uri = Uri.parse(url)
            val host = uri.host
            val path = uri.path ?: ""
            
            // 1) Host must match Frontegg base URL host
            val baseUrl = storage.baseUrl
            val allowedHost = Uri.parse(baseUrl).host
            if (host != allowedHost) {
                Log.e(TAG, "Host mismatch: $host != $allowedHost")
                return null
            }
            
            // 2) Path: /oauth/account/redirect/android/{packageName}/{provider} or
            // /android/oauth/callback, either of which may sit behind the vendor's
            // public path prefix when Frontegg is exposed under one.
            val packageName = storage.packageName

            if (!Constants.isGeneratedCallbackPath(path, Constants.normalizedBasePath(baseUrl))) {
                Log.e(TAG, "Invalid callback path: $path")
                return null
            }
            
            if (packageName.isEmpty()) {
                Log.e(TAG, "Package name is empty")
                return null
            }
            
            // Extract query parameters
            val queryParams = mutableMapOf<String, String>()
            uri.queryParameterNames.forEach { key: String ->
                uri.getQueryParameter(key)?.let { value: String ->
                    queryParams[key] = value
                }
            }
            
            // Extract supported params
            val code = queryParams["code"]
            val idToken = queryParams["id_token"]
            val state = queryParams["state"]
            
            if (code.isNullOrEmpty() && idToken.isNullOrEmpty()) {
                Log.e(TAG, "No code or id_token in callback")
                return null
            }
            
            // Process state
            val processedState = if (!state.isNullOrEmpty()) {
                try {
                    val stateJson = JsonParser.parseString(state).asJsonObject
                    stateJson.remove("platform")
                    stateJson.remove("bundleId")
                    stateJson.toString()
                } catch (e: Exception) {
                    state // fallback if state is not valid JSON
                }
            } else {
                state
            }
            
            // Cancel current session if exists
            com.frontegg.android.utils.WebAuthenticator.getInstance().cancel()
            
            // Build query parameters (like Swift)
            val successQueryParams = mutableMapOf<String, String>()
            
            if (!code.isNullOrEmpty()) {
                successQueryParams["code"] = code
            }
            
            if (!idToken.isNullOrEmpty()) {
                successQueryParams["id_token"] = idToken
            }
            
            val redirectUri = defaultRedirectUri()
            // Encode redirectUri like iOS: allow only alphanumerics
            val alphaNum = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
            successQueryParams["redirectUri"] = android.net.Uri.encode(redirectUri, alphaNum)
            
            if (!processedState.isNullOrEmpty()) {
                val alphaNumState = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
                successQueryParams["state"] = android.net.Uri.encode(processedState, alphaNumState)
            }
            
            // Build query string safely (like Swift)
            val queryString = successQueryParams.entries.joinToString("&") { (key, value) ->
                "$key=$value"
            }
            
            val finalUrl = "${storage.baseUrl}/oauth/account/social/success?$queryString"
            
            return finalUrl
            
        } catch (e: Exception) {
            Log.e(TAG, "Failed to handle social login callback", e)
            null
        }
    }

    /**
     * Login with social login provider
     */
    suspend fun loginWithSocialLoginProvider(
        activity: Activity,
        provider: com.frontegg.android.models.SocialLoginProvider,
        action: com.frontegg.android.models.SocialLoginAction = com.frontegg.android.models.SocialLoginAction.LOGIN,
        ephemeralSession: Boolean? = true
    ) {
        
        
        try {
            val urlGenerator = com.frontegg.android.utils.SocialLoginUrlGenerator.getInstance()
            val authURL = urlGenerator.authorizeURL(activity, provider, action)
            
            if (authURL == null) {
                Log.e(TAG, "Failed to generate auth URL for provider: ${provider.value}")
                return
            }

            val webAuthenticator = com.frontegg.android.utils.WebAuthenticator.getInstance()
            webAuthenticator.start(activity, authURL, ephemeralSession ?: true) { callbackURL, error ->
                if (error != null) {
                    Log.e(TAG, "Social login error: ${error.message}")
                } else if (callbackURL != null) {
                    
                    
                    // Handle the callback
                    val redirectURL = handleSocialLoginCallback(callbackURL)
                    if (redirectURL != null && webview != null) {
                        webview?.loadUrl(redirectURL, AppIdHeaderHelper.getHeaders())
                    }
                } else {
                    Log.i(TAG, "Social login callback invoked with no URL and no error")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start social login for provider: ${provider.value}", e)
        }
    }

    /**
     * Get social login configuration
     */
    suspend fun getSocialLoginConfig(): com.frontegg.android.models.SocialLoginConfig {
        return try {
            api.getSocialLoginConfig()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get social login config", e)
            throw e
        }
    }

    /**
     * Get feature flags
     */
    suspend fun getFeatureFlags(): String {
        return try {
            api.getFeatureFlags()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get feature flags", e)
            throw e
        }
    }

    /**
     * Get default redirect URI for social logins
     * @return Social login redirect URI: /oauth/account/social/success
     */
    fun defaultSocialLoginRedirectUri(): String {
        val baseUrl = storage.baseUrl
        val baseRedirectUri = "$baseUrl/oauth/account/social/success"
        // Return raw; encoding is applied where used as query param
        return baseRedirectUri
    }

    /**
     * Get default redirect URI for OAuth flows
     * @return OAuth redirect URI: /oauth/account/redirect/android/{packageName}
     */
    fun defaultRedirectUri(): String {
        val baseUrl = storage.baseUrl
        val packageName = storage.packageName
        // Always the App-Link form, regardless of useAssetsLinks: social login
        // appends /{provider} to this and needs an https URL the browser can follow,
        // not a custom scheme. Built from the whole base URL, so a vendor's public
        // path prefix is already carried through.
        val baseRedirectUri = "$baseUrl/oauth/account/redirect/android/$packageName"
        // Return raw; encoding is applied where used as query param
        return baseRedirectUri
    }

}