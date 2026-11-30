package com.skipad.revive.root

import android.content.Context
import android.util.Base64
import com.skipad.revive.shared.DaemonPaths
import com.skipad.revive.shared.SkipConfig
import com.skipad.revive.shared.SkipEventRecord
import org.json.JSONObject
import java.io.File

data class DaemonStats(
    val running: Boolean = false,
    val pid: Int? = null,
    val screen: String = "",
    val totalSkips: Int = 0,
    val treeSkips: Int = 0,
    val visualSkips: Int = 0,
    val ocrReady: Boolean = false,
    val ocrError: String = "",
    val lastSkip: String = "暂无记录",
    val currentPackage: String = ""
)

object RootDaemonController {

    private fun runSu(command: String): Pair<Int, String> {
        return try {
            val proc = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText()
            val code = proc.waitFor()
            code to out.trim()
        } catch (t: Throwable) {
            -1 to (t.message ?: "su failed")
        }
    }

    fun isRootAvailable(): Boolean {
        val (code, out) = runSu("id")
        return code == 0 && out.contains("uid=0")
    }

    fun getRunningPid(): Int? {
        val (code, out) = runSu(
            "if [ -f ${DaemonPaths.PID_FILE} ]; then " +
                "p=\$(cat ${DaemonPaths.PID_FILE}); " +
                "if [ -n \"\$p\" ] && [ -d \"/proc/\$p\" ] && grep -a -q 'SkipAdDaemon' \"/proc/\$p/cmdline\" 2>/dev/null; then " +
                "echo \$p; fi; fi"
        )
        return if (code == 0) out.toIntOrNull() else null
    }

    fun startDaemon(context: Context): Result<Int> {
        val apkPath = context.applicationInfo.sourceDir
        if (apkPath.isNullOrBlank()) {
            return Result.failure(IllegalStateException("无法获取当前 APK 路径"))
        }
        val nativeLibDir = context.applicationInfo.nativeLibraryDir ?: "${File(apkPath).parent}/lib/arm64"

        // 先停止旧实例，确保单实例运行
        stopDaemon()

        val startCmd = buildString {
            append("mkdir -p ${DaemonPaths.BASE_DIR} && chmod 755 ${DaemonPaths.BASE_DIR} && ")
            append("nohup sh -c 'CLASSPATH=\"$apkPath\" app_process -Djava.library.path=\"$nativeLibDir\" / com.skipad.revive.daemon.SkipAdDaemon' ")
            append(">/dev/null 2>&1 </dev/null &")
        }
        val (code, err) = runSu(startCmd)
        if (code != 0) {
            return Result.failure(IllegalStateException("su 启动失败($code): $err"))
        }

        // 等待守护进程写出 PID 并上线
        repeat(20) {
            Thread.sleep(150L)
            val pid = getRunningPid()
            if (pid != null) return Result.success(pid)
        }
        val logTail = readDaemonLog(12)
        return Result.failure(IllegalStateException("守护进程未能在 3 秒内就绪。\n$logTail"))
    }

    fun stopDaemon(): Boolean {
        val cmd = buildString {
            append("if [ -f ${DaemonPaths.PID_FILE} ]; then ")
            append("p=\$(cat ${DaemonPaths.PID_FILE}); ")
            append("kill \"\$p\" 2>/dev/null; sleep 0.2; kill -9 \"\$p\" 2>/dev/null; ")
            append("rm -f ${DaemonPaths.PID_FILE}; ")
            append("fi; ")
            append("pkill -f 'com.skipad.revive.daemon.SkipAdDaemon' 2>/dev/null; true")
        }
        val (code, _) = runSu(cmd)
        return code == 0
    }

    fun loadConfig(): SkipConfig {
        val file = File(DaemonPaths.CONFIG_FILE)
        if (file.canRead()) {
            return SkipConfig.loadFromFile(file)
        }
        val (code, out) = runSu("cat ${DaemonPaths.CONFIG_FILE} 2>/dev/null")
        return if (code == 0 && out.isNotBlank()) {
            try {
                SkipConfig.fromJsonString(out)
            } catch (_: Throwable) {
                SkipConfig()
            }
        } else {
            SkipConfig()
        }
    }

    fun saveConfig(config: SkipConfig): Boolean {
        val b64 = Base64.encodeToString(config.toJsonString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val cmd = "mkdir -p ${DaemonPaths.BASE_DIR} && chmod 755 ${DaemonPaths.BASE_DIR} && " +
            "echo '$b64' | base64 -d > ${DaemonPaths.CONFIG_FILE}.tmp && " +
            "mv ${DaemonPaths.CONFIG_FILE}.tmp ${DaemonPaths.CONFIG_FILE} && " +
            "chmod 644 ${DaemonPaths.CONFIG_FILE}"
        val (code, _) = runSu(cmd)
        return code == 0
    }

    fun readStats(): DaemonStats {
        val pid = getRunningPid()
        val raw = run {
            val f = File(DaemonPaths.STATS_FILE)
            if (f.canRead()) {
                try { f.readText(Charsets.UTF_8) } catch (_: Throwable) { "" }
            } else {
                runSu("cat ${DaemonPaths.STATS_FILE} 2>/dev/null").second
            }
        }
        if (raw.isBlank()) {
            return DaemonStats(running = pid != null, pid = pid)
        }
        return try {
            val o = JSONObject(raw)
            DaemonStats(
                running = pid != null,
                pid = pid,
                screen = o.optString("screen", ""),
                totalSkips = o.optInt("totalSkips", 0),
                treeSkips = o.optInt("treeSkips", 0),
                visualSkips = o.optInt("visualSkips", 0),
                ocrReady = o.optBoolean("ocrReady", false),
                ocrError = o.optString("ocrError", ""),
                lastSkip = o.optString("lastSkip", "暂无记录"),
                currentPackage = o.optString("currentPackage", "")
            )
        } catch (_: Throwable) {
            DaemonStats(running = pid != null, pid = pid)
        }
    }

    fun readRecentEvents(limit: Int = 20): List<SkipEventRecord> {
        val (code, out) = runSu("tail -n $limit ${DaemonPaths.EVENTS_FILE} 2>/dev/null")
        if (code != 0 || out.isBlank()) return emptyList()
        return out.lines()
            .mapNotNull { SkipEventRecord.fromJsonLine(it) }
            .reversed()
    }

    fun readDaemonLog(lines: Int = 40): String {
        val (code, out) = runSu("tail -n $lines ${DaemonPaths.LOG_FILE} 2>/dev/null")
        return if (code == 0 && out.isNotBlank()) out else "(暂无守护进程日志)"
    }

    fun clearLogs() {
        runSu(": > ${DaemonPaths.LOG_FILE}; : > ${DaemonPaths.EVENTS_FILE}")
    }
}
