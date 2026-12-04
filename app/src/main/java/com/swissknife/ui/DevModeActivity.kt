package com.swissknife.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView
import com.swissknife.R
import com.swissknife.core.BaseActivity
import com.swissknife.core.Prefs
import com.swissknife.core.ShizukuShell
import com.swissknife.core.Tone
import com.swissknife.dev.DevMode
import com.swissknife.keepalive.KeepAliveService

/**
 * 「开发模式」功能页。
 *
 * 骨架与「极致省电」页完全同构（[BaseActivity.featurePage]），开关只在首页。
 *
 * 为什么状态要分四行：三个条件与一个结果缺一不可——
 *
 * | 行 | 回答的问题 |
 * |---|---|
 * | USB 调试 | 开发者选项里那个总闸开了没 |
 * | 连电脑 | 是真连了电脑，还是只插了充电线 |
 * | 保持亮屏 | 系统设置 `stay_on_while_plugged_in` 里 USB 位是否已置 |
 *
 * 只看"保持亮屏"会误判：用户本来就开着「不锁定屏幕」时，它一直是"已开启"，
 * 但那不是本功能做的。所以上面两行必须一起看。
 */
class DevModeActivity : BaseActivity() {

    private lateinit var prefs: Prefs

    private lateinit var switchValue: TextView
    private lateinit var adbValue: TextView
    private lateinit var usbValue: TextView
    private lateinit var stayValue: TextView
    private lateinit var lastValue: TextView
    private lateinit var rawValue: TextView
    private lateinit var shizukuValue: TextView
    private lateinit var keepValue: TextView

    /** 插拔电脑时页面要跟着变（系统侧事件，本应用自己的开关没动）。 */
    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) = refresh()
    }

    /** 执行体的写入/还原完成回调；广播与它的先后不确定，两边都刷新才不会自相矛盾。 */
    private val stateListener: () -> Unit = {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) refresh()
        }
    }

    private var receiverRegistered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        DevMode.addListener(stateListener)
        if (!receiverRegistered) {
            try {
                val filter = IntentFilter().apply {
                    addAction(ACTION_USB_STATE)
                    addAction(Intent.ACTION_POWER_CONNECTED)
                    addAction(Intent.ACTION_POWER_DISCONNECTED)
                }
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    registerReceiver(usbReceiver, filter)
                }
                receiverRegistered = true
            } catch (_: Throwable) {
            }
        }
        refresh()
    }

    override fun onPause() {
        DevMode.removeListener(stateListener)
        if (receiverRegistered) {
            try {
                unregisterReceiver(usbReceiver)
            } catch (_: Throwable) {
            }
            receiverRegistered = false
        }
        super.onPause()
    }

    private fun buildUi(): ScrollView {
        val page = featurePage(
            getString(R.string.feature_dev_mode),
            getString(R.string.dm_desc)
        )

        switchValue = page.status(getString(R.string.dm_switch))
        adbValue = page.status(getString(R.string.dm_adb))
        usbValue = page.status(getString(R.string.dm_usb))
        stayValue = page.status(getString(R.string.dm_stay))
        lastValue = page.note()
        // 权威原始值：系统里真正存的那个位掩码，读不到就留空
        rawValue = page.raw()

        // 依赖只有 Shizuku（写 Global 设置）+ 后台常驻；不需要无障碍，所以不列
        shizukuValue = page.dep(getString(R.string.label_shizuku)) { onShizukuClick() }
        keepValue = page.dep(getString(R.string.label_keepalive)) { onKeepAliveClick() }

        page.steps(
            listOf(
                getString(R.string.dm_rule_1),
                getString(R.string.dm_rule_2),
                getString(R.string.dm_rule_3),
                getString(R.string.dm_rule_4),
                getString(R.string.dm_rule_5)
            )
        )
        page.footnote(getString(R.string.dm_footnote))

        return page.build()
    }

    private fun onShizukuClick() {
        when {
            !ShizukuShell.isAvailable() -> toast(getString(R.string.toast_shizuku_missing))
            ShizukuShell.hasPermission() -> toast(getString(R.string.status_ok))
            else -> ShizukuShell.requestPermission()
        }
    }

    private fun onKeepAliveClick() {
        when {
            KeepAliveService.isRunning() -> toast(getString(R.string.keep_running))
            !prefs.anyFeatureEnabled -> toast(getString(R.string.toast_need_feature_first))
            else -> {
                KeepAliveService.ensureRunning(this)
                toast(getString(R.string.keep_toast_started))
                refresh()
            }
        }
    }

    /** 先刷本地能立刻拿到的值，再异步问系统要三项事实。 */
    private fun refresh() {
        if (!::prefs.isInitialized) return
        val enabled = prefs.devModeEnabled
        setStatus(
            switchValue,
            getString(if (enabled) R.string.dm_switch_on else R.string.dm_switch_off),
            if (enabled) Tone.NEUTRAL else Tone.MUTED
        )
        setStatus(adbValue, getString(R.string.dm_reading), Tone.MUTED)
        setStatus(usbValue, getString(R.string.dm_reading), Tone.MUTED)
        setStatus(stayValue, getString(R.string.dm_reading), Tone.MUTED)

        val last = prefs.devModeLastEvent
        lastValue.text = getString(R.string.dm_last) + "：" +
                (if (last.isBlank()) getString(R.string.dm_no_record) else last)

        applyAuth(shizukuValue, ShizukuShell.hasPermission())
        applyAuth(keepValue, KeepAliveService.isRunning(), R.string.keep_running, R.string.keep_stopped)

        DevMode.queryState(this) { st ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (st == null) {
                    setStatus(adbValue, getString(R.string.status_unknown), Tone.WARN)
                    setStatus(usbValue, getString(R.string.status_unknown), Tone.WARN)
                    setStatus(stayValue, getString(R.string.status_unknown), Tone.WARN)
                    rawValue.text = ""
                    return@runOnUiThread
                }
                setStatus(
                    adbValue,
                    getString(if (st.adbEnabled) R.string.dm_adb_on else R.string.dm_adb_off),
                    if (st.adbEnabled) Tone.OK else Tone.MUTED
                )
                setStatus(
                    usbValue,
                    getString(if (st.usbLink) R.string.dm_usb_on else R.string.dm_usb_off),
                    if (st.usbLink) Tone.OK else Tone.MUTED
                )
                setStatus(
                    stayValue,
                    getString(
                        when {
                            !st.usbStayOn -> R.string.dm_stay_off
                            st.ownedByApp -> R.string.dm_stay_ours
                            else -> R.string.dm_stay_preset
                        }
                    ),
                    if (st.usbStayOn) Tone.OK else Tone.MUTED
                )
                rawValue.text = getString(
                    R.string.dm_raw, st.stayOn, DevMode.describeStayOn(st.stayOn)
                )

                // 写入是异步的，最近动作可能在本次刷新之后才更新，这里再取一次
                val latest = prefs.devModeLastEvent
                lastValue.text = getString(R.string.dm_last) + "：" +
                        (if (latest.isBlank()) getString(R.string.dm_no_record) else latest)
            }
        }
    }

    private companion object {
        /** 同 `DevMode.ACTION_USB_STATE`：`UsbManager` 里的那个常量在 compileSdk 不可见。 */
        const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"
    }
}