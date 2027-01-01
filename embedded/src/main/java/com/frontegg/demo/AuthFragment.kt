package com.frontegg.demo

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.frontegg.android.fronteggAuth
import com.frontegg.demo.databinding.FragmentAuthBinding
import kotlinx.coroutines.launch

class AuthFragment : Fragment() {

    companion object {
        /** Set by E2E "seed" button; consumed by Request Authorize flow. */
        var e2eRequestAuthorizeRefreshToken: String? = null
    }

    private var _binding: FragmentAuthBinding? = null

    /**
     * Binding property, only valid between onCreateView and onDestroyView.
     * This ensures safe access to UI elements within the fragment's lifecycle.
     */
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentAuthBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        /**
         * Handles user login via the Embedded Frontegg WebView login dialog.
         * Organization (for Login per Account) is read from BuildConfig at SDK init via FronteggConstantsProvider.
         */
        binding.loginButton.setOnClickListener {
            requireContext().fronteggAuth.login(requireActivity()) {
                Log.d("AuthFragment", "Login callback")
            }
        }

        if (DemoEmbeddedTestMode.isEnabled) {
            binding.root.contentDescription = "LoginPageRoot"
            binding.e2eControls.visibility = View.VISIBLE
            collectStateFlowMarkers()

            binding.e2eEmbeddedPasswordButton.setOnClickListener {
                requireContext().fronteggAuth.login(
                    requireActivity(),
                    loginHint = DemoEmbeddedTestMode.EMBEDDED_PASSWORD_EMAIL,
                ) { Log.d("AuthFragment", "E2E password login") }
            }
            binding.e2eEmbeddedSamlButton.setOnClickListener {
                requireContext().fronteggAuth.login(
                    requireActivity(),
                    loginHint = DemoEmbeddedTestMode.EMBEDDED_SAML_EMAIL,
                ) { Log.d("AuthFragment", "E2E SAML login") }
            }
            binding.e2eEmbeddedOidcButton.setOnClickListener {
                requireContext().fronteggAuth.login(
                    requireActivity(),
                    loginHint = DemoEmbeddedTestMode.EMBEDDED_OIDC_EMAIL,
                ) { Log.d("AuthFragment", "E2E OIDC login") }
            }
            binding.e2eEmbeddedGoogleSocialButton.setOnClickListener {
                // Use directLoginAction (single call, same code path as Custom SSO which works on
                // CI emulators). The previous implementation called login() AND
                // loginWithSocialLoginProvider() in parallel, racing two separate Custom Tab
                // launches against each other and against the EmbeddedAuthActivity startup.
                // The mock server's authorizePage() already handles social-login/google via
                // login_direct_action — this single call routes through that proven path.
                requireContext().fronteggAuth.directLoginAction(
                    requireActivity(),
                    "social-login",
                    "google",
                ) { Log.d("AuthFragment", "E2E google social") }
            }
            binding.e2eSeedRequestAuthorizeButton.setOnClickListener {
                e2eRequestAuthorizeRefreshToken = DemoEmbeddedTestMode.REQUEST_AUTHORIZE_REFRESH_TOKEN
            }
            binding.e2eCustomSsoButton.setOnClickListener {
                val url = DemoEmbeddedTestMode.customSsoUrl(requireContext().fronteggAuth.baseUrl)
                requireContext().fronteggAuth.directLoginAction(requireActivity(), "direct", url) {
                    Log.d("AuthFragment", "E2E custom SSO")
                }
            }
            binding.e2eDirectSocialButton.setOnClickListener {
                val url = DemoEmbeddedTestMode.directSocialLoginUrl(requireContext().fronteggAuth.baseUrl)
                requireContext().fronteggAuth.directLoginAction(
                    requireActivity(),
                    "direct",
                    url,
                    callback = { Log.d("AuthFragment", "E2E direct social") },
                )
            }
            binding.e2eMagicCodeButton.setOnClickListener {
                requireContext().fronteggAuth.login(
                    requireActivity(),
                    loginHint = DemoEmbeddedTestMode.MAGIC_CODE_EMAIL,
                ) { Log.d("AuthFragment", "E2E magic code login") }
            }
            binding.e2eMagicLinkButton.setOnClickListener {
                requireContext().fronteggAuth.login(
                    requireActivity(),
                    loginHint = DemoEmbeddedTestMode.MAGIC_LINK_EMAIL,
                ) { Log.d("AuthFragment", "E2E magic link login") }
            }
            binding.e2eSmsLoginButton.setOnClickListener {
                requireContext().fronteggAuth.login(
                    requireActivity(),
                    loginHint = DemoEmbeddedTestMode.SMS_LOGIN_EMAIL,
                ) { Log.d("AuthFragment", "E2E SMS login") }
            }
            binding.e2eUsernameLoginButton.setOnClickListener {
                requireContext().fronteggAuth.login(
                    requireActivity(),
                    loginHint = DemoEmbeddedTestMode.USERNAME_LOGIN_EMAIL,
                ) { Log.d("AuthFragment", "E2E username login") }
            }
            binding.e2eMfaAuthenticatorButton.setOnClickListener {
                requireContext().fronteggAuth.login(
                    requireActivity(),
                    loginHint = DemoEmbeddedTestMode.MFA_AUTHENTICATOR_EMAIL,
                ) { Log.d("AuthFragment", "E2E MFA authenticator login") }
            }
            binding.e2eMfaSmsButton.setOnClickListener {
                requireContext().fronteggAuth.login(
                    requireActivity(),
                    loginHint = DemoEmbeddedTestMode.MFA_SMS_EMAIL,
                ) { Log.d("AuthFragment", "E2E MFA SMS login") }
            }
            binding.e2eForgotPasswordButton.setOnClickListener {
                requireContext().fronteggAuth.login(
                    requireActivity(),
                    loginHint = DemoEmbeddedTestMode.FORGOT_PASSWORD_EMAIL,
                ) { Log.d("AuthFragment", "E2E forgot password") }
            }
            binding.e2eSignupButton.setOnClickListener {
                requireContext().fronteggAuth.login(
                    requireActivity(),
                    loginHint = DemoEmbeddedTestMode.TOS_SIGNUP_EMAIL,
                ) { Log.d("AuthFragment", "E2E signup") }
            }
            binding.e2eCustomLoginBoxButton.setOnClickListener {
                requireContext().fronteggAuth.login(
                    requireActivity(),
                    loginHint = DemoEmbeddedTestMode.CUSTOM_LOGIN_BOX_EMAIL,
                ) { Log.d("AuthFragment", "E2E custom login box") }
            }
            binding.e2eConfirmActivationButton.setOnClickListener {
                requireContext().fronteggAuth.login(
                    requireActivity(),
                    loginHint = DemoEmbeddedTestMode.ACTIVATION_EMAIL,
                ) { Log.d("AuthFragment", "E2E confirm activation") }
            }
            binding.e2eConfirmInvitationButton.setOnClickListener {
                requireContext().fronteggAuth.login(
                    requireActivity(),
                    loginHint = DemoEmbeddedTestMode.INVITATION_EMAIL,
                ) { Log.d("AuthFragment", "E2E confirm invitation") }
            }
            binding.e2eConfirmUnlockButton.setOnClickListener {
                requireContext().fronteggAuth.login(
                    requireActivity(),
                    loginHint = DemoEmbeddedTestMode.UNLOCK_EMAIL,
                ) { Log.d("AuthFragment", "E2E confirm unlock") }
            }
            binding.e2eEmbeddedLoginBoxButton.setOnClickListener {
                requireContext().fronteggAuth.login(requireActivity()) {
                    Log.d("AuthFragment", "E2E login box")
                }
            }
            binding.e2eNativeGoogleButton.setOnClickListener {
                requireContext().fronteggAuth.loginWithGoogle(requireActivity()) { error ->
                    Log.d("AuthFragment", "E2E native Google sign-in finished, error=${error?.message}")
                }
            }
        }

