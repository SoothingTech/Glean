package com.soothingtech.glean

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 端侧通知监听服务（L3 授权）：
 * 1. 仅在开启 L3 授权且来通知应用包名位于白名单内时提取标题与正文；
 * 2. 在端侧完成待办关键词/正则初筛，未命中直接丢弃不出设备；
 * 3. 对手机号、身份证号完成端侧基础脱敏后，在后台线程调用 POST /api/v1/ingest/notification 上报。
 */
class GleanNotificationListenerService : NotificationListenerService() {

    companion object {
        private const val TAG = "GleanNotifyListener"
        private const val SHORT_DEDUP_MS = 3000L

        private val KEYWORDS = listOf(
            "取件码", "提货码", "取货码", "凭码",
            "菜鸟", "驿站", "丰巢", "快递柜", "快递", "包裹",
            "电费", "水费", "缴费", "交费", "充值", "校园卡",
            "还书", "归还", "借阅", "图书馆",
            "预约", "挂号", "体检", "校医院", "报修",
            "截止", "DDL", "提交", "报名", "开会", "面试", "值日", "打卡"
        )

        private val EXTRA_PATTERNS = listOf(
            "取件码格式" to Regex("(取件码|提货码|取货码|凭码)\\s*[:：]?\\s*[A-Za-z0-9-]{2,20}|\\b\\d{1,2}-\\d{1,2}-\\d{3,6}\\b"),
            "缴费表达" to Regex("(缴|交|付|充|续|补).{0,8}?(\\d+(\\.\\d{1,2})?\\s*元|费)"),
            "时间待办" to Regex("(今天|明天|后天|周[一二三四五六日天]|\\d{1,2}[:：]\\d{2}|\\d{1,2}点|截止|到期|前).{0,18}?(取|拿|交|缴|付|还|约|去|到|办|提交|报名|开会|体检|面试)")
        )

        private val CN_PHONE = Regex("(?<!\\d)(1[3-9]\\d)\\d{4}(\\d{4})(?!\\d)")
        private val CN_ID_CARD = Regex("(?<!\\d)(\\d{4})\\d{10}(\\d{3}[\\dXx])(?!\\d)")

        private val ISO_FORMATTER: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME
    }

    private val uploadExecutor = Executors.newSingleThreadExecutor()
    private val recentFingerprints = ConcurrentHashMap<String, Long>()

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return

        // 跳过自身应用通知、分组摘要和常驻系统通知
        if (pkg == applicationContext.packageName) return
        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if (!sbn.isClearable || (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0) return

        val config = GleanConfigStore.loadConfig(applicationContext)
        if (!config.enabled || config.token.isBlank() || config.baseUrl.isBlank()) return
        if (config.whitelistPackages.isEmpty() || !config.whitelistPackages.contains(pkg)) return

        val extras = notification.extras ?: return
        val convTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.trim().orEmpty()
        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val rawBigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val rawText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val rawSubText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()

        val titleCombined = when {
            convTitle.isNotEmpty() && rawTitle.isNotEmpty() && !rawTitle.contains(convTitle) -> "$convTitle - $rawTitle"
            rawTitle.isNotEmpty() -> rawTitle
            else -> convTitle
        }
        val bodyCombined = when {
            rawBigText.isNotEmpty() -> rawBigText
            rawText.isNotEmpty() -> rawText
            else -> rawSubText
        }

        if (titleCombined.isBlank() && bodyCombined.isBlank()) return

        // 短窗口防抖，防止同一通知横幅连续刷新重复上报
        val nowMs = System.currentTimeMillis()
        val dedupKey = "$pkg|$titleCombined|$bodyCombined"
        val prevMs = recentFingerprints.put(dedupKey, nowMs)
        if (prevMs != null && nowMs - prevMs < SHORT_DEDUP_MS) return
        if (recentFingerprints.size > 64) {
            recentFingerprints.entries.removeIf { nowMs - it.value > 15_000L }
        }

        // 端侧轻量初筛：仅放行命中待办特征的通知，其余直接丢弃不出设备
        val combinedForFilter = if (titleCombined.isNotBlank() && bodyCombined.isNotBlank()) {
            "$titleCombined $bodyCombined"
        } else {
            bodyCombined.ifBlank { titleCombined }
        }
        val matchedKeyword = matchPrefilter(combinedForFilter) ?: return

        // 端侧脱敏（手机号、身份证号掩码）
        val maskedTitle = maskSensitive(titleCombined)
        val maskedBody = maskSensitive(bodyCombined)
        val effectiveText = maskedBody.ifBlank { maskedTitle }
        if (effectiveText.isBlank()) return

        val appName = resolveAppName(pkg)
        val senderId = maskedTitle.takeIf { it.isNotBlank() }?.take(64)
        val notificationId = "$pkg:${sbn.id}:${sbn.postTime}"
        val capturedAt = ISO_FORMATTER.format(
            Instant.ofEpochMilli(if (sbn.postTime > 0) sbn.postTime else nowMs)
                .atZone(ZoneId.systemDefault())
                .toOffsetDateTime()
        )

        uploadExecutor.execute {
            uploadNotification(
                config = config,
                appPackage = pkg,
                appName = appName,
                title = maskedTitle,
                text = effectiveText,
                senderId = senderId,
                notificationId = notificationId,
                capturedAt = capturedAt,
                matchedKeyword = matchedKeyword
            )
        }
    }

