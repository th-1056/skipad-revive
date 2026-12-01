package com.skipad.revive.daemon

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.skipad.revive.shared.CustomRule
import com.skipad.revive.shared.SkipConfig

data class MatchResult(
    val node: AccessibilityNodeInfo?,
    val bounds: Rect,
    val method: String,
    val detail: String,
    val useBack: Boolean = false,
    val preferGesture: Boolean = false,
    val viewId: String = ""
)

/**
 * 零规则实时控件树匹配器（融合李跳跳逆序剪枝思想 + 四角落几何启发式 + 联合条件弹窗规则）。
 */
object SkipMatcher {

    private const val MAX_TRAVERSAL_NODES = 420
    private const val MAX_TRAVERSAL_DEPTH = 26

    // 匹配标准开屏跳过文本（支持前后附带倒计时数字、括号、竖线或 s/秒，例如 "3s 跳过"、"跳过 5"、"跳过|3s"、"Skip Ad"）
    private val SPLASH_SKIP_REGEX = Regex(
        pattern = """^[\s\(\[（【|·•]*(\d{1,2}\s*[sS秒]?\s*[\|｜·•]?\s*)?(跳过广告|关闭广告|跳过开屏|关闭开屏|跳过|skip(\s*ad)?)(\s*[\|｜·•]?\s*\d{1,2}\s*[sS秒]?)?[\s\)\]）】|·•×xX>»]*$""",
        option = RegexOption.IGNORE_CASE
    )

    // 严格倒计时格式：必须明确带秒单位（如 "5s"、"4秒"），彻底禁止匹配不带单位的裸数字（防止误点评论数/点赞数/标签页角标）
    private val STRICT_COUNTDOWN_REGEX = Regex("""^[1-9]\s*[sS秒]$""")

    // 常见开屏广告跳过按钮的 View ID 词根（结合四角落几何约束可显著降低误判）
    private val SKIP_VIEW_ID_TOKENS = listOf(
        "tt_splash_skip",
        "ksad_splash_skip",
        "splash_skip",
        "ad_skip",
        "skip_ad",
        "skip_view",
        "skip_btn",
        "btn_skip",
        "tv_skip",
        "iv_skip",
        "splash_close",
        "ad_close",
        "close_ad",
        "countdown_skip",
        "skip_container"
    )

    private val TEEN_ANCHORS = listOf("青少年模式", "未成年人模式", "儿童模式")
    private val TEEN_ACTIONS = listOf("我知道了", "知道了", "暂不开启", "关闭", "以后再说", "取消")

    // 居中开屏弹窗底部的圆形 × 关闭按钮常见描述与 ID 词根（淘宝/京东/航旅纵横等）
    private val POPUP_CLOSE_LABELS = setOf("关闭", "关闭弹窗", "关闭广告", "close", "×", "✕", "✖", "x")
    private val POPUP_CLOSE_ID_TOKENS = listOf(
        "dialog_close",
        "popup_close",
        "pop_close",
        "ad_close",
        "close_btn",
        "btn_close",
        "iv_close",
        "img_close",
        "close_icon",
        "close_iv",
        "dismiss"
    )

    private val BOUNDS_REGEX = Regex("""^\[\s*(\d+)\s*,\s*(\d+)\s*\]\s*\[\s*(\d+)\s*,\s*(\d+)\s*\]$""")

