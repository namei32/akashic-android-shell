package com.akashic.shell

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors

/** 从 GitHub Releases 检查更新并通过系统 PackageInstaller 覆盖安装。 */
object AppUpdater {
    enum class Status(val id: String) {
        IDLE("idle"),
        CHECKING("checking"),
        UP_TO_DATE("up_to_date"),
        AVAILABLE("available"),
        DOWNLOADING("downloading"),
        INSTALLING("installing"),
        CONFIRMING("confirming"),
        INSTALLED("installed"),
        ERROR("error"),
    }

    data class ReleaseInfo(
        val versionCode: Int,
        val versionName: String,
        val sha256: String,
        val apkUrl: String,
        val notes: String,
    )

    private const val UPDATE_MANIFEST_URL =
        "https://github.com/namei32/akashic-android-shell/releases/latest/download/update.json"
    private const val MAX_REDIRECTS = 6
    private const val BUFFER_SIZE = 16 * 1024

    private val ALLOWED_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com",
    )

    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile var listener: (() -> Unit)? = null
    @Volatile private var status: Status = Status.IDLE
    @Volatile private var latestRelease: ReleaseInfo? = null
    @Volatile private var progress: Int = 0
    @Volatile private var message: String = ""

    fun stateJson(context: Context): JSONObject {
        val snapStatus: Status
        val snapRelease: ReleaseInfo?
        val snapProgress: Int
        val snapMessage: String
        synchronized(lock) {
            snapStatus = status
            snapRelease = latestRelease
            snapProgress = progress
            snapMessage = message
        }
        return JSONObject()
            .put("status", snapStatus.id)
            .put("currentVersion", BuildInfo.VERSION)
            .put("currentCode", BuildInfo.VERSION_CODE)
            .put("latestVersion", snapRelease?.versionName ?: "")
            .put("latestCode", snapRelease?.versionCode ?: 0)
            .put("notes", snapRelease?.notes ?: "")
            .put("progress", snapProgress)
            .put("message", snapMessage)
            .put("canInstallPackages", context.packageManager.canRequestPackageInstalls())
    }

    fun checkForUpdate(context: Context) {
        val appContext = context.applicationContext
        synchronized(lock) {
            if (status == Status.CHECKING || status == Status.DOWNLOADING || status == Status.INSTALLING) return
            status = Status.CHECKING
            progress = 0
            message = "正在从 GitHub Releases 检查更新…"
        }
        notifyListener()

        executor.execute {
            try {
                val release = fetchManifest()
                synchronized(lock) {
                    latestRelease = release
                    if (release.versionCode > BuildInfo.VERSION_CODE) {
                        status = Status.AVAILABLE
                        message = "发现新版本 v${release.versionName}"
                    } else {
                        status = Status.UP_TO_DATE
                        message = "已是最新版本 (v${BuildInfo.VERSION})"
                    }
                }
            } catch (error: Throwable) {
                synchronized(lock) {
                    status = Status.ERROR
                    message = formatNetworkError(error)
                }
            }
            notifyListener()
        }
    }

    fun downloadAndInstall(activity: Activity) {
        val release = synchronized(lock) {
            if (status == Status.CHECKING || status == Status.DOWNLOADING || status == Status.INSTALLING) {
                return
            }
            latestRelease
        }
        if (release == null || release.versionCode <= BuildInfo.VERSION_CODE) {
            checkForUpdate(activity)
            return
        }
        if (!activity.packageManager.canRequestPackageInstalls()) {
            synchronized(lock) {
                status = Status.AVAILABLE
                message = "请先在系统设置中开启「允许安装未知应用」，开启后返回再点更新"
            }
            notifyListener()
            openInstallPermissionSettings(activity)
            return
        }

        val appContext = activity.applicationContext
        synchronized(lock) {
            status = Status.DOWNLOADING
            progress = 0
            message = "正在下载 v${release.versionName}…"
        }
        notifyListener()

        executor.execute {
            val updatesDir = File(appContext.cacheDir, "updates").apply { mkdirs() }
            val safeVersion = release.versionName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val apkFile = File(updatesDir, "akashic-shell-v$safeVersion.apk")
            try {
                updatesDir.listFiles()?.forEach { old -> if (old != apkFile) old.delete() }
                downloadApk(release, apkFile)
                synchronized(lock) {
                    status = Status.INSTALLING
                    progress = 100
                    message = "校验通过，正在准备系统安装…"
                }
                notifyListener()
                commitPackageInstall(appContext, apkFile)
            } catch (error: Throwable) {
                synchronized(lock) {
                    status = Status.ERROR
                    message = formatInstallError(error)
                }
                notifyListener()
            } finally {
                runCatching { apkFile.delete() }
            }
        }
    }

    fun onInstallStatus(context: Context, resultStatus: Int, statusMessage: String?, confirmIntent: Intent?) {
        when (resultStatus) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                synchronized(lock) {
                    status = Status.CONFIRMING
                    message = "请在系统弹窗中点击「更新」"
                }
                notifyListener()
                if (confirmIntent != null) {
                    runCatching {
                        confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(confirmIntent)
                    }.onFailure { error ->
                        synchronized(lock) {
                            status = Status.ERROR
                            message = "无法打开系统安装确认页：${error.message ?: "未知错误"}"
                        }
                        notifyListener()
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                synchronized(lock) {
                    status = Status.INSTALLED
                    message = "更新已安装"
                }
                notifyListener()
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                synchronized(lock) {
                    status = if (latestRelease != null && latestRelease!!.versionCode > BuildInfo.VERSION_CODE) {
                        Status.AVAILABLE
                    } else {
                        Status.IDLE
                    }
                    message = "已取消安装，可随时重试"
                }
                notifyListener()
            }
            PackageInstaller.STATUS_FAILURE_CONFLICT -> {
                synchronized(lock) {
                    status = Status.ERROR
                    message = "签名与当前安装包不一致，无法直接覆盖安装"
                }
                notifyListener()
            }
            else -> {
                synchronized(lock) {
                    status = Status.ERROR
                    message = "安装失败：${statusMessage?.takeIf { it.isNotBlank() } ?: "code=$resultStatus"}"
                }
                notifyListener()
            }
        }
    }

    fun openInstallPermissionSettings(activity: Activity) {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}"))
        runCatching { activity.startActivity(intent) }.onFailure {
            runCatching { activity.startActivity(fallback) }
        }
    }

    private fun fetchManifest(): ReleaseInfo {
        val conn = openAllowedConnection(UPDATE_MANIFEST_URL, "application/json")
        try {
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                throw ManifestNotFoundException()
            }
            if (code !in 200..299) {
                error("HTTP $code")
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            val versionCode = json.optInt("versionCode", 0)
            val versionName = json.optString("versionName", "").trim()
            val sha256 = json.optString("sha256", "").trim().lowercase(Locale.ROOT)
            val apkUrl = json.optString("apkUrl", "").trim()
            val notes = json.optString("notes", "").trim()
            require(versionCode > 0 && versionName.isNotEmpty() && apkUrl.isNotEmpty()) {
                "更新清单字段不完整"
            }
            validateAllowedUrl(apkUrl)
            return ReleaseInfo(versionCode, versionName, sha256, apkUrl, notes)
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadApk(release: ReleaseInfo, targetFile: File) {
        val conn = openAllowedConnection(release.apkUrl, "*/*", readTimeoutMs = 45_000)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                error("下载失败 HTTP $code")
            }
            val total = conn.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastReportedPct = -1
            var lastNotifyMs = 0L

            conn.inputStream.use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        downloaded += read
                        if (total > 0) {
                            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            val now = SystemClock.uptimeMillis()
                            if (pct == 100 || pct - lastReportedPct >= 2 || now - lastNotifyMs >= 150L) {
                                lastReportedPct = pct
                                lastNotifyMs = now
                                synchronized(lock) { progress = pct }
                                notifyListener()
                            }
                        }
                    }
                    output.flush()
                }
            }
            require(downloaded > 10_000L) { "安装包体积异常 ($downloaded 字节)" }
            if (release.sha256.isNotEmpty()) {
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                require(actual == release.sha256) { "安装包 SHA-256 校验不匹配" }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun commitPackageInstall(appContext: Context, apkFile: File) {
        val installer = appContext.packageManager.packageInstaller
        val length = apkFile.length()
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(appContext.packageName)
            setSize(length)
        }
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            session.openWrite("base.apk", 0L, length).use { out ->
                FileInputStream(apkFile).use { input ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                    }
                }
                session.fsync(out)
            }
            val callbackIntent = Intent(appContext, UpdateInstallReceiver::class.java).apply {
                action = UpdateInstallReceiver.ACTION_INSTALL_RESULT
            }
            val pendingIntent = PendingIntent.getBroadcast(
                appContext,
                3001,
                callbackIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(pendingIntent.intentSender)
        } catch (error: Throwable) {
            runCatching { session.abandon() }
            throw error
        } finally {
            runCatching { session.close() }
        }
    }

    private fun openAllowedConnection(
        initialUrl: String,
        accept: String,
        readTimeoutMs: Int = 15_000,
    ): HttpURLConnection {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECTS) {
            val url = validateAllowedUrl(currentUrl)
            val conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 12_000
                readTimeout = readTimeoutMs
                requestMethod = "GET"
                setRequestProperty("User-Agent", "AkashicShell/${BuildInfo.VERSION}")
                setRequestProperty("Accept", accept)
            }
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                require(!location.isNullOrBlank()) { "重定向缺少 Location" }
                currentUrl = URL(url, location).toString()
                continue
            }
            return conn
        }
        error("重定向次数过多")
    }

    private fun validateAllowedUrl(rawUrl: String): URL {
        val url = URL(rawUrl)
        require(url.protocol.equals("https", ignoreCase = true)) { "更新链接必须使用 HTTPS" }
        val host = url.host.lowercase(Locale.ROOT)
        val allowed = host in ALLOWED_HOSTS || host.endsWith(".githubusercontent.com")
        require(allowed) { "不允许的更新域名: $host" }
        return url
    }

    private fun formatNetworkError(error: Throwable): String = when (error) {
        is ManifestNotFoundException -> "暂无已发布的正式版本"
        else -> "连接 GitHub 失败，请检查网络或代理：${error.message ?: error.javaClass.simpleName}"
    }

    private fun formatInstallError(error: Throwable): String =
        "更新准备失败：${error.message ?: error.javaClass.simpleName}"

    private fun notifyListener() {
        val cb = listener ?: return
        main.post { cb.invoke() }
    }

    private class ManifestNotFoundException : RuntimeException("404")
}
