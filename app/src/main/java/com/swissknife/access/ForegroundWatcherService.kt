package com.swissknife.access

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import com.swissknife.core.AppLog
import com.swissknife.core.Prefs
import com.swissknife.core.ShizukuShell
import com.swissknife.esr.BreakNotifier
import com.swissknife.esr.BreakOverlay
import com.swissknife.esr.MediaPauseHelper
import com.swissknife.inject.ScrollInjector
import com.swissknife.keepalive.KeepAliveService
import java.util.Locale
import kotlin.math.abs

/**
 * 悬浮球：所有需要"系统级点击"的功能共用的入口。
 *
 * 显隐完全由用户控制（功能开关 / 长按收起），不做任何前台应用判断。
 *
 * 为什么不自动显隐（三天实测结论，均已验证）：
 *   1. 无障碍服务会随机进入"绑定但未连接"的僵尸态：系统把它列在启用列表里，
 *      但 onServiceConnected 不执行、事件也不分发。每次只能手动重连救活一段时间。
 *   2. 即使服务正常，不同应用恢复时的行为也不一致：有的会重建窗口从而产生事件，
 *      有的（如微信）完全不发。
 *   3. Handler 的延迟消息在这台机器上会被丢弃（实测只执行一次就没了），
 *      所以任何"隔一会儿再查一次"的兜底都不可靠。
 *   结论：球的显隐只能由用户决定，但球一旦创建就独立于服务存在，服务僵尸也不影响点击。
 */
class ForegroundWatcherService : AccessibilityService() {

    private lateinit var prefs: Prefs
    private val main = Handler(Looper.getMainLooper())

    private var wm: WindowManager? = null

    /** 「强制滑动」的球：点一下补一次滑动。 */
    private var ball: TextView? = null

    // ---------------- 「悬浮时间」的球（2026-11-16，与上面那个完全独立） ----------------
    //
    // 两个功能、两个球：各有各的开关、坐标、长按关闭。刻意不复用同一个 View ——
    // 复用就要把"点一下做什么"做成分支，而这两个球的点击语义根本不同（补滑 vs 无动作），
    // 共用一个控件只会让两边都不敢改。

    /** 时间球。 */
    private var clockBall: TextView? = null

    /** 秒循环是否已挂上，防止重复 postDelayed 叠出多条链。 */
    private var clockTicking = false

    /**
     * 最近一次已知的屏幕状态（主线程读写）。
     *
     * 为什么需要它：灭屏时 `onScreenState(false)` 会 `removeCallbacks` 停链，但如果那一跳
     * 已经出队正在执行，`removeCallbacks` 拦不住，它跑完会 `scheduleClockTick()` 把链重新挂上
     * ——链在灭屏后继续每秒醒一次，直到下次亮屏。用这个标志在 runnable 开头短路即可，
     * 不引入任何 IPC（每秒问一次 PowerManager 才是真正的浪费）。
     */
    private var screenOn = true

    /** 上次真正刷新文字的时间，用来判断循环是否被系统丢弃并兜底重挂。 */
    private var lastClockTickAt = 0L

    /** 只在主线程用，所以复用一份 Calendar；顺带避免每秒 new Date。 */
    private val clockCal = java.util.Calendar.getInstance()

    /**
     * 一个球的拖动状态。
     *
     * 两个球**各持一份**：以前共用同一组 `downRawX/startX/dragging/downAt`，
     * 两指同时按在滑动球与时间球上时，后按下的一指会覆盖前一个球的状态，
     * 表现为"拖着拖着球突然跳回起点"。各自一份就互不相干。
     */
    private class DragState {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var downAt = 0L
        var dragging = false
    }

    private val ballDrag = DragState()
    private val clockDrag = DragState()

    /** 上次检查常驻服务是否存活的时间，用于节流（避免每条事件都碰一次 AMS）。 */
    private var lastWatchdogAt = 0L

    // ---------------- 休息浮窗（「护眼休息」功能） ----------------
    //
    // 浮窗是 TYPE_ACCESSIBILITY_OVERLAY，只能由无障碍服务添加，所以窗口的生命周期挂在这里；
    // "什么时候该弹"由 com.swissknife.esr.EyeBreak 决定，这里只负责画、收、置顶与按键。
    // 下面的分支全部以「浮窗正在显示」为前提，浮窗不在时第一行就返回，
    // 对悬浮球与保活路径零影响，也不新增任何事件订阅类型。

    private var breakOverlay: BreakOverlay? = null
    private var breakFinish: (() -> Unit)? = null
    private var volumeDownCount = 0

    /** 上次把浮窗重新置顶的时间，用于节流 */
    private var lastReattachAt = 0L

    private var callListenerRegistered = false

