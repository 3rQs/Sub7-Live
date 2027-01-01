package com.mimi.livesubtitle.data

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Stores the Gemini API key encrypted at rest. */
class GeminiKeyStore(context: Context) {
    private val preferences = EncryptedSharedPreferences.create(
        context,
        "sub7_secure_settings",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    fun read(): String = preferences.getString(KEY_GEMINI, "").orEmpty()

    fun save(value: String) {
        preferences.edit().putString(KEY_GEMINI, value.trim()).apply()
    }

    private companion object {
        const val KEY_GEMINI = "gemini_api_key"
    }
}
