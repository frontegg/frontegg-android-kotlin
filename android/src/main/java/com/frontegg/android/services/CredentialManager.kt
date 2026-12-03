package com.frontegg.android.services

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.frontegg.android.models.User
import com.frontegg.android.utils.CredentialKeys
import com.google.gson.Gson
import com.google.gson.JsonParser
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey


open class CredentialManager(val context: Context) {
    companion object {
        private const val SHARED_PREFERENCES_NAME: String =
            "com.frontegg.services.CredentialManager"
        private val TAG = CredentialManager::class.java.simpleName
        private const val KEY_LAST_TENANT_ID_PREFIX = "last_tenant_id_user_"
        private const val KEY_OFFLINE_USER = "user_me"
        private const val MAX_PENDING_OAUTH_VERIFIERS = 10
        private val pendingOAuthLock = Any()
    }

    private var sp: SharedPreferences;
    private var enableSessionPerTenant: Boolean = false
    private val gson = Gson()

    private fun createKeyStore(): KeyStore {
        val keyStore = KeyStore.getInstance("AndroidKeyStore")
        keyStore.load(null)
        keyStore.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
        return keyStore
    }

    fun clearSharedPreference(context: Context) {
        context.getSharedPreferences(SHARED_PREFERENCES_NAME, Context.MODE_PRIVATE).edit().clear()
            .apply()
    }

