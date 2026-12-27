package com.skipad.revive.daemon

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.system.Os
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.skipad.revive.shared.DaemonPaths
import com.skipad.revive.shared.SkipConfig
import com.skipad.revive.shared.SkipEventRecord
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * SkipAd Revive 守护进程入口（通过 Root app_process 直接从已安装 APK 中启动）。
 *
 * 启动命令示例：
 *   CLASSPATH=$(pm path com.skipad.revive | cut -d: -f2) \
 *   app_process / com.skipad.revive.daemon.SkipAdDaemon
 */
object SkipAdDaemon {

    private const val APP_PACKAGE = "com.skipad.revive"
    private const val REENTRY_COOLDOWN_MS = 10_000L
    private const val SCROLL_GUARD_MIN_STAY_MS = 800L
    private const val MAX_LOG_BYTES = 256L * 1024L
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val logLock = Any()

    // 瞬态系统浮层、系统组件与背屏中心：弹出/刷新时绝不改写 currentPackage，防止浏览中途因背屏/安全中心/音量条/通知/权限框而重开 5.5 秒开屏窗
    private val TRANSIENT_SYSTEM_PACKAGES = setOf(
        "android",
        "com.xiaomi.subscreencenter",
        "com.android.systemui",
        "miui.systemui.plugin",
        "com.miui.misound",
        "com.miui.notification",
        "com.miui.aod",
        "com.miui.tsmclient",
        "com.miui.freeform",
        "com.miui.personalassistant",
        "com.miui.screenshot",
        "com.miui.securityinputmethod",
        "com.miui.contentextension",
        "com.miui.voiceassist",
        "com.miui.securitycenter",
        "com.miui.securitycore",
        "com.lbe.security.miui",
        "com.android.packageinstaller",
        "com.miui.packageinstaller",
        "com.android.intentresolver",
        "com.android.shell",
        "com.android.quicksearchbox",
        "com.android.permissioncontroller",
        "com.google.android.gms",
        "com.sukisu.ultra",
        "com.resukisu.resukisu"
    )

    private val LAUNCHER_PACKAGES = setOf(
        "com.miui.home",
        "com.android.launcher",
        "com.android.launcher3",
        "com.google.android.apps.nexuslauncher"
    )

