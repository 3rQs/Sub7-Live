package com.mimi.livesubtitle

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys

object SecureApiKeyStore {

    private const val PREFS_NAME = "sub7live_secure_prefs"
    private const val KEY_API_KEY = "gemini_api_key"

    private lateinit var prefs: android.content.SharedPreferences

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
        prefs = EncryptedSharedPreferences.create(
            PREFS_NAME,
            masterKeyAlias,
            context,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    fun saveApiKey(apiKey: String) {
        if (!::prefs.isInitialized) throw IllegalStateException("SecureApiKeyStore not initialized")
        prefs.edit().putString(KEY_API_KEY, apiKey).apply()
    }

    fun getApiKey(): String? {
        if (!::prefs.isInitialized) return null
        return prefs.getString(KEY_API_KEY, null)
    }

    fun clearApiKey() {
        if (!::prefs.isInitialized) return
        prefs.edit().remove(KEY_API_KEY).apply()
    }
}
