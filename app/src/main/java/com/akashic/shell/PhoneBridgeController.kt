package com.akashic.shell

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.RemoteException
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.Surface
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.locks.ReentrantLock

// 端侧后台控制桥：向 Akashic 服务端维持 /api/phone/stream 长连接，管理 UID 2000 特权 VirtualDisplay 与右下角画中画小窗。
object PhoneBridgeController {
    private const val TAG = "AkashicPhoneBridge"
    // 服务端每 10s 发心跳；25s 收不到就认定长连接已失效并重连。
    private const val READ_TIMEOUT_MS = 25_000
    private const val REPLY_READ_TIMEOUT_MS = 30_000
    private const val REPLY_ATTEMPTS = 3
    private const val RPC_WAKE_LOCK_MS = 120_000L
    private const val PREVIEW_INTERVAL_MS = 500L
    private const val SPARSE_TREE_NAMES = 3
    private val BACKOFF_MS = longArrayOf(1_000, 2_000, 5_000, 10_000, 30_000)

    private enum class DisplayRequestMode {
        AUTO,
        BACKGROUND,
        FOREGROUND,
    }

    private enum class DisplayTarget(val wire: String) {
        BACKGROUND("background"),
        FOREGROUND("foreground"),
    }

    private enum class PhoneAction {
        LAUNCH_APP, TAP, TYPE_TEXT, CLEAR_TEXT, SCROLL, SWIPE, BACK, PRESS_KEY,
        OPEN_LINK, SHARE_TEXT, HAND_TO_USER, RESUME_FROM_USER, WAIT,
    }
    private val FOREGROUND_SYSTEM_KEYS = setOf("BACK", "HOME", "RECENTS", "NOTIFICATIONS", "QUICK_SETTINGS")
    private val NO_CHANGE_SCREENSHOT = setOf(PhoneAction.TAP, PhoneAction.SWIPE, PhoneAction.SCROLL, PhoneAction.BACK, PhoneAction.PRESS_KEY)

    private data class ConnectionOwner(val server: String, val connectionId: String)

    @Volatile private var activeOwner: ConnectionOwner? = null
    val connected: Boolean get() = activeOwner != null
    @Volatile var lastForegroundAttemptMs: Long = 0L
        private set
    @Volatile var connectionError: String? = null
        private set
    @Volatile var pipMode: PipMode = PipMode.HIDDEN
        private set
    @Volatile var pipLabel: String = "后台待命"
        private set
    @Volatile var takeoverReason: String? = null
        private set
    private var handedTaskId: Int? = null
    @Volatile var virtualDisplayId: Int? = null
        private set
    @Volatile var isTrustedVirtualDisplay: Boolean = false
        private set
    @Volatile var latestPreviewPng: ByteArray? = null
        private set

    var pipListener: ((PipMode, String, ByteArray?) -> Unit)? = null

    @Volatile private var latestAppContext: Context? = null
    private var worker: Thread? = null
    @Volatile private var runToken: Any? = null
    private val effectLock = ReentrantLock()
    @Volatile private var activeConnection: HttpURLConnection? = null
    private val wake = Any()

    private var displayThread: HandlerThread? = null
    private var displayHandler: Handler? = null
    private var imageReader: ImageReader? = null
    private var localVirtualDisplay: VirtualDisplay? = null
    private val activePackages = LinkedHashSet<String>()
    private data class CapturedScreen(val json: JSONObject, val elements: Map<Int, ScreenElement>)
    private enum class TargetUse { TAP, EDIT, SCROLL }
    private val refCounter = java.util.concurrent.atomic.AtomicInteger(1)
    private val bgRefRegistry = RefRegistry(refCounter)
    private val fgRefRegistry = RefRegistry(refCounter)

    // 发布给插件过的编号 -> 所属 displayId；Shell 重启后为空，旧对话里的裸编号不会跨屏串台。
    private val publishedRefs = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    @Volatile private var foregroundInterrupted: Boolean = false
    @Volatile private var fgRequiredScreenshotUptimeMs: Long = 0L
    @Volatile private var backgroundTouchedSinceFinish: Boolean = false
    @Volatile private var displayGeneration = Any()
    // 虚拟屏最新一帧（行宽含 stride 填充）；截图按需编码，不在每帧上编码整屏 PNG。
    private val frameLock = Any()
    private var frameBitmap: Bitmap? = null
    private var frameSize = 0 to 0
    private data class DisplayGeometry(val width: Int, val height: Int, val rotation: Int)
    private var frameGeometry: DisplayGeometry? = null
    private var frameSeq = 0L
    private var encodedSeq = -1L
    private var encodedPng: ByteArray? = null
    private var frameTimestampNanos = 0L
    private var requiredFrameNanos = 0L
    private var requiredScreenshotUptimeMs = 0L

    // 最近的端侧失败（回传失败等），随下一次 ack 报给服务端。
    private val recentErrors = ArrayDeque<String>()
    private val handledRequests = LinkedHashSet<String>()

    fun sync(context: Context) {
        latestAppContext = context.applicationContext
        val prefs = ShellPrefs(context)
        val should = prefs.serverUrl != null && prefs.phoneUseEnabled
        if (should) {
            ShellHelperHub.tryAutoStartIfPaired(context.applicationContext)
            start(context.applicationContext)
        } else {
            stop()
        }
    }

