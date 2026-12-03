package app.couchphone.gesture

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import app.couchphone.Store
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult

/**
 * Finds a hand in a picture with Google's MediaPipe hand model (Apache 2.0), all on the phone.
 * This is the only file that touches MediaPipe.
 *
 * Two copies of the model. "Fresh" looks at each picture on its own: it first searches the picture
 * for a palm, then reads the fingers. "Follow" remembers where the hand was in the last picture
 * and reads the fingers straight away, which is about a third less work; it is used while the
 * piece of the frame being looked at stays the same, and Fresh takes over whenever it loses the hand.
 *
 * Both run on the phone's graphics chip when that works, else on the processor. The graphics chip
 * is tried carefully: if the app died during the last try, it is not tried again.
 */
class HandTracker(private val ctx: Context) {
    private var fresh: HandLandmarker? = null
    private var follow: HandLandmarker? = null
    private var bmp: Bitmap? = null
    private var lastRoi: Roi? = null
    private var lastFound = false
    private var stamp = 0L
    private var good = 0
    /** "graphics chip" or "processor". */
    @Volatile var using = "processor"; private set
    /** How long one look takes, in milliseconds, averaged. */
    @Volatile var ms = 0f; private set
    /** Looks that only followed the hand, out of the last hundred. */
    @Volatile var followed = 0; private set
    private var looks = 0; private var followLooks = 0

    init {
        var gpu = Store.bool("gest_gpu", true) && !Store.bool("gest_gpu_bad", false)
        if (gpu && Store.bool("gest_gpu_trying", false)) {
            // The last try never got as far as clearing this: the graphics chip took the app down.
            Log.w(TAG, "the graphics chip crashed last time: using the processor")
            Store.putBoolNow("gest_gpu_bad", true); Store.putBoolNow("gest_gpu_trying", false)
            gpu = false
        }
        if (gpu) {
            Store.putBoolNow("gest_gpu_trying", true)
            try { build(Delegate.GPU); using = "graphics chip" }
            catch (e: Throwable) { Log.w(TAG, "graphics chip: ${e.message}"); giveUpGpu() }
        }
        if (fresh == null) build(Delegate.CPU)
    }

    private fun build(d: Delegate) {
        fun make(mode: RunningMode) = HandLandmarker.createFromOptions(ctx,
            HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).setDelegate(d).build())
                .setRunningMode(mode)
                .setNumHands(1)
                .setMinHandDetectionConfidence(0.5f)
                .setMinHandPresenceConfidence(0.5f)
                .setMinTrackingConfidence(0.6f)
                .build())
        val a = make(RunningMode.IMAGE)
        val b = try { make(RunningMode.VIDEO) } catch (e: Throwable) { runCatching { a.close() }; throw e }
        fresh = a; follow = b
    }

    private fun giveUpGpu() {
        runCatching { fresh?.close() }; runCatching { follow?.close() }
        fresh = null; follow = null; using = "processor"
        Store.putBoolNow("gest_gpu_bad", true); Store.putBoolNow("gest_gpu_trying", false)
    }

    /** [argb] is the piece [roi] of the mirror picture, [w] x [h]. Returns the hand in whole-frame pixels. */
    fun find(argb: IntArray, w: Int, h: Int, roi: Roi): Hand? {
        var b = bmp
        if (b == null || b.width != w || b.height != h) {
            b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp = b
        }
        b!!.setPixels(argb, 0, w, 0, 0, w, h)
        val t0 = SystemClock.elapsedRealtimeNanos()
        val hand = try { look(b, roi) } catch (e: Throwable) {
            if (using != "graphics chip") throw e
            // The graphics chip failed part way: carry on with the processor.
            Log.w(TAG, "graphics chip stopped: ${e.message}")
            giveUpGpu(); build(Delegate.CPU); lastRoi = null
            look(b, roi)
        }
        val took = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6f
        ms = if (ms == 0f) took else ms + 0.1f * (took - ms)
        if (using == "graphics chip" && good < PROVEN && ++good == PROVEN) Store.putBoolNow("gest_gpu_trying", false)
        if (++looks >= 100) { followed = followLooks; looks = 0; followLooks = 0 }
        lastRoi = roi; lastFound = hand != null
        return hand
    }

    private fun look(b: Bitmap, roi: Roi): Hand? {
        // The image is not closed: closing it would recycle the bitmap, which is used again next frame.
        val image = BitmapImageBuilder(b).build()
        // The same piece of the frame as last time, and the hand was there: just follow it.
        if (roi === lastRoi && lastFound) {
            stamp = maxOf(stamp + 1, SystemClock.uptimeMillis())
            read(follow!!.detectForVideo(image, stamp), roi)?.let { followLooks++; return it }
        }
        return read(fresh!!.detect(image), roi)
    }

    private fun read(result: HandLandmarkerResult, roi: Roi): Hand? {
        val seen = result.landmarks()
        val worlds = result.worldLandmarks()
        if (seen.isEmpty() || worlds.isEmpty()) return null
        val l = seen[0]; val wl = worlds[0]
        if (l.size < 21 || wl.size < 21) return null
        val px = FloatArray(42); val world = FloatArray(63)
        for (i in 0 until 21) {
            px[i * 2] = roi.left + l[i].x() * roi.w
            px[i * 2 + 1] = roi.top + l[i].y() * roi.h
            world[i * 3] = wl[i].x(); world[i * 3 + 1] = wl[i].y(); world[i * 3 + 2] = wl[i].z()
        }
        return Hand(px, world)
    }

    fun close() { runCatching { fresh?.close() }; runCatching { follow?.close() }; fresh = null; follow = null; bmp = null }

    companion object {
        const val MODEL = "hand_landmarker.task"
        private const val TAG = "couchphone.hand"
        /** This many looks without trouble and the graphics chip is trusted. */
        private const val PROVEN = 30
    }
}
