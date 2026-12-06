package com.frontegg.android.utils

import android.content.Context
import android.net.Uri
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.frontegg.android.FronteggApp
import com.frontegg.android.services.CredentialManager
import com.frontegg.android.services.FronteggAppService
import com.frontegg.android.services.FronteggAuthService
import com.frontegg.android.services.FronteggInnerStorage
import com.frontegg.android.services.StorageProvider
import com.frontegg.android.testUtils.FakeAndroidKeyStoreProvider
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkClass
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AuthorizeUrlGeneratorTest {
    private lateinit var authorizeUrlGenerator: AuthorizeUrlGenerator
    private lateinit var credentialManager: CredentialManager
    private lateinit var fronteggApp: FronteggApp
    private lateinit var fronteggAuth: FronteggAuthService
    private val mockContext = mockk<Context>()
    private val mockStorage = mockk<FronteggInnerStorage>()
    private val baseUrl = "https://base.url.com/"
    private val clientId = "Test Client Id"

    @Before
    fun setUp() {
        fronteggApp = mockkClass(FronteggAppService::class)
        fronteggAuth = mockkClass(FronteggAuthService::class)

        credentialManager = mockkClass(CredentialManager::class)
        mockkObject(FronteggApp.Companion)
        mockkObject(FronteggApp)
        every { FronteggApp.instance } returns fronteggApp

        every { fronteggApp.auth }.returns(fronteggAuth)
        every { fronteggAuth.credentialManager }.returns(credentialManager)

        every { mockStorage.clientId }.returns(clientId)
        every { mockStorage.applicationId }.returns(null)
        every { mockStorage.baseUrl }.returns(baseUrl)
        every { mockStorage.packageName }.returns("test.com")
        every { mockStorage.useAssetsLinks }.returns(false)

        mockkObject(StorageProvider)
        every { StorageProvider.getInnerStorage() }.returns(mockStorage)

        every { credentialManager.saveCodeVerifier(any()) }.returns(true)
        every { credentialManager.registerPendingOAuth(any(), any()) } just Runs

        authorizeUrlGenerator = AuthorizeUrlGenerator(mockContext)
    }

    @After
    fun tearDown() {
        unmockkObject(PKCEUtils)
    }

    @Test
    fun `query parameter should contains baseUrl and oauth_authorize path`() {
        val url = authorizeUrlGenerator.generate()

        assert(url.first.contains(baseUrl))
        assert(url.first.contains("/oauth/authorize"))
    }

    @Test
    fun `should contains response_type query parameter`() {
        val url = authorizeUrlGenerator.generate()
        val uri = Uri.parse(url.first)

        val responseType = uri.getQueryParameter("response_type")
        assert(responseType != null)
        assert(responseType == "code")
    }

    @Test
    fun `should contains client_id query parameter`() {
        val url = authorizeUrlGenerator.generate()
        val uri = Uri.parse(url.first)

        val clientId = uri.getQueryParameter("client_id")
        assert(clientId != null)
        assert(clientId == clientId)
    }

    @Test
    fun `client_id query parameter should be applicationId if applicationId not null`() {
        every { mockStorage.applicationId }.returns("Test Application Id")
        val url = AuthorizeUrlGenerator(mockContext).generate()
        every { mockStorage.applicationId }.returns(null)
        val uri = Uri.parse(url.first)

        val clientId = uri.getQueryParameter("client_id")
        assert(clientId != null)
        assert(clientId == "Test Application Id")
    }

    @Test
    fun `should contains scope query parameter`() {
        val url = authorizeUrlGenerator.generate()
        val uri = Uri.parse(url.first)

        val scope = uri.getQueryParameter("scope")
        assert(scope != null)
        assert(scope == "openid email profile")
    }

    @Test
    fun `should contains redirect_uri query parameter`() {
        mockkObject(Constants.Companion)
        every { Constants.oauthCallbackUrl(baseUrl) }.returns("oauthCallbackUrl")

        val url = authorizeUrlGenerator.generate()
        val uri = Uri.parse(url.first)

        val redirectUri = uri.getQueryParameter("redirect_uri")
        assert(redirectUri != null)
        assert(redirectUri == "oauthCallbackUrl")
    }

    @Test
    fun `should contains code_challenge query parameter`() {
        val url = authorizeUrlGenerator.generate()
        val uri = Uri.parse(url.first)


        val codeChallenge = uri.getQueryParameter("code_challenge")
        assert(codeChallenge != null)
    }

    @Test
    fun `should contains code_challenge_method query parameter`() {
        val url = authorizeUrlGenerator.generate()
        val uri = Uri.parse(url.first)

        val codeChallengeMethod =
            uri.getQueryParameter("code_challenge_method")
        assert(codeChallengeMethod != null)
        assert(codeChallengeMethod == "S256")
    }

    @Test
    fun `should contains nonce query parameter`() {
        val url = authorizeUrlGenerator.generate()
        val uri = Uri.parse(url.first)

        val nonce = uri.getQueryParameter("nonce")
        assert(nonce != null)
    }

    @Test
    fun `should not contains loginHint query parameter`() {
        val url = authorizeUrlGenerator.generate()
        val uri = Uri.parse(url.first)

        val loginHint = uri.getQueryParameter("login_hint")
        assert(loginHint == null)
    }

    @Test
    fun `should contains loginHint query parameter if pass value to generate call`() {
        val url = authorizeUrlGenerator.generate(loginHint = "loginHint@mail.com")
        val uri = Uri.parse(url.first)

        val loginHint = uri.getQueryParameter("login_hint")
        assert(loginHint != null)
        assert(loginHint == "loginHint@mail.com")
    }

    @Test
    fun `generate should contains base url and oauth_authorize path if pass loginAction to generate`() {
        val url = authorizeUrlGenerator.generate(loginAction = "loginAction")

        assert(url.first.contains(baseUrl))
        assert(url.first.contains("/oauth/authorize"))
    }

    @Test
    fun `generate with loginAction should contains login_direct_action query parameter`() {
        val url = authorizeUrlGenerator.generate(loginAction = "loginAction")
        val uri = Uri.parse(url.first)
        val loginDirectAction = uri.getQueryParameter("login_direct_action")
        assert(loginDirectAction != null)
        assert(loginDirectAction == "loginAction")
    }

    @Test
    fun `generate with loginAction should contains prompt query parameter`() {
        val url = authorizeUrlGenerator.generate(loginAction = "loginAction")
        val uri = Uri.parse(url.first)
        val prompt = uri.getQueryParameter("prompt")
        assert(prompt != null)
        assert(prompt == "login")
    }

    @Test
    fun `generate with preserveCodeVerifier should call credentialManager_getCodeVerifier`() {
        every { credentialManager.getCodeVerifier() }.returns("CodeVerifier")

        authorizeUrlGenerator.generate(preserveCodeVerifier = true)

        verify { credentialManager.getCodeVerifier() }
    }

    @Test
    fun `generate registers the url state with the code verifier it returns`() {
        val (url, codeVerifier) = authorizeUrlGenerator.generate(preserveCodeVerifier = false)
        val state = Uri.parse(url).getQueryParameter("state")

        assert(!state.isNullOrEmpty())
        verify { credentialManager.registerPendingOAuth(state!!, codeVerifier) }
    }

    @Test
    fun `each authorize url resolves to the verifier matching its own code challenge after a later login`() {
        unmockkStatic(EncryptedSharedPreferences::class)
        FakeAndroidKeyStoreProvider.setup()
        val realCredentialManager = CredentialManager(ApplicationProvider.getApplicationContext())
        every { fronteggAuth.credentialManager }.returns(realCredentialManager)
        val generator = AuthorizeUrlGenerator(mockContext)

        val firstUri = Uri.parse(generator.generate().first)
        val secondUri = Uri.parse(generator.generate().first)

        val firstVerifier = realCredentialManager.resolveCodeVerifier(firstUri.getQueryParameter("state"))
        val secondVerifier = realCredentialManager.resolveCodeVerifier(secondUri.getQueryParameter("state"))
        assert(PKCEUtils.generateCodeChallenge(firstVerifier!!) == firstUri.getQueryParameter("code_challenge"))
        assert(PKCEUtils.generateCodeChallenge(secondVerifier!!) == secondUri.getQueryParameter("code_challenge"))
        realCredentialManager.clear()
    }

    @Test
    fun `generate uses a different state for each authorize url`() {
        val firstState = Uri.parse(authorizeUrlGenerator.generate().first).getQueryParameter("state")
        val secondState = Uri.parse(authorizeUrlGenerator.generate().first).getQueryParameter("state")

        assert(firstState != secondState)
    }

    @Test
    fun `generate takes the code verifier from PKCEUtils and derives the RFC 7636 challenge`() {
        val rfcExampleVerifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        mockkObject(PKCEUtils)
        every { PKCEUtils.generateCodeVerifier() } returns rfcExampleVerifier

        val (url, codeVerifier) = authorizeUrlGenerator.generate()

        assert(codeVerifier == rfcExampleVerifier)
        assert(Uri.parse(url).getQueryParameter("code_challenge") == "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM")
    }

    @Test
    fun `generate takes state and nonce from the PKCEUtils secure generator`() {
        val expectedState = "S".repeat(32)
        val expectedNonce = "N".repeat(16)
        mockkObject(PKCEUtils)
        every { PKCEUtils.generateSecureRandomString(32) } returns expectedState
        every { PKCEUtils.generateSecureRandomString(16) } returns expectedNonce

        val uri = Uri.parse(authorizeUrlGenerator.generate().first)

        assert(uri.getQueryParameter("state") == expectedState)
        assert(uri.getQueryParameter("nonce") == expectedNonce)
    }

    @Test
    fun `state and nonce use the alphanumeric charset and expected lengths`() {
        val uri = Uri.parse(authorizeUrlGenerator.generate().first)
        val alphanumeric = Regex("^[A-Za-z0-9]+$")

        val state = uri.getQueryParameter("state")!!
        val nonce = uri.getQueryParameter("nonce")!!

        assert(state.length == 32 && state.matches(alphanumeric)) { "state was $state" }
        assert(nonce.length == 16 && nonce.matches(alphanumeric)) { "nonce was $nonce" }
    }

    @Test
    fun `code verifier length should comply with RFC 7636 (43 to 128 chars)`() {
        val (_, codeVerifier) = authorizeUrlGenerator.generate()

        assert(codeVerifier.length in 43..128) {
            "PKCE code_verifier must be 43-128 characters per RFC 7636 §4.1, was ${codeVerifier.length}"
        }
    }
}
