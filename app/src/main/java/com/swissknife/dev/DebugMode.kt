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
 * 「调试模式」的执行体：USB 调试打开、且真的连上电脑时，把屏幕设成保持常亮；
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
 * | 真的连上电脑 | `dumpsys usb` 的 `device_manager` | 见下 |
 *
 * 第二条拆成两件事，缺一不算：
 *
 * 1. `connected=true` —— 有设备插上（VBUS 检测到）；
 * 2. **`configured=true`** —— USB 配置已由**主机下发 `SET_CONFIGURATION`** 完成。
 *    这是"电脑"与"充电器"的真正分水岭：充电器不是 USB 主机，永远不会让这一位置真。
 *    端口还必须是 `current_mode=ufp`（手机作从设备），插 OTG 外设时是 `dfp`，不算连电脑。
 *
 * ⚠️ **2026-12-11 修正**：原判据还要求 `init.svc.adbd == running`，并把
 * `usb_data_status` / `data_role` 当作"数据线通"的证据。实测本机无线调试常开
 * （`service.adb.tcp.port=5555`），adbd **常驻 running**，那条恒真；
 * 插充电器时 `connected` 又会因接触抖动时真时假 —— 于是"同一个充电器有时开有时不开"。
 * 现在只认 `configured`，并把 `usb_data_status` 从判据里去掉（它在充电器上同样是 enabled，没有区分力）。
 *
 * 实测（25098PN5AC / HyperOS，2026-12-04）：本机 `sys.usb.state` 是空的
 * （`sys.usb.config=adb` 只有配置没有状态），所以**不能**用那个属性当真值，
 * 必须走 `dumpsys usb`；`getprop sys.usb.state` 只作为拿不到 dumpsys 时的兜底。
 *
 * ## 改的是哪个开关
 *
 * `settings put global stay_on_while_plugged_in <位掩码>`，即开发者选项里的「不锁定屏幕」。
 * 位定义与 [BatteryManager] 一致：AC=1、USB=2、无线=4、底座=8。
 *
 * **行为就是"勾上 / 取消勾选"**（用户 2026-12-04 定的口径，不用"原值 or 位"那套）：
 *
 * - 两个条件满足 → 写 [TARGET_ON]（7，等于手动勾选「不锁定屏幕」）
 * - 断开 / 关 USB 调试 / 关功能 → 写 [TARGET_OFF]（0，等于取消勾选）
 *
 * 因此会覆盖用户原有的勾选状态。这是用户明确要的简化：不做"原值已含 USB 位就跳过"
 * 那种判断，插上就开、拔掉就关，行为可预测。
 *
 * ## 为什么要记一个 active 标记
 *
 * 只为一件事：**功能从没生效过时，不许去碰用户的设置**。
 * 功能关着、也从没写过，却因为某个广播跑来写 0，会把用户自己勾的「不锁定屏幕」清掉。
 * 所以 `stayAwakeActive` 只表示"我写过、关闭时该由我关回去"，[Prefs] 里要落盘
 * （进程被冻结/杀死后仍要知道欠一次关闭）。
 *
 * ## 功耗
 *
 * 零轮询。只注册 USB_STATE / 电源插拔三个动态广播，事件驱动；
 * 开关关着、也没有遗留改写时**连 shell 都不跑**。
 */
object DebugMode {

    private const val TAG = "SwissKnife"

    /** `Settings.Global` 里的键；公开常量在不同版本可见性不一致，用字面量最稳。 */
    private const val KEY_STAY_ON = "stay_on_while_plugged_in"

    /**
     * USB 状态广播。`UsbManager.ACTION_USB_STATE` 在 compileSdk 里不可见（被标记 hide），
     * 所以用它的实际字符串；系统侧 UsbDeviceManager 发的就是这个 action。
     */
    private const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"

    /** "打开"写什么：AC|USB|无线|底座，等同于开发者选项里勾上「不锁定屏幕」。 */
    private const val TARGET_ON = 7

    /** "关闭"写什么：全不保持，等同于取消勾选。 */
    private const val TARGET_OFF = 0

    /** `BATTERY_PLUGGED_USB`：判断系统值里有没有 USB 位，仅用于界面显示。 */
    private const val PLUGGED_USB = BatteryManager.BATTERY_PLUGGED_USB

