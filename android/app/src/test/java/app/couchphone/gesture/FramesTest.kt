package app.couchphone.gesture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FramesTest {
    /** A grey frame where each pixel's brightness says where it is: 10 * row + column. */
    private fun frame(w: Int, h: Int, stride: Int = w + 3, uvPix: Int = 2): Yuv = Yuv().apply {
        this.w = w; this.h = h; yRow = stride; uvRow = stride; this.uvPix = uvPix
        y = ByteArray(stride * (h - 1) + w)
        for (r in 0 until h) for (c in 0 until w) y[r * stride + c] = (10 * r + c).toByte()
        // As the camera gives them: the last byte of the colour planes is missing.
        u = ByteArray(stride * (h / 2 - 1) + (w / 2 - 1) * uvPix + 1) { 128.toByte() }
        v = ByteArray(u.size) { 128.toByte() }
    }

    private fun grey(argb: Int): Int { assertEquals(argb and 0xff, (argb shr 8) and 0xff); assertEquals(argb and 0xff, (argb shr 16) and 0xff); return argb and 0xff }

    private fun whole(src: Yuv, rot: Int): Array<IntArray> {
        val w = Frames.uprightW(src, rot); val h = Frames.uprightH(src, rot)
        val out = IntArray(w * h)
        Frames.cut(src, rot, 0f, 0f, w.toFloat(), h.toFloat(), out, w, h)
        return Array(h) { j -> IntArray(w) { i -> grey(out[j * w + i]) } }
    }

    @Test fun uprightCameraIsMirrored() {
        val p = whole(frame(8, 6), 0)
        assertEquals(6, p.size); assertEquals(8, p[0].size)
        assertEquals(7, p[0][0])        // the sensor's top right is the mirror's top left
        assertEquals(0, p[0][7])
        assertEquals(57, p[5][0])
        assertEquals(50, p[5][7])
    }

    @Test fun turnedCameraIsUprightAndMirrored() {
        // Turned 90 degrees clockwise the sensor's top left goes to the top right, and the mirror puts it back on the left.
        val p90 = whole(frame(8, 6), 90)
        assertEquals(8, p90.size); assertEquals(6, p90[0].size)
        assertEquals(0, p90[0][0])
        assertEquals(50, p90[0][5])
        assertEquals(7, p90[7][0])
        assertEquals(57, p90[7][5])

        val p180 = whole(frame(8, 6), 180)
        assertEquals(50, p180[0][0])
        assertEquals(57, p180[0][7])
        assertEquals(0, p180[5][0])

        val p270 = whole(frame(8, 6), 270)
        assertEquals(57, p270[0][0])
        assertEquals(7, p270[0][5])
        assertEquals(50, p270[7][0])
        assertEquals(0, p270[7][5])
    }

    @Test fun cutsAPieceAndRepeatsTheEdgeOutside() {
        val src = frame(8, 6)
        val out = IntArray(4)
        Frames.cut(src, 0, 2f, 1f, 2f, 2f, out, 2, 2)
        assertEquals(listOf(15, 14, 25, 24), out.map { grey(it) })
        Frames.cut(src, 0, -4f, -4f, 2f, 2f, out, 2, 2)      // outside the frame: no crash, the corner repeats
        assertEquals(listOf(7, 7, 7, 7), out.map { grey(it) })
    }

    @Test fun coloursComeOutRight() {
        val src = frame(4, 4, stride = 4, uvPix = 1)
        src.y.fill(128.toByte()); src.u.fill(128.toByte()); src.v.fill(255.toByte())    // strong red
        val out = IntArray(1)
        Frames.cut(src, 0, 0f, 0f, 4f, 4f, out, 1, 1)
        val r = (out[0] shr 16) and 0xff; val g = (out[0] shr 8) and 0xff; val b = out[0] and 0xff
        assertTrue("red $r green $g blue $b", r == 255 && g < 60 && b in 120..136)
    }

    @Test fun looksAtTheWholeFrameThenTiles() {
        val s = Search(1920, 1080)
        assertEquals(7, s.tileCount)                       // the whole frame and 3 x 2 squares
        val seen = (0 until 7).map { s.next() }
        assertEquals(1920f, seen[0].w, 0f)
        assertEquals(720f, seen[1].w, 0f); assertEquals(720f, seen[1].h, 0f)
        assertTrue(seen.drop(1).all { it.left >= 0f && it.top >= 0f && it.left + it.w <= 1920f && it.top + it.h <= 1080f })
        assertEquals(1200f, seen.maxOf { it.left }, 0.5f)   // the squares reach the right and bottom edges
        assertEquals(360f, seen.maxOf { it.top }, 0.5f)
    }

    @Test fun followsAHandThenLooksAgainWhereItWas() {
        val s = Search(1920, 1080)
        var roi = s.next()
        while (roi.tile != 6) roi = s.next()
        val hand = FakeHand.make(1500f, 800f, 40f, FakeHand.Shape.OPEN)
        s.found(hand, roi)
        assertTrue(s.isTracking)
        val near = s.next()
        assertEquals(240f, near.w, 0.5f)                    // six palm lengths
        assertTrue(hand.cx > near.left && hand.cx < near.left + near.w && hand.cy > near.top && hand.cy < near.top + near.h)
        assertTrue(near.top + near.h <= 1080f)

        repeat(Search.MAX_MISSES) { s.missed(); assertTrue(s.isTracking); assertTrue(s.next().w > 240f) }   // a wider look each miss
        s.missed()
        assertFalse(s.isTracking)
        // Every other look is at the tile the hand was last in.
        val looks = (0 until 6).map { s.next().tile }
        assertEquals(3, looks.count { it == 6 })
    }

    @Test fun phoneOnItsSideOrUprightBothWork() {
        val s = Search(1080, 1920)
        assertEquals(7, s.tileCount)
        assertTrue((0 until 7).map { s.next() }.all { it.left + it.w <= 1080f && it.top + it.h <= 1920f })
    }

    @Test fun followedSquareStaysPutWhileTheHandIsNearItsMiddle() {
        val s = Search(1920, 1440)
        val first = FakeHand.make(900f, 700f, 60f, FakeHand.Shape.POINT)
        s.found(first, s.next())
        val a = s.next()
        s.found(FakeHand.make(930f, 690f, 60f, FakeHand.Shape.POINT), a)
        assertTrue("the same square", s.next() === a)
        s.found(FakeHand.make(1100f, 700f, 60f, FakeHand.Shape.POINT), a)   // well off to the side
        val b = s.next()
        assertTrue("a new square around the hand", b !== a && b.left > a.left)
    }

    @Test fun onlyTheHandThatUnlockedIsFollowed() {
        val o = Owner()
        fun hand(x: Float, y: Float, size: Float) = FakeHand.make(x, y, size, FakeHand.Shape.POINT)
        assertTrue("locked: any hand may try", o.accepts(hand(400f, 700f, 50f), false, 0))
        assertTrue(o.accepts(hand(1500f, 700f, 80f), false, 100))                // this one unlocks
        assertTrue("the same hand moving", o.accepts(hand(1600f, 600f, 82f), true, 133))
        assertFalse("someone across the room", o.accepts(hand(400f, 700f, 80f), true, 166))
        assertFalse("a foot nearer the camera", o.accepts(hand(1600f, 650f, 150f), true, 200))
        assertFalse("another hand an arm away, the same moment", o.accepts(hand(1600f + 5 * 82f, 600f, 82f), true, 233))
        assertTrue("still the owner", o.accepts(hand(1620f, 610f, 82f), true, 266))
        assertTrue("lowered, and raised again nearby two seconds later", o.accepts(hand(1620f - 4 * 82f, 800f, 80f), true, 2300))
        assertTrue("locked again: another hand can take over", o.accepts(hand(400f, 700f, 50f), false, 30_000))
        assertTrue(o.accepts(hand(420f, 690f, 50f), true, 30_033))
    }
}
