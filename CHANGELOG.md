## v1.3.48
Removes the workflows that start E2E runs in a separate repository. The SDK's E2E coverage is the mock-server suite in the Demo Embedded E2E workflow, which is unchanged.

- Remove the manual trigger workflow and the shared `trigger-e2e-test` action
- Remove the trigger step that ran after the release PR is created, and the commit SHA output only it used
- Remove `onUITestsStart`, whose only job was already disabled

No SDK code changes.

## Test plan

- [x] All workflow files parse, and nothing references the removed files
- [x] No required status check on `master` depends on the removed workflows
- [ ] Demo Embedded E2E passes on this PR
- [ ] The release PR is still created after merge

🤖 Generated with [Claude Code](https://claude.com/claude-code)
- Fixed Built-in Authenticator and Security Key MFA, and security key quick login, in the embedded login. The SDK dropped the ID of the user's enrolled credential when passing the request to Credential Manager, so Android could not find the credential. Login with the Passkeys button was not affected.
- Fixed two overlapping passkey prompts failing the login or crashing the app. The SDK now also refuses a second passkey setup while one is open.
- Made E2E demo app crashes in CI much rarer. They failed up to 13 of 30 shards on their first attempt, and now fail 0 to 2. CI no longer caches the emulator.

## Cause

### Missing credential ID

The JavaScript hook in `PasskeyWebListener` base64url-encoded `challenge` but not `allowCredentials[].id`. The login box passes those IDs as `ArrayBuffer`s, which `JSON.stringify` turns into `{}`. The hook now encodes them too.

The Passkeys button sends no `allowCredentials`, so its request is unchanged. `excludeCredentials` in the `create` hook has the same gap, but the login box never sends IDs there, so it is left alone.

### Overlapping prompts

When the login box remembers the last MFA factor and it is the user's only one, it starts two prompts. The hook kept only the second prompt's callbacks, and the native side sent both answers through one shared reply channel. The login failed, and a second failure crashed the app. The hook now refuses a second `get` or `create` while one is open, as browsers do, and the native side answers each request on its own channel. It also cancels an open request when the WebView navigates, so an old prompt cannot block the next page.

### E2E crashes

Android kills an app that is using a Play services provider when Play services restarts. That happened to the demo app, through the Play services font provider, mostly on emulators restored from the cached AVD snapshot:

| Emulator | Shards that crashed on the first attempt |
|---|---|
| Cached | 13, 5, 8, 1 and 7 of 30 |
| Fresh | 0 of 29, 0 of 30, 2 of 30 and 1 of 30 |

The crash can still happen on a fresh emulator. All three shards that crashed passed on retry. Each shard now creates its own emulator, which adds roughly 30 seconds to a shard. The script also prints the crash log after a failed attempt. We did not find which part of the app uses the font provider.

## Test plan

- [x] New E2E test `testBuiltInAuthenticatorMfaRequestsEnrolledCredential`: password login, then Built-in Authenticator MFA. It checks that the enrolled credential ID reaches the native side and that login completes. Passed in CI on the API 34 emulator.
- [x] The same test now also starts two overlapping prompts and checks that only one request is sent. Passed in CI on the first attempt.
- [x] New unit tests in `PasskeyWebListenerTest`: an overlapping request is rejected while the first still gets its own reply, a new request works after a cancelled one, and navigation cancels the open request. The overlap test fails without the fix.
- [x] New E2E test `testPasskeysButtonLoginAllowsAnyCredential`: login with the Passkeys button. It checks that a request without `allowCredentials` reaches the native side and that login completes. Passed in CI on the first attempt.
- [x] Ran both tests' pages with the hook in desktop Chromium. The MFA page fails with the old hook, and the Passkeys page fails if the hook's check for missing `allowCredentials` is removed. Both pass with the fix.
- [x] New E2E test `testPasskeySetupIgnoresSecondRequest`: sets up a passkey with two overlapping requests. It checks that only one request is sent and that the first setup completes. In desktop Chromium its page fails without the guard and passes with it. Passed in CI on the first attempt.
- [x] Ran two overlapping setups in desktop Chromium: the first hangs with the old hook. With the fix it completes and the second is refused.
- [x] `:android:detektDebug`
- [x] Ran the hook with `allowCredentials` missing, `undefined`, empty, and with several IDs (including `-` and `_`): no errors, and all IDs are correct
- [ ] Real device with a linked domain and an enrolled Built-in Authenticator
- [ ] Real device with a security key

The mock server is HTTP, so the E2E tests replace the SDK's native passkey listener with a fake. Credential Manager itself is not covered.

## Not in this PR

Starting a second Passkeys or security key quick login while the first is open can make the first one fail, because the second request replaces the session cookie. Passkey setup has the same problem: a double tap can leave a passkey on the device that was never registered. The login box has to prevent that, which [admin-box PR 2983](https://github.com/frontegg/admin-box/pull/2983) (FR-30255) does. MFA is not affected.

Security key setup asks Android for the phone's own passkey, because the SDK always sets `authenticatorAttachment` to `platform`. This is older than this PR and not checked on a device (FR-30273).

On Play services older than 23.18 (2023), AndroidX Credential Manager drops the credential list (still true in 1.6.0), so Android can offer a passkey that isn't the enrolled one.

`AdminPortalActivity` has no passkey bridge, so users still can't enroll a Built-in Authenticator from the SDK's admin portal.

https://claude.ai/code/session_01V1LL6Xg1dBUugjmBUGvzkg


---
_Generated by [Claude Code](https://claude.ai/code)_
**What changed**
- The embedded demo reads the values for its "token login" button from `frontegg.properties` (build config fields) instead of values written in `AuthFragment.kt`.
- When the values are not set, the button shows a message and does nothing.

**Checks**
- Not built or run on a device.

## v1.3.47
- Fixed the embedded login restarting sign-in several times a second after a failed code exchange. The SDK kept a single PKCE `code_verifier`, and every new login replaced it, so two logins in progress at the same time could break each other's code exchange with a 401. Each failure then restarted the login right away, and with an active hosted session the two logins could keep failing each other until the login screen closed. Each login now sends an OAuth `state` and keeps its own `code_verifier`, so one login no longer breaks another. After a failed exchange the SDK restarts the login once; if the next exchange within 30 seconds also fails, it shows an error page and waits for the user to tap "Try again" instead of restarting the login. No app or configuration changes are needed.
- Fixed the login screen staying unusable after the SDK signed the user out. On app start with a saved session, some refresh failures signed the user out but left `isLoading` set to `true`; with offline mode on, the same happened when the refresh token was rejected after the network came back. Apps that disable their login button while `isLoading` is `true` showed a login screen with a button that never enabled until the app was restarted. `isLoading` is now cleared whenever the SDK ends the session. No app or configuration changes are needed.


## v1.3.46
- Fixed users sometimes being signed out right after a successful token refresh. Each refresh ran on a connection pool that closed the connection as soon as the last bytes of the response arrived, before the HTTP/2 stream had ended, so reading the response failed with `Socket closed` or `StreamResetException: CANCEL` and the new tokens were lost. The SDK then retried with the refresh token the server had already rotated, got a 401 and cleared the session. A refresh now keeps its connection open until the response has been read in full, and always starts on a new connection, so it no longer fails on a connection that went stale while the device slept or is closed by another request clearing the shared connection pool. No app or configuration changes are needed.


## v1.3.45

Features:

- Added `getOrRefreshAccessToken()` (suspend) and `getOrRefreshAccessToken { accessToken, error -> }`, matching the iOS SDK. They return an access token that is valid for more than 15 seconds, refreshing it first when needed, so API calls made right after the app resumes don't fail with a 401. They wait up to 20 seconds for an initialization, login or refresh already in progress, and return `null` when there is no session or the refresh token was rejected. With offline mode on and no network, they return the cached token, which may be expired. Both are safe to call from the main thread; the callback runs on the main thread.
- Added `AdminPortalLayout` for the embedded admin portal. `AdminPortalActivity.open(activity)` keeps the current layout: the portal renders at 1024px and is scaled to fit, with the sidebar always visible. `AdminPortalActivity.open(activity, AdminPortalLayout.RESPONSIVE)` uses the device's real width, so on phones the sidebar collapses into a menu button, as it does in Chrome. Apps that don't pass a layout are unaffected.

Bug fixes:

- Fixed users being signed out when the token endpoint rate-limited a refresh. A 429 or 408 response was treated as a rejected refresh token and cleared the session, although the refresh token was still valid; with short access token lifetimes this showed up as widespread logouts. These responses now keep the session, and the SDK retries the refresh with backoff, from 10 seconds up to 5 minutes, or after the server's `Retry-After` when that is longer. A rejected refresh token (401) still ends the session. No app or configuration changes are needed.
- Fixed cancelling a coroutine that waits in `refreshTokenAndWait()`, including through the caller's own `withTimeout`: it now cancels instead of returning `false`, and the next refresh still works.

## v1.3.44

Features:

- Added native Google sign-in. `fronteggAuth.loginWithGoogle(activity) { error -> }` signs the user in through Android Credential Manager, the system account sheet, instead of a browser round-trip. Set `FRONTEGG_USE_NATIVE_GOOGLE_SIGN_IN` to `true` (or pass `useNativeGoogleSignIn = true` to `FronteggApp.initWithRegions(...)`) to have the embedded login box's Google button use it too; sign-up, step-up, login per account, and the activation, invitation and other account pages keep the browser flow. Closing the sheet keeps the user on the login box, any other failure falls back to the browser flow, and MFA continues in the open login box. Requires Google social login with your own Google app in Frontegg and an Android OAuth client in the same Google Cloud project; with Frontegg's shared Google app the SDK uses the browser flow and `loginWithGoogle` returns `GoogleSignInNotConfiguredException`. Off by default.
- Added opt-in DPoP token binding (RFC 9449). With `FRONTEGG_ENABLE_DPOP` set to `true` (or `enableDPoP = true` on `initWithRegions`), the SDK keeps a non-exportable P-256 key in the Android Keystore and signs a proof for each token request, so bound tokens can't be replayed from another device. Bound tokens are sent as `Authorization: DPoP`, unbound ones stay `Bearer`, and logout rotates the key. The environment must also enforce DPoP for tokens to be bound. Off by default; see "DPoP token binding" in the advanced docs for the WebView and own-backend caveats.
- Added opt-in Play Integrity device attestation. Set `FRONTEGG_PLAY_INTEGRITY_CLOUD_PROJECT_NUMBER` (or `playIntegrityCloudProjectNumber` on `initWithRegions`) and the SDK sends a Play Integrity token in the `frontegg-device-integrity-token` header on the authorization code exchange and the passkey and native social post-logins. Token refreshes are not attested. Attestation never blocks sign-in: if Play Integrity is unavailable or slow (over about 5 seconds), the request goes without the header. Off by default.
- Added Kotlin Flow support: every value on `FronteggAuth` (`isAuthenticated`, `user`, `accessToken` and the rest) exposes `stateFlow`. `kotlinx-coroutines-core` is now an `api` dependency. The RxJava-based `subscribe` and `observable` still work and are deprecated.
- Added the `com.frontegg.sdk:android-compose` artifact, released with the core SDK: `rememberFronteggAuth()`, a `FronteggTenantSwitcher` and a `FronteggSecurityCenter` screen (account, MFA status, passkeys, active sessions, sign out). Both components follow `MaterialTheme`.
- Added `fronteggAuth.sessions` to list the user's active sessions, sign out one session, or sign out every other session.
- Added an `additionalQueryParams` overload of `directLoginAction`, matching the iOS SDK. The params are merged over the default `prompt=consent`. Existing calls are unchanged.

Bug fixes:

- Fixed embedded login sometimes opening with an empty client ID and showing "Check your internet connection" until the app restarted. On a cold start, loading feature flags could run the default initialization while the SDK was still being created, overwriting the configuration of apps that configure the SDK in code (the React Native, Flutter and Capacitor plugins). No app or configuration changes are needed.

## v1.3.43

Bug fixes:

- Fixed embedded step-up never completing after MFA. The login box went on to the application's App URL instead of returning to the app, so no stepped-up token was issued and step-up never reported success. Step-up now finishes through the hosted login and returns a stepped-up token. No app or configuration changes are needed.
- Fixed embedded step-up sometimes signing the user out before the MFA challenge appeared, because the step-up page could start before the login box had loaded the user's session. The step-up page now opens only once the session is loaded. No app or configuration changes are needed.

## v1.3.42

Features:

- Added a host-supplied footer below the embedded login box, for example a sign-up link or the reCAPTCHA attribution Google requires when the badge is hidden. Set `FronteggInnerStorage.loginBoxFooter` to rows of text and link segments; it defaults to `null`, and setting `null` clears it. The login box renders the footer on its sign-in and password screens only. Links must be absolute `http(s)` URLs or a scheme the app itself declares a browsable `VIEW` filter for; any other link, and app links that look like OAuth callbacks, are shown as plain text. A tapped `http(s)` footer link opens in the browser and leaves the login box open; a footer app link is handed to the app and closes the login box. Embedded mode only, gated on `LoginBoxCustomization.isSupported()`. Requires the hosted login box update that renders host footers (FR-27245); against an older login box the footer is ignored. Based on a contribution by @airowe. ([#291](https://github.com/frontegg/frontegg-android-kotlin/pull/291))

## v1.3.41

Features:

- Added runtime theme and copy overrides for the embedded login box. `FronteggInnerStorage.loginBoxThemeOptions` and `.loginBoxLocalizations` take the same shapes as `themeV2` and `localizations` in the environment's login-box configuration, and are deep-merged over it — keys the override does not mention keep whatever the environment defines. This covers appearance that is only known at runtime, such as a white-labeled app resolving each brand's logo and colours from its own backend, which per-environment configuration cannot express. Both default to `null`, and setting `null` clears an override, so apps that do not set them are unaffected. Embedded mode only. `LoginBoxCustomization.isSupported()` reports whether the device's WebView provider can apply overrides; on one that cannot, the login box renders the environment's own branding. Requires a hosted login box that applies host-supplied overrides. ([#286](https://github.com/frontegg/frontegg-android-kotlin/pull/286))

Bug fixes:

- Fixed the SDK retrying forever when a refresh token was rejected. A 401 from the token endpoint means the refresh token itself is no longer valid, so no retry can succeed, but it was treated as a temporary failure: the session stayed marked as signed in, and with offline mode enabled each failed attempt queued another, with no limit and no backoff — one captured case reached around 1,780 failed refreshes in 14 minutes with the rate still climbing. A rejected refresh token now ends the session immediately, which also cancels the refresh timer and drains any queued retries. Temporary failures such as network errors keep their existing retry behaviour. No app or configuration changes are needed. 

## v1.3.40

Bug fixes:

- Hardened the authentication screens against deep links from untrusted sources. An incoming link is now checked against the Frontegg domain the app is configured for before anything is opened, and the account links (password reset, invitation, unlock and the rest) are recognised by their address path rather than by matching text anywhere in the link. Apps pick this up automatically; no app or configuration changes are needed. (FR-26895 — [#285](https://github.com/frontegg/frontegg-android-kotlin/pull/285))

## v1.3.39

Bug fixes:

- Fixed sign-in failing to return to the app for environments whose Frontegg base URL includes a path — for example `https://api.example.com/fe-auth`, where a shared domain routes a prefix through to Frontegg. The OAuth callback was built without that path, so it matched neither the asset links published for the app nor the redirect URI registered for it, and the user was left in the browser on a page the shared domain does not serve after already authenticating. The callback now carries the path, and the previous form keeps working so sessions issued before upgrading are unaffected. Environments whose base URL has no path are unchanged. (FR-26743 — [#282](https://github.com/frontegg/frontegg-android-kotlin/pull/282))

  Note for apps on such an environment: the SDK now sends the right callback, but the App Links intent filter is still declared with `android:host` and a root path, which cannot express the prefix. Until that is addressed those apps also need an intent filter matching their own prefixed callback. Tracked in FR-26743.

## v1.3.38

Bug fixes:

- Fixed the app crashing when the device could not reach the network while the SDK was loading entitlements. A routine DNS failure — most often while the app was in the background — was left unhandled and terminated the host app instead of being treated as a failed load. No app or configuration changes are needed

## v1.3.37

Bug fixes:

- Fixed the account-unlock link in a lockout email opening a web browser instead of the app, which left the user unable to complete the unlock and get back to signing in. Apps pick this up automatically; no app or configuration changes are needed. (FR-26330 — [#276](https://github.com/frontegg/frontegg-android-kotlin/pull/276))

## v1.3.36

Bug fixes:

- Fixed a crash that could occur when refreshing tokens or updating credentials from the app's main thread.
- Fixed embedded login getting permanently stuck after the app was killed and reopened mid-login.
- Hardened the embedded login webview: native login actions are now restricted to trusted content, and sensitive response data is no longer written to device logs.
- Strengthened login security with a longer, standards-compliant PKCE code verifier.

## v1.3.35

- Fixed: embedded step-up renders the MFA challenge instead of a blank page — the embedded login WebView now exposes the native `getTokens` token bridge (the same protocol the Admin Portal uses), and a new step-up web driver routes the hosted login box to its step-up page and completes with an elevated (stepped-up) token via the existing OAuth callback. Requires hosted login box ≥ 7.118.0. (FR-24939 — [#262](https://github.com/frontegg/frontegg-android-kotlin/pull/262), [#268](https://github.com/frontegg/frontegg-android-kotlin/pull/268))
- Fixed: token refresh no longer stalls on short-TTL environments — the concurrent-refresh guard in `refreshIdempotent` now keys on token identity instead of remaining TTL, so the refresh timer is always rescheduled. ([#267](https://github.com/frontegg/frontegg-android-kotlin/pull/267))
- Changed: removed the deprecated `startActivityForResult` usage — auth activities now launch with `startActivity`; auth results were already delivered via callbacks, so there is no integrator-facing change. (FR-19725 — [#266](https://github.com/frontegg/frontegg-android-kotlin/pull/266))
- Changed: the internal `detekt-rules` tooling module now targets JVM 1.8, matching all other modules (tooling-only; the published SDK already targeted 1.8). (FR-25496 — [#264](https://github.com/frontegg/frontegg-android-kotlin/pull/264))
- Added: embedded step-up E2E coverage (`testEmbeddedStepUpMfaChallenge`) exercising the full `acr_values` → step-up page → elevated-token flow against the mock auth server. ([#268](https://github.com/frontegg/frontegg-android-kotlin/pull/268))
- Docs: getting-started now declares `applicationId` before `manifestPlaceholders`, avoiding unresolved-placeholder build errors. ([#263](https://github.com/frontegg/frontegg-android-kotlin/pull/263))

## v
- Admin Portal hosted mode support

## v
- Bridge the SDK refresh token into the embedded admin portal WebView so users on browser-based login flows (social / SAML / OIDC) are no longer prompted to log in a second time; clear `fe_refresh_*` cookies on logout 
- Port the full entitlement decision logic from the web SDK — evaluate the `/user-entitlements` catalog (linked plans, feature flags, and per-rule condition graphs) instead of only checking whether a feature/permission key is present
- Redact OAuth authorization code, PKCE values, and tokens from URL log lines before they reach logcat 

## v
## Summary

Redact OAuth-sensitive query parameters from URLs before they reach `Log.d`.

A customer pentest report flagged that the SDK emits the OAuth authorization code (and PKCE `code_verifier` / `code_challenge`, `nonce`, `state`) in plaintext to logcat during the login flow. The leak occurred in the embedded WebView path — host apps that suppress their own logs in production (e.g. Capacitor's `loggingBehavior: 'production'`) had no way to silence the SDK's output, so the code remained visible to anything with ADB access.

- New `LogUrlSanitizer` utility strips sensitive query-parameter values (`code`, `state`, `code_verifier`, `code_challenge`, `nonce`, `access_token`, `refresh_token`, `id_token`, bearer / authorization tokens, etc.) and replaces them with `[redacted]` before logging.
- Applied at every `Log.d` call site that prints a URL: `EmbeddedAuthActivity`, `AuthorizeUrlGenerator`, `FronteggWebClient.shouldInterceptRequest`, `AdminPortalActivity`.
- Key set kept in sync with `SentryHelper` so logcat and Sentry redact the same parameters.

## v
- Minor enhance switch tenants logic
- route `switchTenant` through `updateStateWithCredentials` and fires `loadEntitlements(forceRefresh = true)` on the new tenant's token

## v
Sentry's automatic network breadcrumbs have been disabled

## v
## Summary

- Threads a `force` flag through `refreshIdempotent` so callers that need a real refresh — even when the current access token has time on its TTL — can bypass the v1.3.23 skip-if-not-expired guard.
- `switchTenant` now passes `force = true`. Frontegg access tokens are tenant-bound (tenantId is a JWT claim), so a tenant switch must always re-mint tokens.
- Adds `switchTenant forces a token refresh even when the existing access token is still valid by TTL` to `FronteggAuthServiceTest` as the regression reproduction.

## v
## Summary

Adds **Admin Portal BETA version** to the SDK. Opens `${baseUrl}/oauth/portal?appId=<applicationId>` in a `WebView` that shares the process-wide `CookieManager` with the SDK's login `WebView` so authenticated users don't see a second login.

- New public surface: `AdminPortalActivity.open(activity)` from anywhere in the host app
- Demo app: "Open Admin Portal" button on the home screen

## Implementation details
**`?appId=` is required.** Without it, the portal renders "Application not found" after login when the SDK was configured with an application context

## v
## Summary

- trust server tenant on fresh login instead of stale cache
- gate AndroidDebugConfigurationChecker on host app debuggable flag

## v
## Summary

- A failed network-quality probe during `initializeSubscriptions()` was being treated as an auth failure when `enableOfflineMode` is disabled (the default), calling `clearCredentials()` and wiping a perfectly valid session.


- added full support for the FRONTEGG_DISABLE_AUTO_REFRESH flag.
When enabled, automatic token refresh is disabled in all cases, including offline mode, initialization, and other refresh mechanisms.

## v
### Added
- Added offline mode config flags:
  - `FRONTEGG_ENABLE_OFFLINE_MODE` (default `false`)
  - `FRONTEGG_NETWORK_MONITORING_INTERVAL_SECONDS` (default `10`)
- Exposed `isOfflineMode` on `FronteggAuth` for UI state handling.

### Changed
- Offline recovery/reconnect flows are now gated by `FRONTEGG_ENABLE_OFFLINE_MODE`.
- Offline monitoring intervals now use `FRONTEGG_NETWORK_MONITORING_INTERVAL_SECONDS` instead of hardcoded delays.
- Added cached offline user persistence and restore behavior for offline startup.

## v1.3.24
## Fixed
- Fixed session recovery after offline mode in background.

## v1.3.23
**Fixed**
- Fixed token refresh getting permanently stuck after background/foreground lifecycle transitions

**Removed**
- Removed unused refreshRetryCount, maxRetries, and baseRetryDelayMs fields from FronteggAuthService

## v1.3.22
### Fixed
- **Unexpected logout after JWT expiry / opening app from notification:** Concurrent refresh calls (e.g. app foreground + `RefreshTokenJobService` or `RefreshTokenAlarmReceiver`) could both use the same refresh token; one request succeeded and one returned 401, and the error path could clear credentials. Refresh is now **single-flight** inside `sendRefreshToken()` so only one refresh runs at a time across all callers.

### Added
- **`FronteggAuth.refreshTokenAndWait()`** (`suspend`): Waits until token refresh completes (or fails). Use when the caller must have an updated `accessToken` immediately after refresh. `refreshTokenIfNeeded()` still returns immediately without waiting

## v1.3.21
**Entitlements support**
Adds support for Frontegg Entitlements so Android apps can load and check user features and permissions.
- Load entitlements from the Frontegg API and cache them locally.
- Check feature and permission access with `getFeatureEntitlements`, `getPermissionEntitlements`, and `getEntitlements`.
- Entitlements load automatically on login and refresh; cache is cleared on logout.
- Enable via `FRONTEGG_ENTITLEMENTS_ENABLED` in BuildConfig (e.g. buildConfigField "boolean", `FRONTEGG_ENTITLEMENTS_ENABLED`, "true" in your app’s build.gradle).

**Docs & demos**
- Entitlements section in README.
- Entitlements UI in demo apps (app and embedded).

## v1.3.20
- Fixed race condition in hosted login callback while using chrome custom tabs flag`FRONTEGG_USE_CHROME_CUSTOM_TABS = true`

## v1.3.19
Changed baseUrl and clientId for demo and test projects.
Fixed: first login attempt returns user to the login form(direct login)
- SocialLoginUrlGenerator: Use applicationId ?: clientId for the OAuth client_id (match AuthorizeUrlGenerator and iOS).
- Blank app id: Treat empty/blank applicationId as unset via .takeIf { it.isNotBlank() } in AuthorizeUrlGenerator, SocialLoginUrlGenerator, AppIdHeaderHelper, and Api so client_id falls back to clientId.
- WebView headers: Add frontegg-requested-application-id on all login WebView loads via new AppIdHeaderHelper in EmbeddedAuthActivity, FronteggWebClient, and FronteggAuthService.

## v1.3.17
Added new section to advanced documentation regarding login-per-session feature.
Fixed: Autofill Password Managers kills activity
Fixed: screen rotation resets flow.

- updated demo apps with more examples
- schedule alarm permission request
- tests coverage 
Removed local sentry flag.
Added feature-flag for sentry support.
- added login per account

## v1.3.16
- **Sentry**: Sentry is controlled only by the remote feature flag `mobile-enable-logging`; local option `FRONTEGG_ENABLE_SENTRY_LOGGING` has been removed.
- **Offline Support**: Configurable `FRONTEGG_SENTRY_MAX_QUEUE_SIZE` (default: 30) for event queuing during offline periods (maps to Sentry `maxCacheItems`)
- **Comprehensive Breadcrumbs**: Automatic breadcrumbs for HTTP requests, OAuth callbacks, and token refresh attempts (URL query is intentionally omitted)
- **Trace ID Correlation**: `frontegg-trace-id` headers from API responses are logged as Sentry breadcrumbs and also saved locally to `frontegg-trace-ids.log`
- **Safe Initialization**: Sentry is initialized by the SDK only when the feature flag is enabled (prevents startup crashes when DSN is not configured by the host app)
- **Fixed problem with authenticated user after logout and restart the app. 
- **Fixed problems with switchTenants.

## v1.3.14
- doze mode support

## v1.3.13
Added tenant per session support

## v1.3.12
Fixed bug with directLogin in embedded mode.

## v1.3.11
Fixed error when reset password method redirects sometimes to blank screen.

## v1.3.10
Access Token retrieval examples update.

## v1.3.9
Disabled session alive-time for offline mode.
Improvement for autorefresh token.

## v1.3.8
Added ability to disable token refresing in SDK - side with "FRONTEGG_DISABLE_AUTO_REFRESH" gradle parameter.
A service has been added to monitor internet connection quality. If the connection is weak (for example, Edge), when the token expires, the refresh token will be added to a queue and executed once the connection is restored.
Offline mode support has been improved.

## v1.3.7
Fixes for FR-22063

## v1.3.6
Added new redirecting flow for social logins.

## v1.3.5
Fixed long-text exception when receiving timeout exception
Fixed logout issue after 30m inactive state

## v1.3.4
Fixed bug with unauthorized exceptions for weak network connections
Added auto reconnect when connection was established.

## v1.3.3
Add auto-reconnect when exiting offline mode

## v1.3.2

- fixed crashes in offline mode

## v1.3.1
- Added all `BuilldConfig` files to `consumer-rules.pro`

## v1.3.0

# 🔄 Implement Context-Based Lazy Initialization for Frontegg SDK

## 📋 Summary

This PR refactors the Frontegg Android SDK to use context-based lazy initialization with automatic configuration discovery from `BuildConfig`. The changes eliminate the need for manual SDK initialization while maintaining full backward compatibility.

## 🎯 Key Changes

### **FronteggApp.kt - Lazy Initialization Pattern**

**New Context Extensions:**
```kotlin
// Automatic initialization from BuildConfig
val app = context.fronteggApp
val auth = context.fronteggAuth
```

**Removed Static Singleton Pattern:**
- ❌ `FronteggApp.getInstance()` 
- ❌ `FronteggAuth.instance`
- ✅ `context.fronteggApp`
- ✅ `context.fronteggAuth`

### **Utils.kt - Dynamic Configuration Loading**

**New `Context.fronteggConstants` Extension:**
- Automatically reads configuration from `BuildConfig` using reflection
- Recursively searches package hierarchy for correct `BuildConfig` class
- Provides type-safe access with fallback defaults

**Configuration Parameters:**
- `FRONTEGG_DOMAIN` → `baseUrl`
- `FRONTEGG_CLIENT_ID` → `clientId`
- `FRONTEGG_APPLICATION_ID` → `applicationId`
- `FRONTEGG_USE_ASSETS_LINKS` → `useAssetsLinks`
- `FRONTEGG_USE_CHROME_CUSTOM_TABS` → `useChromeCustomTabs`
- `FRONTEGG_DEEP_LINK_SCHEME` → `deepLinkScheme`
- `FRONTEGG_USE_DISK_CACHE_WEBVIEW` → `useDiskCacheWebview`
- `FRONTEGG_MAIN_ACTIVITY_CLASS` → `mainActivityClass`

### **Authentication Flow Updates**

**Service Access Changes:**
```kotlin
// Old
FronteggAuthService.instance.isLoading.value = true
FronteggAuth.instance.isEmbeddedMode

// New  
FronteggState.isLoading.value = true
context.fronteggAuth.isEmbeddedMode
```

**AuthorizeUrlGenerator Context Parameter:**
```kotlin
// Old
AuthorizeUrlGenerator().generate(loginHint)

// New
AuthorizeUrlGenerator(context).generate(loginHint)
```

## 🚀 **Benefits**

### **Developer Experience**
- ✅ **Zero Configuration**: SDK auto-discovers settings from `BuildConfig`
- ✅ **Type Safety**: Compile-time validation of configuration parameters
- ✅ **Graceful Fallbacks**: Sensible defaults when configuration is missing

### **Architecture Improvements**
- ✅ **Context-Aware**: Each context maintains its own configuration scope
- ✅ **Lazy Loading**: SDK initializes only when first accessed
- ✅ **Multi-Module Support**: Works with complex package hierarchies
- ✅ **Backward Compatibility**: Existing APIs continue to work

## 🔄 **Migration**

### **For Existing Users**
```kotlin
// Old
val auth = FronteggAuth.instance

// New
val auth = context.fronteggAuth
```

### **For New Users**
```kotlin
// Just add BuildConfig constants and access via context
val auth = context.fronteggAuth
auth.login(this) { result ->
    // Handle authentication result
}
```

## 🧪 **Testing**

- ✅ Backward compatibility maintained
- ✅ Multi-region support preserved (`initWithRegions`)
- ✅ Configuration discovery tested
- ✅ Error handling with fallbacks
- ✅ Performance optimization through lazy loading

## ⚠️ **Breaking Changes**

**None** - Full backward compatibility maintained while introducing new convenient APIs.

---

This refactor significantly improves the SDK's developer experience while maintaining all existing functionality. The new context-based approach provides automatic configuration discovery and better modularity.

## v1.2.48
- added `http` support in Manifest
- Added support for http and updated docs for multi-region

## v1.2.47
- Migrate publish process to central Sonatype
- Fix sonatype repository url

## v1.2.46
- Added `isInitialized` function for `FronteggApp`

## v1.2.45

- Reduce number of full page load when loading login page

## v1.2.44
- fixed url handling for oauth
- Fix e2e trigger ref #151
Fix e2e trigger script
- exposed function `updateCredentials` that sets the access token and refresh token for the current session

## v
- Updated example projects UI
- added redirect to auth page if auth request failed due to connectivity problems
- fixed url lazy evaluation

## v1.2.42

### 🌟 New Features

* **Web Resource Caching for WebView**
  Added support for persistent caching of **JavaScript**, **font**, and **CSS** files loaded via WebView. This reduces redundant network requests and improves page load performance for embedded login and other hosted assets.

  **How to enable:**
  Set `useDiskCacheWebview = true` when initializing the SDK:

  ```kotlin
  FronteggApp.init(
      fronteggDomain = "your-domain.frontegg.com",
      clientId = "your-client-id",
      context = applicationContext,
      useDiskCacheWebview = true
  )
  ```

  For multi-region apps:

  ```kotlin
  FronteggApp.initWithRegions(
      regions = yourRegionList,
      context = applicationContext,
      useDiskCacheWebview = true
  )
  ```

### 🐞 Bug Fixes

* **Login Direct Action**
  Fixed an issue where the `loginDirectAction` command was not executing properly in certain scenarios, especially when triggered after cold app launches or delayed SDK initialization.

## v1.2.41
## 🚀 New Features & Enhancements

- **Restoration SDK Integration**  
  Added restoration support across activities to ensure seamless session recovery when returning to the app.

- **Flutter Plugin Initialization Fix**  
  Ensured that the Flutter plugin initializes correctly when a Frontegg deep link is opened before launching the app, preventing `app_not_initialized` crashes.

- **Unified Native Loader Support**  
  Introduced a unified native loader mechanism to better support hybrid platform integrations.

- **Coroutine Improvements**  
  Replaced `Handlers` and `GlobalScope` usage with structured coroutine scopes for safer and more maintainable async operations.

- **README Updates**  
  Improved documentation for better developer onboarding and usage clarity.

---

## 🐛 Bug Fixes

- **Channel Subscription Timing**  
  Ensured the channel subscription starts only after Frontegg is fully initialized to avoid race conditions.

- **Crash Fix for Background Token Refresh**  
  Fixed a crash caused by an unhandled exception during background token refresh.

- **API Safety Enhancements**  
  Added try-catch handling for `api.me()` and `api.exchangeToken()` to improve resilience against unexpected failures.

- **Publishing Script Fix**  
  Corrected issues in the publishing script to ensure consistent release workflows.

---

## ✅ QA & Tooling

- **Detekt Integration**  
  Added [Detekt](https://github.com/detekt/detekt) to QA and linting pipelines for Kotlin code quality enforcement.
Add trigger to e2e test on pull request

## v
- Improved `FronteggInnerStorage`

## v1.2.39
- Added `step-up` instruction.
- Updated docs.
- Support deep linking for redirect in Embedded Login WebView

## v
- FIxed `RefreshTokenJobService`.

## v1.2.37
- fixed `onPullRequestMerged` workflow
- ✅ Legal links like /terms-of-use/ or /privacy-policy/ or .pdf will open in the system browser
- ✅ All other URLs will continue to behave as they currently do
- ✅ No SDK behavior broken, no unwanted redirects

## v
- Fix step-up

## v1.2.35
- fixed onReleaseMerged prepare release step according to https://github.com/actions/github-script?tab=readme-ov-file#v5

## v1.2.34
- Added automation of generation `CHANGELOG.md`
- added `DefaultLoader` to `EmbeddedAuthActivity` and customization mechanism
