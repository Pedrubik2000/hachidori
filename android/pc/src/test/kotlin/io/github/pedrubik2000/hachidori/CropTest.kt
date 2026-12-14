package io.github.pedrubik2000.hachidori

import java.awt.Rectangle
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CropTest {
    private fun frame(w: Int, h: Int) = ByteBuffer.allocateDirect(w * h * 4).apply {
        for (y in 0 until h) for (x in 0 until w) repeat(4) { put((y * 16 + x).toByte()) }
        rewind()
    }

    @Test fun thePopupRectangleIsCutRowByRowAndClampedToTheFrame() {
        val (bytes, r) = cropBgra(frame(4, 3), 4, 3, Rectangle(2, 1, 5, 5))!!
        assertEquals(Rectangle(2, 1, 2, 2), r)
        assertContentEquals(listOf(18, 19, 34, 35).flatMap { v -> List(4) { v.toByte() } }.toByteArray(), bytes)
        assertNull(cropBgra(frame(4, 3), 4, 3, Rectangle(10, 10, 2, 2)))
    }
}
