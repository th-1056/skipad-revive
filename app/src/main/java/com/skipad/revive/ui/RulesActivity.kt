package com.skipad.revive.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.skipad.revive.databinding.ActivityRulesBinding
import com.skipad.revive.databinding.DialogRuleEditBinding
import com.skipad.revive.databinding.ItemRuleBinding
import com.skipad.revive.root.RootDaemonController
import com.skipad.revive.shared.CustomRule
import com.skipad.revive.shared.SkipConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

class RulesActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRulesBinding
    private var config: SkipConfig = SkipConfig()
    private val adapter = RulesAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRulesBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.rvRules.layoutManager = LinearLayoutManager(this)
        binding.rvRules.adapter = adapter

        binding.btnAddRule.setOnClickListener { showAddDialog() }
        binding.btnExportRules.setOnClickListener { exportRulesToClipboard() }
        binding.btnImportRules.setOnClickListener { showImportDialog() }

        loadData()
    }

    private fun loadData() {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { RootDaemonController.loadConfig() }
            config = loaded
            adapter.submit(loaded.customRules)
        }
    }

    private fun saveRules(rules: List<CustomRule>) {
        val updated = config.copy(customRules = rules)
        config = updated
        adapter.submit(rules)
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = RootDaemonController.saveConfig(updated)
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@RulesActivity,
                    if (ok) "已保存并同步到守护进程" else "保存失败",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun showAddDialog() {
        val dlgBinding = DialogRuleEditBinding.inflate(layoutInflater)
        AlertDialog.Builder(this)
            .setTitle("新增可选兜底规则")
            .setView(dlgBinding.root)
            .setPositiveButton("保存") { _, _ ->
                val pkg = dlgBinding.etRulePkg.text.toString().trim()
                val anchor = dlgBinding.etRuleAnchor.text.toString().trim()
                val action = dlgBinding.etRuleAction.text.toString().trim()
                val note = dlgBinding.etRuleNote.text.toString().trim()
                val useBack = dlgBinding.cbRuleUseBack.isChecked
                if (pkg.isEmpty() || anchor.isEmpty() || (!useBack && action.isEmpty())) {
                    Toast.makeText(this, "请填写包名、定位锚点以及关闭动作（或勾选返回键）", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val rule = CustomRule(pkg, anchor, action, useBack, true, note)
                saveRules(config.customRules + rule)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun exportRulesToClipboard() {
        val arr = JSONArray()
        config.customRules.forEach { arr.put(it.toJson()) }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("SkipAdRules", arr.toString(2)))
        Toast.makeText(this, "已复制 ${config.customRules.size} 条规则 JSON 到剪贴板", Toast.LENGTH_SHORT).show()
    }

    private fun showImportDialog() {
        val input = EditText(this).apply {
            hint = "粘贴规则 JSON 数组（[{\"packageName\":..., \"anchor\":..., \"action\":...}]）"
            minLines = 5
        }
        AlertDialog.Builder(this)
            .setTitle("导入规则 JSON")
            .setView(input)
            .setPositiveButton("导入") { _, _ ->
                try {
                    val arr = JSONArray(input.text.toString().trim())
                    val imported = mutableListOf<CustomRule>()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val r = CustomRule.fromJson(obj)
                        if (r.packageName.isNotEmpty() && r.anchor.isNotEmpty()) imported.add(r)
                    }
                    saveRules(config.customRules + imported)
                } catch (t: Throwable) {
                    Toast.makeText(this, "JSON 格式无效：${t.message}", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    inner class RulesAdapter : RecyclerView.Adapter<RulesAdapter.VH>() {
        private var items: List<CustomRule> = emptyList()

        fun submit(list: List<CustomRule>) {
            items = list
            notifyDataSetChanged()
        }

        inner class VH(val b: ItemRuleBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemRuleBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val r = items[position]
            holder.b.tvRuleTitle.text = "${r.packageName}${if (r.note.isNotBlank()) " · ${r.note}" else ""}"
            holder.b.tvRuleDetail.text = if (r.useBack) {
                "锚点：${r.anchor}  →  执行返回键"
            } else {
                "锚点：${r.anchor}  →  点击：${r.action}"
            }
            holder.b.btnDeleteRule.setOnClickListener {
                val next = items.toMutableList().apply { removeAt(position) }
                saveRules(next)
            }
        }
    }
}
