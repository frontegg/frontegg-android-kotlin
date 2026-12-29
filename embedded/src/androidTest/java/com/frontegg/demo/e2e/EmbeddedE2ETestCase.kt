package com.frontegg.demo.e2e

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.web.sugar.Web.onWebView
import androidx.test.espresso.web.webdriver.DriverAtoms.findElement
import androidx.test.espresso.web.webdriver.DriverAtoms.webClick
import androidx.test.espresso.web.webdriver.DriverAtoms.webKeys
import androidx.test.espresso.web.webdriver.DriverAtoms.webScrollIntoView
import androidx.test.espresso.web.webdriver.Locator
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import androidx.webkit.WebViewCompat
import java.util.regex.Pattern
import com.frontegg.android.EmbeddedAuthActivity
import com.frontegg.android.embedded.PasskeyWebListener
import com.frontegg.android.fronteggAuth
import com.frontegg.android.services.GoogleIdTokenSource
import com.frontegg.android.services.GoogleIdTokenSourceProvider
import com.frontegg.demo.App
import com.frontegg.demo.NavigationActivity
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import java.io.File
import java.util.concurrent.TimeUnit

private const val MAX_SCROLL_SWIPES = 20

/**
 * Base class for embedded mock-server E2E tests (Swift `DemoEmbeddedUITestCase` parity).
 */
open class EmbeddedE2ETestCase {

    /** Merged APK id for the SDK embedded layout's WebView (library R differs from app at compile time). */
    protected fun authWebView() = run {
        val id = instrumentation.targetContext.resources.getIdentifier(
            "custom_webview",
            "id",
            instrumentation.targetContext.packageName,
        )
        require(id != 0) { "custom_webview not found in merged resources" }
        onWebView(withId(id)).forceJavascriptEnabled()
    }

    protected lateinit var mock: LocalMockAuthServer
    private var scenario: ActivityScenario<NavigationActivity>? = null
    private var googleIdTokenSourceFaked = false

    protected val device: UiDevice
        get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    protected val instrumentation: Instrumentation
        get() = InstrumentationRegistry.getInstrumentation()

    @Before
    open fun e2eBaseSetUp() {
        mock = LocalMockAuthServer()
        mock.start()
    }

    @After
    open fun e2eBaseTearDown() {
        scenario?.close()
        scenario = null
        if (googleIdTokenSourceFaked) {
            unmockkObject(GoogleIdTokenSourceProvider)
            googleIdTokenSourceFaked = false
        }
        runCatching {
            dismissBrowserForegroundIfNeeded()
            device.pressHome()
            Thread.sleep(300)
        }
        mock.shutdown()
    }

