package com.swissknife.core

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 全部本地存储，无网络、无云同步。
 *
 * 功能开关、悬浮球的位置与文字、当天计数都存在这里；计数按自然日重置，
 * 用日期字符串比对，不挂定时器（符合功耗优先：零轮询）。
 *
 * 已随功能一起删除的历史键：`whitelist`（应用白名单）、`ball_hidden`（长按收起）。
 * 老安装上这些键还留在 SharedPreferences 里，但没有代码读它们，不影响任何行为。
 */
class Prefs(context: Context) {

    private val sp = context.getSharedPreferences("swissknife", Context.MODE_PRIVATE)

    /** 「强制滑动」功能自己的开关。以后新增功能各用一个 key，互不影响。 */
    var forceScrollEnabled: Boolean
        get() = sp.getBoolean(KEY_FS_ENABLED, false)
        set(v) = sp.edit().putBoolean(KEY_FS_ENABLED, v).apply()

    /** 「极致省电」功能开关：省电模式期间把默认卡从 5G 优先降到 4G 优先。 */
    var saver4gEnabled: Boolean
        get() = sp.getBoolean(KEY_SAVER4G_ENABLED, false)
        set(v) = sp.edit().putBoolean(KEY_SAVER4G_ENABLED, v).apply()

    /** 「护眼休息」功能开关：累计用眼到阈值弹出全屏休息浮窗。 */
    var eyeBreakEnabled: Boolean
        get() = sp.getBoolean(KEY_EYE_BREAK_ENABLED, false)
        set(v) = sp.edit().putBoolean(KEY_EYE_BREAK_ENABLED, v).apply()

    /** 「最低亮度守护」功能开关：亮度低于阈值时自动拉回。 */
    var brightGuardEnabled: Boolean
        get() = sp.getBoolean(KEY_BRIGHT_GUARD_ENABLED, false)
        set(v) = sp.edit().putBoolean(KEY_BRIGHT_GUARD_ENABLED, v).apply()

    /**
     * 「悬浮时间」功能开关：屏幕上挂一个独立的小球显示 HH:mm:ss。
     *
     * 与「强制滑动」是**两个功能、两个球**：各有各的开关、位置、长按关闭，
     * 同时开着就是屏幕上两个球，互不干扰。
     */
    var clockBallEnabled: Boolean
        get() = sp.getBoolean(KEY_CLOCK_ENABLED, false)
        set(v) = sp.edit().putBoolean(KEY_CLOCK_ENABLED, v).apply()

    /**
     * 「关闭触摸预启动」开关：往 system 表的 `touch_prestart_opt_config` 里追加禁用哨兵。
     *
     * **刻意不并入 [anyFeatureEnabled]**：这个功能不监听任何事件、不需要常驻进程，
     * 值写进系统表就完事。并进保活判据只会让前台服务为一个一次性动作白跑。
     */
    var prestartEnabled: Boolean
        get() = sp.getBoolean(KEY_PRESTART_ENABLED, false)
        set(v) = sp.edit().putBoolean(KEY_PRESTART_ENABLED, v).apply()

    /**
     * 写入前读到的原始值，还原的唯一依据。
     *
     * 空串 = 从未记录；[com.swissknife.system.TouchPrestart.ORIGINAL_NULL] = 当时这个键**不存在**，
     * 还原时要删除而不是写回空串（写空串会留下一个脏行）。
     */
    var prestartOriginal: String
        get() = sp.getString(KEY_PRESTART_ORIGINAL, "") ?: ""
        set(v) = sp.edit().putString(KEY_PRESTART_ORIGINAL, v).apply()

    /** 当前是否处于"由本应用写入"的状态；进程被杀后靠它判断能不能还原。 */
    var prestartApplied: Boolean
        get() = sp.getBoolean(KEY_PRESTART_APPLIED, false)
        set(v) = sp.edit().putBoolean(KEY_PRESTART_APPLIED, v).apply()

    /** 最近一次动作描述，形如「11-30 10:20 已关闭触摸预启动」。 */
    var prestartLastEvent: String
        get() = sp.getString(KEY_PRESTART_LAST, "") ?: ""
        set(v) = sp.edit().putString(KEY_PRESTART_LAST, v).apply()

    /**
     * 已记录的 CPU 采样条数（用于页面显示"攒了多少数据"）。
     *
     * 采样只在**开关切换那一刻**做一次，不做定时轮询：切换时刻就是这个实验的分段点，
     * 开着的时段与关着的时段各自形成一段，段内平均 CPU 率用两次快照之差即可算出。
     */
    var prestartSamples: Int
        get() = sp.getInt(KEY_PRESTART_SAMPLES, 0)
        set(v) = sp.edit().putInt(KEY_PRESTART_SAMPLES, v).apply()

