package com.frontegg.android.services

import kotlin.jvm.Throws
import android.util.Log
import com.frontegg.android.BuildConfig
import com.frontegg.android.dpop.DPoPInterceptor
import com.frontegg.android.dpop.DPoPProvider
import com.frontegg.android.exceptions.CookieNotFoundException
import com.frontegg.android.exceptions.FailedToAuthenticateException
import com.frontegg.android.exceptions.FailedToAuthenticatePasskeysException
import com.frontegg.android.exceptions.FailedToRegisterWebAuthnDevice
import com.frontegg.android.exceptions.MfaRequiredException
import com.frontegg.android.exceptions.NotAuthenticatedException
import com.frontegg.android.exceptions.RefreshTokenRetryLaterException
import com.frontegg.android.integrity.DeviceIntegrityInterceptor
import com.frontegg.android.models.AuthResponse
import com.frontegg.android.models.EntitlementState
import com.frontegg.android.models.SocialLoginConfig
import com.frontegg.android.models.SocialLoginOption
import com.frontegg.android.models.SocialLoginPostLoginRequest
import com.frontegg.android.models.SocialLoginProvider
import com.frontegg.android.models.User
import com.frontegg.android.models.UserSession
import com.frontegg.android.models.WebAuthnAssertionRequest
import com.frontegg.android.models.WebAuthnRegistrationRequest
import com.frontegg.android.utils.ApiConstants
import com.frontegg.android.utils.CredentialKeys
import com.frontegg.android.utils.JWTHelper
import com.frontegg.android.utils.SentryHelper
import com.frontegg.android.utils.TraceIdLogger
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.google.gson.reflect.TypeToken
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Headers
import okhttp3.Headers.Companion.toHeaders
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

