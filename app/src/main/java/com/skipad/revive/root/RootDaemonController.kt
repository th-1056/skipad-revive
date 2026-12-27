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
    val ocrEnabled: Boolean = false,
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

        // 先停止旧实例，确保单实例运行（非用户手动关闭，清除 stopped 标记）
        stopDaemon(manualStop = false)

        val startCmd = buildString {
            append("mkdir -p ${DaemonPaths.BASE_DIR} && chmod 755 ${DaemonPaths.BASE_DIR} && ")
            append("rm -f ${DaemonPaths.STOPPED_FLAG_FILE} && ")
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

    fun stopDaemon(manualStop: Boolean = false): Boolean {
        val cmd = buildString {
            if (manualStop) {
                append("mkdir -p ${DaemonPaths.BASE_DIR} && touch ${DaemonPaths.STOPPED_FLAG_FILE}; ")
            }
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

    fun isManuallyStopped(): Boolean {
        val (code, out) = runSu("[ -f ${DaemonPaths.STOPPED_FLAG_FILE} ] && echo YES || echo NO")
        return code == 0 && out.trim() == "YES"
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
                ocrEnabled = o.optBoolean("ocrEnabled", false),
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
        runSu(": > ${DaemonPaths.LOG_FILE}; rm -f ${DaemonPaths.LOG_OLD_FILE}; : > ${DaemonPaths.EVENTS_FILE}")
    }

    private const val BOOT_SCRIPT_PATH = "/data/adb/service.d/skipad_revive.sh"

    private val BOOT_SCRIPT_CONTENT = """
        #!/system/bin/sh
        # SkipAd Revive one-shot boot auto-start script (/data/adb/service.d) — zero resident shell process
        (
          BASE_DIR="/data/local/tmp/skipad"
          BOOT_LOG="${'$'}BASE_DIR/boot.log"
          PID_FILE="${'$'}BASE_DIR/daemon.pid"
          STOP_FLAG="${'$'}BASE_DIR/daemon.stopped"
          PKG="com.skipad.revive"
          mkdir -p "${'$'}BASE_DIR" && chmod 755 "${'$'}BASE_DIR"
          rm -f "${'$'}STOP_FLAG"
          log_boot() { echo "${'$'}(date '+%Y-%m-%d %H:%M:%S') ${'$'}1" >> "${'$'}BOOT_LOG"; chmod 644 "${'$'}BOOT_LOG" 2>/dev/null; }
          log_boot "service.d one-shot triggered (pid=${'$'}${'$'})"
          i=0
          while [ "${'$'}(getprop sys.boot_completed)" != "1" ] && [ "${'$'}i" -lt 60 ]; do sleep 2; i=${'$'}((i + 1)); done
          [ "${'$'}(getprop sys.boot_completed)" != "1" ] && { log_boot "abort: boot timeout"; exit 0; }
          sleep 6
          APK=""
          j=0
          while [ -z "${'$'}APK" ] && [ "${'$'}j" -lt 20 ]; do
            APK="${'$'}(pm path "${'$'}PKG" 2>/dev/null | head -n 1 | cut -d: -f2 | tr -d '\r')"
            [ -n "${'$'}APK" ] && break
            sleep 2; j=${'$'}((j + 1))
          done
          [ -z "${'$'}APK" ] || [ ! -f "${'$'}APK" ] && { log_boot "abort: package not found"; exit 0; }
          if [ -f "${'$'}PID_FILE" ]; then
            OLD_PID="${'$'}(cat "${'$'}PID_FILE" 2>/dev/null)"
            if [ -n "${'$'}OLD_PID" ] && [ -d "/proc/${'$'}OLD_PID" ] && grep -a -q "SkipAdDaemon" "/proc/${'$'}OLD_PID/cmdline" 2>/dev/null; then
              log_boot "already running (pid=${'$'}OLD_PID), exit"; exit 0
            fi
          fi
          LIBDIR="${'$'}(dirname "${'$'}APK")/lib/arm64"
          attempt=1
          while [ "${'$'}attempt" -le 4 ]; do
            log_boot "launching SkipAdDaemon (attempt ${'$'}attempt/4)"
            nohup sh -c "CLASSPATH=\"${'$'}APK\" app_process -Djava.library.path=\"${'$'}LIBDIR\" / com.skipad.revive.daemon.SkipAdDaemon" >/dev/null 2>&1 </dev/null &
            sleep 4
            NEW_PID="${'$'}(cat "${'$'}PID_FILE" 2>/dev/null)"
            if [ -n "${'$'}NEW_PID" ] && [ -d "/proc/${'$'}NEW_PID" ] && grep -a -q "SkipAdDaemon" "/proc/${'$'}NEW_PID/cmdline" 2>/dev/null; then
              echo -900 > "/proc/${'$'}NEW_PID/oom_score_adj" 2>/dev/null
              log_boot "success: SkipAdDaemon running (pid=${'$'}NEW_PID), one-shot script exiting"
              exit 0
            fi
            log_boot "attempt ${'$'}attempt did not stay alive, retrying in 6s..."
            sleep 6; attempt=${'$'}((attempt + 1))
          done
          log_boot "failed after 4 attempts (BOOT_COMPLETED receiver will retry after unlock)"
        ) &
    """.trimIndent() + "\n"

    fun isBootAutoStartEnabled(): Boolean {
        val (code, out) = runSu("[ -x $BOOT_SCRIPT_PATH ] && echo YES || echo NO")
        return code == 0 && out.trim() == "YES"
    }

    fun setBootAutoStartEnabled(enabled: Boolean): Boolean {
        return if (enabled) {
            val b64 = Base64.encodeToString(BOOT_SCRIPT_CONTENT.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val cmd = "mkdir -p /data/adb/service.d && " +
                "echo '$b64' | base64 -d > $BOOT_SCRIPT_PATH && " +
                "chmod 755 $BOOT_SCRIPT_PATH && chown root:root $BOOT_SCRIPT_PATH && " +
                "sh -n $BOOT_SCRIPT_PATH"
            runSu(cmd).first == 0
        } else {
            runSu("rm -f $BOOT_SCRIPT_PATH").first == 0
        }
    }
}
