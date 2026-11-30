package com.swissknife.inject

import android.content.Context
import android.util.Log
import com.swissknife.core.ShizukuShell
import java.io.File

/**
 * 滚动注入：把 assets 里的 inject.dex 交给 shell 身份执行。
 *
 * 为什么不在应用进程内直接注入：
 *   应用进程没有 INJECT_EVENTS 权限，必须借 Shizuku 的 shell 身份。
 *
 * 为什么 dex 要放到 /data/local/tmp：
 *   应用私有目录（/data/data/...）shell 读不了；
 *   应用可写、shell 也可读的公共位置只有 /data/local/tmp 与外部存储，
 *   而 app_process 从外部存储加载 dex 在部分机型上会被 SELinux 拦，故统一中转一次。
 */
object ScrollInjector {

    private const val TAG = "SwissKnife"
    private const val ASSET_NAME = "inject.dex"
    private const val REMOTE_DEX = "/data/local/tmp/sk_inject.dex"
    private const val PREFIX = "com.swissknife.inject.Injector"

    @Volatile
    private var dexReady = false

    /** 已释放到设备上的 dex 对应的 versionCode；-1 表示还没释放过。 */
    @Volatile
    private var stagedVersion = -1L

    /**
     * 确保设备上有一份可用的 dex。
     *
     * **缓存判据必须带版本号**：升级后 assets 里的 dex 会变，而 cacheDir **不会**被系统清掉。
     * 早先只判断"文件是否存在"，结果注入器一旦改过就"升了没生效"，只能靠用户清缓存救，
     * 而且现象是注入失败/行为仍旧，极难联想到缓存。现在暂存文件名带 versionCode，
     * 升级后自然会用新文件；旧版本的暂存顺手删掉，不会一版留一份。
     */
    fun ensureDex(context: Context): Boolean {
        val version = appVersionCode(context)
        if (dexReady && stagedVersion == version) return true
        return try {
            val staged = File(context.cacheDir, "$ASSET_NAME.v$version")
            if (!staged.exists() || staged.length() == 0L) {
                context.cacheDir.listFiles { f -> f.name.startsWith("$ASSET_NAME.v") }
                    ?.forEach { if (it.name != staged.name) it.delete() }
                context.assets.open(ASSET_NAME).use { input ->
                    staged.outputStream().use { output -> input.copyTo(output) }
                }
            }
            // 用外部存储做中转：应用可写、shell 可读
            val relay = File(
                context.getExternalFilesDir(null) ?: context.cacheDir,
                "$ASSET_NAME.v$version"
            )
            if (!relay.exists() || relay.length() != staged.length()) {
                staged.copyTo(relay, overwrite = true)
            }
            val out = ShizukuShell.execSync(
                "cp \"${relay.absolutePath}\" $REMOTE_DEX && chmod 644 $REMOTE_DEX && echo OK"
            )
            dexReady = out?.contains("OK") == true
            if (dexReady) stagedVersion = version
            dexReady
        } catch (t: Throwable) {
            Log.w(TAG, "准备 dex 失败", t)
            false
        }
    }

    /** 取不到版本号时退回 0：至少能跑，只是升级后不会自动刷新（下次进程重启会重放）。 */
    @Suppress("DEPRECATION")
    private fun appVersionCode(context: Context): Long = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
    } catch (_: Throwable) {
        0L
    }

    /**
     * 注入一次滚动。必须在子线程调用。
     *
     * @param x        触点横坐标（像素）
     * @param y        触点纵坐标（像素）
     * @param vscroll  滚动量，负值=向上翻（看下一集）
     * @param count    连续注入次数
     * @param interval 多次之间的间隔（毫秒）
     */
    fun inject(
        context: Context,
        x: Float,
        y: Float,
        vscroll: Float = -5f,
        count: Int = 1,
        interval: Int = 0
    ): Boolean {
        if (!ShizukuShell.hasPermission()) return false
        if (!ensureDex(context)) return false
        val cmd = "app_process -Djava.class.path=$REMOTE_DEX /system/bin $PREFIX " +
                "${x.toInt()} ${y.toInt()} $vscroll $count $interval"
        val out = ShizukuShell.execSync(cmd)
        val ok = out?.contains("inject=true") == true
        if (!ok) Log.w(TAG, "注入未成功：$out")
        return ok
    }

    /** 在屏幕中心注入一次，坐标按当前分辨率实时计算，不写死。 */
    fun injectAtCenter(context: Context, vscroll: Float = -5f): Boolean {
        val dm = context.resources.displayMetrics
        return inject(context, dm.widthPixels * 0.5f, dm.heightPixels * 0.5f, vscroll)
    }
}