    /** 二级页一次读到的事实。 */
    data class DevState(
        /** USB 调试开关是否打开。 */
        val adbEnabled: Boolean,
        /** 是否真的连着电脑（数据 + 调试链路都通）。 */
        val usbLink: Boolean,
        /** `stay_on_while_plugged_in` 的系统值。 */
        val stayOn: Int,
        /** 该值里是否含 USB 位（即"USB 供电时保持亮屏"已生效）。 */
        val usbStayOn: Boolean
    )

    @Volatile
    private var receiver: BroadcastReceiver? = null

    @Volatile
    private var host: Context? = null

    /** 只用于写日志的上下文；入口可能早于 [attach]（首页开关先于服务创建）。 */
    @Volatile
    private var logCtx: Context? = null

    /**
     * 最近一次读到的 USB 原始判据，形如 `connected=true configured=true mode=ufp`。
     * 只进日志，不进界面——排查"这次到底算不算连电脑"时，这是唯一能回答的数据。
     */
    @Volatile
    private var lastUsbDetail = "-"

    /**
     * 上一次写进日志的判据串（去重）。
     *
     * 为什么要记：**不动作的事件原本不留任何痕迹**。用户报"插充电器有时会开有时不会"，
     * 而"没开"的那几次在日志里完全空白，等于无法自证。现在每次对账都记一行原始值，
     * 内容没变不重复写 —— 插充电器时翻日志就能看到 `configured=false`，不必等故障复现。
     */
    @Volatile
    private var lastLoggedUsb = ""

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
        if (!prefs.debugModeEnabled && !prefs.stayAwakeActive) return

        if (!ShizukuShell.hasPermission()) {
            note(prefs, "失败：Shizuku 未连接（$reason）")
            return
        }

        val adbEnabled = isAdbEnabled(app)
        // 调试没开就根本不用问 USB：省一次 dumpsys
        var usbLink = adbEnabled && readUsbLink()
        // 插拔瞬间 dumpsys 会抖（connected 时真时假，用户实测"同一充电器有时开有时不开"）：
        // 结果与当前记账不一致 = 马上要翻转状态，隔 400 ms 再确认一次，避免一次抖动就改系统设置。
        // 这里在 Shizuku 的串行线程上，sleep 不碰界面。
        if (adbEnabled && usbLink != prefs.stayAwakeActive) {
            try {
                Thread.sleep(400)
            } catch (_: InterruptedException) {
            }
            usbLink = readUsbLink()
        }
        val want = prefs.debugModeEnabled && adbEnabled && usbLink

        // 每次对账都把原始判据留一行（内容没变不重复写）。这是"插充电器到底判成了什么"
        // 唯一的取证途径：不动作的分支原本什么都不写。
        logUsb("adb=$adbEnabled $lastUsbDetail")

        val current = readStayOn(app)
        if (current < 0) {
            note(prefs, "失败：读不到保持亮屏设置（$reason）")
            return
        }

        if (want) {
            // 已经写过、且系统值仍是我们设的 → 安静返回（插拔时同一状态不重复写）
            if (prefs.stayAwakeActive && current == TARGET_ON) return
            log("确认连电脑（$reason）：$lastUsbDetail")
            if (writeStayOn(app, TARGET_ON)) {
                prefs.stayAwakeActive = true
                note(prefs, "已打开保持亮屏（$reason）")
                KeepAliveService.refresh()
            } else {
                note(prefs, "失败：写入未生效（$reason）")
            }
            return
        }

