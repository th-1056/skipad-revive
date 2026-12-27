package com.skipad.revive.daemon

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.graphics.Bitmap
import android.os.Build
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.lang.reflect.Constructor
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * 通过 Root app_process 直接连接 Android 底层 UiAutomation。
 * 这样无需在系统“无障碍服务”列表里启用任何服务，不触发 HyperOS 无障碍降级和音量条滞留问题，
 * 且完全不向目标应用进程注入代码。
 */
class UiAutomationBridge(
    private val logger: (String) -> Unit
) {
    private var handlerThread: HandlerThread? = null
    private var uiAutomation: UiAutomation? = null
    private val windowDisplayCache = ConcurrentHashMap<Int, Int>()
    @Volatile
    private var lastWindowCacheRefreshMs: Long = 0L

    fun connect(): Boolean {
        return try {
            val thread = HandlerThread("SkipAd-UiAutomation").apply { start() }
            handlerThread = thread
            val looper = thread.looper

            val connClass = Class.forName("android.app.UiAutomationConnection")
            val connection = connClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            val iConnClass = Class.forName("android.app.IUiAutomationConnection")

            val automation = createUiAutomation(looper, connection, iConnClass)
            invokeConnect(automation)
            configureServiceInfo(automation)

            uiAutomation = automation
            logger("UiAutomation connected successfully (zero accessibility-service slot used)")
            true
        } catch (t: Throwable) {
            logger("UiAutomation connect failed: ${t.javaClass.simpleName}: ${t.message}")
            t.printStackTrace()
            disconnect()
            false
        }
    }

    private fun createUiAutomation(
        looper: Looper,
        connection: Any,
        iConnClass: Class<*>
    ): UiAutomation {
        val clazz = UiAutomation::class.java

        // Android 14/15/16 可能使用 (int displayId, Looper, IUiAutomationConnection) 或 (Looper, IUiAutomationConnection)
        val candidates: List<Pair<Array<Class<*>>, Array<Any>>> = listOf(
            arrayOf<Class<*>>(Looper::class.java, iConnClass) to arrayOf(looper, connection),
            arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Looper::class.java, iConnClass) to
                arrayOf(Display.DEFAULT_DISPLAY, looper, connection)
        )

        for ((paramTypes, args) in candidates) {
            try {
                val ctor: Constructor<UiAutomation> = clazz.getDeclaredConstructor(*paramTypes)
                ctor.isAccessible = true
                logger("Using UiAutomation ctor(${paramTypes.joinToString { it.simpleName }})")
                return ctor.newInstance(*args)
            } catch (_: NoSuchMethodException) {
                // try next signature
            }
        }

        // 最后兜底：遍历所有构造器，匹配 Looper + IUiAutomationConnection 参数位置
        for (ctor in clazz.declaredConstructors) {
            val pts = ctor.parameterTypes
            if (pts.any { it == Looper::class.java } && pts.any { it.isAssignableFrom(iConnClass) || it == iConnClass }) {
                val args = pts.map { p ->
                    when {
                        p == Looper::class.java -> looper
                        p == iConnClass || p.isAssignableFrom(iConnClass) -> connection
                        p == Int::class.javaPrimitiveType -> Display.DEFAULT_DISPLAY
                        else -> null
                    }
                }.toTypedArray()
                ctor.isAccessible = true
                logger("Using fallback UiAutomation ctor(${pts.joinToString { it.simpleName }})")
                return ctor.newInstance(*args) as UiAutomation
            }
        }

        throw IllegalStateException("No compatible UiAutomation constructor found on this Android build")
    }

    private fun invokeConnect(automation: UiAutomation) {
        // 优先使用 FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES (1)，避免影响用户已启用的其他辅助功能
        try {
            val m = UiAutomation::class.java.getDeclaredMethod("connect", Int::class.javaPrimitiveType)
            m.isAccessible = true
            m.invoke(automation, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            return
        } catch (_: NoSuchMethodException) {
            // fallback to no-arg connect()
        }
        val m = UiAutomation::class.java.getDeclaredMethod("connect")
        m.isAccessible = true
        m.invoke(automation)
    }

    private fun configureServiceInfo(automation: UiAutomation) {
        val info = automation.serviceInfo ?: AccessibilityServiceInfo()
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
            AccessibilityEvent.TYPE_WINDOWS_CHANGED or
            AccessibilityEvent.TYPE_VIEW_SCROLLED
        // feedbackType 置 0：避免部分 ROM（如 HyperOS/MIUI）在开启无障碍反馈后出现音量条滞留
        info.feedbackType = 0
        info.notificationTimeout = 50L
        info.flags = info.flags or
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
            AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        automation.serviceInfo = info
    }

    fun setOnAccessibilityEventListener(listener: (AccessibilityEvent) -> Unit) {
        uiAutomation?.setOnAccessibilityEventListener { event ->
            if (event != null) {
                listener(event)
            }
        }
    }

    /**
     * 判断无障碍事件是否来自主屏（Display.DEFAULT_DISPLAY == 0）。
     * 双屏设备（如小米 17 Pro 背屏 Display Id=1）在副屏刷新时会频繁发出无障碍事件，
     * 这里优先读取 event.displayId（API 33+），若为 INVALID_DISPLAY 则按 windowId 反查多屏窗口表，
     * 彻底丢弃非主屏事件，避免副屏刷新与前台 App 产生假切换风暴。
     */
    fun isEventFromDefaultDisplay(event: AccessibilityEvent): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val eventDisplayId = try {
                event.displayId
            } catch (_: Throwable) {
                Display.INVALID_DISPLAY
            }
            if (eventDisplayId != Display.INVALID_DISPLAY) {
                return eventDisplayId == Display.DEFAULT_DISPLAY
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wid = event.windowId
            if (wid >= 0) {
                val cached = windowDisplayCache[wid]
                if (cached != null) {
                    return cached == Display.DEFAULT_DISPLAY
                }
                val et = event.eventType
                if (et == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    et == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                ) {
                    refreshWindowDisplayCache()
                    val resolved = windowDisplayCache[wid]
                    if (resolved != null) {
                        return resolved == Display.DEFAULT_DISPLAY
                    }
                }
            }
        }
        return true
    }

    private fun refreshWindowDisplayCache() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val auto = uiAutomation ?: return
        val now = SystemClock.uptimeMillis()
        if (now - lastWindowCacheRefreshMs < 400L) return
        lastWindowCacheRefreshMs = now
        try {
            val all = auto.windowsOnAllDisplays
            val next = HashMap<Int, Int>(16)
            for (i in 0 until all.size()) {
                val displayId = all.keyAt(i)
                val list = all.valueAt(i) ?: continue
                for (w in list) {
                    next[w.id] = displayId
                }
            }
            windowDisplayCache.clear()
            windowDisplayCache.putAll(next)
        } catch (_: Throwable) {
            // ignore IPC hiccup
        }
    }

    /**
     * 通过 DisplayManagerGlobal 直接读取主屏逻辑宽高，避免启动阶段为了测分辨率而触发截屏分配图形缓冲。
     */
    fun getDefaultDisplaySize(): Pair<Int, Int>? {
        return try {
            val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val dmg = dmgClass.getDeclaredMethod("getInstance").apply { isAccessible = true }.invoke(null)
            val getInfo = dmgClass.getDeclaredMethod("getDisplayInfo", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            val info = getInfo.invoke(dmg, Display.DEFAULT_DISPLAY) ?: return null
            val w = info.javaClass.getField("logicalWidth").getInt(info)
            val h = info.javaClass.getField("logicalHeight").getInt(info)
            if (w > 0 && h > 0) w to h else null
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 获取主屏（displayId == 0）当前所有交互窗口的根节点（按窗口层级从上到下排序），确保悬浮广告窗口也能被扫描到。
     * 若指定 targetPackage，则仅返回归属该包名的窗口，彻底隔离页面切换动画期间的退场/白名单窗口与副屏窗口。
     */
    fun getActiveWindowRoots(targetPackage: String? = null): List<AccessibilityNodeInfo> {
        val auto = uiAutomation ?: return emptyList()
        val result = ArrayList<AccessibilityNodeInfo>(4)
        try {
            val windows: List<AccessibilityWindowInfo> = auto.windows ?: emptyList()
            // layer 越大越靠前（顶层弹窗/开屏广告覆盖在主窗口之上），且严格限定主屏 Display.DEFAULT_DISPLAY
            val sorted = windows
                .filter {
                    it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                        (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || it.displayId == Display.DEFAULT_DISPLAY)
                }
                .sortedByDescending { it.layer }
            for (w in sorted) {
                val r = try { w.root } catch (_: Throwable) { null } ?: continue
                val rPkg = r.packageName?.toString()
                if (targetPackage == null || rPkg == targetPackage) {
                    result.add(r)
                }
            }
        } catch (_: Throwable) {
            // fallback below
        }
        if (result.isEmpty()) {
            val root = try { auto.rootInActiveWindow } catch (_: Throwable) { null }
            val onDefaultDisplay = if (root != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val w = root.window
                    w == null || w.displayId == Display.DEFAULT_DISPLAY
                } catch (_: Throwable) {
                    true
                }
            } else {
                true
            }
            if (root != null && onDefaultDisplay && (targetPackage == null || root.packageName?.toString() == targetPackage)) {
                result.add(root)
            }
        }
        return result
    }

    /**
     * 通过底层 InputManager 直接注入一次真实触摸点击，绕过屏蔽无障碍点击的广告控件。
     */
    fun injectTap(x: Float, y: Float): Boolean {
        val auto = uiAutomation ?: return false
        return try {
            // 加入极小的随机亚像素抖动（±2px），模拟自然点击坐标
            val jx = (x + Random.nextInt(-2, 3)).coerceAtLeast(1f)
            val jy = (y + Random.nextInt(-2, 3)).coerceAtLeast(1f)
            val downTime = SystemClock.uptimeMillis()

            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, jx, jy, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            val upTime = downTime + 28L
            val up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, jx, jy, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            val ok1 = auto.injectInputEvent(down, true)
            SystemClock.sleep(28L)
            val ok2 = auto.injectInputEvent(up, true)
            down.recycle()
            up.recycle()
            ok1 && ok2
        } catch (t: Throwable) {
            logger("injectTap($x, $y) failed: ${t.message}")
            false
        }
    }

    fun performBack(): Boolean {
        val auto = uiAutomation ?: return false
        return try {
            auto.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        } catch (_: Throwable) {
            false
        }
    }

    fun takeScreenshot(): Bitmap? {
        val auto = uiAutomation ?: return null
        return try {
            auto.takeScreenshot()
        } catch (t: Throwable) {
            logger("takeScreenshot failed: ${t.message}")
            null
        }
    }

    fun disconnect() {
        try {
            val auto = uiAutomation
            if (auto != null) {
                val m = UiAutomation::class.java.getDeclaredMethod("disconnect")
                m.isAccessible = true
                m.invoke(auto)
            }
        } catch (_: Throwable) {
            // ignore on shutdown
        }
        uiAutomation = null
        handlerThread?.quitSafely()
        handlerThread = null
    }
}