    /**
     * Clears both encrypted credential prefs and the legacy plain prefs file.
     * Used by embedded demo E2E when bootstrap requests a full reset — [clearSharedPreference] alone
     * does not wipe [sp] (EncryptedSharedPreferences), so tokens could survive and keep the user logged in.
     */
    @SuppressLint("ApplySharedPref")
    fun wipeAllStoredCredentials() {
        try {
            sp.edit().clear().commit()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clear encrypted prefs, deleting file", e)
            deleteSharedPreferencesFile()
        }
        context.getSharedPreferences(SHARED_PREFERENCES_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun deleteSharedPreferencesFile() {
        try {
            val prefsDir = java.io.File(context.applicationInfo.dataDir, "shared_prefs")
            java.io.File(prefsDir, "$SHARED_PREFERENCES_NAME.xml").delete()
        } catch (e: Exception) {
            Log.w(TAG, "Could not delete prefs file", e)
        }
    }

    private fun createSecretKey(alias: String): SecretKey {
        val keyGenerator =
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")

        keyGenerator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )

        return keyGenerator.generateKey()
    }

    private fun getSecretKey(keyStore: KeyStore, alias: String): SecretKey {
        return if (keyStore.containsAlias(alias)) {
            (keyStore.getEntry(alias, null) as KeyStore.SecretKeyEntry).secretKey
        } else {
            this.createSecretKey(alias)
        }
    }

    init {

        try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            sp = EncryptedSharedPreferences.create(
                context,
                SHARED_PREFERENCES_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            val msgs = buildList {
                e.message?.let(::add)
                e.cause?.message?.let(::add)
            }.joinToString(" | ").lowercase()
            if ("signature/mac verification failed" in msgs || "could not decrypt key" in msgs
                || "decryption failed" in msgs
            ) {
                Log.w(TAG, "Encryption key corrupted, recreating master key", e)
                val masterKey = reinitializeMasterKey()
                sp = EncryptedSharedPreferences.create(
                    context,
                    SHARED_PREFERENCES_NAME,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
            } else {
                throw e
            }
        }
    }

    private fun reinitializeMasterKey(): MasterKey {
        val keyStore = this.createKeyStore()
        getSecretKey(keyStore, SHARED_PREFERENCES_NAME)
        clearSharedPreference(this.context)
        return MasterKey.Builder(context)
            .setKeyGenParameterSpec(
                KeyGenParameterSpec.Builder(
                    MasterKey.DEFAULT_MASTER_KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            .build()
    }

    fun setEnableSessionPerTenant(enabled: Boolean) {
        this.enableSessionPerTenant = enabled
    }

    /**
     * Persist the last selected tenant for a specific user on this device.
     * This is intentionally NOT tied to the current session/token storage and must survive logout.
     */
    fun saveLastTenantIdForUser(userId: String, tenantId: String?): Boolean {
        if (userId.isBlank()) return false
        val key = "$KEY_LAST_TENANT_ID_PREFIX$userId"
        with(sp.edit()) {
            if (tenantId.isNullOrBlank()) {
                remove(key)
            } else {
                putString(key, tenantId)
            }
            apply()
            return commit()
        }
    }

    fun getLastTenantIdForUser(userId: String): String? {
        if (userId.isBlank()) return null
        return sp.getString("$KEY_LAST_TENANT_ID_PREFIX$userId", null)
    }

    fun getCurrentTenantId(): String? {
        return sp.getString(CredentialKeys.CURRENT_TENANT_ID.toString(), null)
    }

    fun setCurrentTenantId(tenantId: String?): Boolean {
        if (tenantId == null) {
            with(sp.edit()) {
                remove(CredentialKeys.CURRENT_TENANT_ID.toString())
                apply()
                return commit()
            }
        } else {
            return save(CredentialKeys.CURRENT_TENANT_ID, tenantId)
        }
    }

    private fun getTenantScopedKey(key: CredentialKeys, tenantId: String?): String {
        if (!enableSessionPerTenant || tenantId == null) {
            return key.toString()
        }
        return "${key}_tenant_$tenantId"
    }

    private fun isGlobalKey(key: CredentialKeys): Boolean =
        key == CredentialKeys.CURRENT_TENANT_ID ||
            key == CredentialKeys.CODE_VERIFIER ||
            key == CredentialKeys.PENDING_OAUTH_VERIFIERS

    fun save(key: CredentialKeys, value: String, tenantId: String? = null): Boolean {
        if (isGlobalKey(key)) {
            with(sp.edit()) {
                putString(key.toString(), value)
                apply()
                return commit()
            }
        }
        
        val effectiveTenantId = tenantId ?: getCurrentTenantId()
        val scopedKey = getTenantScopedKey(key, effectiveTenantId)

        with(sp.edit()) {
            putString(scopedKey, value)
            apply()
            return commit()
        }
    }


    fun get(key: CredentialKeys, tenantId: String? = null): String? {
        if (isGlobalKey(key)) {
            return sp.getString(key.toString(), null)
        }
        
        val effectiveTenantId = tenantId ?: getCurrentTenantId()
        val scopedKey = getTenantScopedKey(key, effectiveTenantId)
        with(sp) {
            return getString(scopedKey, null)
        }
    }


    @SuppressLint("ApplySharedPref")
    fun clear(tenantId: String? = null) {
        val selectedRegion: String? = getSelectedRegion()
        val effectiveTenantId = tenantId ?: getCurrentTenantId()

        with(sp.edit()) {
            if (enableSessionPerTenant && effectiveTenantId != null) {
                remove(getTenantScopedKey(CredentialKeys.ACCESS_TOKEN, effectiveTenantId))
                remove(getTenantScopedKey(CredentialKeys.REFRESH_TOKEN, effectiveTenantId))
            } else {
                remove(CredentialKeys.CODE_VERIFIER.toString())
                remove(CredentialKeys.PENDING_OAUTH_VERIFIERS.toString())
                remove(CredentialKeys.ACCESS_TOKEN.toString())
                remove(CredentialKeys.REFRESH_TOKEN.toString())
                remove(CredentialKeys.CURRENT_TENANT_ID.toString())
            }
            if (selectedRegion != null) {
                putString(CredentialKeys.SELECTED_REGION.toString(), selectedRegion)
            }
            apply()
            commit()
        }
    }

    @SuppressLint("ApplySharedPref")
    fun clearAllTokens() {
        val selectedRegion: String? = try {
            getSelectedRegion()
        } catch (_: SecurityException) {
            null
        }
        val accessTokenKey = CredentialKeys.ACCESS_TOKEN.toString()
        val refreshTokenKey = CredentialKeys.REFRESH_TOKEN.toString()

        try {
            with(sp.edit()) {
                try {
                    val allKeys = sp.all.keys
                    for (key in allKeys) {
                        if (key == accessTokenKey || key == refreshTokenKey) {
                            remove(key)
                        } else if (key.startsWith("${accessTokenKey}_tenant_") ||
                            key.startsWith("${refreshTokenKey}_tenant_")) {
                            remove(key)
                        }
                    }
                } catch (e: SecurityException) {
                    // EncryptedSharedPreferences.getAll() decrypts every key; instrumentation runs can
                    // leave the keystore out of sync with stored ciphertext (Tink "Could not decrypt key").
                    Log.w(
                        TAG,
                        "clearAllTokens: cannot enumerate keys; removing primary token fields only",
                        e,
                    )
                    remove(accessTokenKey)
                    remove(refreshTokenKey)
                }
                remove(CredentialKeys.CODE_VERIFIER.toString())
                remove(CredentialKeys.PENDING_OAUTH_VERIFIERS.toString())
                remove(CredentialKeys.CURRENT_TENANT_ID.toString())
                if (selectedRegion != null) {
                    putString(CredentialKeys.SELECTED_REGION.toString(), selectedRegion)
                }
                apply()
                commit()
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "clearAllTokens: commit failed; wiping credential store", e)
            wipeAllStoredCredentials()
        }
    }

    fun getCodeVerifier(): String? {
        return this.get(CredentialKeys.CODE_VERIFIER)
    }

    fun saveCodeVerifier(codeVerifier: String): Boolean {
        return this.save(CredentialKeys.CODE_VERIFIER, codeVerifier)
    }

    fun registerPendingOAuth(state: String, codeVerifier: String) {
        synchronized(pendingOAuthLock) {
            val verifiersByState = getPendingOAuthVerifiers()
            verifiersByState.remove(state)
            verifiersByState[state] = codeVerifier
            while (verifiersByState.size > MAX_PENDING_OAUTH_VERIFIERS) {
                verifiersByState.remove(verifiersByState.keys.first())
            }
            with(sp.edit()) {
                putString(CredentialKeys.PENDING_OAUTH_VERIFIERS.toString(), gson.toJson(verifiersByState))
                putString(CredentialKeys.CODE_VERIFIER.toString(), codeVerifier)
                apply()
            }
        }
    }

    fun resolveCodeVerifier(state: String?): String? {
        synchronized(pendingOAuthLock) {
            val verifierForState = state?.let { getPendingOAuthVerifiers()[it] }
            return verifierForState ?: getCodeVerifier()
        }
    }

    fun clearPendingOAuth(state: String?) {
        if (state == null) return
        synchronized(pendingOAuthLock) {
            val verifiersByState = getPendingOAuthVerifiers()
            if (verifiersByState.remove(state) != null) {
                save(CredentialKeys.PENDING_OAUTH_VERIFIERS, gson.toJson(verifiersByState))
            }
        }
    }

    private fun getPendingOAuthVerifiers(): LinkedHashMap<String, String> {
        val storedJson = get(CredentialKeys.PENDING_OAUTH_VERIFIERS) ?: return LinkedHashMap()
        return try {
            val parsed = JsonParser.parseString(storedJson).asJsonObject
            parsed.entrySet().associateTo(LinkedHashMap()) { it.key to it.value.asString }
        } catch (e: Exception) {
            Log.w(TAG, "Discarding unreadable pending OAuth verifiers", e)
            LinkedHashMap()
        }
    }


    fun getSelectedRegion(): String? {
        return this.get(CredentialKeys.SELECTED_REGION)
    }

    fun saveSelectedRegion(selectedRegion: String): Boolean {
        return this.save(CredentialKeys.SELECTED_REGION, selectedRegion)
    }

    fun saveOfflineUser(user: User?): Boolean {
        return with(sp.edit()) {
            if (user == null) {
                remove(KEY_OFFLINE_USER)
            } else {
                putString(KEY_OFFLINE_USER, gson.toJson(user))
            }
            apply()
            commit()
        }
    }

    fun getOfflineUser(): User? {
        val raw = sp.getString(KEY_OFFLINE_USER, null) ?: return null
        return runCatching { gson.fromJson(raw, User::class.java) }.getOrNull()
    }

    fun clearOfflineUser(): Boolean {
        return with(sp.edit()) {
            remove(KEY_OFFLINE_USER)
            apply()
            commit()
        }
    }
}