    /**
     * 来电阻断。浮窗层级高于来电界面，不处理会导致漏接电话，因此只在浮窗存续期间注册，
     * 一响铃立刻撤掉浮窗。无 READ_PHONE_STATE 权限时注册会抛异常，降级为窗口名检测。
     */
    @Suppress("DEPRECATION")
    private val phoneStateListener = object : PhoneStateListener() {
        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
            if (state == TelephonyManager.CALL_STATE_RINGING) {
                main.post { if (breakOverlay?.isShowing == true) dismissBreak("响铃") }
            }
        }
    }

    /** 开关一变就同步球的去留，并同步常驻服务的起停。 */
    private val prefListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                Prefs.KEY_FS_ENABLED -> {
                    syncBall()
                    // 有功能开启才需要常驻；全部关闭就让服务退出，不白占通知栏
                    KeepAliveService.sync(this@ForegroundWatcherService)
                }
                Prefs.KEY_BALL_LABEL -> {
                    ball?.text = formatLabel(prefs.ballLabel)
                    KeepAliveService.refresh()
                }
                Prefs.KEY_CLOCK_ENABLED -> {
                    syncClockBall()
                    KeepAliveService.sync(this@ForegroundWatcherService)
                }
                // 这两个开关的入口在首页，首页自己也会 sync 一次；这里再兜一次是因为
                // 开关状态就是保活的唯一判据，宁可多一次幂等调用，也不要漏掉一次起停。
                Prefs.KEY_EYE_BREAK_ENABLED,
                Prefs.KEY_BRIGHT_GUARD_ENABLED -> KeepAliveService.sync(this@ForegroundWatcherService)
            }
        }

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = Prefs(this)
        wm = getSystemService(WindowManager::class.java)
        instance = this
        try {
            getSharedPreferences("swissknife", MODE_PRIVATE)
                .registerOnSharedPreferenceChangeListener(prefListener)
        } catch (_: Throwable) {
        }
        syncAllBalls()
        // 保活第 5 层：系统重启或覆盖安装后会把已启用的无障碍服务重新绑定，
        // 这里顺势把常驻服务拉起来——这条路径能绕开厂商的自启动管理，比 BOOT_COMPLETED 可靠。
        KeepAliveService.sync(this)
        log("服务已连接")
    }

    override fun onDestroy() {
        try {
            getSharedPreferences("swissknife", MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(prefListener)
        } catch (_: Throwable) {
        }
        // 浮窗不能比服务活得久：服务没了就没有窗口 token，残留窗口会挂在屏幕上谁也收不掉。
        // 注意：**这条路径不会有结束提示**（休息没走完，提示反而是错的），
        // 但它是"用户看到窗口消失却什么也没响"的一个真实来源，所以要留日志。
        if (breakOverlay?.isShowing == true) log("无障碍服务销毁时浮窗仍在显示（本次不会有结束提示）")
        breakOverlay?.hide()
        breakOverlay = null
        breakFinish = null
        unregisterCallListener()
        removeBall()
        removeClockBall()
        instance = null
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    /**
     * 不消费任何无障碍事件做业务：悬浮球显隐由用户控制，休息浮窗的"什么时候弹"由 EyeBreak 决定。
     * 但事件本身可以当"心跳"用——保活第 2 层就挂在这里，见 [checkKeepAlive]。
     *
     * 浮窗存续期间额外做两件收尾的事（都只用已订阅的 typeWindowStateChanged，不新增订阅）：
     * 来电/通话界面抢占时立刻撤窗；用户切到别的应用时把浮窗重新置顶。
     * 浮窗不在时第一行就返回，这条路径对悬浮球没有任何影响。
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        checkKeepAlive()

        if (breakOverlay?.isShowing != true) return
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        // 来电/通话界面优先：立即撤掉浮窗，宁可少挡一次也不能漏接电话
        if (isCallUi(pkg)) {
            dismissBreak("来电界面")
            return
        }
        // 本应用与系统界面不处理
        if (pkg == packageName || pkg == SYSTEM_UI) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastReattachAt < REATTACH_THROTTLE_MS) return
        lastReattachAt = now
        breakOverlay?.bringToFront()
    }

    /** 无通话状态权限时的兜底：靠窗口包名识别来电界面 */
    private fun isCallUi(pkg: String): Boolean {
        val p = pkg.lowercase()
        return p.contains("incallui") || p.contains("incall") || p.contains("dialer")
    }

    // ---------------- 休息浮窗的接口（由 EyeBreak 调用） ----------------

    fun isBreakShowing(): Boolean = breakOverlay?.isShowing == true

    /** 返回 false 表示当前无法显示（无障碍未就绪或已在显示中） */
    fun showBreak(seconds: Int, onFinish: () -> Unit): Boolean {
        if (breakOverlay?.isShowing == true) return false

        val view = BreakOverlay(this)
        breakOverlay = view
        breakFinish = onFinish
        volumeDownCount = 0
        view.onPauseToggle = { paused -> MediaPauseHelper.setPaused(this, paused) }
        view.onRingBell = { BreakNotifier.notifyBreakEnd(this) }
        registerCallListener()

        val ok = view.show(seconds) { dismissBreak("倒计时结束") }
        if (!ok) {
            unregisterCallListener()
            breakOverlay = null
            breakFinish = null
        } else {
            log("休息浮窗已显示 ${seconds}s")
        }
        return ok
    }

    /**
     * 收起浮窗。[reason] 只用于日志：自然结束、来电、紧急脱出、服务销毁都会走到这里，
     * 事后要能分清"到底走完了还是被提前收掉"——这两种情况用户看到的都是"窗口没了"。
     */
    fun dismissBreak(reason: String = "未标注") {
        log("浮窗收起：$reason")
        breakOverlay?.hide()
        breakOverlay = null
        unregisterCallListener()
        val cb = breakFinish
        breakFinish = null
        cb?.invoke()
    }

    /**
     * 浮窗期间的按键拦截：吞掉返回 / Home / 最近任务，避免用户跳过休息；
     * 音量下连按 5 次是紧急脱出——防的是"异常情况下用户被锁在浮窗里"。
     *
     * 需要 accessibility_config.xml 里的 flagRequestFilterKeyEvents（已加）。
     * 浮窗不在时直接返回 false，不干扰任何正常按键。
     */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (breakOverlay?.isShowing != true) return false
        // 只在浮窗存续期间记，且**只记「按下、且不是长按重复」**（2026-11-20 降噪）。
        // 原来连松开与每个 repeat 都记：一次「音量下×5」就是 10 行，实测占 watch.log 两成。
        // 诊断需要的证据只有两条——事件确实进来了、按下被计数，这个粒度都能给。
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            log("按键 keyCode=${event.keyCode}")
        }

        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    volumeDownCount++
                    if (volumeDownCount >= ESCAPE_PRESSES) {
                        volumeDownCount = 0
                        // 紧急脱出，防止异常情况下用户被锁在浮窗内
                        main.post {
                            dismissBreak("紧急脱出：音量下×${ESCAPE_PRESSES}")
                        }
                    }
                }
                return true
            }
            // 浮窗期间吞掉返回与最近任务，避免用户离开当前应用
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_HOME,
            KeyEvent.KEYCODE_APP_SWITCH -> return true
            else -> return false
        }
    }

    @Suppress("DEPRECATION")
    private fun registerCallListener() {
        if (callListenerRegistered) return
        try {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            tm.listen(phoneStateListener, PhoneStateListener.LISTEN_CALL_STATE)
            callListenerRegistered = true
            // 留一行成功日志：真实来电没法主动构造（只有一部手机，`cmd telecom` 也没有模拟来电），
            // 这行是 V11 唯一能主动验证的部分 —— 证明"回调通道确实挂上了"。
            // 真来电时还会另有一行「浮窗收起：响铃」，两行合起来才算整条链通了。
            log("来电监听已注册（浮窗期间）")
        } catch (t: Throwable) {
            // 没有 READ_PHONE_STATE 时降级：靠窗口包名识别来电界面（见 isCallUi）
            log("来电监听注册失败（降级为窗口名检测）：$t")
        }
    }

    @Suppress("DEPRECATION")
    private fun unregisterCallListener() {
        if (!callListenerRegistered) return
        try {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            tm.listen(phoneStateListener, PhoneStateListener.LISTEN_NONE)
        } catch (_: Throwable) {
        }
        callListenerRegistered = false
    }

    /**
     * 屏幕几何变化（旋转 / 分辨率 / 分屏）后，已存在的球不会自动回到可视范围：
     * 窗口参数还是旧屏幕的坐标，而屏幕已经变小了。
     * 这里只把**窗口**挪回可见区域，**不写回 Prefs**——用户存的是他亲手放的位置，
     * 换个方向看个视频不该把它永久改掉；转回来再重绑一次就回到原处。
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 两个球都要夹。以前只处理了滑动球，时间球在旋转/分屏后可能整块落在屏外，
        // 而它除了长按没有别的恢复入口，用户看到的就是"时间球自己没了"。
        clampBallInto(ball, prefs.ballX, prefs.ballY)
        clampBallInto(clockBall, prefs.clockBallX, prefs.clockBallY)
    }

    /**
     * 把某个球的窗口挪回当前屏幕可见范围。
     *
     * 目标取 Prefs 里"用户亲手放的位置"，而不是当前窗口坐标：
     * 这样横屏被夹紧之后再转回来，会立刻回到原来那个点，不必等下次重绑。
     * **不写回 Prefs**——用户存的是他亲手放的位置，换个方向看个视频不该把它永久改掉。
     */
    private fun clampBallInto(v: View?, storedX: Int, storedY: Int) {
        if (v == null) return
        val params = v.layoutParams as? WindowManager.LayoutParams ?: return
        val dm = resources.displayMetrics
        // 宽高优先用实测值：时间球是胶囊（宽高不同），不能用球的直径去算
        val w = v.width.takeIf { it > 0 } ?: params.width
        val h = v.height.takeIf { it > 0 } ?: params.height
        val wantX = if (storedX >= 0) storedX else params.x
        val wantY = if (storedY >= 0) storedY else params.y
        val nx = clampTo(wantX, dm.widthPixels - w)
        val ny = clampTo(wantY, dm.heightPixels - h)
        if (nx == params.x && ny == params.y) return
        params.x = nx
        params.y = ny
        try {
            wm?.updateViewLayout(v, params)
            log("屏幕尺寸变化，球已调整到：$nx,$ny")
        } catch (_: Throwable) {
        }
    }

    /** 把坐标夹进 [0, max]；max 为负（屏幕比球还小）时归零。 */
    private fun clampTo(value: Int, max: Int): Int =
        if (max <= 0) 0 else value.coerceIn(0, max)

    /**
     * 保活第 2 层：常驻服务看门狗。
     *
     * 借无障碍事件的顺风车，**不额外注册任何定时器**（30 秒内最多执行一次）。
     * 为什么能这么做：无障碍服务由系统框架持有，是本类应用唯一可靠的"系统级锚点"，
     * 它自己几乎不会被回收；而它跑在同一个进程里，正好可以顺手把进程的前台服务补回来。
     *
     * 拉起路径是 [KeepAliveService.ensureRunning]（2026-11-09 起的写法，本文档早前描述的
     * "无条件 startForegroundService"已作废）：它用「startForeground 是否真的执行过」判断，
     * 已在跑就不再走 AMS 往返；**此时必须补一次 [KeepAliveService.tick]**，
     * 因为心跳还负责重挂护眼到期表与刷新通知，省掉 AMS 调用不等于省掉那两件事。
     *
     * 注意不能用 postDelayed 做这套检查：本机 Handler 的延迟消息实测只执行一次就被丢弃，
     * 30 秒以上的延迟必然失效（手册 §4.14 第三节）。
     */
    private fun checkKeepAlive() {
        if (!::prefs.isInitialized) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastWatchdogAt < WATCHDOG_INTERVAL_MS) return
        lastWatchdogAt = now

        // 时间球的秒循环兜底：本机 Handler 的长延迟会被系统丢弃（手册 §4.14），
        // 一旦那条链断了，时钟会永远停在某一秒——用户看到的是"球坏了"。
        // 30 秒一次的看门狗顺带检查一次：超过 2 秒没刷新就强制重挂。
        //
        // **熄屏时链是故意停着的**（见 onScreenState），必须先用权威值确认屏幕亮着再重挂，
        // 否则看门狗会把刚停掉的链又拉起来，灭屏省电就白做了。
        // 短路顺序保证只有"看起来断了"才会问 PowerManager，正常情况零额外 IPC。
        val clockStale = prefs.clockBallEnabled && clockBall != null &&
                System.currentTimeMillis() - lastClockTickAt > 2_000L
        if (clockStale) {
            // 顺便用权威值修正 [screenOn]：广播可能丢，标志卡在 false 时重挂的链会被
            // runnable 立刻短路掉，永远修不好。只有"看起来断了"才问系统，正常情况零 IPC。
            val on = isInteractive()
            screenOn = on
            if (on) {
                clockTicking = false
                scheduleClockTick()
            }
        }

        // 判据必须是"任一功能开启"，不能只看悬浮球那个开关：
        // 只开「极致省电」时球不显示，但同样需要常驻进程来接收省电广播，
        // 写成 forceScrollEnabled 会让看门狗在这一功能下完全不起作用。
        if (prefs.anyFeatureEnabled) {
            // 服务已在跑时 ensureRunning 不再落地到 onStartCommand（省一次 AMS 往返），
            // 但心跳不能停：tick() 补跑护眼到期表重挂与通知刷新。
            if (!KeepAliveService.ensureRunning(this)) KeepAliveService.tick()
        }
    }

    /**
     * 同步两个球的去留。每个球只认自己的开关，互不影响 ——
     * 关掉时间球时强制滑动的球必须原地不动。
     */
    private fun syncAllBalls() {
        syncBall()
        syncClockBall()
    }

    /** 「强制滑动」的球：有无只看它自己的开关。 */
    private fun syncBall() {
        when {
            prefs.forceScrollEnabled && ball == null -> addBall()
            !prefs.forceScrollEnabled && ball != null -> removeBall()
        }
    }

    /** 「悬浮时间」的球：同上，只认 clockBallEnabled。 */
    private fun syncClockBall() {
        when {
            prefs.clockBallEnabled && clockBall == null -> addClockBall()
            !prefs.clockBallEnabled && clockBall != null -> removeClockBall()
        }
    }

    private fun addBall(retry: Int = 0) {
        // 已存在就直接返回：重试链与开关回调可能同时触发 addBall，
        // 重复 addView 会抛 BadTokenException 并把状态搞乱。
        if (ball != null) return

        val manager = wm ?: getSystemService(WindowManager::class.java) ?: run {
            log("无法获取 WindowManager")
            return
        }
        wm = manager

        val size = dp(BALL_SIZE_DP)
        val view = TextView(this).apply {
            text = formatLabel(prefs.ballLabel)
            // 文字透明度与球底保持一致，避免"字比球实"的割裂感
            setTextColor(BALL_TEXT_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, labelSize(prefs.ballLabel.length))
            gravity = Gravity.CENTER
            maxLines = 2
            includeFontPadding = false
            setLineSpacing(0f, 0.95f)
            setPadding(dp(6), 0, dp(6), 0)
            background = ballBackground()
        }

        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            // FLAG_LAYOUT_IN_SCREEN 是必须的，不是为了"能压到状态栏上面"，而是为了坐标口径稳定：
            // 只给 FLAG_LAYOUT_NO_LIMITS 时，窗口的布局原点可能是"状态栏下沿"，
            // 于是同一个 params.y 会随绑定时序渲染到不同高度（实测重绑后整体下移 150px = 状态栏高度，
            // 用户看到的就是"球自己跑下去了"）。加上这个标志后 parent 从 (0,0) 起算，
            // params.x/y 就等于屏幕坐标，存下来的位置才是用户真正看到的位置。
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val dm = resources.displayMetrics
            val wantX = if (prefs.ballX >= 0) prefs.ballX else dm.widthPixels - dp(150)
            val wantY = if (prefs.ballY >= 0) prefs.ballY else (dm.heightPixels * 0.55f).toInt()
            // 恢复位置时必须夹进当前屏幕范围：存的是"上次那块屏幕"的坐标，
            // 换过旋转方向 / 分辨率 / 分屏之后旧坐标可能整块落在屏外，
            // 那时球看不见也拖不回来（用户唯一的感觉就是"球没了"）。
            x = clampTo(wantX, dm.widthPixels - size)
            y = clampTo(wantY, dm.heightPixels - size)
        }

        view.setOnTouchListener { v, ev -> onBallTouch(v, ev, params) }

        try {
            manager.addView(view, params)
            ball = view
            log("悬浮球已显示：${prefs.ballLabel}")
        } catch (t: Throwable) {
            // 服务刚连上时窗口 token 可能还没就绪，报 BadTokenException，稍后重试即可
            log("悬浮球显示失败(第${retry + 1}次)：$t")
            if (retry < MAX_ADD_RETRY) {
                main.postDelayed({ addBall(retry + 1) }, ADD_RETRY_MS)
            }
        }
    }

    private fun removeBall() {
        val v = ball ?: return
        try {
            wm?.removeView(v)
        } catch (_: Throwable) {
        }
        ball = null
        log("悬浮球已移除")
    }

    // ---------------- 「悬浮时间」的球 ----------------

    /**
     * 挂上时间球。
     *
     * 尺寸为什么不是固定 56×56：内容是一行 8 个字符的「HH:mm:ss」，塞进正圆要么缩字号、
     * 要么挤成两行，用户明确要"一行 + 字号与强制滑动一致"，所以球做成**胶囊**：
     * 高度沿用强制滑动的 56dp（两个球并排时视觉齐平），宽度按文字量出来。
     * 宽度用固定最长值「88:88:88」算，**不随每秒文字变化**，否则球会每秒抽一下。
     */
    private fun addClockBall(retry: Int = 0) {
        if (clockBall != null) return

        val manager = wm ?: getSystemService(WindowManager::class.java) ?: run {
            log("无法获取 WindowManager（时间球）")
            return
        }
        wm = manager

        val dm = resources.displayMetrics
        val textPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, CLOCK_TEXT_SP, dm)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = textPx }

        // 尺寸**跟着字体走**，不写死：高度取字体的 descent-ascent 再加一圈小内边距，
        // 宽度取最长串「88:88:88」的测量值加左右内边距。字号一改，球自动跟着变，
        // 不会出现"字变大了但球没变/球一大圈空白"的两种情况（2026-11-16 用户要求）。
        val fm = paint.fontMetrics
        val textH = (fm.descent - fm.ascent).toInt()
        val height = textH + dp(CLOCK_PAD_V_DP) * 2
        val width = paint.measureText(CLOCK_WIDEST).toInt() + dp(CLOCK_PAD_H_DP) * 2

        val view = TextView(this).apply {
            text = clockNow()
            // 红字：用户 2026-11-16 指定。取 Material 的 Red 600 而不是纯 #FF0000——
            // 后者在白色胶囊上过艳，长时间盯着刺眼；这个色号仍是明确的红色。
            setTextColor(CLOCK_TEXT_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, CLOCK_TEXT_SP)
            gravity = Gravity.CENTER
            maxLines = 1
            includeFontPadding = false
            setPadding(0, 0, 0, 0)
            background = clockBallBackground(height)
        }

        val params = WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            // 与滑动球同一套标志，理由见 addBall 里那段注释（坐标口径必须稳定）
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 默认贴右边缘、屏幕上方 30%：实测 0.55h 会正好压在首页的开关列上，
            // 首次开启就挡住「最低亮度守护」的开关，观感像故障。0.30h 落在只读的
            // 「授权状态」卡片区域，不压任何可点控件。
            val wantX = if (prefs.clockBallX >= 0) prefs.clockBallX else dm.widthPixels - width - dp(6)
            val wantY = if (prefs.clockBallY >= 0) prefs.clockBallY else (dm.heightPixels * 0.30f).toInt()
            x = clampTo(wantX, dm.widthPixels - width)
            y = clampTo(wantY, dm.heightPixels - height)
        }

        view.setOnTouchListener { v, ev -> onClockTouch(v, ev, params) }

        try {
            manager.addView(view, params)
            clockBall = view
            // 只问一次系统，结果同时用于"要不要起链"和秒链的屏幕标志
            screenOn = isInteractive()
            if (screenOn) {
                lastClockTickAt = System.currentTimeMillis()
                scheduleClockTick()
            } else {
                // 灭屏时挂上球：先不起链，亮屏广播会拉起来。
                // 0 表示"链没在跑"，看门狗只在屏幕亮着时才会据此重挂。
                lastClockTickAt = 0L
            }
            log("时间球已显示")
        } catch (t: Throwable) {
            log("时间球显示失败(第${retry + 1}次)：$t")
            if (retry < MAX_ADD_RETRY) main.postDelayed({ addClockBall(retry + 1) }, ADD_RETRY_MS)
        }
    }

    private fun removeClockBall() {
        val v = clockBall ?: return
        try {
            wm?.removeView(v)
        } catch (_: Throwable) {
        }
        clockBall = null
        log("时间球已移除")
    }

    /**
     * 屏幕亮灭（来自 [com.swissknife.ScreenStateReceiver] 的静态广播）。
     *
     * 只影响时间球：**灭屏时球看不见，每秒取时间 + 写文本纯属白烧**，
     * 所以灭屏把秒链停掉、亮屏立刻重挂（2026-11-20 功耗优化）。
     * 这条链原来在灭屏后仍每秒醒一次，还要问一次 `PowerManager.isInteractive`，
     * 一整夜累计是几千次无意义的唤醒。
     *
     * 停的只是这一条链，不回影响悬浮球拖动、休息浮窗、看门狗——它们都不依赖它。
     */
    private fun onScreenState(on: Boolean) {
        // 先记状态：球没挂时也要跟上，挂球时直接用它决定要不要起链
        screenOn = on
        if (clockBall == null) return
        if (on) {
            // 置 false 再 schedule：这条链可能压根没挂（灭屏期间被停），也可能断了一半
            clockTicking = false
            lastClockTickAt = System.currentTimeMillis()
            scheduleClockTick()
        } else {
            main.removeCallbacks(clockTickRunnable)
            clockTicking = false
        }
    }

    /** 权威屏幕状态。取不到时按"亮着"处理：宁可多跑链，也不能让时钟停住。 */
    private fun isInteractive(): Boolean = try {
        getSystemService(PowerManager::class.java)?.isInteractive ?: true
    } catch (_: Throwable) {
        true
    }

    /**
     * 每秒刷新。**对齐到整秒边界**再 postDelayed，否则链会越跑越偏，
     * 用户看到的是"秒数偶尔跳两下"。
     */
    private fun scheduleClockTick() {
        if (clockTicking) return
        clockTicking = true
        val now = System.currentTimeMillis()
        main.postDelayed(clockTickRunnable, 1000L - now % 1000L)
    }

    private val clockTickRunnable = object : Runnable {
        override fun run() {
            clockTicking = false
            // 灭屏竞态兜底：见 [screenOn] 的注释。停链时这一跳可能已经在执行，
            // 不短路的话它跑完会把链重新挂上，灭屏后每秒白醒一次。
            if (!screenOn) return
            val v = clockBall ?: return
            updateClockText(v)
            scheduleClockTick()
        }
    }

    /**
     * 写一次时间。
     *
     * 灭屏时这条链根本不跑（[onScreenState] 会把它停掉），所以这里不再每秒问一次
     * `PowerManager.isInteractive` —— 那个判断原来是为了"灭屏不写"，现在由链的
     * 存活状态承担，省掉每秒一次跨进程调用（2026-11-20 功耗优化）。
     * 亮屏后第一次 tick 会立刻把时间补对，误差不超过 1 秒。
     */
    private fun updateClockText(v: TextView) {
        lastClockTickAt = System.currentTimeMillis()
        try {
            v.text = clockNow()
        } catch (_: Throwable) {
        }
    }

    /** 24 小时制，固定两位。用 HOUR_OF_DAY，不受系统 12/24 小时设置影响。 */
    private fun clockNow(): String {
        clockCal.timeInMillis = System.currentTimeMillis()
        return String.format(
            Locale.US, "%02d:%02d:%02d",
            clockCal.get(java.util.Calendar.HOUR_OF_DAY),
            clockCal.get(java.util.Calendar.MINUTE),
            clockCal.get(java.util.Calendar.SECOND)
        )
    }

    /** 胶囊底：与滑动球同样的半透明白 + 极淡描边，圆角取高度一半。 */
    private fun clockBallBackground(heightPx: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = heightPx / 2f
        setColor(BALL_BG_COLOR)
        setStroke(dp(1), 0x0D000000)
    }

    /**
     * 时间球的触摸：拖动 + 吸附边缘，长按只关掉**自己**。
     *
     * 点击**故意没有动作**：这是个时钟，点了跳一下反而像故障；
     * 用户能做的两件事是"拖到顺手的位置"和"长按收起来"。
     */
    private fun onClockTouch(
        v: View,
        e: MotionEvent,
        params: WindowManager.LayoutParams
    ): Boolean {
        when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                clockDrag.downRawX = e.rawX
                clockDrag.downRawY = e.rawY
                clockDrag.startX = params.x
                clockDrag.startY = params.y
                clockDrag.downAt = System.currentTimeMillis()
                clockDrag.dragging = false
                v.alpha = 1f
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = (e.rawX - clockDrag.downRawX).toInt()
                val dy = (e.rawY - clockDrag.downRawY).toInt()
                if (!clockDrag.dragging && (abs(dx) > dp(6) || abs(dy) > dp(6))) {
                    clockDrag.dragging = true
                }
                if (clockDrag.dragging) {
                    params.x = clockDrag.startX + dx
                    params.y = clockDrag.startY + dy
                    try {
                        wm?.updateViewLayout(v, params)
                    } catch (_: Throwable) {
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                v.alpha = 0.92f
                if (clockDrag.dragging) {
                    snapToEdge(v, params)
                    prefs.clockBallX = params.x
                    prefs.clockBallY = params.y
                } else if (System.currentTimeMillis() - clockDrag.downAt > LONG_PRESS_MS) {
                    // 长按 = 只关「悬浮时间」；强制滑动的球不受影响
                    log("长按时间球（关闭悬浮时间）")
                    prefs.clockBallEnabled = false
                    removeClockBall()
                }
                return true
            }
        }
        return false
    }

    private fun onBallTouch(
        v: View,
        e: MotionEvent,
        params: WindowManager.LayoutParams
    ): Boolean {
        when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                ballDrag.downRawX = e.rawX
                ballDrag.downRawY = e.rawY
                ballDrag.startX = params.x
                ballDrag.startY = params.y
                ballDrag.downAt = System.currentTimeMillis()
                ballDrag.dragging = false
                v.alpha = 1f
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = (e.rawX - ballDrag.downRawX).toInt()
                val dy = (e.rawY - ballDrag.downRawY).toInt()
                if (!ballDrag.dragging && (abs(dx) > dp(6) || abs(dy) > dp(6))) {
                    ballDrag.dragging = true
                }
                if (ballDrag.dragging) {
                    params.x = ballDrag.startX + dx
                    params.y = ballDrag.startY + dy
                    try {
                        wm?.updateViewLayout(v, params)
                    } catch (_: Throwable) {
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                v.alpha = 0.92f
                if (ballDrag.dragging) {
                    snapToEdge(v, params)
                    prefs.ballX = params.x
                    prefs.ballY = params.y
                } else if (System.currentTimeMillis() - ballDrag.downAt > LONG_PRESS_MS) {
                    // 长按 = 关掉功能：球消失，主界面开关同步变灰
                    log("长按收起（同时关闭功能）")
                    prefs.forceScrollEnabled = false
                    removeBall()
                } else {
                    fireScroll(v)
                }
                return true
            }
        }
        return false
    }

    /** 松手后吸附到较近的一侧，避免挡住中间内容。 */
    private fun snapToEdge(v: View, params: WindowManager.LayoutParams) {
        val dm = resources.displayMetrics
        val w = v.width.takeIf { it > 0 } ?: dp(80)
        params.x = if (params.x + w / 2 < dm.widthPixels / 2) dp(6) else dm.widthPixels - w - dp(6)
        try {
            wm?.updateViewLayout(v, params)
        } catch (_: Throwable) {
        }
    }

    /** 点一下 = 补一次滑动。 */
    private fun fireScroll(v: View) {
        ShizukuShell.submit {
            val ok = ScrollInjector.injectAtCenter(this)
            if (ok) {
                prefs.incCount()
            } else {
                // 成功不写盘：注入本身就要起一个 app_process，再为每次成功多写一行日志没必要
                log("注入失败")
                main.post { hintFail(v) }
            }
        }
    }

    /**
     * 注入失败时的轻提示：只把文字变橙 400ms。
     *
     * 以前用整块背景色闪烁，会覆盖掉圆角背景变成直角方块，
     * 观感上就是"一个绿色方块闪一下"，所以改成只动文字颜色。
     */
    private fun hintFail(v: View) {
        val tv = v as? TextView ?: return
        try {
            tv.setTextColor(0xFFD85A30.toInt())
            main.postDelayed({
                try {
                    tv.setTextColor(BALL_TEXT_COLOR)
                } catch (_: Throwable) {
                }
            }, 400)
        } catch (_: Throwable) {
        }
    }

    /**
     * 半透明白底、圆角胶囊。
     * 加了一圈极淡的描边：纯白底放在白色界面上（如微信）边界会消失，
     * 1dp 的 8% 黑边在不影响"白底"观感的前提下保证任何背景都能看出轮廓。
     */
    private fun ballBackground(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(BALL_BG_COLOR)
        setStroke(dp(1), 0x0D000000)
    }

    /**
     * 按字数主动分成两行，避免系统自动换行排出「3+1」这种难看的断法。
     * 4 字排成「强制 / 滑动」，6 字排成「三个 / 三个」。
     */
    private fun formatLabel(label: String): String {
        val len = label.length
        if (len <= 3) return label
        val half = (len + 1) / 2
        return label.substring(0, half) + "\n" + label.substring(half)
    }

    /**
     * 字号随文字长度收缩——球的大小固定，让文字适应球，而不是球被文字撑大。
     * 最多两行，超出两行的部分由 maxLines 裁掉。
     */
    private fun labelSize(len: Int): Float = when {
        len <= 2 -> 16f
        len <= 3 -> 13f
        len <= 4 -> 12f
        len <= 6 -> 10f
        len <= 8 -> 8.5f
        else -> 7.5f
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /**
     * 写 `watch.log`。上限、超限裁尾、stat 降频全部由 [AppLog] 统一处理
     * （2026-11-20 收拢：此前这里与护眼、结束提示、空间回收各有一份实现，都写同一个文件）。
     */
    private fun log(msg: String) {
        AppLog.watch(this, msg)
    }

    companion object {
        private const val LONG_PRESS_MS = 600L

        /** 看门狗节流窗口：30 秒内最多检查一次常驻服务。 */
        private const val WATCHDOG_INTERVAL_MS = 30_000L

        /** 球直径（dp）。固定尺寸，文字自适应。 */
        private const val BALL_SIZE_DP = 56

        /**
         * 时间球的字号。
         *
         * 2026-11-16 用户要求"比强制滑动大一号、看得清"，定为 24sp ——
         * 正好是强制滑动 4 字时（12sp）的两倍。原来的 12sp 在 520dpi 屏上
         * 秒数偏小，远看吃力。
         */
        private const val CLOCK_TEXT_SP = 24f

        /** 时间球上下内边距（单侧）：只在字体行高之外留一圈，球刚好包住字。 */
        private const val CLOCK_PAD_V_DP = 8

        /** 时间球左右内边距（单侧）：比上下略大，视觉上不挤。 */
        private const val CLOCK_PAD_H_DP = 14

        /** 时间球的字色（红）。刻意不复用 [BALL_TEXT_COLOR]：那个是压暗的黑色，两个球要能一眼分开。 */
        private const val CLOCK_TEXT_COLOR = 0xFFE53935.toInt()

        /** 量宽度用的最长串：固定这个宽度，球不会随每秒数字变化而抽动。 */
        private const val CLOCK_WIDEST = "88:88:88"

        /** 球底与文字统一用 62% 透明度，比之前更透气。 */
        private const val BALL_BG_COLOR = 0x9EFFFFFF.toInt()
        private const val BALL_TEXT_COLOR = 0x9E000000.toInt()
        private const val MAX_ADD_RETRY = 3
        private const val ADD_RETRY_MS = 800L

        /** 浮窗置顶的节流窗口：600ms 内最多重挂一次 */
        private const val REATTACH_THROTTLE_MS = 600L

        /** 音量下连按几次算紧急脱出 */
        private const val ESCAPE_PRESSES = 5

        private const val SYSTEM_UI = "com.android.systemui"

        @Volatile
        var instance: ForegroundWatcherService? = null
            private set

        fun isRunning(): Boolean = instance != null

        fun refresh() {
            instance?.syncAllBalls()
        }

        /**
         * 屏幕亮灭的入口（由 [com.swissknife.ScreenStateReceiver] 的静态广播调用）。
         *
         * 进程没起来、或无障碍还没连上时是空操作——广播本身照常投递，不会因此丢状态：
         * 服务连上时 [ForegroundWatcherService.onServiceConnected] 会按当前屏幕状态重挂。
         */
        fun onScreenBroadcast(on: Boolean) {
            instance?.onScreenState(on)
        }
    }
}
