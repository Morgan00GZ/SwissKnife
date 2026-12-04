package com.swissknife.dev

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.BatteryManager
import android.provider.Settings
import android.util.Log
import com.swissknife.core.AppLog
import com.swissknife.core.Prefs
import com.swissknife.core.ShizukuShell
import com.swissknife.keepalive.KeepAliveService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「开发模式」的执行体：USB 调试打开、且真的连上电脑时，把屏幕设成保持常亮；
 * 断开与电脑的连接就关回去。
 *
 * ## 为什么不是"插上线就开"
 *
 * 用户明确要求**必须与充电线/充电器区别开**。只按"有没有插线"判断的话，
 * 每晚插充电器都会把屏幕钉亮一整夜，既费电又烧屏。
 *
 * 判据是两条同时成立：
 *
 * | 条件 | 读法 | 说明 |
 * |---|---|---|
 * | USB 调试已打开 | `Settings.Global.ADB_ENABLED` | 公开设置，应用直接可读，不需要权限 |
 * | 真的连上电脑 | `dumpsys usb` + `getprop init.svc.adbd` | 见下 |
 *
 * 第二条拆成三件事一起看，缺一不算：
 *
 * 1. `connected=true` —— USB 从设备已与 host 建立连接。**充电头/充电宝不会触发枚举**，
 *    所以这一条就把"充电器"排除了；
 * 2. `usb_data_status=enabled` 且当前端口 `data_role=device` —— 数据线是通的、
 *    手机处于从设备角色（只充电的线没有数据线芯，不会走到这里）；
 * 3. `init.svc.adbd` 为 `running` —— 调试守护真的在跑。只插线、没开调试时不成立。
 *
 * 实测（25098PN5AC / HyperOS，2026-12-04）：本机 `sys.usb.state` 是空的
 * （`sys.usb.config=adb` 只有配置没有状态），所以**不能**用那个属性当真值，
 * 必须走 `dumpsys usb`。它保留了 `getprop sys.usb.state` 作为老系统的兜底。
 *
 * ## 改的是哪个开关
 *
 * `settings put global stay_on_while_plugged_in <位掩码>`，即开发者选项里的「不锁定屏幕」。
 * 位定义与 [BatteryManager] 一致：AC=1、USB=2、无线=4、底座=8。
 *
 * **只置 USB 位**（`原值 or 2`），不写 7：本功能的场景就是"连电脑调试"，
 * 没有理由顺手把"插充电器也常亮"打开——那正是用户想避免的。
 *
 * ## 一次可恢复的改写
 *
 * 写之前把系统原值落盘（[Prefs.stayAwakeOriginal]），断开时**写回原值**而不是写 0：
 * 用户本来就开着「不锁定屏幕」（真机实测原值 15）的情况下，关功能不该把他的设置抹掉。
 * 原值已经含 USB 位时不记还原点，直接当作"无需改动"。
 *
 * ## 功耗
 *
 * 零轮询。只注册 USB_STATE / 电源插拔三个动态广播，事件驱动；
 * 且开关关着、也没有遗留改写时**连 shell 都不跑**。
 */
object DevMode {

    private const val TAG = "SwissKnife"

    /** `Settings.Global` 里的键；公开常量在不同版本可见性不一致，用字面量最稳。 */
    private const val KEY_STAY_ON = "stay_on_while_plugged_in"

    /**
     * USB 状态广播。`UsbManager.ACTION_USB_STATE` 在 compileSdk 里不可见（被标记 hide），
     * 所以用它的实际字符串；系统侧 UsbDeviceManager 发的就是这个 action。
     */
    private const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"

    /** `BATTERY_PLUGGED_USB`：只在 USB 供电（连电脑）时保持亮屏。 */
    private const val PLUGGED_USB = BatteryManager.BATTERY_PLUGGED_USB

    /** 二级页一次读到的四项事实。 */
    data class DevState(
        /** USB 调试开关是否打开。 */
        val adbEnabled: Boolean,
        /** 是否真的连着电脑（数据 + 调试链路都通）。 */
        val usbLink: Boolean,
        /** `stay_on_while_plugged_in` 的系统值。 */
        val stayOn: Int,
        /** 该值里是否含 USB 位（即"USB 供电时保持亮屏"已生效）。 */
        val usbStayOn: Boolean,
        /**
         * 这个"生效"是不是本应用写进去的。
         *
         * 为 false 而 [usbStayOn] 为 true 时，说明用户自己在开发者选项里勾了「不锁定屏幕」——
         * 界面必须把这两种情况分开说，否则用户会以为"开关没起作用"（其实是不需要它动手）。
         */
        val ownedByApp: Boolean
    )

    @Volatile
    private var receiver: BroadcastReceiver? = null

    @Volatile
    private var host: Context? = null

    /** 只用于写日志的上下文；入口可能早于 [attach]（首页开关先于服务创建）。 */
    @Volatile
    private var logCtx: Context? = null

    /** 状态变化回调（二级页用），回调在工作线程上，调用方自己切主线程。 */
    private val listeners = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()

