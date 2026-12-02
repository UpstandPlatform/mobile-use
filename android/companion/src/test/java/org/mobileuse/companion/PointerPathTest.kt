package org.mobileuse.companion

import org.junit.Assert.assertEquals
import org.junit.Test

class PointerPathTest {
    @Test fun cursorFollowsEachWaypoint() {
        val start = PointerPoint(0.125f, 0.125f)
        val corner = PointerPoint(0.125f, 0.875f)
        val end = PointerPoint(0.875f, 0.875f)
        val path = PointerPath(listOf(start, corner, end))
        assertEquals(start, path.at(0f))
        assertEquals(PointerPoint(0.125f, 0.5f), path.at(0.25f))
        assertEquals(corner, path.at(0.5f))
        assertEquals(PointerPoint(0.5f, 0.875f), path.at(0.75f))
        assertEquals(end, path.at(1f))
    }
}
