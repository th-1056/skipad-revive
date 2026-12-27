package com.skipad.revive.daemon

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.sdkinternal.MlKitContext
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.skipad.revive.shared.SkipConfig
import java.util.concurrent.TimeUnit

data class VisualMatchResult(
    val corner: ScreenCorner,
    val recognizedText: String,
    val screenRect: Rect,
    val elapsedMs: Long
)

/**
 * 四角落离线视觉兜底识别器。
 * 当某些开屏广告使用自绘 Canvas / 游戏视图 / 隐藏无障碍节点导致控件树读不到“跳过”时，
 * 截取屏幕并裁出左上、右上、左下、右下四个角落，拼成一张紧凑的 2x2 小图，
 * 仅调用一次本地离线中英文 OCR，即可在几十毫秒内覆盖全部四个角并将命中框精确还原回全屏坐标。
 */
class FourCornerVisualRecognizer(
    private val appPackageName: String,
    private val logger: (String) -> Unit
) {
    @Volatile
    var isReady: Boolean = false
        private set

    @Volatile
    var initError: String? = null
        private set

    @Volatile
    private var recognizer: TextRecognizer? = null
    @Volatile
    private var mlKitInitialized: Boolean = false
    private val lifecycleLock = Any()

    /**
     * 按需懒加载离线 ML Kit OCR。
     * 必须在主线程（Looper.getMainLooper()）上准备 PackageContext，随后初始化 TextRecognizer；
     * 支持空闲释放后的重复按需初始化。
     */
    fun init(appContext: Context? = null): Boolean = synchronized(lifecycleLock) {
        if (isReady && recognizer != null) return true
        return try {
            val ctx = appContext ?: createAppContextForDaemon()
            if (!mlKitInitialized) {
                MlKitContext.initializeIfNeeded(ctx)
                mlKitInitialized = true
            }
            recognizer = TextRecognition.getClient(
                ChineseTextRecognizerOptions.Builder().build()
            )
            isReady = true
            initError = null
            logger("FourCornerVisualRecognizer lazy-initialized (offline Chinese+Latin ML Kit OCR ready)")
            true
        } catch (t: Throwable) {
            val root = unwrapCause(t)
            isReady = false
            initError = "${root.javaClass.simpleName}: ${root.message}"
            logger("FourCornerVisualRecognizer init failed (tree engine unaffected): $initError")
            root.printStackTrace()
            false
        }
    }

    private fun unwrapCause(t: Throwable): Throwable {
        var cur: Throwable = t
        while (cur.cause != null && cur.cause !== cur &&
            (cur is java.lang.reflect.InvocationTargetException || cur.message == null)
        ) {
            cur = cur.cause!!
        }
        return cur
    }

    /**
     * 在 Root app_process 主线程中通过 ActivityThread 获取本应用的 PackageContext，
     * 以便 ML Kit 读取 APK 内打包的离线模型资源与 native 库。
     */
    fun createAppContextForDaemon(): Context {
        val atClass = Class.forName("android.app.ActivityThread")
        val currentMethod = atClass.getDeclaredMethod("currentActivityThread").apply { isAccessible = true }
        var at = currentMethod.invoke(null)
        if (at == null) {
            val systemMain = atClass.getDeclaredMethod("systemMain").apply { isAccessible = true }
            at = systemMain.invoke(null)
        }
        val getSysCtx = atClass.getDeclaredMethod("getSystemContext").apply { isAccessible = true }
        val sysCtx = getSysCtx.invoke(at) as Context
        val rawPkgCtx = sysCtx.createPackageContext(
            appPackageName,
            Context.CONTEXT_IGNORE_SECURITY or Context.CONTEXT_INCLUDE_CODE
        )
        // 关键修复（Direct Boot / FBE 锁屏期防崩溃）：
        // 手机重启后首次输入锁屏密码前，凭据加密区（CE: /data/user/0/）不可读写，
        // 若直接传 CE Context，ML Kit 后台统计线程调用 SharedPrefManager.getMlSdkInstanceId()
        // 会抛出 IllegalStateException 并触发 KillApplicationHandler 杀死整个 app_process。
        // 切换到设备加密区（DE: /data/user_de/0/），并附加内存级 SharedPreferences 兜底，彻底免疫 FBE 锁屏崩溃。
        val dePkgCtx = rawPkgCtx.createDeviceProtectedStorageContext() ?: rawPkgCtx
        val memPrefs = java.util.concurrent.ConcurrentHashMap<String, InMemorySharedPreferences>()
        return object : android.content.ContextWrapper(dePkgCtx) {
            override fun getApplicationContext(): Context = this
            override fun isDeviceProtectedStorage(): Boolean = true
            override fun createDeviceProtectedStorageContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                val key = name ?: "default"
                return try {
                    super.getSharedPreferences(key, mode)
                } catch (_: Throwable) {
                    memPrefs.getOrPut(key) { InMemorySharedPreferences() }
                }
            }
        }
    }

    /**
     * 纯内存级 SharedPreferences 兜底实现，确保极端情况下（例如 DE 目录权限受限或早期启动阶段）
     * ML Kit 读写实例 ID 永不抛出异常、零磁盘唤醒。
     */
    private class InMemorySharedPreferences : SharedPreferences {
        private val map = java.util.concurrent.ConcurrentHashMap<String, Any>()

        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = key != null && map.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { if (key != null) pending[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?): SharedPreferences.Editor = apply { if (key != null) pending[key] = null }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) map.clear()
                for ((k, v) in pending) {
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    /**
     * 对整屏截图执行四角落拼接 OCR 识别。
     * 注意：调用方负责决定是否回收传入的 fullScreen Bitmap。
     */
    fun scanFourCorners(fullScreen: Bitmap, config: SkipConfig): VisualMatchResult? {
        val client = recognizer ?: return null
        val startMs = System.currentTimeMillis()
        val screenW = fullScreen.width
        val screenH = fullScreen.height
        if (screenW < 200 || screenH < 200) return null

        val crops = FourCornerGeometry.cornerCropRects(screenW, screenH)
        // 使用 0.85 倍缩放：在保持单次推理低延迟（~80ms）的同时，确保白底灰字圆形“跳过”等低对比度小字清晰可辨
        val scale = if (screenW >= 1000) 0.85f else 1.0f
        val tileW = (crops.maxOf { it.second.width() } * scale).toInt().coerceAtLeast(64)
        val tileH = (crops.maxOf { it.second.height() } * scale).toInt().coerceAtLeast(64)
        val gap = 24

        // 2x2 拼接布局：
        // [0] TOP_RIGHT     [1] BOTTOM_RIGHT
        // [2] TOP_LEFT      [3] BOTTOM_LEFT
        val compositeW = tileW * 2 + gap * 3
        val compositeH = tileH * 2 + gap * 3
        val composite = Bitmap.createBitmap(compositeW, compositeH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(composite)
        canvas.drawColor(Color.BLACK)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)

        data class TileMapping(
            val corner: ScreenCorner,
            val srcRect: Rect,
            val dstRect: Rect
        )

        val mappings = ArrayList<TileMapping>(4)
        val positions = listOf(
            gap to gap,
            gap * 2 + tileW to gap,
            gap to gap * 2 + tileH,
            gap * 2 + tileW to gap * 2 + tileH
        )

        for (i in crops.indices) {
            val (corner, srcRect) = crops[i]
            val (dx, dy) = positions[i]
            val scaledW = (srcRect.width() * scale).toInt().coerceAtLeast(1)
            val scaledH = (srcRect.height() * scale).toInt().coerceAtLeast(1)
            val dstRect = Rect(dx, dy, dx + scaledW, dy + scaledH)
            canvas.drawBitmap(fullScreen, srcRect, dstRect, paint)
            mappings.add(TileMapping(corner, srcRect, dstRect))
        }

        return try {
            val image = InputImage.fromBitmap(composite, 0)
            val visionText = Tasks.await(client.process(image), 1200L, TimeUnit.MILLISECONDS)

            for (block in visionText.textBlocks) {
                for (line in block.lines) {
                    val lineText = line.text.trim()
                    val lineBox = line.boundingBox

                    // 1. 优先整行匹配（如 "跳过"、"5s|跳过"、"3s 跳过广告"）
                    var hitText: String? = null
                    var hitBox: Rect? = null
                    if (lineBox != null && SkipMatcher.isMatchSkipText(lineText, config)) {
                        hitText = lineText
                        hitBox = lineBox
                    } else {
                        // 2. 词级（element）精细匹配：解决酷安等开屏把圆形“跳过”直接叠在背景大字（如“大额红包”）旁导致的整行粘连
                        for (el in line.elements) {
                            val elText = el.text.trim()
                            val elBox = el.boundingBox ?: continue
                            if (SkipMatcher.isMatchSkipText(elText, config)) {
                                hitText = elText
                                hitBox = elBox
                                break
                            }
                            // 极端粘连兜底：单个 token 末尾直接粘着“跳过”（如 "红包跳过"）且不属于负向词时，取其右半部分作为按钮框
                            val cleanEl = elText.replace(" ", "")
                            if (cleanEl.endsWith("跳过") && cleanEl.length in 3..6 &&
                                config.negativeKeywords.none { cleanEl.contains(it, ignoreCase = true) }
                            ) {
                                val skipWidth = (elBox.width() * (2f / cleanEl.length)).toInt().coerceAtLeast(16)
                                hitText = "跳过(拆词:$elText)"
                                hitBox = Rect((elBox.right - skipWidth).coerceAtLeast(elBox.left), elBox.top, elBox.right, elBox.bottom)
                                break
                            }
                        }
                    }

                    val box = hitBox ?: continue
                    val matchedText = hitText ?: continue

                    // 根据中心点反查所属角落，再线性映射回原屏绝对坐标
                    val cx = box.centerX()
                    val cy = box.centerY()
                    val mapping = mappings.firstOrNull { it.dstRect.contains(cx, cy) } ?: continue

                    val invScale = 1f / scale
                    val origLeft = mapping.srcRect.left + ((box.left - mapping.dstRect.left) * invScale).toInt()
                    val origTop = mapping.srcRect.top + ((box.top - mapping.dstRect.top) * invScale).toInt()
                    val origRight = mapping.srcRect.left + ((box.right - mapping.dstRect.left) * invScale).toInt()
                    val origBottom = mapping.srcRect.top + ((box.bottom - mapping.dstRect.top) * invScale).toInt()

                    val screenRect = Rect(
                        origLeft.coerceIn(0, screenW - 1),
                        origTop.coerceIn(0, screenH - 1),
                        origRight.coerceIn(1, screenW),
                        origBottom.coerceIn(1, screenH)
                    )
                    if (screenRect.width() >= 12 && screenRect.height() >= 12) {
                        val elapsed = System.currentTimeMillis() - startMs
                        return VisualMatchResult(
                            corner = mapping.corner,
                            recognizedText = matchedText,
                            screenRect = screenRect,
                            elapsedMs = elapsed
                        )
                    }
                }
            }
            null
        } catch (t: Throwable) {
            logger("4-corner OCR scan error: ${t.javaClass.simpleName}: ${t.message}")
            null
        } finally {
            composite.recycle()
        }
    }

    fun close(reason: String? = null) = synchronized(lifecycleLock) {
        val hadClient = recognizer != null || isReady
        try {
            recognizer?.close()
        } catch (_: Throwable) {
        }
        recognizer = null
        isReady = false
        if (hadClient && !reason.isNullOrBlank()) {
            logger("FourCornerVisualRecognizer released ($reason)")
        }
    }
}
