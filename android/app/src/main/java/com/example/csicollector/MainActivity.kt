package com.example.csicollector

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.app.Activity
import android.net.Uri
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.Surface
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraEffect
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.effects.OverlayEffect
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.util.concurrent.atomic.AtomicReference

class MainActivity : ComponentActivity() {
    private lateinit var client: ClockClient
    private lateinit var body: LinearLayout
    private lateinit var appRoot: LinearLayout
    private lateinit var appHeader: LinearLayout
    private lateinit var screenHost: FrameLayout
    private lateinit var style: NativeUi
    private lateinit var collectionTab: Button
    private lateinit var sdTab: Button
    private lateinit var navigationHint: TextView
    private lateinit var sdCard: SdCardScreen
    private var showingSd = false
    private var filesReleasing = false
    private var filesBusy = false
    private var filesReleaseUncertain = false
    private var filesReleaseCheckUs = 0L
    private var renderedStats: ClockProtocol.CollectorStatus? = null
    private var destinationCallback: ((Uri?) -> Unit)? = null
    private val chooseDestination = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = destinationCallback
        destinationCallback = null
        callback?.invoke(if (result.resultCode == Activity.RESULT_OK) result.data?.data else null)
    }
    private lateinit var videoPanel: LinearLayout
    private lateinit var videoBox: FrameLayout
    private lateinit var monitorScroll: ScrollView
    private lateinit var preview: PreviewView
    private lateinit var previewClock: TextView
    private lateinit var connection: TextView
    private lateinit var storage: TextView
    private lateinit var transmitter: TextView
    private lateinit var recordButton: Button
    private lateinit var address: EditText
    private lateinit var sessionLabel: EditText
    private lateinit var sessionField: View
    private lateinit var sessionMessage: TextView
    private lateinit var videoMessage: TextView
    private val receiverRows = arrayOfNulls<TextView>(3)
    private val ui = Handler(Looper.getMainLooper())
    private var wifiLock: WifiManager.WifiLock? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var capture: VideoCapture<Recorder>? = null
    private var effect: OverlayEffect? = null
    private var effectThread: HandlerThread? = null
    private var recording: Recording? = null
    private val recordingEstimate = AtomicReference<ClockEstimate?>()
    @Volatile private var cameraTimestampRealtime = false
    private var cameraReady = false
    private var awaitingFinalize = false
    private var foreground = false
    private var activeName: String? = null
    private var sessionBootId = 0L
    private var sessionGeneration = 0L
    private var startSent = false
    private var startConfirmed = false
    private var stopRequested = false
    private var stopSent = false
    private val refresh = object : Runnable {
        override fun run() {
            refreshStatus()
            ui.postDelayed(this, 250L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        client = ClockClient(this,
            { message -> runOnUiThread { connection.text = message } },
            { command, status -> runOnUiThread { handleControl(command, status) } })
        buildUi()
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wifi.createWifiLock(mode, "csi-collector-clock").apply {
            setReferenceCounted(false)
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (showingSd) showCollection()
                else { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
            }
        })
        ensureCameraPermission()
    }

    private fun buildUi() {
        style = NativeUi(this)
        appRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(style.background)
        }
        setContentView(appRoot)
        ViewCompat.setOnApplyWindowInsetsListener(appRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left + dp(16), bars.top + dp(10), bars.right + dp(16), maxOf(bars.bottom, keyboard.bottom) + dp(8))
            insets
        }
        androidx.core.view.WindowInsetsControllerCompat(window, appRoot).apply {
            val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
        appHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        appHeader.addView(style.text(22f, bold = true).apply { text = "CSI Collector" }, LinearLayout.LayoutParams(0, -2, 1f))
        appHeader.addView(style.text(12f, muted = true).apply { text = "Capture + storage" })
        appRoot.addView(appHeader, LinearLayout.LayoutParams(-1, dp(40)))
        val navigation = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        collectionTab = style.button("Collection", primary = true).apply { setOnClickListener { showCollection() } }
        sdTab = style.button("SD card").apply { setOnClickListener { showSdCard() } }
        navigation.addView(collectionTab, LinearLayout.LayoutParams(0, dp(46), 1f).apply { rightMargin = dp(8) })
        navigation.addView(sdTab, LinearLayout.LayoutParams(0, dp(46), 1f))
        appRoot.addView(navigation)
        navigationHint = style.text(12f, muted = true).apply {
            text = "Stop collection before managing the SD card."
            setPadding(0, dp(5), 0, dp(5))
        }
        appRoot.addView(navigationHint)
        screenHost = FrameLayout(this)
        appRoot.addView(screenHost, LinearLayout.LayoutParams(-1, 0, 1f))
        body = LinearLayout(this)
        screenHost.addView(body, FrameLayout.LayoutParams(-1, -1))

        videoPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        videoBox = FrameLayout(this).apply {
            background = style.rounded(Color.rgb(13, 25, 31), radius = 16)
            clipToOutline = true
        }
        preview = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            setBackgroundColor(Color.rgb(13, 25, 31))
        }
        videoBox.addView(preview, FrameLayout.LayoutParams(-1, -1))
        previewClock = TextView(this).apply {
            text = "COLLECTOR  waiting for clock"
            textSize = 12f
            setTextColor(Color.rgb(231, 244, 241))
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setBackgroundColor(Color.argb(205, 13, 25, 31))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            maxLines = 2
        }
        videoBox.addView(previewClock, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(8)
            topMargin = dp(8)
        })
        videoPanel.addView(videoBox)
        val field = style.field("Session label (optional)", "For example: walking")
        sessionField = field.view
        sessionLabel = field.edit.apply { filters = arrayOf(InputFilter.LengthFilter(32)) }
        videoPanel.addView(field.view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        recordButton = style.button("Start session", primary = true).apply {
            isEnabled = false
            setOnClickListener {
                when {
                    stopRequested && recording != null -> stopVideo()
                    activeName != null -> stopSession()
                    client.stats.get()?.session?.state == ClockProtocol.ACTIVE -> stopRecoveredSession()
                    else -> startSession()
                }
            }
        }
        videoPanel.addView(recordButton, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(6) })
        sessionMessage = style.text(13f).apply {
            text = "Start a session to save CSI and video with matching names."
            maxLines = 3
            setPadding(0, dp(7), 0, dp(5))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        videoPanel.addView(sessionMessage)
        videoMessage = style.text(12f, muted = true).apply { maxLines = 2 }
        videoPanel.addView(videoMessage)
        body.addView(videoPanel)

        monitorScroll = ScrollView(this).apply { isFillViewport = true; clipToPadding = false }
        val monitor = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        monitorScroll.addView(monitor)
        connection = style.text(13f, muted = true).apply {
            text = "Join CSI-Collector Wi-Fi in Android settings."
            setPadding(0, dp(6), 0, dp(8))
        }
        monitor.addView(connection)
        storage = style.text(14f, bold = true).apply {
            text = "Waiting for collector status"
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = style.rounded(radius = 12, stroke = true)
        }
        monitor.addView(storage)
        val receiverHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(14), 0, dp(7))
        }
        receiverHeader.addView(style.text(18f, bold = true).apply { text = "Receivers" })
        transmitter = style.text(12f, muted = true).apply { text = "Waiting for live traffic" }
        receiverHeader.addView(transmitter)
        monitor.addView(receiverHeader)
        for (index in receiverRows.indices) {
            val row = style.text(14f).apply {
                text = "RX${index + 1}  Waiting for collector"
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = style.rounded(radius = 12)
            }
            receiverRows[index] = row
            monitor.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
        }
        monitor.addView(style.text(12f, muted = true).apply {
            text = "Stats stay live while idle. Sync loss keeps the session running with estimated timestamps. Keep this app open while recording."
            setPadding(0, dp(6), 0, dp(10))
        })
        val networkDetails = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        monitor.addView(style.button("Connection settings").apply {
            setOnClickListener { networkDetails.visibility = if (networkDetails.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        }, LinearLayout.LayoutParams(-1, dp(46)))
        val ipField = style.field("Collector IP", "192.168.4.1")
        address = ipField.edit
        networkDetails.addView(ipField.view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        val ipActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        ipActions.addView(style.button("Connect").apply {
            setOnClickListener {
                if (activeName != null || client.hasPendingControl() || filesReleasing || client.stats.get()?.filesBusy == true) {
                    sessionMessage.text = "Stop the session and close SD card access before changing collectors."
                } else if (!client.useIp(address.text.toString().trim())) address.error = "Enter a valid IPv4 address"
            }
        }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(6) })
        ipActions.addView(style.button("Find collector").apply {
            setOnClickListener {
                if (activeName != null || client.hasPendingControl() || filesReleasing || client.stats.get()?.filesBusy == true) {
                    sessionMessage.text = "Stop the session and close SD card access before changing collectors."
                } else { address.text.clear(); client.useAutomaticDiscovery() }
            }
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        networkDetails.addView(ipActions)
        monitor.addView(networkDetails)
        body.addView(monitorScroll)

        sdCard = SdCardScreen(this, { sdEndpoint() }, { sdAvailability() },
            { name, mime, callback ->
                destinationCallback = callback
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = mime
                    putExtra(Intent.EXTRA_TITLE, name)
                }
                try { chooseDestination.launch(intent) }
                catch (_: Exception) {
                    destinationCallback = null
                    callback(null)
                }
            },
            { busy ->
                filesBusy = busy
                if (!busy && !foreground && showingSd && !filesReleasing && destinationCallback == null)
                    closeFilesForBackground()
                shutdownIfInactive()
            },
            { showCollection() })
        screenHost.addView(sdCard.view, FrameLayout.LayoutParams(-1, -1))
        sdCard.view.visibility = View.GONE
        updateLayout()
    }

    private fun sdEndpoint(): SdEndpoint? {
        val stats = freshStats() ?: return null
        val clock = client.estimate.get() ?: return null
        if (clock.bootId != stats.bootId) return null
        val network = client.currentWifiNetwork() ?: return null
        return SdEndpoint(clock.address, network, stats.bootId)
    }

    private fun sdAvailability(): String? {
        if (filesReleasing || filesReleaseUncertain) return "Waiting for SD card access to close."
        if (activeName != null || recording != null || awaitingFinalize || client.hasPendingControl())
            return "Stop the current session before opening the SD card."
        val stats = freshStats() ?: return "Reconnect to the collector to manage its SD card."
        if (!stats.fileManagerSupported || stats.session == null) return "SD card service unavailable. Update or restart the collector."
        if (stats.session.state !in listOf(ClockProtocol.IDLE, ClockProtocol.ERROR))
            return "Stop collection and wait for the CSV files to finish saving."
        if (stats.mockStorage) return "Mock storage has no SD card files. Use the SD collector firmware."
        if (!stats.storageReady) return "The SD card is not ready. Check the card and reconnect."
        if (sdEndpoint()?.address != "192.168.4.1") return "Join the collector's CSI-Collector Wi-Fi to manage its SD card."
        return null
    }

    private fun showSdCard() {
        if (showingSd || filesReleasing) return
        val reason = sdAvailability()
        if (reason != null) { navigationHint.text = reason; return }
        showingSd = true
        body.visibility = View.GONE
        sdCard.view.visibility = View.VISIBLE
        styleSelection()
        sdCard.open()
    }

    private fun showCollection() {
        if (!showingSd || filesReleasing || sdCard.busy) return
        filesReleasing = true
        navigationHint.text = "Closing SD card access…"
        sdCard.close { released ->
            if (!released) {
                filesReleaseUncertain = true
                filesReleaseCheckUs = ClockLabel.nowUs()
            }
            filesReleasing = false
            showingSd = false
            sdCard.view.visibility = View.GONE
            body.visibility = View.VISIBLE
            styleSelection()
            if (!released) sessionMessage.text = "SD card access is still reserved. Reconnect or wait up to a minute before starting a session."
            shutdownIfInactive()
        }
    }

    private fun styleSelection() {
        val states = arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf())
        collectionTab.backgroundTintList = android.content.res.ColorStateList(states,
            intArrayOf(style.surface, if (showingSd) style.surface else style.accent))
        collectionTab.setTextColor(android.content.res.ColorStateList(states,
            intArrayOf(style.muted, if (showingSd) style.accent else style.onAccent)))
        sdTab.backgroundTintList = android.content.res.ColorStateList(states,
            intArrayOf(style.surface, if (showingSd) style.accent else style.surface))
        sdTab.setTextColor(android.content.res.ColorStateList(states,
            intArrayOf(style.muted, if (showingSd) style.onAccent else style.accent)))
    }

    private fun updateLayout() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val compact = resources.configuration.screenHeightDp < 440
        appHeader.visibility = if (compact) View.GONE else View.VISIBLE
        navigationHint.maxLines = if (compact) 1 else 2
        navigationHint.ellipsize = android.text.TextUtils.TruncateAt.END
        body.orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        videoPanel.layoutParams = if (landscape) LinearLayout.LayoutParams(0, -1, 1f).apply {
            rightMargin = dp(16)
        } else LinearLayout.LayoutParams(-1, -2)
        videoBox.layoutParams = if (landscape) LinearLayout.LayoutParams(-1, 0, 1f)
            else LinearLayout.LayoutParams(-1, dp((resources.configuration.screenHeightDp / 4).coerceIn(100, 220)))
        monitorScroll.layoutParams = if (landscape) LinearLayout.LayoutParams(0, -1, 1f)
            else LinearLayout.LayoutParams(-1, 0, 1f)
        if (recording == null && !awaitingFinalize) updateCaptureRotation()
        sdCard.updateLayout()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateLayout()
    }

    private fun updateCaptureRotation() {
        capture?.targetRotation = preview.display?.rotation ?: Surface.ROTATION_0
    }

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT < 29) arrayOf(Manifest.permission.CAMERA, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        else arrayOf(Manifest.permission.CAMERA)

    private fun ensureCameraPermission() {
        val missing = requiredPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startCamera() else requestPermissions(missing.toTypedArray(), 71)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 71) {
            if (requiredPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) startCamera()
            else sessionMessage.text = "Camera and video storage permission are required to record."
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                val previewUseCase = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
                val recorder = Recorder.Builder().setQualitySelector(QualitySelector.fromOrderedList(
                    listOf(Quality.HD, Quality.SD, Quality.LOWEST))).build()
                val videoUseCase = VideoCapture.withOutput(recorder)
                capture = videoUseCase
                updateCaptureRotation()
                effectThread = HandlerThread("video-clock-overlay").apply { start() }
                val overlay = VideoClockOverlay(client.estimate, { cameraTimestampRealtime }, recordingEstimate,
                    { client.stats.get()?.bootId })
                effect = OverlayEffect(CameraEffect.VIDEO_CAPTURE, 0, Handler(effectThread!!.looper), { error ->
                    runOnUiThread { sessionMessage.text = "Video overlay error: ${error.message}" }
                }).also { it.setOnDrawListener { frame -> overlay.draw(frame) } }
                val group = UseCaseGroup.Builder().addUseCase(previewUseCase).addUseCase(videoUseCase)
                    .addEffect(effect!!).build()
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, group)
                cameraTimestampRealtime = hasRealtimeBackCameraTimestamps()
                cameraReady = true
            } catch (error: Exception) {
                cameraReady = false
                sessionMessage.text = "Camera could not start: ${error.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun hasRealtimeBackCameraTimestamps(): Boolean = try {
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val backs = manager.cameraIdList.filter { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }
        backs.size == 1 && manager.getCameraCharacteristics(backs.single())
            .get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
    } catch (_: Exception) { false }

    private fun startSession() {
        if (showingSd || filesReleasing || filesBusy || filesReleaseUncertain || freshStats()?.filesBusy == true) {
            sessionMessage.text = "Close SD card access before starting a session."
            return
        }
        val clock = client.estimate.get()
        val stats = freshStats()
        if (!cameraReady || !ClockLabel.fresh(clock) || clock == null || stats == null ||
            stats.bootId != clock.bootId || awaitingFinalize || client.hasPendingControl()) {
            sessionMessage.text = "Wait for camera, collector clock and live status."
            return
        }
        if (stats.session == null) {
            sessionMessage.text = "Update the collector firmware to enable sessions."
            return
        }
        if (!stats.storageReady || stats.session.state !in listOf(ClockProtocol.IDLE, ClockProtocol.ERROR)) return
        val name = SessionNames.create(sessionLabel.text.toString())
        if (name == null) {
            sessionLabel.error = "Use letters, numbers, spaces, _ or - (up to 32 characters)"
            return
        }
        val video = capture ?: return
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Video.Media.RELATIVE_PATH,
                Environment.DIRECTORY_MOVIES + "/CSI Collector")
        }
        val options = MediaStoreOutputOptions.Builder(contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI).setContentValues(values).build()
        currentFocus?.let { focused ->
            (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(focused.windowToken, 0)
            focused.clearFocus()
        }
        activeName = name
        sessionBootId = clock.bootId
        sessionGeneration = 0
        startSent = false
        startConfirmed = false
        stopRequested = false
        stopSent = false
        recordingEstimate.set(clock)
        updateCaptureRotation()
        videoMessage.text = ""
        sessionMessage.text = "Starting video: $name"
        try {
            recording = video.output.prepareRecording(this, options)
                .start(ContextCompat.getMainExecutor(this)) { event ->
                    when (event) {
                        is VideoRecordEvent.Start -> {
                            if (!stopRequested) {
                                // Video is running before CSI files open, covering the start boundary.
                                startSent = client.control(ClockProtocol.START, sessionBootId, 0, name)
                                if (!startSent) {
                                    sessionMessage.text = "Another session command is pending."
                                    stopRequested = true
                                    stopVideo()
                                } else sessionMessage.text = "Video running; waiting for collector to start $name"
                            }
                        }
                        is VideoRecordEvent.Finalize -> {
                            recording = null
                            awaitingFinalize = false
                            recordingEstimate.set(null)
                            videoMessage.text = if (event.hasError()) "Video error: ${event.cause?.message ?: event.error}"
                                else "Video saved: $name.mp4"
                            if (!startSent && !stopRequested) sessionMessage.text = "Session ended."

                            if (startSent && !stopRequested) {
                                stopRequested = true
                                sessionMessage.append("\nStopping CSI because video ended.")
                                requestCollectorStop()
                            }
                            finishSessionIfReady()
                            updateCaptureRotation()
                        }
                    }
                }
        } catch (error: Exception) {
            activeName = null
            recordingEstimate.set(null)
            sessionMessage.text = "Recording could not start: ${error.message}"
        }
    }

    private fun stopSession() {
        stopRequested = true
        if (startSent) {
            sessionMessage.text = "Stop queued; video continues until the collector confirms."
            requestCollectorStop()
        } else stopVideo()
    }

    private fun stopRecoveredSession() {
        val stats = freshStats() ?: return
        val session = stats.session ?: return
        if (session.state != ClockProtocol.ACTIVE) return
        activeName = session.name
        sessionBootId = stats.bootId
        sessionGeneration = session.generation
        startSent = true
        startConfirmed = true
        stopRequested = true
        stopSent = false
        sessionMessage.text = "Stopping collector session ${session.name} (no video in this app)."
        requestCollectorStop()
    }

    private fun requestCollectorStop() {
        if (!startConfirmed || stopSent) return
        val name = activeName ?: return
        stopSent = client.control(ClockProtocol.STOP, sessionBootId, sessionGeneration, name)
    }

    private fun handleControl(command: ClockProtocol.Control, status: ClockProtocol.CollectorStatus) {
        if (command.name != activeName || command.bootId != sessionBootId) return
        val session = status.session ?: return
        if (command.type == ClockProtocol.START) {
            if (session.result == ClockProtocol.OK && session.state == ClockProtocol.ACTIVE &&
                session.name == command.name && status.bootId == sessionBootId) {
                sessionGeneration = session.generation
                startConfirmed = true
                sessionMessage.text = "Collecting + recording: ${command.name}"
                if (stopRequested) requestCollectorStop()
            } else {
                startSent = false
                stopRequested = true
                val result = if (session.result == ClockProtocol.OK) 7 else session.result
                sessionMessage.text = "Collection could not start: ${controlError(result)}"
                stopVideo()
                finishSessionIfReady()
            }
        } else {
            startSent = false
            startConfirmed = false
            stopSent = false
            sessionMessage.text = if (session.result == ClockProtocol.OK) "Collection stopped: ${command.name}"
                else "Collector stop: ${controlError(session.result)}"
            stopVideo()
            finishSessionIfReady()
        }
        shutdownIfInactive()
    }

    private fun controlError(result: Int): String = when (result) {
        2 -> "collector is busy"
        3 -> "invalid session name"
        4 -> "SD storage is unavailable"
        5 -> "CSV name already exists; start a new session"
        6 -> "SD write or flush failed; check the card"
        7 -> "collector session changed; check live status"
        8 -> "collector restarted; the previous CSI session ended"
        else -> "response $result"
    }

    private fun stopVideo() {
        val current = recording ?: return
        if (awaitingFinalize) return
        awaitingFinalize = true
        try { current.stop() }
        catch (error: Exception) {
            recording = null
            awaitingFinalize = false
            recordingEstimate.set(null)
            videoMessage.text = "Video could not stop cleanly: ${error.message}"
            finishSessionIfReady()
        }
    }

    private fun finishSessionIfReady() {
        if (recording == null && !awaitingFinalize && !startSent && !client.hasPendingControl()) {
            activeName = null
            startConfirmed = false
            stopRequested = false
            stopSent = false
            shutdownIfInactive()
        }
    }

    private fun freshStats(): ClockProtocol.CollectorStatus? = client.stats.get()?.takeIf {
        ClockLabel.nowUs() - it.sampledAtPhoneUs in 0 until 3_000_000L
    }

    private fun refreshStatus() {
        val now = ClockLabel.nowUs()
        val clock = client.estimate.get()
        val validClock = ClockLabel.fresh(clock, now)
        val held = recordingEstimate.get()
        val restarted = activeName != null &&
            (client.stats.get()?.bootId?.let { it != sessionBootId } == true || clock?.bootId?.let { it != sessionBootId } == true)
        if (validClock && clock != null && held?.bootId == clock.bootId) recordingEstimate.set(clock)
        previewClock.text = when {
            restarted -> "COLLECTOR RESTARTED • video continues"
            validClock && clock != null -> "COLLECTOR  ${ClockLabel.at(clock, now)}"
            held != null -> "ESTIMATE ~ ${ClockLabel.at(held, now)}"
            else -> "COLLECTOR  waiting for clock"
        }
        val stats = freshStats()
        if (filesReleaseUncertain && stats != null && stats.sampledAtPhoneUs > filesReleaseCheckUs && !stats.filesBusy)
            filesReleaseUncertain = false
        if (stats !== renderedStats) {
        renderedStats = stats
        if (stats != null) {
            val mode = if (stats.mockStorage) "MOCK (discarded)" else if (stats.storageReady) "SD ready" else "SD unavailable"
            val state = when (stats.session?.state) {
                ClockProtocol.IDLE -> "idle"
                ClockProtocol.STARTING -> "starting"
                ClockProtocol.ACTIVE -> "collecting ${stats.session.name}"
                ClockProtocol.STOPPING -> "flushing"
                ClockProtocol.ERROR -> "session error"
                else -> "update firmware for sessions"
            }
            storage.text = "$mode • $state\nWriter queue ${stats.writerQueueDepth}/${stats.writerQueueCapacity}"
            val receivingCount = stats.receivers.count { it.dataRateTenths > 0L }
            transmitter.text = if (receivingCount > 0) "TX traffic seen by $receivingCount/${stats.receiverCount} receivers"
                else "No TX traffic seen in the last ${stats.rateWindowMs / 1000}s"
            for (i in receiverRows.indices) receiverRows[i]?.text = if (i < stats.receiverCount) {
                val rx = stats.receivers[i]
                val stateLabel = if (rx.linkValid) "connected" else "offline"
                "RX${rx.id}  $stateLabel • ${rx.dataRateTenths / 10}.${rx.dataRateTenths % 10}/s " +
                    "• polls ${rx.pollRateTenths / 10}.${rx.pollRateTenths % 10}/s\n" +
                    "Session rows ${rx.recordsWritten} • synced ${rx.recordsSynced} • write errors ${rx.writeErrors}\n" +
                    "RX drops ${rx.receiverDrops} • queue drops ${rx.collectorDrops} • invalid ${rx.invalidFrames}"
            } else "RX${i + 1}  not configured"
        } else {
            storage.text = "Collector status unavailable • reconnecting"
            transmitter.text = "TX traffic: waiting for live status"
            for (i in receiverRows.indices) receiverRows[i]?.text = "RX${i + 1}  waiting for live status"
        }
        }
        if (restarted && !stopRequested) sessionMessage.text = "Collector restarted; CSI session ended. Video continues. Tap Stop to save it."
        else if (startConfirmed && !stopRequested && stats?.session?.state in listOf(ClockProtocol.IDLE, ClockProtocol.ERROR))
            sessionMessage.text = "CSI collection ended on the collector. Video continues. Tap Stop to save it."
        if (stopRequested && startConfirmed && !stopSent) requestCollectorStop()
        sessionLabel.isEnabled = activeName == null && !awaitingFinalize
        val compact = resources.configuration.screenHeightDp < 440
        sessionField.visibility = if (compact && activeName != null) View.GONE else View.VISIBLE
        sessionMessage.maxLines = if (compact) 2 else 3
        videoMessage.maxLines = if (compact) 1 else 2
        videoMessage.visibility = if (videoMessage.text.isNullOrEmpty()) View.GONE else View.VISIBLE
        recordButton.text = when {
            awaitingFinalize -> "Saving video…"
            stopRequested && recording != null -> "Save video now"
            stopRequested -> "Stop pending…"
            activeName != null -> "Stop session"
            stats?.session?.state == ClockProtocol.ACTIVE -> "Stop collection"
            else -> "Start session"
        }
        sdTab.isEnabled = showingSd || (!filesReleasing && sdAvailability() == null)
        collectionTab.isEnabled = !filesReleasing && (!showingSd || !sdCard.busy)
        navigationHint.text = when {
            filesReleasing -> "Closing SD card access…"
            showingSd && sdCard.busy -> "Finish or cancel the current file action to return to collection."
            showingSd -> "SD card access is reserved until you return to collection."
            activeName != null || stats?.session?.state in listOf(ClockProtocol.STARTING, ClockProtocol.ACTIVE, ClockProtocol.STOPPING) -> "Stop collection before managing the SD card."
            stats?.filesBusy == true || filesReleaseUncertain -> "Waiting for SD card access to close."
            else -> sdAvailability() ?: "SD card ready to browse."
        }
        if (showingSd) sdCard.refreshAvailability()
        recordButton.isEnabled = when {
            showingSd || filesReleasing || filesBusy || filesReleaseUncertain || stats?.filesBusy == true -> false
            awaitingFinalize -> false
            activeName != null -> !stopRequested || recording != null
            client.hasPendingControl() -> false
            stats?.session?.state == ClockProtocol.ACTIVE -> true
            else -> cameraReady && validClock && stats?.storageReady == true && stats.bootId == clock?.bootId &&
                stats.session?.state in listOf(ClockProtocol.IDLE, ClockProtocol.ERROR)
        }
    }

    override fun onStart() {
        super.onStart()
        foreground = true
        if (wifiLock?.isHeld != true) wifiLock?.acquire()
        client.start()
        ui.post(refresh)
        if (showingSd && !sdCard.busy && !sdCard.awaitingDestination) sdCard.open()
    }

    override fun onStop() {
        foreground = false
        ui.removeCallbacks(refresh)
        if (activeName != null) {
            stopSession()
            stopVideo()
        }
        if (showingSd && !sdCard.busy && !sdCard.awaitingDestination) closeFilesForBackground()
        shutdownIfInactive()
        super.onStop()
    }

    private fun shutdownIfInactive() {
        if (!foreground && activeName == null && !client.hasPendingControl() && !filesBusy && !filesReleasing && destinationCallback == null) {
            client.stop()
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
    }

    private fun closeFilesForBackground() {
        if (filesReleasing) return
        filesReleasing = true
        sdCard.close { released ->
            if (!released) {
                filesReleaseUncertain = true
                filesReleaseCheckUs = ClockLabel.nowUs()
            }
            filesReleasing = false
            if (foreground && showingSd) sdCard.open()
            shutdownIfInactive()
        }
    }

    override fun onDestroy() {
        destinationCallback = null
        sdCard.destroy()
        cameraProvider?.unbindAll()
        effect?.close()
        effectThread?.quitSafely()
        super.onDestroy()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
}
