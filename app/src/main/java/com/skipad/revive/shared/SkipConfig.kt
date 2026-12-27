package com.skipad.revive.shared

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object DaemonPaths {
    const val BASE_DIR = "/data/local/tmp/skipad"
    const val CONFIG_FILE = "$BASE_DIR/config.json"
    const val PID_FILE = "$BASE_DIR/daemon.pid"
    const val LOG_FILE = "$BASE_DIR/daemon.log"
    const val LOG_OLD_FILE = "$BASE_DIR/daemon.log.old"
    const val STATS_FILE = "$BASE_DIR/stats.json"
    const val EVENTS_FILE = "$BASE_DIR/events.jsonl"
    const val INSPECT_REQ_FILE = "$BASE_DIR/inspect.req"
    const val INSPECT_OUT_FILE = "$BASE_DIR/inspect.json"
    const val STOPPED_FLAG_FILE = "$BASE_DIR/daemon.stopped"
}

data class CustomRule(
    val packageName: String,
    val anchor: String,
    val action: String,
    val useBack: Boolean = false,
    val enabled: Boolean = true,
    val note: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("packageName", packageName)
        put("anchor", anchor)
        put("action", action)
        put("useBack", useBack)
        put("enabled", enabled)
        put("note", note)
    }

    companion object {
        fun fromJson(obj: JSONObject): CustomRule = CustomRule(
            packageName = obj.optString("packageName", "").trim(),
            anchor = obj.optString("anchor", "").trim(),
            action = obj.optString("action", "").trim(),
            useBack = obj.optBoolean("useBack", false),
            enabled = obj.optBoolean("enabled", true),
            note = obj.optString("note", "")
        )
    }
}