    override fun onDestroy() {
        uploadExecutor.shutdown()
        super.onDestroy()
    }

    private fun matchPrefilter(text: String): String? {
        val lower = text.lowercase()
        for (kw in KEYWORDS) {
            if (lower.contains(kw.lowercase())) {
                return kw
            }
        }
        for ((name, regex) in EXTRA_PATTERNS) {
            if (regex.containsMatchIn(text)) {
                return name
            }
        }
        return null
    }

    private fun maskSensitive(input: String): String {
        if (input.isBlank()) return ""
        var out = CN_PHONE.replace(input, "$1****$2")
        out = CN_ID_CARD.replace(out, "$1**********$2")
        return out.trim()
    }

    private fun resolveAppName(pkg: String): String {
        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString().ifBlank { pkg }
        } catch (_: Exception) {
            pkg
        }
    }

    private fun uploadNotification(
        config: GleanNativeConfig,
        appPackage: String,
        appName: String,
        title: String,
        text: String,
        senderId: String?,
        notificationId: String,
        capturedAt: String,
        matchedKeyword: String
    ) {
        val reqId = UUID.randomUUID().toString()
        val endpoint = "${config.baseUrl.trimEnd('/')}/api/v1/ingest/notification"

        // 严格对齐后端 NotificationBatchRequest / NotificationItemRequest DTO 字段
        val itemObj = JSONObject().apply {
            put("appPackage", appPackage)
            put("appName", appName)
            if (title.isNotBlank()) put("title", title)
            put("text", text)
            if (!senderId.isNullOrBlank()) put("senderId", senderId)
            put("notificationId", notificationId)
            put("capturedAt", capturedAt)
        }
        val bodyJson = JSONObject().apply {
            put("items", JSONArray().put(itemObj))
            put("clientRequestId", reqId)
        }

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 10000
                doOutput = true
                setRequestProperty("Authorization", "Bearer ${config.token}")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Idempotency-Key", reqId)
            }

            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { writer ->
                writer.write(bodyJson.toString())
                writer.flush()
            }

            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val respText = stream?.let {
                BufferedReader(InputStreamReader(it, StandardCharsets.UTF_8)).use { r -> r.readText() }
            }.orEmpty()

            if (status in 200..299) {
                val root = JSONObject(respText)
                val code = root.optString("code", "")
                if (code == "0") {
                    val data = root.optJSONObject("data")
                    val accepted = data?.optInt("acceptedCount", 0) ?: 0
                    val deduped = data?.optInt("dedupedCount", 0) ?: 0
                    val statusLabel = when {
                        accepted > 0 -> "已上报入库（命中：$matchedKeyword）"
                        deduped > 0 -> "已去重（5min 指纹）"
                        else -> "已上报（服务端过滤）"
                    }
                    GleanConfigStore.appendLog(
                        context = applicationContext,
                        id = reqId,
                        appPackage = appPackage,
                        title = title,
                        text = text,
                        matchedKeyword = matchedKeyword,
                        reported = accepted > 0,
                        statusText = statusLabel,
                        capturedAt = capturedAt
                    )
                } else {
                    GleanConfigStore.appendLog(
                        context = applicationContext,
                        id = reqId,
                        appPackage = appPackage,
                        title = title,
                        text = text,
                        matchedKeyword = matchedKeyword,
                        reported = false,
                        statusText = "业务拒绝($code)",
                        capturedAt = capturedAt
                    )
                }
            } else {
                GleanConfigStore.appendLog(
                    context = applicationContext,
                    id = reqId,
                    appPackage = appPackage,
                    title = title,
                    text = text,
                    matchedKeyword = matchedKeyword,
                    reported = false,
                    statusText = "HTTP $status",
                    capturedAt = capturedAt
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "上报通知失败: ${e.message}", e)
            GleanConfigStore.appendLog(
                context = applicationContext,
                id = reqId,
                appPackage = appPackage,
                title = title,
                text = text,
                matchedKeyword = matchedKeyword,
                reported = false,
                statusText = "网络失败：${e.javaClass.simpleName}",
                capturedAt = capturedAt
            )
        } finally {
            conn?.disconnect()
        }
    }
}
