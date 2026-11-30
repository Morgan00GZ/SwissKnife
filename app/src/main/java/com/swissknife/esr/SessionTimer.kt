package com.swissknife.esr

/** 当前正在累积的是哪一路时长 */
enum class TimingPhase { IDLE, SCREEN, GAZE }

/**
 * 亮屏 / 注视时长状态机。
 *
 * 功耗设计要点：
 * 1. 不做任何周期轮询。累计靠「区间结算」—— 状态变化时把上一段区间按当时的状态一次性补上。
 * 2. 熄屏超过阈值即清零的判定是「惰性求值」：熄屏时只记下时刻，下次亮屏时才比较差值，
 *    熄屏期间不需要任何定时器或闹钟去唤醒 CPU。
 * 3. 调用方只需在真实事件发生时调用本类方法，空闲时本类不产生任何 CPU 唤醒。
 *
 * **状态是内存态**：进程被杀后从零重新计时（与独立 ESR 完全一致的语义）。
 * 只有开关、阈值这些"用户设置"才落 Prefs。
 *
 * 从 EyeStrainRelief 原样移植（2026-11-07），未改动任何计算口径。
 */
class SessionTimer(
    var thresholdMs: Long,
    var resetOnScreenOffMs: Long,
    var gazeTimeoutMs: Long,
) {

    data class Snapshot(
        val phase: TimingPhase,
        val screenMs: Long,
        val gazeMs: Long,
        val effectiveMs: Long,
        val remainingMs: Long,
        val accumulating: Boolean,
        val gazeActive: Boolean,
        val gazeSuspended: Boolean,
    )

    var phase: TimingPhase = TimingPhase.IDLE
        private set

    private var screenMs = 0L
    private var gazeMs = 0L

    private var lastSettleAt = 0L
    private var screenOnAt = 0L
    private var offAt = 0L

    /**
     * 最近一次「熄屏 → 亮屏」测得的熄屏时长（毫秒）。
     * 只用于日志与诊断：清零判定本身仍然只看 [resetOnScreenOffMs]。
     */
    var lastOffDurationMs = 0L
        private set

    private var lastGazeAt = 0L
    private var gazeFresh = false
    private var initialized = false

    /**
     * 注视判定为「人没在看」时冻结计时。
     * 屏幕仍亮着但用户已经不在看，这段时间不该算作使用时长。
     */
    private var gazeSuspended = false

    val accumulating: Boolean get() = phase != TimingPhase.IDLE && !gazeSuspended
    val effectiveMs: Long get() = if (phase == TimingPhase.GAZE) gazeMs else screenMs
    val remainingMs: Long get() = (thresholdMs - effectiveMs).coerceAtLeast(0L)

    /** 服务启动时同步一次真实屏幕状态，避免从错误状态开始积分 */
    fun init(now: Long, screenIsOn: Boolean) {
        initialized = true
        lastSettleAt = now
        offAt = 0L
        screenOnAt = if (screenIsOn) now else 0L
        gazeFresh = false
        lastGazeAt = 0L
        refreshPhase()
    }

    fun onScreenOn(now: Long): Boolean {
        if (!initialized) {
            init(now, true); return false
        }
        settle(now)
        val offDuration = if (offAt > 0L) now - offAt else 0L
        lastOffDurationMs = offDuration
        val shouldReset = offAt > 0L && offDuration >= resetOnScreenOffMs
        if (shouldReset) {
            screenMs = 0L
            gazeMs = 0L
        }
        offAt = 0L
        screenOnAt = now
        refreshPhase()
        return shouldReset
    }

    fun onScreenOff(now: Long) {
        if (!initialized) {
            init(now, false); return
        }
        settle(now)
        screenOnAt = 0L
        offAt = now
        gazeFresh = false
        phase = TimingPhase.IDLE
    }

    /**
     * 注视信号（ESR 原版的"注视计入"入口）。
     *
     * **当前没有任何调用方**（2026-11-30 全量审查 grep 确认）。
     *
     * SwissKnife 里注视只用于 [setGazeSuspended] 的"暂停 / 恢复计时"，
     * 不做"按注视时长计入"。所以 `gazeFresh` 永远是 false，[TimingPhase.GAZE] 与
     * [gazeMs] 是一条**保留路径**，phase 实际只在 IDLE / SCREEN 之间切换，
     * `effectiveMs` 恒等于 `screenMs`。
     *
     * 保留而不删除：它被 `SessionTimerTest` 的用例覆盖着（13 例），删掉要连带改测试；
     * 收益只是少几十行不会执行的代码，风险大于收益。**读这段代码时按
     * "亮屏计时 + 注视暂停"理解，不要按方法名理解。**
     */
    fun onGazeSignal(now: Long, active: Boolean) {
        if (!initialized) {
            init(now, true)
        }
        settle(now)
        lastGazeAt = now
        gazeFresh = active
        refreshPhase()
    }

    /** 由外部注视采样驱动：暂停或恢复计时。切换前先把已发生的区间结算掉。 */
    fun setGazeSuspended(now: Long, suspended: Boolean) {
        if (!initialized) {
            init(now, false)
        }
        settle(now)
        gazeSuspended = suspended
    }

    /** 结算到此刻，返回快照。幂等，可随时调用。 */
    fun snapshot(now: Long): Snapshot {
        if (!initialized) {
            init(now, false)
        }
        settle(now)
        return Snapshot(
            phase = phase,
            screenMs = screenMs,
            gazeMs = gazeMs,
            effectiveMs = effectiveMs,
            remainingMs = remainingMs,
            accumulating = accumulating,
            gazeActive = gazeFresh,
            gazeSuspended = gazeSuspended,
        )
    }

    fun reset() {
        screenMs = 0L
        gazeMs = 0L
        lastSettleAt = Timebase.now()
    }

    private fun settle(now: Long) {
        if (now <= lastSettleAt) {
            lastSettleAt = maxOf(lastSettleAt, now)
            return
        }
        if (phase == TimingPhase.GAZE && gazeFresh) {
            val validUntil = lastGazeAt + gazeTimeoutMs
            if (now > validUntil) {
                // 心跳超时：有效段仍算注视，超出部分回退为亮屏时长
                accumulate(lastSettleAt, validUntil, TimingPhase.GAZE)
                accumulate(validUntil, now, TimingPhase.SCREEN)
                gazeFresh = false
                phase = TimingPhase.SCREEN
                lastSettleAt = now
                return
            }
        }
        accumulate(lastSettleAt, now, phase)
        lastSettleAt = now
    }

    private fun accumulate(from: Long, to: Long, p: TimingPhase) {
        if (gazeSuspended) return
        val dt = to - from
        if (dt <= 0L) return
        when (p) {
            TimingPhase.GAZE -> {
                gazeMs += dt
                screenMs += dt
            }
            TimingPhase.SCREEN -> screenMs += dt
            TimingPhase.IDLE -> Unit
        }
    }

    private fun refreshPhase() {
        phase = when {
            screenOnAt == 0L -> TimingPhase.IDLE
            gazeFresh -> TimingPhase.GAZE
            else -> TimingPhase.SCREEN
        }
    }
}
