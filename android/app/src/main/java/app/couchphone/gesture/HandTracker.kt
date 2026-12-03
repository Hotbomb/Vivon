package app.couchphone.gesture

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker

/**
 * Finds a hand in a picture with Google's MediaPipe hand model (Apache 2.0), all on the phone.
 * This is the only file that touches MediaPipe.
 */
class HandTracker(ctx: Context) {
    private val landmarker: HandLandmarker = HandLandmarker.createFromOptions(ctx,
        HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).setDelegate(Delegate.CPU).build())
            // Each picture on its own: the piece of the frame we hand over moves from frame to frame.
            .setRunningMode(RunningMode.IMAGE)
            .setNumHands(1)
            .setMinHandDetectionConfidence(0.5f)
            .setMinHandPresenceConfidence(0.5f)
            .build())
    private var bmp: Bitmap? = null

    /** [argb] is the piece [roi] of the mirror picture, [w] x [h]. Returns the hand in whole-frame pixels. */
    fun find(argb: IntArray, w: Int, h: Int, roi: Roi): Hand? {
        var b = bmp
        if (b == null || b.width != w || b.height != h) {
            b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp = b
        }
        b!!.setPixels(argb, 0, w, 0, 0, w, h)
        // The image is not closed: closing it would recycle the bitmap, which is used again next frame.
        val result = landmarker.detect(BitmapImageBuilder(b).build())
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

    fun close() { runCatching { landmarker.close() }; bmp = null }

    companion object { const val MODEL = "hand_landmarker.task" }
}
