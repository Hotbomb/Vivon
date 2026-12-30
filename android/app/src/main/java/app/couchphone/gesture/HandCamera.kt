package app.couchphone.gesture

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Paint
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.OrientationEventListener
import app.couchphone.Store
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** What the camera check screen shows: the picture with the hand drawn on it, and a line of numbers. */
class Preview(val picture: Bitmap, val hand: Boolean, val handShare: Float, val fps: Int)

/**
 * The camera, with no preview on screen: frames go straight to the hand model and then to the
 * gesture engine, all on one background thread. Works while another app is in front.
 *
 * To stay cool it runs slowly (about 10 looks a second at 15 frames a second) until a hand is
 * followed or the remote is awake.
 */
class HandCamera(private val ctx: Context, private val engine: GestureEngine) {
    private val thread = HandlerThread("couchphone.camera").apply { start() }
    private val h = Handler(thread.looper)
    private val cm = ctx.getSystemService(CameraManager::class.java)

    @Volatile var state = "off"; private set
    @Volatile var fps = 0; private set
    @Volatile var size: Size? = null; private set
    /** Camera check is open: run fast and hand out pictures. */
    @Volatile var onPreview: ((Preview) -> Unit)? = null

    private var running = false
    private var opening = false
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var tracker: HandTracker? = null
    private var search: Search? = null
    private val owner = Owner()
    private var searchW = 0; private var searchH = 0
    private val yuv = Yuv()
    private var cutOut = IntArray(0)
    private var front = true
    private var sensorRot = 0
    private var fastRange: Range<Int>? = null
    private var slowRange: Range<Int>? = null
    private var autoFocus = false
    private var fast = false
    private var lastLook = 0L
    private var lastPreview = 0L
    private var frames = 0; private var fpsSince = 0L

    /** How the phone is turned, from gravity: 0 upright, 90, 180 or 270. Kept while it lies flat. */
    @Volatile private var deviceRot = Store.int("gest_device_rot", 0)
    private val turn = object : OrientationEventListener(ctx) {
        override fun onOrientationChanged(o: Int) {
            if (o < 0) return
            // Only when clearly nearer another side, so a phone leaning at 45 degrees does not flip back and forth.
            val d = abs(((o - deviceRot + 540) % 360) - 180)
            if (d > 60) { deviceRot = ((o + 45) / 90 * 90) % 360; Store.putInt("gest_device_rot", deviceRot) }
        }
    }