    protected fun launchApp(
        resetState: Boolean = true,
        forceNetworkPathOffline: Boolean = false,
        enableOfflineMode: Boolean? = null,
        enableDPoP: Boolean = false,
        playIntegrityCloudProjectNumber: Long = 0L,
        useNativeGoogleSignIn: Boolean = false,
    ) {
        scenario?.close()
        scenario = null
        // Custom Tabs / Chrome often stay on top after SSO; the next test still sees the browser
        // while our process already has NavigationActivity — waitForDesc then times out on LoginPageRoot.
        dismissBrowserForegroundIfNeeded()
        Thread.sleep(450)
        // Do not call mock.reset() here: each @Before gets a fresh MockWebServer. Resetting on every
        // relaunch would drop refresh-token state and any queued probe responses (breaks session restore,
        // token refresh, and tests that enqueue failures before launchApp).
        E2EBootstrap.write(
            baseUrl = mock.urlRoot(),
            clientId = mock.clientId,
            resetState = resetState,
            forceNetworkPathOffline = forceNetworkPathOffline,
            enableOfflineMode = enableOfflineMode,
            enableDPoP = enableDPoP,
            playIntegrityCloudProjectNumber = playIntegrityCloudProjectNumber,
            useNativeGoogleSignIn = useNativeGoogleSignIn,
        )
        instrumentation.runOnMainSync {
            (instrumentation.targetContext.applicationContext as App).consumeAndApplyE2EBootstrapFromDisk()
        }
        // Without Test Orchestrator, tests share one process; a plain launch() can leave the previous
        // task/back stack (e.g. still on the authenticated graph). Clear task so each launchApp starts cold UI.
        val launchIntent = Intent(instrumentation.targetContext, NavigationActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        scenario = ActivityScenario.launch(launchIntent)
        ensureDemoAppForegroundAfterLaunch()
    }

    private fun targetPackageName(): String = instrumentation.targetContext.packageName

    private fun foregroundPackage(): String? =
        runCatching { device.currentPackageName }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun isLikelyBrowserPackage(pkg: String): Boolean {
        val p = pkg.lowercase()
        return "chrome" in p || p.endsWith(".browser") || "customtabs" in p
    }

    /** Press back while a browser/Custom Tab is in the foreground so the next launch is visible. */
    protected fun dismissBrowserForegroundIfNeeded() {
        repeat(15) {
            val cur = foregroundPackage() ?: return
            if (cur == targetPackageName()) return
            if (!isLikelyBrowserPackage(cur)) return
            runCatching { device.pressBack() }
            Thread.sleep(450)
        }
    }

    private fun waitUntilDemoWindowVisible(timeoutMs: Long): Boolean {
        val pkg = targetPackageName()
        return device.wait(Until.hasObject(By.pkg(pkg)), timeoutMs)
    }

    private fun dismissSystemDialogIfNeeded() {
        val fg = foregroundPackage() ?: return
        if (fg == targetPackageName()) return
        if (isLikelyBrowserPackage(fg)) return
        repeat(5) {
            runCatching { device.pressBack() }
            Thread.sleep(350)
            val cur = foregroundPackage()
            if (cur == null || cur == targetPackageName()) return
        }
    }

    private fun launchDemoActivityIntent() {
        val ctx = instrumentation.targetContext
        val i = Intent(ctx, NavigationActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        ctx.startActivity(i)
    }

    private fun ensureDemoAppForegroundAfterLaunch() {
        val pkg = targetPackageName()
        runCatching { device.wakeUp() }

        var ok = waitUntilDemoWindowVisible(TimeUnit.SECONDS.toMillis(35))
        var fg = foregroundPackage()
        if (ok && (fg == null || fg == pkg)) return

        dismissSystemDialogIfNeeded()
        dismissBrowserForegroundIfNeeded()
        launchDemoActivityIntent()
        Thread.sleep(800)
        ok = waitUntilDemoWindowVisible(TimeUnit.SECONDS.toMillis(20))
        fg = foregroundPackage()
        if (ok && (fg == null || fg == pkg)) return

        runCatching { device.pressHome() }
        Thread.sleep(500)
        launchDemoActivityIntent()
        ok = waitUntilDemoWindowVisible(TimeUnit.SECONDS.toMillis(20))
        fg = foregroundPackage()
        if (!ok || (fg != null && fg != pkg)) {
            throw AssertionError(
                "Demo app did not reach foreground (waitOk=$ok, foregroundPackage=$fg, expected=$pkg)",
            )
        }
    }

    protected fun terminateApp() {
        scenario?.close()
        scenario = null
        runCatching { device.pressHome() }
        Thread.sleep(400)
    }

    protected fun waitForDesc(contentDescription: String, timeoutMs: Long = 20_000) {
        val ok = device.wait(Until.hasObject(By.desc(contentDescription)), timeoutMs)
        if (!ok) {
            throw AssertionError("Timeout waiting for contentDescription=$contentDescription")
        }
    }

    protected fun waitForText(text: String, timeoutMs: Long = 20_000) {
        val ok = device.wait(Until.hasObject(By.text(text)), timeoutMs)
        if (!ok) {
            throw AssertionError("Timeout waiting for text=$text")
        }
    }

    protected fun tapDesc(contentDescription: String, timeoutMs: Long = 20_000) {
        scrollDescIntoView(contentDescription, timeoutMs)
        val deadline = System.currentTimeMillis() + 12_000
        while (true) {
            val obj = device.findObject(By.desc(contentDescription))
                ?: throw AssertionError("No node for desc=$contentDescription")
            try {
                obj.click()
                return
            } catch (_: androidx.test.uiautomator.StaleObjectException) {
                if (System.currentTimeMillis() > deadline) {
                    throw AssertionError("StaleObjectException persists for desc=$contentDescription")
                }
                Thread.sleep(500)
            }
        }
    }

    /** E2E controls sit inside a ScrollView; swipe until the node exists with non-zero bounds. */
    private fun scrollDescIntoView(contentDescription: String, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var swipes = 0
        while (System.currentTimeMillis() < deadline) {
            val o = device.findObject(By.desc(contentDescription))
            if (o != null) {
                val b = o.visibleBounds
                if (b.width() > 0 && b.height() > 0) return
            }
            val w = device.displayWidth
            val h = device.displayHeight
            val x = w / 2
            // Down through the whole list first, then back up, so a control at the bottom is reached too.
            if (swipes < MAX_SCROLL_SWIPES / 2) {
                device.swipe(x, (h * 0.72).toInt(), x, (h * 0.32).toInt(), 12)
            } else {
                device.swipe(x, (h * 0.35).toInt(), x, (h * 0.78).toInt(), 12)
            }
            swipes++
            Thread.sleep(280)
            if (swipes >= MAX_SCROLL_SWIPES) break
        }
        val ok = device.wait(Until.hasObject(By.desc(contentDescription)), 2_000)
        if (!ok) {
            throw AssertionError("Timeout waiting for contentDescription=$contentDescription (scroll)")
        }
    }

    protected fun tapText(text: String, timeoutMs: Long = 10_000) {
        waitForText(text, timeoutMs)
        device.findObject(By.text(text))?.click()
            ?: throw AssertionError("No node for text=$text")
    }

    protected fun loginWithPassword() {
        waitForDesc("LoginPageRoot", 120_000)
        for (attempt in 0..3) {
            tapDesc("E2EEmbeddedPasswordButton")
            // Wait for EmbeddedAuthActivity to open and the WebView to load the password page.
            // First, wait for the WebView container to appear, then give the HTML time to render.
            device.wait(Until.hasObject(By.clazz("android.webkit.WebView")), 30_000)
            Thread.sleep(
                when (attempt) {
                    0 -> 10_000
                    1 -> 12_000
                    2 -> 14_000
                    else -> 16_000
                },
            )
            try {
                tapWebButtonIfPresent(
                    "Sign in",
                    timeoutMs = when (attempt) {
                        0 -> 95_000
                        1 -> 115_000
                        2 -> 135_000
                        else -> 155_000
                    },
                )
                return
            } catch (e: AssertionError) {
                if (attempt < 3 && "not found" in (e.message ?: "")) {
                    // Dump diagnostic info before retrying
                    val hierarchy = runCatching {
                        val root = instrumentation.uiAutomation.rootInActiveWindow
                        root?.let { dumpNodeTree(it, 0) } ?: "<null root>"
                    }.getOrDefault("<dump failed>")
                    android.util.Log.w("E2E", "Sign in not found (attempt $attempt), hierarchy sample: ${hierarchy.take(500)}")
                    runCatching { device.pressBack() }
                    Thread.sleep(2_500)
                    waitForDesc("LoginPageRoot", 45_000)
                } else {
                    throw e
                }
            }
        }
    }

    private fun dumpNodeTree(node: AccessibilityNodeInfo, depth: Int): String {
        val sb = StringBuilder()
        val indent = "  ".repeat(depth)
        sb.append("$indent${node.className} text=${node.text} desc=${node.contentDescription}\n")
        for (i in 0 until node.childCount.coerceAtMost(20)) {
            val c = node.getChild(i) ?: continue
            sb.append(dumpNodeTree(c, depth + 1))
            c.recycle()
        }
        return sb.toString()
    }

    /** SAML/OIDC embedded flows: WebView can render the mock Okta control late on CI emulators. */
    protected fun tapEmbeddedMockOktaAfterButton(embedButtonDesc: String) {
        tapDesc(embedButtonDesc)
        Thread.sleep(5_000)
        for (attempt in 0..3) {
            try {
                tapWebButtonIfPresent(
                    "Login With Okta",
                    timeoutMs = when (attempt) {
                        0 -> 100_000
                        1 -> 120_000
                        2 -> 140_000
                        else -> 160_000
                    },
                )
                return
            } catch (e: AssertionError) {
                if (attempt < 3 && "not found" in (e.message ?: "")) {
                    runCatching { device.pressBack() }
                    Thread.sleep(2_500)
                    waitForDesc("LoginPageRoot", 45_000)
                    tapDesc(embedButtonDesc)
                    Thread.sleep(
                        when (attempt) {
                            0 -> 5_000
                            1 -> 7_000
                            2 -> 9_000
                            else -> 11_000
                        },
                    )
                } else {
                    throw e
                }
            }
        }
    }

    protected fun tapWebButtonIfPresent(text: String, timeoutMs: Long = 20_000) {
        val primaryLower = text.lowercase()
        if ("continue" in primaryLower || "mock" in primaryLower) {
            Thread.sleep(3_500)
        }
        if ("sign in" in primaryLower || "okta" in primaryLower) {
            Thread.sleep(8_000)
            device.wait(Until.hasObject(By.clazz("android.webkit.WebView")), 30_000)
        }
        if (tryEspressoWebTapLink(text)) return
        val deadline = System.currentTimeMillis() + timeoutMs
        val primary = text.lowercase()
        val started = System.currentTimeMillis()
        var waitedChrome = false
        var lastEspressoRetry = System.currentTimeMillis()
        var lastEnterPress = 0L
        fun tryClickNeedle(n: String): Boolean {
            val needle = n.lowercase()
            val root = instrumentation.uiAutomation.rootInActiveWindow ?: return false
            try {
                val r = findBoundsForTextInTree(root, needle)
                if (r != null && r.width() > 4 && r.height() > 4) {
                    device.click(r.centerX(), r.centerY())
                    return true
                }
            } finally {
                root.recycle()
            }
            return false
        }
        val signInPattern = Pattern.compile("sign\\s*in", Pattern.CASE_INSENSITIVE)
        val oktaPattern = Pattern.compile("login\\s+with\\s+okta", Pattern.CASE_INSENSITIVE)
        while (System.currentTimeMillis() < deadline) {
            val nowLoop = System.currentTimeMillis()
            if (("sign in" in primaryLower || "okta" in primaryLower) && nowLoop - lastEnterPress > 15_000) {
                lastEnterPress = nowLoop
                runCatching { device.pressEnter() }
            }
            if (tryClickNeedle(primary)) return
            device.findObject(By.text(text))?.let { it.click(); return }
            device.findObject(By.textContains(text))?.let { it.click(); return }
            if ("sign in" in primaryLower) {
                device.findObject(By.text(signInPattern))?.let { it.click(); return }
            }
            if ("okta" in primaryLower) {
                device.findObject(By.text(oktaPattern))?.let { it.click(); return }
            }
            device.findObject(By.descContains(text))?.let { it.click(); return }
            val shortDesc = text.removePrefix("Continue ").removePrefix("Login ").trim()
            if (shortDesc.isNotEmpty() && shortDesc != text) {
                device.findObject(By.descContains(shortDesc))?.let { it.click(); return }
            }
            val subPhrase = when {
                "okta" in primary -> "Login With Okta"
                "mock google" in primary -> "Continue with Mock Google"
                "mock social" in primary -> "Continue Mock Social"
                "custom sso" in primary -> "Continue Custom SSO"
                else -> null
            }
            if (subPhrase != null && subPhrase != text) {
                if (tryClickNeedle(subPhrase)) return
                device.findObject(By.textContains(subPhrase))?.let { it.click(); return }
            }
            if (!waitedChrome && System.currentTimeMillis() - started > 2_500L) {
                waitedChrome = true
                device.wait(Until.hasObject(By.pkg("com.android.chrome")), 3_000)
                device.wait(Until.hasObject(By.pkg("com.google.android.apps.chrome")), 2_000)
            }
            if (System.currentTimeMillis() - lastEspressoRetry > 4_000) {
                lastEspressoRetry = System.currentTimeMillis()
                if (tryEspressoWebTapLink(text)) return
            }
            val w = device.displayWidth
            val h = device.displayHeight
            device.swipe(w / 2, (h * 0.65).toInt(), w / 2, (h * 0.35).toInt(), 10)
            Thread.sleep(280)
        }
        throw AssertionError("Web/UI button not found: $text")
    }

    private fun tryEspressoWebTapLink(text: String): Boolean {
        val lower = text.lowercase().trim()
        val tries = buildList {
            when {
                "sign in" in lower -> {
                    add {
                        authWebView()
                            .withElement(findElement(Locator.ID, "e2e-password-submit"))
                            .perform(webClick())
                    }
                    add { authWebView().withElement(findElement(Locator.LINK_TEXT, text)).perform(webClick()) }
                    add {
                        authWebView()
                            .withElement(
                                findElement(Locator.XPATH, "//button[contains(normalize-space(.), 'Sign in')]"),
                            )
                            .perform(webClick())
                    }
                    add {
                        authWebView()
                            .withElement(
                                findElement(
                                    Locator.XPATH,
                                    "//*[self::button or self::a][contains(translate(normalize-space(string(.)), 'ABCDEFGHIJKLMNOPQRSTUVWXYZ', 'abcdefghijklmnopqrstuvwxyz'), 'sign in')]",
                                ),
                            )
                            .perform(webClick())
                    }
                    add {
                        authWebView()
                            .withElement(findElement(Locator.PARTIAL_LINK_TEXT, text))
                            .perform(webClick())
                    }
                }
                "login with okta" in lower -> {
                    add { authWebView().withElement(findElement(Locator.ID, "e2e-sso-okta")).perform(webClick()) }
                    add { authWebView().withElement(findElement(Locator.LINK_TEXT, text)).perform(webClick()) }
                    add {
                        authWebView()
                            .withElement(
                                findElement(
                                    Locator.XPATH,
                                    "//button[contains(normalize-space(.), 'Login With Okta')]",
                                ),
                            )
                            .perform(webClick())
                    }
                    add {
                        authWebView()
                            .withElement(
                                findElement(
                                    Locator.XPATH,
                                    "//*[self::button or self::a][contains(translate(normalize-space(string(.)), 'ABCDEFGHIJKLMNOPQRSTUVWXYZ', 'abcdefghijklmnopqrstuvwxyz'), 'login with okta')]",
                                ),
                            )
                            .perform(webClick())
                    }
                }
                "continue with mock google" in lower -> {
                    add {
                        authWebView()
                            .withElement(findElement(Locator.XPATH, "//*[@id='e2e-mock-google']"))
                            .perform(webClick())
                    }
                    add { authWebView().withElement(findElement(Locator.ID, "e2e-mock-google")).perform(webClick()) }
                    add { authWebView().withElement(findElement(Locator.LINK_TEXT, text)).perform(webClick()) }
                    add {
                        authWebView()
                            .withElement(findElement(Locator.PARTIAL_LINK_TEXT, text))
                            .perform(webClick())
                    }
                }
                "continue custom sso" in lower || "continue mock social" in lower -> {
                    add { authWebView().withElement(findElement(Locator.ID, "e2e-complete")).perform(webClick()) }
                    add { authWebView().withElement(findElement(Locator.LINK_TEXT, text)).perform(webClick()) }
                    add {
                        authWebView()
                            .withElement(findElement(Locator.PARTIAL_LINK_TEXT, text))
                            .perform(webClick())
                    }
                }
                else -> {
                    add { authWebView().withElement(findElement(Locator.LINK_TEXT, text)).perform(webClick()) }
                    add {
                        authWebView()
                            .withElement(findElement(Locator.PARTIAL_LINK_TEXT, text))
                            .perform(webClick())
                    }
                }
            }
        }
        for (t in tries) {
            try {
                t()
                return true
            } catch (_: Throwable) {
            }
        }
        return false
    }

    protected fun waitForA11yTextContains(fragment: String, timeoutMs: Long = 30_000): Boolean {
        val needle = fragment.lowercase()
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            if (root != null) {
                try {
                    if (findBoundsForTextInTree(root, needle) != null) return true
                } finally {
                    root.recycle()
                }
            }
            Thread.sleep(250)
        }
        return false
    }

    /** OAuth / WebView errors: match a11y tree text, contentDescription, or visible text nodes. */
    protected fun waitForTextOrDescContains(fragment: String, timeoutMs: Long = 30_000): Boolean {
        val needle = fragment.lowercase()
        val end = System.currentTimeMillis() + timeoutMs
        var lastHierarchyCheck = 0L
        while (System.currentTimeMillis() < end) {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            if (root != null) {
                try {
                    if (findBoundsForTextInTree(root, needle) != null) return true
                } finally {
                    root.recycle()
                }
            }
            runCatching {
                device.findObject(By.descContains(fragment))?.let {
                    if (it.visibleBounds.height() > 4) return true
                }
            }
            runCatching {
                device.findObject(By.textContains(fragment))?.let {
                    if (it.visibleBounds.height() > 4) return true
                }
            }
            val now = System.currentTimeMillis()
            if (now - lastHierarchyCheck > 2_000) {
                lastHierarchyCheck = now
                if (windowHierarchyContains(fragment)) return true
            }
            Thread.sleep(250)
        }
        return false
    }

    protected fun windowHierarchyContains(needle: String): Boolean {
        val n = needle.lowercase()
        return runCatching {
            val f = File.createTempFile("e2e_ui", ".xml", instrumentation.targetContext.cacheDir)
            try {
                device.dumpWindowHierarchy(f)
                // Binder-safe cap: huge hierarchies can contribute to TransactionTooLarge when chained in failures.
                val text = f.readText().lowercase()
                val slice = if (text.length > 400_000) text.substring(0, 400_000) else text
                slice.contains(n)
            } finally {
                f.delete()
            }
        }.getOrDefault(false)
    }

    private fun findBoundsForTextInTree(node: AccessibilityNodeInfo, needle: String): Rect? {
        val t = "${node.text}\n${node.contentDescription}".lowercase()
        if (needle in t && node.isVisibleToUser) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 4 && r.height() > 4) return r
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            val found = findBoundsForTextInTree(c, needle)
            c.recycle()
            if (found != null) return found
        }
        return null
    }

    protected fun oauthRefreshRequestCount(): Int {
        val paths = listOf("/oauth/token", "/frontegg/identity/resources/auth/v1/user/token/refresh")
        return paths.sumOf { mock.requestCount(null, it) }
    }

    /** POST /oauth/token requests the mock received for [grantType] (authorization_code or refresh_token). */
    protected fun tokenRequests(grantType: String): List<CapturedRequest> =
        mock.requests("POST", "/oauth/token").filter { request ->
            runCatching { JSONObject(request.body).optString("grant_type") }.getOrNull() == grantType
        }

    protected fun waitForTokenRequests(grantType: String, count: Int, timeoutMs: Long = 90_000): List<CapturedRequest> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val matching = tokenRequests(grantType)
            if (matching.size >= count) return matching
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("Expected $count $grantType token request(s), the mock received ${matching.size}")
            }
            Thread.sleep(500)
        }
    }

    private fun dumpVisibleMarkers(): String {
        val markers = listOf(
            "UserPageRoot", "LoginPageRoot", "NoConnectionPageRoot",
            "AuthenticatedOfflineModeEnabled", "OfflineModeBadge",
        )
        val found = markers.filter { device.findObject(By.desc(it)) != null }
        return found.joinToString(", ").ifEmpty { "<none>" }
    }

    protected fun waitForUserEmail(email: String, timeoutMs: Long = 60_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        // Phase 1: wait WITHOUT pressing Back — let any in-flight OAuth redirect in the Custom Tab
        // complete naturally.  Pressing Back too early cancels the redirect.
        val firstWait = when {
            timeoutMs >= 360_000 -> (timeoutMs * 78) / 100
            timeoutMs >= 240_000 -> (timeoutMs * 72) / 100
            timeoutMs >= 120_000 -> (timeoutMs * 65) / 100
            else -> (timeoutMs * 3) / 5
        }
        var ok = device.wait(Until.hasObject(By.desc("UserPageRoot")), firstWait)
        if (!ok) {
            // Phase 2: redirect should be done by now; dismiss any lingering browser / system overlay
            dismissBrowserForegroundIfNeeded()
            dismissSystemDialogIfNeeded()
            val phase2Wait = ((deadline - System.currentTimeMillis()) * 2 / 3).coerceAtLeast(5_000)
            ok = device.wait(Until.hasObject(By.desc("UserPageRoot")), phase2Wait)
        }
        if (!ok) {
            // Phase 3: Custom Tab / activity stack stuck — empty tree, login visible without user,
            // or browser still foreground after phase 2.
            val vis = dumpVisibleMarkers()
            val chromeStillFg = foregroundPackage()?.let { isLikelyBrowserPackage(it) } == true
            val tryRecover =
                "<none>" in vis ||
                (vis.contains("LoginPageRoot") && !vis.contains("UserPageRoot")) ||
                chromeStillFg
            if (tryRecover) {
                runCatching { device.pressBack() }
                Thread.sleep(1_500)
                dismissBrowserForegroundIfNeeded()
                launchDemoActivityIntent()
                Thread.sleep(1_000)
                val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(8_000)
                ok = device.wait(Until.hasObject(By.desc("UserPageRoot")), remaining)
            }
        }
        if (!ok) {
            val fg = foregroundPackage()
            val vis = dumpVisibleMarkers()
            throw AssertionError(
                "Timeout waiting for contentDescription=UserPageRoot " +
                    "(foreground=$fg, expected=${targetPackageName()}, visibleMarkers=[$vis])",
            )
        }
        val textWait = (deadline - System.currentTimeMillis()).coerceAtLeast(10_000)
        waitForText(email, textWait)
    }

    protected fun descText(contentDescription: String): String? =
        runCatching { device.findObject(By.desc(contentDescription))?.text }.getOrNull()

    protected fun accessTokenVersion(contentDescription: String = "AccessTokenVersionValue"): Int {
        waitForDesc(contentDescription, 30_000)
        val n = descText(contentDescription)?.toIntOrNull()
            ?: throw AssertionError("No $contentDescription")
        return n
    }

    protected fun waitForAccessTokenVersionChange(
        from: Int,
        timeoutMs: Long = 30_000,
        contentDescription: String = "AccessTokenVersionValue",
    ): Int {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val v = descText(contentDescription)?.toIntOrNull()
            if (v != null && v != from) return v
            Thread.sleep(350)
        }
        throw AssertionError("Token version in $contentDescription did not change from $from")
    }

    protected fun waitDurationSeconds(seconds: Long) {
        Thread.sleep(TimeUnit.SECONDS.toMillis(seconds))
    }

    // ── New helpers for extended E2E test scenarios ──

    /** Enter text into a WebView input element by its HTML id attribute. */
    protected fun enterWebInput(elementId: String, text: String) {
        for (attempt in 0..3) {
            try {
                authWebView()
                    .withElement(findElement(Locator.ID, elementId))
                    .perform(webKeys(text))
                return
            } catch (_: Throwable) {
                Thread.sleep(2_000)
            }
        }
        throw AssertionError("Could not enter text into WebView input id=$elementId")
    }

    /** Click a WebView button by its HTML id attribute. */
    protected fun clickWebElement(elementId: String) {
        for (attempt in 0..3) {
            try {
                authWebView()
                    .withElement(findElement(Locator.ID, elementId))
                    .perform(webClick())
                return
            } catch (_: Throwable) {
                Thread.sleep(2_000)
            }
        }
        throw AssertionError("Could not click WebView element id=$elementId")
    }

    /** Login with magic code: tap the E2E button, wait for code page, enter code "123456", submit. */
    protected fun loginWithMagicCode() {
        waitForDesc("LoginPageRoot", 120_000)
        tapDesc("E2EMagicCodeButton")
        device.wait(Until.hasObject(By.clazz("android.webkit.WebView")), 30_000)
        Thread.sleep(10_000)
        enterWebInput("e2e-code-input", "123456")
        clickWebElement("e2e-magic-code-submit")
    }

    /** Login with magic link: tap the E2E button, wait for auto-redirect from mock server. */
    protected fun loginWithMagicLink() {
        waitForDesc("LoginPageRoot", 120_000)
        tapDesc("E2EMagicLinkButton")
        device.wait(Until.hasObject(By.clazz("android.webkit.WebView")), 30_000)
        // Magic link page auto-redirects after 3 seconds via JS setTimeout
        Thread.sleep(15_000)
    }

    /** Navigate to the forgot password flow. */
    protected fun navigateToForgotPassword() {
        waitForDesc("LoginPageRoot", 120_000)
        tapDesc("E2EForgotPasswordButton")
        device.wait(Until.hasObject(By.clazz("android.webkit.WebView")), 30_000)
        Thread.sleep(8_000)
    }

    /** Verify MFA page is shown by checking for the MFA code input via Espresso Web. */
    protected fun verifyMfaPage(type: String) {
        // WebView content may not be visible to UIAutomator (SDK loading overlay).
        // Use Espresso Web to verify the MFA form is present.
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            try {
                authWebView().withElement(findElement(Locator.ID, "e2e-mfa-code-input"))
                return
            } catch (_: Throwable) {
                Thread.sleep(2_000)
            }
        }
        throw AssertionError("MFA page for $type not found (e2e-mfa-code-input not in WebView)")
    }

    /** Submit MFA code in the WebView. */
    protected fun submitMfaCode(code: String) {
        enterWebInput("e2e-mfa-code-input", code)
        clickWebElement("e2e-mfa-submit")
    }

    /** Poll the SDK WebView for the step-up stub's challenge button (mirrors [verifyMfaPage]). */
    protected fun waitForStepUpChallenge(timeoutMs: Long = 30_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                authWebView().withElement(findElement(Locator.ID, "e2e-stepup-complete"))
                return
            } catch (_: Throwable) {
                Thread.sleep(2_000)
            }
        }
        throw AssertionError(
            "Step-up MFA challenge not rendered (#e2e-stepup-complete absent) — driver contract not honored",
        )
    }

    /** Verify an error message is visible in the WebView or accessibility tree. */
    protected fun verifyErrorMessage(expectedText: String) {
        if (waitForTextOrDescContains(expectedText, 15_000)) return
        // Fallback: check for the e2e-error element via Espresso Web
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            try {
                authWebView().withElement(findElement(Locator.ID, "e2e-error"))
                return // Found the error element
            } catch (_: Throwable) {
                Thread.sleep(1_000)
            }
        }
        throw AssertionError("Expected error '$expectedText' not found")
    }

    /** Verify an element is NOT visible by contentDescription. */
    protected fun verifyNoElement(contentDescription: String) {
        Thread.sleep(2_000)
        val found = device.findObject(By.desc(contentDescription))
        assert(found == null || found.visibleBounds.height() <= 0) {
            "Element '$contentDescription' should not be visible"
        }
    }

    /** Verify a text/element IS visible in the WebView. Uses both a11y tree and Espresso Web. */
    protected fun verifyWebText(expectedText: String, timeoutMs: Long = 20_000) {
        if (waitForTextOrDescContains(expectedText, timeoutMs / 2)) return
        // Fallback: try windowHierarchyContains which does a full XML dump
        val remaining = timeoutMs / 2
        val deadline = System.currentTimeMillis() + remaining
        while (System.currentTimeMillis() < deadline) {
            if (windowHierarchyContains(expectedText)) return
            Thread.sleep(1_000)
        }
        throw AssertionError("Expected text '$expectedText' not found in WebView")
    }

    /** Native Google sign-in asks [source] for the ID token instead of Credential Manager. */
    protected fun fakeGoogleIdTokenSource(source: GoogleIdTokenSource) {
        mockkObject(GoogleIdTokenSourceProvider)
        googleIdTokenSourceFaked = true
        every { GoogleIdTokenSourceProvider.getGoogleIdTokenSource(any()) } returns source
    }

    /** Replaces the SDK's passkey listener in the open login WebView, starting with the next page load. */
    protected fun installPasskeyListener(listener: FakePasskeyListener) {
        instrumentation.runOnMainSync {
            val loginWebView = requireNotNull(instrumentation.targetContext.fronteggAuth.webview) {
                "Login WebView is not open"
            }
            WebViewCompat.removeWebMessageListener(loginWebView, PasskeyWebListener.INTERFACE_NAME)
            WebViewCompat.addWebMessageListener(
                loginWebView,
                PasskeyWebListener.INTERFACE_NAME,
                setOf("*"),
                listener,
            )
        }
    }

    protected fun waitForWebElement(elementId: String, timeoutMs: Long = 30_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                authWebView().withElement(findElement(Locator.ID, elementId)).perform(webScrollIntoView())
                return
            } catch (_: Throwable) {
                Thread.sleep(2_000)
            }
        }
        throw AssertionError("WebView element id=$elementId not found")
    }

    /** Opens the embedded login box without a login hint and taps its Google button. */
    protected fun tapLoginBoxGoogleButton() {
        waitForDesc("LoginPageRoot", 120_000)
        tapDesc("E2EEmbeddedLoginBoxButton")
        device.wait(Until.hasObject(By.clazz("android.webkit.WebView")), 30_000)
        waitForWebElement("e2e-login-google", 120_000)
        clickWebElement("e2e-login-google")
    }

    protected fun waitForGoogleIdTokenRequest(source: FakeGoogleIdTokenSource, timeoutMs: Long = 60_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (source.requestedServerClientIds.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(250)
        }
        if (source.requestedServerClientIds.isEmpty()) {
            throw AssertionError("Native Google sign-in never asked for a Google ID token")
        }
    }

    protected fun assertSingleGooglePostLogin(expectedIdToken: String) {
        val postLogins = mock.requests("POST", LocalMockAuthServer.GOOGLE_POST_LOGIN_PATH)
        if (postLogins.size != 1) {
            throw AssertionError("Expected one Google post-login request, got ${postLogins.size}")
        }
        val query = "http://localhost${postLogins.single().target}".toHttpUrl()
        val sentIdToken = query.queryParameter("id_token")
        if (sentIdToken != expectedIdToken) {
            throw AssertionError("Google post-login sent idToken=$sentIdToken, expected $expectedIdToken")
        }
        val redirectUri = query.queryParameter("redirectUri").orEmpty()
        if (!redirectUri.endsWith("/oauth/account/social/success")) {
            throw AssertionError("Google post-login sent redirectUri=$redirectUri")
        }
    }

    protected fun assertRequestCount(method: String, path: String, expectedCount: Int) {
        val actualCount = mock.requestCount(method, path)
        if (actualCount != expectedCount) {
            throw AssertionError("Expected $expectedCount $method $path request(s), got $actualCount")
        }
    }

    /** The browser flow opens accounts.google.com, which CI can't reach, so a browser over the app is the signal. */
    protected fun waitForBrowserGoogleSignIn(timeoutMs: Long = 60_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (foregroundPackage()?.let { isLikelyBrowserPackage(it) } != true) {
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("Browser Google sign-in never opened a browser, foreground=${foregroundPackage()}")
            }
            Thread.sleep(500)
        }
        dismissBrowserForegroundIfNeeded()
    }

    /** Sends the app home, then brings the open login box back to the foreground. */
    protected fun backgroundAndResumeLoginBox() {
        device.pressHome()
        Thread.sleep(2_000)
        val resumeLoginBox = Intent(instrumentation.targetContext, EmbeddedAuthActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        instrumentation.targetContext.startActivity(resumeLoginBox)
        if (!waitUntilDemoWindowVisible(TimeUnit.SECONDS.toMillis(20))) {
            throw AssertionError("Login box did not return to the foreground")
        }
    }
}