        /**
         * Handles login via Google using Frontegg's direct social login.
         * Opens a WebView login dialog for Google authentication.
         */
        binding.googleLoginButton.setOnClickListener {
            requireContext().fronteggAuth.directLoginAction(
                requireActivity(),
                "social-login",
                "google",
                callback = {
                    Log.d("AuthFragment", "Google Social Login Callback")
                },
            )
        }

        /**
         * Handles login via Apple ID using Frontegg's direct login method.
         * Opens an Apple authentication WebView.
         */
        binding.directAppleLoginButton.setOnClickListener {
            requireContext().fronteggAuth.directLoginAction(
                requireActivity(),
                "direct",
                "https://appleid.apple.com/auth/authorize?response_type=code&response_mode=form_post&redirect_uri=https%3A%2F%2Fauth.davidantoon.me%2Fidentity%2Fresources%2Fauth%2Fv2%2Fuser%2Fsso%2Fapple%2Fpostlogin&scope=openid+name+email&state=%7B%22oauthState%22%3A%22eyJGUk9OVEVHR19PQVVUSF9SRURJUkVDVF9BRlRFUl9MT0dJTiI6ImNvbS5mcm9udGVnZy5kZW1vOi8vYXV0aC5kYXZpZGFudG9vbi5tZS9pb3Mvb2F1dGgvY2FsbGJhY2siLCJGUk9OVEVHR19PQVVUSF9TVEFURV9BRlRFUl9MT0dJTiI6IjQ1MDVkMzljLTg0ZTctNDhiZi1hMzY3LTVmMjhmMmZlMWU1YiJ9%22%2C%22provider%22%3A%22apple%22%2C%22appId%22%3A%22%22%2C%22action%22%3A%22login%22%7D&client_id=com.frontegg.demo.client",
                callback = {
                    Log.d("AuthFragment", "Direct Apple Login Callback")
                },
            )
        }