    fun start() = h.post { runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }; if (!running) { running = true; runCatching { turn.enable() }; open() } }
    fun stop() = h.post { running = false; runCatching { turn.disable() }; close(); state = "off" }
    /** After a setting changed (which camera): open again. */
    fun restart() = h.post { if (running) { close(); open() } }
    /** The hand model's setting changed (graphics chip or processor): load it again. */
    fun reload() = h.post { runCatching { tracker?.close() }; tracker = null; if (running) { close(); open() } }
    /** How the hand model is doing, for the status line. */
    val model: String get() = tracker?.let { "${it.using}, ${"%.0f".format(java.util.Locale.US, it.ms)} ms a look, ${it.followed}% only following" } ?: "not loaded"

    // ---------------------------------------------------------------- opening

    @SuppressLint("MissingPermission")
    private fun open() {
        if (!running || device != null || opening) return
        if (ctx.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            state = "The camera is not allowed yet. Open Camera check on the phone and allow it."
            again(3000); return
        }
        try {
            if (tracker == null) tracker = HandTracker(ctx)
            val wantFront = !Store.bool("gest_back_camera", true)
            val want = if (wantFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want }
                ?: cm.cameraIdList.firstOrNull() ?: throw IllegalStateException("this phone has no camera")
            val ch = cm.getCameraCharacteristics(id)
            front = ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            sensorRot = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            val sizes = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.YUV_420_888)
                ?: throw IllegalStateException("the camera gives no pictures")
            val pick = pickSize(sizes)
            size = pick
            val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
            // Awake: 30 a second, and never slower, so a moving hand is dark rather than smeared.
            fastRange = ranges.filter { it.upper <= 30 }.maxWithOrNull(compareBy({ it.upper }, { it.lower }))
            // Asleep: 15 a second, as steady as the camera offers.
            slowRange = ranges.filter { it.upper in 10..15 }.maxWithOrNull(compareBy({ it.upper }, { it.lower })) ?: fastRange
            autoFocus = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true
            val r = ImageReader.newInstance(pick.width, pick.height, ImageFormat.YUV_420_888, 2)
            r.setOnImageAvailableListener({ onImage(it) }, h)
            reader = r
            opening = true
            state = "starting"
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    opening = false; device = d
                    if (!running) { close(); return }
                    startSession(d)
                }
                override fun onDisconnected(d: CameraDevice) { opening = false; runCatching { d.close() }; fail("Another app is using the camera. Trying again.") }
                override fun onError(d: CameraDevice, e: Int) {
                    opening = false
                    runCatching { d.close() }
                    fail(when (e) {
                        ERROR_CAMERA_IN_USE, ERROR_MAX_CAMERAS_IN_USE -> "Another app is using the camera. Trying again."
                        ERROR_CAMERA_DISABLED -> "Android is not letting this app use the camera in the background. Open Couch Phone on the phone once."
                        else -> "Camera error $e. Trying again."
                    })
                }
            }, h)
        } catch (e: Throwable) {
            opening = false
            Log.w(TAG, "open", e)
            fail("Camera did not start: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** The largest picture up to 1920 x 1440: enough to see a hand from the couch, not more work than needed. */
    private fun pickSize(sizes: Array<Size>): Size =
        sizes.filter { it.width <= 1920 && it.height <= 1440 }.maxByOrNull { it.width.toLong() * it.height }
            ?: sizes.minByOrNull { it.width.toLong() * it.height } ?: Size(1280, 720)

    @Suppress("DEPRECATION")
    private fun startSession(d: CameraDevice) {
        val r = reader ?: return
        try {
            d.createCaptureSession(listOf(r.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (device !== d) { runCatching { s.close() }; return }
                    session = s; fast = wantFast(); request()
                    state = "on"
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { fail("The camera did not start. Trying again.") }
            }, h)
        } catch (e: Throwable) { fail("Camera did not start: ${e.message}") }
    }

    private fun request() {
        val d = device ?: return; val s = session ?: return; val r = reader ?: return
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(r.surface)
            (if (fast) fastRange else slowRange)?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            if (autoFocus) b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            s.setRepeatingRequest(b.build(), null, h)
        } catch (e: Throwable) { fail("Camera stopped: ${e.message}") }
    }

    private fun fail(why: String) {
        Log.w(TAG, why)
        close()
        state = why
        again(5000)
    }

    private fun again(ms: Long) { if (running) h.postDelayed({ open() }, ms) }

    private fun close() {
        runCatching { session?.close() }; session = null
        runCatching { device?.close() }; device = null
        runCatching { reader?.close() }; reader = null
        search = null; fps = 0
    }

    // ---------------------------------------------------------------- every frame

    private fun wantFast() = engine.mode == Mode.AWAKE || onPreview != null

    private fun onImage(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (e: Throwable) { null } ?: return
        try {
            val now = SystemClock.uptimeMillis()
            if (wantFast() != fast) { fast = !fast; request() }
            // Asleep and no hand in sight: ten looks a second is plenty.
            if (!fast && search?.isTracking != true && now - lastLook < 90) return
            lastLook = now
            copy(img)
        } finally { img.close() }
        try { look(SystemClock.uptimeMillis()) } catch (e: Throwable) { Log.w(TAG, "frame", e); state = "Hand tracking stopped: ${e.message}" }
    }

    private fun copy(img: Image) {
        val p = img.planes
        yuv.w = img.width; yuv.h = img.height
        yuv.yRow = p[0].rowStride; yuv.uvRow = p[1].rowStride; yuv.uvPix = p[1].pixelStride
        yuv.y = fill(p[0].buffer, yuv.y); yuv.u = fill(p[1].buffer, yuv.u); yuv.v = fill(p[2].buffer, yuv.v)
    }

    private fun fill(b: ByteBuffer, into: ByteArray): ByteArray {
        val n = b.remaining()
        val a = if (into.size == n) into else ByteArray(n)
        b.get(a, 0, n)
        return a
    }

    /** Degrees to turn the sensor's picture clockwise so it is upright (Android's own rule for a camera). */
    private fun rotation(): Int {
        val base = if (front) (sensorRot - deviceRot + 360) % 360 else (sensorRot + deviceRot) % 360
        return (base + Store.int("gest_rot", 0)) % 360
    }

    private fun look(now: Long) {
        val t = tracker ?: return
        val rot = rotation()
        val uw = Frames.uprightW(yuv, rot); val uh = Frames.uprightH(yuv, rot)
        var s = search
        if (s == null || uw != searchW || uh != searchH) { s = Search(uw, uh); search = s; searchW = uw; searchH = uh }
        val roi = s.next()
        val scale = min(1f, MAX_SIDE / max(roi.w, roi.h))
        val ow = max(32, (roi.w * scale).toInt()); val oh = max(32, (roi.h * scale).toInt())
        if (cutOut.size < ow * oh) cutOut = IntArray(ow * oh)
        Frames.cut(yuv, rot, roi.left, roi.top, roi.w, roi.h, cutOut, ow, oh)
        // Someone else's hand while the remote is in use is as good as no hand.
        val hand = t.find(cutOut, ow, oh, roi)?.takeIf { owner.accepts(it, engine.mode == Mode.AWAKE, now) }
        if (hand != null) s.found(hand, roi) else s.missed()
        engine.frame(now, hand)
        if (state != "on") state = "on"

        frames++
        if (now - fpsSince >= 1000) { fps = (frames * 1000 / max(1L, now - fpsSince)).toInt(); frames = 0; fpsSince = now }
        val show = onPreview
        if (show != null && now - lastPreview >= 110) {
            lastPreview = now
            show(preview(rot, uw, uh, hand, roi))
        }
    }

    private val bone = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFB52E"); strokeWidth = 3f; style = Paint.Style.STROKE }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val box = Paint().apply { color = Color.parseColor("#66FFFFFF"); strokeWidth = 2f; style = Paint.Style.STROKE }

    /** The whole mirror picture, small, with the hand's bones and the piece being looked at drawn on. */
    private fun preview(rot: Int, uw: Int, uh: Int, hand: Hand?, roi: Roi): Preview {
        val k = 480f / max(uw, uh)
        val pw = (uw * k).toInt(); val ph = (uh * k).toInt()
        val pix = IntArray(pw * ph)
        Frames.cut(yuv, rot, 0f, 0f, uw.toFloat(), uh.toFloat(), pix, pw, ph)
        val bmp = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pix, 0, pw, 0, 0, pw, ph)
        val c = Canvas(bmp)
        c.drawRect(roi.left * k, roi.top * k, (roi.left + roi.w) * k, (roi.top + roi.h) * k, box)
        if (hand != null) {
            for (b in BONES) c.drawLine(hand.x(b[0]) * k, hand.y(b[0]) * k, hand.x(b[1]) * k, hand.y(b[1]) * k, bone)
            for (i in 0 until 21) c.drawCircle(hand.x(i) * k, hand.y(i) * k, 3.5f, dot)
        }
        return Preview(bmp, hand != null, if (hand != null) hand.size / min(uw, uh) else 0f, fps)
    }

    companion object {
        private const val TAG = "couchphone.camera"
        /**
         * The hand model's picture is never bigger than this on its long side. The model reads the
         * fingers from a 224-pixel cut-out of the hand, which is about half of this picture: any
         * smaller and a near hand is blurred before the model sees it, and fingertips are a few pixels.
         */
        private const val MAX_SIDE = 384f
        private val BONES = arrayOf(
            intArrayOf(0, 1), intArrayOf(1, 2), intArrayOf(2, 3), intArrayOf(3, 4),
            intArrayOf(0, 5), intArrayOf(5, 6), intArrayOf(6, 7), intArrayOf(7, 8),
            intArrayOf(5, 9), intArrayOf(9, 10), intArrayOf(10, 11), intArrayOf(11, 12),
            intArrayOf(9, 13), intArrayOf(13, 14), intArrayOf(14, 15), intArrayOf(15, 16),
            intArrayOf(13, 17), intArrayOf(17, 18), intArrayOf(18, 19), intArrayOf(19, 20), intArrayOf(0, 17))
    }
}
