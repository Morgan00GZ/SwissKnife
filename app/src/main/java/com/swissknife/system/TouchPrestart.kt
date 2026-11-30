package com.swissknife.system

import android.content.Context
import android.provider.Settings
import android.util.Log
import com.swissknife.core.AppLog
import com.swissknife.core.Prefs
import com.swissknife.core.ShizukuShell
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 「关闭触摸预启动」的执行体。
 *
 * ## 这个键到底管什么（2026-11-30 真机取证，结论必须连同代码一起看）
 *
 * `system` 表的 `touch_prestart_opt_config` 由 **system_server**（不是桌面）读取并注册监听，
 * 属于小米的触摸预启动/云控分区（同批键还有 `cloud_turbo_sched_*`）。原值是**带双引号的标准 JSON**：
 *
 * ```json
 * {"featureDisable":false,"bgExceptionInterceptDisable":false,
 *  "touchDownPreStartBlackList":["com.pengpengcjjc.mi", … 共 22 个]}
 * ```
 *
 * **所以网上流传的写法 `{featureDisable:false,…}`（键名不带引号）与实际存储格式不符。**
 * 本实现不照抄那条命令，而是在**原值基础上追加**哨兵包名，理由见 [buildDisabled]。
 *
 * ## 实测结论：本机观测不到行为变化（2026-11-30，25098PN5AC / HyperOS 4.0.8.0）
 *
 * 四种取证都做了，均未观测到"预启动"：
 *
 * | 动作 | 判据 | 结果 |
 * |---|---|---|
 * | 滑动桌面 20 s | 应用进程数 + `startSeq` | 128 → 128，385 → 385，零新增 |
 * | 按住图标 3 s | 同上 | 零新增 |
 * | 滑动 33 s | `/proc/<pid>/stat` 的 major fault（真实磁盘读） | 仅 +17（≈68 KB） |
 * | 点击打开 | 进程 startUpTime 与界面 lastActivityTime 差 | 10 s，无法与"冷启动慢"区分 |
 *
 * 桌面 APK 是 Flutter 重写版（`libapp.so`，无 dex，`Pipeline=Impeller (Vulkan)`），
 * `services.jar` / `framework.jar` / 桌面 so 里都搜不到本键与 `disable_all_package`。
 *
 * **结论：这个开关在当前系统上大概率是安慰剂；桌面滑动的高 CPU（35–41%）是 Impeller
 * 每帧重绘，与本功能无关。** 保留此功能只为"系统更新后可能恢复该机制"的场景可自行验证。
 *
 * ## 可逆性（比功能本身更重要）
 *
 * 写入前把原值落盘（[Prefs.prestartOriginal]，用 [ORIGINAL_NULL] 区分"键原本不存在"）；
 * 关闭开关时按原值写回，原本不存在则删除该键。写入后**必须回读校验**，
 * 不凭命令返回码下结论——这是「极致省电」那一轮学到的教训。
 *
 * ## 为什么不进 anyFeatureEnabled
 *
 * 本功能不监听任何事件、不需要常驻进程：值写进系统表就完事。并进保活判据只会让
 * 前台服务为一个一次性动作白跑。
 */
object TouchPrestart {

    private const val TAG = "SwissKnife"

    /** 系统表里的键名。 */
    const val KEY = "touch_prestart_opt_config"

    /**
     * 哨兵包名。网传用法是把它放进黑名单以"禁用全部"，但代码里搜不到对应的分支，
     * 因此本实现只**追加**它、绝不替换原名单。
     */
    const val SENTINEL = "disable_all_package"

