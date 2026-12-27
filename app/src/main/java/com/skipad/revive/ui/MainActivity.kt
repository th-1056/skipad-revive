package com.skipad.revive.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.skipad.revive.R
import com.skipad.revive.databinding.ActivityMainBinding
import com.skipad.revive.root.DaemonStats
import com.skipad.revive.root.RootDaemonController
import com.skipad.revive.shared.SkipConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var currentConfig: SkipConfig = SkipConfig()
    private var isDaemonRunning: Boolean = false
    private var suppressSwitchCallbacks: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnRefresh.setOnClickListener { refreshAll() }

        binding.btnToggleDaemon.setOnClickListener {
            binding.btnToggleDaemon.isEnabled = false
            lifecycleScope.launch {
                val msg = withContext(Dispatchers.IO) {
                    if (isDaemonRunning) {
                        RootDaemonController.stopDaemon(manualStop = true)
                        "已停止守护进程"
                    } else {
                        RootDaemonController.saveConfig(currentConfig)
                        val res = RootDaemonController.startDaemon(this@MainActivity)
                        res.fold(
                            onSuccess = { pid -> "守护进程已启动 (PID=$pid)" },
                            onFailure = { e -> "启动失败：${e.message}" }
                        )
                    }
                }
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                binding.btnToggleDaemon.isEnabled = true
                refreshAll()
            }
        }

        val saveSwitchChange = {
            if (!suppressSwitchCallbacks) {
                val ocrOn = binding.swVisualFallback.isChecked
                val updated = currentConfig.copy(
                    enabled = binding.swEnabled.isChecked,
                    enableCornerIdHeuristic = binding.swCornerHeuristic.isChecked,
                    enableOcr = ocrOn,
                    enableFourCornerVisualFallback = ocrOn,
                    enableTeenPopupSkip = binding.swTeenPopup.isChecked,
                    preferGestureClick = binding.swPreferGesture.isChecked
                )
                currentConfig = updated
                lifecycleScope.launch(Dispatchers.IO) {
                    val ok = RootDaemonController.saveConfig(updated)
                    withContext(Dispatchers.Main) {
                        if (!ok) {
                            Toast.makeText(this@MainActivity, "保存配置失败（请确认已授予 Root 权限）", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }

        binding.swEnabled.setOnCheckedChangeListener { _, _ -> saveSwitchChange() }
        binding.swCornerHeuristic.setOnCheckedChangeListener { _, _ -> saveSwitchChange() }
        binding.swVisualFallback.setOnCheckedChangeListener { _, _ -> saveSwitchChange() }
        binding.swTeenPopup.setOnCheckedChangeListener { _, _ -> saveSwitchChange() }
        binding.swPreferGesture.setOnCheckedChangeListener { _, _ -> saveSwitchChange() }

        binding.swBootAutoStart.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            lifecycleScope.launch(Dispatchers.IO) {
                val ok = RootDaemonController.setBootAutoStartEnabled(checked)
                withContext(Dispatchers.Main) {
                    if (ok) {
                        Toast.makeText(
                            this@MainActivity,
                            if (checked) "已开启重启自动拉起（/data/adb/service.d）" else "已关闭重启自动拉起",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        suppressSwitchCallbacks = true
                        binding.swBootAutoStart.isChecked = !checked
                        suppressSwitchCallbacks = false
                        Toast.makeText(this@MainActivity, "写入 service.d 失败，请检查 Root 权限", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        binding.btnApps.setOnClickListener {
            startActivity(Intent(this, AppsActivity::class.java))
        }
        binding.btnRules.setOnClickListener {
            startActivity(Intent(this, RulesActivity::class.java))
        }
        binding.btnClearLog.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                RootDaemonController.clearLogs()
                withContext(Dispatchers.Main) { refreshAll() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshAll()
    }

    private fun refreshAll() {
        lifecycleScope.launch {
            val data = withContext(Dispatchers.IO) {
                val rootOk = RootDaemonController.isRootAvailable()
                val cfg = RootDaemonController.loadConfig()
                val stats = if (rootOk) RootDaemonController.readStats() else DaemonStats()
                val log = if (rootOk) RootDaemonController.readDaemonLog(35) else "(尚未获取 Root 权限，请在 SukiSU Ultra / KernelSU 管理器中放行本应用)"
                val bootAuto = if (rootOk) RootDaemonController.isBootAutoStartEnabled() else false
                RefreshData(rootOk, cfg, stats, log, bootAuto)
            }

            val (rootOk, cfg, stats, log, bootAuto) = data
            currentConfig = cfg
            isDaemonRunning = stats.running

            suppressSwitchCallbacks = true
            binding.swEnabled.isChecked = cfg.enabled
            binding.swCornerHeuristic.isChecked = cfg.enableCornerIdHeuristic
            binding.swVisualFallback.isChecked = cfg.enableOcr
            binding.swTeenPopup.isChecked = cfg.enableTeenPopupSkip
            binding.swPreferGesture.isChecked = cfg.preferGestureClick
            binding.swBootAutoStart.isChecked = bootAuto
            suppressSwitchCallbacks = false

            if (!rootOk) {
                binding.tvStatusBadge.text = "未获取到 Root 权限"
                binding.tvStatusBadge.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_stopped))
                binding.tvStatusDetail.text = "请在 KernelSU / SukiSU Ultra 管理器中为 SkipAd Revive 授权超级用户，然后点击刷新。"
                binding.btnToggleDaemon.text = "重试启动"
            } else if (stats.running) {
                binding.tvStatusBadge.text = "守护进程运行中（PID ${stats.pid}）"
                binding.tvStatusBadge.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_running))
                val ocrText = when {
                    !cfg.enableOcr -> "离线 OCR 已关闭（纯控件树低内存模式）"
                    stats.ocrReady -> "离线 OCR 活跃中（空闲自动释放）"
                    stats.ocrError.isNotBlank() -> "离线 OCR 异常（${stats.ocrError.take(60)}）"
                    else -> "离线 OCR 待命（按需懒加载）"
                }
                binding.tvStatusDetail.text = buildString {
                    append("累计跳过：${stats.totalSkips} 次（控件树 ${stats.treeSkips} / 四角落视觉 ${stats.visualSkips}）\n")
                    append("屏幕：${stats.screen.ifBlank { "检测中" }}  ·  $ocrText\n")
                    append("白名单：${cfg.whitelistPackages.size} 个应用  ·  自定义规则：${cfg.customRules.size} 条")
                }
                binding.btnToggleDaemon.text = "停止守护进程"
            } else {
                binding.tvStatusBadge.text = "守护进程未运行"
                binding.tvStatusBadge.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_stopped))
                binding.tvStatusDetail.text = "Root 已就绪。点击下方按钮一键拉起 UiAutomation 守护进程（无需开启系统无障碍服务）。"
                binding.btnToggleDaemon.text = "启动 Root 守护进程"
            }

            binding.tvLastSkip.text = "最近跳过：${stats.lastSkip}"
            binding.tvLogView.text = log
        }
    }

    private data class RefreshData(
        val rootOk: Boolean,
        val cfg: SkipConfig,
        val stats: DaemonStats,
        val log: String,
        val bootAutoStart: Boolean
    )
}