        // 目标态是"关"。只有本应用写过，才由本应用关回去；
        // 从没生效过的功能不许碰用户的设置（否则一按开关就把人家勾好的清掉）
        if (!prefs.stayAwakeActive) return
        if (current == TARGET_OFF) {
            // 已经是关的（用户自己关了），只需把记账清掉，不必再写一次
            prefs.stayAwakeActive = false
            note(prefs, "已关闭保持亮屏（$reason）")
            return
        }
        log("判定已非电脑连接（$reason）：$lastUsbDetail")
        if (writeStayOn(app, TARGET_OFF)) {
            prefs.stayAwakeActive = false
            note(prefs, "已关闭保持亮屏（$reason）")
            KeepAliveService.refresh()
        } else {
            // 关闭失败必须保留 active：下一个入口会再试，
            // 否则系统里会永远留着"保持亮屏"而应用再没有"我欠一次关闭"的记录
            note(prefs, "失败：关闭未生效（$reason）")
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
     * 是否真的连着电脑。
     *
     * ## 判据（2026-12-11 修正：原判据会把充电器误判成电脑）
     *
     * | 条件 | 来源 | 为什么是它 |
     * |---|---|---|
     * | USB 调试已开 | `Settings.Global.ADB_ENABLED` | 用户的第一个前提 |
     * | `connected=true` | `dumpsys usb` 的 `device_manager` | 有设备插上（VBUS 检测） |
     * | **`configured=true`** | 同上 | **真正的分水岭**：USB 配置要由主机下发 `SET_CONFIGURATION` 才置位，充电器不是主机，永远到不了这一步 |
     * | 端口 `current_mode=ufp` | 同上 | 手机是"从设备"；插 OTG 外设时是 `dfp`，那不是电脑 |
     *
     * ## 为什么删掉了 `init.svc.adbd == running`
     *
     * 本机无线调试常开（`service.adb.tcp.port=5555`），adbd **常驻 running**，
     * 这条判据恒真、等于没有判据。2026-12-11 用户实测"插充电器也会打开屏幕常亮"，
     * 根因就是它——插充电器时 `connected` 可能为真（接触抖动），
     * 而 `usb_data_status` / `data_role` 在充电器上同样是正常值，最后一道 `adbd` 又恒真。
     *
     * ## 读不到就判否
     *
     * `dumpsys usb` 的格式各厂商有差异：取不到 `device_manager` 段时退回 `sys.usb.state`；
     * 字段缺失一律按"不是电脑"处理 —— 宁可这次不开，也不要在充电器上把屏幕钉亮。
     */
    private fun readUsbLink(): Boolean {
        val dump = ShizukuShell.execSync("dumpsys usb")
        if (dump.isNullOrBlank()) return legacyUsbLink()
        val dm = dump
            .substringAfter("device_manager={", "")
            .substringBefore("host_manager=")
        if (dm.isBlank()) return legacyUsbLink()

        val connected = Regex("""\bconnected=(true|false)""")
            .find(dm)?.groupValues?.get(1)?.toBoolean() == true
        val configured = Regex("""\bconfigured=(true|false)""")
            .find(dm)?.groupValues?.get(1)?.toBoolean() == true
        // 只在存在该字段时检查：老机型没有 port_manager 段
        val mode = Regex("""current_mode=(\w+)""").find(dump)?.groupValues?.get(1)

        lastUsbDetail = "connected=$connected configured=$configured mode=${mode ?: "-"}"

        if (!connected || !configured) return false
        if (mode != null && mode != "ufp") return false
        return true
    }

    /**
     * 老系统兜底：没有 `device_manager` 段时，只能看 `sys.usb.state` 是否含 `adb`。
     *
     * 注意这是**弱判据**（本机该属性为空），只在拿不到 dumpsys 的机型上生效；
     * `adb` 在 state 里出现，至少说明 USB 功能集包含调试接口，而不是纯充电。
     */
    private fun legacyUsbLink(): Boolean {
        val state = ShizukuShell.execSync("getprop sys.usb.state")?.trim().orEmpty()
        lastUsbDetail = "sys.usb.state=${state.ifBlank { "-" }}"
        return state.split(',').any { it.trim() == "adb" }
    }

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
                    usbStayOn = stayOn and PLUGGED_USB != 0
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
        prefs.debugModeLastEvent = "$stamp $text"
        log(text)
        listeners.forEach { cb ->
            try {
                cb()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 写一行 USB 判据（内容与上次相同则跳过）。
     *
     * 存在的唯一理由：**不动作的分支原本什么都不写**。"插充电器没触发"在旧日志里是空白，
     * 用户无法自证、我也无法复盘。现在充电器插上就能看到 `configured=false`，一眼定案。
     */
    private fun logUsb(detail: String) {
        if (detail == lastLoggedUsb) return
        lastLoggedUsb = detail
        log("USB 判据：$detail")
    }

    /** 写 `watch.log`，带 `[调试模式]` 前缀。 */
    private fun log(msg: String) {
        AppLog.watch(logCtx ?: host, msg, "调试模式")
    }
}