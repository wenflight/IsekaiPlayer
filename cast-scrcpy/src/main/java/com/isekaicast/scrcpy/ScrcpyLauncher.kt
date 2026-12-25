package com.isekaicast.scrcpy

import android.content.Context
import android.content.Intent
import com.isekaicast.scrcpy.ui.ScrcpyMirrorActivity

/**
 * 供 IsekaiCast-TV 宿主 App 调用的唯一入口。
 * 与 Media3 完全解耦，通过 onBeforeLaunch 回调确保宿主先释放硬解槽位。
 */
object ScrcpyLauncher {
    internal const val EXTRA_CONFIG = "extra_scrcpy_config"

    /**
     * 启动无线 scrcpy 镜像页（运行在独立 :scrcpy 进程）。
     *
     * @param context 宿主 Context
     * @param config 投屏连接与编解码参数
     * @param onBeforeLaunch 启动前钩子：请在此释放 IsekaiCast-TV 当前的 Media3 / ExoPlayer 实例
     */
    fun launch(
        context: Context,
        config: ScrcpyConfig,
        onBeforeLaunch: () -> Unit = {}
    ) {
        onBeforeLaunch()
        val intent = Intent(context, ScrcpyMirrorActivity::class.java).apply {
            putExtra(EXTRA_CONFIG, config)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