    private val lastExitAtByPkg = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "SkipAd-Worker").apply { isDaemon = true }
    }
    private val visualWorker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "SkipAd-Visual").apply { isDaemon = true }
    }

    private lateinit var bridge: UiAutomationBridge
    private lateinit var visualRecognizer: FourCornerVisualRecognizer
    private lateinit var mainHandler: Handler

    @Volatile
    private var config: SkipConfig = SkipConfig()
    private var lastConfigMtime: Long = -1L
    private var lastConfigCheckMs: Long = 0L

    @Volatile
    private var currentPackage: String = ""
    @Volatile
    private var currentSessionId: Long = 0L
    @Volatile
    private var enteredPackageAtMs: Long = 0L
    @Volatile
    private var splashWindowUntilMs: Long = 0L
    @Volatile
    private var lastSkipAtMs: Long = 0L
    @Volatile
    private var lastScanAtMs: Long = 0L
    @Volatile
    private var sessionSkipped: Boolean = false
    @Volatile
    private var sessionPopupClosed: Boolean = false

    @Volatile
    private var screenW: Int = 1200
    @Volatile
    private var screenH: Int = 2670

    private val scanInFlight = AtomicBoolean(false)
    private val visualInFlight = AtomicBoolean(false)
    private val ocrReleaseLock = Any()
    private var ocrIdleReleaseFuture: ScheduledFuture<*>? = null

    private val startedAtMs = System.currentTimeMillis()
    private val totalSkips = AtomicInteger(0)
    private val treeSkips = AtomicInteger(0)
    private val visualSkips = AtomicInteger(0)
    private val lastSkipSummary = AtomicLong(0L)
    @Volatile
    private var lastSkipText: String = "暂无记录"

    @Volatile
    private var cachedPkgContext: android.content.Context? = null
    private val pkgContextPrepared = AtomicBoolean(false)
    private val housekeepInFlight = AtomicBoolean(false)

    @JvmStatic
    fun main(args: Array<String>) {
        if (Looper.getMainLooper() == null) {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        }

        // 离线单图测试模式：app_process ... SkipAdDaemon --test-image /data/local/tmp/skipad/test.jpg
        if (args.size >= 2 && args[0] == "--test-image") {
            runOfflineImageTest(args[1])
            return
        }

        val mainLooper = Looper.getMainLooper()
        val mainThread = mainLooper.thread
        mainHandler = Handler(mainLooper)

        // 全局后台线程异常隔离墙：替换 app_process 默认的 KillApplicationHandler，
        // 防止第三方库（如 ML Kit 内部辅助 HandlerThread）偶发非致命异常直接杀死整个守护进程。
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            log("Uncaught exception on thread [${thread.name}]: ${throwable.javaClass.simpleName}: ${throwable.message}")
            if (thread === mainThread || throwable is OutOfMemoryError) {
                throwable.printStackTrace()
                System.exit(1)
            }
        }

        ensureBaseDir()
        lockOomScoreAdj()
        writePidFile()
        reloadConfig(force = true)

        log("=== SkipAdDaemon starting (pid=${Process.myPid()}, uid=${Process.myUid()}, enableOcr=${config.enableOcr}) ===")

        bridge = UiAutomationBridge(::log)
        if (!bridge.connect()) {
            log("FATAL: Cannot connect UiAutomation, exiting.")
            System.exit(1)
            return
        }

        detectScreenSize()
        log("Detected screen size: ${screenW}x${screenH}")

        // OCR 改为严格按需懒加载：启动阶段不初始化 ActivityThread/ML Kit/GPU 上下文，
        // 仅当 enableOcr=true 且控件树未能命中真实开屏时才按需初始化，并在空闲后自动释放。
        visualRecognizer = FourCornerVisualRecognizer(APP_PACKAGE, ::log)

        bridge.setOnAccessibilityEventListener { event ->
            onAccessibilityEvent(event)
        }

        // 纯事件驱动架构（零后台轮询定时器）：
        // 配置热更新与节点抓取改为在收到真实主屏窗口事件时按需懒检查，息屏与空闲期间 0 定时器唤醒。

        Runtime.getRuntime().addShutdownHook(Thread {
            log("Shutdown hook triggered, disconnecting UiAutomation...")
            cancelScheduledOcrRelease()
            visualRecognizer.close("shutdown")
            bridge.disconnect()
            File(DaemonPaths.PID_FILE).delete()
        })

        writeStatsFile()
        log("SkipAdDaemon is now live (event-driven, displayId=0 filter, lazy OCR=${config.enableOcr}).")
        Looper.loop()
    }

    private fun runOfflineImageTest(imagePath: String) {
        val bmp = android.graphics.BitmapFactory.decodeFile(imagePath)
        if (bmp == null) {
            println("TEST_ERROR: failed to decode bitmap $imagePath")
            System.exit(2)
            return
        }
        val rec = FourCornerVisualRecognizer(APP_PACKAGE) { println(it) }
        val ctx = rec.createAppContextForDaemon()
        if (!rec.init(ctx)) {
            println("TEST_ERROR: OCR init failed: ${rec.initError}")
            System.exit(3)
            return
        }
        val cfg = SkipConfig()
        val hit = rec.scanFourCorners(bmp, cfg)
        if (hit != null) {
            val nx = "%.3f".format(hit.screenRect.centerX().toFloat() / bmp.width)
            val ny = "%.3f".format(hit.screenRect.centerY().toFloat() / bmp.height)
            println("TEST_HIT: corner=${hit.corner.label} text='${hit.recognizedText}' rect=${hit.screenRect} center=(${hit.screenRect.centerX()},${hit.screenRect.centerY()}) norm=($nx,$ny) elapsed=${hit.elapsedMs}ms")
        } else {
            println("TEST_MISS: no skip button matched in 4 corners (image=${bmp.width}x${bmp.height})")
        }
        rec.close()
        bmp.recycle()
        System.exit(0)
    }

    private fun lockOomScoreAdj() {
        try {
            File("/proc/self/oom_score_adj").writeText("-900")
        } catch (_: Throwable) {
        }
    }

    private fun maybeTriggerHousekeep(now: Long) {
        if (now - lastConfigCheckMs < 2000L) return
        if (!housekeepInFlight.compareAndSet(false, true)) return
        worker.execute {
            try {
                reloadConfig(force = false)
                checkInspectRequest()
            } catch (t: Throwable) {
                log("Housekeep error: ${t.message}")
            } finally {
                housekeepInFlight.set(false)
            }
        }
    }

    private fun isTransientOverlay(pkg: String): Boolean {
        return pkg in TRANSIENT_SYSTEM_PACKAGES ||
            pkg.startsWith("com.xiaomi.subscreen") ||
            pkg.contains("inputmethod") ||
            pkg.contains("fcitx") ||
            pkg.startsWith("com.miui.accessibility")
    }

    private fun onAccessibilityEvent(event: AccessibilityEvent) {
        // 严格过滤非主屏事件（displayId != 0）：双屏背屏刷新直接丢弃，不改写前台会话也不触发配置检查
        if (!bridge.isEventFromDefaultDisplay(event)) return

        val now = System.currentTimeMillis()
        maybeTriggerHousekeep(now)

        val cfg = config
        if (!cfg.enabled) return

        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (pkg.isEmpty()) return

        val eventType = event.eventType

        // 用户开始在当前 App 内真实滚动内容 -> 说明已处于正常浏览状态，立刻关闭开屏扫描窗
        // 要求实际滚离顶部或有明显滚动位移，避免酷安等 App 底层 RecyclerView 初始化加载发出假滚动事件导致提前关窗
        if (eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED && pkg == currentPackage) {
            val realScroll = event.scrollY > 80 ||
                event.fromIndex > 0 ||
                kotlin.math.abs(event.scrollDeltaY) > 40
            if (realScroll && splashWindowUntilMs > now && now - enteredPackageAtMs >= SCROLL_GUARD_MIN_STAY_MS) {
                splashWindowUntilMs = 0L
                log("User scrolled in $pkg (y=${event.scrollY}, dy=${event.scrollDeltaY}, from=${event.fromIndex}) -> closed splash window early")
            }
            return
        }

        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != currentPackage) {
            // 排除系统音量条/输入法/悬浮通知/负一屏/安全中心/背屏中心等瞬态浮层，绝不改写当前主 App 会话
            if (isTransientOverlay(pkg)) {
                return
            }

            val prevPkg = currentPackage
            if (prevPkg.isNotEmpty() && prevPkg !in LAUNCHER_PACKAGES) {
                lastExitAtByPkg[prevPkg] = now
            }

            currentPackage = pkg
            enteredPackageAtMs = now
            val sid = ++currentSessionId
            sessionSkipped = false
            sessionPopupClosed = false

            if (pkg in LAUNCHER_PACKAGES || cfg.isPackageIgnored(pkg)) {
                splashWindowUntilMs = 0L
                return
            }

            // 非桌面来源且离开同一 App 不足 10 秒就切回（例如临时跳了一下授权/分享弹窗）-> 不重开 5.5 秒开屏窗
            val lastExit = lastExitAtByPkg[pkg] ?: 0L
            val awayMs = if (lastExit > 0L) now - lastExit else Long.MAX_VALUE
            val cameFromLauncher = prevPkg in LAUNCHER_PACKAGES || prevPkg.isEmpty()
            if (!cameFromLauncher && awayMs in 1L..REENTRY_COOLDOWN_MS) {
                splashWindowUntilMs = 0L
                log("Quick re-entry to $pkg (away=${awayMs}ms, from=$prevPkg) -> skip splash window")
                return
            }

            splashWindowUntilMs = now + cfg.splashWindowMs
            log("Enter app: $pkg (session=$sid, from=$prevPkg, splashWindow=${cfg.splashWindowMs}ms)")

            triggerTreeScan(pkg, sid, isWindowStateChanged = true)

            // 调度四角落离线 OCR 视觉兜底：仅当显式开启 enableOcr 且纯控件树未命中时按需懒加载触发
            if (cfg.enableOcr) {
                scheduleVisualFallback(pkg, sid, cfg.visualFallbackDelayMs)
                scheduleVisualFallback(pkg, sid, cfg.visualFallbackDelayMs + 850L)
                scheduleVisualFallback(pkg, sid, cfg.visualFallbackDelayMs + 1800L)
            }
            return
        }

        if (pkg != currentPackage || cfg.isPackageIgnored(pkg) || isTransientOverlay(pkg)) return

        val inSplash = now <= splashWindowUntilMs
        val isWindowChange = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (!inSplash && !isWindowChange) return

        if (now - lastSkipAtMs < cfg.postSkipCooldownMs) return
        if (now - lastScanAtMs < cfg.scanCooldownMs) return

        triggerTreeScan(pkg, currentSessionId, isWindowStateChanged = isWindowChange)
    }

    private fun triggerTreeScan(pkg: String, sid: Long, isWindowStateChanged: Boolean) {
        if (!scanInFlight.compareAndSet(false, true)) return
        worker.execute {
            try {
                val cfg = config
                if (!cfg.enabled || pkg != currentPackage || sid != currentSessionId) return@execute
                val now = System.currentTimeMillis()
                if (now - lastSkipAtMs < cfg.postSkipCooldownMs) return@execute
                lastScanAtMs = now

                val inSplash = now <= splashWindowUntilMs
                if (!inSplash && !isWindowStateChanged) return@execute

                val t0 = System.currentTimeMillis()
                val roots = bridge.getActiveWindowRoots(targetPackage = pkg)
                if (roots.isEmpty()) return@execute

                val match = SkipMatcher.findMatch(
                    roots = roots,
                    packageName = pkg,
                    inSplashWindow = inSplash,
                    splashAlreadySkipped = sessionSkipped,
                    popupAlreadyClosed = sessionPopupClosed,
                    screenW = screenW,
                    screenH = screenH,
                    config = cfg
                )

                if (match != null) {
                    val executed = executeMatch(match)
                    val latency = System.currentTimeMillis() - t0
                    if (executed) {
                        lastSkipAtMs = System.currentTimeMillis()
                        if (match.method == "popup_center_close") {
                            sessionPopupClosed = true
                            // 居中开屏弹窗关闭后直接收窗，避免残留时间窗内再扫
                            splashWindowUntilMs = 0L
                        } else if (match.method.startsWith("tree_")) {
                            sessionSkipped = true
                            // 开屏跳过完成后缩短剩余窗口至最多 2.5s（仅留给可能紧随其后的居中活动弹窗）
                            val cap = lastSkipAtMs + 2500L
                            if (splashWindowUntilMs > cap) splashWindowUntilMs = cap
                        }
                        totalSkips.incrementAndGet()
                        treeSkips.incrementAndGet()
                        recordSkipEvent(
                            SkipEventRecord(
                                timestampMs = lastSkipAtMs,
                                packageName = pkg,
                                method = match.method,
                                detail = match.detail,
                                latencyMs = latency,
                                clickX = match.bounds.centerX(),
                                clickY = match.bounds.centerY(),
                                viewId = match.viewId
                            )
                        )
                    }
                }
            } catch (t: Throwable) {
                log("Tree scan error ($pkg): ${t.message}")
            } finally {
                scanInFlight.set(false)
            }
        }
    }

    private fun ensurePkgContext(): android.content.Context? {
        if (pkgContextPrepared.get()) return cachedPkgContext
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                if (pkgContextPrepared.compareAndSet(false, true)) {
                    cachedPkgContext = visualRecognizer.createAppContextForDaemon()
                }
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                log("createAppContextForDaemon warning: ${cause.javaClass.simpleName}: ${cause.message}")
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(2500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return cachedPkgContext
    }

    private fun cancelScheduledOcrRelease() {
        synchronized(ocrReleaseLock) {
            ocrIdleReleaseFuture?.cancel(false)
            ocrIdleReleaseFuture = null
        }
    }

    private fun scheduleOcrIdleRelease(delayMs: Long) {
        synchronized(ocrReleaseLock) {
            ocrIdleReleaseFuture?.cancel(false)
            ocrIdleReleaseFuture = visualWorker.schedule({
                if (visualInFlight.get()) {
                    scheduleOcrIdleRelease(delayMs)
                    return@schedule
                }
                if (::visualRecognizer.isInitialized && visualRecognizer.isReady) {
                    visualRecognizer.close("idle ${delayMs / 1000L}s")
                    writeStatsFile()
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun scheduleVisualFallback(pkg: String, sid: Long, delayMs: Long) {
        visualWorker.schedule({
            if (!visualInFlight.compareAndSet(false, true)) return@schedule
            try {
                val cfg = config
                if (!cfg.enabled || !cfg.enableOcr) return@schedule
                if (pkg != currentPackage || sid != currentSessionId || sessionSkipped) return@schedule
                if (System.currentTimeMillis() > splashWindowUntilMs) return@schedule
                if (System.currentTimeMillis() - lastSkipAtMs < cfg.postSkipCooldownMs) return@schedule

                cancelScheduledOcrRelease()
                if (!visualRecognizer.isReady) {
                    val ctx = ensurePkgContext()
                    if (!visualRecognizer.init(ctx)) return@schedule
                    writeStatsFile()
                }

                val bmp = bridge.takeScreenshot() ?: return@schedule
                try {
                    if (bmp.width > 0 && bmp.height > 0) {
                        screenW = bmp.width
                        screenH = bmp.height
                    }
                    val hit = visualRecognizer.scanFourCorners(bmp, cfg)
                    if (hit != null && pkg == currentPackage && sid == currentSessionId && !sessionSkipped) {
                        val cx = hit.screenRect.centerX()
                        val cy = hit.screenRect.centerY()
                        if (bridge.injectTap(cx.toFloat(), cy.toFloat())) {
                            sessionSkipped = true
                            lastSkipAtMs = System.currentTimeMillis()
                            val cap = lastSkipAtMs + 2500L
                            if (splashWindowUntilMs > cap) splashWindowUntilMs = cap
                            totalSkips.incrementAndGet()
                            visualSkips.incrementAndGet()
                            recordSkipEvent(
                                SkipEventRecord(
                                    timestampMs = lastSkipAtMs,
                                    packageName = pkg,
                                    method = "visual_4corner_ocr",
                                    detail = "${hit.corner.label}:${hit.recognizedText}",
                                    latencyMs = hit.elapsedMs,
                                    clickX = cx,
                                    clickY = cy
                                )
                            )
                        }
                    }
                } finally {
                    bmp.recycle()
                    if (visualRecognizer.isReady) {
                        scheduleOcrIdleRelease(cfg.ocrIdleReleaseMs)
                    }
                }
            } catch (t: Throwable) {
                log("Visual fallback error ($pkg): ${t.message}")
            } finally {
                visualInFlight.set(false)
            }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun executeMatch(match: MatchResult): Boolean {
        if (match.useBack) {
            return bridge.performBack()
        }
        val cx = match.bounds.centerX().toFloat()
        val cy = match.bounds.centerY().toFloat()

        if (!match.preferGesture && match.node != null) {
            val clicked = try {
                match.node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (_: Throwable) {
                false
            }
            if (clicked) return true
        }
        // 节点点击失败或策略要求手势点击时，直接走底层 InputManager 注入真实触摸
        return if (cx > 0f && cy > 0f) bridge.injectTap(cx, cy) else false
    }

    private fun detectScreenSize() {
        val displaySize = bridge.getDefaultDisplaySize()
        if (displaySize != null) {
            screenW = displaySize.first
            screenH = displaySize.second
            return
        }
        val shot = bridge.takeScreenshot()
        if (shot != null) {
            screenW = shot.width
            screenH = shot.height
            shot.recycle()
        }
    }

    private fun checkInspectRequest() {
        val req = File(DaemonPaths.INSPECT_REQ_FILE)
        if (!req.exists()) return
        req.delete()
        try {
            val roots = bridge.getActiveWindowRoots()
            val arr = JSONArray()
            val list = ArrayList<AccessibilityNodeInfo>(128)
            fun walk(n: AccessibilityNodeInfo?, d: Int) {
                if (n == null || d > 20 || list.size >= 160) return
                if (!n.isVisibleToUser) return
                list.add(n)
                val cnt = try { n.childCount } catch (_: Throwable) { 0 }
                for (i in 0 until cnt) walk(try { n.getChild(i) } catch (_: Throwable) { null }, d + 1)
            }
            roots.forEach { walk(it, 0) }
            for (n in list) {
                val rect = Rect().also { n.getBoundsInScreen(it) }
                val text = n.text?.toString().orEmpty()
                val desc = n.contentDescription?.toString().orEmpty()
                val rid = n.viewIdResourceName.orEmpty()
                if (text.isEmpty() && desc.isEmpty() && rid.isEmpty()) continue
                val corner = FourCornerGeometry.detectCorner(rect, screenW, screenH)?.label ?: ""
                arr.put(JSONObject().apply {
                    put("pkg", n.packageName?.toString().orEmpty())
                    put("text", text)
                    put("desc", desc)
                    put("id", rid)
                    put("clickable", n.isClickable)
                    put("bounds", "[${rect.left},${rect.top}][${rect.right},${rect.bottom}]")
                    put("corner", corner)
                })
            }
            val out = JSONObject().apply {
                put("ts", System.currentTimeMillis())
                put("currentPackage", currentPackage)
                put("screen", "${screenW}x${screenH}")
                put("nodes", arr)
            }
            File(DaemonPaths.INSPECT_OUT_FILE).writeText(out.toString(2), Charsets.UTF_8)
            chmodWorldReadable(DaemonPaths.INSPECT_OUT_FILE)
            log("Inspected ${arr.length()} nodes for $currentPackage")
        } catch (t: Throwable) {
            log("Inspect failed: ${t.message}")
        }
    }

    private fun reloadConfig(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastConfigCheckMs < 1500L) return
        lastConfigCheckMs = now
        val file = File(DaemonPaths.CONFIG_FILE)
        if (!file.exists()) {
            file.writeText(config.toJsonString(), Charsets.UTF_8)
            chmodWorldReadable(DaemonPaths.CONFIG_FILE)
            lastConfigMtime = file.lastModified()
            return
        }
        val mtime = file.lastModified()
        if (force || mtime != lastConfigMtime) {
            val prevOcrEnabled = config.enableOcr
            val raw = try { file.readText(Charsets.UTF_8) } catch (_: Throwable) { "" }
            config = if (raw.isNotBlank()) {
                try { SkipConfig.fromJsonString(raw) } catch (_: Throwable) { SkipConfig() }
            } else {
                SkipConfig()
            }
            // 旧版 config.json 缺少 enableOcr 字段时补全最新配置键（保留用户原有规则与白名单），方便直接查看与手改
            if (raw.isNotBlank() && !raw.contains("\"enableOcr\"")) {
                try {
                    file.writeText(config.toJsonString(), Charsets.UTF_8)
                    chmodWorldReadable(DaemonPaths.CONFIG_FILE)
                } catch (_: Throwable) {
                }
            }
            lastConfigMtime = file.lastModified()
            log(
                "Config reloaded (enabled=${config.enabled}, splashWindow=${config.splashWindowMs}ms, " +
                    "enableOcr=${config.enableOcr}, ocrIdleRelease=${config.ocrIdleReleaseMs}ms, " +
                    "builtinIgnore=${config.useBuiltinIgnoreList}, targetOnly=${config.targetOnlyMode}, rules=${config.customRules.size})"
            )
            if (!config.enableOcr && ::visualRecognizer.isInitialized) {
                cancelScheduledOcrRelease()
                if (visualRecognizer.isReady) {
                    visualWorker.execute {
                        visualRecognizer.close("config disabled")
                        writeStatsFile()
                    }
                } else if (!force && prevOcrEnabled) {
                    writeStatsFile()
                }
            } else if (!force && prevOcrEnabled != config.enableOcr) {
                writeStatsFile()
            }
        }
    }

    private fun recordSkipEvent(ev: SkipEventRecord) {
        lastSkipSummary.set(ev.timestampMs)
        val idTag = if (ev.viewId.isNotEmpty()) " id=${ev.viewId.substringAfterLast('/')}" else ""
        lastSkipText = "${ev.packageName} [${ev.method}] ${ev.detail}$idTag (${ev.latencyMs}ms @ ${ev.clickX},${ev.clickY})"
        log("SKIPPED -> $lastSkipText")
        try {
            val f = File(DaemonPaths.EVENTS_FILE)
            val created = !f.exists()
            FileWriter(f, true).use { fw ->
                fw.append(ev.toJsonLine()).append('\n')
            }
            if (created) chmodWorldReadable(DaemonPaths.EVENTS_FILE)
        } catch (_: Throwable) {
        }
        writeStatsFile()
    }

    private fun writeStatsFile() {
        try {
            val obj = JSONObject().apply {
                put("pid", Process.myPid())
                put("startedAtMs", startedAtMs)
                put("updatedAtMs", System.currentTimeMillis())
                put("screen", "${screenW}x${screenH}")
                put("totalSkips", totalSkips.get())
                put("treeSkips", treeSkips.get())
                put("visualSkips", visualSkips.get())
                put("ocrEnabled", config.enableOcr)
                put("ocrReady", if (::visualRecognizer.isInitialized) visualRecognizer.isReady else false)
                put("ocrError", if (::visualRecognizer.isInitialized) visualRecognizer.initError ?: "" else "")
                put("lastSkip", lastSkipText)
                put("currentPackage", currentPackage)
            }
            File(DaemonPaths.STATS_FILE).writeText(obj.toString(2), Charsets.UTF_8)
            chmodWorldReadable(DaemonPaths.STATS_FILE)
        } catch (_: Throwable) {
        }
    }

    private fun ensureBaseDir() {
        val dir = File(DaemonPaths.BASE_DIR)
        if (!dir.exists()) dir.mkdirs()
        chmod(DaemonPaths.BASE_DIR, 493) // 0755
    }

    private fun writePidFile() {
        File(DaemonPaths.PID_FILE).writeText(Process.myPid().toString(), Charsets.UTF_8)
        chmodWorldReadable(DaemonPaths.PID_FILE)
    }

    private fun log(msg: String) {
        val line = "${timeFmt.format(Date())} $msg"
        println(line)
        synchronized(logLock) {
            try {
                val f = File(DaemonPaths.LOG_FILE)
                var needChmod = !f.exists()
                if (f.exists() && f.length() >= MAX_LOG_BYTES) {
                    val old = File(DaemonPaths.LOG_OLD_FILE)
                    if (old.exists()) old.delete()
                    if (!f.renameTo(old)) {
                        f.writeText("")
                    } else {
                        chmodWorldReadable(DaemonPaths.LOG_OLD_FILE)
                    }
                    needChmod = true
                }
                FileWriter(f, true).use { it.append(line).append('\n') }
                if (needChmod) {
                    chmodWorldReadable(DaemonPaths.LOG_FILE)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun chmodWorldReadable(path: String) = chmod(path, 420) // 0644

    private fun chmod(path: String, mode: Int) {
        try {
            Os.chmod(path, mode)
        } catch (_: Throwable) {
        }
    }
}