    @Synchronized
    fun start(appContext: Context) {
        if (runToken != null && worker?.isAlive == true) {
            synchronized(wake) { (wake as Object).notifyAll() }
            return
        }
        val token = Any()
        runToken = token
        worker = Thread({ loop(appContext, token) }, "AkashicPhoneBridge").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stop() {
        runToken = null
        activeOwner = null
        activeConnection?.disconnect()
        synchronized(wake) { (wake as Object).notifyAll() }
        AkashicAccessibilityService.instance?.hideForegroundBanner()
        foregroundInterrupted = false
        fgRefRegistry.forgetNodes()
        publishedRefs.clear()
        updatePip(PipMode.HIDDEN, "已关闭", null)
        ShellStatus.notifyChanged()
        // 避免在主线程同步等待 effectLock 或执行 Binder 释放；放后台线程按序回收虚拟屏。
        Thread({
            effectLock.lock()
            try {
                if (runToken == null) {
                    releaseVirtualDisplay()
                }
            } finally {
                effectLock.unlock()
            }
        }, "AkashicPhoneStopCleanup").apply {
            isDaemon = true
            start()
        }
    }

    /** 用户点击前台悬浮条的「停止」按钮时立即中断当前前台操控流程。 */
    fun interruptForeground() {
        foregroundInterrupted = true
        AkashicAccessibilityService.instance?.hideForegroundBanner()
    }

    fun deviceId(context: Context): String {
        val aid = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull()?.take(8).orEmpty()
        val modelSlug = Build.MODEL.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        return if (aid.isNotEmpty()) "$modelSlug-$aid" else modelSlug.ifEmpty { "android-phone" }
    }

    /** 用户真实点击后先记录任务身份，再发送移交；回包丢失也不丢 owner。 */
    fun handleTakeoverTap() {
        if (!effectLock.tryLock()) {
            recordError("接管未开始：后台操作仍在执行，请稍后重试")
            return
        }
        val generation = displayGeneration
        val displayId = virtualDisplayId
        try {
            if (takeoverReason == null) return
            val source = checkNotNull(displayId) { "后台显示器已释放，未移交任务" }
            check(isTrustedVirtualDisplay && source > Display.DEFAULT_DISPLAY) { "后台显示器身份已失效" }
            val helper = taskTransferHelper()
            val recordedId = synchronized(this) {
                check(isCurrentTakeover(displayId, generation)) { "接管所属显示器已变化" }
                handedTaskId
            }
            val id = recordedId ?: helper.topTaskId(source).also {
                check(it >= 0) { "无法确定后台显示器的可移交任务，未操作主屏" }
                synchronized(this) {
                    check(isCurrentTakeover(displayId, generation)) { "接管所属显示器已变化" }
                    handedTaskId = it
                }
            }
            advanceFrameWatermark()
            check(helper.moveTaskById(id, source, Display.DEFAULT_DISPLAY)) {
                "任务移交结果未确认，可能已生效；任务身份和接管状态已保留，请先核实"
            }
            updateTakeoverPip(displayId, generation, "已提交移交请求，请检查主屏")
        } catch (error: RemoteException) {
            reportTakeoverFailure("移交结果未知，可能已生效；任务身份已保留，请核实：${error.message}", displayId, generation)
        } catch (error: IllegalStateException) {
            reportTakeoverFailure(error.message ?: error.javaClass.simpleName, displayId, generation)
        } catch (error: SecurityException) {
            reportTakeoverFailure(error.message ?: error.javaClass.simpleName, displayId, generation)
        } finally {
            effectLock.unlock()
        }
    }

    private fun isCurrentTakeover(displayId: Int?, generation: Any): Boolean =
        virtualDisplayId == displayId && displayGeneration === generation && takeoverReason != null

    private fun reportTakeoverFailure(message: String, displayId: Int?, generation: Any) {
        recordError("接管未确认：$message")
        updateTakeoverPip(displayId, generation, "接管未确认，请稍后重试")
    }

    /** 与显示器释放共用现有 monitor，迟到的回包不能复活已结束的接管 UI。 */
    private fun updateTakeoverPip(displayId: Int?, generation: Any, label: String) = synchronized(this) {
        if (isCurrentTakeover(displayId, generation)) updatePip(PipMode.NEEDS_YOU, label, null)
        else recordError("接管所属显示器已释放或变化，结果未知；未重新发布接管状态")
    }

    /** 旧助手只返回 UID/PID；不调用已退役的按包名移动事务。 */
    private fun taskTransferHelper(): IAkashicShell {
        val helper = checkNotNull(ShellHelperHub.shell) { "后台助手未连接，接管状态已保留" }
        val identity = helper.identity()
        check(identity.size >= 3 && identity[2] == IAkashicShell.TASK_TRANSFER_VERSION) {
            "后台助手不支持确切任务移交，请重建助手后重试；未按包名移动任务"
        }
        return helper
    }

    private fun updatePip(mode: PipMode, label: String, png: ByteArray?) {
        synchronized(frameLock) {
            pipMode = mode
            pipLabel = label
            // DONE 可保留刚释放屏幕的末帧，其它模式不能借用已退役 reader 的图。
            if (imageReader == null && mode != PipMode.DONE) latestPreviewPng = null
            if (png != null) latestPreviewPng = png
            pipListener?.invoke(mode, label, latestPreviewPng)
        }
        ShellStatus.notifyChanged()
    }

    fun currentPipState(): Triple<PipMode, String, ByteArray?> = synchronized(frameLock) {
        Triple(pipMode, pipLabel, latestPreviewPng)
    }

    private fun ensureVirtualDisplay(context: Context): Int {
        virtualDisplayId?.let { currentId ->
            if (isTrustedVirtualDisplay && ShellHelperHub.shell != null) return currentId
            // 助手断开后，清理已失去 owner 的显示器引用。
            releaseVirtualDisplay()
        }
        synchronized(this) {
            virtualDisplayId?.let { return it }
            val dm = context.getSystemService(DisplayManager::class.java)
            val metrics = DisplayMetrics()
            val main = dm.getDisplay(Display.DEFAULT_DISPLAY)
            @Suppress("DEPRECATION")
            main?.getRealMetrics(metrics)
            // getRealMetrics 跟着主屏当前方向走：主屏横着时建出的后台屏会是横的，竖屏应用只占中间一条。
            // 按主屏自然方向（rotation 0）定尺寸，后台屏建好后不再随主屏旋转改变。
            val turned = main?.rotation == Surface.ROTATION_90 || main?.rotation == Surface.ROTATION_270
            val realW = metrics.widthPixels.takeIf { it > 0 } ?: 1080
            val realH = metrics.heightPixels.takeIf { it > 0 } ?: 2400
            val w = if (turned) realH else realW
            val h = if (turned) realW else realH
            val dpi = (metrics.densityDpi.takeIf { it > 0 } ?: 420)

            val ht = HandlerThread("akashic-vd").apply { start() }
            val hnd = Handler(ht.looper)
            val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            setFrameReader(reader)
            var lastPreviewMs = 0L
            reader.setOnImageAvailableListener({ r ->
                val img = try {
                    r.acquireLatestImage()
                } catch (error: IllegalStateException) {
                    // release 可与 acquire 并发；只有已退役 reader 的关闭异常可忽略。
                    if (synchronized(frameLock) { imageReader === r }) {
                        recordError("后台帧读取失败: ${error.message}")
                    }
                    return@setOnImageAvailableListener
                } ?: return@setOnImageAvailableListener
                try {
                    if (!copyFrame(r, img, w, h)) return@setOnImageAvailableListener
                    val now = SystemClock.uptimeMillis()
                    if (now - lastPreviewMs >= PREVIEW_INTERVAL_MS || latestPreviewPng == null) {
                        lastPreviewMs = now
                        encodePreview(r)?.let { publishPreview(r, it) }
                    }
                } catch (error: RuntimeException) {
                    if (synchronized(frameLock) { imageReader === r }) {
                        recordError("后台帧处理失败: ${error.message}")
                    }
                } finally {
                    try {
                        img.close()
                    } catch (error: IllegalStateException) {
                        if (synchronized(frameLock) { imageReader === r }) {
                            recordError("后台帧关闭失败: ${error.message}")
                        }
                    }
                }
            }, hnd)

            // 1. 优先通过已配对的 UID 2000 ShellService 创建带 TRUSTED + OWN_FOCUS + STEAL_TOP_FOCUS_DISABLED 的后台虚拟屏
            val sh = ShellHelperHub.shell ?: run {
                ShellHelperHub.tryAutoStartIfPaired(context)
                SystemClock.sleep(500L)
                ShellHelperHub.shell
            }
            if (sh != null) {
                val id = runCatching { sh.createDisplay(reader.surface, w, h, dpi) }.getOrDefault(-1)
                if (id > 0) {
                    displayThread = ht
                    displayHandler = hnd
                    virtualDisplayId = id
                    isTrustedVirtualDisplay = true
                    return id
                }
            }

            setFrameReader(null)
            reader.close()
            ht.quitSafely()
            error("后台手机控制未就绪：请连接 UID 2000 助手并确认设备支持独立显示器；未接管主屏")
        }
    }

    // 电源状态未知或无法独立唤醒时保留任务并报错，不借主屏唤醒或重建掩盖失败。
    private fun ensureAwakeDisplay(context: Context): Int {
        val id = ensureVirtualDisplay(context)
        val sh = ShellHelperHub.shell
        check(isTrustedVirtualDisplay && id > Display.DEFAULT_DISPLAY && sh != null) {
            "后台显示器未就绪，未接管主屏"
        }
        check(sh.keepAwake(id)) { "后台显示器无法独立唤醒；已保留当前任务，未唤醒主屏" }
        return id
    }

    private fun releaseVirtualDisplay(): ByteArray? {
        return synchronized(this) {
            // 先撤销帧 owner，旧回调和锁外 PNG 编码完成后也不能重新发布。
            val retiredReader: ImageReader?
            val finalPreview: ByteArray?
            synchronized(frameLock) {
                retiredReader = imageReader
                finalPreview = if (retiredReader != null) latestPreviewPng else null
                setFrameReader(null)
            }
            val id = virtualDisplayId
            if (isTrustedVirtualDisplay && id != null && id > 0) {
                runCatching { ShellHelperHub.shell?.releaseDisplay(id) }
            }
            localVirtualDisplay?.release()
            localVirtualDisplay = null
            virtualDisplayId = null
            isTrustedVirtualDisplay = false
            retiredReader?.close()
            displayThread?.quitSafely()
            displayThread = null
            displayHandler = null
            activePackages.clear()
            bgRefRegistry.forgetNodes()
            publishedRefs.entries.removeIf { it.value > Display.DEFAULT_DISPLAY }
            backgroundTouchedSinceFinish = false
            displayGeneration = Any()
            takeoverReason = null
            handedTaskId = null
            finalPreview
        }
    }

    private fun refRegistryFor(displayId: Int): RefRegistry =
        if (displayId == Display.DEFAULT_DISPLAY) fgRefRegistry else bgRefRegistry

    private fun isVirtualDisplayCapable(): Boolean {
        val sh = ShellHelperHub.shell ?: return false
        return runCatching { sh.asBinder().isBinderAlive }.getOrDefault(false)
    }

    private fun isMainDisplayOn(context: Context): Boolean {
        val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) {
            return display.state == Display.STATE_ON
        }
        return context.getSystemService(PowerManager::class.java)?.isInteractive == true
    }

    private fun isMainKeyguardLocked(context: Context): Boolean =
        context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    private fun parseDisplayRequest(payload: JSONObject): DisplayRequestMode {
        val raw = payload.optString("display", "auto").trim().lowercase().ifEmpty { "auto" }
        return when (raw) {
            "background" -> DisplayRequestMode.BACKGROUND
            "foreground" -> DisplayRequestMode.FOREGROUND
            "auto" -> DisplayRequestMode.AUTO
            else -> error("未知目标屏幕 display=$raw，仅支持 auto、background 或 foreground")
        }
    }

    private fun ensureForegroundReady(context: Context, requireUnlocked: Boolean): Int {
        val prefs = ShellPrefs(context)
        check(prefs.foregroundControlEnabled) {
            "PHONE_FOREGROUND_DISABLED: 手机端已关闭前台操控，请在 Akashic Shell 设置中开启「允许前台主屏操控」"
        }
        check(AkashicAccessibilityService.instance != null) {
            "PHONE_A11Y_OFFLINE: 未开启无障碍服务，无法操控前台；请在 Akashic Shell 设置中开启无障碍服务"
        }
        check(isMainDisplayOn(context)) {
            "PHONE_SCREEN_OFF: 主屏当前处于息屏状态，前台操控要求手机亮屏；请先点亮手机，或配对后台虚拟屏"
        }
        if (requireUnlocked) {
            check(!isMainKeyguardLocked(context)) {
                "PHONE_SCREEN_LOCKED: 主屏当前处于锁屏状态，前台操控要求手机已解锁；请先解锁手机，或使用后台虚拟屏"
            }
        }
        return Display.DEFAULT_DISPLAY
    }

    /** 在真正提交前台主屏副作用前二次复核连接、开关、亮屏、解锁与急停状态。 */
    private fun assertForegroundSideEffectAllowed(context: Context, owner: ConnectionOwner) {
        check(activeOwner === owner) { "PHONE_STALE_CONNECTION: 连接已失效，已取消前台输入" }
        check(!foregroundInterrupted) { "PHONE_USER_INTERRUPTED: 用户已在手机端点击停止前台操作" }
        ensureForegroundReady(context, requireUnlocked = true)
    }

    /**
     * 准备目标屏幕：
     * - BACKGROUND：强制走后台虚拟屏，不可用直接报错不降级；
     * - FOREGROUND：强制走主屏前台；
     * - AUTO：优先尝试后台独立虚拟屏，若助手离线或无副作用准备阶段失败则安全降级到前台主屏。
     */
    private fun prepareTargetDisplay(
        context: Context,
        requestMode: DisplayRequestMode,
        requireUnlocked: Boolean,
        forHandToUser: Boolean = false,
    ): Pair<DisplayTarget, Int> = when (requestMode) {
        DisplayRequestMode.BACKGROUND -> {
            if (forHandToUser) {
                val existing = virtualDisplayId
                check(existing != null && existing > Display.DEFAULT_DISPLAY && isTrustedVirtualDisplay) {
                    "后台显示器未就绪，无法移交任务到主屏"
                }
                DisplayTarget.BACKGROUND to existing
            } else {
                DisplayTarget.BACKGROUND to ensureAwakeDisplay(context)
            }
        }
        DisplayRequestMode.FOREGROUND -> DisplayTarget.FOREGROUND to ensureForegroundReady(context, requireUnlocked)
        DisplayRequestMode.AUTO -> {
            if (forHandToUser) {
                val existing = virtualDisplayId
                check(existing != null && existing > Display.DEFAULT_DISPLAY && isTrustedVirtualDisplay) {
                    "后台显示器未就绪，无法移交任务到主屏"
                }
                DisplayTarget.BACKGROUND to existing
            } else if (isVirtualDisplayCapable()) {
                val bgId = runCatching { ensureAwakeDisplay(context) }.onFailure { err ->
                    recordError("auto 准备后台虚拟屏失败，尝试降级前台: ${err.message}")
                }.getOrNull()
                if (bgId != null) {
                    DisplayTarget.BACKGROUND to bgId
                } else {
                    DisplayTarget.FOREGROUND to ensureForegroundReady(context, requireUnlocked)
                }
            } else {
                DisplayTarget.FOREGROUND to ensureForegroundReady(context, requireUnlocked)
            }
        }
    }

