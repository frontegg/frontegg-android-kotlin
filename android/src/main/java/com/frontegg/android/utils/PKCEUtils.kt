package com.frontegg.android.utils

import android.util.Base64
import android.util.Log
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * PKCE (Proof Key for Code Exchange) utilities
 */
object PKCEUtils {
    private const val TAG = "PKCEUtils"
    private const val CODE_VERIFIER_LENGTH = 64
    private const val CODE_CHALLENGE_METHOD = "S256"
    private const val ALPHANUMERIC_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    private val secureRandom = SecureRandom()

    /**
     * Generate a cryptographically random code verifier
     * @return RFC 7636 code verifier of 64 alphanumeric characters
     */
    fun generateCodeVerifier(): String {
        return generateSecureRandomString(CODE_VERIFIER_LENGTH)
    }

    internal fun generateSecureRandomString(length: Int): String {
        val randomString = StringBuilder(length)
        repeat(length) {
            randomString.append(ALPHANUMERIC_CHARS[secureRandom.nextInt(ALPHANUMERIC_CHARS.length)])
        }
        return randomString.toString()
    }

    /**
     * Generate code challenge from code verifier using SHA256
     * @param codeVerifier The code verifier
     * @return Base64URL-encoded code challenge
     */
    fun generateCodeChallenge(codeVerifier: String): String {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val hash = digest.digest(codeVerifier.toByteArray())
            Base64.encodeToString(hash, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to generate code challenge", e)
            ""
        }
    }

    /**
     * Get code verifier from WebView storage
     * @param context Android context
     * @return Code verifier from storage or generated new one
     */
    fun getCodeVerifierFromWebview(context: android.content.Context): String {
        return try {
            val credentialManager = com.frontegg.android.services.CredentialManager(context)
            val storedVerifier = credentialManager.get(com.frontegg.android.utils.CredentialKeys.CODE_VERIFIER)
            
            if (!storedVerifier.isNullOrEmpty()) {
                Log.d(TAG, "Using stored code verifier")
                storedVerifier
            } else {
                val newVerifier = generateCodeVerifier()
                credentialManager.save(com.frontegg.android.utils.CredentialKeys.CODE_VERIFIER, newVerifier)
                Log.d(TAG, "Generated new code verifier")
                newVerifier
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get code verifier from WebView", e)
            generateCodeVerifier()
        }
    }
}