    /** [Prefs.prestartOriginal] 的哨兵：原值就是"键不存在"，还原时要删除而不是写空串。 */
    const val ORIGINAL_NULL = "<null>"

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    private val stampFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("MM-dd HH:mm", Locale.US)
    }

    fun addListener(l: () -> Unit) {
        listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    private fun notifyChanged() {
        listeners.forEach {
            try {
                it()
            } catch (t: Throwable) {
                Log.w(TAG, "监听回调异常", t)
            }
        }
    }

    // ---------------- 读 ----------------

    /** 读系统当前值；键不存在返回 null。 */
    fun readRaw(context: Context): String? = try {
        Settings.System.getString(context.contentResolver, KEY)
    } catch (t: Throwable) {
        Log.w(TAG, "读取 $KEY 失败", t)
        null
    }

    /** 当前值里是否已经含哨兵。 */
    fun containsSentinel(raw: String?): Boolean {
        if (raw.isNullOrEmpty()) return false
        return try {
            val arr = JSONObject(raw).optJSONArray(FIELD_LIST) ?: return raw.contains(SENTINEL)
            for (i in 0 until arr.length()) if (arr.optString(i) == SENTINEL) return true
            false
        } catch (t: Throwable) {
            // 不是合法 JSON（例如被网传命令写成了无引号形式）时退化为子串判断
            raw.contains(SENTINEL)
        }
    }

    /** 黑名单条数；解析失败返回 -1。 */
    fun blacklistSize(raw: String?): Int {
        if (raw.isNullOrEmpty()) return 0
        return try {
            JSONObject(raw).optJSONArray(FIELD_LIST)?.length() ?: 0
        } catch (t: Throwable) {
            -1
        }
    }

    /** 是否具备直写能力（WRITE_SETTINGS）。 */
    fun canWriteDirectly(context: Context): Boolean = try {
        Settings.System.canWrite(context)
    } catch (t: Throwable) {
        false
    }

    /** 写入通道的中文名，供页面展示。 */
    fun channelName(context: Context): String = when {
        ShizukuShell.hasPermission() -> "经 Shizuku（shell）"
        canWriteDirectly(context) -> "直写（本机实测无效）"
        else -> "不可用"
    }

    // ---------------- 构造目标值 ----------------

    /**
     * 在原值基础上追加哨兵，**不替换**原黑名单。
     *
     * 为什么不做"整串替换成 `[...disable_all_package]`"：
     * 1. 原名单里有 22 个真实包名，替换等于把那些保护一并丢掉；
     * 2. 若哨兵在实现里根本不被识别（本机取证倾向如此），替换的净效果是
     *    **"名单清零、预启动更宽"**，与用户意图相反；
     * 3. 追加是可逆且单调的：最坏情况只是多了一个不存在的包名。
     *
     * 解析失败（原值不是合法 JSON）时以空对象起步，字段按默认补齐。
     */
    fun buildDisabled(original: String?): String {
        val obj = try {
            if (original.isNullOrBlank()) JSONObject() else JSONObject(original)
        } catch (t: Throwable) {
            Log.w(TAG, "原值不是合法 JSON，按默认模板构造", t)
            JSONObject()
        }
        if (!obj.has(FIELD_FEATURE_DISABLE)) obj.put(FIELD_FEATURE_DISABLE, false)
        if (!obj.has(FIELD_BG_INTERCEPT)) obj.put(FIELD_BG_INTERCEPT, false)
        val list = obj.optJSONArray(FIELD_LIST) ?: JSONArray()
        var has = false
        for (i in 0 until list.length()) {
            if (list.optString(i) == SENTINEL) {
                has = true
                break
            }
        }
        if (!has) list.put(SENTINEL)
        obj.put(FIELD_LIST, list)
        return obj.toString()
    }

    // ---------------- 动作 ----------------

    /**
     * 开关变化后的唯一入口。放进 Shizuku 的串行队列执行：
     * 连点开关时，写入与还原必须按顺序落地，不能交叉。
     */
    fun onSwitchChanged(context: Context) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        val enable = prefs.prestartEnabled
        ShizukuShell.submit {
            if (enable) disable(app, prefs) else restore(app, prefs)
            notifyChanged()
        }
    }

    /** 进程启动时对账：开关开着但系统值不含哨兵（被刷新/被重置）时补写一次。 */
    fun reconcile(context: Context) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        if (!prefs.prestartEnabled) return
        ShizukuShell.submit {
            val cur = readRaw(app)
            if (!containsSentinel(cur)) {
                log(app, "对账：开关开着但系统值不含哨兵，补写一次")
                disable(app, prefs)
            }
            notifyChanged()
        }
    }

    private fun disable(context: Context, prefs: Prefs) {
        val before = readRaw(context)
        if (containsSentinel(before)) {
            prefs.prestartApplied = true
            log(context, "已是关闭状态，无需重复写入")
            return
        }
        // 先记原值再写：写失败也不能把原值弄丢
        prefs.prestartOriginal = before ?: ORIGINAL_NULL
        val target = buildDisabled(before)
        write(context, target)
        val after = readRaw(context)
        if (containsSentinel(after)) {
            prefs.prestartApplied = true
            // 措辞刻意避开「已关闭」：开关那一行显示的是「已开启」，
            // 两处都写「关闭」会让人以为功能被关了。这里只说"写入了什么"。
            prefs.prestartLastEvent = stamp("已写入禁用标记")
            log(context, "写入成功：黑名单 ${blacklistSize(after)} 项")
            recordSample(context, prefs, "写入后")
        } else {
            prefs.prestartApplied = false
            prefs.prestartLastEvent = stamp("写入失败（回读未生效）")
            log(context, "写入失败：目标=${shorten(target)} 回读=${shorten(after)}")
        }
    }

    private fun restore(context: Context, prefs: Prefs) {
        val original = prefs.prestartOriginal
        if (original.isEmpty()) {
            log(context, "未记录原值，跳过还原")
            return
        }
        val expectNull = original == ORIGINAL_NULL
        if (expectNull) delete(context) else write(context, original)
        val after = readRaw(context)
        val ok = if (expectNull) after == null else after == original
        if (ok) {
            prefs.prestartApplied = false
            prefs.prestartLastEvent = stamp("已还原为原值")
            log(context, "还原成功：${if (expectNull) "已删除该键" else shorten(after)}")
            recordSample(context, prefs, "还原后")
        } else {
            prefs.prestartLastEvent = stamp("还原失败（回读与预期不符）")
            log(context, "还原失败：预期=${if (expectNull) "键不存在" else shorten(original)} 回读=${shorten(after)}")
        }
    }

    // ---------------- CPU 采样（用于事后判定功能到底有没有效果） ----------------

    /** 手动记一次采样（功能页按钮），与切换时的自动采样同一口径。 */
    fun manualSample(context: Context) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        ShizukuShell.submit {
            recordSample(app, prefs, "手动")
            notifyChanged()
        }
    }

    /**
     * 取一次 CPU 快照并落盘。
     *
     * ## 为什么只在开关切换 / 手动时采，不做定时轮询
     *
     * 这个实验的分段点就是开关切换那一刻。两次快照相减 = 该时段的总 CPU，
     * 再除以时段时长 = 那段时间的平均占用。开着的时段与关着的时段各算一份，直接可比。
     * 定时轮询只会多耗电，换不来更准的结论。
     *
     * ## 指标口径
     *
     * 取 `桌面 CPU / 整机忙时` 而不是绝对 CPU 秒：两段的使用强度不可能一样，
     * 归一化之后"桌面在整机里占多大比重"才可比。同时记 `system_server`，
     * 因为预启动的调度开销会落在这里而不是桌面自己身上。
     *
     * 必须经 Shizuku：普通应用读不到别的进程的 `/proc/<pid>/stat`（hidepid）。
     *
     * 落盘格式（一行，事后按空格切分）：
     * `[预启动] 采样 状态=开 阶段=写入后 home=5949:16210 5134 | sys=3504:70337 53349 | cpu=1513705 10227306 | up=15074.65`
     */
    private fun recordSample(context: Context, prefs: Prefs, phase: String) {
        if (!ShizukuShell.hasPermission()) {
            log(context, "采样跳过（无 Shizuku，读不到系统进程）")
            return
        }
        // 同时采负一屏：它是桌面的常驻邻居，静置就吃 14-15% 单核（2026-11-30 实测），
        // 和桌面一起记，才能判断"桌面这块"的耗电里有多少是它贡献的。
        //
        // **进程不存在时必须给 0 而不是留空**：用户关掉负一屏后 pidof 返回空，
        // 若直接拼成 `pai=:` 会让整行解析失败——而那正是最需要数据的一段。
        // 统一成 `pai=none:0 0`，分析侧按 0 处理。
        val cmd = "d=\$(pidof com.miui.home); s=\$(pidof system_server); " +
                "p=\$(pidof com.miui.personalassistant | awk '{print \$1}'); " +
                "[ -z \"\$p\" ] && p=none; " +
                "hv=\$(awk '{print \$14\" \"\$15}' /proc/\$d/stat 2>/dev/null); [ -z \"\$hv\" ] && hv=\"0 0\"; " +
                "sv=\$(awk '{print \$14\" \"\$15}' /proc/\$s/stat 2>/dev/null); [ -z \"\$sv\" ] && sv=\"0 0\"; " +
                "pv=\$(awk '{print \$14\" \"\$15}' /proc/\$p/stat 2>/dev/null); [ -z \"\$pv\" ] && pv=\"0 0\"; " +
                "echo \"home=\$d:\$hv\"; " +
                "echo \"sys=\$s:\$sv\"; " +
                "echo \"pai=\$p:\$pv\"; " +
                "echo \"cpu=\$(awk '/^cpu /{b=\$2+\$3+\$4+\$7; t=\$2+\$3+\$4+\$5+\$6+\$7+\$8; print b\" \"t}' /proc/stat)\"; " +
                "echo \"up=\$(cut -d' ' -f1 /proc/uptime)\""
        val out = ShizukuShell.execSync(cmd)
        if (out.isNullOrBlank()) {
            log(context, "采样失败：命令无输出")
            return
        }
        val flat = out.replace("\r", "").trim().replace("\n", " | ")
        val on = if (prefs.prestartEnabled) "开" else "关"
        prefs.prestartSamples = prefs.prestartSamples + 1
        // 页面上只放可读摘要，原始行留在日志里给分析脚本用
        prefs.prestartLastSample = "$on · $phase · 桌面 ${cpuSeconds(out, "home=")}s · " +
                "负一屏 ${cpuSeconds(out, "pai=")}s · system ${cpuSeconds(out, "sys=")}s"
        log(context, "采样 状态=$on 阶段=$phase $flat")
    }

    /** 从采样输出里取某个进程的累计 CPU 秒数（jiffies ÷ 100）；取不到返回 "—"。 */
    private fun cpuSeconds(out: String, prefix: String): String {
        // pid 可能是 none（进程不在），所以要容忍非数字
        val m = Regex("$prefix(\\S+?):(\\d+) (\\d+)").find(out) ?: return "—"
        val a = m.groupValues[2].toLongOrNull() ?: 0L
        val b = m.groupValues[3].toLongOrNull() ?: 0L
        return "%.1f".format((a + b) / 100.0)
    }

    /**
     * 写入。**以回读结果为准，不以 API 返回值为准。**
     *
     * 2026-11-30 真机实测（25098PN5AC / HyperOS 4.0.8.0）：
     *
     * | 通道 | 结果 |
     * |---|---|
     * | `Settings.System.putString`（持有 WRITE_SETTINGS） | **返回成功但值不变**，SettingsProvider 层静默丢弃 |
     * | `settings put system …`（Shizuku → shell） | 成功，回读含哨兵 |
     *
     * 所以顺序反过来：先试 Shizuku，再用直写作兜底，每一步都回读比对。
     * 回读才是唯一判据——`putString` 会返回 true 却什么也没写，这个坑不踩第二次。
     */
    private fun write(context: Context, value: String): Boolean {
        if (ShizukuShell.hasPermission()) {
            // 值里带 {}、"、, 必须整体用单引号包住，否则 shell 会吃掉双引号、把大括号当通配符
            ShizukuShell.execSync("settings put system $KEY '$value'")
            if (readRaw(context) == value) return true
        }
        if (canWriteDirectly(context)) {
            try {
                Settings.System.putString(context.contentResolver, KEY, value)
            } catch (t: Throwable) {
                Log.w(TAG, "直写异常", t)
            }
            if (readRaw(context) == value) return true
        }
        return false
    }

    private fun delete(context: Context): Boolean {
        if (ShizukuShell.hasPermission()) {
            ShizukuShell.execSync("settings delete system $KEY")
            if (readRaw(context) == null) return true
        }
        if (canWriteDirectly(context)) {
            try {
                // Settings 的约定：值为 null 等价于删除该行
                Settings.System.putString(context.contentResolver, KEY, null)
            } catch (t: Throwable) {
                Log.w(TAG, "直写删除异常", t)
            }
            if (readRaw(context) == null) return true
        }
        return false
    }

    private fun stamp(action: String): String =
        "${stampFormat.get()!!.format(Date())} $action"

    private fun log(context: Context, msg: String) {
        Log.i(TAG, "[预启动] $msg")
        AppLog.watch(context, msg, "预启动")
    }

    private fun shorten(s: String?, max: Int = 90): String {
        if (s == null) return "null"
        return if (s.length <= max) s else s.take(max) + "…"
    }

    private const val FIELD_FEATURE_DISABLE = "featureDisable"
    private const val FIELD_BG_INTERCEPT = "bgExceptionInterceptDisable"
    private const val FIELD_LIST = "touchDownPreStartBlackList"
}