    private fun loop(context: Context, token: Any) {
        val prefs = ShellPrefs(context)
        var attempts = 0
        while (runToken === token) {
            val server = prefs.serverUrl
            if (server == null || !prefs.phoneUseEnabled) break
            val established = connectOnce(context, server, token)
            ShellStatus.notifyChanged()
            if (runToken !== token) break
            val waitMs = if (established) {
                attempts = 0
                1_000L
            } else {
                val ms = BACKOFF_MS[minOf(attempts, BACKOFF_MS.lastIndex)]
                attempts++
                ms
            }
            synchronized(wake) {
                if (runToken === token) (wake as Object).wait(waitMs)
            }
        }
    }

    private fun buildHello(context: Context): JSONObject {
        return currentStateJson(context)
            .put("type", "hello")
            .put("device_id", deviceId(context))
            .put("device_name", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            .put("model", Build.MODEL ?: "Android")
            .put("sdk_int", Build.VERSION.SDK_INT)
            .put("shell_version", BuildInfo.VERSION)
            .put("supports_ack", true)
            .put("supports_connection_id", true)
            .put("supports_snapshot_ref", true)
            .put("supports_tree_v2", true)
            .put("supports_apps", true)
            .put("supports_events", true)
            .put("supports_foreground", true)
    }

    private fun currentStateJson(context: Context): JSONObject {
        val prefs = ShellPrefs(context)
        val sh = ShellHelperHub.shell
        val shReady = isVirtualDisplayCapable()
        val a11y = AkashicAccessibilityService.instance
        val a11yReady = a11y != null
        val fgAllowed = prefs.foregroundControlEnabled
        val mode = when {
            shReady -> "virtual_display"
            a11yReady -> "accessibility_only"
            else -> "pairing_required"
        }
        val defaultTarget = when {
            shReady -> "background"
            a11yReady && fgAllowed -> "foreground"
            else -> "none"
        }
        val mainInteractive = isMainDisplayOn(context)
        val mainLocked = isMainKeyguardLocked(context)
        val mainFgPkg = if (mainInteractive) {
            runCatching { sh?.topActivity(Display.DEFAULT_DISPLAY)?.substringBefore('/') }.getOrNull()
                ?.takeIf { it.isNotEmpty() }
                ?: runCatching { a11y?.activeForegroundPackage() }.getOrNull().orEmpty()
        } else ""
        val pkgs = JSONArray()
        synchronized(this) { activePackages.forEach { pkgs.put(it) } }
        return JSONObject()
            .put("display_mode", mode)
            .put("virtual_display_id", virtualDisplayId ?: JSONObject.NULL)
            .put("own_focus", shReady && Build.VERSION.SDK_INT >= 34)
            .put("steal_top_focus_disabled", shReady && Build.VERSION.SDK_INT >= 34)
            .put("pip_state", pipMode.id)
            .put("active_packages", pkgs)
            .put("takeover_reason", takeoverReason ?: JSONObject.NULL)
            .put("foreground_allowed", fgAllowed)
            .put("default_display_target", defaultTarget)
            .put("main_screen_interactive", mainInteractive)
            .put("main_screen_locked", mainLocked)
            .put("main_foreground_package", mainFgPkg)
    }

    fun notifyStateChanged() {
        val ctx = latestAppContext ?: return
        val owner = activeOwner ?: return
        Thread({
            val frame = currentStateJson(ctx)
                .put("type", "state")
                .put("device_id", deviceId(ctx))
            postReply(owner, null, frame)
        }, "AkashicPhoneStatePush").start()
    }

    private fun connectOnce(context: Context, server: String, token: Any): Boolean {
        val conn = try {
            Server.open("$server/api/phone/stream", readTimeoutMs = READ_TIMEOUT_MS)
        } catch (_: IOException) {
            return false
        }
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Accept", "text/event-stream")
        conn.setRequestProperty("Origin", server)
        CookieManager.getInstance().getCookie(server)?.let { conn.setRequestProperty("Cookie", it) }
        synchronized(this) {
            if (runToken !== token) {
                conn.disconnect()
                return false
            }
            activeConnection = conn
        }
        var established = false
        var owner: ConnectionOwner? = null
        try {
            val helloBytes = buildHello(context).toString().toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(helloBytes) }
            if (conn.responseCode != 200) {
                reportConnectionError(token, conn, "服务端拒绝手机连接（HTTP ${conn.responseCode}），请确认 Shell 与插件版本匹配")
                return false
            }
            var event = ""
            val data = StringBuilder()
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (runToken === token) {
                    val line = reader.readLine() ?: break
                    when {
                        line.isEmpty() -> {
                            if (data.isNotEmpty()) {
                                if (event == "welcome") {
                                    check(owner == null) { "服务端重复发送 welcome，请升级手机控制插件" }
                                    val welcome = JSONObject(data.toString())
                                    val id = welcome.opt("connection_id")
                                    check(id is String && id.isNotBlank() && id.length <= 128) {
                                        "服务端未提供有效 connection_id，请升级手机控制插件至 0.2.0 或更新版本"
                                    }
                                    check(welcome.optString("device_id") == deviceId(context)) { "服务端 welcome 的设备身份不匹配" }
                                    synchronized(this) {
                                        if (runToken !== token || activeConnection !== conn) return false
                                        owner = ConnectionOwner(server, id)
                                        activeOwner = owner
                                        connectionError = null
                                    }
                                    if (welcome.has("rules")) {
                                        DeviceEventBroker.applyRules(welcome.optInt("rules_version", 1), welcome.getJSONArray("rules"))
                                    }
                                    DeviceEventBroker.flushAsync("connected")
                                    established = true
                                    ShellStatus.notifyChanged()
                                } else {
                                    val current = checkNotNull(owner) { "服务端没有先发送 welcome，请升级手机控制插件" }
                                    handleSseEvent(context, current, event, data.toString())
                                }
                            }
                            event = ""
                            data.setLength(0)
                        }
                        line.startsWith("event:") -> event = line.substring(6).trim()
                        line.startsWith("data:") -> data.append(line.substring(5).trim())
                    }
                }
            }
        } catch (_: IOException) {
        } catch (error: IllegalStateException) {
            reportConnectionError(token, conn, error.message ?: "手机连接协议错误")
            recordError(error.message ?: "手机连接协议错误")
        } catch (error: org.json.JSONException) {
            reportConnectionError(token, conn, "服务端手机连接数据无效，请确认 Shell 与插件版本匹配")
            recordError("phone stream JSON error: ${error.message}")
        } finally {
            synchronized(this) {
                if (activeOwner === owner) {
                    activeOwner = null
                }
                if (activeConnection === conn) activeConnection = null
            }
            conn.disconnect()
            ShellStatus.notifyChanged()
        }
        return established
    }

    // 停止后的旧连接错误不能覆盖新 worker 的状态。
    @Synchronized
    private fun reportConnectionError(token: Any, connection: HttpURLConnection, message: String) {
        if (runToken !== token || activeConnection !== connection) return
        connectionError = message
        ShellStatus.notifyChanged()
    }

    private fun handleSseEvent(context: Context, owner: ConnectionOwner, event: String, rawData: String) {
        if (event == "heartbeat") return
        val json = JSONObject(rawData)
        if (event == "rules" || json.optString("type") == "rules") {
            if (json.has("rules")) {
                DeviceEventBroker.applyRules(json.optInt("rules_version", 1), json.getJSONArray("rules"))
            }
            return
        }
        if (json.optString("type") != "request") return
        val requestId = json.getString("request_id")
        check(requestId.isNotBlank() && requestId.length <= 128) { "服务端请求 ID 无效" }
        val op = json.getString("op")
        val payload = json.getJSONObject("payload")
        if (!markHandled(requestId)) return
        val cookie = CookieManager.getInstance().getCookie(owner.server)
        Thread({ runRpc(context, owner, cookie, requestId, op, payload) }, "AkashicPhoneRpc-$requestId").start()
    }

    // 熄屏时 CPU 随时可能挂起：从收到请求到结果送达全程持 partial wake lock。
    private fun runRpc(context: Context, owner: ConnectionOwner, cookie: String?, requestId: String, op: String, payload: JSONObject) {
        if (activeOwner !== owner) return
        val lock = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "akashic:phone-rpc")
            .apply { setReferenceCounted(false); acquire(RPC_WAKE_LOCK_MS) }
        try {
            // 1. 先回 ack，服务端据此区分"请求没送到"和"执行或回传慢"
            val ack = JSONObject()
                .put("type", "ack")
                .put("device_id", deviceId(context))
                .put("request_id", requestId)
                .put("recent_errors", drainRecentErrors())
            if (!postReply(owner, cookie, ack, attempts = 1) || activeOwner !== owner) return
            // 2. 执行并回传结果，失败重试
            val started = SystemClock.uptimeMillis()
            val reply = executeRpc(context, owner, requestId, op, payload)
            val bytes = reply.toString().toByteArray(Charsets.UTF_8)
            Log.i(TAG, "rpc $requestId $op executed in ${SystemClock.uptimeMillis() - started}ms, reply ${bytes.size / 1024}KB")
            postReply(owner, cookie, reply, attempts = REPLY_ATTEMPTS)
        } finally {
            lock.release()
        }
    }

    // 同一请求只执行一次，避免服务端重发或重复事件导致点击两次。
    private fun markHandled(requestId: String): Boolean = synchronized(handledRequests) {
        if (!handledRequests.add(requestId)) return false
        while (handledRequests.size > 64) handledRequests.remove(handledRequests.first())
        true
    }

    private fun recordError(message: String) {
        Log.w(TAG, message)
        synchronized(recentErrors) {
            recentErrors.addLast(message)
            while (recentErrors.size > 10) recentErrors.removeFirst()
        }
    }

    private fun drainRecentErrors(): JSONArray = synchronized(recentErrors) {
        JSONArray(recentErrors.toList()).also { recentErrors.clear() }
    }

    private fun postReply(owner: ConnectionOwner, cookie: String?, body: JSONObject, attempts: Int = 1): Boolean {
        body.put("connection_id", owner.connectionId)
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val kind = "${body.optString("type")} ${body.optString("request_id")}".trim()
        repeat(attempts) { attempt ->
            val started = SystemClock.uptimeMillis()
            try {
                val conn = Server.open("${owner.server}/api/phone/reply", readTimeoutMs = REPLY_READ_TIMEOUT_MS)
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Origin", owner.server)
                val resolvedCookie = cookie ?: CookieManager.getInstance().getCookie(owner.server)
                resolvedCookie?.let { conn.setRequestProperty("Cookie", it) }
                try {
                    conn.outputStream.use { it.write(bytes) }
                    val code = conn.responseCode
                    val elapsed = SystemClock.uptimeMillis() - started
                    if (code in 200..299) {
                        if (elapsed > 3_000L) recordError("postReply $kind slow: ${bytes.size / 1024}KB in ${elapsed}ms")
                        return true
                    }
                    recordError("postReply $kind HTTP $code after ${elapsed}ms (attempt ${attempt + 1})")
                    if (code in 400..499) return false
                } finally {
                    conn.disconnect()
                }
            } catch (t: Throwable) {
                val elapsed = SystemClock.uptimeMillis() - started
                recordError("postReply $kind ${t.javaClass.simpleName}: ${t.message} after ${elapsed}ms, ${bytes.size / 1024}KB (attempt ${attempt + 1})")
            }
        }
        return false
    }

    private fun executeRpc(context: Context, owner: ConnectionOwner, requestId: String, op: String, payload: JSONObject): JSONObject {
        val devId = deviceId(context)
        val response = JSONObject()
            .put("type", "response")
            .put("device_id", devId)
            .put("request_id", requestId)

        if (!effectLock.tryLock()) {
            return response.put("ok", false).put("error", "PHONE_BUSY: 上一个手机操作仍在执行；本请求没有排队或执行，请稍后重新观察")
        }
        val timing = JSONObject()
        var mark = SystemClock.uptimeMillis()
        fun lap(name: String) {
            val now = SystemClock.uptimeMillis()
            timing.put(name, now - mark)
            mark = now
        }
        try {
            check(activeOwner === owner) { "PHONE_STALE_CONNECTION: 请求所属连接已失效，未开始操作" }
            when (op) {
                "observe" -> {
                    val reqMode = parseDisplayRequest(payload)
                    val (target, dispId) = prepareTargetDisplay(context, reqMode, requireUnlocked = false)
                    lap("awake")
                    if (target == DisplayTarget.BACKGROUND) {
                        backgroundTouchedSinceFinish = true
                        updatePip(if (takeoverReason != null) PipMode.NEEDS_YOU else PipMode.RUNNING, "正在观察屏幕", null)
                    } else {
                        AkashicAccessibilityService.instance?.showForegroundBanner("观察屏幕") { interruptForeground() }
                    }
                    val wantImg = payload.optBoolean("include_screenshot", false)
                    val generation = displayGeneration
                    val captured = buildScreenObject(context, dispId, target, wantImg, payload.optBoolean("auto_screenshot", false), false)
                    val screen = publishScreen(owner, requestId, dispId, generation, captured)
                    lap("screen")
                    response.put("ok", true).put("result", screen).put("state", currentStateJson(context))
                }
                "action" -> {
                    val reqMode = parseDisplayRequest(payload)
                    val actName = payload.optString("action", "").trim().lowercase()
                    val forHandToUser = actName == "hand_to_user"
                    if (reqMode == DisplayRequestMode.FOREGROUND) {
                        check(!foregroundInterrupted) { "PHONE_USER_INTERRUPTED: 用户已在手机端点击停止前台操作，等待本回合结束后恢复" }
                    }
                    val (target, dispId) = prepareTargetDisplay(
                        context,
                        reqMode,
                        requireUnlocked = true,
                        forHandToUser = forHandToUser,
                    )
                    val act = readAction(payload, target)
                    if (target == DisplayTarget.FOREGROUND) {
                        check(!foregroundInterrupted) { "PHONE_USER_INTERRUPTED: 用户已在手机端点击停止前台操作，等待本回合结束后恢复" }
                        check(act != PhoneAction.HAND_TO_USER && act != PhoneAction.RESUME_FROM_USER) {
                            "当前已在主屏前台执行，无需调用 ${act.name.lowercase()}"
                        }
                    } else {
                        backgroundTouchedSinceFinish = true
                        if (act == PhoneAction.RESUME_FROM_USER) {
                            check(takeoverReason != null) { "当前没有用户接管等待，未移动任何任务" }
                        } else if (act != PhoneAction.HAND_TO_USER) {
                            check(takeoverReason == null) {
                                "后台虚拟屏正在等待用户主屏接管 ($takeoverReason)；请先 resume_from_user，或显式传 display=\"foreground\""
                            }
                        }
                    }
                    lap("awake")
                    val a11yForWait = if (dispId >= Display.DEFAULT_DISPLAY) AkashicAccessibilityService.instance else null
                    val generation = displayGeneration
                    val wantImg = payload.optBoolean("include_screenshot", false)
                    fun <T> runWithQuietWatch(block: () -> T): T =
                        if (a11yForWait != null) a11yForWait.withQuietWatch(block) else block()
                    val (result, unchanged) = runWithQuietWatch {
                        val beforeFingerprint = a11yForWait?.screenSignature(dispId)
                        if (target == DisplayTarget.FOREGROUND && act != PhoneAction.WAIT) {
                            lastForegroundAttemptMs = System.currentTimeMillis()
                        }
                        val actionResult = runAction(context, owner, dispId, target, act, payload)
                        val textReadBack = actionResult.text?.let { matchesText(it, dispId) } == true
                        lap("action")
                        var didNotChange = false
                        val waitSpec = when {
                            act == PhoneAction.LAUNCH_APP -> ChangeWaitSpec.LAUNCH
                            act == PhoneAction.WAIT -> {
                                val explicitMs = payload.optInt("duration_ms", 480).toLong().coerceIn(10L, 10_000L)
                                SystemClock.sleep(explicitMs)
                                timing.put("settle_ms", explicitMs)
                                null
                            }
                            textReadBack && !wantImg -> {
                                timing.put("settle_ms", 0L)
                                null
                            }
                            else -> ChangeWaitSpec.DEFAULT
                        }
                        if (waitSpec != null) {
                            if (a11yForWait != null && beforeFingerprint != null) {
                                val waitRes = ChangeWait.awaitStableChange(
                                    before = beforeFingerprint,
                                    spec = waitSpec,
                                    requireNonEmpty = act == PhoneAction.LAUNCH_APP,
                                    nowMs = { SystemClock.uptimeMillis() },
                                    sleepMs = { ms -> SystemClock.sleep(ms) },
                                    quietForMs = { now -> a11yForWait.quietForMs(dispId, now) },
                                    readFingerprint = { a11yForWait.screenSignature(dispId) },
                                )
                                timing.put("settle_ms", waitRes.waitedMs)
                                timing.put("settled", waitRes.settled)
                                didNotChange = !waitRes.changed && act in NO_CHANGE_SCREENSHOT
                            } else {
                                SystemClock.sleep(waitSpec.capMs)
                                timing.put("settle_ms", waitSpec.capMs)
                            }
                        }
                        actionResult to didNotChange
                    }
                    if (target == DisplayTarget.FOREGROUND) {
                        check(!foregroundInterrupted) { "PHONE_USER_INTERRUPTED: 用户已在手机端点击停止前台操作" }
                    }
                    result.text?.let { text ->
                        check(matchesText(text, dispId)) {
                            "PHONE_INPUT_NOT_CONFIRMED: 未能在原输入框读回完整目标值；内容可能已部分改变，请重新观察，不要直接重试"
                        }
                    }
                    // 微信屏蔽无障碍树，不必每步白等 1.5 秒；其他应用空树最多等 1.5 秒。
                    val isWeChat = runCatching { ShellHelperHub.shell?.topActivity(dispId) }.getOrNull()?.startsWith("com.tencent.mm/") == true
                    val emptyWaitMs = if (isWeChat) 250L else 1_500L
                    val emptyDeadline = SystemClock.uptimeMillis() + emptyWaitMs
                    while (act != PhoneAction.HAND_TO_USER && a11yForWait?.screenSignature(dispId)?.nodeCount == 0 &&
                        SystemClock.uptimeMillis() < emptyDeadline) {
                        SystemClock.sleep(150L)
                    }
                    // 截图只在需要时附上：显式要求、树为空或过稀、动作后界面没有变化。
                    val captured = buildScreenObject(context, dispId, target, wantImg, payload.optBoolean("auto_screenshot", false), unchanged)
                    val screen = publishScreen(owner, requestId, dispId, generation, captured)
                    lap("screen")
                    response.put("ok", true).put(
                        "result",
                        JSONObject().put("message", result.message).put("screen", screen),
                    ).put("state", currentStateJson(context))
                }
                "apps" -> response.put("ok", true).put("result", JSONObject().put("apps", launcherApps(context)))
                "shell" -> {
                    val cmd = payload.optString("command").trim()
                    require(cmd.isNotEmpty()) { "command 不能为空" }
                    val timeoutMs = payload.optInt("timeout_ms", 15_000).coerceIn(1_000, 60_000)
                    val maxBytes = payload.optInt("max_bytes", 131_072).coerceIn(1024, 256 * 1024)
                    val helper = ensureHelper(context)
                    val raw = helper.execShell(cmd, timeoutMs, maxBytes)
                    response.put("ok", true).put("result", JSONObject(raw)).put("state", currentStateJson(context))
                }
                "file_read" -> {
                    val path = payload.optString("path").trim()
                    require(path.isNotEmpty()) { "path 不能为空" }
                    val offset = payload.optLong("offset", 0L).coerceAtLeast(0L)
                    val maxBytes = payload.optInt("max_bytes", 262_144).coerceIn(1024, 512 * 1024)
                    val helper = ensureHelper(context)
                    val raw = helper.readFile(path, offset, maxBytes)
                    response.put("ok", true).put("result", JSONObject(raw))
                }
                "file_write" -> {
                    val path = payload.optString("path").trim()
                    val b64 = payload.optString("base64")
                    val append = payload.optBoolean("append", false)
                    require(path.isNotEmpty()) { "path 不能为空" }
                    val helper = ensureHelper(context)
                    val raw = helper.writeFile(path, b64, append)
                    response.put("ok", true).put("result", JSONObject(raw))
                }
                "finish" -> {
                    AkashicAccessibilityService.instance?.hideForegroundBanner()
                    foregroundInterrupted = false
                    fgRefRegistry.forgetNodes()
                    publishedRefs.entries.removeIf { it.value == Display.DEFAULT_DISPLAY }
                    val shouldReleaseBg = virtualDisplayId != null && backgroundTouchedSinceFinish && takeoverReason == null
                    val finalPreview = if (shouldReleaseBg) releaseVirtualDisplay() else null
                    if (shouldReleaseBg) {
                        updatePip(PipMode.DONE, "已完成", finalPreview)
                        Handler(Looper.getMainLooper()).postDelayed({
                            if (pipMode == PipMode.DONE) updatePip(PipMode.HIDDEN, "后台待命", null)
                        }, 2_200L)
                    }
                    val finishMsg = if (shouldReleaseBg) {
                        "已结束整块后台显示器控制；不支持按包保留或关闭，不保证最近任务、进程或音频已停止"
                    } else {
                        "已结束前台操控并隐藏提示条（未改动主屏现有应用与挂起的后台会话）"
                    }
                    response.put("ok", true).put(
                        "result",
                        JSONObject()
                            .put("kept", JSONArray())
                            .put("closed", JSONArray())
                            .put("message", finishMsg),
                    ).put("state", currentStateJson(context))
                }
                else -> error("未知端侧操作: $op")
            }
        } catch (t: Throwable) {
            response.put("ok", false).put("error", t.message ?: t.javaClass.simpleName)
        } finally {
            effectLock.unlock()
        }
        val screen = response.optJSONObject("result")?.let { it.optJSONObject("screen") ?: it }
        screen?.optJSONArray("nodes")?.let { timing.put("nodes", it.length()) }
        screen?.optString("screenshot_b64")?.takeIf { it.isNotEmpty() }?.let { timing.put("png_kb", it.length * 3 / 4 / 1024) }
        return response.put("timing", timing)
    }

    private data class TextChange(val target: AccessibilityNodeInfo, val value: String)
    private data class ActionResult(val message: String, val text: TextChange?)

    private fun advanceWatermark(dispId: Int) {
        if (dispId == Display.DEFAULT_DISPLAY) {
            fgRequiredScreenshotUptimeMs = SystemClock.uptimeMillis()
        } else {
            advanceFrameWatermark()
        }
    }

    private fun updateActionIndicator(target: DisplayTarget, label: String) {
        if (target == DisplayTarget.FOREGROUND) {
            AkashicAccessibilityService.instance?.showForegroundBanner(label) { interruptForeground() }
        } else {
            updatePip(PipMode.RUNNING, label, null)
        }
    }

    /** 执行动作，只把实时读回一致的输入标记为已确认；前台副作用提交前二次校验亮屏、解锁、开关与急停状态。 */
    private fun runAction(
        context: Context,
        owner: ConnectionOwner,
        dispId: Int,
        target: DisplayTarget,
        action: PhoneAction,
        payload: JSONObject,
    ): ActionResult {
        val sh = ShellHelperHub.shell?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) }
        val a11y = AkashicAccessibilityService.instance
        val isForeground = target == DisplayTarget.FOREGROUND && dispId == Display.DEFAULT_DISPLAY
        val backgroundDisplay = sh != null && isTrustedVirtualDisplay && dispId > Display.DEFAULT_DISPLAY
        check(isForeground || backgroundDisplay || action == PhoneAction.HAND_TO_USER) { "后台显示器已失效，未接管主屏" }
        var textChange: TextChange? = null
        val message = when (action) {
            PhoneAction.LAUNCH_APP -> {
                val pkg = payload.getString("package_name")
                if (isForeground) assertForegroundSideEffectAllowed(context, owner)
                advanceWatermark(dispId)
                if (isForeground) {
                    val startedByHelper = sh?.let { helper ->
                        val code = helper.startApp(Display.DEFAULT_DISPLAY, pkg)
                        if (code == 2) error("手机上未找到可启动的应用: $pkg")
                        code == 0
                    } ?: false
                    if (!startedByHelper) {
                        val intent = context.packageManager.getLaunchIntentForPackage(pkg)
                            ?: error("手机上未找到可启动的应用: $pkg")
                        val started = a11y?.startForegroundIntent(intent) == true
                        check(started) { "前台启动 $pkg 失败，请确认无障碍服务正常且屏幕已解锁" }
                    }
                    updateActionIndicator(target, "打开 $pkg")
                    "已在前台主屏启动应用 $pkg"
                } else {
                    val helper = checkNotNull(sh) { "后台助手未连接" }
                    val code = helper.startApp(dispId, pkg)
                    if (code == 2) error("手机上未找到可启动的应用: $pkg")
                    if (code == 4) error("PHONE_APP_IN_USE: $pkg 正显示在手机主屏（用户可能在用）或被其他显示器占用，后台不抢；请稍后重试，或显式传 display=\"foreground\" 操控前台")
                    check(code == 0 || code == 5) { "后台虚拟屏启动 $pkg 失败 (code=$code)" }
                    synchronized(this) { activePackages.add(pkg) }
                    updateActionIndicator(target, "后台运行 $pkg")
                    if (code == 5) "已把主屏后台的 $pkg 借到后台显示器 (#$dispId) 继续使用；收尾时归还主屏"
                    else "已向后台显示器 (#$dispId) 提交启动应用 $pkg 的请求"
                }
            }
            PhoneAction.TAP -> {
                val element = targetElement(dispId, payload, TargetUse.TAP)
                val x: Int
                val y: Int
                if (element != null) {
                    val bounds = Rect()
                    element.node.getBoundsInScreen(bounds)
                    x = bounds.centerX()
                    y = bounds.centerY()
                } else {
                    x = payload.getInt("x")
                    y = payload.getInt("y")
                }
                if (isForeground) assertForegroundSideEffectAllowed(context, owner)
                advanceWatermark(dispId)
                val ok = if (isForeground) {
                    (sh != null && sh.injectTap(Display.DEFAULT_DISPLAY, x, y)) ||
                        (a11y != null && a11y.performTap(Display.DEFAULT_DISPLAY, x.toFloat(), y.toFloat()))
                } else {
                    sh != null && sh.injectTap(dispId, x, y)
                }
                check(ok) { if (isForeground) "前台点击未被接受，请重新观察屏幕" else "后台点击未被接受，请重新观察屏幕" }
                updateActionIndicator(target, element?.let { "点击 ${it.name.take(12)}" } ?: "点击 ($x, $y)")
                element?.let { "已点击 @${it.ref} ${it.role} \"${it.name}\"" }
                    ?: if (isForeground) "已在前台主屏点击 ($x, $y)" else "已在后台显示器点击 ($x, $y)"
            }
            PhoneAction.TYPE_TEXT, PhoneAction.CLEAR_TEXT -> {
                val text = if (action == PhoneAction.CLEAR_TEXT) "" else payload.getString("text")
                val element = targetElement(dispId, payload, TargetUse.EDIT)
                    ?: freshTree(dispId).elements.values.firstOrNull { it.editable && it.node.isFocused && isLive(it, dispId) }
                    ?: error("当前没有聚焦输入框，请用 @编号或输入框文字指定目标")
                val node = element.node
                check(node.isEditable) { "@${element.ref} ${element.role} \"${element.name}\" 不是输入框，请指定输入框本身" }
                if (isForeground) assertForegroundSideEffectAllowed(context, owner)
                check(a11y != null && run { advanceWatermark(dispId); a11y.setNodeText(node, text) }) {
                    "输入框拒绝 ACTION_SET_TEXT；未覆盖用户剪贴板，请使用应用支持的输入方式"
                }
                textChange = TextChange(node, text)
                updateActionIndicator(target, "输入文本")
                if (action == PhoneAction.CLEAR_TEXT) "已清空输入框" else "已输入文本 (${text.length} 字)"
            }
            PhoneAction.SCROLL -> {
                val dir = payload.optString("direction", "down")
                targetElement(dispId, payload, TargetUse.SCROLL)?.let { element ->
                    if (isForeground) assertForegroundSideEffectAllowed(context, owner)
                    return ActionResult(scrollElement(dispId, target, element, dir), null)
                }
                val geometry = displayGeometry(context, dispId)
                val cx = geometry.width / 2
                val h = geometry.height
                val (x1, y1, x2, y2) = when (dir) {
                    "down" -> listOf(cx, (h * 0.75f).toInt(), cx, (h * 0.25f).toInt())
                    "up" -> listOf(cx, (h * 0.25f).toInt(), cx, (h * 0.75f).toInt())
                    "left" -> listOf((geometry.width * 0.8f).toInt(), h / 2, (geometry.width * 0.2f).toInt(), h / 2)
                    else -> listOf((geometry.width * 0.2f).toInt(), h / 2, (geometry.width * 0.8f).toInt(), h / 2)
                }
                if (isForeground) assertForegroundSideEffectAllowed(context, owner)
                advanceWatermark(dispId)
                val ok = if (isForeground) {
                    (sh != null && sh.injectSwipe(Display.DEFAULT_DISPLAY, x1, y1, x2, y2, 320)) ||
                        (a11y != null && a11y.performSwipe(Display.DEFAULT_DISPLAY, x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), 320L))
                } else {
                    sh != null && sh.injectSwipe(dispId, x1, y1, x2, y2, 320)
                }
                check(ok) { if (isForeground) "前台滚动未被接受" else "后台滚动未被接受" }
                updateActionIndicator(target, "滚动 ($dir)")
                "已执行滚动 ($dir)"
            }
            PhoneAction.SWIPE -> {
                val x1 = payload.getInt("x")
                val y1 = payload.getInt("y")
                val x2 = payload.getInt("end_x")
                val y2 = payload.getInt("end_y")
                val dur = payload.optInt("duration_ms", 300)
                if (isForeground) assertForegroundSideEffectAllowed(context, owner)
                advanceWatermark(dispId)
                val ok = if (isForeground) {
                    (sh != null && sh.injectSwipe(Display.DEFAULT_DISPLAY, x1, y1, x2, y2, dur)) ||
                        (a11y != null && a11y.performSwipe(Display.DEFAULT_DISPLAY, x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), dur.toLong()))
                } else {
                    sh != null && sh.injectSwipe(dispId, x1, y1, x2, y2, dur)
                }
                check(ok) { if (isForeground) "前台滑动未被接受" else "后台滑动未被接受" }
                updateActionIndicator(target, "滑动")
                "已滑动 ($x1,$y1)->($x2,$y2)"
            }
            PhoneAction.BACK -> {
                if (isForeground) assertForegroundSideEffectAllowed(context, owner)
                advanceWatermark(dispId)
                val ok = if (isForeground) {
                    (sh != null && sh.injectKey(Display.DEFAULT_DISPLAY, KeyEvent.KEYCODE_BACK)) ||
                        (a11y != null && a11y.performSystemKey("BACK"))
                } else {
                    sh != null && sh.injectKey(dispId, KeyEvent.KEYCODE_BACK)
                }
                check(ok) { if (isForeground) "前台返回键未被接受" else "后台返回键未被接受" }
                updateActionIndicator(target, "返回")
                "已执行返回键"
            }
            PhoneAction.PRESS_KEY -> {
                val key = payload.getString("key_code").trim()
                val upper = key.uppercase()
                if (isForeground) assertForegroundSideEffectAllowed(context, owner)
                advanceWatermark(dispId)
                if (isForeground && upper in FOREGROUND_SYSTEM_KEYS) {
                    val ok = a11y != null && a11y.performSystemKey(upper)
                    check(ok) { "前台系统按键 $upper 未被接受" }
                    updateActionIndicator(target, "按键 $upper")
                    "已在前台主屏执行系统按键 $upper"
                } else {
                    val code = appKeyCode(key, allowForegroundSystem = isForeground)
                    val ok = if (isForeground) {
                        (sh != null && sh.injectKey(Display.DEFAULT_DISPLAY, code)) ||
                            (code == KeyEvent.KEYCODE_ENTER && a11y != null && a11y.performImeEnter(Display.DEFAULT_DISPLAY)) ||
                            (code == KeyEvent.KEYCODE_BACK && a11y != null && a11y.performSystemKey("BACK"))
                    } else {
                        sh != null && sh.injectKey(dispId, code)
                    }
                    check(ok) {
                        if (isForeground && sh == null) "当前为纯无障碍前台模式，不支持底层按键 $key（可配对 UID 2000 助手或改用 type_text/HOME/BACK/RECENTS）"
                        else "按键 $key 未被接受"
                    }
                    updateActionIndicator(target, "按键 $key")
                    if (isForeground) "已向前台主屏发送按键 $key" else "已向后台应用发送按键 $key"
                }
            }
            PhoneAction.OPEN_LINK -> {
                val uri = payload.optString("uri")
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (!payload.isNull("package_name")) payload.optString("package_name").takeIf { it.isNotEmpty() }?.let { intent.setPackage(it) }
                if (isForeground) {
                    assertForegroundSideEffectAllowed(context, owner)
                    advanceWatermark(dispId)
                    val ok = (sh != null && sh.startIntent(Display.DEFAULT_DISPLAY, intent) == 0) ||
                        (a11y != null && a11y.startForegroundIntent(intent))
                    check(ok) { "前台无法打开链接 $uri" }
                    updateActionIndicator(target, "打开链接")
                    "已在前台主屏打开链接 $uri"
                } else {
                    checkIntentStarted(sh, dispId, intent)
                    "已向后台显示器提交打开链接请求 $uri"
                }
            }
            PhoneAction.SHARE_TEXT -> {
                val pkg = payload.optString("package_name")
                val text = payload.optString("text")
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                    if (pkg.isNotEmpty()) setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (isForeground) {
                    assertForegroundSideEffectAllowed(context, owner)
                    advanceWatermark(dispId)
                    val ok = (sh != null && sh.startIntent(Display.DEFAULT_DISPLAY, intent) == 0) ||
                        (a11y != null && a11y.startForegroundIntent(intent))
                    check(ok) { "前台无法打开分享界面 $pkg" }
                    updateActionIndicator(target, "分享文本")
                    "已在前台主屏打开分享界面 $pkg"
                } else {
                    checkIntentStarted(sh, dispId, intent)
                    "已向后台显示器提交分享界面请求 $pkg"
                }
            }
            PhoneAction.HAND_TO_USER -> {
                val reason = payload.optString("reason", "需要您在手机主屏幕确认操作")
                takeoverReason = reason
                updatePip(PipMode.NEEDS_YOU, "点此接管操作", null)
                Notifications.showTakeover(context, reason)
                "已挂起后台操作并通知用户点击右下角橙色呼吸小窗或通知接管 ($reason)"
            }
            PhoneAction.RESUME_FROM_USER -> {
                val generation = displayGeneration
                val id = synchronized(this) { handedTaskId }
                if (id != null) {
                    try {
                        val helper = taskTransferHelper()
                        advanceFrameWatermark()
                        check(helper.moveTaskById(id, Display.DEFAULT_DISPLAY, dispId)) {
                            "任务恢复结果未确认，可能已生效；任务身份和接管状态已保留，请先核实"
                        }
                    } catch (error: RemoteException) {
                        throw IllegalStateException("任务恢复结果未知，可能已生效；任务身份和接管状态已保留，请先核实", error)
                    }
                }
                synchronized(this) {
                    check(isCurrentTakeover(dispId, generation)) { "恢复期间显示器已变化，结果未知" }
                    handedTaskId = null
                    takeoverReason = null
                    updatePip(PipMode.RUNNING, "后台恢复请求已接受", null)
                }
                if (id == null) "已解除接管等待；尚未移交任务，未从主屏移动任何应用"
                else "已接受任务 $id 返回后台显示器 (#$dispId) 的请求，请核对返回画面"
            }
            PhoneAction.WAIT -> {
                SystemClock.sleep(payload.optLong("duration_ms", 1000L))
                "已完成等待"
            }
        }
        return ActionResult(message, textChange)
    }

    /** 只把原后台节点的实时全文当作输入确认，hint 标志明确表示空输入。 */
    private fun matchesText(change: TextChange, displayId: Int): Boolean {
        val target = change.target
        if (!target.refresh() || !target.isVisibleToUser || target.window?.displayId != displayId) return false
        val shown = if (target.isShowingHintText) "" else target.text?.toString().orEmpty()
        // 部分应用的输入框会在读回文字前加上标签（如小红书 "搜索, 咖啡拉花"），结尾一致即视为写入成功。
        return shown == change.value || (change.value.isNotEmpty() && shown.endsWith(change.value))
    }

    /** 只发布本次 RPC 的最终树；编号由 RefRegistry 跨快照保持，按 displayId 隔离防跨屏串台。 */
    @Synchronized
    private fun publishScreen(owner: ConnectionOwner, requestId: String, displayId: Int,
                              generation: Any, captured: CapturedScreen): JSONObject {
        if (displayId == Display.DEFAULT_DISPLAY) {
            check(activeOwner === owner) { "PHONE_SNAPSHOT_STALE: 捕获期间连接已变化，请重新观察" }
        } else {
            check(activeOwner === owner && displayId == (virtualDisplayId ?: Display.INVALID_DISPLAY) && generation === displayGeneration) {
                "PHONE_SNAPSHOT_STALE: 捕获期间连接或后台显示器已变化，请重新观察"
            }
        }
        captured.json.put("snapshot_ref", requestId)
        for (ref in captured.elements.keys) {
            publishedRefs[ref] = displayId
        }
        return captured.json
    }

    /** 桌面可启动应用的名称与包名，名称随手机语言，供 Agent 按名字打开应用。 */
    private fun launcherApps(context: Context): JSONArray {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val labels = LinkedHashMap<String, String>()
        @Suppress("DEPRECATION")
        for (info in pm.queryIntentActivities(intent, 0)) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (pkg == context.packageName || pkg in labels) continue
            labels[pkg] = info.loadLabel(pm).toString().trim().ifEmpty { pkg }
        }
        return JSONArray().apply {
            labels.entries.sortedBy { it.value }.forEach { put(JSONObject().put("label", it.value).put("package", it.key)) }
        }
    }

    private fun freshTree(displayId: Int): ScreenTree {
        val a11y = checkNotNull(AkashicAccessibilityService.instance) { "无障碍服务未连接，无法读取界面" }
        return a11y.dumpScreen(displayId, refRegistryFor(displayId)).tree
    }

    /** 节点必须仍可见、属于本次目标显示器且仍是同一个控件，禁止跨屏误操作。 */
    private fun isLive(element: ScreenElement, displayId: Int): Boolean {
        val node = element.node
        return displayId >= Display.DEFAULT_DISPLAY && node.refresh() && node.isVisibleToUser &&
            node.window?.displayId == displayId && ScreenModel.ownKey(node) == element.ownKey
    }

    // 1. @编号必须是已发布过且属于当前屏幕的 2. 动作前重读界面，同一编号意味着同一节点且名称等指纹未变 3. 语义定位要求唯一。
    private fun targetElement(displayId: Int, payload: JSONObject, use: TargetUse): ScreenElement? {
        val selector = readSelector(payload)
        val ref = if (payload.has("node_id") && !payload.isNull("node_id")) payload.getInt("node_id") else null
        if (selector == null && ref == null) return null
        if (ref != null) {
            val ownerDisplay = publishedRefs[ref]
            check(ownerDisplay != null) {
                "PHONE_NODE_STALE: @$ref 不是当前 Shell 发布过的编号（可能已重启），请重新观察"
            }
            check(ownerDisplay == displayId) {
                "PHONE_NODE_WRONG_DISPLAY: @$ref 属于另一块屏幕 (#$ownerDisplay)，当前操作的是 #$displayId，请先观察当前屏幕再选元素"
            }
            val element = freshTree(displayId).elements[ref]?.takeIf { isLive(it, displayId) }
            return checkNotNull(element) { "PHONE_NODE_STALE: @$ref 已不在当前界面或内容已变化，请按最新快照重新选择" }
        }
        val all = ScreenModel.matches(freshTree(displayId), checkNotNull(selector)).filter { isLive(it, displayId) }
        val fitting = when (use) {
            TargetUse.TAP -> all.filter { it.clickable }
            TargetUse.EDIT -> all.filter { it.editable }
            TargetUse.SCROLL -> all.filter { it.scrollable }
        }.ifEmpty { all }
        val described = selector.text?.let { "\"$it\"" } ?: "id=${selector.resourceId}"
        check(fitting.isNotEmpty()) { "PHONE_TARGET_NOT_FOUND: 当前界面没有 $described，请看最新快照或先滚动" }
        check(fitting.size == 1) {
            "PHONE_TARGET_AMBIGUOUS: $described 匹配到 ${fitting.size} 个元素：" +
                fitting.take(6).joinToString("；") { "@${it.ref} ${it.role} \"${it.name}\"" } + "，请改用 @编号"
        }
        return fitting.single()
    }

    private fun readSelector(payload: JSONObject): ScreenSelector? {
        val raw = payload.optJSONObject("selector") ?: return null
        fun field(name: String): String? = raw.optString(name).trim().takeIf { raw.has(name) && !raw.isNull(name) && it.isNotEmpty() }
        return ScreenSelector(field("text"), raw.optBoolean("exact", false), field("resource_id"), field("role"))
    }

    private fun scrollElement(displayId: Int, target: DisplayTarget, element: ScreenElement, dir: String): String {
        val a11y = AkashicAccessibilityService.instance
        advanceWatermark(displayId)
        if (a11y != null && a11y.scrollNode(element.node, dir)) {
            updateActionIndicator(target, "滚动 ($dir)")
            return "已滚动 @${element.ref} ${element.role} ($dir)"
        }
        // 控件不支持无障碍滚动时，在它自己的范围内滑动，不扫过整屏。
        val r = Rect()
        element.node.getBoundsInScreen(r)
        val (x1, y1, x2, y2) = when (dir) {
            "down" -> listOf(r.centerX(), r.top + r.height() * 3 / 4, r.centerX(), r.top + r.height() / 4)
            "up" -> listOf(r.centerX(), r.top + r.height() / 4, r.centerX(), r.top + r.height() * 3 / 4)
            "left" -> listOf(r.left + r.width() * 4 / 5, r.centerY(), r.left + r.width() / 5, r.centerY())
            else -> listOf(r.left + r.width() / 5, r.centerY(), r.left + r.width() * 4 / 5, r.centerY())
        }
        val sh = ShellHelperHub.shell?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) }
        val ok = if (displayId == Display.DEFAULT_DISPLAY) {
            (sh != null && sh.injectSwipe(Display.DEFAULT_DISPLAY, x1, y1, x2, y2, 320)) ||
                (a11y != null && a11y.performSwipe(Display.DEFAULT_DISPLAY, x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), 320L))
        } else {
            sh != null && sh.injectSwipe(displayId, x1, y1, x2, y2, 320)
        }
        check(ok) { "滚动未被接受" }
        updateActionIndicator(target, "滑动 ($dir)")
        return "已在 @${element.ref} 范围内滑动 ($dir)"
    }

    private fun checkIntentStarted(shell: IAkashicShell?, displayId: Int, intent: Intent) {
        val target = checkNotNull(shell) { "后台助手未连接" }
        advanceFrameWatermark()
        val code = target.startIntent(displayId, intent)
        check(code != 4) { "PHONE_APP_IN_USE: 目标应用正显示在手机主屏（用户可能在用）或被其他显示器占用，后台不抢；请稍后重试，或显式传 display=\"foreground\" 操控前台" }
        check(code == 0 || code == 5) { "后台目标无法启动 (code=$code)" }
    }

    private fun appKeyCode(key: String, allowForegroundSystem: Boolean = false): Int {
        val upper = key.trim().uppercase()
        if (allowForegroundSystem && upper in FOREGROUND_SYSTEM_KEYS) {
            return when (upper) {
                "BACK" -> KeyEvent.KEYCODE_BACK
                "HOME" -> KeyEvent.KEYCODE_HOME
                "RECENTS" -> KeyEvent.KEYCODE_APP_SWITCH
                else -> KeyEvent.KEYCODE_UNKNOWN
            }
        }
        val code = when (upper) {
            "BACK" -> KeyEvent.KEYCODE_BACK
            "ENTER" -> KeyEvent.KEYCODE_ENTER
            else -> key.toIntOrNull() ?: error("未知应用按键 $key")
        }
        val allowed = code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ||
            code in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER ||
            code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z ||
            code in KeyEvent.KEYCODE_COMMA..KeyEvent.KEYCODE_PERIOD ||
            code == KeyEvent.KEYCODE_TAB || code == KeyEvent.KEYCODE_SPACE ||
            code in KeyEvent.KEYCODE_ENTER..KeyEvent.KEYCODE_SLASH ||
            code in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 ||
            code in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_RIGHT_PAREN ||
            code in setOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_AT, KeyEvent.KEYCODE_PLUS,
                KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_ESCAPE,
                KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END, KeyEvent.KEYCODE_INSERT)
        check(allowed) {
            if (allowForegroundSystem) "前台支持应用按键以及 BACK、HOME、RECENTS、NOTIFICATIONS、QUICK_SETTINGS；电源和音量键由用户操作"
            else "后台仅支持应用文字和导航键；HOME、最近任务、音量及电源等系统控制由用户操作（或在显式前台模式使用）"
        }
        return code
    }

    private fun ensureHelper(context: Context): IAkashicShell {
        ShellHelperHub.shell?.takeIf { it.asBinder().isBinderAlive }?.let { return it }
        runCatching { ShellHelperHub.launchHelperOverAdb(context) }
        return ShellHelperHub.shell?.takeIf { it.asBinder().isBinderAlive }
            ?: error("PHONE_HELPER_OFFLINE: UID 2000 助手未在线，请先在 Akashic Shell 设置中完成无线调试配对")
    }

    /** 在创建显示器或输入之前校验动作参数，缺值不能静默变成别的动作。 */
    private fun readAction(payload: JSONObject, target: DisplayTarget): PhoneAction {
        val raw = payload.getString("action")
        val action = PhoneAction.entries.firstOrNull { it.name.lowercase() == raw }
            ?: error("未知手机动作: $raw")
        fun string(name: String) { require(payload.opt(name) is String) { "$name 必须是字符串" } }
        fun integer(name: String, range: IntRange) {
            val value = payload.opt(name)
            require(value is Int && value in range) { "$name 必须是范围 $range 内的整数" }
        }
        if (payload.has("node_id") && !payload.isNull("node_id")) integer("node_id", 1..Int.MAX_VALUE)
        if (payload.has("selector") && !payload.isNull("selector")) {
            val selector = payload.optJSONObject("selector")
            require(selector != null && readSelector(payload)?.let { it.text != null || it.resourceId != null } == true) {
                "selector 必须包含非空 text 或 resource_id"
            }
        }
        val targeted = (payload.has("node_id") && !payload.isNull("node_id")) || (payload.has("selector") && !payload.isNull("selector"))
        if (payload.has("package_name") && !payload.isNull("package_name")) string("package_name")
        when (action) {
            PhoneAction.LAUNCH_APP -> { string("package_name"); require(payload.getString("package_name").isNotBlank()) { "package_name 不能为空" } }
            PhoneAction.TAP -> if (!targeted) { integer("x", 0..Int.MAX_VALUE); integer("y", 0..Int.MAX_VALUE) }
            PhoneAction.TYPE_TEXT -> { string("text"); require(payload.getString("text").isNotEmpty()) { "text 不能为空，请用 clear_text 清空" } }
            PhoneAction.SHARE_TEXT -> { string("text"); string("package_name"); require(payload.getString("package_name").isNotBlank() && payload.getString("text").isNotEmpty()) { "分享必须指定应用与非空文本" } }
            PhoneAction.SWIPE -> {
                listOf("x", "y", "end_x", "end_y").forEach { integer(it, 0..Int.MAX_VALUE) }
                if (payload.has("duration_ms")) integer("duration_ms", 10..10_000)
            }
            PhoneAction.SCROLL -> {
                string("direction")
                require(payload.getString("direction") in setOf("up", "down", "left", "right")) { "未知滚动方向" }
            }
            PhoneAction.PRESS_KEY -> { string("key_code"); appKeyCode(payload.getString("key_code"), allowForegroundSystem = target == DisplayTarget.FOREGROUND) }
            PhoneAction.OPEN_LINK -> { string("uri"); require(payload.getString("uri").isNotBlank()) { "uri 不能为空" } }
            PhoneAction.HAND_TO_USER -> { string("reason"); require(payload.getString("reason").isNotBlank()) { "移交原因不能为空" } }
            PhoneAction.WAIT -> if (payload.has("duration_ms")) integer("duration_ms", 10..10_000)
            else -> Unit
        }
        return action
    }

    /** raw 和编码缓存只属于当前 reader，释放或换代时一起失效。 */
    private fun setFrameReader(reader: ImageReader?) = synchronized(frameLock) {
        imageReader = reader
        frameTimestampNanos = 0L
        frameGeometry = null
        requiredFrameNanos = 0L
        requiredScreenshotUptimeMs = if (reader != null) SystemClock.uptimeMillis() else 0L
        frameBitmap?.recycle()
        frameBitmap = null
        frameSize = 0 to 0
        frameSeq = 0L
        encodedSeq = -1L
        encodedPng = null
        latestPreviewPng = null
        (frameLock as Object).notifyAll()
    }

    // 动作提交前推进水位：此后只接受新生产的帧，避免把动作前的画面当成结果。
    private fun advanceFrameWatermark() = synchronized(frameLock) {
        checkNotNull(imageReader) { "PHONE_FRAME_OWNER_LOST: 截图 reader 已释放" }
        requiredFrameNanos = System.nanoTime()
        requiredScreenshotUptimeMs = SystemClock.uptimeMillis()
    }

    private fun copyFrame(reader: ImageReader, image: Image, width: Int, height: Int): Boolean = synchronized(frameLock) {
        if (imageReader !== reader) return false
        val timestamp = image.timestamp
        // 晚消费的旧队列帧不是新生产帧，不能因复制发生在动作之后而放行。
        if (timestamp <= requiredFrameNanos) return false
        val plane = image.planes[0]
        val strideWidth = plane.rowStride / plane.pixelStride
        val buf = frameBitmap?.takeIf { it.width == strideWidth && it.height == height }
            ?: Bitmap.createBitmap(strideWidth, height, Bitmap.Config.ARGB_8888).also {
                frameBitmap?.recycle()
                frameBitmap = it
            }
        buf.copyPixelsFromBuffer(plane.buffer.rewind())
        frameSize = width to height
        frameSeq++
        frameTimestampNanos = timestamp
        (frameLock as Object).notifyAll()
        true
    }

    // 按需把最新一帧编码成整屏 PNG；同一帧只编码一次。
    private fun encodeFullPng(reader: ImageReader): ByteArray? {
        synchronized(frameLock) {
            if (imageReader !== reader) return null
            if (frameTimestampNanos <= requiredFrameNanos) return null
            val src = frameBitmap ?: return null
            if (encodedSeq == frameSeq) return encodedPng
            val (w, h) = frameSize
            val full = Bitmap.createBitmap(src, 0, 0, w, h)
            val out = ByteArrayOutputStream()
            try {
                check(full.compress(Bitmap.CompressFormat.PNG, 90, out)) { "后台整屏 PNG 编码失败" }
                encodedSeq = frameSeq
                encodedPng = out.toByteArray()
                return encodedPng
            } finally {
                if (full !== src) full.recycle()
            }
        }
    }

    private fun encodePreview(reader: ImageReader): Pair<Long, ByteArray>? {
        var seq: Long
        val scaled = synchronized(frameLock) {
            if (imageReader !== reader) return null
            val src = frameBitmap ?: return null
            seq = frameSeq
            val (w, h) = frameSize
            val scale = 360f / w
            Bitmap.createBitmap(src, 0, 0, w, h, Matrix().apply { setScale(scale, scale) }, true)
        }
        val out = ByteArrayOutputStream()
        try {
            check(scaled.compress(Bitmap.CompressFormat.PNG, 85, out)) { "后台预览 PNG 编码失败" }
            return seq to out.toByteArray()
        } finally {
            scaled.recycle()
        }
    }

    /** 缩放和 PNG 编码可在锁外完成，发布前必须再次核对 reader 和帧。 */
    private fun publishPreview(reader: ImageReader, preview: Pair<Long, ByteArray>) = synchronized(frameLock) {
        if (imageReader !== reader || frameSeq != preview.first) return
        latestPreviewPng = preview.second
        if (pipMode != PipMode.HIDDEN) pipListener?.invoke(pipMode, pipLabel, preview.second)
    }

    private fun waitForFramePng(reader: ImageReader, deadlineUptimeMs: Long): ByteArray? {
        synchronized(frameLock) {
            var remaining = deadlineUptimeMs - SystemClock.uptimeMillis()
            while (remaining > 0) {
                check(imageReader === reader) { "PHONE_FRAME_OWNER_LOST: 截图 reader 已释放" }
                encodeFullPng(reader)?.let { return it }
                (frameLock as Object).wait(remaining)
                remaining = deadlineUptimeMs - SystemClock.uptimeMillis()
            }
            check(imageReader === reader) { "PHONE_FRAME_OWNER_LOST: 截图 reader 已释放" }
            return encodeFullPng(reader)
        }
    }

    private fun acceptAccessibilityScreenshot(reader: ImageReader, screenshot: CapturedScreenshot): ByteArray? = synchronized(frameLock) {
        check(imageReader === reader) { "PHONE_FRAME_OWNER_LOST: 无障碍截图期间 reader 已释放或替换" }
        check(screenshot.uptimeMs > 0 && screenshot.uptimeMs <= SystemClock.uptimeMillis()) {
            "PHONE_SCREENSHOT_CLOCK: 无障碍截图不是有效 uptimeMillis 时间戳"
        }
        if (screenshot.uptimeMs > requiredScreenshotUptimeMs) return screenshot.png
        recordError("PHONE_SCREENSHOT_STALE: capture=${screenshot.uptimeMs} required=$requiredScreenshotUptimeMs")
        null
    }

    /** 逻辑尺寸和方向属于 owned Display，不能借用 Shell Activity 所在屏幕的 metrics。 */
    private fun ownedGeometry(context: Context, displayId: Int): DisplayGeometry {
        check(displayId > Display.DEFAULT_DISPLAY && displayId == virtualDisplayId && isTrustedVirtualDisplay) {
            "PHONE_DISPLAY_OWNER_LOST: 后台显示器身份已变化"
        }
        val display = checkNotNull(context.getSystemService(DisplayManager::class.java).getDisplay(displayId)) {
            "PHONE_DISPLAY_GONE: 后台显示器已消失，请结束后重新创建"
        }
        val size = Point()
        display.getRealSize(size)
        check(size.x > 0 && size.y > 0) { "PHONE_DISPLAY_GEOMETRY: 后台逻辑尺寸无效" }
        val geometry = DisplayGeometry(size.x, size.y, display.rotation)
        synchronized(frameLock) {
            if (frameGeometry != null && frameGeometry != geometry) {
                // 外部 resize/旋转也使旧投影失效；恢复原尺寸不能复活旧 letterbox/180° 图片。
                advanceFrameWatermark()
                encodedSeq = -1L
                encodedPng = null
                latestPreviewPng = null
            }
            frameGeometry = geometry
        }
        return geometry
    }

    private fun ownedFrameReader(displayId: Int): ImageReader = synchronized(frameLock) {
        check(displayId > Display.DEFAULT_DISPLAY && displayId == virtualDisplayId && isTrustedVirtualDisplay) {
            "PHONE_FRAME_OWNER_LOST: 没有 owned 后台截图目标，未读取主屏"
        }
        checkNotNull(imageReader) { "PHONE_FRAME_OWNER_LOST: 截图 reader 已释放" }
    }

    /** 几何不一致时只接受逻辑 layer 截图，不猜测 raw letterbox 或旋转矩阵。 */
    private fun captureLogicalPng(displayId: Int, accessibility: AkashicAccessibilityService?): ByteArray {
        val reader = ownedFrameReader(displayId)
        val screenshot = checkNotNull(accessibility?.captureScreenshotPng(displayId)) {
            "PHONE_SCREENSHOT_GEOMETRY: 无法取得后台逻辑截图；未返回投影不一致的 raw 图片"
        }
        return acceptAccessibilityScreenshot(reader, screenshot)
            ?: error("PHONE_FRAME_NOT_FRESH: 后台逻辑截图未超过当前水位，请重新观察")
    }

    /** raw 和无障碍截图各自验证生产时间；成功的 fallback 不改变旧 raw 的有效性。 */
    private fun captureDisplayPng(displayId: Int, accessibility: AkashicAccessibilityService?): ByteArray {
        val reader = ownedFrameReader(displayId)
        val deadline = SystemClock.uptimeMillis() + 5_000L
        encodeFullPng(reader)?.let { return it }
        val screenshot = try {
            accessibility?.captureScreenshotPng(displayId)
        } catch (error: RuntimeException) {
            recordError("无障碍截图失败: ${error.message}")
            null
        }
        if (screenshot != null) acceptAccessibilityScreenshot(reader, screenshot)?.let { return it }
        return waitForFramePng(reader, deadline)
            ?: error("PHONE_FRAME_NOT_FRESH: 5秒内未取得动作水位之后的生产帧；未返回旧图，请重新观察")
    }

    private fun displayGeometry(context: Context, displayId: Int): DisplayGeometry {
        if (displayId == Display.DEFAULT_DISPLAY) {
            val display = checkNotNull(context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)) {
                "PHONE_DISPLAY_GONE: 无法读取主屏信息"
            }
            val size = Point()
            @Suppress("DEPRECATION")
            display.getRealSize(size)
            check(size.x > 0 && size.y > 0) { "PHONE_DISPLAY_GEOMETRY: 主屏逻辑尺寸无效" }
            return DisplayGeometry(size.x, size.y, display.rotation)
        }
        return ownedGeometry(context, displayId)
    }

    private data class ForegroundCapture(val png: ByteArray?, val secureWindow: Boolean)

    private fun captureForegroundPng(accessibility: AkashicAccessibilityService?): ForegroundCapture {
        val a11y = checkNotNull(accessibility) { "无障碍服务未连接，无法截取主屏画面" }
        val watermark = fgRequiredScreenshotUptimeMs
        repeat(2) { attempt ->
            when (val outcome = a11y.captureScreenshotOutcome(Display.DEFAULT_DISPLAY)) {
                is ScreenshotOutcome.Ok -> {
                    val shot = outcome.screenshot
                    if (watermark <= 0L || shot.uptimeMs >= watermark) {
                        return ForegroundCapture(shot.png, false)
                    }
                    if (attempt == 0) {
                        SystemClock.sleep(150L)
                        return@repeat
                    }
                    recordError("PHONE_FG_SCREENSHOT_STALE: capture=${shot.uptimeMs} required=$watermark")
                    return ForegroundCapture(null, false)
                }
                ScreenshotOutcome.SecureWindow -> return ForegroundCapture(null, true)
                is ScreenshotOutcome.Failed -> {
                    recordError("主屏无障碍截图失败: ${outcome.message}")
                    return ForegroundCapture(null, false)
                }
            }
        }
        return ForegroundCapture(null, false)
    }

    private fun buildScreenObject(
        context: Context,
        dispId: Int,
        target: DisplayTarget,
        includeScreenshot: Boolean,
        autoScreenshot: Boolean,
        unchanged: Boolean,
    ): CapturedScreen {
        val sh = ShellHelperHub.shell?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) }
        val a11y = AkashicAccessibilityService.instance
        val isForeground = target == DisplayTarget.FOREGROUND && dispId == Display.DEFAULT_DISPLAY
        val geometry = if (dispId >= Display.DEFAULT_DISPLAY) displayGeometry(context, dispId) else DisplayGeometry(0, 0, 0)
        val readout = if (dispId >= Display.DEFAULT_DISPLAY) a11y?.dumpScreen(dispId, refRegistryFor(dispId)) else null
        val tree = readout?.tree
        val screenshotReason = when {
            includeScreenshot -> "requested"
            !autoScreenshot -> null
            tree == null || tree.namedCount < SPARSE_TREE_NAMES || tree.blankCount > tree.namedCount -> "sparse_tree"
            unchanged -> "no_change"
            else -> null
        }
        val topComp = if (sh != null && dispId >= Display.DEFAULT_DISPLAY) runCatching { sh.topActivity(dispId) }.getOrNull() else null
        val resolvedPkg = if (dispId >= Display.DEFAULT_DISPLAY) {
            topComp?.substringBefore('/')?.takeIf { it.isNotEmpty() } ?: readout?.packageName.orEmpty()
        } else ""
        val resolvedAct = if (dispId >= Display.DEFAULT_DISPLAY) {
            topComp?.substringAfter('/', "")?.takeIf { it.isNotEmpty() }.orEmpty()
        } else ""

        var secureWindow = false
        val returnedPng: ByteArray? = when {
            screenshotReason == null -> null
            isForeground -> {
                val fgCap = captureForegroundPng(a11y)
                secureWindow = fgCap.secureWindow
                fgCap.png
            }
            dispId > Display.DEFAULT_DISPLAY -> {
                val reader = ownedFrameReader(dispId)
                val natural = geometry.rotation == 0 && reader.width == geometry.width && reader.height == geometry.height
                if (natural) captureDisplayPng(dispId, a11y) else captureLogicalPng(dispId, a11y)
            }
            else -> null
        }

        val screenLocked = if (isForeground) {
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        } else false

        val screen = JSONObject()
            .put("display_id", dispId)
            .put("display_target", target.wire)
            .put("screen_locked", screenLocked)
            .put("secure_window", secureWindow)
            .put("width", geometry.width)
            .put("height", geometry.height)
            .put("rotation", geometry.rotation)
            .put("package_name", resolvedPkg)
            .put("activity_name", resolvedAct)
            .put("pip_state", pipMode.id)
            .put("audio_muted", false)
            .put("nodes", tree?.nodes ?: JSONArray())
            .put("tree_version", 2)
            .put("truncated", tree?.truncated ?: false)
            .put("has_webview", tree?.hasWebView ?: false)
            .put("screenshot_reason", if (returnedPng != null) screenshotReason else JSONObject.NULL)
            .put("takeover_reason", takeoverReason ?: JSONObject.NULL)
            .apply {
                if (returnedPng != null && returnedPng.isNotEmpty()) {
                    put("screenshot_b64", Base64.encodeToString(returnedPng, Base64.NO_WRAP))
                }
            }
        return CapturedScreen(screen, tree?.elements ?: emptyMap())
    }
}
