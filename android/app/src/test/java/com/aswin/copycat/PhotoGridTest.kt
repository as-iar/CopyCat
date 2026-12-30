package com.aswin.copycat

import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoGridTest {
    /** Three columns of dark clothes on white, 26 rows: a 1080×9170 scrolling screenshot, drawn at w×h by exact area. */
    private fun page(w: Int, h: Int): IntArray {
        val s = 8 // samples per pixel side
        return IntArray(w * h) { p ->
            var v = 0
            for (a in 0 until s) for (b in 0 until s) {
                val x = (p % w + (a + .5) / s) / w * 3; val y = (p / w + (b + .5) / s) / h * 26
                val shade = (x.toInt() * 7 + y.toInt() * 5) % 11 * 15
                v += if (x % 1 in .25..0.75 && y % 1 in .1..0.7) shade else 255
            }
            (v / (s * s)) * 0x10101
        }
    }

    @Test fun longScreenshotMatchesItsThumbnail() {
        val r = Photos.corr(Photos.grid(page(30, 256), 30, 256), Photos.grid(page(137, 1170), 137, 1170))
        assertTrue("$r", r >= 0.98)
    }
}