    /** 最近一次采样的可读摘要，供功能页展示。 */
    var prestartLastSample: String
        get() = sp.getString(KEY_PRESTART_SAMPLE_LAST, "") ?: ""
        set(v) = sp.edit().putString(KEY_PRESTART_SAMPLE_LAST, v).apply()

    /**
     * 是否有任一功能处于开启状态。
     *
     * 这是**保活服务的唯一判据**：有功能在用就常驻，全部关闭就停掉自己。
     * 新增功能时把自己的开关或进来，保活自动跟随，不必改 KeepAliveService。
     */
    val anyFeatureEnabled: Boolean
        get() = forceScrollEnabled || saver4gEnabled || eyeBreakEnabled ||
                brightGuardEnabled || clockBallEnabled

    // ---------------- 「极致省电」的运行态 ----------------
    //
    // 四个值合起来构成一次可恢复的"改写事务"：
    //   originalMask 进入省电前读到的原始掩码（还原的唯一依据）
    //   writtenMask  我们写下去的值（只用于展示"是否仍是我们写的"）
    //   active       当前是否处于"由本应用改成 4G"的状态；进程被杀后靠它恢复现场
    //   lastEvent    最近一次动作的中文描述（带时间），二级页直接展示
    //
    // active 必须落盘：进程被冻结/杀死是不可预知的，只有持久化才能在重启后判断
    // "现在的 4G 是我改的，还是用户自己设的"，从而决定要不要还原。

    /** 是否已由本应用把制式改成"无 NR"。 */
    var cell4gActive: Boolean
        get() = sp.getBoolean(KEY_4G_ACTIVE, false)
        set(v) = sp.edit().putBoolean(KEY_4G_ACTIVE, v).apply()

    /** 进入省电前的原始允许制式掩码；-1 表示未记录。 */
    var cell4gOriginalMask: Long
        get() = sp.getLong(KEY_4G_ORIGINAL, -1L)
        set(v) = sp.edit().putLong(KEY_4G_ORIGINAL, v).apply()

    /** 本应用写下去的掩码；-1 表示未记录。 */
    var cell4gWrittenMask: Long
        get() = sp.getLong(KEY_4G_WRITTEN, -1L)
        set(v) = sp.edit().putLong(KEY_4G_WRITTEN, v).apply()

    /** 被改写的那张卡的槽位号；-1 表示未记录。还原时优先按它来。 */
    var cell4gSlot: Int
        get() = sp.getInt(KEY_4G_SLOT, -1)
        set(v) = sp.edit().putInt(KEY_4G_SLOT, v).apply()

    /** 最近一次动作描述，形如「11-06 20:15 已限 4G（进入省电）」。 */
    var cell4gLastEvent: String
        get() = sp.getString(KEY_4G_LAST, "") ?: ""
        set(v) = sp.edit().putString(KEY_4G_LAST, v).apply()

    /** 当天累计补滑次数，跨天自动归零。 */
    var todayCount: Int
        get() = if (sp.getString(KEY_COUNT_DATE, "") == today()) {
            sp.getInt(KEY_COUNT, 0)
        } else {
            0
        }
        set(v) {
            sp.edit()
                .putString(KEY_COUNT_DATE, today())
                .putInt(KEY_COUNT, v)
                .apply()
        }

    fun incCount() {
        todayCount = todayCount + 1
    }

    /** 悬浮球上次停靠的位置，-1 表示尚未设置过，用默认位置。 */
    var ballX: Int
        get() = sp.getInt(KEY_BALL_X, -1)
        set(v) = sp.edit().putInt(KEY_BALL_X, v).apply()

    var ballY: Int
        get() = sp.getInt(KEY_BALL_Y, -1)
        set(v) = sp.edit().putInt(KEY_BALL_Y, v).apply()

    /**
     * 「悬浮时间」那个球自己的位置。
     *
     * 刻意与 [ballX]/[ballY] 分开存：两种球是独立功能，用户完全可能把时间球拖到左上、
     * 滑动球留在右边。共用一个坐标会导致"关掉一个再开另一个，球跳到别处"。
     */
    var clockBallX: Int
        get() = sp.getInt(KEY_CLOCK_X, -1)
        set(v) = sp.edit().putInt(KEY_CLOCK_X, v).apply()

    var clockBallY: Int
        get() = sp.getInt(KEY_CLOCK_Y, -1)
        set(v) = sp.edit().putInt(KEY_CLOCK_Y, v).apply()

