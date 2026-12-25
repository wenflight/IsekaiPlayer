package com.fiepi.media.tvreceiver

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import com.fiepi.media.cast.protocol.CastCommandRequest
import com.fiepi.media.cast.protocol.CastPlaybackState
import com.isekaicast.scrcpy.ScrcpyConfig
import com.isekaicast.scrcpy.ScrcpyLauncher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(UnstableApi::class)
class TvReceiverActivity : Activity(), SurfaceHolder.Callback {

    companion object {
        private const val PREFS_NAME = "tv_receiver_prefs"
        private const val KEY_SCRCPY_HOST = "scrcpy_last_host"
        private const val KEY_SCRCPY_PORT = "scrcpy_last_port"
        private const val DEFAULT_SCRCPY_PORT = 5555
    }

    private lateinit var videoFrame: AspectRatioFrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var subtitleView: SubtitleView
    private lateinit var standbyContainer: LinearLayout
    private lateinit var standbyDeviceInfo: TextView
    private lateinit var btnStandbyDecoder: Button
    private lateinit var cardScrcpyMirror: LinearLayout
    private lateinit var tvScrcpyCardHint: TextView

    private lateinit var controlsOverlay: RelativeLayout
    private lateinit var tvCtrlTitle: TextView
    private lateinit var tvCtrlDecoderInfo: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var tvTimeCurrent: TextView
    private lateinit var tvTimeEnd: TextView
    private lateinit var tvTimeTotal: TextView

    private lateinit var btnRewind: Button
    private lateinit var btnPlayPause: Button
    private lateinit var btnForward: Button
    private lateinit var btnSubtitles: Button
    private lateinit var btnAudio: Button
    private lateinit var btnSpeed: Button
    private lateinit var btnDecoder: Button
    private lateinit var btnStop: Button

    private lateinit var player: TvMpvPlayer
    private lateinit var controlServer: TvControlServer
    private lateinit var nsdAdvertiser: TvNsdAdvertiser

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val hideControlsHandler = Handler(Looper.getMainLooper())
    private val hideControlsRunnable = Runnable {
        if (activeDialog == null && !isSeekingFromTouch) {
            controlsOverlay.visibility = View.GONE
        }
    }

