package com.example.cloudplayx

import android.content.Context
import android.content.SharedPreferences

class AuthManager(private val context: Context) {
    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences("cloudplayx_auth", Context.MODE_PRIVATE)
    }

    enum class Provider { GOOGLE_DRIVE, TERA_BOX }

    fun saveToken(provider: Provider, token: String) =
        prefs.edit().putString(providerTokenKey(provider), token).apply()

    fun getToken(provider: Provider): String? =
        prefs.getString(providerTokenKey(provider), null)

    fun clearToken(provider: Provider) =
        prefs.edit().remove(providerTokenKey(provider)).apply()

    fun saveTeraBoxHost(host: String) =
        prefs.edit().putString("terabox_host", host).apply()

    fun getTeraBoxHost(): String =
        prefs.getString("terabox_host", "www.terabox.com") ?: "www.terabox.com"

    private fun providerTokenKey(provider: Provider): String = when (provider) {
        Provider.GOOGLE_DRIVE -> "google_drive_token"
        Provider.TERA_BOX -> "terabox_token"
    }
}
