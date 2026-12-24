package cloud.rawkoon.tv.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/*
 * Jellyfin's fMP4 transcodes can start a track before zero (AAC priming), written as a negative
 * `tfdt` decode time. Media3 1.11 throws "Top bit not zero" on it, so it is zeroed on the way in,
 * which starts that track a few tens of milliseconds late.
 *
 * shortcut: rewrites the bytes rather than using Media3 1.12, which reads them, because no libass
 * wrapper runs on 1.12 yet; delete this file when one does and Media3 is bumped.
 */

/** A moof is a few kilobytes; anything past this is passed through unread. */
private const val MAX_MOOF = 4L shl 20

/** Reads an fMP4 segment through [upstream] (the contract of [DataSource.read]), zeroing negative decode times. */
internal class TfdtFixer(private val upstream: (ByteArray, Int, Int) -> Int) {
    private var held = ByteArray(0)
    private var served = 0

    /** Bytes of the current box still to hand over as they come. */
    private var passing = 0L

    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (served == held.size && passing == 0L && !nextBox()) return END
        if (served < held.size) {
            val count = minOf(length, held.size - served)
            held.copyInto(buffer, offset, served, served + count)
            served += count
            return count
        }
        val count = upstream(buffer, offset, minOf(length.toLong(), passing).toInt())
        if (count > 0) passing -= count
        return count
    }

    /** Reads and drops the first [count] bytes; false when the stream ends before them. */
    fun skip(count: Long): Boolean {
        val scrap = ByteArray(8192)
        var left = count
        while (left > 0) {
            val read = read(scrap, 0, minOf(left, scrap.size.toLong()).toInt())
            if (read == END) return false
            left -= read
        }
        return true
    }

    /** Takes the next box's header, and the whole box when it is a moof; false at the end of the stream. */
    private fun nextBox(): Boolean {
        var header = readFully(8)
        if (header.isEmpty()) return false
        var size = if (header.size == 8) header.uint32(0) else 0L
        if (size == 1L) {
            header += readFully(8)
            size = if (header.size == 16) (header.uint32(8) shl 32) or header.uint32(12) else 0L
        }
        served = 0
        held = header
        // A box that runs to the end, or one that makes no sense: the rest goes through untouched
        passing = if (size < header.size) Long.MAX_VALUE else size - header.size
        if (header.size == 8 && header.isType(0, "moof") && size in 8..MAX_MOOF) {
            held = header + readFully(size.toInt() - 8)
            passing = 0L
            zeroNegativeDecodeTimes(held, 8, held.size)
        }
        return true
    }

    private fun readFully(length: Int): ByteArray {
        val bytes = ByteArray(length)
        var filled = 0
        while (filled < length) {
            val count = upstream(bytes, filled, length - filled)
            if (count == END) break
            filled += count
        }
        return if (filled == length) bytes else bytes.copyOf(filled)
    }

    private fun zeroNegativeDecodeTimes(box: ByteArray, from: Int, to: Int) {
        var at = from
        while (at + 8 <= to) {
            val size = box.uint32(at)
            if (size < 8 || size > to - at) return
            val end = at + size.toInt()
            if (box.isType(at, "traf")) zeroNegativeDecodeTimes(box, at + 8, end)
            // Version 1 holds 64 bits: header (8), version and flags (4), the time (8)
            if (box.isType(at, "tfdt") && size >= 20 && box[at + 8] == 1.toByte() && box[at + 12] < 0) {
                box.fill(0, at + 12, at + 20)
            }
            at = end
        }
    }

    private fun ByteArray.uint32(at: Int): Long = (0 until 4).fold(0L) { value, i -> (value shl 8) or (this[at + i].toLong() and 0xff) }

    private fun ByteArray.isType(box: Int, type: String): Boolean = type.indices.all { this[box + 4 + it] == type[it].code.toByte() }

    private companion object {
        /** C.RESULT_END_OF_INPUT */
        const val END = -1
    }
}

/** Whether [path] is a segment of a Jellyfin fMP4 transcode; a direct-played MP4 is not. */
internal fun isTranscodedMp4Segment(path: String?): Boolean =
    path != null && path.contains("/hls1/") && path.endsWith(".mp4")

/** [upstream], with Jellyfin's fMP4 transcode segments made readable for Media3 (see above). */
@OptIn(UnstableApi::class)
internal class NegativeTfdtDataSource(private val upstream: DataSource) : DataSource {
    private var fixer: TfdtFixer? = null

    override fun open(dataSpec: DataSpec): Long {
        fixer = null
        if (!isTranscodedMp4Segment(dataSpec.uri.path)) return upstream.open(dataSpec)
        // A retried load resumes mid-segment, where there is no box to start on: the segment is read
        // from its first byte and what the player already has is dropped
        val from = dataSpec.position
        val asked = dataSpec.length
        val length = upstream.open(
            dataSpec.buildUpon().setPosition(0).setLength(if (asked == C.LENGTH_UNSET.toLong()) asked else from + asked).build(),
        )
        val opened = TfdtFixer(upstream::read)
        if (!opened.skip(from)) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        fixer = opened
        return if (length == C.LENGTH_UNSET.toLong()) length else length - from
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        fixer?.read(buffer, offset, length) ?: upstream.read(buffer, offset, length)

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        fixer = null
        upstream.close()
    }
}
