package com.isekaicast.scrcpy.ui

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.isekaicast.scrcpy.R
import com.isekaicast.scrcpy.ScrcpyConfig
import com.isekaicast.scrcpy.ScrcpyLauncher
import com.isekaicast.scrcpy.ScrcpyState
import com.isekaicast.scrcpy.ScrcpyVideoCodec
import com.isekaicast.scrcpy.session.ScrcpyMirrorController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 荣耀智慧屏 LOK-350 专用全屏镜像 Activity（运行在独立 :scrcpy 进程）：
 * - 遥控器焦点锁定与误触拦截（方向键/快进键默认拦截，音量键放行电视系统）；
 * - 单按返回键不直接退出，唤出 3 按钮极简浮层并在 2.5 秒内支持双按返回断开；
 * - 按视频实际宽高比自适应居中缩放 SurfaceView（横竖屏自动适配）。
 */
class ScrcpyMirrorActivity : Activity(), SurfaceHolder.Callback {

    companion object {
        private const val DOUBLE_BACK_WINDOW_MS = 2_500L
        private const val HUD_AUTO_HIDE_MS = 6_000L
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var statusBanner: TextView
    private lateinit var quickHudPanel: LinearLayout
    private lateinit var hudStatsText: TextView
    private lateinit var btnReconnect: Button
    private lateinit var btnToggleResolution: Button
    private lateinit var btnToggleCodec: Button
    private lateinit var btnToggleAudio: Button
    private lateinit var btnDisconnect: Button

    private lateinit var currentConfig: ScrcpyConfig
    private lateinit var controller: ScrcpyMirrorController
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var surfaceReady = false
    private var lastBackPressMs = 0L
    private var isHudVisible = false
    private var isExplicitExit = false

    private var latestStreamState: ScrcpyState.Streaming? = null

    private val autoHideHudRunnable = Runnable { hideHud() }
    private val statsRefreshRunnable = object : Runnable {
        override fun run() {
            if (!isHudVisible) return
            updateHudStats()
            mainHandler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_scrcpy_mirror)
        enterImmersiveMode()

        @Suppress("DEPRECATION")
        val cfg = intent.getSerializableExtra(ScrcpyLauncher.EXTRA_CONFIG) as? ScrcpyConfig
        if (cfg == null || cfg.host.isBlank()) {
            finish()
            return
        }
        currentConfig = cfg

        bindViews()
        setupController()
        surfaceView.holder.addCallback(this)
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        surfaceView = findViewById(R.id.mirrorSurfaceView)
        statusBanner = findViewById(R.id.statusBanner)
        quickHudPanel = findViewById(R.id.quickHudPanel)
        hudStatsText = findViewById(R.id.hudStatsText)
        btnReconnect = findViewById(R.id.btnReconnect)
        btnToggleResolution = findViewById(R.id.btnToggleResolution)
        btnToggleCodec = findViewById(R.id.btnToggleCodec)
        btnToggleAudio = findViewById(R.id.btnToggleAudio)
        btnDisconnect = findViewById(R.id.btnDisconnect)

        updateHudLabels()

        btnReconnect.setOnClickListener {
            hideHud()
            restartMirror()
        }
        btnToggleResolution.setOnClickListener {
            val nextMaxSize = if (currentConfig.maxSize == 0) 1920 else 0
            currentConfig = currentConfig.copy(maxSize = nextMaxSize)
            updateHudLabels()
            hideHud()
            restartMirror()
        }
        btnToggleCodec.setOnClickListener {
            val nextCodec = if (currentConfig.videoCodec == ScrcpyVideoCodec.H265) {
                ScrcpyVideoCodec.H264
            } else {
                ScrcpyVideoCodec.H265
            }
            currentConfig = currentConfig.copy(
                videoCodec = nextCodec,
                videoBitRate = if (nextCodec == ScrcpyVideoCodec.H264) 8_000_000 else 10_000_000,
                disableBFrames = false,
                iFrameIntervalSec = 0
            )
            updateHudLabels()
            hideHud()
            restartMirror()
        }
        btnToggleAudio.setOnClickListener {
            currentConfig = currentConfig.copy(audioEnabled = !currentConfig.audioEnabled)
            updateHudLabels()
            hideHud()
            restartMirror()
        }
        btnDisconnect.setOnClickListener {
            disconnectAndFinish()
        }
    }

    private fun setupController() {
        controller = ScrcpyMirrorController(
            context = applicationContext,
            onVideoSizeChanged = { videoW, videoH ->
                runOnUiThread { adjustSurfaceAspectRatio(videoW, videoH) }
            },
            onEffectiveConfigChanged = { updatedConfig ->
                runOnUiThread {
                    currentConfig = updatedConfig
                    updateHudLabels()
                }
            }
        )

        uiScope.launch {
            controller.state.collect { state ->
                when (state) {
                    is ScrcpyState.Idle -> {
                        statusBanner.visibility = View.VISIBLE
                        statusBanner.text = "准备就绪"
                    }
                    is ScrcpyState.Connecting -> {
                        statusBanner.visibility = View.VISIBLE
                        statusBanner.text = state.stage
                    }
                    is ScrcpyState.Streaming -> {
                        latestStreamState = state
                        statusBanner.visibility = View.GONE
                        if (isHudVisible) {
                            updateHudStats()
                        }
                    }
                    is ScrcpyState.Reconnecting -> {
                        statusBanner.visibility = View.VISIBLE
                        statusBanner.text = "连接中断（${state.reason}），${state.delayMs / 1000}s 后第 ${state.attempt} 次重连..."
                    }
                    is ScrcpyState.Error -> {
                        statusBanner.visibility = View.VISIBLE
                        statusBanner.text = "投屏错误：${state.message}"
                    }
                    is ScrcpyState.Stopped -> Unit
                }
            }
        }
    }

    private fun updateHudLabels() {
        btnToggleResolution.text = if (currentConfig.maxSize == 0) {
            "当前：原生（切 1080p）"
        } else {
            "当前：1080p（切原生）"
        }
        btnToggleCodec.text = if (currentConfig.videoCodec == ScrcpyVideoCodec.H265) {
            "编码：H.265（切 H.264）"
        } else {
            "编码：H.264（切 H.265）"
        }
        btnToggleAudio.text = if (currentConfig.audioEnabled) {
            "音频：开（点击关）"
        } else {
            "音频：关（点击开）"
        }
    }

    private fun restartMirror() {
        if (surfaceReady) {
            controller.start(currentConfig, surfaceView.holder.surface)
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        controller.start(currentConfig, holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        controller.stopSessionOnly()
    }

    /**
     * 核心：电视遥控器按键隔离与防误退逻辑。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode

        // 1. 音量键始终放行给荣耀智慧屏系统处理
        if (code == KeyEvent.KEYCODE_VOLUME_UP ||
            code == KeyEvent.KEYCODE_VOLUME_DOWN ||
            code == KeyEvent.KEYCODE_VOLUME_MUTE
        ) {
            return super.dispatchKeyEvent(event)
        }

        // 2. 菜单键：切换快捷操作浮层
        if (code == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_UP) {
                if (isHudVisible) hideHud() else showHud()
            }
            return true
        }

        // 3. 返回键：双按退出 + 首次呼出浮层防误触
        if (code == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) {
                val now = SystemClock.elapsedRealtime()
                if (isHudVisible && now - lastBackPressMs <= DOUBLE_BACK_WINDOW_MS) {
                    disconnectAndFinish()
                } else {
                    lastBackPressMs = now
                    showHud()
                }
            }
            return true
        }

        // 4. 浮层显示时，允许方向键与确认键在 3 个按钮间导航
        if (isHudVisible) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                rescheduleHudAutoHide()
            }
            return super.dispatchKeyEvent(event)
        }

        // 5. 纯观影镜像模式下，消费所有方向键与媒体快进/快退键，彻底杜绝误触
        return when (code) {
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            KeyEvent.KEYCODE_MEDIA_REWIND,
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> true
            else -> super.dispatchKeyEvent(event)
        }
    }

    private fun showHud() {
        isHudVisible = true
        rootContainer.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        quickHudPanel.visibility = View.VISIBLE
        updateHudStats()
        mainHandler.removeCallbacks(statsRefreshRunnable)
        mainHandler.postDelayed(statsRefreshRunnable, 500L)
        btnReconnect.requestFocus()
        rescheduleHudAutoHide()
    }

    private fun hideHud() {
        isHudVisible = false
        mainHandler.removeCallbacks(autoHideHudRunnable)
        mainHandler.removeCallbacks(statsRefreshRunnable)
        quickHudPanel.visibility = View.GONE
        rootContainer.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        rootContainer.requestFocus()
    }

    private fun updateHudStats() {
        val stream = latestStreamState
        if (stream == null) {
            hudStatsText.visibility = View.GONE
            return
        }
        val fps = if (::controller.isInitialized) controller.currentRenderedFps() else 0
        val resText = if (stream.width > 0 && stream.height > 0) "${stream.width}x${stream.height}" else "-"
        val transport = stream.transportLabel.ifBlank { "ADB" }
        hudStatsText.text = "${stream.codecLabel} $resText  |  ${fps} fps  |  $transport"
        hudStatsText.visibility = View.VISIBLE
    }

    private fun rescheduleHudAutoHide() {
        mainHandler.removeCallbacks(autoHideHudRunnable)
        mainHandler.postDelayed(autoHideHudRunnable, HUD_AUTO_HIDE_MS)
    }

    private fun adjustSurfaceAspectRatio(videoWidth: Int, videoHeight: Int) {
        if (videoWidth <= 0 || videoHeight <= 0) return
        val parentW = rootContainer.width
        val parentH = rootContainer.height
        if (parentW <= 0 || parentH <= 0) return

        val videoRatio = videoWidth.toFloat() / videoHeight.toFloat()
        val parentRatio = parentW.toFloat() / parentH.toFloat()

        val targetW: Int
        val targetH: Int
        if (videoRatio > parentRatio) {
            targetW = parentW
            targetH = (parentW / videoRatio).toInt()
        } else {
            targetH = parentH
            targetW = (parentH * videoRatio).toInt()
        }

        val lp = surfaceView.layoutParams
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            surfaceView.layoutParams = lp
        }
    }

    private fun enterImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { ctrl ->
                ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    private fun disconnectAndFinish() {
        isExplicitExit = true
        mainHandler.removeCallbacks(autoHideHudRunnable)
        controller.release()
        finish()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(autoHideHudRunnable)
        mainHandler.removeCallbacks(statsRefreshRunnable)
        uiScope.cancel()
        if (::controller.isInitialized) {
            controller.release()
        }
        super.onDestroy()
        // 独立 :scrcpy 进程在退出时主动销毁自身，彻底释放 2GB 电视内存与硬件解码器句柄
        if (isExplicitExit) {
            Process.killProcess(Process.myPid())
        }
    }
}
