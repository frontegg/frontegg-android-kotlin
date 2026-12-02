package com.frontegg.android.utils

@Suppress("UNUSED_PARAMETER")
public enum class CredentialKeys(key: String) {
    ACCESS_TOKEN("access_token"),
    REFRESH_TOKEN("refresh_token"),
    CODE_VERIFIER("code_verifier"),
    PENDING_OAUTH_VERIFIERS("pending_oauth_verifiers"),
    SELECTED_REGION("selected_region"),
    CURRENT_TENANT_ID("current_tenant_id")
}