    /**
     * 对一组窗口根节点执行匹配。
     * @param inSplashWindow 是否处于刚进入该 App 的开屏时间窗内
     * @param splashAlreadySkipped 本次会话是否已完成过一次开屏跳过（完成后不再重复触发开屏规则）
     * @param popupAlreadyClosed 本次会话是否已关闭过一次居中活动弹窗（防止重复误点）
     */
    fun findMatch(
        roots: List<AccessibilityNodeInfo>,
        packageName: String,
        inSplashWindow: Boolean,
        splashAlreadySkipped: Boolean,
        popupAlreadyClosed: Boolean,
        screenW: Int,
        screenH: Int,
        config: SkipConfig
    ): MatchResult? {
        if (roots.isEmpty()) return null

        // 1. 先按逆序 DFS 收集有效可见节点列表（广告遮罩通常最后绘制，倒序最快命中）
        val nodes = ArrayList<AccessibilityNodeInfo>(96)
        for (root in roots) {
            collectNodesReverse(root, 0, nodes)
            if (nodes.size >= MAX_TRAVERSAL_NODES) break
        }
        if (nodes.isEmpty()) return null

        val forceGesture = config.preferGestureClick || packageName in config.forceGesturePackages

        // 2. 自定义规则优先（针对用户手动配置的顽固 App 或弹窗）
        val appRules = config.customRules.filter { it.enabled && it.packageName == packageName }
        if (appRules.isNotEmpty()) {
            for (rule in appRules) {
                val hit = matchCustomRule(nodes, rule, forceGesture)
                if (hit != null) return hit
            }
        }

        // 3. 零规则开屏实时匹配（仅在开屏时间窗内且尚未完成开屏跳过时启用）
        if (inSplashWindow && !splashAlreadySkipped) {
            // 3a. 强文本 / 描述词正则匹配（覆盖 70%~85% 开屏广告）
            for (node in nodes) {
                val matchedLabel = matchSplashKeyword(node, config) ?: continue
                val clickTarget = promoteToClickableAncestor(node)
                val rect = Rect().also { clickTarget.getBoundsInScreen(it) }
                if (!isReasonableClickableRect(rect, screenW, screenH)) continue
                return MatchResult(
                    node = clickTarget,
                    bounds = rect,
                    method = "tree_keyword",
                    detail = matchedLabel,
                    preferGesture = forceGesture,
                    viewId = node.viewIdResourceName.orEmpty()
                )
            }

            // 3b. 四角落 View ID & 严格带单位倒计时启发式
            if (config.enableCornerIdHeuristic) {
                for (node in nodes) {
                    val resId = node.viewIdResourceName?.lowercase() ?: ""
                    val rect = Rect().also { node.getBoundsInScreen(it) }
                    val corner = FourCornerGeometry.detectCorner(rect, screenW, screenH) ?: continue

                    val matchedToken = SKIP_VIEW_ID_TOKENS.firstOrNull { resId.contains(it) }
                    if (matchedToken != null) {
                        val clickTarget = promoteToClickableAncestor(node)
                        val targetRect = Rect().also { clickTarget.getBoundsInScreen(it) }
                        if (isReasonableClickableRect(targetRect, screenW, screenH)) {
                            return MatchResult(
                                node = clickTarget,
                                bounds = targetRect,
                                method = "tree_corner_id",
                                detail = "${corner.label}:$matchedToken",
                                preferGesture = forceGesture,
                                viewId = resId
                            )
                        }
                    }

                    // 严格倒计时（必须带 s/秒，例如 "4s" / "3秒"），且 ID/类名必须含明确开屏词根，杜绝 count/ad 误判
                    val text = node.text?.toString()?.trim().orEmpty()
                    if (text.isNotEmpty() && text.length <= 4 && STRICT_COUNTDOWN_REGEX.matches(text)) {
                        val cls = node.className?.toString()?.lowercase().orEmpty()
                        val hasSplashHint = resId.contains("splash") ||
                            resId.contains("skip") ||
                            resId.contains("countdown") ||
                            cls.contains("countdown") ||
                            cls.contains("skip") ||
                            cls.contains("splash")
                        if (hasSplashHint) {
                            val clickTarget = promoteToClickableAncestor(node)
                            val targetRect = Rect().also { clickTarget.getBoundsInScreen(it) }
                            if (isReasonableClickableRect(targetRect, screenW, screenH)) {
                                return MatchResult(
                                    node = clickTarget,
                                    bounds = targetRect,
                                    method = "tree_corner_countdown",
                                    detail = "${corner.label}:$text",
                                    preferGesture = forceGesture,
                                    viewId = resId
                                )
                            }
                        }
                    }
                }
            }
        }

        // 4. 开屏期中下部居中弹窗 × 关闭按钮（每会话最多触发一次，对应淘宝/京东/航旅纵横/美团等启动后活动卡片）
        if (inSplashWindow && !popupAlreadyClosed && config.enableCornerIdHeuristic) {
            for (node in nodes) {
                val rect = Rect().also { node.getBoundsInScreen(it) }
                if (!isCenterBottomPopupCloseRect(rect, screenW, screenH)) continue

                val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
                val text = node.text?.toString()?.trim()?.lowercase().orEmpty()
                val rid = node.viewIdResourceName?.lowercase().orEmpty()

                val labelHit = (desc.isNotEmpty() && desc in POPUP_CLOSE_LABELS) ||
                    (text.isNotEmpty() && text in POPUP_CLOSE_LABELS)
                val idHit = POPUP_CLOSE_ID_TOKENS.any { rid.contains(it) }

                if (labelHit || idHit) {
                    val clickTarget = promoteToClickableAncestor(node)
                    val targetRect = Rect().also { clickTarget.getBoundsInScreen(it) }
                    if (isReasonableClickableRect(targetRect, screenW, screenH)) {
                        return MatchResult(
                            node = clickTarget,
                            bounds = targetRect,
                            method = "popup_center_close",
                            detail = if (labelHit) "居中弹窗关闭:${desc.ifEmpty { text }}" else "居中弹窗ID:${rid.substringAfterLast('/')}",
                            preferGesture = forceGesture,
                            viewId = rid
                        )
                    }
                }
            }
        }

        // 5. 内置联合条件安全弹窗：青少年模式弹窗（锚点 ∧ 关闭按钮同时满足）
        if (config.enableTeenPopupSkip) {
            val hasTeenAnchor = nodes.any { n ->
                val t = n.text?.toString().orEmpty()
                t.length <= 60 && TEEN_ANCHORS.any { a -> t.contains(a) }
            }
            if (hasTeenAnchor) {
                for (node in nodes) {
                    val t = node.text?.toString()?.trim().orEmpty()
                    if (t.isNotEmpty() && t.length <= 8 && TEEN_ACTIONS.any { it == t }) {
                        val clickTarget = promoteToClickableAncestor(node)
                        val rect = Rect().also { clickTarget.getBoundsInScreen(it) }
                        if (isReasonableClickableRect(rect, screenW, screenH)) {
                            return MatchResult(
                                node = clickTarget,
                                bounds = rect,
                                method = "popup_teen",
                                detail = "青少年弹窗->$t",
                                preferGesture = forceGesture
                            )
                        }
                    }
                }
            }
        }

        return null
    }

