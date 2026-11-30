package com.skipad.revive.ui

import android.content.pm.ApplicationInfo
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.skipad.revive.databinding.ActivityAppsBinding
import com.skipad.revive.databinding.ItemAppBinding
import com.skipad.revive.root.RootDaemonController
import com.skipad.revive.shared.SkipConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AppsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAppsBinding
    private var config: SkipConfig = SkipConfig()
    private var allApps: List<AppEntry> = emptyList()
    private val adapter = AppListAdapter()

    data class AppEntry(
        val label: String,
        val packageName: String,
        val icon: Drawable
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAppsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.rvApps.layoutManager = LinearLayoutManager(this)
        binding.rvApps.adapter = adapter

        binding.etSearchApp.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                filterList(s?.toString().orEmpty())
            }
        })

        lifecycleScope.launch {
            val (cfg, apps) = withContext(Dispatchers.IO) {
                val loaded = RootDaemonController.loadConfig()
                val pm = packageManager
                val list = pm.getInstalledApplications(0)
                    .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 || it.packageName in loaded.whitelistPackages }
                    .map {
                        AppEntry(
                            label = pm.getApplicationLabel(it).toString(),
                            packageName = it.packageName,
                            icon = pm.getApplicationIcon(it)
                        )
                    }
                    .sortedBy { it.label.lowercase() }
                loaded to list
            }
            config = cfg
            allApps = apps
            filterList("")
        }
    }

    private fun filterList(query: String) {
        val q = query.trim().lowercase()
        val shown = if (q.isEmpty()) {
            allApps
        } else {
            allApps.filter { it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q) }
        }
        adapter.submit(shown)
    }

    private fun persistConfig(updated: SkipConfig) {
        config = updated
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = RootDaemonController.saveConfig(updated)
            if (!ok) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@AppsActivity, "保存配置失败", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    inner class AppListAdapter : RecyclerView.Adapter<AppListAdapter.VH>() {
        private var items: List<AppEntry> = emptyList()

        fun submit(list: List<AppEntry>) {
            items = list
            notifyDataSetChanged()
        }

        inner class VH(val b: ItemAppBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemAppBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.b.ivAppIcon.setImageDrawable(item.icon)
            holder.b.tvAppName.text = item.label
            holder.b.tvAppPkg.text = item.packageName

            holder.b.cbWhitelist.setOnCheckedChangeListener(null)
            holder.b.cbForceGesture.setOnCheckedChangeListener(null)

            holder.b.cbWhitelist.isChecked = item.packageName in config.whitelistPackages
            holder.b.cbForceGesture.isChecked = item.packageName in config.forceGesturePackages

            holder.b.cbWhitelist.setOnCheckedChangeListener { _, checked ->
                val next = config.whitelistPackages.toMutableSet()
                if (checked) next.add(item.packageName) else next.remove(item.packageName)
                persistConfig(config.copy(whitelistPackages = next))
            }
            holder.b.cbForceGesture.setOnCheckedChangeListener { _, checked ->
                val next = config.forceGesturePackages.toMutableSet()
                if (checked) next.add(item.packageName) else next.remove(item.packageName)
                persistConfig(config.copy(forceGesturePackages = next))
            }
        }
    }
}