open class Api(
    private var credentialManager: CredentialManager
) {
    private val sentryInterceptor = Interceptor { chain ->
        val request = chain.request()
        val method = request.method
        val url = request.url
        val urlNoQuery = url.newBuilder().query(null).build()
        val path = urlNoQuery.encodedPath

        try {
            val response = chain.proceed(request)

            // Trace ID breadcrumb + local file (mirrors iOS TraceIdLogger)
            TraceIdLogger.extractAndLogTraceId(response)

            val statusCode = response.code
            val level = if (statusCode in 200..299) io.sentry.SentryLevel.INFO else io.sentry.SentryLevel.WARNING
            SentryHelper.addBreadcrumb(
                message = "$method $path",
                category = "http",
                level = level,
                data = mapOf(
                    "method" to method,
                    "host" to url.host,
                    "path" to path,
                    "status_code" to statusCode,
                )
            )

            response
        } catch (t: Throwable) {
            SentryHelper.addBreadcrumb(
                message = "$method $path failed",
                category = "http",
                level = io.sentry.SentryLevel.WARNING,
                data = mapOf(
                    "method" to method,
                    "host" to url.host,
                    "path" to path,
                    "error" to (t.message ?: t.javaClass.simpleName),
                )
            )
            SentryHelper.logError(
                t,
                context = mapOf(
                    "http" to mapOf(
                        "method" to method,
                        "host" to url.host,
                        "path" to path,
                    )
                )
            )
            throw t
        }
    }

    private var httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS) // For slow networks (EDGE)
        .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)   // For slow networks (EDGE)
        .writeTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .addInterceptor(sentryInterceptor)
        // Integrity runs outside DPoP so a nonce retry reuses the attested request instead of attesting again.
        .addInterceptor(DeviceIntegrityInterceptor(baseUrlProvider = { baseUrl }))
        .addInterceptor(DPoPInterceptor(baseUrlProvider = { baseUrl }))
        .build()

    /**
     * Closes idle pooled connections. Call when the default network is lost or before a
     * reconnect refresh so OkHttp does not reuse a broken HTTP/2 socket from the shared pool.
     */
    fun evictIdleConnections() {
        httpClient.connectionPool.evictAll()
    }
    private val storage = StorageProvider.getInnerStorage()
    private val baseUrl: String
        get() {
            val direct = storage.baseUrl
            if (direct.isNotBlank()) return direct
            val fromSelected = storage.selectedRegion?.baseUrl
            if (!fromSelected.isNullOrBlank()) return fromSelected
            return storage.regions.firstOrNull()?.baseUrl ?: ""
        }

    /**
     * Get the base URL for network probing
     */
    fun getServerUrl(): String = baseUrl
    private val clientId: String
        get() {
            val direct = storage.clientId
            if (direct.isNotBlank()) return direct
            val fromSelected = storage.selectedRegion?.clientId
            if (!fromSelected.isNullOrBlank()) return fromSelected
            return storage.regions.firstOrNull()?.clientId ?: ""
        }
    private val applicationId: String?
        get() = storage.applicationId?.takeIf { it.isNotBlank() }

    private fun refreshCookieName(): String {
        val clientIdWithoutFirstDash = clientId.replaceFirst("-", "")
        return "fe_refresh_$clientIdWithoutFirstDash"
    }
    private fun deviceCookieName(): String = "fe_device_${clientId}".replace("-", "")

    companion object {
        val TAG: String = Api::class.java.simpleName
    }

    private fun prepareHeaders(
        additionalHeaders: Map<String, String> = mapOf(),
        accessTokenOverride: String? = null
    ): Headers {
        val headers: MutableMap<String, String> = mutableMapOf(
            Pair("Content-Type", "application/json"),
            Pair("Accept", "application/json"),
            Pair("Origin", this.baseUrl)
        )
        val applicationId = this.applicationId
        if (applicationId != null) {
            headers["frontegg-requested-application-id"] = applicationId
        }
        additionalHeaders.forEach { headers[it.key] = it.value }
        val accessToken = accessTokenOverride ?: this.credentialManager.get(CredentialKeys.ACCESS_TOKEN)
        if (accessToken != null) {
            headers["Authorization"] = "Bearer $accessToken"
        }
        return headers.toHeaders()
    }

    private fun buildPostRequestWithTimeout(
        path: String,
        data: JsonObject?,
        timeoutMs: Int,
        connectionPool: ConnectionPool,
        additionalHeaders: Map<String, String> = mapOf()
    ): Call {
        val url = "${this.baseUrl}/$path".toHttpUrl()
        val requestBuilder = Request.Builder()
        val bodyRequest =
            data?.toString()?.toRequestBody("application/json; charset=utf-8".toMediaType())
        val headers = this.prepareHeaders(additionalHeaders)

        requestBuilder.method("POST", bodyRequest)
        requestBuilder.headers(headers)
        requestBuilder.url(url)

        val client = httpClient.newBuilder()
            .connectTimeout(timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
            .connectionPool(connectionPool)
            .build()

        val request = requestBuilder.build()
        return client.newCall(request)
    }

    private fun buildPostRequest(
        path: String,
        data: JsonObject?,
        additionalHeaders: Map<String, String> = mapOf()
    ): Call {
        val url = "${this.baseUrl}/$path".toHttpUrl()
        val requestBuilder = Request.Builder()
        val bodyRequest =
            data?.toString()?.toRequestBody("application/json; charset=utf-8".toMediaType())
        val headers = this.prepareHeaders(additionalHeaders)

        requestBuilder.method("POST", bodyRequest)
        requestBuilder.headers(headers)
        requestBuilder.url(url)

        val request = requestBuilder.build()
        return this.httpClient.newCall(request)
    }

    private fun buildPutRequest(
        path: String,
        data: JsonObject,
        additionalHeaders: Map<String, String> = mapOf()
    ): Call {
        val url = "${this.baseUrl}/$path".toHttpUrl()
        val requestBuilder = Request.Builder()
        val bodyRequest =
            data.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val headers = this.prepareHeaders(additionalHeaders)

        requestBuilder.method("PUT", bodyRequest)
        requestBuilder.headers(headers)
        requestBuilder.url(url)

        val request = requestBuilder.build()
        return this.httpClient.newCall(request)
    }

    private fun buildDeleteRequest(url: HttpUrl, accessTokenOverride: String? = null): Call {
        val request = Request.Builder()
            .method("DELETE", null)
            .headers(this.prepareHeaders(accessTokenOverride = accessTokenOverride))
            .url(url)
            .build()
        return this.httpClient.newCall(request)
    }

    private fun buildGetRequest(path: String, accessTokenOverride: String? = null): Call {
        val url = if (path.startsWith("http")) {
            path.toHttpUrl()
        } else {
            "$baseUrl/$path".toHttpUrl()
        }
        val requestBuilder = Request.Builder()
        val headers = prepareHeaders(accessTokenOverride = accessTokenOverride)
        requestBuilder.method("GET", null)
        requestBuilder.headers(headers)
        requestBuilder.url(url)
        val request = requestBuilder.build()
        return this.httpClient.newCall(request)
    }

    private fun buildGetRequestWithTimeout(path: String, timeoutMs: Long): Call {
        val url = if (path.startsWith("http")) {
            path.toHttpUrl()
        } else {
            "$baseUrl/$path".toHttpUrl()
        }
        val requestBuilder = Request.Builder()
        val headers = prepareHeaders()

        requestBuilder.method("GET", null)
        requestBuilder.headers(headers)
        requestBuilder.url(url)

        val request = requestBuilder.build()
        
        // Create client with increased timeout
        val clientWithTimeout = httpClient.newBuilder()
            .connectTimeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            .build()
            
        return clientWithTimeout.newCall(request)
    }


    @Throws(IllegalArgumentException::class, IOException::class)
    fun me(): User? {
        val meCall = buildGetRequestWithTimeout(ApiConstants.me, 120000)
        val meResponse = meCall.execute()
        val tenantsCall = buildGetRequestWithTimeout(ApiConstants.tenants, 120000)
        val tenantsResponse = tenantsCall.execute()

        if (meResponse.isSuccessful && tenantsResponse.isSuccessful) {
            // Parsing JSON strings into JsonObject
            val gson = Gson()
            val mapType = object : TypeToken<MutableMap<String, Any>>() {}.type

            val meJsonStr = meResponse.body!!.string()
            val tenantsJsonStr = tenantsResponse.body!!.string()

            Log.d(TAG, "api.me() successful - me length: ${meJsonStr.length}, tenants length: ${tenantsJsonStr.length}")

            val meJson: MutableMap<String, Any> = gson.fromJson(meJsonStr, mapType)
            val tenantsJson: MutableMap<String, Any> = gson.fromJson(tenantsJsonStr, mapType)

            meJson["tenants"] = tenantsJson["tenants"] as Any
            meJson["activeTenant"] = tenantsJson["activeTenant"] as Any

            val merged = Gson().toJson(meJson)
            val user = Gson().fromJson(merged, User::class.java)
            Log.d(TAG, "api.me() returning user: ${user != null}")
            return user
        } else {
            Log.w(TAG, "api.me() failed - me: ${meResponse.code} ${meResponse.message}, tenants: ${tenantsResponse.code} ${tenantsResponse.message}")
        }

        return null
    }

    fun getUserEntitlements(accessTokenOverride: String? = null): EntitlementState? {
        val call = buildGetRequest(ApiConstants.userEntitlements, accessTokenOverride)
        val response = try {
            call.execute()
        } catch (e: IOException) {
            Log.w(TAG, "getUserEntitlements failed: ${e.javaClass.simpleName}")
            return null
        }
        if (!response.isSuccessful) {
            Log.w(TAG, "getUserEntitlements failed: ${response.code}")
            return null
        }
        val body = response.body?.string() ?: return null
        return try {
            val json = JsonParser.parseString(body).asJsonObject

            // Parse the full UserEntitlementsContext (features w/ planIds/expireTime/
            // linkedPermissions/featureFlag, plans, permissions). Pre-fix the SDK
            // only kept the feature keys + truthy permissions and threw away
            // everything needed to make an actual entitlement decision (FR-24821).
            val context = com.frontegg.android.entitlements.UserEntitlementsParser.parse(json)

            // Diagnostic logging for entitlement decisions (FR-24821 triage). Gated behind
            // BuildConfig.DEBUG and reduced to structural shape only — the full raw response
            // body is never logged, as it carries sensitive entitlement data to device logs
            // (FR-25935).
            if (BuildConfig.DEBUG) {
                Log.d(
                    TAG,
                    "[ENT-DEBUG] Parsed context — features: ${context.features.size}, plans: ${context.plans.size}, permissions: ${context.permissions.size}"
                )
                for ((key, detail) in context.features) {
                    val planIdsStr = if (detail.planIds.isEmpty()) "[]" else "[${detail.planIds.joinToString(",")}]"
                    val expireStr = detail.expireTime?.toString() ?: "null"
                    val flagStr = detail.featureFlag?.let {
                        "on=${it.on} off=${it.offTreatment.wire} default=${it.defaultTreatment.wire} rules=${it.rules?.size ?: 0}"
                    } ?: "null"
                    Log.d(
                        TAG,
                        "[ENT-DEBUG]   feature[$key]: planIds=$planIdsStr expireTime=$expireStr featureFlag=$flagStr linkedPermissions=${detail.linkedPermissions}"
                    )
                }
                for ((key, plan) in context.plans) {
                    Log.d(
                        TAG,
                        "[ENT-DEBUG]   plan[$key]: defaultTreatment=${plan.defaultTreatment.wire} rules=${plan.rules?.size ?: 0}"
                    )
                }
            }

            // Keep populating featureKeys/permissionKeys for backwards compat with
            // host apps that read them off auth.entitlements.state (the embedded
            // demo's "Cached: N feature(s), M permission(s)" summary uses them).
            // featureKeys is the catalog of feature keys seen in the response —
            // matches the pre-fix population semantics. permissionKeys is the set
            // of permission keys with value=true.
            val featureKeys = context.features.keys.toSet()
            val permissionKeys = context.permissions
                .filterValues { it }
                .keys
                .toSet()

            EntitlementState(
                featureKeys = featureKeys,
                permissionKeys = permissionKeys,
                context = context
            )
        } catch (e: Exception) {
            Log.w(TAG, "getUserEntitlements parse error", e)
            null
        }
    }

    @Throws(IllegalArgumentException::class, IOException::class, FailedToAuthenticateException::class)
    fun refreshToken(refreshToken: String): AuthResponse {
        Log.d(TAG, "Starting refresh token request")
        val body = JsonObject()
        body.addProperty("grant_type", "refresh_token")
        body.addProperty("refresh_token", refreshToken)

        // A dedicated pool keeps other callers' evictions away from the refresh connection.
        val refreshConnectionPool = ConnectionPool()
        try {
            // Use reasonable timeout for refresh token (30 seconds)
            val call = buildPostRequestWithTimeout(ApiConstants.refreshToken, body, 30000, refreshConnectionPool)

            Log.d(TAG, "Executing refresh token request...")
            val response = call.execute()
            Log.d(TAG, "Refresh token response received: code=${response.code}")
            return readRefreshResponse(response)
        } finally {
            refreshConnectionPool.evictAll()
        }
    }

    @Throws(IOException::class, FailedToAuthenticateException::class)
    private fun readRefreshResponse(response: Response): AuthResponse {
        if (response.isSuccessful) {
            val responseBody = response.body!!.string()
            Log.d(TAG, "Refresh token successful, parsing response")
            return Gson().fromJson(responseBody, AuthResponse::class.java)
        }
        
        val errorBody = response.body?.string() ?: "Unknown error occurred"
        // An unmet DPoP nonce challenge rejects the proof, not the refresh token, so the refresh is retried.
        if (isUnmetDPoPNonceChallenge(response, errorBody)) {
            throw IOException("Refresh token DPoP nonce challenge unmet: ${response.code} - $errorBody")
        }

        // Handle 401 specifically like Swift version
        if (response.code == 401) {
            Log.e(TAG, "failed to refresh token, error: $errorBody")
            throw FailedToAuthenticateException(
                response.headers,
                "Refresh token failed: 401 - $errorBody"
            )
        }

        // Handle other errors
        Log.e(TAG, "Refresh token failed: code=${response.code}, body=$errorBody")
        // 408, 429 and 5xx are transient: IOException keeps the credentials and retries.
        if (response.code == 408 || response.code == 429) {
            throw RefreshTokenRetryLaterException(
                statusCode = response.code,
                retryAfterMillis = response.header("Retry-After")?.trim()?.toLongOrNull()?.times(1000),
                message = "Refresh token retry later: ${response.code} - $errorBody"
            )
        }
        if (response.code in 500..599) {
            throw IOException("Refresh token transient server error: ${response.code} - $errorBody")
        }
        throw FailedToAuthenticateException(
            response.headers,
            "Refresh token failed: ${response.code} - $errorBody"
        )
    }

    private fun isUnmetDPoPNonceChallenge(response: Response, errorBody: String): Boolean =
        DPoPProvider.isEnabled &&
            DPoPInterceptor.isNonceChallenge(response.code, response.header("WWW-Authenticate"), errorBody)

    @Throws(IllegalArgumentException::class, IOException::class)
    fun exchangeToken(
        code: String, redirectUrl: String, codeVerifier: String
    ): AuthResponse? {

        val body = JsonObject()
        body.addProperty("code", code)
        body.addProperty("redirect_uri", redirectUrl)
        body.addProperty("code_verifier", codeVerifier)
        body.addProperty("grant_type", "authorization_code")


        val call = buildPostRequest(ApiConstants.exchangeToken, body)
        val response = call.execute()
        response.use { // Ensure body is closed to avoid connection leaks
            if (it.isSuccessful) {
                return Gson().fromJson(it.body!!.string(), AuthResponse::class.java)
            } else {
                val errorBody = it.body?.string()
                Log.e(TAG, "exchangeToken failed: code=${it.code}, body=$errorBody")
                return null
            }
        }
    }

    @Throws(IllegalArgumentException::class, IOException::class, FailedToAuthenticateException::class)
    fun authorizeWithTokens(
        refreshToken: String,
        deviceTokenCookie: String?,
    ): AuthResponse {
        // Format refresh token cookie
        val refreshTokenCookie = "${refreshCookieName()}=$refreshToken"
        val deviceCookieFormatted = if (!deviceTokenCookie.isNullOrBlank()) "${deviceCookieName()}=$deviceTokenCookie" else ""

        try {
            // Call silentHostedLoginRefreshToken
            return silentHostedLoginRefreshToken(refreshTokenCookie, deviceCookieFormatted)
        } catch (e: FailedToAuthenticateException) {
            // Log and rethrow for handling at a higher level
            Log.e(TAG, "Failed to authorize with tokens: ${e.message}")
            throw e
        }
    }

    fun logout(refreshToken: String) {
        try {
            val cookieName = refreshCookieName()
            val cookieValue = "$cookieName=$refreshToken"
            
            Log.d(TAG, "Logging out with cookie: $cookieName=***")

            val call = buildPostRequest(
                ApiConstants.logout, JsonObject(), mapOf(
                    Pair("cookie", cookieValue),
                    Pair("accept", "*/*"),
                    Pair("content-type", "application/json"),
                    Pair("origin", baseUrl),
                    Pair("referer", "$baseUrl/oauth/account/logout")
                )
            )
            val res = call.execute()

            Log.d(TAG, "logged out, ${res.body?.string()}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to logout user", e)
        }
    }

    @Throws(IllegalArgumentException::class, IOException::class)
    fun switchTenant(tenantId: String) {
        val data = JsonObject()
        data.addProperty("tenantId", tenantId)
        val call = buildPutRequest(ApiConstants.switchTenant, data)
        call.execute()
    }

    @Throws(CookieNotFoundException::class)
    private fun getSetCookieValue(prefix: String, response: Response): String {

        val cookies = response.headers("set-cookie")
        val prefixedCookie = cookies.find { cookie ->
            cookie.startsWith(prefix)
        } ?: throw CookieNotFoundException(prefix)

        return prefixedCookie.split(';')[0]
    }

    @Throws(IllegalArgumentException::class, IOException::class, FailedToAuthenticateException::class, CookieNotFoundException::class)
    fun webAuthnPrelogin(): WebAuthnAssertionRequest {

        val call = buildPostRequest(ApiConstants.webauthnPrelogin, JsonObject())
        val response = call.execute()
        val body = response.body

        if (!response.isSuccessful || body == null) {
            throw FailedToAuthenticateException(
                response.headers,
                body?.string() ?: "Unknown error occurred"
            )
        }

        val gson = Gson()
        val mapType = object : TypeToken<MutableMap<String, Any>>() {}.type
        val jsonRequest: MutableMap<String, Any> = gson.fromJson(response.body!!.string(), mapType)
        val requestOptions = jsonRequest["options"]

        val webAuthnCookie = getSetCookieValue("fe_webauthn_", response)

        return WebAuthnAssertionRequest(
            webAuthnCookie, gson.toJson(requestOptions)
        )
    }

    @Throws(
        IllegalArgumentException::class,
        IOException::class,
        FailedToAuthenticatePasskeysException::class,
        CookieNotFoundException::class,
        MfaRequiredException::class,
    )
    fun webAuthnPostlogin(sessionCookie: String, challengeResponse: String): AuthResponse {

        val gson = Gson()
        val mapType = object : TypeToken<MutableMap<String, Any>>() {}.type
        val jsonRequest: MutableMap<String, Any> = gson.fromJson(challengeResponse, mapType)
        val jsonObject = gson.toJsonTree(jsonRequest).asJsonObject

        val call = buildPostRequest(
            ApiConstants.webauthnPostlogin, jsonObject, mapOf(
                "cookie" to sessionCookie,
            )
        )
        val response = call.execute()
        val body = response.body
        if (!response.isSuccessful || body == null) {
            throw FailedToAuthenticatePasskeysException(response.message)
        }

        throwIfMfaRequired(body.string())

        val refreshToken = getSetCookieValue("fe_refresh_", response)
        val deviceId = getSetCookieValue("fe_device_", response)

        return silentHostedLoginRefreshToken(refreshToken, deviceId)
    }


    @Throws(IllegalArgumentException::class, IOException::class, FailedToAuthenticateException::class, CookieNotFoundException::class)
    fun getWebAuthnRegisterChallenge(): WebAuthnRegistrationRequest {
        val accessToken = this.credentialManager.get(CredentialKeys.ACCESS_TOKEN)
        if (accessToken == null) {
            throw NotAuthenticatedException()
        }

        val call = buildPostRequest(ApiConstants.registerWebauthnDevice, JsonObject())
        val response = call.execute()
        val body = response.body

        if (!response.isSuccessful || body == null) {
            throw FailedToAuthenticateException(
                response.headers,
                body?.string() ?: "Unknown error occurred"
            )
        }


        val gson = Gson()
        val mapType = object : TypeToken<MutableMap<String, Any>>() {}.type
        val jsonRequest: MutableMap<String, Any> = gson.fromJson(response.body!!.string(), mapType)
        val requestOptions = jsonRequest["options"]

        val webAuthnCookie = getSetCookieValue("fe_webauthn_", response)

        return WebAuthnRegistrationRequest(
            webAuthnCookie, gson.toJson(requestOptions)
        )
    }

    @Throws(IllegalArgumentException::class, IOException::class, FailedToRegisterWebAuthnDevice::class, NotAuthenticatedException::class)
    fun verifyWebAuthnDevice(
        sessionCookie: String,
        challengeResponse: String
    ) {
        this.credentialManager.get(CredentialKeys.ACCESS_TOKEN) ?: throw NotAuthenticatedException()

        val gson = Gson()
        val mapType = object : TypeToken<MutableMap<String, Any>>() {}.type
        val jsonRequest: MutableMap<String, Any> = gson.fromJson(challengeResponse, mapType)
        val jsonObject = gson.toJsonTree(jsonRequest).asJsonObject


        val call = buildPostRequest(
            ApiConstants.verifyWebauthnDevice, jsonObject, mapOf(
                "cookie" to sessionCookie
            )
        )
        val response = call.execute()
        val body = response.body

        if (!response.isSuccessful || body == null) {
            throw FailedToRegisterWebAuthnDevice(
                response.headers,
                body?.string() ?: "Unknown error occurred"
            )
        }
    }

    @Throws(IllegalArgumentException::class, IOException::class, FailedToAuthenticateException::class)
    private fun silentHostedLoginRefreshToken(
        refreshTokenCookie: String,
        deviceIdCookie: String
    ): AuthResponse {

        val call = buildPostRequest(
            ApiConstants.silentRefreshToken, JsonObject(), mapOf(
                "cookie" to "${refreshTokenCookie};${deviceIdCookie}"
            )
        )
        val response = call.execute()

        val body = response.body
        if (!response.isSuccessful || body == null) {
            throw FailedToAuthenticateException(
                response.headers,
                body?.string() ?: "Unknown error occurred"
            )
        }
        return Gson().fromJson(response.body!!.string(), AuthResponse::class.java)
    }

    @Throws(
        IllegalArgumentException::class,
        IOException::class,
        FailedToAuthenticateException::class,
        MfaRequiredException::class
    )
    fun socialLoginPostLogin(
        provider: String,
        request: SocialLoginPostLoginRequest
    ): AuthResponse {
        val gson = Gson()
        val jsonObject = gson.toJsonTree(request).asJsonObject

        val endpoint = ApiConstants.socialLoginPostLogin.replace("{provider}", provider)
        val call = buildPostRequest(endpoint, jsonObject)
        val response = call.execute()

        val body = response.body
        if (!response.isSuccessful || body == null) {
            throw FailedToAuthenticateException(
                response.headers,
                body?.string() ?: "Unknown error occurred"
            )
        }
        val responseBody = body.string()
        throwIfMfaRequired(responseBody)
        return gson.fromJson(responseBody, AuthResponse::class.java)
    }

    @Throws(
        IllegalArgumentException::class,
        IOException::class,
        FailedToAuthenticateException::class,
        CookieNotFoundException::class,
        MfaRequiredException::class
    )
    fun googleSsoPostLogin(idToken: String, redirectUri: String): AuthResponse {
        val query = "id_token=${URLEncoder.encode(idToken, "UTF-8")}" +
            "&redirectUri=${URLEncoder.encode(redirectUri, "UTF-8")}"
        val call = buildPostRequest("${ApiConstants.googleSsoPostLogin}?$query", JsonObject())
        val response = call.execute()

        val body = response.body
        if (!response.isSuccessful || body == null) {
            throw FailedToAuthenticateException(
                response.headers,
                body?.string() ?: "Unknown error occurred"
            )
        }
        throwIfMfaRequired(body.string())

        val refreshToken = getSetCookieValue("fe_refresh_", response)
        val deviceId = try {
            getSetCookieValue("fe_device_", response)
        } catch (e: CookieNotFoundException) {
            ""
        }
        return silentHostedLoginRefreshToken(refreshToken, deviceId)
    }

    @Throws(IllegalArgumentException::class, IOException::class, FailedToAuthenticateException::class)
    fun getGoogleSocialLoginOption(): SocialLoginOption? = getSocialLoginConfig().google

    @Throws(MfaRequiredException::class)
    private fun throwIfMfaRequired(responseBody: String) {
        val response = JsonParser.parseString(responseBody)
        val mfaRequired = response.isJsonObject &&
            response.asJsonObject.get("mfaRequired")?.takeIf { it.isJsonPrimitive }?.asBoolean == true
        if (mfaRequired) {
            throw MfaRequiredException(responseBody)
        }
    }

    @Throws(IllegalArgumentException::class, IOException::class, FailedToAuthenticateException::class)
    fun getSocialLoginConfig(): SocialLoginConfig {
        buildGetRequest(ApiConstants.socialLoginProviders).execute().use { response ->
            val body = response.body?.string()
            if (!response.isSuccessful || body == null) {
                throw FailedToAuthenticateException(response.headers, body ?: "Unknown error occurred")
            }
            val providers = Gson().fromJson(body, Array<SocialLoginOption>::class.java).orEmpty()
            fun option(provider: SocialLoginProvider) =
                providers.firstOrNull { it.type.equals(provider.value, ignoreCase = true) }
            return SocialLoginConfig(
                facebook = option(SocialLoginProvider.FACEBOOK),
                google = option(SocialLoginProvider.GOOGLE),
                microsoft = option(SocialLoginProvider.MICROSOFT),
                github = option(SocialLoginProvider.GITHUB),
                slack = option(SocialLoginProvider.SLACK),
                apple = option(SocialLoginProvider.APPLE),
                linkedin = option(SocialLoginProvider.LINKEDIN)
            )
        }
    }

    @Throws(IllegalArgumentException::class, IOException::class, FailedToAuthenticateException::class)
    fun getFeatureFlags(): String {
        val call = buildGetRequest("identity/resources/auth/v1/feature-flags")
        val response = call.execute()

        val body = response.body
        if (!response.isSuccessful || body == null) {
            throw FailedToAuthenticateException(
                response.headers,
                body?.string() ?: "Unknown error occurred"
            )
        }
        return response.body!!.string()
    }

    @Throws(IllegalArgumentException::class, IOException::class, FailedToAuthenticateException::class)
    fun getUserSessions(accessTokenOverride: String? = null): List<UserSession> {
        buildGetRequest(ApiConstants.userSessions, accessTokenOverride).execute().use { response ->
            val body = response.body?.string()
            if (!response.isSuccessful || body == null) {
                throw FailedToAuthenticateException(response.headers, body ?: "Unknown error occurred")
            }
            return try {
                parseUserSessions(body, currentSessionId(accessTokenOverride))
            } catch (e: JsonParseException) {
                throw IOException("The sessions response is not JSON", e)
            }
        }
    }

    @Throws(IllegalArgumentException::class, IOException::class, FailedToAuthenticateException::class)
    fun revokeUserSession(sessionId: String, accessTokenOverride: String? = null) {
        val sessionUrl = "$baseUrl/${ApiConstants.userSessions}".toHttpUrl()
            .newBuilder()
            .addPathSegment(sessionId)
            .build()
        buildDeleteRequest(sessionUrl, accessTokenOverride).execute().use { response ->
            val alreadyRevoked = response.code == HttpURLConnection.HTTP_NOT_FOUND
            if (!response.isSuccessful && !alreadyRevoked) {
                throw FailedToAuthenticateException(
                    response.headers,
                    response.body?.string() ?: "Unknown error occurred"
                )
            }
        }
    }

    private fun currentSessionId(accessTokenOverride: String?): String? =
        (accessTokenOverride ?: credentialManager.get(CredentialKeys.ACCESS_TOKEN))
            ?.let { JWTHelper.decodeClaims(it)["sid"] as? String }

    @Throws(IOException::class)
    private fun parseUserSessions(body: String, currentSessionId: String?): List<UserSession> {
        val root = JsonParser.parseString(body)
        val sessions = when {
            root.isJsonArray -> root.asJsonArray
            root.isJsonObject && root.asJsonObject.get("items")?.isJsonArray == true ->
                root.asJsonObject.getAsJsonArray("items")
            else -> throw IOException("The sessions response is neither a list nor an items envelope")
        }
        val parsedSessions = sessions
            .filter { it.isJsonObject }
            .mapNotNull { element ->
                val session = element.asJsonObject
                val id = session.primitiveOrNull("id")?.asString ?: return@mapNotNull null
                UserSession(
                    id = id,
                    userAgent = session.primitiveOrNull("userAgent")?.asString,
                    ipAddress = session.primitiveOrNull("ipAddress")?.asString,
                    createdAt = session.primitiveOrNull("createdAt")?.asString,
                    current = session.primitiveOrNull("current")?.takeIf { it.isBoolean }?.asBoolean == true,
                )
            }
        if (parsedSessions.any { it.current }) return parsedSessions
        return parsedSessions.map { if (it.id == currentSessionId) it.copy(current = true) else it }
    }

    private fun JsonObject.primitiveOrNull(key: String): JsonPrimitive? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
}
