package com.example.csicollector

import android.Manifest
import android.app.Application
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Runtime UI checks only: no activity Start, camera permission or collector connection. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class UiSmokeTest {
    @get:Rule
    val previewFiles = TemporaryFolder()

    @Test
    @Config(qualifiers = "w393dp-h786dp-port-notnight-mdpi")
    fun portraitMaterialUiCreatesWithVisibleCaptureControls() {
        withCreatedActivity { activity ->
            invoke(activity, "refreshStatus")
            val root = layout(activity, 393, 786)
            assertFits(root, field<Button>(activity, "collectionTab"), "Collection navigation")
            assertFits(root, field<Button>(activity, "sdTab"), "SD navigation")
            assertFits(root, field<Button>(activity, "recordButton"), "Session control")
            assertFits(root, field<View>(activity, "videoBox"), "Camera preview")
            assertFalse("A disconnected collector must not enable Start", field<Button>(activity, "recordButton").isEnabled)
            assertNull("UI creation must not start the camera", field<Any?>(activity, "capture"))
            assertNull("UI creation must not start the UDP worker", clockWorker(activity))
            checkPalette(activity)
            render(root, "portrait")
        }
    }

    @Test
    @Config(qualifiers = "w393dp-h786dp-port-notnight-mdpi")
    fun shortLandscapeKeepsCaptureAndSessionStateWhileControlsFit() {
        withCreatedActivity { activity ->
            // A real, unstarted use case verifies that a layout change reuses the camera
            // object. Recording and sensor continuity still require a device test.
            val capture = VideoCapture.withOutput(Recorder.Builder().build())
            setField(activity, "capture", capture)
            val client = field<ClockClient>(activity, "client")
            val estimate = ClockEstimate(42L, 0L, 1000L, ClockLabel.nowUs(), "192.168.4.1")
            client.estimate.set(estimate)
            client.stats.set(status(ClockProtocol.ACTIVE))
            setField(activity, "activeName", "rotation_check")
            setField(activity, "sessionBootId", 42L)
            val recordingEstimate = field<Any>(activity, "recordingEstimate")
            val preview = field<View>(activity, "preview")
            val card = field<SdCardScreen>(activity, "sdCard")

            RuntimeEnvironment.setQualifiers("w786dp-h360dp-land-notnight-mdpi")
            val configuration = Configuration(activity.resources.configuration).apply {
                orientation = Configuration.ORIENTATION_LANDSCAPE
                screenWidthDp = 786
                screenHeightDp = 360
            }
            @Suppress("DEPRECATION")
            activity.resources.updateConfiguration(configuration, activity.resources.displayMetrics)
            activity.onConfigurationChanged(configuration)
            invoke(activity, "refreshStatus")

            assertSame("Rotation must reuse the video use case", capture, field<Any>(activity, "capture"))
            assertSame("Rotation must reuse the preview", preview, field<View>(activity, "preview"))
            assertSame("Rotation must retain the held recording clock", recordingEstimate, field<Any>(activity, "recordingEstimate"))
            assertSame("Rotation must retain the file screen and its lease owner", card, field<SdCardScreen>(activity, "sdCard"))
            assertEquals("rotation_check", field<String>(activity, "activeName"))
            assertEquals(View.GONE, field<View>(activity, "sessionField").visibility)
            assertNull("Configuration changes must not start network polling", clockWorker(activity))

            val root = layout(activity, 786, 360)
            assertFits(root, field<Button>(activity, "recordButton"), "Landscape session control")
            assertFits(root, field<View>(activity, "videoBox"), "Landscape camera preview")
            assertTrue("The preview needs useful height in short landscape", field<View>(activity, "videoBox").height >= 100)
            // Render the idle state rather than invented receiver data or an active camera.
            client.stats.set(null)
            client.estimate.set(null)
            setField(activity, "activeName", null)
            invoke(activity, "refreshStatus")
            layout(activity, 786, 360)
            render(root, "landscape")
        }
    }

    @Test
    @Config(qualifiers = "w393dp-h786dp-port-notnight-mdpi")
    fun liveCollectingAndTransitionStatesCannotOpenSdScreen() {
        withCreatedActivity { activity ->
            val client = field<ClockClient>(activity, "client")
            for (state in listOf(ClockProtocol.STARTING, ClockProtocol.ACTIVE, ClockProtocol.STOPPING)) {
                client.stats.set(status(state))
                invoke(activity, "refreshStatus")
                assertFalse("SD navigation must be disabled in state $state", field<Button>(activity, "sdTab").isEnabled)
                // Also exercise the route itself, so a stale enabled button cannot bypass it.
                invoke(activity, "showSdCard")
                assertFalse("The SD route must reject state $state", field<Boolean>(activity, "showingSd"))
                assertEquals(View.VISIBLE, field<View>(activity, "body").visibility)
                assertEquals(View.GONE, field<SdCardScreen>(activity, "sdCard").view.visibility)
                assertFalse("A blocked route must not enqueue an HTTP operation", field<SdCardScreen>(activity, "sdCard").busy)
            }
            client.stats.set(status(ClockProtocol.IDLE).copy(sampledAtPhoneUs = ClockLabel.nowUs() - 3_000_001L))
            invoke(activity, "showSdCard")
            assertFalse("Stale idle status must not open SD access", field<Boolean>(activity, "showingSd"))
            assertNull(clockWorker(activity))
        }
    }

    @Test
    @Config(qualifiers = "w393dp-h786dp-port-night-mdpi")
    fun darkMaterialUiKeepsReadableColorsAndDistinctDisabledControls() {
        withCreatedActivity { activity ->
            invoke(activity, "refreshStatus")
            val root = layout(activity, 393, 786)
            checkPalette(activity)
            assertFits(root, field<Button>(activity, "recordButton"), "Dark session control")
            render(root, "dark")
        }
    }

    @Test
    @Config(qualifiers = "w393dp-h786dp-port-notnight-mdpi")
    fun uncertainLeaseReleaseWaitsForNewCollectorStatusBeforeStart() {
        withCreatedActivity { activity ->
            val client = field<ClockClient>(activity, "client")
            val now = ClockLabel.nowUs()
            client.estimate.set(ClockEstimate(42L, 0L, 1000L, now, "192.168.4.1"))
            client.stats.set(status(ClockProtocol.IDLE))
            setField(activity, "cameraReady", true)
            setField(activity, "filesReleaseUncertain", true)
            setField(activity, "filesReleaseCheckUs", now)
            invoke(activity, "refreshStatus")
            assertFalse("A cached idle reply cannot confirm a later lease release", field<Button>(activity, "recordButton").isEnabled)
            invoke(activity, "startSession")
            assertNull("A stale click must not create a recording session", field<Any?>(activity, "activeName"))
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(1))
            client.stats.set(status(ClockProtocol.IDLE))
            invoke(activity, "refreshStatus")
            assertFalse(field<Boolean>(activity, "filesReleaseUncertain"))
            assertTrue("New idle status confirms SD access is released", field<Button>(activity, "recordButton").isEnabled)
        }
    }

    @Test
    @Config(qualifiers = "w786dp-h360dp-land-notnight-mdpi")
    fun shortLandscapeSdEmptyStateRetainsUsableBrowserSpace() {
        withCreatedActivity { activity ->
            // Measure the already-created offline screen without acquiring an SD lease.
            val card = field<SdCardScreen>(activity, "sdCard")
            field<View>(activity, "body").visibility = View.GONE
            card.view.visibility = View.VISIBLE
            card.updateLayout()
            val root = layout(activity, 786, 360)
            assertFits(root, field<Button>(card, "up"), "Parent folder control")
            assertFits(root, field<Button>(card, "create"), "New folder control")
            assertFits(root, field<Button>(card, "more"), "Card actions")
            assertTrue("Browser content must retain space in short landscape", field<View>(card, "emptyScroll").height >= 64)
            assertFalse("Measuring an offline screen must not start a file operation", card.busy)
            assertNull(clockWorker(activity))
            render(root, "sd-landscape")
        }
    }

    private fun checkPalette(activity: MainActivity) {
        val style = NativeUi(activity)
        val primary = style.button("Start session", primary = true)
        val enabledBackground = primary.backgroundTintList!!.getColorForState(primary.drawableState, 0)
        val enabledText = primary.currentTextColor
        assertTrue("Primary text must meet AA contrast", contrast(enabledText, enabledBackground) >= 4.5)
        primary.isEnabled = false
        val disabledBackground = primary.backgroundTintList!!.getColorForState(primary.drawableState, 0)
        assertNotEquals("Disabled primary controls need a distinct fill", enabledBackground, disabledBackground)
        assertNotEquals("Disabled primary controls need distinct text", enabledText, primary.currentTextColor)
        assertTrue("Body text must meet AA contrast", contrast(style.ink, style.background) >= 4.5)
        assertTrue("Helper text must meet AA contrast", contrast(style.muted, style.surface) >= 4.5)
        val field = style.field("Folder name")
        assertTrue("Input text must meet AA contrast", contrast(field.edit.currentTextColor, field.view.boxBackgroundColor) >= 4.5)
        val outline = style.button("New folder")
        val outlineBackground = outline.backgroundTintList!!.getColorForState(outline.drawableState, 0)
        assertTrue("Outlined button text must meet AA contrast", contrast(outline.currentTextColor, outlineBackground) >= 4.5)
    }

    private fun layout(activity: MainActivity, width: Int, height: Int): LinearLayout {
        val root = field<LinearLayout>(activity, "appRoot")
        // Reserve realistic system-bar space even though the test window is not resumed.
        root.setPadding(16, 24, 16, 24)
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)
        return root
    }

    private fun assertFits(root: ViewGroup, view: View, label: String) {
        assertEquals("$label must be visible", View.VISIBLE, view.visibility)
        assertTrue("$label must have width", view.width > 0)
        assertTrue("$label must have height", view.height > 0)
        val bounds = Rect(0, 0, view.width, view.height)
        root.offsetDescendantRectToMyCoords(view, bounds)
        assertTrue("$label must stay within the screen: $bounds", bounds.left >= 0 && bounds.top >= 0 &&
            bounds.right <= root.width && bounds.bottom <= root.height)
    }

    private fun render(root: View, name: String) {
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        try {
            previewFiles.newFile("csi-ui-$name.png").outputStream().use {
                assertTrue("Native UI preview must encode", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun contrast(first: Int, second: Int): Double {
        fun luminance(color: Int): Double {
            fun linear(channel: Int): Double {
                val value = channel / 255.0
                return if (value <= 0.04045) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
            }
            return 0.2126 * linear(Color.red(color)) + 0.7152 * linear(Color.green(color)) + 0.0722 * linear(Color.blue(color))
        }
        val a = luminance(first)
        val b = luminance(second)
        return (max(a, b) + 0.05) / (min(a, b) + 0.05)
    }

    private fun status(state: Int): ClockProtocol.CollectorStatus = ClockProtocol.CollectorStatus(
        bootId = 42L, receiverCount = 1, mockStorage = false, storageReady = true,
        filesBusy = false, fileManagerSupported = true, writerQueueDepth = 0,
        rateWindowMs = 5000L, writerQueueCapacity = 96,
        session = ClockProtocol.Session(state, ClockProtocol.OK, 1L, 1, 1L, 0L, "rotation_check"),
        receivers = listOf(ClockProtocol.ReceiverStatus(1, true, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L)),
        sampledAtPhoneUs = ClockLabel.nowUs())

    private fun withCreatedActivity(test: (MainActivity) -> Unit) {
        val application: Application = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(application).denyPermissions(
            Manifest.permission.CAMERA, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        val controller: ActivityController<MainActivity> = Robolectric.buildActivity(MainActivity::class.java).create()
        try { test(controller.get()) }
        finally { controller.destroy() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(target: Any, name: String): T =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target) as T

    private fun setField(activity: MainActivity, name: String, value: Any?) {
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
    }

    private fun invoke(activity: MainActivity, name: String) {
        MainActivity::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(activity)
    }

    private fun clockWorker(activity: MainActivity): Any? = ClockClient::class.java
        .getDeclaredField("worker").apply { isAccessible = true }.get(field<ClockClient>(activity, "client"))
}