        /**
         * Handles login via a custom social login provider.
         * Opens a WebView login dialog for the configured provider.
         */
        binding.customSocialLogin.setOnClickListener {
            requireContext().fronteggAuth.directLoginAction(
                requireActivity(),
                "custom-social-login",
                "6fbe9b2d-bfce-4804-aa4b-a1503db588ae",
                callback = {
                    Log.d("AuthFragment", "Custom Social Login Callback")
                },
            )
        }

        /**
         * Requests authorization using refresh tokens.
         * Tokens must be obtained from Frontegg identity-server APIs (e.g. POST
         * /frontegg/identity/resources/users/v1/signUp). Optionally, a device token
         * cookie can be provided for additional security.
         * The demo reads them from FRONTEGG_DEMO_REFRESH_TOKEN and FRONTEGG_DEMO_DEVICE_TOKEN_COOKIE (optional)
         * in frontegg.properties.
         */
        if (!DemoEmbeddedTestMode.isEnabled && BuildConfig.FRONTEGG_DEMO_REFRESH_TOKEN.isEmpty()) {
            binding.requestAuthorizedWithTokensButton.isEnabled = false
            binding.requestAuthorizedWithTokensButton.text =
                "Set FRONTEGG_DEMO_REFRESH_TOKEN in frontegg.properties"
        }

        binding.requestAuthorizedWithTokensButton.setOnClickListener {
            val rt = if (DemoEmbeddedTestMode.isEnabled) {
                e2eRequestAuthorizeRefreshToken ?: DemoEmbeddedTestMode.REQUEST_AUTHORIZE_REFRESH_TOKEN
            } else {
                BuildConfig.FRONTEGG_DEMO_REFRESH_TOKEN
            }
            requireContext().fronteggAuth.requestAuthorize(
                refreshToken = rt,
                deviceTokenCookie = if (DemoEmbeddedTestMode.isEnabled) null else BuildConfig.FRONTEGG_DEMO_DEVICE_TOKEN_COOKIE.ifEmpty { null }
            ) { result ->
                result.onSuccess { user ->
                    Log.d("FronteggAuth", "User authorized: ${user.name}")
                }.onFailure { error ->
                    Log.e("FronteggAuth", "Authorization failed: ${error.message}")
                }
            }
        }

        /**
         * Handles login with a specific organization alias ("test").
         * Uses Login per Account flow so the user is routed to that org's login experience.
         */
        binding.loginWithOrganizationButton.setOnClickListener {
            requireContext().fronteggAuth.login(
                requireActivity(),
                organization = "test"
            ) {
                Log.d("AuthFragment", "Login with Organization callback")
            }
        }

        /**
         * Initiates authentication using Passkeys.
         * Passkeys allow for passwordless login using secure device authentication.
         */
        binding.passkeysButton.setOnClickListener {
            requireContext().fronteggAuth.loginWithPasskeys(
                requireActivity(),
                callback = {
                    Log.d("AuthFragment", "Passkeys Login Callback")
                },
            )
        }

        /**
         * Opens the Frontegg Android Kotlin documentation in the default browser.
         * This button is part of the footer and provides quick access to the official documentation.
         */
        binding.footer.docsButton.setOnClickListener {
            val intent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://android-kotlin-guide.frontegg.com/#/")
            )
            startActivity(intent)
        }

        /**
         * Opens the Frontegg Android Kotlin GitHub repository in the default browser.
         * This button is part of the footer and provides quick access to the source code and issues.
         */
        binding.footer.githubButton.setOnClickListener {
            val intent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://github.com/frontegg/frontegg-android-kotlin")
            )
            startActivity(intent)
        }

        /**
         * Opens the Slack OAuth authorization page in the default browser.
         * This button is part of the footer and allows users to connect with the Frontegg community on Slack.
         */
        binding.footer.slackButton.setOnClickListener {
            val intent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://slack.com/oauth/authorize?client_id=1234567890.1234567890&scope=identity.basic,identity.email,identity.team,identity.avatar")
            )
            startActivity(intent)
        }

        /**
         * Opens the Frontegg sign-up page in the default browser.
         * This button is part of the footer's sign-up banner and allows users to create their own Frontegg account.
         */
        binding.footer.signUpButton.setOnClickListener {
            val intent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://frontegg-prod.frontegg.com/oauth/account/sign-up")
            )
            startActivity(intent)
        }
    }

    private fun collectStateFlowMarkers() {
        val auth = requireContext().fronteggAuth
        binding.e2eStateFlowIsAuthenticated.visibility = View.VISIBLE
        binding.e2eStateFlowUserEmail.visibility = View.VISIBLE
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    auth.isAuthenticated.stateFlow.collect { authenticated ->
                        binding.e2eStateFlowIsAuthenticated.text = authenticated.toString()
                    }
                }
                launch {
                    auth.user.stateFlow.collect { user ->
                        val email = user?.let { runCatching { it.email }.getOrNull() }
                        binding.e2eStateFlowUserEmail.text = email ?: "none"
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null // Prevents memory leaks by nullifying the binding reference.
    }
}