    /**
     * 悬浮球上显示的功能名称。
     * 不写死：哪个功能点亮了球，就把自己的名字写进来，
     * 以后新增功能复用同一个球时不用改服务代码。
     */
    var ballLabel: String
        get() = sp.getString(KEY_BALL_LABEL, "强制滑动") ?: "强制滑动"
        set(v) = sp.edit().putString(KEY_BALL_LABEL, v).apply()

    // ---------------- 「护眼休息」的参数（从 EyeStrainRelief 原样搬来） ----------------
    // 默认值即产品口径：20 分钟触发、浮窗 25 秒、熄屏 20 秒以上清零、注视心跳 3 分钟。
    // 这些是"用户设置"，落盘；**计时进度是内存态**，进程被杀就从零开始（与独立 ESR 一致）。

    /** 触发阈值：默认 20 分钟 */
    var eyeThresholdMs: Long
        get() = sp.getLong(KEY_EYE_THRESHOLD, DEFAULT_EYE_THRESHOLD_MS)
        set(v) = sp.edit().putLong(KEY_EYE_THRESHOLD, v).apply()

    /** 浮窗持续秒数：默认 25 秒 */
    var eyeOverlaySeconds: Int
        get() = sp.getInt(KEY_EYE_OVERLAY_SEC, DEFAULT_EYE_OVERLAY_S)
        set(v) = sp.edit().putInt(KEY_EYE_OVERLAY_SEC, v).apply()

    /** 单次连续熄屏超过该时长即清零：默认 20 秒 */
    var eyeResetOnScreenOffMs: Long
        get() = sp.getLong(KEY_EYE_RESET_OFF_MS, DEFAULT_EYE_RESET_OFF_MS)
        set(v) = sp.edit().putLong(KEY_EYE_RESET_OFF_MS, v).apply()

    /** 注视信号心跳超时：超过则判定注视源当前不可用，回退亮屏计时。默认 3 分钟 */
    var eyeGazeTimeoutMs: Long
        get() = sp.getLong(KEY_EYE_GAZE_TIMEOUT_MS, DEFAULT_EYE_GAZE_TIMEOUT_MS)
        set(v) = sp.edit().putLong(KEY_EYE_GAZE_TIMEOUT_MS, v).apply()

    // ---------------- 「最低亮度守护」的参数 ----------------

    /**
     * 最低亮度：直接存系统亮度控制值（0–255，0 表示不启用）。
     *
     * 系统亮度条用的是感知刻度（实测约为 100·√(值/255)），与 0–255 不成线性，
     * 所以界面不再把它称作百分比，而是显示控制值本身 + 等价的亮度条位置。
     */
    var minBrightnessValue: Int
        get() {
            if (sp.contains(KEY_MIN_BRIGHTNESS_VALUE)) {
                return sp.getInt(KEY_MIN_BRIGHTNESS_VALUE, DEFAULT_MIN_BRIGHTNESS)
            }
            // 旧版本存的是百分比，按线性关系迁移成等价控制值，避免语义变更后阈值突然变暗
            val legacyPercent = sp.getInt(KEY_MIN_BRIGHTNESS_LEGACY, 0)
            if (legacyPercent <= 0) return DEFAULT_MIN_BRIGHTNESS
            val migrated = (legacyPercent / 100.0 * MAX_BRIGHTNESS)
                .roundToInt()
                .coerceIn(1, MAX_BRIGHTNESS)
            sp.edit().putInt(KEY_MIN_BRIGHTNESS_VALUE, migrated).apply()
            return migrated
        }
        set(value) = sp.edit().putInt(KEY_MIN_BRIGHTNESS_VALUE, value).apply()

    // ---------------- 「空间回收」的运行态 ----------------
    //
    // 这个功能**没有开关**，也刻意不并入 [anyFeatureEnabled]：
    // 它不常驻、不监听任何系统事件，只是在二级页里手动执行一次文件截断。
    // 并进去的后果是保活前台服务为一个手动工具白跑，白占通知栏与进程优先级。

    /** 上次清空释放的字节数合计；0 表示还没清过。 */
    var cleanLastFreed: Long
        get() = sp.getLong(KEY_CLEAN_LAST_FREED, 0L)
        set(v) = sp.edit().putLong(KEY_CLEAN_LAST_FREED, v).apply()

    /** 最近一次动作描述，形如「11-12 18:02 已释放 4.23 GB，3 个条目保留为空壳」。 */
    var cleanLastEvent: String
        get() = sp.getString(KEY_CLEAN_LAST_EVENT, "") ?: ""
        set(v) = sp.edit().putString(KEY_CLEAN_LAST_EVENT, v).apply()