data class SkipConfig(
    val enabled: Boolean = true,
    val splashWindowMs: Long = 5500L,
    val scanCooldownMs: Long = 70L,
    val postSkipCooldownMs: Long = 1600L,
    val maxTextLength: Int = 12,
    val maxDescLength: Int = 16,
    val enableCornerIdHeuristic: Boolean = true,
    val enableTeenPopupSkip: Boolean = true,
    // 默认关闭常驻 OCR，纯控件树模式常驻内存压至 20~30 MB；开启后亦走按需懒加载 + 空闲释放
    val enableOcr: Boolean = false,
    val enableFourCornerVisualFallback: Boolean = enableOcr,
    val visualFallbackDelayMs: Long = 450L,
    val ocrIdleReleaseMs: Long = 30_000L,
    val preferGestureClick: Boolean = false,
    val useBuiltinIgnoreList: Boolean = true,
    val targetOnlyMode: Boolean = false,
    val targetPackages: Set<String> = emptySet(),
    val keywords: List<String> = DEFAULT_KEYWORDS,
    val negativeKeywords: List<String> = DEFAULT_NEGATIVE_KEYWORDS,
    val whitelistPackages: Set<String> = DEFAULT_WHITELIST,
    val forceGesturePackages: Set<String> = emptySet(),
    val customRules: List<CustomRule> = emptyList()
) {
    /**
     * 判断指定包名是否应被跳过扫描：
     * - 背屏相关包名（com.xiaomi.subscreen*）始终忽略；
     * - 白名单模式（targetOnlyMode=true）下仅扫描 targetPackages 中的应用；
     * - 常规模式下忽略用户白名单（whitelistPackages）以及内置默认跳过名单（useBuiltinIgnoreList=true）。
     */
    fun isPackageIgnored(pkg: String): Boolean {
        if (pkg.isEmpty()) return true
        if (pkg.startsWith("com.xiaomi.subscreen")) return true
        if (targetOnlyMode) {
            return pkg !in targetPackages
        }
        if (pkg in whitelistPackages) return true
        if (useBuiltinIgnoreList && pkg in BUILTIN_IGNORE_PACKAGES) return true
        return false
    }

    fun toJsonString(): String {
        val root = JSONObject().apply {
            put("enabled", enabled)
            put("splashWindowMs", splashWindowMs)
            put("scanCooldownMs", scanCooldownMs)
            put("postSkipCooldownMs", postSkipCooldownMs)
            put("maxTextLength", maxTextLength)
            put("maxDescLength", maxDescLength)
            put("enableCornerIdHeuristic", enableCornerIdHeuristic)
            put("enableTeenPopupSkip", enableTeenPopupSkip)
            put("enableOcr", enableOcr)
            put("enableFourCornerVisualFallback", enableOcr)
            put("visualFallbackDelayMs", visualFallbackDelayMs)
            put("ocrIdleReleaseMs", ocrIdleReleaseMs)
            put("preferGestureClick", preferGestureClick)
            put("useBuiltinIgnoreList", useBuiltinIgnoreList)
            put("targetOnlyMode", targetOnlyMode)
            put("targetPackages", JSONArray(targetPackages.sorted()))
            put("keywords", JSONArray(keywords))
            put("negativeKeywords", JSONArray(negativeKeywords))
            put("whitelistPackages", JSONArray(whitelistPackages.sorted()))
            put("forceGesturePackages", JSONArray(forceGesturePackages.sorted()))
            put("customRules", JSONArray().apply {
                customRules.forEach { put(it.toJson()) }
            })
        }
        return root.toString(2)
    }

    companion object {
        val DEFAULT_KEYWORDS = listOf(
            "跳过",
            "跳过广告",
            "关闭广告",
            "跳过开屏",
            "关闭开屏",
            "skip"
        )

        val DEFAULT_NEGATIVE_KEYWORDS = listOf(
            "跳过此步",
            "跳过引导",
            "跳过设置",
            "跳过登录",
            "跳过绑定",
            "跳过验证",
            "跳过片头",
            "跳过片尾",
            "跳过章节",
            "跳过更新",
            "跳过检查",
            "不跳过",
            "免此广告",
            "免广告",
            "会员免",
            "跳转至详情",
            "开启详情",
            "点击查看",
            "立即查看"
        )

        // 内置默认跳过名单（含双屏背屏、系统 UI/桌面/安全中心/商店、Root/代理/银行/无开屏工具，旧 config.json 升级后自动生效）
        val BUILTIN_IGNORE_PACKAGES = setOf(
            "com.skipad.revive",
            "android",
            "com.xiaomi.subscreencenter",
            "com.android.systemui",
            "miui.systemui.plugin",
            "com.miui.personalassistant",
            "com.miui.home",
            "com.android.launcher",
            "com.android.launcher3",
            "com.google.android.apps.nexuslauncher",
            "com.miui.securitycenter",
            "com.miui.securitycore",
            "com.lbe.security.miui",
            "com.android.settings",
            "com.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.miui.packageinstaller",
            "com.android.intentresolver",
            "com.android.shell",
            "com.android.vending",
            "com.xiaomi.market",
            "com.android.thememanager",
            "com.miui.gallery",
            "com.miui.camera",
            "com.android.camera",
            "com.android.deskclock",
            "com.android.contacts",
            "com.android.mms",
            "com.android.incallui",
            "com.android.dialer",
            "com.android.calendar",
            "com.android.fileexplorer",
            "com.xiaomi.xmsf",
            "com.google.android.gms",
            "com.google.android.gsf",
            "com.google.android.googlequicksearchbox",
            "com.android.quicksearchbox",
            "com.google.android.apps.photos",
            "com.google.android.apps.antigravity",
            "com.android.chrome",
            "com.sukisu.ultra",
            "com.resukisu.resukisu",
            "com.follow.clash",
            "gr.nikolasspyr.integritycheck",
            "com.chunqiunativecheck",
            "dev.izumi.appopsnext",
            "com.google.android.inputmethod.latin",
            "com.sohu.inputmethod.sogou",
            "com.sohu.inputmethod.sogou.xiaomi",
            "com.baidu.input",
            "com.baidu.input_mi",
            "org.fcitx.fcitx5.android",
            "com.tencent.mm",
            "com.tencent.mobileqq",
            "com.eg.android.AlipayGphone",
            "com.chinamworld.bocmbci",
            "com.azure.authenticator"
        )

        // Default packages written into new config.json whitelistPackages
        val DEFAULT_WHITELIST = BUILTIN_IGNORE_PACKAGES

        fun fromJsonString(raw: String): SkipConfig {
            val obj = JSONObject(raw)
            val kw = obj.optJSONArray("keywords")?.toStringList() ?: DEFAULT_KEYWORDS
            val neg = obj.optJSONArray("negativeKeywords")?.toStringList() ?: DEFAULT_NEGATIVE_KEYWORDS
            val wl = obj.optJSONArray("whitelistPackages")?.toStringList()?.toSet() ?: DEFAULT_WHITELIST
            val tp = obj.optJSONArray("targetPackages")?.toStringList()?.toSet() ?: emptySet()
            val fg = obj.optJSONArray("forceGesturePackages")?.toStringList()?.toSet() ?: emptySet()
            val rulesArr = obj.optJSONArray("customRules")
            val rules = mutableListOf<CustomRule>()
            if (rulesArr != null) {
                for (i in 0 until rulesArr.length()) {
                    val item = rulesArr.optJSONObject(i) ?: continue
                    val parsed = CustomRule.fromJson(item)
                    if (parsed.packageName.isNotEmpty() && parsed.anchor.isNotEmpty()) {
                        rules.add(parsed)
                    }
                }
            }
            // 以 enableOcr 作为 OCR 主开关；旧配置缺少该字段时默认关闭，确保升级后立即进入低内存纯控件树模式
            val enableOcr = if (obj.has("enableOcr")) {
                obj.optBoolean("enableOcr", false)
            } else {
                false
            }
            return SkipConfig(
                enabled = obj.optBoolean("enabled", true),
                splashWindowMs = obj.optLong("splashWindowMs", 5500L).coerceIn(1500L, 15000L),
                scanCooldownMs = obj.optLong("scanCooldownMs", 70L).coerceIn(30L, 500L),
                postSkipCooldownMs = obj.optLong("postSkipCooldownMs", 1600L).coerceIn(500L, 6000L),
                maxTextLength = obj.optInt("maxTextLength", 12).coerceIn(4, 32),
                maxDescLength = obj.optInt("maxDescLength", 16).coerceIn(4, 48),
                enableCornerIdHeuristic = obj.optBoolean("enableCornerIdHeuristic", true),
                enableTeenPopupSkip = obj.optBoolean("enableTeenPopupSkip", true),
                enableOcr = enableOcr,
                enableFourCornerVisualFallback = enableOcr,
                visualFallbackDelayMs = obj.optLong("visualFallbackDelayMs", 450L).coerceIn(150L, 2500L),
                ocrIdleReleaseMs = obj.optLong("ocrIdleReleaseMs", 30_000L).coerceIn(5_000L, 300_000L),
                preferGestureClick = obj.optBoolean("preferGestureClick", false),
                useBuiltinIgnoreList = obj.optBoolean("useBuiltinIgnoreList", true),
                targetOnlyMode = obj.optBoolean("targetOnlyMode", false),
                targetPackages = tp,
                keywords = kw,
                negativeKeywords = neg,
                whitelistPackages = wl,
                forceGesturePackages = fg,
                customRules = rules
            )
        }

        fun loadFromFile(file: File): SkipConfig {
            return try {
                if (file.exists()) fromJsonString(file.readText(Charsets.UTF_8)) else SkipConfig()
            } catch (_: Throwable) {
                SkipConfig()
            }
        }

        private fun JSONArray.toStringList(): List<String> {
            val out = ArrayList<String>(length())
            for (i in 0 until length()) {
                val s = optString(i, "").trim()
                if (s.isNotEmpty()) out.add(s)
            }
            return out
        }
    }
}

data class SkipEventRecord(
    val timestampMs: Long,
    val packageName: String,
    val method: String,
    val detail: String,
    val latencyMs: Long,
    val clickX: Int,
    val clickY: Int,
    val viewId: String = ""
) {
    fun toJsonLine(): String = JSONObject().apply {
        put("ts", timestampMs)
        put("pkg", packageName)
        put("method", method)
        put("detail", detail)
        put("latencyMs", latencyMs)
        put("x", clickX)
        put("y", clickY)
        if (viewId.isNotEmpty()) put("viewId", viewId)
    }.toString()

    companion object {
        fun fromJsonLine(line: String): SkipEventRecord? = try {
            val o = JSONObject(line)
            SkipEventRecord(
                timestampMs = o.optLong("ts"),
                packageName = o.optString("pkg"),
                method = o.optString("method"),
                detail = o.optString("detail"),
                latencyMs = o.optLong("latencyMs"),
                clickX = o.optInt("x"),
                clickY = o.optInt("y"),
                viewId = o.optString("viewId", "")
            )
        } catch (_: Throwable) {
            null
        }
    }
}
