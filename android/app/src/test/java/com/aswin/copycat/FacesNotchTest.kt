package com.aswin.copycat

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.cos

class FacesNotchTest {
    // Pressed flat on a lid opened to this angle, the phone's normal points opposite the Mac's screen.
    private fun onLid(deg: Double) = (9.81 * cos(Math.toRadians(deg))).toFloat()

    @Test fun onlyAPhoneOnTheNotchLightsUp() {
        for (lid in listOf(100.0, 110.0, 130.0)) assertEquals("lid $lid", true, facesNotch(onLid(lid)))
        for (z in listOf(9.8f, 6f, 2f, 0f)) assertEquals("held at $z", false, facesNotch(z)) // flat, in hand, upright
    }
}