    private var activeDialog: AlertDialog? = null
    private var isSeekingFromTouch = false
    private var latestState = CastPlaybackState()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_tv_receiver)

        bindViews()
        configureSubtitleView()
        surfaceView.holder.addCallback(this)

        player = TvMpvPlayer(
            context = this,
            onPlaybackStoppedOrEnded = {
                runOnUiThread {
                    activeDialog?.dismiss()
                    subtitleView.setCues(emptyList())
                    videoFrame.setAspectRatio(0f)
                    controlsOverlay.visibility = View.GONE
                    standbyContainer.visibility = View.VISIBLE
                    btnStandbyDecoder.requestFocus()
                }
            },
            onCuesChanged = { cues ->
                runOnUiThread { subtitleView.setCues(cues) }
            },
            onVideoSizeChanged = { width, height, pixelRatio ->
                runOnUiThread {
                    videoFrame.setAspectRatio(
                        if (width > 0 && height > 0) (width * pixelRatio) / height.toFloat() else 0f
                    )
                }
            },
            onScaleModeChanged = { mode ->
                runOnUiThread {
                    videoFrame.resizeMode = if (mode == "fill") {
                        AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    } else {
                        AspectRatioFrameLayout.RESIZE_MODE_FIT
                    }
                }
            }
        )
        player.attachSurfaceView(surfaceView)

        val deviceName = "IsekaiCast (${Build.MODEL})"
        val deviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: Build.MODEL

        controlServer = TvControlServer(
            deviceId = deviceId,
            deviceName = deviceName,
            player = player,
            onLoadRequested = {
                runOnUiThread {
                    standbyContainer.visibility = View.GONE
                    showControlsTemporarily()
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

        setupListeners()
        ensureStandbyFocus(preferScrcpy = true)

        uiScope.launch {
            player.state.collectLatest { state ->
                latestState = state
                renderState(state)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ensureStandbyFocus(preferScrcpy = true)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            ensureStandbyFocus(preferScrcpy = true)
        }
    }

    private fun ensureStandbyFocus(preferScrcpy: Boolean = true) {
        if (standbyContainer.visibility != View.VISIBLE || activeDialog != null) return
        if (btnStandbyDecoder.hasFocus() || cardScrcpyMirror.hasFocus()) return
        val target: View = if (preferScrcpy) cardScrcpyMirror else btnStandbyDecoder
        target.post {
            if (standbyContainer.visibility == View.VISIBLE &&
                activeDialog == null &&
                !btnStandbyDecoder.hasFocus() &&
                !cardScrcpyMirror.hasFocus()
            ) {
                target.requestFocus()
            }
        }
    }

    private fun bindViews() {
        videoFrame = findViewById(R.id.tv_video_frame)
        surfaceView = findViewById(R.id.tv_surface_view)
        subtitleView = findViewById(R.id.tv_subtitle_view)
        standbyContainer = findViewById(R.id.standby_container)
        standbyDeviceInfo = findViewById(R.id.tv_standby_device_info)
        btnStandbyDecoder = findViewById(R.id.btn_standby_decoder)
        cardScrcpyMirror = findViewById(R.id.card_scrcpy_mirror)
        tvScrcpyCardHint = findViewById(R.id.tv_scrcpy_card_hint)
        updateScrcpyCardHint()

        controlsOverlay = findViewById(R.id.controls_overlay)
        tvCtrlTitle = findViewById(R.id.tv_ctrl_title)
        tvCtrlDecoderInfo = findViewById(R.id.tv_ctrl_decoder_info)
        seekBar = findViewById(R.id.tv_seek_bar)
        tvTimeCurrent = findViewById(R.id.tv_time_current)
        tvTimeEnd = findViewById(R.id.tv_time_end)
        tvTimeTotal = findViewById(R.id.tv_time_total)

        btnRewind = findViewById(R.id.btn_rewind)
        btnPlayPause = findViewById(R.id.btn_play_pause)
        btnForward = findViewById(R.id.btn_forward)
        btnSubtitles = findViewById(R.id.btn_subtitles)
        btnAudio = findViewById(R.id.btn_audio)
        btnSpeed = findViewById(R.id.btn_speed)
        btnDecoder = findViewById(R.id.btn_decoder)
        btnStop = findViewById(R.id.btn_stop)
    }

    private fun configureSubtitleView() {
        subtitleView.setStyle(
            CaptionStyleCompat(
                Color.WHITE,
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                Color.BLACK,
                Typeface.DEFAULT_BOLD
            )
        )
        subtitleView.setApplyEmbeddedStyles(true)
        subtitleView.setApplyEmbeddedFontSizes(true)
        subtitleView.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * 1.15f)
        subtitleView.setBottomPaddingFraction(0.06f)
    }

    private fun setupListeners() {
        surfaceView.setOnClickListener {
            if (standbyContainer.visibility != View.VISIBLE) {
                if (controlsOverlay.visibility == View.VISIBLE) {
                    controlsOverlay.visibility = View.GONE
                    hideControlsHandler.removeCallbacks(hideControlsRunnable)
                } else {
                    showControlsTemporarily()
                }
            }
        }
        surfaceView.isFocusable = false
        surfaceView.isFocusableInTouchMode = false
        videoFrame.isFocusable = false
        videoFrame.isFocusableInTouchMode = false
        subtitleView.isFocusable = false
        subtitleView.isFocusableInTouchMode = false

        btnStandbyDecoder.setOnClickListener {
            showDecoderDialog()
        }

        cardScrcpyMirror.setOnClickListener {
            showScrcpyConnectDialog()
        }

        btnRewind.setOnClickListener {
            uiScope.launch { player.executeCommand(CastCommandRequest(action = "seek_by", offsetMs = -10_000L)) }
            showControlsTemporarily(focusTarget = btnRewind)
        }

        btnPlayPause.setOnClickListener {
            uiScope.launch { player.executeCommand(CastCommandRequest(action = "toggle_play")) }
            showControlsTemporarily(focusTarget = btnPlayPause)
        }

        btnForward.setOnClickListener {
            uiScope.launch { player.executeCommand(CastCommandRequest(action = "seek_by", offsetMs = 10_000L)) }
            showControlsTemporarily(focusTarget = btnForward)
        }

        btnSubtitles.setOnClickListener {
            showSubtitleDialog()
        }

        btnAudio.setOnClickListener {
            showAudioDialog()
        }

        btnSpeed.setOnClickListener {
            showSpeedDialog()
        }

        btnDecoder.setOnClickListener {
            showDecoderDialog()
        }

        btnStop.setOnClickListener {
            uiScope.launch { player.stop() }
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && latestState.durationMs > 0L) {
                    val targetMs = (latestState.durationMs * progress) / 1000L
                    tvTimeCurrent.text = formatMs(targetMs)
                    scheduleHideControls()
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                isSeekingFromTouch = true
                hideControlsHandler.removeCallbacks(hideControlsRunnable)
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                isSeekingFromTouch = false
                if (latestState.durationMs > 0L && sb != null) {
                    val targetMs = (latestState.durationMs * sb.progress) / 1000L
                    uiScope.launch { player.executeCommand(CastCommandRequest(action = "seek", positionMs = targetMs)) }
                }
                scheduleHideControls()
            }
        })
    }

    private fun renderState(state: CastPlaybackState) {
        val decoderLabel = decoderDisplayLabel(state.decoderMode)
        btnStandbyDecoder.text = getString(R.string.standby_decoder_fmt, decoderLabel)

        if (state.state == "idle") {
            standbyContainer.visibility = View.VISIBLE
            controlsOverlay.visibility = View.GONE
            return
        }

        standbyContainer.visibility = View.GONE
        tvCtrlTitle.text = state.title

        val hwText = state.hwdecCurrent.ifBlank { "-" }
        val statusText = when {
            !state.errorMessage.isNullOrBlank() -> state.errorMessage!!
            state.isBuffering -> "缓冲中"
            state.isPlaying -> "播放中"
            else -> "已暂停"
        }
        tvCtrlDecoderInfo.text = "$statusText  •  模式: $decoderLabel  •  hwdec: $hwText"

        btnPlayPause.text = getString(if (state.isPlaying) R.string.ctrl_pause else R.string.ctrl_play)
        btnSpeed.text = "${state.playbackSpeed}x"
        btnSubtitles.text = "${getString(R.string.ctrl_subtitles)} (${state.subtitleTracks.size})"
        btnAudio.text = "${getString(R.string.ctrl_audio)} (${state.audioTracks.size})"
        btnDecoder.text = "${getString(R.string.ctrl_decoder)}: $decoderLabel"

        if (!isSeekingFromTouch) {
            tvTimeCurrent.text = formatMs(state.positionMs)
            tvTimeTotal.text = formatMs(state.durationMs)
            if (state.durationMs > 0L) {
                seekBar.progress = ((state.positionMs * 1000L) / state.durationMs).toInt().coerceIn(0, 1000)
                val remainingMs = (state.durationMs - state.positionMs).coerceAtLeast(0L)
                val speed = if (state.playbackSpeed > 0f) state.playbackSpeed else 1f
                val realRemainingMs = (remainingMs.toDouble() / speed.toDouble()).toLong()
                val endClock = SimpleDateFormat("HH:mm", Locale.getDefault())
                    .format(Date(System.currentTimeMillis() + realRemainingMs))
                tvTimeEnd.text = getString(R.string.ctrl_ends_at, endClock)
                tvTimeEnd.visibility = View.VISIBLE
            } else {
                seekBar.progress = 0
                tvTimeEnd.visibility = View.GONE
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && controlsOverlay.visibility == View.VISIBLE) {
            scheduleHideControls()
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (standbyContainer.visibility == View.VISIBLE) {
            if (activeDialog == null) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        btnStandbyDecoder.requestFocus()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        cardScrcpyMirror.requestFocus()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT,
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (!btnStandbyDecoder.hasFocus() && !cardScrcpyMirror.hasFocus()) {
                            cardScrcpyMirror.requestFocus()
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER -> {
                        if (!btnStandbyDecoder.hasFocus() && !cardScrcpyMirror.hasFocus()) {
                            cardScrcpyMirror.requestFocus()
                            return true
                        }
                    }
                }
            }
            return super.onKeyDown(keyCode, event)
        }

        if (controlsOverlay.visibility == View.VISIBLE) {
            return when (keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    controlsOverlay.visibility = View.GONE
                    hideControlsHandler.removeCallbacks(hideControlsRunnable)
                    true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    uiScope.launch { player.executeCommand(CastCommandRequest(action = "toggle_play")) }
                    scheduleHideControls()
                    true
                }
                KeyEvent.KEYCODE_MEDIA_STOP -> {
                    uiScope.launch { player.stop() }
                    true
                }
                else -> super.onKeyDown(keyCode, event)
            }
        }

        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_SPACE -> {
                uiScope.launch { player.executeCommand(CastCommandRequest(action = "toggle_play")) }
                showControlsTemporarily(focusTarget = btnPlayPause)
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                uiScope.launch { player.executeCommand(CastCommandRequest(action = "seek_by", offsetMs = -10_000L)) }
                showControlsTemporarily(focusTarget = btnRewind)
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                uiScope.launch { player.executeCommand(CastCommandRequest(action = "seek_by", offsetMs = 10_000L)) }
                showControlsTemporarily(focusTarget = btnForward)
                true
            }
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_MENU -> {
                showControlsTemporarily(focusTarget = btnPlayPause)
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

    private fun showControlsTemporarily(focusTarget: View = btnPlayPause) {
        controlsOverlay.visibility = View.VISIBLE
        focusTarget.requestFocus()
        scheduleHideControls()
    }

    private fun scheduleHideControls() {
        hideControlsHandler.removeCallbacks(hideControlsRunnable)
        hideControlsHandler.postDelayed(hideControlsRunnable, 6000L)
    }

    private fun showSubtitleDialog() {
        val tracks = latestState.subtitleTracks
        val labels = mutableListOf(getString(R.string.ctrl_track_off))
        val ids = mutableListOf(-1)
        var checked = 0

        tracks.forEachIndexed { idx, track ->
            val label = buildString {
                append(track.title.ifBlank { "字幕 ${track.id}" })
                if (!track.language.isNullOrBlank()) append(" (${track.language})")
                if (track.external) append(" [外挂]")
            }
            labels.add(label)
            ids.add(track.id)
            if (track.selected) checked = idx + 1
        }

        showPickerDialog(getString(R.string.ctrl_subtitles), labels.toTypedArray(), checked) { which ->
            uiScope.launch {
                player.executeCommand(
                    CastCommandRequest(action = "select_track", trackType = "sub", trackId = ids[which])
                )
            }
        }
    }

    private fun showAudioDialog() {
        val tracks = latestState.audioTracks
        if (tracks.isEmpty()) {
            Toast.makeText(this, R.string.ctrl_no_audio_tracks, Toast.LENGTH_SHORT).show()
            return
        }
        val labels = tracks.map { track ->
            buildString {
                append(track.title.ifBlank { "音轨 ${track.id}" })
                if (!track.language.isNullOrBlank()) append(" (${track.language})")
            }
        }.toTypedArray()
        val checked = tracks.indexOfFirst { it.selected }.coerceAtLeast(0)

        showPickerDialog(getString(R.string.ctrl_audio), labels, checked) { which ->
            uiScope.launch {
                player.executeCommand(
                    CastCommandRequest(action = "select_track", trackType = "audio", trackId = tracks[which].id)
                )
            }
        }
    }

    private fun showSpeedDialog() {
        val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val labels = speeds.map { "${it}x" }.toTypedArray()
        val checked = speeds.indexOfFirst { it == latestState.playbackSpeed }.let { if (it >= 0) it else 2 }

        showPickerDialog("倍速", labels, checked) { which ->
            uiScope.launch {
                player.executeCommand(CastCommandRequest(action = "set_speed", speed = speeds[which]))
            }
        }
    }

    private fun showDecoderDialog() {
        val modes = listOf(
            TvMpvPlayer.MODE_EXO to getString(R.string.decoder_exo),
            TvMpvPlayer.MODE_EMBED to getString(R.string.decoder_embed),
            TvMpvPlayer.MODE_AUTO to getString(R.string.decoder_auto),
            TvMpvPlayer.MODE_COPY to getString(R.string.decoder_copy),
            TvMpvPlayer.MODE_SW to getString(R.string.decoder_sw),
            TvMpvPlayer.MODE_VULKAN to getString(R.string.decoder_vulkan)
        )
        val labels = modes.map { it.second }.toTypedArray()
        val checked = modes.indexOfFirst { it.first == latestState.decoderMode }.coerceAtLeast(0)

        showPickerDialog(getString(R.string.decoder_title), labels, checked) { which ->
            val mode = modes[which].first
            uiScope.launch { player.setDecoderMode(mode) }
        }
    }

    private fun showPickerDialog(
        title: String,
        items: Array<String>,
        checkedItem: Int,
        onSelected: (Int) -> Unit
    ) {
        activeDialog?.dismiss()
        hideControlsHandler.removeCallbacks(hideControlsRunnable)
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setSingleChoiceItems(items, checkedItem) { d, which ->
                onSelected(which)
                d.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener {
                activeDialog = null
                if (controlsOverlay.visibility == View.VISIBLE) {
                    scheduleHideControls()
                } else if (standbyContainer.visibility == View.VISIBLE) {
                    ensureStandbyFocus(preferScrcpy = false)
                }
            }
            .create()
        activeDialog = dialog
        dialog.show()
    }

    private fun updateScrcpyCardHint() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedHost = prefs.getString(KEY_SCRCPY_HOST, "").orEmpty().trim()
        val savedPort = prefs.getInt(KEY_SCRCPY_PORT, DEFAULT_SCRCPY_PORT)
        tvScrcpyCardHint.text = if (savedHost.isNotEmpty()) {
            getString(R.string.scrcpy_card_hint_saved, "$savedHost:$savedPort")
        } else {
            getString(R.string.scrcpy_card_hint_empty)
        }
    }

    private fun showScrcpyConnectDialog() {
        activeDialog?.dismiss()
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedHost = prefs.getString(KEY_SCRCPY_HOST, "").orEmpty()
        val savedPort = prefs.getInt(KEY_SCRCPY_PORT, DEFAULT_SCRCPY_PORT)

        val dialogContext = ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        val padH = (24 * resources.displayMetrics.density).toInt()
        val padV = (12 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(dialogContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, 0)
        }

        val hostInput = EditText(dialogContext).apply {
            hint = getString(R.string.scrcpy_dialog_host_hint)
            setText(savedHost)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_NEXT or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            isSingleLine = true
            setSelection(text.length)
        }

        val portInput = EditText(dialogContext).apply {
            hint = getString(R.string.scrcpy_dialog_port_hint)
            setText(savedPort.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            isSingleLine = true
        }

        val noteView = TextView(dialogContext).apply {
            text = getString(R.string.scrcpy_dialog_note)
            setTextColor(Color.LTGRAY)
            textSize = 13f
            setPadding(0, padV, 0, 0)
        }

        container.addView(hostInput)
        container.addView(portInput)
        container.addView(noteView)

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(R.string.scrcpy_dialog_title)
            .setView(container)
            .setPositiveButton(R.string.scrcpy_dialog_start, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener {
                activeDialog = null
                ensureStandbyFocus(preferScrcpy = true)
            }
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val host = hostInput.text.toString().trim()
                val portText = portInput.text.toString().trim()
                val port = if (portText.isEmpty()) DEFAULT_SCRCPY_PORT else portText.toIntOrNull()

                if (host.isEmpty()) {
                    Toast.makeText(this, R.string.scrcpy_error_invalid_host, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (port == null || port !in 1..65535) {
                    Toast.makeText(this, R.string.scrcpy_error_invalid_port, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                prefs.edit()
                    .putString(KEY_SCRCPY_HOST, host)
                    .putInt(KEY_SCRCPY_PORT, port)
                    .apply()
                updateScrcpyCardHint()
                dialog.dismiss()

                val config = ScrcpyConfig(host = host, port = port)
                ScrcpyLauncher.launch(this, config) {
                    player.releaseForExternalMirror()
                }
            }
        }

        activeDialog = dialog
        dialog.show()
    }

    private fun decoderDisplayLabel(mode: String): String {
        return when (mode) {
            TvMpvPlayer.MODE_EXO -> getString(R.string.decoder_exo)
            TvMpvPlayer.MODE_EMBED -> getString(R.string.decoder_embed)
            TvMpvPlayer.MODE_COPY -> getString(R.string.decoder_copy)
            TvMpvPlayer.MODE_SW -> getString(R.string.decoder_sw)
            TvMpvPlayer.MODE_VULKAN -> getString(R.string.decoder_vulkan)
            else -> getString(R.string.decoder_auto)
        }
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
        activeDialog?.dismiss()
        hideControlsHandler.removeCallbacks(hideControlsRunnable)
        nsdAdvertiser.unregister()
        controlServer.stop()
        player.destroy()
        uiScope.cancel()
        super.onDestroy()
    }
}