    /** 手输目录；空串 = 白名单模式（只扫各应用 UE4Game 下的 *_apkupdate.apk）。 */
    var cleanManualPath: String
        get() = sp.getString(KEY_CLEAN_MANUAL_PATH, "") ?: ""
        set(v) = sp.edit().putString(KEY_CLEAN_MANUAL_PATH, v).apply()

    /**
     * 只列 ≥ 这个体积（MB）的文件。默认 100。
     *
     * 做成参数而不是常量：不同人的"值得清"标准不同 —— 128 GB 的机器 50 MB 也算大，
     * 1 TB 的机器 500 MB 才值得动手。上限 10240 MB 防止手滑扫全盘。
     */
    var cleanMinSizeMb: Int
        get() = sp.getInt(KEY_CLEAN_MIN_SIZE_MB, DEFAULT_CLEAN_MIN_SIZE_MB)
        set(v) = sp.edit().putInt(KEY_CLEAN_MIN_SIZE_MB, v.coerceIn(1, 10240)).apply()

    /**
     * 当天日期字符串。
     *
     * `SimpleDateFormat` 不是线程安全的，但每次补滑都 new 一个也没必要（2026-11-09 功耗审查）：
     * 用 ThreadLocal 各线程复用一份，调用点不变。
     */
    private fun today(): String = dateFormat.get()!!.format(Date())

    companion object {
        /** 按线程复用的日期格式化器，见 [today]。 */
        private val dateFormat = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue() = SimpleDateFormat("yyyyMMdd", Locale.US)
        }

        const val KEY_FS_ENABLED = "fs_enabled"
        const val KEY_SAVER4G_ENABLED = "saver4g_enabled"
        const val KEY_EYE_BREAK_ENABLED = "eye_break_enabled"
        const val KEY_BRIGHT_GUARD_ENABLED = "bright_guard_enabled"
        const val KEY_4G_ACTIVE = "cell4g_active"
        const val KEY_4G_ORIGINAL = "cell4g_original_mask"
        const val KEY_4G_WRITTEN = "cell4g_written_mask"
        const val KEY_4G_LAST = "cell4g_last_event"
        const val KEY_4G_SLOT = "cell4g_slot"
        const val KEY_COUNT = "count"
        const val KEY_COUNT_DATE = "count_date"
        const val KEY_BALL_X = "ball_x"
        const val KEY_BALL_Y = "ball_y"
        const val KEY_BALL_LABEL = "ball_label"
        const val KEY_CLOCK_ENABLED = "clock_ball_enabled"
        const val KEY_CLOCK_X = "clock_ball_x"
        const val KEY_CLOCK_Y = "clock_ball_y"
        const val KEY_PRESTART_ENABLED = "prestart_enabled"
        const val KEY_PRESTART_ORIGINAL = "prestart_original"
        const val KEY_PRESTART_APPLIED = "prestart_applied"
        const val KEY_PRESTART_LAST = "prestart_last_event"
        const val KEY_PRESTART_SAMPLES = "prestart_samples"
        const val KEY_PRESTART_SAMPLE_LAST = "prestart_sample_last"
        const val KEY_CLEAN_LAST_FREED = "clean_last_freed"
        const val KEY_CLEAN_LAST_EVENT = "clean_last_event"
        const val KEY_CLEAN_MANUAL_PATH = "clean_manual_path"
        const val KEY_CLEAN_MIN_SIZE_MB = "clean_min_size_mb"
        const val DEFAULT_CLEAN_MIN_SIZE_MB = 100

        private const val KEY_EYE_THRESHOLD = "eye_threshold_ms"
        private const val KEY_EYE_OVERLAY_SEC = "eye_overlay_seconds"
        private const val KEY_EYE_RESET_OFF_MS = "eye_reset_off_ms"
        private const val KEY_EYE_GAZE_TIMEOUT_MS = "eye_gaze_timeout_ms"
        private const val KEY_MIN_BRIGHTNESS_VALUE = "min_brightness_value"

        /** 旧键：百分比语义，仅用于迁移 */
        private const val KEY_MIN_BRIGHTNESS_LEGACY = "min_brightness_percent"

        const val DEFAULT_EYE_THRESHOLD_MS = 20L * 60_000L
        const val DEFAULT_EYE_OVERLAY_S = 25
        const val DEFAULT_EYE_RESET_OFF_MS = 20_000L
        const val DEFAULT_EYE_GAZE_TIMEOUT_MS = 180_000L

        /** 系统亮度控制值上限 */
        const val MAX_BRIGHTNESS = 255

        /** 默认不启用亮度守卫 */
        const val DEFAULT_MIN_BRIGHTNESS = 0
    }
}
