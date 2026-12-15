package com.skipad.revive.root

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlin.concurrent.thread

/**
 * 纯系统事件驱动的兜底接收器（零后台常驻服务、零轮询脚本）：
 * 1. BOOT_COMPLETED：系统在用户首次输密码解锁（FBE CE 解密完成）后单次派发。
 *    若 service.d 已在锁屏期成功拉起守护进程，则 30ms 内直接退出；若因极端原因未拉起，则补拉一次。
 * 2. MY_PACKAGE_REPLACED：覆盖安装升级本 APK 后单次派发，自动将守护进程平滑切换到新 APK 路径。
 */
class BootAndUpgradeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        val pending = goAsync()
        val appCtx = context.applicationContext
        thread(name = "SkipAd-BootUpgrade") {
            try {
                if (!RootDaemonController.isRootAvailable()) return@thread

                when (action) {
                    Intent.ACTION_BOOT_COMPLETED -> {
                        if (!RootDaemonController.isBootAutoStartEnabled()) return@thread
                        if (RootDaemonController.getRunningPid() != null) return@thread
                        RootDaemonController.startDaemon(appCtx)
                    }
                    Intent.ACTION_MY_PACKAGE_REPLACED -> {
                        val wasRunning = RootDaemonController.getRunningPid() != null
                        val autoEnabled = RootDaemonController.isBootAutoStartEnabled() &&
                            !RootDaemonController.isManuallyStopped()
                        if (wasRunning || autoEnabled) {
                            RootDaemonController.startDaemon(appCtx)
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                pending.finish()
            }
        }
    }
}
