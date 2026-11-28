package com.soothingtech.glean

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.PermissionState
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.getcapacitor.annotation.Permission
import com.getcapacitor.annotation.PermissionCallback
import java.util.concurrent.atomic.AtomicInteger

@CapacitorPlugin(
    name = "GleanNative",
    permissions = [
        Permission(
            alias = "notifications",
            strings = [Manifest.permission.POST_NOTIFICATIONS]
        )
    ]
)
class GleanNativePlugin : Plugin() {

    companion object {
        private const val CHANNEL_ID = "glean_reminders"
        private const val CHANNEL_NAME = "拾零待办提醒"
        private const val CHANNEL_DESC = "本地待办到点与地点顺路提醒"
        private val notificationIdSeq = AtomicInteger(2000)
    }

    override fun load() {
        ensureNotificationChannel()
    }

    @PluginMethod
    fun syncConfig(call: PluginCall) {
        val token = call.getString("token", "") ?: ""
        val baseUrl = call.getString("baseUrl", "") ?: ""
        val enabled = call.getBoolean("enabled", false) ?: false
        val rawArray = call.getArray("whitelistPackages")
        val packages = linkedSetOf<String>()
        if (rawArray != null) {
            for (i in 0 until rawArray.length()) {
                val pkg = rawArray.optString(i, "").trim()
                if (pkg.isNotEmpty()) {
                    packages.add(pkg)
                }
            }
        }

        GleanConfigStore.saveConfig(context, token, baseUrl, enabled, packages)
        call.resolve(JSObject().put("synced", true))
    }

    @PluginMethod
    fun checkNotificationListenerPermission(call: PluginCall) {
        val granted = isNotificationListenerEnabled(context)
        call.resolve(JSObject().put("granted", granted))
    }

    @PluginMethod
    fun openNotificationListenerSettings(call: PluginCall) {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        call.resolve()
    }

    @PluginMethod
    fun requestPostNotificationsPermission(call: PluginCall) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            val enabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
            call.resolve(JSObject().put("granted", enabled))
            return
        }

        val alreadyGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED

        if (alreadyGranted) {
            call.resolve(JSObject().put("granted", true))
            return
        }

        requestPermissionForAlias("notifications", call, "notificationsPermsCallback")
    }

    @PermissionCallback
    private fun notificationsPermsCallback(call: PluginCall) {
        val granted = getPermissionState("notifications") == PermissionState.GRANTED
        call.resolve(JSObject().put("granted", granted))
    }

    @PluginMethod
    fun showLocalNotification(call: PluginCall) {
        val title = call.getString("title")?.takeIf { it.isNotBlank() } ?: "拾零待办提醒"
        val body = call.getString("body") ?: ""
        if (body.isBlank()) {
            call.reject("通知正文不能为空")
            return
        }

        ensureNotificationChannel()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            call.reject("尚未授予通知弹窗权限，请先检查授权")
            return
        }

        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(context, MainActivity::class.java)
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingIntent = PendingIntent.getActivity(context, 0, launchIntent, pendingFlags)

        val notificationId = notificationIdSeq.incrementAndGet()
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(context.applicationInfo.icon)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        NotificationManagerCompat.from(context).notify(notificationId, notification)
        call.resolve(
            JSObject()
                .put("shown", true)
                .put("notificationId", notificationId)
        )
    }

    @PluginMethod
    fun getRecentNotificationLogs(call: PluginCall) {
        val jsonArray = GleanConfigStore.getLogs(context)
        val jsArray = JSArray()
        for (i in 0 until jsonArray.length()) {
            val obj = jsonArray.optJSONObject(i) ?: continue
            jsArray.put(JSObject.fromJSONObject(obj))
        }
        call.resolve(JSObject().put("logs", jsArray))
    }

    private fun ensureNotificationChannel() {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = CHANNEL_DESC
                enableVibration(true)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun isNotificationListenerEnabled(context: Context): Boolean {
        val enabledPackages = NotificationManagerCompat.getEnabledListenerPackages(context)
        if (enabledPackages.contains(context.packageName)) {
            return true
        }
        val flat = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        val expected = ComponentName(context, GleanNotificationListenerService::class.java)
            .flattenToString()
        return flat.split(":").any { it.equals(expected, ignoreCase = true) }
    }
}
