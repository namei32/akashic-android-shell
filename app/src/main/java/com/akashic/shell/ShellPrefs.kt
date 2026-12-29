package com.akashic.shell

import android.content.Context
import org.json.JSONObject

// 壳只保存平台状态：服务器地址、通知游标和引导进度，不保存任何聊天内容。
class ShellPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("shell", Context.MODE_PRIVATE)

    val serverUrl: String? get() = prefs.getString(KEY_SERVER, null)
    val serverUrls: List<String> get() = synchronized(prefs) { ServerListHelper.parse(prefs.getString(KEY_SERVERS, null), serverUrl) }
    val autoConnect: Boolean get() = prefs.getBoolean(KEY_AUTO_CONNECT, false)
    val notificationCursor: JSONObject? get() = prefs.getString(KEY_CURSOR, null)?.let(::JSONObject)
    val onboardingDone: Boolean get() = prefs.getBoolean(KEY_ONBOARDING, false)
    val notificationsWanted: Boolean get() = prefs.getBoolean(KEY_WANTED, false)
    val notificationAsked: Boolean get() = prefs.getBoolean(KEY_ASKED, false)
    val phoneUseEnabled: Boolean get() = prefs.getBoolean(KEY_PHONE_USE, true)
    val foregroundControlEnabled: Boolean get() = prefs.getBoolean(KEY_FOREGROUND_CONTROL, true)
    val adbPaired: Boolean get() = prefs.getBoolean(KEY_ADB_PAIRED, false)
    val lastAdbConnectPort: Int get() = prefs.getInt(KEY_ADB_PORT, 0)
    val navHandleAssistEnabled: Boolean get() = prefs.getBoolean(KEY_NAV_HANDLE_ASSIST, false)
    val navHandleOwnedByUs: Boolean get() = prefs.getBoolean(KEY_NAV_HANDLE_OWNED, false)
    val locationTrackingEnabled: Boolean get() = prefs.getBoolean(KEY_LOCATION_TRACKING, false)

    // Activity 与 Service 共用同一个 SharedPreferences 锁，切换地址与保存进度不能交错。
    fun selectServer(url: String, autoConnect: Boolean) = synchronized(prefs) {
        val nextList = ServerListHelper.add(serverUrls, url)
        val edit = prefs.edit()
            .putString(KEY_SERVER, url)
            .putString(KEY_SERVERS, ServerListHelper.serialize(nextList))
            .putBoolean(KEY_AUTO_CONNECT, autoConnect)
        if (url != serverUrl) edit.remove(KEY_CURSOR)
        check(edit.commit()) { "服务器地址保存失败" }
    }

    fun addServerUrl(url: String): List<String> = synchronized(prefs) {
        val nextList = ServerListHelper.add(serverUrls, url)
        check(prefs.edit().putString(KEY_SERVERS, ServerListHelper.serialize(nextList)).commit()) { "服务器列表保存失败" }
        nextList
    }

    fun removeServerUrl(url: String): List<String> = synchronized(prefs) {
        val nextList = ServerListHelper.remove(serverUrls, url)
        check(prefs.edit().putString(KEY_SERVERS, ServerListHelper.serialize(nextList)).commit()) { "服务器列表保存失败" }
        nextList
    }

    fun setAutoConnect(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_CONNECT, enabled).apply()
    }

    fun saveCursor(server: String, cursor: JSONObject) = synchronized(prefs) {
        if (server != serverUrl) return@synchronized
        check(prefs.edit().putString(KEY_CURSOR, cursor.toString()).commit()) { "通知进度保存失败" }
    }

    fun advanceCursor(server: String, session: String, seq: Long) = synchronized(prefs) {
        if (server != serverUrl) return@synchronized
        val cursor = notificationCursor ?: error("缺少通知起始进度")
        if (seq <= cursor.optLong(session, -1)) return@synchronized
        cursor.put(session, seq)
        saveCursor(server, cursor)
    }

    fun finishOnboarding(wantNotifications: Boolean) {
        prefs.edit().putBoolean(KEY_ONBOARDING, true).putBoolean(KEY_WANTED, wantNotifications).apply()
    }

    fun setNotificationsWanted(wanted: Boolean) {
        prefs.edit().putBoolean(KEY_WANTED, wanted).apply()
    }

    fun markNotificationAsked() {
        prefs.edit().putBoolean(KEY_ASKED, true).apply()
    }

    fun setPhoneUseEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PHONE_USE, enabled).apply()
    }

    fun setForegroundControlEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FOREGROUND_CONTROL, enabled).apply()
    }

    fun setAdbPaired(paired: Boolean) {
        prefs.edit().putBoolean(KEY_ADB_PAIRED, paired).apply()
    }

    fun setLastAdbConnectPort(port: Int) {
        prefs.edit().putInt(KEY_ADB_PORT, port).apply()
    }

    fun setNavHandleAssistEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NAV_HANDLE_ASSIST, enabled).apply()
    }

    fun setNavHandleOwnedByUs(owned: Boolean) {
        prefs.edit().putBoolean(KEY_NAV_HANDLE_OWNED, owned).apply()
    }

    fun setLocationTrackingEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_LOCATION_TRACKING, enabled).apply()
    }

    private companion object {
        const val KEY_AUTO_CONNECT = "auto_connect"
        const val KEY_SERVER = "server_url"
        const val KEY_SERVERS = "server_urls"
        const val KEY_CURSOR = "notification_sequences"
        const val KEY_ONBOARDING = "onboarding_done"
        const val KEY_WANTED = "notifications_wanted"
        const val KEY_ASKED = "notification_asked"
        const val KEY_PHONE_USE = "phone_use_enabled"
        const val KEY_FOREGROUND_CONTROL = "foreground_control_enabled"
        const val KEY_ADB_PAIRED = "adb_paired"
        const val KEY_ADB_PORT = "adb_connect_port"
        const val KEY_NAV_HANDLE_ASSIST = "nav_handle_assist_enabled"
        const val KEY_NAV_HANDLE_OWNED = "nav_handle_owned_by_us"
        const val KEY_LOCATION_TRACKING = "location_tracking_enabled"
    }
}
