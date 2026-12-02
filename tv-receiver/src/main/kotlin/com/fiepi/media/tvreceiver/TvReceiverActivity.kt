package com.fiepi.media.tvreceiver

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.fiepi.media.cast.protocol.CastCommandRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale

class TvReceiverActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var surfaceView: SurfaceView
    private lateinit var standbyContainer: LinearLayout
    private lateinit var standbyDeviceInfo: TextView
    private lateinit var hudContainer: LinearLayout
    private lateinit var hudTitle: TextView
    private lateinit var hudStatus: TextView

    private lateinit var player: TvMpvPlayer
    private lateinit var controlServer: TvControlServer
    private lateinit var nsdAdvertiser: TvNsdAdvertiser

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val hideHudHandler = Handler(Looper.getMainLooper())
    private val hideHudRunnable = Runnable { hudContainer.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_tv_receiver)

        surfaceView = findViewById(R.id.tv_surface_view)
        standbyContainer = findViewById(R.id.standby_container)
        standbyDeviceInfo = findViewById(R.id.tv_standby_device_info)
        hudContainer = findViewById(R.id.hud_container)
        hudTitle = findViewById(R.id.tv_hud_title)
        hudStatus = findViewById(R.id.tv_hud_status)

        surfaceView.holder.addCallback(this)

        player = TvMpvPlayer(
            context = this,
            onPlaybackStoppedOrEnded = {
                runOnUiThread {
                    standbyContainer.visibility = View.VISIBLE
                    hudContainer.visibility = View.GONE
                }
            }
        )

        val deviceName = "IsekaiCast (${Build.MODEL})"
        val deviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: Build.MODEL

        controlServer = TvControlServer(
            deviceId = deviceId,
            deviceName = deviceName,
            player = player,
            onLoadRequested = {
                runOnUiThread {
                    standbyContainer.visibility = View.GONE
                    showHudTemporarily()
                }
            }
        )
        val port = controlServer.start()

        nsdAdvertiser = TvNsdAdvertiser(this)
        nsdAdvertiser.register(deviceName, port)

        val ip = TvNsdAdvertiser.getLanIpAddress()
        standbyDeviceInfo.text = if (ip != null) {
            "$deviceName  •  $ip:$port"
        } else {
            getString(R.string.standby_ip_unavailable)
        }

        uiScope.launch {
            player.state.collectLatest { state ->
                if (state.state != "idle") {
                    standbyContainer.visibility = View.GONE
                    hudTitle.text = state.title
                    hudStatus.text = buildString {
                        append(if (state.isPlaying) "▶ " else "⏸ ")
                        append(formatMs(state.positionMs))
                        append(" / ")
                        append(formatMs(state.durationMs))
                    }
                } else {
                    standbyContainer.visibility = View.VISIBLE
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (standbyContainer.visibility == View.VISIBLE) {
            return super.onKeyDown(keyCode, event)
        }

        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_SPACE -> {
                uiScope.launch { player.executeCommand(CastCommandRequest(action = "toggle_play")) }
                showHudTemporarily()
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                uiScope.launch { player.executeCommand(CastCommandRequest(action = "seek_by", offsetMs = -10_000L)) }
                showHudTemporarily()
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                uiScope.launch { player.executeCommand(CastCommandRequest(action = "seek_by", offsetMs = 10_000L)) }
                showHudTemporarily()
                true
            }
            KeyEvent.KEYCODE_MEDIA_STOP,
            KeyEvent.KEYCODE_BACK -> {
                uiScope.launch { player.stop() }
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun showHudTemporarily() {
        hudContainer.visibility = View.VISIBLE
        hideHudHandler.removeCallbacks(hideHudRunnable)
        hideHudHandler.postDelayed(hideHudRunnable, 4000L)
    }

    private fun formatMs(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L)) / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        player.attachSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        player.setSurfaceSize(width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        player.detachSurface()
    }

    override fun onDestroy() {
        hideHudHandler.removeCallbacks(hideHudRunnable)
        nsdAdvertiser.unregister()
        controlServer.stop()
        player.destroy()
        uiScope.cancel()
        super.onDestroy()
    }
}
