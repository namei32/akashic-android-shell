package com.akashic.shell

import android.Manifest
import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.os.Build
import android.os.CancellationSignal
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

data class NotificationMatchResult(val matched: Boolean, val autoCancel: Boolean)

private data class SubscriptionRule(
    val id: String,
    val enabled: Boolean,
    val adapter: String,
    val packages: Set<String>?, // null => wildcard "*"
    val excludePackages: Set<String>,
    val titleRegex: Pattern?,
    val textRegex: Pattern?,
    val ignoreOngoing: Boolean,
    val opsFilter: Set<String>?,
    val minDurationS: Int,
    val minDistanceM: Int,
    val maxAccuracyM: Int,
    val autoCancel: Boolean,
    val redact: String,
    val cooldownS: Int,
    val delivery: String,
    val expiresAtMs: Long?,
)

private class EventDbHelper(context: Context) : SQLiteOpenHelper(context, "device_events.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS outbox (
                event_id TEXT PRIMARY KEY,
                ts_ms INTEGER NOT NULL,
                adapter TEXT NOT NULL,
                rule_id TEXT NOT NULL,
                delivery TEXT NOT NULL,
                payload_json TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_outbox_created ON outbox(created_at_ms ASC)")
        db.execSQL("CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
}

/**
 * 端侧统一事件订阅引擎与低功耗 Outbox：
 * - 接收来自 NotificationListener、UID 2000 (ProcessObserver / AppOps / MediaSession)、
 *   系统广播 (亮灭屏/充电/网络) 与 UsageStats 断点补齐的事件。
 * - 按服务端下发的声明式规则在本地过滤、脱敏、冷却去重并写入 SQLite Outbox。
 * - realtime 事件首条直传；batch 事件攒到解锁、切 Wi-Fi 或 JobScheduler 周期窗口再统一上传。
 */
object DeviceEventBroker {
    private const val TAG = "AkashicEventBroker"
    private const val JOB_ID = 22361
    private const val MAX_OUTBOX_ROWS = 1000
    private const val KV_RULES_JSON = "rules_json"
    private const val KV_RULES_VERSION = "rules_version"
    private const val KV_USAGE_CURSOR = "usage_cursor_ms"
    private const val KV_LAST_LOC_LAT = "last_loc_lat"
    private const val KV_LAST_LOC_LON = "last_loc_lon"
    private const val KV_LAST_LOC_NET = "last_loc_net"
    private const val KV_LAST_LOC_SUMMARY = "last_loc_summary"
    private const val LOC_MIN_TIME_MS = 10 * 60_000L
    private const val LOC_MIN_DISTANCE_M = 200f

    @Volatile private var appContext: Context? = null
    @Volatile private var db: EventDbHelper? = null
    @Volatile private var rulesVersion: Int = 0
    private val rules = CopyOnWriteArrayList<SubscriptionRule>()
    private val cooldowns = ConcurrentHashMap<String, Long>()

    private val ioExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "AkashicEventFlush").apply { isDaemon = true }
    }
    private val flushLock = Any()
    private var retryDelayMs = 5_000L
    private var failedThroughMs = 0L
    @Volatile private var scheduledFlush: ScheduledFuture<*>? = null
    @Volatile private var scheduledNetworkFix: ScheduledFuture<*>? = null
    @Volatile private var contextReceiversRegistered = false
    @Volatile private var locationListenersRegistered = false
    @Volatile private var locationThread: HandlerThread? = null
    @Volatile private var passiveLocListener: LocationListener? = null
    @Volatile private var moveLocListener: LocationListener? = null
    @Volatile private var lastNetworkSummary: String = ""
    @Volatile private var lastLocationPreview: String = ""
    @Volatile private var lastUid2000ForegroundAtMs: Long = 0L

    private val shellSink = object : IAkashicEventSink.Stub() {
        override fun onDeviceEvent(eventJson: String?) {
            if (eventJson.isNullOrBlank()) return
            onShellEventJson(eventJson)
        }
    }

    @Synchronized
    fun init(context: Context) {
        if (appContext != null) return
        val app = context.applicationContext
        appContext = app
        val helper = EventDbHelper(app)
        db = helper
        loadPersistedRules(helper)
        lastLocationPreview = runCatching {
            helper.readableDatabase.let { rdb -> readKv(rdb, KV_LAST_LOC_SUMMARY) }.orEmpty()
        }.getOrDefault("")
        registerContextAdapters(app)
        syncLocationTracking(app)
        schedulePeriodicFlush(app)
        ShellHelperHub.shell?.let { attachShell(it) }
        ioExecutor.execute { catchUpUsageStats(app) }
        Log.i(TAG, "Initialized DeviceEventBroker (rules_version=$rulesVersion, rules=${rules.size})")
    }

    fun attachShell(iface: IAkashicShell) {
        lastUid2000ForegroundAtMs = 0L
        runCatching {
            iface.registerEventSink(shellSink)
            Log.i(TAG, "Attached IAkashicEventSink to UID 2000 shell")
        }.onFailure {
            Log.w(TAG, "Failed to registerEventSink on shell", it)
        }
    }

    fun applyRules(version: Int, rulesArray: JSONArray) {
        val ctx = appContext ?: return
        val helper = db ?: EventDbHelper(ctx).also { db = it }
        if (version > 0 && version < rulesVersion) return
        val parsed = parseRules(rulesArray)
        rules.clear()
        rules.addAll(parsed)
        rulesVersion = version
        runCatching {
            helper.writableDatabase.let { wdb ->
                saveKv(wdb, KV_RULES_VERSION, version.toString())
                saveKv(wdb, KV_RULES_JSON, rulesArray.toString())
            }
        }
        Log.i(TAG, "Applied subscription rules v$version (${parsed.size} rules)")
    }

    private fun loadPersistedRules(helper: EventDbHelper) {
        runCatching {
            helper.readableDatabase.let { rdb ->
                val verStr = readKv(rdb, KV_RULES_VERSION)
                val jsonStr = readKv(rdb, KV_RULES_JSON)
                if (!jsonStr.isNullOrBlank()) {
                    rulesVersion = verStr?.toIntOrNull() ?: 1
                    rules.clear()
                    rules.addAll(parseRules(JSONArray(jsonStr)))
                } else {
                    seedFallbackRules()
                }
            }
        }.onFailure {
            seedFallbackRules()
        }
    }

    private fun seedFallbackRules() {
        val defaults = JSONArray(
            """
            [
              {"id":"wechat-notifications","enabled":true,"adapter":"notification","package":"com.tencent.mm","match":{"ignore_ongoing":true},"actions":{"auto_cancel":true,"redact":"full","cooldown_s":0,"delivery":"realtime"}},
              {"id":"app-sessions","enabled":true,"adapter":"foreground","package":"*","match":{"min_duration_s":15},"actions":{"redact":"full","cooldown_s":0,"delivery":"batch"}},
              {"id":"appops-sensors","enabled":true,"adapter":"appops","package":"*","exclude_packages":["com.google.android.as"],"match":{"ops":["FINE_LOCATION","CAMERA","RECORD_AUDIO"]},"actions":{"redact":"full","cooldown_s":120,"delivery":"batch"}},
              {"id":"media-playback","enabled":true,"adapter":"media","package":"*","match":{},"actions":{"redact":"full","cooldown_s":5,"delivery":"batch"}},
              {"id":"device-context","enabled":true,"adapter":"device","package":null,"match":{},"actions":{"redact":"full","cooldown_s":5,"delivery":"batch"}},
              {"id":"location-context","enabled":true,"adapter":"location","package":null,"match":{"min_distance_m":200,"max_accuracy_m":150},"actions":{"redact":"full","cooldown_s":120,"delivery":"batch"}}
            ]
            """.trimIndent()
        )
        rules.clear()
        rules.addAll(parseRules(defaults))
    }

    private fun parseRules(arr: JSONArray): List<SubscriptionRule> {
        val out = ArrayList<SubscriptionRule>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim()
            val adapter = obj.optString("adapter").trim()
            if (id.isEmpty() || adapter.isEmpty()) continue
            val pkgRaw = if (obj.isNull("package")) "*" else obj.optString("package", "*").trim()
            val exclList = ArrayList<String>()
            val exclArr = obj.optJSONArray("exclude_packages")
            if (exclArr != null) {
                for (idx in 0 until exclArr.length()) {
                    val item = exclArr.optString(idx).trim()
                    if (item.isNotEmpty()) exclList.add(item)
                }
            } else if (!obj.isNull("exclude_packages")) {
                val exclStr = obj.optString("exclude_packages").trim()
                if (exclStr.isNotEmpty()) {
                    exclStr.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { exclList.add(it) }
                }
            }
            val pkgFilter = EventRuleMatcher.parsePackageFilter(pkgRaw, exclList)
            val match = obj.optJSONObject("match") ?: JSONObject()
            val actions = obj.optJSONObject("actions") ?: JSONObject()
            val titleRx = match.optString("title_regex").trim().takeIf { !match.isNull("title_regex") && it.isNotEmpty() }
                ?.let { runCatching { Pattern.compile(it) }.getOrNull() }
            val textRx = match.optString("text_regex").trim().takeIf { !match.isNull("text_regex") && it.isNotEmpty() }
                ?.let { runCatching { Pattern.compile(it) }.getOrNull() }
            val opsArr = match.optJSONArray("ops")
            val opsFilter = if (opsArr != null && opsArr.length() > 0) {
                (0 until opsArr.length()).mapNotNull { idx -> opsArr.optString(idx).trim().takeIf { it.isNotEmpty() } }.toSet()
            } else null
            val expSec = if (!obj.isNull("expires_at") && obj.has("expires_at")) obj.optDouble("expires_at", -1.0) else -1.0
            out.add(
                SubscriptionRule(
                    id = id,
                    enabled = obj.optBoolean("enabled", true),
                    adapter = adapter,
                    packages = pkgFilter.includes,
                    excludePackages = pkgFilter.excludes,
                    titleRegex = titleRx,
                    textRegex = textRx,
                    ignoreOngoing = match.optBoolean("ignore_ongoing", true),
                    opsFilter = opsFilter,
                    minDurationS = match.optInt("min_duration_s", 0),
                    minDistanceM = match.optInt("min_distance_m", 200),
                    maxAccuracyM = match.optInt("max_accuracy_m", 150),
                    autoCancel = actions.optBoolean("auto_cancel", false),
                    redact = actions.optString("redact", "full"),
                    cooldownS = actions.optInt("cooldown_s", 0),
                    delivery = actions.optString("delivery", "batch"),
                    expiresAtMs = if (expSec > 0) (expSec * 1000.0).toLong() else null,
                )
            )
        }
        return out
    }

    // Main-thread callbacks: only close lifecycles that passed the subscription filters.
    private val notificationRules = mutableMapOf<String, MutableSet<String>>()

    fun retainNotificationRefs(active: Set<String>) {
        notificationRules.keys.retainAll(active)
    }

    fun onNotificationRemoved(pkg: String, ref: String, reason: Int) {
        val matched = notificationRules.remove(ref) ?: return
        val now = System.currentTimeMillis()
        for (rule in matchingRules("notification", pkg, now)) {
            if (rule.id !in matched) continue
            enqueueEvent(
                eventId = "notif:${UUID.randomUUID()}", tsMs = now,
                adapter = "notification", eventType = "notification_removed", ruleId = rule.id,
                packageName = pkg, title = "通知已移除", summary = "",
                payload = JSONObject().put("notification_ref", ref).put("removal_reason", reason),
                delivery = rule.delivery,
            )
        }
    }

    fun onNotificationPosted(
        packageName: String,
        appName: String,
        title: String,
        text: String,
        subText: String,
        category: String,
        channelId: String,
        postTimeMs: Long,
        ongoing: Boolean,
        notificationRef: String,
        updated: Boolean,
        conversationRef: String?,
    ): NotificationMatchResult {
        val nowMs = if (postTimeMs > 0) postTimeMs else System.currentTimeMillis()
        var matchedAny = false
        var autoCancel = false
        for (rule in matchingRules("notification", packageName, System.currentTimeMillis())) {
            if (rule.ignoreOngoing && ongoing) continue
            if (rule.titleRegex != null && !rule.titleRegex.matcher(title).find()) continue
            if (rule.textRegex != null && !rule.textRegex.matcher(text).find()) continue
            val dedupeKey = "${rule.id}:$notificationRef:$title:$text"
            if (!updated) cooldowns.remove(dedupeKey)
            if (!passCooldown(dedupeKey, rule.cooldownS)) continue

            val summary = redactText(rule.redact, if (text.isNotEmpty()) text else subText)
            val payload = JSONObject()
                .put("notification_ref", notificationRef)
                .put("conversation_ref", conversationRef)
                .put("app_name", appName)
                .put("channel_id", channelId)
                .put("category", category)
                .put("ongoing", ongoing)
            if (rule.redact != "metadata_only" && subText.isNotEmpty()) {
                payload.put("sub_text", subText.take(120))
            }
            val eventTitle = if (rule.redact == "metadata_only") appName else "${appName}${if (title.isNotEmpty()) " · $title" else ""}"
            val queued = enqueueEvent(
                eventId = "notif:${UUID.randomUUID()}",
                tsMs = nowMs,
                adapter = "notification",
                eventType = if (updated) "notification_updated" else "notification_posted",
                ruleId = rule.id,
                packageName = packageName,
                title = eventTitle,
                summary = summary,
                payload = payload,
                delivery = rule.delivery,
            )
            if (queued) {
                notificationRules.getOrPut(notificationRef) { mutableSetOf() }.add(rule.id)
                matchedAny = true
                if (rule.autoCancel) autoCancel = true
            }
        }
        return NotificationMatchResult(matchedAny, autoCancel)
    }

    private fun onShellEventJson(rawJson: String) {
        val json = runCatching { JSONObject(rawJson) }.getOrNull() ?: return
        val adapter = json.optString("adapter")
        val eventType = json.optString("event_type", adapter)
        val pkg = json.optString("package_name")
        val tsMs = json.optLong("ts_ms", System.currentTimeMillis())
        val payload = json.optJSONObject("payload") ?: JSONObject()

        when (adapter) {
            "foreground" -> {
                lastUid2000ForegroundAtMs = System.currentTimeMillis()
                // ShellHelper.checkForegroundChange samples only Display.DEFAULT_DISPLAY.
                payload.put("display_id", 0).put("display_scope", "default")
                    .put("actor", "unknown")
                if (eventType == "app_session") {
                    advanceUsageCursorMonotonic(tsMs)
                }
                val durationS = payload.optInt("duration_s", 0)
                val actName = payload.optString("activity_name")
                for (rule in matchingRules("foreground", pkg, tsMs)) {
                    if (eventType == "app_session") {
                        if (durationS < rule.minDurationS) continue
                    } else if (rule.minDurationS > 0) {
                        continue
                    }
                    val label = resolveAppLabel(pkg)
                    val title = if (eventType == "app_session") "$label 停留 ${durationS}s" else "切换到 $label"
                    val summary = if (actName.isNotEmpty()) "$pkg ($actName)" else pkg
                    if (!EventRuleMatcher.matchesContent(rule.titleRegex, rule.textRegex, title, summary)) continue
                    enqueueEvent(
                        eventId = "fg:${pkg}:${tsMs}:${eventType}",
                        tsMs = tsMs,
                        adapter = "foreground",
                        eventType = eventType,
                        ruleId = rule.id,
                        packageName = pkg,
                        title = title,
                        summary = redactText(rule.redact, summary),
                        payload = payload,
                        delivery = rule.delivery,
                    )
                }
            }
            "appops" -> {
                val op = payload.optString("op")
                val active = payload.optBoolean("active", false)
                for (rule in matchingRules("appops", pkg, tsMs)) {
                    if (rule.opsFilter != null && op !in rule.opsFilter) continue
                    val label = resolveAppLabel(pkg)
                    val title = "$label ${if (active) "开启" else "结束"} $op"
                    val summary = "$op active=$active"
                    if (!EventRuleMatcher.matchesContent(rule.titleRegex, rule.textRegex, title, summary)) continue
                    if (!passCooldown("${rule.id}:$pkg:$op:$active", rule.cooldownS)) continue
                    enqueueEvent(
                        eventId = "op:${pkg}:${op}:${tsMs}:${active}",
                        tsMs = tsMs,
                        adapter = "appops",
                        eventType = eventType,
                        ruleId = rule.id,
                        packageName = pkg,
                        title = title,
                        summary = "$op active=$active",
                        payload = payload,
                        delivery = rule.delivery,
                    )
                }
            }
            "media" -> {
                onMediaStateChanged(
                    packageName = pkg,
                    stateLabel = payload.optString("state"),
                    mediaTitle = payload.optString("title"),
                    artist = payload.optString("artist"),
                    album = payload.optString("album"),
                    tsMs = tsMs,
                )
            }
            "device" -> {
                val title = payload.optString("title").ifEmpty { eventType }
                val summary = payload.optString("summary").ifEmpty { eventType }
                val cooldownSuffix = payload.optString("cooldown_key")
                val wantFlush = payload.optBoolean("flush", false)
                val cleanPayload = JSONObject(payload.toString()).apply {
                    remove("flush")
                    remove("cooldown_key")
                    remove("title")
                    remove("summary")
                }
                val enqueued = onDeviceContextEvent(eventType, title, summary, cleanPayload, cooldownSuffix)
                if (enqueued && wantFlush) {
                    flushAsync(eventType)
                }
            }
        }
    }

    fun onMediaStateChanged(
        packageName: String,
        stateLabel: String,
        mediaTitle: String,
        artist: String,
        album: String,
        tsMs: Long = System.currentTimeMillis(),
    ) {
        if (packageName.isEmpty() || stateLabel.isEmpty()) return
        val payload = JSONObject()
            .put("state", stateLabel)
            .put("title", mediaTitle)
            .put("artist", artist)
            .put("album", album)
            .put("display_scope", "unknown")
            .put("actor", "unknown")
        // MediaSession has no display id. A package match is a hint, not proof of origin.
        PhoneBridgeController.virtualDisplayId?.let { id ->
            val top = runCatching { ShellHelperHub.shell?.topActivity(id) }.getOrNull()
            if (top?.substringBefore('/') == packageName) payload.put("virtual_display_match", true)
        }
        appContext?.getSystemService(AudioManager::class.java)?.let { audio ->
            runCatching { payload.put("audio_mode", audio.mode).put("music_active", audio.isMusicActive) }
        }
        for (rule in matchingRules("media", packageName, tsMs)) {
            val label = resolveAppLabel(packageName)
            val title = if (mediaTitle.isNotEmpty()) "$label [$stateLabel] $mediaTitle" else "$label [$stateLabel]"
            val summary = listOf(mediaTitle, artist).filter { it.isNotEmpty() }.joinToString(" · ")
            if (!EventRuleMatcher.matchesContent(rule.titleRegex, rule.textRegex, title, summary)) continue
            if (!passCooldown("${rule.id}:$packageName:$stateLabel:$mediaTitle", rule.cooldownS)) continue
            enqueueEvent(
                eventId = "media:${UUID.randomUUID()}",
                tsMs = tsMs,
                adapter = "media",
                eventType = "media_$stateLabel",
                ruleId = rule.id,
                packageName = packageName,
                title = if (rule.redact == "metadata_only") "$label [$stateLabel]" else title,
                summary = redactText(rule.redact, summary),
                payload = if (rule.redact == "metadata_only") {
                    JSONObject().put("display_scope", "unknown").put("actor", "unknown").put("state", stateLabel)
                } else payload,
                delivery = rule.delivery,
            )
        }
    }

    private fun advanceUsageCursorMonotonic(tsMs: Long) {
        val helper = db ?: return
        runCatching {
            helper.writableDatabase.let { wdb ->
                val cur = readKv(wdb, KV_USAGE_CURSOR)?.toLongOrNull() ?: 0L
                if (tsMs > cur) saveKv(wdb, KV_USAGE_CURSOR, tsMs.toString())
            }
        }
    }

    fun onInterruptionFilter(filter: Int) {
        if (filter <= 0) return
        onDeviceContextEvent("interruption_filter_changed", "勿扰模式", "interruption_filter=$filter",
            JSONObject().put("interruption_filter", filter), filter.toString())
    }

    private fun onDeviceContextEvent(
        eventType: String,
        title: String,
        summary: String,
        payload: JSONObject,
        cooldownKeySuffix: String = "",
    ): Boolean {
        val nowMs = System.currentTimeMillis()
        var enqueuedAny = false
        for (rule in matchingRules("device", "", nowMs)) {
            if (!EventRuleMatcher.matchesContent(rule.titleRegex, rule.textRegex, title, summary)) continue
            val cdKey = if (cooldownKeySuffix.isNotEmpty()) "${rule.id}:$eventType:$cooldownKeySuffix" else "${rule.id}:$eventType"
            if (!passCooldown(cdKey, rule.cooldownS)) continue
            val outTitle = if (rule.redact == "metadata_only") eventType else title
            val outSummary = redactText(rule.redact, summary)
            val outPayload = if (rule.redact == "metadata_only") JSONObject() else payload
            val idSuffix = if (cooldownKeySuffix.isNotEmpty()) ":$cooldownKeySuffix" else ""
            if (enqueueEvent(
                eventId = "dev:${rule.id}:${eventType}:${nowMs}${idSuffix}",
                tsMs = nowMs,
                adapter = "device",
                eventType = eventType,
                ruleId = rule.id,
                packageName = "",
                title = outTitle,
                summary = outSummary,
                payload = outPayload,
                delivery = rule.delivery,
            )) {
                enqueuedAny = true
            }
        }
        return enqueuedAny
    }

    private fun matchingRules(adapter: String, packageName: String, nowMs: Long): List<SubscriptionRule> {
        return rules.filter { rule ->
            EventRuleMatcher.matchesTarget(
                enabled = rule.enabled,
                ruleAdapter = rule.adapter,
                eventAdapter = adapter,
                expiresAtMs = rule.expiresAtMs,
                nowMs = nowMs,
                includes = rule.packages,
                excludes = rule.excludePackages,
                packageName = packageName,
            )
        }
    }

    private fun passCooldown(key: String, cooldownS: Int): Boolean {
        if (cooldownS <= 0) return true
        val now = SystemClock.uptimeMillis()
        val prev = cooldowns[key]
        if (prev != null && now - prev < cooldownS * 1000L) return false
        cooldowns[key] = now
        if (cooldowns.size > 512) cooldowns.clear()
        return true
    }

    private fun redactText(mode: String, raw: String): String = when (mode) {
        "metadata_only" -> ""
        "summary" -> raw.take(160)
        else -> raw.take(500)
    }

    private fun resolveAppLabel(pkg: String): String {
        val ctx = appContext ?: return pkg
        if (pkg.isEmpty()) return ""
        return runCatching {
            val ai = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.packageManager.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                ctx.packageManager.getApplicationInfo(pkg, 0)
            }
            ctx.packageManager.getApplicationLabel(ai).toString()
        }.getOrDefault(pkg)
    }

    private fun enqueueEvent(
        eventId: String,
        tsMs: Long,
        adapter: String,
        eventType: String,
        ruleId: String,
        packageName: String,
        title: String,
        summary: String,
        payload: JSONObject,
        delivery: String,
    ): Boolean {
        val ctx = appContext ?: return false
        val helper = db ?: EventDbHelper(ctx).also { db = it }
        if (adapter == "foreground" || adapter == "media") {
            val attempt = PhoneBridgeController.lastForegroundAttemptMs
            val start = payload.optLong("entered_at_ms", tsMs)
            if (attempt > 0 && attempt in (start - 5_000L)..tsMs) {
                payload.put("agent_foreground_overlap", true)
            }
        }
        payload.put("bridge_connected", PhoneBridgeController.connected)
        val full = JSONObject()
            .put("event_id", eventId)
            .put("ts_ms", tsMs)
            .put("adapter", adapter)
            .put("event_type", eventType)
            .put("rule_id", ruleId)
            .put("package_name", packageName)
            .put("title", title.take(300))
            .put("summary", summary.take(1000))
            .put("payload", payload)

        val inserted = runCatching {
            helper.writableDatabase.let { wdb ->
                val cv = ContentValues().apply {
                    put("event_id", eventId)
                    put("ts_ms", tsMs)
                    put("adapter", adapter)
                    put("rule_id", ruleId)
                    put("delivery", delivery)
                    put("payload_json", full.toString())
                    put("created_at_ms", System.currentTimeMillis())
                }
                val rowId = wdb.insertWithOnConflict("outbox", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                if (rowId >= 0L) {
                    runCatching {
                        wdb.execSQL(
                            "DELETE FROM outbox WHERE event_id IN (SELECT event_id FROM outbox ORDER BY (delivery='realtime') DESC, created_at_ms DESC, rowid DESC LIMIT -1 OFFSET ?)",
                            arrayOf(MAX_OUTBOX_ROWS)
                        )
                    }.onFailure {
                        Log.w(TAG, "trim outbox failed", it)
                    }
                }
                rowId >= 0L
            }
        }.onFailure {
            Log.w(TAG, "enqueueEvent failed", it)
        }.getOrDefault(false)

        if (inserted && delivery == "realtime") {
            scheduleFlush("realtime", 0L)
        }
        return inserted
    }

    fun flushAsync(reason: String) {
        scheduleFlush(reason, 150L)
    }

    private fun scheduleFlush(reason: String, delayMs: Long) {
        synchronized(this) {
            // Keep the earliest deadline even during a continuous notification burst.
            scheduledFlush?.let { pending ->
                if (!pending.isDone && pending.getDelay(TimeUnit.MILLISECONDS) <= delayMs) return
                pending.cancel(false)
            }
            scheduledFlush = ioExecutor.schedule({
                synchronized(this) { scheduledFlush = null }
                flushNow(reason)
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    internal fun flushNow(reason: String): Boolean = synchronized(flushLock) {
        val started = System.currentTimeMillis()
        val success = runCatching { uploadBatch(reason) }
            .onFailure { Log.w(TAG, "Event upload deferred", it) }.getOrDefault(false)
        if (success) {
            retryDelayMs = 5_000L
        } else {
            failedThroughMs = started
            if (retryDelayMs <= 120_000L) {
                scheduleFlush("retry", retryDelayMs)
                retryDelayMs *= 2
            }
        }
        success
    }

    private fun uploadBatch(reason: String): Boolean {
        val ctx = appContext ?: return false
        val server = ShellPrefs(ctx).serverUrl ?: return false
        val helper = db ?: return false

        val nowMs = System.currentTimeMillis()
        val helperAlive = ShellHelperHub.shell?.asBinder()?.isBinderAlive == true
        val uid2000FgHealthy = helperAlive && lastUid2000ForegroundAtMs > 0L && (nowMs - lastUid2000ForegroundAtMs) < 2 * 3600_000L
        if (!uid2000FgHealthy && reason !in setOf("realtime", "drain", "retry")) {
            catchUpUsageStats(ctx)
        }

        val batch = ArrayList<Pair<String, JSONObject>>()
        helper.readableDatabase.let { rdb ->
            val query = """SELECT event_id, payload_json, created_at_ms, delivery FROM outbox
                ORDER BY (delivery='realtime') DESC, created_at_ms ASC, rowid ASC LIMIT 100"""
            rdb.rawQuery(query, null).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val obj = runCatching { JSONObject(c.getString(1)) }.getOrNull() ?: continue
                    val eventTime = obj.optLong("ts_ms", nowMs)
                    val queuedAt = c.getLong(2)
                    val payload = obj.getJSONObject("payload")
                    val delayed = nowMs - queuedAt > 30_000L
                    val connected = PhoneBridgeController.connected
                    val reconnected = payload.has("bridge_connected") && !payload.optBoolean("bridge_connected") && connected
                    payload.put("original_ts_ms", eventTime)
                        .put("queued_at_ms", queuedAt)
                        .put("upload_attempt_ms", nowMs)
                        .put("queue_delay_ms", (nowMs - queuedAt).coerceAtLeast(0))
                        .put("delivery", c.getString(3))
                        .put("bridge_connected_at_upload", connected)
                        .put("backfill", payload.optBoolean("backfill") || delayed || reconnected || queuedAt <= failedThroughMs)
                    batch.add(id to obj)
                }
            }
        }
        if (batch.isEmpty()) return true

        val arr = JSONArray()
        batch.forEach { arr.put(it.second) }
        val body = JSONObject()
            .put("device_id", PhoneBridgeController.deviceId(ctx))
            .put("reason", reason)
            .put("events", arr)

        return try {
            val conn = Server.open("$server/api/phone/events", readTimeoutMs = 15_000)
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Origin", server)
                CookieManager.getInstance().getCookie(server)?.let { conn.setRequestProperty("Cookie", it) }
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code !in 200..299) {
                    Log.w(TAG, "flushNow($reason) failed: HTTP $code")
                    return false
                }
                val respText = conn.inputStream.bufferedReader().use { it.readText() }
                val resp = runCatching { JSONObject(respText) }.getOrNull()
                // accepted counts newly inserted events only; retried IDs can yield zero.
                if (resp == null || !resp.optBoolean("ok")) return false
                if (resp.has("rules") && resp.optInt("rules_version", 0) > rulesVersion) {
                    applyRules(resp.optInt("rules_version", 1), resp.getJSONArray("rules"))
                }
                helper.writableDatabase.let { wdb ->
                    wdb.beginTransaction()
                    try {
                        for ((id, _) in batch) {
                            wdb.delete("outbox", "event_id = ?", arrayOf(id))
                        }
                        wdb.setTransactionSuccessful()
                    } finally {
                        wdb.endTransaction()
                    }
                }
                if (batch.size == 100) scheduleFlush("drain", 0L)
                Log.i(TAG, "Flushed ${batch.size} events ($reason)")
                true
            } finally {
                conn.disconnect()
            }
        } catch (e: IOException) {
            Log.d(TAG, "flushNow($reason) IO deferred: ${e.message}")
            false
        }
    }

    private fun catchUpUsageStats(ctx: Context) {
        val appOps = ctx.getSystemService(AppOpsManager::class.java) ?: return
        val mode = appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        if (mode != AppOpsManager.MODE_ALLOWED) return
        val usm = ctx.getSystemService(UsageStatsManager::class.java) ?: return
        val helper = db ?: return
        val nowMs = System.currentTimeMillis()
        val lastCursor = runCatching {
            helper.readableDatabase.let { rdb -> readKv(rdb, KV_USAGE_CURSOR)?.toLongOrNull() }
        }.getOrNull() ?: (nowMs - 3600_000L)
        val beginMs = lastCursor.coerceAtLeast(nowMs - 12 * 3600_000L)
        if (nowMs - beginMs < 30_000L) return

        val events = runCatching { usm.queryEvents(beginMs, nowMs) }.getOrNull() ?: return
        val activeSince = HashMap<String, Long>()
        val ev = UsageEvents.Event()
        var latestTs = beginMs
        while (events.hasNextEvent()) {
            events.getNextEvent(ev)
            val pkg = ev.packageName ?: continue
            if (ev.timeStamp > latestTs) latestTs = ev.timeStamp
            when (ev.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> activeSince[pkg] = ev.timeStamp
                UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> {
                    val started = activeSince.remove(pkg) ?: continue
                    val durS = ((ev.timeStamp - started) / 1000L).toInt()
                    for (rule in matchingRules("foreground", pkg, ev.timeStamp)) {
                        if (durS < rule.minDurationS) continue
                        val label = resolveAppLabel(pkg)
                        val title = "$label 停留 ${durS}s"
                        if (!EventRuleMatcher.matchesContent(rule.titleRegex, rule.textRegex, title, pkg)) continue
                        enqueueEvent(
                            eventId = "usage:${pkg}:${started}:${ev.timeStamp}",
                            tsMs = ev.timeStamp,
                            adapter = "foreground",
                            eventType = "usage_session",
                            ruleId = rule.id,
                            packageName = pkg,
                            title = title,
                            summary = pkg,
                            payload = JSONObject().put("duration_s", durS).put("entered_at_ms", started).put("source", "usage_stats")
                                .put("display_scope", "unknown").put("actor", "unknown").put("backfill", true),
                            delivery = rule.delivery,
                        )
                    }
                }
            }
        }
        runCatching {
            helper.writableDatabase.let { wdb -> saveKv(wdb, KV_USAGE_CURSOR, latestTs.toString()) }
        }
    }

    @Synchronized
    private fun registerContextAdapters(app: Context) {
        if (contextReceiversRegistered) return
        contextReceiversRegistered = true

        val filter = IntentFilter().apply {
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    AudioManager.RINGER_MODE_CHANGED_ACTION -> {
                        val mode = intent.getIntExtra(AudioManager.EXTRA_RINGER_MODE, -1)
                        if (mode >= 0) onDeviceContextEvent("ringer_mode_changed", "响铃模式", "ringer_mode=$mode",
                            JSONObject().put("ringer_mode", mode), mode.toString())
                    }
                    AudioManager.ACTION_AUDIO_BECOMING_NOISY -> onDeviceContextEvent(
                        "audio_becoming_noisy", "音频输出可能切换到外放", "audio_becoming_noisy", JSONObject())
                    Intent.ACTION_USER_PRESENT -> {
                        onDeviceContextEvent("screen_unlock", "手机已解锁", "screen_unlock", JSONObject().put("screen", "unlocked"))
                        flushAsync("unlock")
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        onDeviceContextEvent("screen_off", "手机息屏", "screen_off", JSONObject().put("screen", "off"))
                    }
                    Intent.ACTION_POWER_CONNECTED -> {
                        onDeviceContextEvent("charging_on", "开始充电", "charging=true", JSONObject().put("charging", true))
                        flushAsync("charging")
                    }
                    Intent.ACTION_POWER_DISCONNECTED -> {
                        onDeviceContextEvent("charging_off", "拔掉充电器", "charging=false", JSONObject().put("charging", false))
                    }
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            app.registerReceiver(receiver, filter)
        }

        val cm = app.getSystemService(ConnectivityManager::class.java)
        if (cm != null) {
            val cb = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                        handleNetworkCaps(caps)
                    }
                    override fun onLost(network: Network) {
                        lastNetworkSummary = ""
                    }
                }
            } else {
                object : ConnectivityManager.NetworkCallback() {
                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                        handleNetworkCaps(caps)
                    }
                    override fun onLost(network: Network) {
                        lastNetworkSummary = ""
                    }
                }
            }
            runCatching { cm.registerDefaultNetworkCallback(cb) }
        }
    }

    private fun handleNetworkCaps(caps: NetworkCapabilities) {
        val transport = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> "other"
        }
        var ssid = ""
        var bssid = ""
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val info = caps.transportInfo as? WifiInfo
            if (info != null) {
                val rawSsid = info.ssid?.trim('"').orEmpty()
                if (rawSsid.isNotEmpty() && rawSsid != "<unknown ssid>") ssid = rawSsid
                val rawBssid = info.bssid.orEmpty()
                if (rawBssid.isNotEmpty() && rawBssid != "02:00:00:00:00:00") bssid = rawBssid
            }
        }
        val summary = listOf(transport, ssid, bssid).filter { it.isNotEmpty() }.joinToString("|")
        if (summary == lastNetworkSummary) return
        lastNetworkSummary = summary
        val payload = JSONObject().put("transport", transport)
        if (ssid.isNotEmpty()) payload.put("ssid", ssid)
        if (bssid.isNotEmpty()) payload.put("bssid", bssid)
        val title = if (ssid.isNotEmpty()) "连接 Wi-Fi：$ssid" else "网络切换：$transport"
        onDeviceContextEvent("network_changed", title, summary, payload)
        flushAsync(if (transport == "wifi") "wifi" else "network_changed")
        scheduleNetworkLocationSample(transport, ssid)
    }

    fun hasLocationPermission(context: Context): Boolean {
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun hasBackgroundLocationPermission(context: Context): Boolean {
        if (!hasLocationPermission(context)) return false
        return context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    fun lastLocationLabel(): String = lastLocationPreview

    @SuppressLint("MissingPermission")
    @Synchronized
    fun syncLocationTracking(context: Context) {
        val app = context.applicationContext
        if (appContext == null) init(app)
        val enabled = ShellPrefs(app).locationTrackingEnabled
        if (!enabled || !hasLocationPermission(app)) {
            stopLocationTracking()
            return
        }
        if (locationListenersRegistered) return
        val lm = app.getSystemService(LocationManager::class.java) ?: return
        val thread = locationThread?.takeIf { it.isAlive } ?: HandlerThread("AkashicLocation").apply {
            isDaemon = true
            start()
            locationThread = this
        }
        val looper = thread.looper

        val passive = LocationListener { loc ->
            ioExecutor.execute { onLocationFix(loc, trigger = "passive", forceFlush = false) }
        }
        val mover = LocationListener { loc ->
            ioExecutor.execute { onLocationFix(loc, trigger = "move", forceFlush = false) }
        }

        var attachedAny = false
        if (runCatching { lm.allProviders.contains(LocationManager.PASSIVE_PROVIDER) }.getOrDefault(false)) {
            runCatching {
                lm.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 60_000L, 100f, passive, looper)
                passiveLocListener = passive
                attachedAny = true
            }.onFailure { Log.w(TAG, "PASSIVE_PROVIDER listen failed", it) }
        }
        val activeProvider = preferredLocationProvider(lm)
        if (activeProvider != null) {
            runCatching {
                lm.requestLocationUpdates(activeProvider, LOC_MIN_TIME_MS, LOC_MIN_DISTANCE_M, mover, looper)
                moveLocListener = mover
                attachedAny = true
            }.onFailure { Log.w(TAG, "$activeProvider listen failed", it) }
        }
        locationListenersRegistered = attachedAny
        if (attachedAny) {
            Log.i(TAG, "LocationAdapter started (provider=$activeProvider)")
        }
    }

    @Synchronized
    fun stopLocationTracking() {
        scheduledNetworkFix?.cancel(false)
        scheduledNetworkFix = null
        val ctx = appContext
        val lm = ctx?.getSystemService(LocationManager::class.java)
        passiveLocListener?.let { listener ->
            runCatching { lm?.removeUpdates(listener) }
        }
        moveLocListener?.let { listener ->
            runCatching { lm?.removeUpdates(listener) }
        }
        passiveLocListener = null
        moveLocListener = null
        locationListenersRegistered = false
        locationThread?.quitSafely()
        locationThread = null
    }

    fun triggerManualLocation(context: Context, onResult: (Boolean, String) -> Unit) {
        val app = context.applicationContext
        if (appContext == null) init(app)
        if (!hasLocationPermission(app)) {
            onResult(false, "请先授予位置权限")
            return
        }
        requestSingleLocation(app, trigger = "manual", forceFlush = true, netHint = lastNetworkSummary, onResult = onResult)
    }

    private fun scheduleNetworkLocationSample(transport: String, ssid: String) {
        val app = appContext ?: return
        if (!ShellPrefs(app).locationTrackingEnabled || !hasLocationPermission(app)) return
        val hint = if (ssid.isNotEmpty()) "$transport|$ssid" else transport
        synchronized(this) {
            scheduledNetworkFix?.cancel(false)
            scheduledNetworkFix = ioExecutor.schedule({
                requestSingleLocation(app, trigger = "network_change", forceFlush = true, netHint = hint, onResult = null)
            }, 3_000L, TimeUnit.MILLISECONDS)
        }
    }

    private fun preferredLocationProvider(lm: LocationManager): String? {
        val all = runCatching { lm.allProviders }.getOrDefault(emptyList())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && LocationManager.FUSED_PROVIDER in all) {
            return LocationManager.FUSED_PROVIDER
        }
        if (LocationManager.NETWORK_PROVIDER in all && runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)) {
            return LocationManager.NETWORK_PROVIDER
        }
        if (LocationManager.GPS_PROVIDER in all && runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)) {
            return LocationManager.GPS_PROVIDER
        }
        return all.firstOrNull { it != LocationManager.PASSIVE_PROVIDER }
    }

    @SuppressLint("MissingPermission")
    private fun requestSingleLocation(
        app: Context,
        trigger: String,
        forceFlush: Boolean,
        netHint: String,
        onResult: ((Boolean, String) -> Unit)?,
    ) {
        if (!hasLocationPermission(app)) {
            onResult?.invoke(false, "未获得位置权限")
            return
        }
        val lm = app.getSystemService(LocationManager::class.java)
        if (lm == null) {
            onResult?.invoke(false, "系统定位服务不可用")
            return
        }
        val provider = preferredLocationProvider(lm)
        if (provider == null) {
            onResult?.invoke(false, "没有可用的定位提供器，请开启系统位置信息")
            return
        }
        val signal = CancellationSignal()
        val timeoutTask = ioExecutor.schedule({ signal.cancel() }, 15_000L, TimeUnit.MILLISECONDS)
        runCatching {
            lm.getCurrentLocation(provider, signal, ioExecutor) { loc ->
                timeoutTask.cancel(false)
                val resolved = loc ?: fallbackLastKnownLocation(lm)
                if (resolved == null) {
                    onResult?.invoke(false, "暂时获取不到坐标，请确认已开启系统位置信息")
                    return@getCurrentLocation
                }
                val summary = onLocationFix(resolved, trigger = trigger, forceFlush = forceFlush, netOverride = netHint)
                if (summary != null) {
                    onResult?.invoke(true, "已上报：$summary")
                } else {
                    onResult?.invoke(false, "未匹配到启用的 location 订阅规则或定位精度不足")
                }
            }
        }.onFailure { err ->
            timeoutTask.cancel(false)
            Log.w(TAG, "getCurrentLocation($provider) failed", err)
            onResult?.invoke(false, "获取定位失败：${err.message ?: err.javaClass.simpleName}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun fallbackLastKnownLocation(lm: LocationManager): Location? {
        val candidates = listOfNotNull(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) LocationManager.FUSED_PROVIDER else null,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.GPS_PROVIDER,
            LocationManager.PASSIVE_PROVIDER,
        )
        var best: Location? = null
        for (p in candidates) {
            val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            if (best == null || loc.time > best.time) best = loc
        }
        return best
    }

    private fun onLocationFix(
        loc: Location,
        trigger: String,
        forceFlush: Boolean,
        netOverride: String? = null,
    ): String? {
        val ctx = appContext ?: return null
        val helper = db ?: return null
        val nowMs = if (loc.time > 0L) loc.time else System.currentTimeMillis()
        val activeRules = matchingRules("location", "", nowMs)
        if (activeRules.isEmpty()) return null

        val lat = loc.latitude
        val lon = loc.longitude
        val accuracyM = if (loc.hasAccuracy()) loc.accuracy.toInt() else -1
        val provider = loc.provider.orEmpty().ifEmpty { "unknown" }
        val netSummary = (netOverride ?: lastNetworkSummary).trim()
        val manual = trigger == "manual"

        val prev = runCatching {
            helper.readableDatabase.let { rdb ->
                Triple(
                    readKv(rdb, KV_LAST_LOC_LAT)?.toDoubleOrNull(),
                    readKv(rdb, KV_LAST_LOC_LON)?.toDoubleOrNull(),
                    readKv(rdb, KV_LAST_LOC_NET).orEmpty(),
                )
            }
        }.getOrDefault(Triple(null, null, ""))

        val firstEver = prev.first == null || prev.second == null
        var movedM = 0f
        if (!firstEver) {
            val out = FloatArray(1)
            Location.distanceBetween(prev.first!!, prev.second!!, lat, lon, out)
            movedM = out[0]
        }
        val netChanged = !firstEver && netSummary.isNotEmpty() && netSummary != prev.third

        val coords = String.format(Locale.US, "%.5f,%.5f", lat, lon)
        val parts = ArrayList<String>(4)
        parts.add(coords)
        if (accuracyM >= 0) parts.add("精度 ${accuracyM}m")
        parts.add(provider)
        if (netSummary.isNotEmpty()) parts.add(netSummary)
        val fullSummary = parts.joinToString(" · ")

        val title = when (trigger) {
            "manual" -> "位置更新 · 手动上报"
            "network_change" -> if (netSummary.startsWith("wifi")) "位置更新 · 切换 Wi-Fi" else "位置更新 · 切换网络"
            "passive" -> "位置更新"
            else -> "位置更新 · 位移"
        }

        val payload = JSONObject()
            .put("lat", lat)
            .put("lon", lon)
            .put("provider", provider)
            .put("trigger", trigger)
        if (accuracyM >= 0) payload.put("accuracy_m", accuracyM)
        if (netSummary.isNotEmpty()) payload.put("network", netSummary)
        if (!firstEver) payload.put("moved_m", movedM.toInt())

        val latBucket = String.format(Locale.US, "%.3f", lat)
        val lonBucket = String.format(Locale.US, "%.3f", lon)
        val minuteBucket = nowMs / 60_000L

        var enqueuedAny = false
        var wantImmediateFlush = forceFlush
        for (rule in activeRules) {
            if (!manual && accuracyM >= 0 && rule.maxAccuracyM > 0 && accuracyM > rule.maxAccuracyM) continue
            if (!manual && !firstEver && !netChanged && movedM < rule.minDistanceM) continue
            if (!EventRuleMatcher.matchesContent(rule.titleRegex, rule.textRegex, title, fullSummary)) continue
            if (!manual && !passCooldown("${rule.id}:location", rule.cooldownS)) continue
            val outSummary = redactText(rule.redact, fullSummary)
            val outPayload = if (rule.redact == "metadata_only") JSONObject() else payload
            val eventId = if (manual) {
                "loc:manual:${latBucket}_${lonBucket}:$nowMs"
            } else {
                "loc:${rule.id}:${latBucket}_${lonBucket}:${minuteBucket}:$trigger"
            }
            if (enqueueEvent(
                    eventId = eventId,
                    tsMs = nowMs,
                    adapter = "location",
                    eventType = "location_$trigger",
                    ruleId = rule.id,
                    packageName = "",
                    title = title,
                    summary = outSummary,
                    payload = outPayload,
                    delivery = if (forceFlush) "realtime" else rule.delivery,
                )
            ) {
                enqueuedAny = true
                if (rule.delivery == "realtime") wantImmediateFlush = true
            }
        }

        if (enqueuedAny) {
            lastLocationPreview = fullSummary
            runCatching {
                helper.writableDatabase.let { wdb ->
                    saveKv(wdb, KV_LAST_LOC_LAT, lat.toString())
                    saveKv(wdb, KV_LAST_LOC_LON, lon.toString())
                    saveKv(wdb, KV_LAST_LOC_NET, netSummary)
                    saveKv(wdb, KV_LAST_LOC_SUMMARY, fullSummary)
                }
            }
            if (wantImmediateFlush) flushAsync("location_$trigger")
            return coords
        }
        return null
    }

    private fun schedulePeriodicFlush(app: Context) {
        val scheduler = app.getSystemService(JobScheduler::class.java) ?: return
        if (scheduler.getPendingJob(JOB_ID) != null) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(app, EventFlushJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(30 * 60_000L)
            .setPersisted(true)
            .build()
        runCatching { scheduler.schedule(job) }
    }

    private fun readKv(db: SQLiteDatabase, key: String): String? {
        db.rawQuery("SELECT v FROM kv WHERE k = ?", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    private fun saveKv(db: SQLiteDatabase, key: String, value: String) {
        val cv = ContentValues().apply {
            put("k", key)
            put("v", value)
        }
        db.insertWithOnConflict("kv", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }
}

class EventFlushJobService : JobService() {
    private val worker = Executors.newSingleThreadExecutor()

    override fun onStartJob(params: JobParameters?): Boolean {
        DeviceEventBroker.init(applicationContext)
        worker.execute {
            runCatching { DeviceEventBroker.flushNow("job_periodic") }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true
}