    // ---------------- 生命周期 ----------------

    /**
     * 挂到常驻进程上（由 [KeepAliveService.onCreate] 调用）。
     *
     * 幂等；挂上后立刻对账一次——进程可能在"线已经连着"之后才起来（开机、被杀重建），
     * 那时不会有任何广播，只有对账能收敛到正确状态。
     */
    fun attach(context: Context) {
        val app = context.applicationContext
        host = app
        logCtx = app
        if (receiver == null) {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    when (intent?.action) {
                        ACTION_USB_STATE -> reconcile(app, "USB 状态变化")
                        Intent.ACTION_POWER_CONNECTED -> reconcile(app, "接上电源")
                        Intent.ACTION_POWER_DISCONNECTED -> reconcile(app, "断开电源")
                    }
                }
            }
            try {
                val filter = IntentFilter().apply {
                    addAction(ACTION_USB_STATE)
                    addAction(Intent.ACTION_POWER_CONNECTED)
                    addAction(Intent.ACTION_POWER_DISCONNECTED)
                }
                // 三个都是系统广播，NOT_EXPORTED 即可收到，不必暴露给第三方应用。
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    app.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    app.registerReceiver(r, filter)
                }
                receiver = r
            } catch (t: Throwable) {
                Log.w(TAG, "USB 广播注册失败", t)
                log("USB 广播注册失败：$t")
            }
        }
        reconcile(app, "服务启动")
    }

    /** 从常驻进程摘除（[KeepAliveService.onDestroy]）。 */
    fun detach() {
        val r = receiver ?: return
        try {
            host?.unregisterReceiver(r)
        } catch (_: Throwable) {
        }
        receiver = null
        host = null
    }

    /** 首页开关变化后调用。关掉时立即还原，不等拔线。 */
    fun onSwitchChanged(context: Context) {
        reconcile(context, "开关变化")
    }

    fun addListener(l: () -> Unit) {
        listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    // ---------------- 对账 ----------------

    /**
     * 以"开关 && USB 调试 && 连着电脑"为唯一目标态，把系统设置推过去。
     *
     * 所有入口都走同一个函数：USB 广播、开关变化、服务启动。
     * 广播会因进程被冻结/Doze 而丢失，只有"每次按当前事实收敛"才能自愈。
     * shell 操作都在 [ShizukuShell] 的单线程队列里串行，连续对账不会交叉写坏。
     */
    fun reconcile(context: Context, reason: String) {
        val app = context.applicationContext
        logCtx = app
        ShizukuShell.submit {
            try {
                doReconcile(app, reason)
            } catch (t: Throwable) {
                Log.w(TAG, "对账异常", t)
                log("对账异常（$reason）：$t")
            }
        }
    }

    private fun doReconcile(app: Context, reason: String) {
        val prefs = Prefs(app)

        // 功能关着且没有遗留改写 → 什么都不做（绝大多数广播走这里，零 shell）
        if (!prefs.devModeEnabled && !prefs.stayAwakeActive) return

        if (!ShizukuShell.hasPermission()) {
            note(prefs, "失败：Shizuku 未连接（$reason）")
            return
        }

        val adbEnabled = isAdbEnabled(app)
        // 调试没开就根本不用问 USB：省一次 dumpsys
        val usbLink = adbEnabled && readUsbLink()
        val want = prefs.devModeEnabled && adbEnabled && usbLink

        val current = readStayOn(app)
        if (current < 0) {
            note(prefs, "失败：读不到保持亮屏设置（$reason）")
            return
        }

        if (want) {
            // 已经是我们处理过的状态，且系统值没被外部改掉 → 安静返回
            if (prefs.stayAwakeActive && current and PLUGGED_USB != 0) return
            if (current and PLUGGED_USB != 0) {
                // 用户本来就开着「不锁定屏幕」：不记还原点，免得关功能时抹掉他的设置
                prefs.stayAwakeActive = false
                note(prefs, "已保持亮屏，无需改动（$reason）")
                return
            }
            val target = current or PLUGGED_USB
            if (writeStayOn(app, target)) {
                prefs.stayAwakeOriginal = current
                prefs.stayAwakeActive = true
                note(prefs, "已开启保持亮屏（$reason）")
                KeepAliveService.refresh()
            } else {
                note(prefs, "失败：写入未生效（$reason）")
            }
            return
        }

        // 目标态是"关"，但当前仍是我们改过的状态 → 还原
        if (!prefs.stayAwakeActive) return
        val original = prefs.stayAwakeOriginal
        val target = if (original >= 0) original else 0
        if (writeStayOn(app, target)) {
            prefs.stayAwakeActive = false
            note(prefs, "已关闭保持亮屏（$reason）")
            KeepAliveService.refresh()
        } else {
            // 还原失败必须保留 active：下一个入口会再试，
            // 否则系统里会永远留着"USB 常亮"而应用再没有"我欠一次还原"的记录
            note(prefs, "失败：还原未生效（$reason）")
        }
    }

    // ---------------- 读系统侧事实 ----------------

    /** USB 调试开关。读公开的 `Settings.Global`，任何权限都不需要。 */
    private fun isAdbEnabled(app: Context): Boolean = try {
        Settings.Global.getInt(app.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
    } catch (_: Throwable) {
        false
    }

    /** 当前 `stay_on_while_plugged_in` 的值；读不到返回 -1。 */
    private fun readStayOn(app: Context): Int = try {
        Settings.Global.getInt(app.contentResolver, KEY_STAY_ON, 0)
    } catch (_: Throwable) {
        -1
    }

    /**
     * 是否真的连着电脑（见类注释的三条判据）。
     *
     * `dumpsys usb` 的格式各厂商有差异，所以缺某个字段时**不作为否决项**，
     * 只有明确读到"没连/数据禁用/host 角色"才判否；完全读不到时退回 `sys.usb.state`。
     */
    private fun readUsbLink(): Boolean {
        val dump = ShizukuShell.execSync("dumpsys usb")
        if (dump != null && dump.isNotBlank()) {
            if (!dump.contains("connected=true")) return false
            if (dump.contains("usb_data_status=") && !dump.contains("usb_data_status=enabled")) {
                return false
            }
            if (dump.contains("data_role=") &&
                !Regex("""current_mode=ufp[\s\S]{0,240}?data_role=device""").containsMatchIn(dump)
            ) {
                return false
            }
            return adbdRunning()
        }
        // 老系统兜底：有些机型只有 sys.usb.state，值为 "mtp,adb" / "charging" 这类
        val state = ShizukuShell.execSync("getprop sys.usb.state")?.trim().orEmpty()
        return state.split(',').any { it.trim() == "adb" } && adbdRunning()
    }

    /** 调试守护是否在跑。只插线不开调试时为 stopped，这一条用来排除"纯充电线"。 */
    private fun adbdRunning(): Boolean =
        ShizukuShell.execSync("getprop init.svc.adbd")?.trim() == "running"

    /**
     * 写设置并回读校验。
     *
     * `settings put` 成功时没有输出，返回码也拿不到，所以**只能回读**下结论。
     * 回读留一次短重试：Settings 的落库与实际生效偶尔差一拍（同 Saver4G 的 `writeMask`）。
     */
    private fun writeStayOn(app: Context, value: Int): Boolean {
        val out = ShizukuShell.execSync("settings put global $KEY_STAY_ON $value") ?: return false
        if (out.isNotBlank() && out.contains("Error", ignoreCase = true)) {
            log("写入被拒（$value）：${out.trim().take(120)}")
            return false
        }
        repeat(2) { attempt ->
            if (readStayOn(app) == value) return true
            if (attempt == 0) {
                // 这里在 Shizuku 的工作线程上，sleep 不影响界面
                try {
                    Thread.sleep(300)
                } catch (_: InterruptedException) {
                }
            }
        }
        return false
    }

    /** 给二级页取权威值。回调在 Shizuku 串行线程上。 */
    fun queryState(app: Context, onResult: (DevState?) -> Unit) {
        val ctx = app.applicationContext
        ShizukuShell.submit {
            val adbEnabled = isAdbEnabled(ctx)
            val usbLink = adbEnabled && readUsbLink()
            val stayOn = readStayOn(ctx)
            onResult(
                if (stayOn < 0) null
                else DevState(
                    adbEnabled = adbEnabled,
                    usbLink = usbLink,
                    stayOn = stayOn,
                    usbStayOn = stayOn and PLUGGED_USB != 0,
                    ownedByApp = Prefs(ctx).stayAwakeActive
                )
            )
        }
    }

    /**
     * 把位掩码翻成人话，例如 `2` → `电脑（USB）`、`15` → `充电器 + 电脑 + 无线 + 底座`。
     * 只用于二级页的原始值行，不参与任何判断。
     */
    fun describeStayOn(value: Int): String {
        if (value <= 0) return "全都不保持"
        val parts = ArrayList<String>(4)
        if (value and BatteryManager.BATTERY_PLUGGED_AC != 0) parts.add("充电器")
        if (value and BatteryManager.BATTERY_PLUGGED_USB != 0) parts.add("电脑（USB）")
        if (value and BatteryManager.BATTERY_PLUGGED_WIRELESS != 0) parts.add("无线")
        if (value and 8 != 0) parts.add("底座")
        return if (parts.isEmpty()) "其它（$value）" else parts.joinToString(" + ")
    }

    // ---------------- 杂项 ----------------

    private fun note(prefs: Prefs, text: String) {
        val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
        prefs.devModeLastEvent = "$stamp $text"
        log(text)
        listeners.forEach { cb ->
            try {
                cb()
            } catch (_: Throwable) {
            }
        }
    }

    /** 写 `watch.log`，带 `[开发模式]` 前缀。 */
    private fun log(msg: String) {
        AppLog.watch(logCtx ?: host, msg, "开发模式")
    }
}