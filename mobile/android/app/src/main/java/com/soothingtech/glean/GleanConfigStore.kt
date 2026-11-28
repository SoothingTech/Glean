package com.soothingtech.glean

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class GleanNativeConfig(
    val token: String,
    val baseUrl: String,
    val enabled: Boolean,
    val whitelistPackages: Set<String>
)

/**
 * 统一管理原生配置与最近通知命中日志，供 Capacitor 插件与后台 NotificationListenerService 共享读取。
 */
object GleanConfigStore {
    private const val PREF_NAME = "glean_native_prefs"
    private const val KEY_TOKEN = "token"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_WHITELIST = "whitelist_packages"
    private const val KEY_LOGS = "recent_notification_logs"
    private const val MAX_LOGS = 20

    private val lock = Any()

    fun saveConfig(
        context: Context,
        token: String,
        baseUrl: String,
        enabled: Boolean,
        whitelistPackages: Set<String>
    ) {
        val cleanUrl = baseUrl.trim().trimEnd('/')
        val cleanSet = whitelistPackages
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

        synchronized(lock) {
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_TOKEN, token.trim())
                .putString(KEY_BASE_URL, cleanUrl)
                .putBoolean(KEY_ENABLED, enabled)
                .putStringSet(KEY_WHITELIST, cleanSet)
                .apply()
        }
    }

    fun loadConfig(context: Context): GleanNativeConfig {
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val token = prefs.getString(KEY_TOKEN, "") ?: ""
            val baseUrl = prefs.getString(KEY_BASE_URL, "") ?: ""
            val enabled = prefs.getBoolean(KEY_ENABLED, false)
            val whitelist = prefs.getStringSet(KEY_WHITELIST, emptySet())?.toSet() ?: emptySet()
            return GleanNativeConfig(token, baseUrl, enabled, whitelist)
        }
    }

    fun appendLog(
        context: Context,
        id: String,
        appPackage: String,
        title: String,
        text: String,
        matchedKeyword: String,
        reported: Boolean,
        statusText: String,
        capturedAt: String
    ) {
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val existing = try {
                JSONArray(prefs.getString(KEY_LOGS, "[]") ?: "[]")
            } catch (_: Exception) {
                JSONArray()
            }

            val entry = JSONObject().apply {
                put("id", id)
                put("appPackage", appPackage)
                put("title", title)
                put("text", text)
                put("matchedKeyword", matchedKeyword)
                put("reported", reported)
                put("statusText", statusText)
                put("capturedAt", capturedAt)
            }

            val next = JSONArray()
            next.put(entry)
            val limit = minOf(existing.length(), MAX_LOGS - 1)
            for (i in 0 until limit) {
                next.put(existing.get(i))
            }

            prefs.edit().putString(KEY_LOGS, next.toString()).apply()
        }
    }

    fun getLogs(context: Context): JSONArray {
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            return try {
                JSONArray(prefs.getString(KEY_LOGS, "[]") ?: "[]")
            } catch (_: Exception) {
                JSONArray()
            }
        }
    }
}
