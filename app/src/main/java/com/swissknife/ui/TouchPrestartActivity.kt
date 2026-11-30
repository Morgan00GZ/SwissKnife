package com.swissknife.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.ScrollView
import android.widget.TextView
import com.swissknife.R
import com.swissknife.core.BaseActivity
import com.swissknife.core.Prefs
import com.swissknife.core.ShizukuShell
import com.swissknife.core.Tone
import com.swissknife.system.TouchPrestart

/**
 * 「关闭触摸预启动」功能页。
 *
 * 骨架与其它功能页完全一致（返回 / 标题 / 说明 / 当前状态 / 依赖 / 怎么用），
 * 开关留在首页，这里不重复放。
 *
 * ## 为什么这一页必须把"实测结论"写在页面上
 *
 * 2026-11-30 在本机（25098PN5AC / HyperOS 4.0.8.0）做了四组取证，**都没有观测到预启动行为**：
 * 滑动桌面 20 秒零新进程、按住图标 3 秒零新进程、滑动 33 秒磁盘读仅 68 KB、
 * 点击打开的进程与界面时间差无法与冷启动区分。桌面的高 CPU 已确认来自
 * Flutter/Impeller 的每帧重绘（`Pipeline=Impeller (Vulkan)`）。
 *
 * 也就是说：这个开关写进去，用户很可能感知不到任何变化。
 * 把这一点写在页面上，比让用户以为"开了就省电"更负责——功能可以留，
 * 但不能替系统圆一个没被证实的说法。
 */
class TouchPrestartActivity : BaseActivity() {

    private lateinit var prefs: Prefs

    private lateinit var switchValue: TextView
    private lateinit var sentinelValue: TextView
    private lateinit var listValue: TextView
    private lateinit var channelValue: TextView
    private lateinit var lastValue: TextView
    private lateinit var sampleNote: TextView
    private lateinit var samplesValue: TextView
    private lateinit var rawValue: TextView
    private lateinit var writeValue: TextView
    private lateinit var shizukuValue: TextView

    private val listener: () -> Unit = {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) refresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        TouchPrestart.addListener(listener)
        // 对账：开关开着但系统值被重置（系统更新、用户手动 delete、别的工具改过）时补写一次。
        // 这条路径是功能页文案 tp_rule_4 承诺的行为，不能只写在文案里。
        // 内部会先看开关，关着时是空操作；写入走 Shizuku 串行队列，不阻塞界面。
        TouchPrestart.reconcile(this)
        refresh()
    }

    override fun onPause() {
        TouchPrestart.removeListener(listener)
        super.onPause()
    }

    private fun buildUi(): ScrollView {
        val page = featurePage(
            getString(R.string.feature_prestart),
            getString(R.string.tp_desc)
        )

        switchValue = page.status(getString(R.string.tp_switch))
        sentinelValue = page.status(getString(R.string.tp_sentinel))
        listValue = page.status(getString(R.string.tp_list))
        channelValue = page.status(getString(R.string.tp_channel))
        samplesValue = page.status(getString(R.string.tp_samples))
        lastValue = page.note()
        sampleNote = page.note()
        rawValue = page.raw()

        // 效果记录：一条按钮，先取一次快照。切换开关时也会自动记，这里只是让用户能随时打点。
        val box = page.content(R.string.tp_sample_section)
        box.addView(
            actionButton(getString(R.string.tp_sample_btn)) {
                TouchPrestart.manualSample(this)
                toast(getString(R.string.tp_sample_toast))
            }
        )

        // 依赖：本机实测直写无效，真正能写进去的只有 Shizuku，所以它排第一。
        // 「修改系统设置」仍列出来（别的 ROM 上可能可用），但状态与结论以回读为准。
        shizukuValue = page.dep(getString(R.string.label_shizuku)) { onShizukuClick() }
        writeValue = page.dep(getString(R.string.label_write_settings)) { onWriteSettingsClick() }

        page.steps(
            listOf(
                getString(R.string.tp_rule_1),
                getString(R.string.tp_rule_2),
                getString(R.string.tp_rule_3),
                getString(R.string.tp_rule_4),
                getString(R.string.tp_rule_6),
                getString(R.string.tp_rule_5)
            )
        )

        return page.build()
    }

    private fun onWriteSettingsClick() {
        if (TouchPrestart.canWriteDirectly(this)) {
            toast(getString(R.string.status_ok))
            return
        }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Throwable) {
        }
    }

    private fun onShizukuClick() {
        when {
            !ShizukuShell.isAvailable() -> toast(getString(R.string.toast_shizuku_missing))
            ShizukuShell.hasPermission() -> toast(getString(R.string.status_ok))
            else -> ShizukuShell.requestPermission()
        }
    }

    private fun refresh() {
        if (!::prefs.isInitialized) return
        val enabled = prefs.prestartEnabled
        val raw = TouchPrestart.readRaw(this)
        val hasSentinel = TouchPrestart.containsSentinel(raw)
        val size = TouchPrestart.blacklistSize(raw)

        setStatus(
            switchValue,
            getString(if (enabled) R.string.tp_on else R.string.tp_off),
            if (enabled) Tone.NEUTRAL else Tone.MUTED
        )

        // 以系统侧的值作事实，不以本地开关作事实：
        // 开关开着但值被系统刷新掉，这一行会如实显示"未写入"。
        setStatus(
            sentinelValue,
            getString(if (hasSentinel) R.string.tp_sentinel_yes else R.string.tp_sentinel_no),
            when {
                hasSentinel -> Tone.OK
                enabled -> Tone.WARN
                else -> Tone.MUTED
            }
        )

        setStatus(
            listValue,
            when {
                raw == null -> getString(R.string.tp_list_missing)
                size < 0 -> getString(R.string.tp_list_broken)
                else -> getString(R.string.tp_list_count, size)
            },
            if (size < 0) Tone.WARN else Tone.MUTED
        )

        val channel = TouchPrestart.channelName(this)
        setStatus(
            channelValue,
            channel,
            if (ShizukuShell.hasPermission()) Tone.OK else Tone.WARN
        )

        val last = prefs.prestartLastEvent
        lastValue.text = getString(R.string.tp_last) + "：" +
                (if (last.isBlank()) getString(R.string.tp_no_record) else last)

        setStatus(
            samplesValue,
            getString(R.string.tp_samples_value, prefs.prestartSamples),
            if (prefs.prestartSamples > 0) Tone.OK else Tone.MUTED
        )
        val sample = prefs.prestartLastSample
        sampleNote.text = getString(R.string.tp_sample_last) + "：" +
                (if (sample.isBlank()) getString(R.string.tp_sample_none) else sample)

        rawValue.text = if (raw == null) {
            getString(R.string.tp_raw_missing)
        } else {
            getString(R.string.tp_raw, raw)
        }

        applyAuth(writeValue, TouchPrestart.canWriteDirectly(this))
        applyAuth(shizukuValue, ShizukuShell.hasPermission())
    }
}
