package com.frontegg.android.utils

import android.content.Context
import android.net.Uri
import android.util.Log
import com.frontegg.android.fronteggAuth
import com.frontegg.android.services.FronteggAuthService
import com.frontegg.android.services.StorageProvider
import java.security.MessageDigest
import java.util.Base64
import kotlin.time.Duration

class AuthorizeUrlGenerator(
    val context: Context
) {
    companion object {
        private val TAG = AuthorizeUrlGenerator::class.java.simpleName

        // PKCE code-verifier length. RFC 7636 §4.1 allows 43–128 characters;
        // 64 gives a comfortable ~380 bits of entropy over the 62-char alphabet.
        private const val CODE_VERIFIER_LENGTH = 64
        private const val STATE_LENGTH = 32
    }

    private var storage = StorageProvider.getInnerStorage()
    private val credentialManager = (context.fronteggAuth as FronteggAuthService).credentialManager
    private val clientId: String
        get() = storage.clientId
    private val applicationId: String?
        get() = storage.applicationId?.takeIf { it.isNotBlank() }
    private val baseUrl: String
        get() = storage.baseUrl

    private fun createRandomString(length: Int = 16): String {
        val allowedChars = ('A'..'Z') + ('a'..'z') + ('0'..'9')
        return (1..length)
            .map { allowedChars.random() }
            .joinToString("")
    }

    private fun generateCodeChallenge(codeVerifier: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val input = codeVerifier.toByteArray()
        val bytes = md.digest(input)
        val digest = Base64.getEncoder().encodeToString(bytes)

        return digest
            .replace("=", "")
            .replace("+", "-")
            .replace("/", "_")

    }


    /**
     * Generates an OAuth authorization URL with PKCE.
     *
     * @param loginHint Optional email hint to pre-fill the login form.
     * @param loginAction Optional direct login action (e.g., social login provider).
     * @param preserveCodeVerifier Whether to reuse an existing code verifier.
     * @param stepUp Whether this is a step-up authentication request.
     * @param maxAge Maximum age for step-up authentication.
     * @param formAction Form action for direct login.
     * @param organization Optional tenant/organization alias for custom login per tenant.
     *                     When provided, the user will see the customized login experience
     *                     for that specific tenant.
     * @return A pair of (authorization URL, code verifier).
     */
    fun generate(
        loginHint: String? = null,
        loginAction: String? = null,
        preserveCodeVerifier: Boolean? = false,
        stepUp: Boolean? = null,
        maxAge: Duration? = null,
        formAction: String? = null,
        organization: String? = null,
    ): Pair<String, String> {
        val nonce = createRandomString()

        val state = createRandomString(STATE_LENGTH)

        val codeVerifier: String = if (preserveCodeVerifier == true) {
            credentialManager.getCodeVerifier()!!
        } else {
            // RFC 7636 §4.1 requires a 43–128 character code verifier.
            createRandomString(CODE_VERIFIER_LENGTH)
        }
        credentialManager.registerPendingOAuth(state, codeVerifier)

        val codeChallenge = generateCodeChallenge(codeVerifier)

        val redirectUrl = Constants.oauthCallbackUrl(baseUrl)

        val authorizeUrlBuilder = Uri.Builder()
            .encodedPath(baseUrl)
            .appendEncodedPath("oauth/authorize")
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("client_id", applicationId ?: clientId)
            .appendQueryParameter("scope", "openid email profile")
            .appendQueryParameter("redirect_uri", redirectUrl)
            .appendQueryParameter("code_challenge", codeChallenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("nonce", nonce)
            .appendQueryParameter("state", state)


        if (stepUp == true) {
            authorizeUrlBuilder.appendQueryParameter(
                "acr_values",
                "http://schemas.openid.net/pape/policies/2007/06/multi-factor"
            )
            if (maxAge != null) {
                authorizeUrlBuilder.appendQueryParameter(
                    "max_age",
                    maxAge.inWholeSeconds.toString()
                )
            }
        } else {
            authorizeUrlBuilder.appendQueryParameter("prompt", "login")
        }

        if (loginHint != null) {
            authorizeUrlBuilder.appendQueryParameter("login_hint", loginHint)
        }

        // Add organization parameter for custom login per tenant
        if (organization != null) {
            authorizeUrlBuilder.appendQueryParameter("organization", organization)
        }

        if (loginAction != null) {
            authorizeUrlBuilder.appendQueryParameter("login_direct_action", loginAction)
            
            // Add form action if provided
            if (formAction != null) {
                authorizeUrlBuilder.appendQueryParameter("form_action", formAction)
            }
            
            return Pair(authorizeUrlBuilder.build().toString(), codeVerifier)
        }

        val url = authorizeUrlBuilder.build().toString()
        Log.d(TAG, "Generated url: ${LogUrlSanitizer.sanitize(url)}")

        return Pair(url, codeVerifier)
    }
}


