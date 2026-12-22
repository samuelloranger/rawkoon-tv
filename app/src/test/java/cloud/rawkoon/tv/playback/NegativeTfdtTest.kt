package cloud.rawkoon.tv.playback

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

class NegativeTfdtTest {
    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val body = parts.fold(ByteArray(0), ByteArray::plus)
        return ByteBuffer.allocate(8 + body.size).putInt(8 + body.size).put(type.toByteArray()).put(body).array()
    }

    private fun tfdt(time: Long) = box("tfdt", byteArrayOf(1, 0, 0, 0), ByteBuffer.allocate(8).putLong(time).array())

    private fun segment(audioStart: Long) = box("styp", ByteArray(4)) +
        box("moof", box("mfhd", ByteArray(8)), box("traf", tfdt(0)), box("traf", box("tfhd", ByteArray(8)), tfdt(audioStart))) +
        // Media bytes that look like a negative tfdt are left alone
        box("mdat", tfdt(-1))

    private fun fixed(input: ByteArray, chunk: Int, from: Long = 0): ByteArray {
        var at = 0
        val fixer = TfdtFixer { buffer, offset, length ->
            if (at == input.size) return@TfdtFixer -1
            val count = minOf(length, chunk, input.size - at)
            input.copyInto(buffer, offset, at, at + count)
            at += count
            count
        }
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(chunk)
        assertTrue(fixer.skip(from))
        while (true) {
            val count = fixer.read(buffer, 0, buffer.size)
            if (count == -1) return out.toByteArray()
            out.write(buffer, 0, count)
        }
    }

    @Test
    fun `a negative decode time becomes zero however the bytes arrive`() {
        for (chunk in listOf(1, 3, 7, 4096)) assertArrayEquals(segment(0), fixed(segment(-1024), chunk))
    }

    @Test
    fun `an ordinary segment and a truncated one pass unchanged`() {
        assertArrayEquals(segment(48_000), fixed(segment(48_000), 5))
        val cut = segment(48_000).copyOf(30)
        assertArrayEquals(cut, fixed(cut, 5))
    }

    @Test
    fun `a retry that resumes mid-segment still gets the fixed bytes`() {
        // Inside the moof, past its header and before the negative time
        for (from in listOf(14, 40, 60)) {
            assertArrayEquals(segment(0).drop(from).toByteArray(), fixed(segment(-1024), 7, from.toLong()))
        }
    }

    @Test
    fun `only transcoded segments are rewritten`() {
        assertTrue(isTranscodedMp4Segment("/videos/abc/hls1/main/0.mp4"))
        assertFalse(isTranscodedMp4Segment("/Videos/abc/stream.mp4"))
        assertFalse(isTranscodedMp4Segment("/videos/abc/hls1/main/0.ts"))
    }
}
