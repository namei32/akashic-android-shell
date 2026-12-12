package com.akashic.shell

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class ScreenReadout(
    val displayId: Int,
    val packageName: String,
    val tree: ScreenTree,
)

data class CapturedScreenshot(val png: ByteArray, val uptimeMs: Long)

sealed class ScreenshotOutcome {
    data class Ok(val screenshot: CapturedScreenshot) : ScreenshotOutcome()
    data object SecureWindow : ScreenshotOutcome()
    data class Failed(val errorCode: Int, val message: String) : ScreenshotOutcome()
}

open class AkashicAccessibilityService : AccessibilityService() {
    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lastUiEventByDisplay = ConcurrentHashMap<Int, Long>()
    private val windowDisplayCache = ConcurrentHashMap<Int, Int>()
    private val quietWatchLock = Any()
    @Volatile private var quietWatchDepth = 0
    @Volatile private var lastScreenshotAttemptMs: Long = 0L
    private var fgBannerView: View? = null
    private var fgBannerLabel: TextView? = null
    private var fgStopCallback: (() -> Unit)? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        ShellStatus.notifyChanged()
        PhoneBridgeController.notifyStateChanged()
    }

    /** 仅在 Phone Use 动作等待界面稳定期间临时开启高频内容/滚动事件，平时零监听以免拖慢 WebView。 */
    fun <T> withQuietWatch(block: () -> T): T {
        synchronized(quietWatchLock) {
            if (quietWatchDepth++ == 0) {
                runCatching {
                    serviceInfo = serviceInfo?.apply {
                        eventTypes = ACTIVE_EVENT_TYPES
                        notificationTimeout = 80
                    }
                }
                refreshWindowDisplayCache()
            }
        }
        return try {
            block()
        } finally {
            synchronized(quietWatchLock) {
                if (--quietWatchDepth <= 0) {
                    quietWatchDepth = 0
                    windowDisplayCache.clear()
                    runCatching {
                        serviceInfo = serviceInfo?.apply {
                            eventTypes = IDLE_EVENT_TYPES
                            notificationTimeout = 250
                        }
                    }
                }
            }
        }
    }

    private fun refreshWindowDisplayCache() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            val byDisplay = windowsOnAllDisplays
            windowDisplayCache.clear()
            for (i in 0 until byDisplay.size()) {
                val dispId = byDisplay.keyAt(i)
                val list = byDisplay.valueAt(i) ?: continue
                for (win in list) {
                    windowDisplayCache[win.id] = dispId
                }
            }
        }
    }

    private fun resolveEventDisplayId(event: AccessibilityEvent): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val type = event.eventType
        val winId = event.windowId
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || (winId >= 0 && !windowDisplayCache.containsKey(winId))) {
            refreshWindowDisplayCache()
        }
        return if (winId >= 0) windowDisplayCache[winId] else null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (quietWatchDepth <= 0) return
        val e = event ?: return
        val type = e.eventType
        if (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            refreshWindowDisplayCache()
            return
        }
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
            type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        ) {
            val now = SystemClock.uptimeMillis()
            val dispId = resolveEventDisplayId(e)
            if (dispId != null && dispId >= 0) {
                lastUiEventByDisplay[dispId] = now
            }
        }
    }

    fun quietForMs(displayId: Int = Display.DEFAULT_DISPLAY, nowMs: Long = SystemClock.uptimeMillis()): Long {
        val last = lastUiEventByDisplay[displayId] ?: 0L
        return if (last <= 0L) Long.MAX_VALUE else (nowMs - last).coerceAtLeast(0L)
    }

    /** 读取主屏当前最顶层应用包名（轻量，绝不借用虚拟屏活跃窗口）。 */
    fun activeForegroundPackage(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val list = runCatching { windowsOnAllDisplays.get(Display.DEFAULT_DISPLAY) }.getOrNull()
            if (list != null) {
                for (win in list) {
                    if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION && (win.isActive || win.isFocused)) {
                        val pkg = win.root?.packageName?.toString().orEmpty()
                        if (pkg.isNotEmpty()) return pkg
                    }
                }
                for (win in list) {
                    if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                        val pkg = win.root?.packageName?.toString().orEmpty()
                        if (pkg.isNotEmpty()) return pkg
                    }
                }
            }
        }
        val active = runCatching { rootInActiveWindow }.getOrNull() ?: return ""
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && active.window?.displayId != Display.DEFAULT_DISPLAY) {
            return ""
        }
        return active.packageName?.toString().orEmpty()
    }

    fun startForegroundIntent(intent: Intent): Boolean = runCatching {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        true
    }.getOrDefault(false)

    fun performSystemKey(key: String): Boolean {
        val action = when (key.uppercase()) {
            "BACK" -> GLOBAL_ACTION_BACK
            "HOME" -> GLOBAL_ACTION_HOME
            "RECENTS" -> GLOBAL_ACTION_RECENTS
            "NOTIFICATIONS" -> GLOBAL_ACTION_NOTIFICATIONS
            "QUICK_SETTINGS" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return false
        }
        return performGlobalAction(action)
    }

    fun performImeEnter(displayId: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val focused = runCatching { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull() ?: return false
        if (focused.window?.displayId != displayId) return false
        return focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    }

    /** 在主屏顶部展示极窄提示胶囊与一键停止按钮（使用 TYPE_ACCESSIBILITY_OVERLAY，无需额外悬浮窗权限；视图与回调统一在主线程更新）。 */
    fun showForegroundBanner(label: String, onStop: () -> Unit) {
        mainHandler.post {
            fgStopCallback = onStop
            val existing = fgBannerLabel
            if (existing != null && fgBannerView != null) {
                existing.text = "Akashic 前台 · $label"
                return@post
            }
            runCatching {
                val wm = getSystemService(WindowManager::class.java) ?: return@post
                fun dp(v: Float): Int = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics,
                ).toInt()
                val container = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12f), dp(6f), dp(8f), dp(6f))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(999f).toFloat()
                        setColor(Color.argb(232, 20, 24, 32))
                        setStroke(dp(1.5f), Color.rgb(0x3B, 0x82, 0xF6))
                    }
                }
                val text = TextView(this).apply {
                    this.text = "Akashic 前台 · $label"
                    setTextColor(Color.rgb(238, 240, 246))
                    textSize = 12f
                    maxLines = 1
                }
                val stopBtn = TextView(this).apply {
                    this.text = "停止"
                    setTextColor(Color.WHITE)
                    textSize = 12f
                    setPadding(dp(10f), dp(3f), dp(10f), dp(3f))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(999f).toFloat()
                        setColor(Color.rgb(0xDC, 0x26, 0x26))
                    }
                    setOnClickListener {
                        val cb = fgStopCallback
                        hideForegroundBanner()
                        cb?.invoke()
                    }
                }
                container.addView(text, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(10f) })
                container.addView(stopBtn)
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.END
                    x = dp(12f)
                    y = dp(42f)
                }
                wm.addView(container, params)
                fgBannerView = container
                fgBannerLabel = text
            }
        }
    }

    fun hideForegroundBanner() {
        mainHandler.post {
            fgStopCallback = null
            val view = fgBannerView ?: return@post
            fgBannerView = null
            fgBannerLabel = null
            runCatching { getSystemService(WindowManager::class.java)?.removeView(view) }
        }
    }

    /** 轻量计算目标显示器的可见节点树 FNV-1a 64-bit 指纹，用于动态等待稳定性。 */
    fun screenSignature(targetDisplayId: Int): ScreenFingerprint {
        val roots = ArrayList<AccessibilityNodeInfo>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val byDisplay = windowsOnAllDisplays
            val list = byDisplay.get(targetDisplayId)
                ?: if (targetDisplayId == Display.DEFAULT_DISPLAY) byDisplay.get(Display.DEFAULT_DISPLAY) else null
            if (list != null) {
                for (win in list) {
                    if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                        win.type == AccessibilityWindowInfo.TYPE_SYSTEM ||
                        win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                    ) {
                        win.root?.let { roots.add(it) }
                    }
                }
            }
        }
        if (roots.isEmpty() && targetDisplayId == Display.DEFAULT_DISPLAY) {
            rootInActiveWindow?.takeIf {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.R || it.window?.displayId == Display.DEFAULT_DISPLAY
            }?.let { roots.add(it) }
        }

        var hash = -3750763034362895579L // FNV-1a 64-bit offset basis
        fun mix(v: Long) {
            hash = (hash xor v) * 1099511628211L
        }
        fun mixStr(s: CharSequence?) {
            if (s == null) {
                mix(0L)
                return
            }
            mix(s.length.toLong())
            for (i in 0 until s.length) mix(s[i].code.toLong())
        }

        var count = 0
        val rect = Rect()
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 48 || count >= 180) return
            if (node.isVisibleToUser) {
                node.getBoundsInScreen(rect)
                val text = node.text
                val desc = node.contentDescription
                val clickable = node.isClickable
                val editable = node.isEditable
                val scrollable = node.isScrollable
                if (rect.width() > 0 && rect.height() > 0 &&
                    (!text.isNullOrEmpty() || !desc.isNullOrEmpty() || clickable || editable || scrollable)
                ) {
                    count++
                    mixStr(node.packageName)
                    mixStr(node.className)
                    mixStr(text)
                    mixStr(desc)
                    mix(rect.left.toLong())
                    mix(rect.top.toLong())
                    mix(rect.right.toLong())
                    mix(rect.bottom.toLong())
                    if (node.isFocused) mix(1L)
                }
            }
            val children = node.childCount
            for (i in 0 until children) {
                walk(node.getChild(i), depth + 1)
            }
        }
        for (r in roots) walk(r, 0)
        return ScreenFingerprint(hash = hash, nodeCount = count)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        hideForegroundBanner()
        if (instance === this) instance = null
        screenshotExecutor.shutdownNow()
        ShellStatus.notifyChanged()
        PhoneBridgeController.notifyStateChanged()
        super.onDestroy()
    }

    /** 只读取本次目标显示器的应用身份，不借用其它显示器的历史事件。 */
    fun dumpScreen(targetDisplayId: Int, registry: RefRegistry): ScreenReadout {
        val packages = LinkedHashSet<String>()

        val roots = ArrayList<AccessibilityNodeInfo>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val byDisplay = windowsOnAllDisplays
            val list = byDisplay.get(targetDisplayId)
                ?: if (targetDisplayId == Display.DEFAULT_DISPLAY) byDisplay.get(Display.DEFAULT_DISPLAY) else null
            if (list != null) {
                for (win in list) {
                    if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                        win.type == AccessibilityWindowInfo.TYPE_SYSTEM ||
                        win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                    ) {
                        win.root?.let { root ->
                            roots.add(root)
                            if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                                root.packageName != null && (win.isActive || win.isFocused)) {
                                root.packageName.toString().takeIf { it.isNotEmpty() }?.let(packages::add)
                            }
                        }
                    }
                }
            }
        }
        if (roots.isEmpty() && targetDisplayId == Display.DEFAULT_DISPLAY) {
            rootInActiveWindow?.takeIf {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.R || it.window?.displayId == Display.DEFAULT_DISPLAY
            }?.let { root ->
                roots.add(root)
            }
        }

        val tree = ScreenModel.capture(roots, registry)
        return ScreenReadout(targetDisplayId, packages.singleOrNull().orEmpty(), tree)
    }

    fun performTap(displayId: Int, x: Float, y: Float, durationMs: Long = 55L): Boolean {
        val path = Path().apply { moveTo(x.coerceAtLeast(0f), y.coerceAtLeast(0f)) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(20L, 2000L))
        val builder = GestureDescription.Builder().addStroke(stroke)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && displayId != Display.DEFAULT_DISPLAY) {
            runCatching {
                GestureDescription.Builder::class.java
                    .getMethod("setDisplayId", Int::class.javaPrimitiveType)
                    .invoke(builder, displayId)
            }
        }
        val latch = CountDownLatch(1)
        var ok = false
        val dispatched = dispatchGesture(
            builder.build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    ok = true
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    ok = false
                    latch.countDown()
                }
            },
            null,
        )
        if (!dispatched) return false
        latch.await(3, TimeUnit.SECONDS)
        return ok
    }

    fun performSwipe(displayId: Int, x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 300L): Boolean {
        val path = Path().apply {
            moveTo(x1.coerceAtLeast(0f), y1.coerceAtLeast(0f))
            lineTo(x2.coerceAtLeast(0f), y2.coerceAtLeast(0f))
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(40L, 8000L))
        val builder = GestureDescription.Builder().addStroke(stroke)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && displayId != Display.DEFAULT_DISPLAY) {
            runCatching {
                GestureDescription.Builder::class.java
                    .getMethod("setDisplayId", Int::class.javaPrimitiveType)
                    .invoke(builder, displayId)
            }
        }
        val latch = CountDownLatch(1)
        var ok = false
        val dispatched = dispatchGesture(
            builder.build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    ok = true
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    ok = false
                    latch.countDown()
                }
            },
            null,
        )
        if (!dispatched) return false
        latch.await(10, TimeUnit.SECONDS)
        return ok
    }

    /** 先用控件声明的方向滚动（列表、滚轮选择器），不支持时退回前后翻页动作。 */
    fun scrollNode(node: AccessibilityNodeInfo, direction: String): Boolean {
        val directional = when (direction) {
            "up" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP
            "down" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN
            "left" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT
            else -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT
        }
        if (node.actionList.any { it.id == directional.id } && node.performAction(directional.id)) return true
        val generic = if (direction == "down" || direction == "right") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        return node.performAction(generic)
    }

    fun setNodeText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun captureScreenshotPng(displayId: Int): CapturedScreenshot? {
        return when (val outcome = captureScreenshotOutcome(displayId)) {
            is ScreenshotOutcome.Ok -> outcome.screenshot
            ScreenshotOutcome.SecureWindow -> null
            is ScreenshotOutcome.Failed -> throw IllegalStateException(outcome.message)
        }
    }

    /** 支持 1 秒截屏节流前置等待与 FLAG_SECURE 优雅降级。 */
    fun captureScreenshotOutcome(displayId: Int): ScreenshotOutcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return ScreenshotOutcome.Failed(-1, "PHONE_SCREENSHOT_FAILED: 需要 Android 11+")
        }
        repeat(2) { attempt ->
            val sinceLast = SystemClock.uptimeMillis() - lastScreenshotAttemptMs
            if (lastScreenshotAttemptMs > 0L && sinceLast in 0L until SCREENSHOT_MIN_INTERVAL_MS) {
                SystemClock.sleep(SCREENSHOT_MIN_INTERVAL_MS - sinceLast + 50L)
            }
            val result = takeScreenshotOnce(displayId)
            if (result is ScreenshotOutcome.Failed &&
                result.errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT &&
                attempt == 0
            ) {
                SystemClock.sleep(SCREENSHOT_MIN_INTERVAL_MS)
                return@repeat
            }
            return result
        }
        return ScreenshotOutcome.Failed(
            ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT,
            "PHONE_SCREENSHOT_FAILED: code=$ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT",
        )
    }

    private fun takeScreenshotOnce(displayId: Int): ScreenshotOutcome {
        lastScreenshotAttemptMs = SystemClock.uptimeMillis()
        val latch = CountDownLatch(1)
        val outcome = AtomicReference<ScreenshotOutcome?>(null)
        try {
            takeScreenshot(
                displayId,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        try {
                            val hw = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            if (hw != null) {
                                val sw = try { hw.copy(Bitmap.Config.ARGB_8888, false) } finally { hw.recycle() }
                                if (sw != null) {
                                    try {
                                        val out = ByteArrayOutputStream()
                                        check(sw.compress(Bitmap.CompressFormat.PNG, 90, out)) { "无障碍截图 PNG 编码失败" }
                                        outcome.set(ScreenshotOutcome.Ok(CapturedScreenshot(out.toByteArray(), screenshot.timestamp)))
                                    } finally { sw.recycle() }
                                }
                            }
                        } catch (error: RuntimeException) {
                            outcome.set(ScreenshotOutcome.Failed(-2, error.message ?: "PHONE_SCREENSHOT_FAILED"))
                        } finally {
                            buffer.close()
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        // Android 14+ ERROR_TAKE_SCREENSHOT_SECURE_WINDOW = 6
                        if (errorCode == 6) {
                            outcome.set(ScreenshotOutcome.SecureWindow)
                        } else {
                            outcome.set(ScreenshotOutcome.Failed(errorCode, "PHONE_SCREENSHOT_FAILED: code=$errorCode"))
                        }
                        latch.countDown()
                    }
                },
            )
            if (!latch.await(5, TimeUnit.SECONDS)) {
                return ScreenshotOutcome.Failed(-3, "PHONE_SCREENSHOT_FAILED: 无障碍截图超时")
            }
        } catch (error: RuntimeException) {
            return ScreenshotOutcome.Failed(-4, "PHONE_SCREENSHOT_FAILED: ${error.message}")
        }
        return outcome.get() ?: ScreenshotOutcome.Failed(-5, "PHONE_SCREENSHOT_FAILED: 未收到截图结果")
    }

    companion object {
        private const val SCREENSHOT_MIN_INTERVAL_MS = 1_050L
        private const val IDLE_EVENT_TYPES =
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOWS_CHANGED
        private const val ACTIVE_EVENT_TYPES =
            IDLE_EVENT_TYPES or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_SCROLLED or
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        @Volatile var instance: AkashicAccessibilityService? = null
            private set
    }
}