    private fun matchSplashKeyword(node: AccessibilityNodeInfo, config: SkipConfig): String? {
        val text = node.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty() && text.length <= config.maxTextLength) {
            if (isMatchSkipText(text, config)) return "text:$text"
        }
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (desc.isNotEmpty() && desc.length <= config.maxDescLength) {
            if (isMatchSkipText(desc, config)) return "desc:$desc"
        }
        return null
    }

    fun isMatchSkipText(raw: String, config: SkipConfig): Boolean {
        val s = raw.trim()
        if (s.isEmpty() || s.length > config.maxDescLength) return false
        // 含冒号、逗号、句号或换行的文本通常是状态说明或句子，绝不作为跳过按钮
        if (s.contains('：') || s.contains(':') || s.contains('，') || s.contains('。') || s.contains('\n')) {
            return false
        }
        for (neg in config.negativeKeywords) {
            if (s.contains(neg, ignoreCase = true)) return false
        }
        if (SPLASH_SKIP_REGEX.matches(s)) return true
        // 用户额外追加的自定义关键词（内置 "跳过"/"skip" 仅走上方严格正则，避免误点含“跳过”的普通短语）
        val lower = s.lowercase()
        for (kw in config.keywords) {
            val k = kw.lowercase()
            if (k == "跳过" || k == "skip") continue
            if (lower == k || (lower.contains(k) && s.length <= 8)) {
                return true
            }
        }
        return false
    }

    private fun matchCustomRule(
        nodes: List<AccessibilityNodeInfo>,
        rule: CustomRule,
        forceGesture: Boolean
    ): MatchResult? {
        val anchorMatched = findNodeBySelector(nodes, rule.anchor) != null ||
            parseBounds(rule.anchor) != null
        if (!anchorMatched) return null

        if (rule.useBack) {
            return MatchResult(
                node = null,
                bounds = Rect(),
                method = "custom_rule_back",
                detail = rule.note.ifEmpty { rule.anchor },
                useBack = true
            )
        }

        val targetBounds = parseBounds(rule.action)
        if (targetBounds != null) {
            return MatchResult(
                node = null,
                bounds = targetBounds,
                method = "custom_rule_bounds",
                detail = rule.note.ifEmpty { rule.action },
                preferGesture = true
            )
        }

        val targetNode = findNodeBySelector(nodes, rule.action) ?: return null
        val clickTarget = promoteToClickableAncestor(targetNode)
        val rect = Rect().also { clickTarget.getBoundsInScreen(it) }
        if (rect.width() <= 0 || rect.height() <= 0) return null
        return MatchResult(
            node = clickTarget,
            bounds = rect,
            method = "custom_rule",
            detail = rule.note.ifEmpty { "${rule.anchor}->${rule.action}" },
            preferGesture = forceGesture
        )
    }

    private fun findNodeBySelector(nodes: List<AccessibilityNodeInfo>, selector: String): AccessibilityNodeInfo? {
        val s = selector.trim()
        if (s.isEmpty()) return null
        val isId = s.contains(":id/") || s.startsWith("id/")
        val cleanId = s.removePrefix("id/")
        for (n in nodes) {
            if (isId) {
                val rid = n.viewIdResourceName ?: continue
                if (rid == s || rid.endsWith("/$cleanId")) return n
            } else {
                val t = n.text?.toString()?.trim().orEmpty()
                val d = n.contentDescription?.toString()?.trim().orEmpty()
                if (t == s || d == s || (s.length >= 2 && (t.contains(s) || d.contains(s)) && t.length <= 24)) {
                    return n
                }
            }
        }
        return null
    }

    private fun parseBounds(s: String): Rect? {
        val m = BOUNDS_REGEX.matchEntire(s.trim()) ?: return null
        val l = m.groupValues[1].toIntOrNull() ?: return null
        val t = m.groupValues[2].toIntOrNull() ?: return null
        val r = m.groupValues[3].toIntOrNull() ?: return null
        val b = m.groupValues[4].toIntOrNull() ?: return null
        return if (r > l && b > t) Rect(l, t, r, b) else null
    }

    /**
     * 若命中节点是不可点击的内部 TextView，则向上寻找最多 2 层父容器作为实际可点击目标。
     */
    private fun promoteToClickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        if (node.isClickable) return node
        var cur: AccessibilityNodeInfo? = node
        repeat(2) {
            val parent = try { cur?.parent } catch (_: Throwable) { null } ?: return node
            if (parent.isClickable) return parent
            cur = parent
        }
        return node
    }

    /**
     * 判断控件是否位于“居中活动弹窗正下方的圆形 × 关闭按钮”典型几何区域：
     * - 水平居中：中心点在 [40%, 60%] 屏幕宽度内
     * - 垂直中下部：中心点在 [62%, 88%] 屏幕高度内
     * - 尺寸为紧凑近正方形图标：宽高在 [28px, 16% 屏宽]，宽高比在 [0.65, 1.55]
     */
    private fun isCenterBottomPopupCloseRect(rect: Rect, screenW: Int, screenH: Int): Boolean {
        if (screenW <= 0 || screenH <= 0) return false
        val w = rect.width()
        val h = rect.height()
        val maxSide = (screenW * 0.16f).toInt()
        if (w < 28 || h < 28 || w > maxSide || h > maxSide) return false
        val ratio = w.toFloat() / h.toFloat()
        if (ratio < 0.65f || ratio > 1.55f) return false

        val cx = rect.centerX().toFloat()
        val cy = rect.centerY().toFloat()
        return cx in (screenW * 0.40f)..(screenW * 0.60f) &&
            cy in (screenH * 0.62f)..(screenH * 0.88f)
    }

    private fun isReasonableClickableRect(rect: Rect, screenW: Int, screenH: Int): Boolean {
        val w = rect.width()
        val h = rect.height()
        if (w < 16 || h < 16) return false
        // 避免误点覆盖整个屏幕的容器（广告背景图本身通常几乎全屏）
        if (screenW > 0 && screenH > 0) {
            if (w > screenW * 0.75f && h > screenH * 0.5f) return false
            if (rect.right <= 0 || rect.bottom <= 0 || rect.left >= screenW || rect.top >= screenH) return false
        }
        return true
    }

    /**
     * 逆序深度优先遍历（Reverse DFS）：先访问靠后的子节点（顶层绘制的浮层与跳过按钮）。
     */
    private fun collectNodesReverse(
        node: AccessibilityNodeInfo?,
        depth: Int,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        if (node == null || depth > MAX_TRAVERSAL_DEPTH || out.size >= MAX_TRAVERSAL_NODES) return
        if (!node.isVisibleToUser) return

        val count = try { node.childCount } catch (_: Throwable) { 0 }
        for (i in count - 1 downTo 0) {
            if (out.size >= MAX_TRAVERSAL_NODES) break
            val child = try { node.getChild(i) } catch (_: Throwable) { null }
            if (child != null) {
                collectNodesReverse(child, depth + 1, out)
            }
        }
        if (out.size < MAX_TRAVERSAL_NODES) {
            out.add(node)
        }
    }
}
