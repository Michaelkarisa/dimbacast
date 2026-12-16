package com.dimbacast.dimbacast.stream

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Metadata about an event that has been saved (raw H.264 access units) but not yet encoded.
 * [id] is what you pass to [EventManager.encode] / [EventManager.deleteEvent].
 */
data class EventInfo(
    val id: String,
    val createdAtMs: Long,
    val frameCount: Int,
    val durationMs: Long,
    val sizeBytes: Long
)

/** Metadata about an event that has been encoded to .mp4. [relativePath] is relative to the events root. */
data class EncodedEventInfo(
    val name: String,
    val relativePath: String,
    val sizeBytes: Long,
    val modifiedAtMs: Long
)

/**
 * Stores replay-buffer snapshots on the device and turns them into .mp4 files (and back).
 *
 * Layout under <app files>/events/:
 *   raw/<id>.evt      unencoded events (our own simple container: header + Annex-B access units)
 *   mp4/<id>.mp4      encoded events
 *   decoded/<id>.h264 output of [decode]
 *
 * NOTE: all methods do blocking file I/O. Call them off the main thread.
 *
 * NOTE ON "encode": the replay buffer already holds H.264 produced by the hardware encoder, so
 * turning it into an .mp4 does not need a second MediaCodec encode pass (which would cost quality
 * and battery). MediaMuxer just wraps the existing H.264 into an MP4 container. Likewise "decode"
 * uses MediaExtractor to pull the H.264 back out of the container.
 */
class EventManager(private val context: Context) {

    companion object {
        private const val MAGIC = 0x45564E54          // "EVNT"
        private const val VERSION = 1
        private const val RAW_EXT = ".evt"
        private const val MP4_EXT = ".mp4"
        private const val MAX_LABEL_CHARS = 120
        private const val H264_EXT = ".h264"
        private const val MAX_FRAME_BYTES = 8_000_000  // sanity limit when reading files back
        private const val DEFAULT_WIDTH = 1280
        private const val DEFAULT_HEIGHT = 720
        private const val NAL_SPS = 7
        private const val NAL_PPS = 8
        private const val NAL_IDR = 5
    }

    private val root: File by lazy { File(context.filesDir, "events").also { it.mkdirs() } }
    private val rawDir: File by lazy { File(root, "raw").also { it.mkdirs() } }
    private val mp4Dir: File by lazy { File(root, "mp4").also { it.mkdirs() } }
    private val decodedDir: File by lazy { File(root, "decoded").also { it.mkdirs() } }

    // ------------------------------------------------------------------------------------------
    // save
    // ------------------------------------------------------------------------------------------

    /**
     * Saves an event (a snapshot of the replay buffer) in the device's memory.
     * Returns true when the event was fully written. The snapshot should start at an IDR frame
     * (VideoEncoder.saveEvent already trims to that); we also trim defensively here.
     */
    fun save(snapshot: MutableList<EncodedFrame>, label: String? = null): Boolean {
        // Copy first: the caller's list may be a subList view of a buffer that is still changing.
        val frames = ArrayList(snapshot)
        if (frames.isEmpty()) {
            ArenaLogger.w("EventManager.save: empty snapshot, nothing to save")
            return false
        }
        val start = frames.indexOfFirst { containsNal(it.data, NAL_IDR) || containsNal(it.data, NAL_SPS) }
        if (start == -1) {
            ArenaLogger.w("EventManager.save: snapshot has no IDR frame, refusing to save an undecodable event")
            return false
        }
        val usable = frames.subList(start, frames.size)

        val id = newEventId(label)
        val target = File(rawDir, id + RAW_EXT)
        val tmp = File(rawDir, "$id.tmp")
        return try {
            DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 64 * 1024)).use { out ->
                out.writeInt(MAGIC)
                out.writeInt(VERSION)
                out.writeLong(System.currentTimeMillis())
                out.writeInt(usable.size)
                out.writeLong(usable.last().presentationTimeUs - usable.first().presentationTimeUs)
                for (f in usable) {
                    out.writeLong(f.presentationTimeUs)
                    out.writeInt(f.data.size)
                    out.write(f.data)
                }
            }
            // Write-then-rename so a crash mid-write never leaves a half-written event in the list.
            if (!tmp.renameTo(target)) throw IOException("rename failed")
            ArenaLogger.i("EventManager.save: saved ${usable.size} frames", mapOf("id" to id))
            true
        } catch (e: Exception) {
            ArenaLogger.e("EventManager.save failed", e)
            tmp.delete(); target.delete()
            false
        }
    }

    // ------------------------------------------------------------------------------------------
    // encode  (raw event -> .mp4)
    // ------------------------------------------------------------------------------------------

    /**
     * Encodes the unencoded event [eventId] to an .mp4 on the device.
     * @return path of the new .mp4 relative to the events root, or null on failure.
     */
    @Synchronized
    fun encode(eventId: String): String? {
        val src = rawFile(eventId) ?: return null
        if (!src.exists()) { ArenaLogger.w("EventManager.encode: no such event $eventId"); return null }

        val out = File(mp4Dir, eventId + MP4_EXT)
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            val frames = readFrames(src) ?: return null
            if (frames.isEmpty()) return null

            // Build the track format from the SPS/PPS carried in the first keyframe.
            var sps: ByteArray? = null
            var pps: ByteArray? = null
            for (f in frames) {
                for (nal in splitAnnexB(f.data)) {
                    when (f.data[nal.start].toInt() and 0x1F) {
                        NAL_SPS -> if (sps == null) sps = f.data.copyOfRange(nal.start, nal.end)
                        NAL_PPS -> if (pps == null) pps = f.data.copyOfRange(nal.start, nal.end)
                    }
                }
                if (sps != null && pps != null) break
            }
            if (sps == null || pps == null) {
                ArenaLogger.w("EventManager.encode: no SPS/PPS in event $eventId")
                return null
            }
            val (w, h) = parseSpsSize(sps) ?: (DEFAULT_WIDTH to DEFAULT_HEIGHT)
            val startCode = byteArrayOf(0, 0, 0, 1)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(startCode + sps))
                setByteBuffer("csd-1", ByteBuffer.wrap(startCode + pps))
            }

            if (out.exists()) out.delete()
            muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val track = muxer.addTrack(format)
            muxer.start(); muxerStarted = true

            val info = MediaCodec.BufferInfo()
            val baseUs = frames.first().presentationTimeUs
            var lastUs = -1L
            var written = 0
            for (f in frames) {
                // Parameter sets live in the track format; keep only the picture NALs in the sample.
                val sample = stripParamSets(f.data) ?: continue
                var ptsUs = f.presentationTimeUs - baseUs
                if (ptsUs <= lastUs) ptsUs = lastUs + 1     // muxer needs strictly increasing times
                lastUs = ptsUs
                info.set(
                    0, sample.size, ptsUs,
                    if (containsNal(f.data, NAL_IDR)) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                )
                muxer.writeSampleData(track, ByteBuffer.wrap(sample), info)
                written++
            }
            muxer.stop()
            muxerStarted = false
            muxer.release(); muxer = null
            if (written == 0) { out.delete(); return null }

            ArenaLogger.i("EventManager.encode: wrote $written samples", mapOf("file" to out.name, "res" to "${w}x$h"))
            return relativePath(out)
        } catch (e: Exception) {
            ArenaLogger.e("EventManager.encode failed", e)
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            out.delete()
            return null
        }
    }

    // ------------------------------------------------------------------------------------------
    // listEvents / listEncodedEvents
    // ------------------------------------------------------------------------------------------

    /** All events that are saved but not encoded yet, newest first. */
    fun listEvents(): List<EventInfo> {
        val files = rawDir.listFiles { f -> f.isFile && f.name.endsWith(RAW_EXT) } ?: return emptyList()
        return files.mapNotNull { f ->
            try {
                DataInputStream(BufferedInputStream(FileInputStream(f))).use { inp ->
                    if (inp.readInt() != MAGIC) return@mapNotNull null
                    inp.readInt()                       // version
                    val createdAt = inp.readLong()
                    val count = inp.readInt()
                    val durationUs = inp.readLong()
                    EventInfo(f.name.removeSuffix(RAW_EXT), createdAt, count, durationUs / 1000L, f.length())
                }
            } catch (e: Exception) {
                ArenaLogger.w("EventManager.listEvents: unreadable ${f.name}", e); null
            }
        }.sortedByDescending { it.createdAtMs }
    }

    /** All events that were encoded to .mp4, newest first, each with its path relative to the events root. */
    fun listEncodedEvents(): List<EncodedEventInfo> {
        val files = mp4Dir.listFiles { f -> f.isFile && f.name.endsWith(MP4_EXT) } ?: return emptyList()
        return files
            .map { EncodedEventInfo(it.name, relativePath(it), it.length(), it.lastModified()) }
            .sortedByDescending { it.modifiedAtMs }
    }

    /** Resolves a relative path from [listEncodedEvents] to a real File (e.g. for sharing/upload). */
    fun resolve(relativePath: String): File? = safeChild(relativePath)

    // ------------------------------------------------------------------------------------------
    // decode  (.mp4 -> raw H.264 Annex-B)
    // ------------------------------------------------------------------------------------------

    /**
     * Decodes an .mp4 (relative path from [listEncodedEvents]) back to an Annex-B H.264 file.
     * @return the .h264 file (SPS/PPS first, then every access unit), or null on failure.
     */
    fun decode(relativePath: String): File? {
        val src = safeChild(relativePath)
        if (src == null || !src.exists()) { ArenaLogger.w("EventManager.decode: no such file $relativePath"); return null }

        val out = File(decodedDir, src.nameWithoutExtension + H264_EXT)
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(src.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC
            }
            if (track == null) { ArenaLogger.w("EventManager.decode: no H.264 track in $relativePath"); return null }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)

            FileOutputStream(out).buffered(64 * 1024).use { os ->
                // SPS/PPS first so any decoder can start from the file.
                for (key in listOf("csd-0", "csd-1")) {
                    val bb = format.getByteBuffer(key)?.duplicate() ?: continue
                    bb.rewind()
                    val arr = ByteArray(bb.remaining()); bb.get(arr)
                    os.write(arr)
                }
                val buf = ByteBuffer.allocate(maxOf(1 shl 20, format.optInt(MediaFormat.KEY_MAX_INPUT_SIZE)))
                while (true) {
                    buf.clear()
                    val n = extractor.readSampleData(buf, 0)
                    if (n < 0) break
                    val sample = ByteArray(n); buf.get(sample, 0, n)
                    os.write(ensureAnnexB(sample))
                    extractor.advance()
                }
            }
            ArenaLogger.i("EventManager.decode: wrote ${out.name}")
            return out
        } catch (e: Exception) {
            ArenaLogger.e("EventManager.decode failed", e)
            out.delete()
            return null
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    // ------------------------------------------------------------------------------------------
    // delete
    // ------------------------------------------------------------------------------------------

    /** Deletes an unencoded event. Returns true if it existed and was removed. */
    @Synchronized
    fun deleteEvent(eventId: String): Boolean {
        val f = rawFile(eventId) ?: return false
        return f.exists() && f.delete()
    }

    /** Deletes an encoded .mp4 (relative path from [listEncodedEvents]). Returns true if removed. */
    @Synchronized
    fun deleteFile(relativePath: String): Boolean {
        val f = safeChild(relativePath) ?: return false
        return f.isFile && f.delete()
    }

    // ------------------------------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------------------------------

    /**
     * The id is also the file name (raw/<id>.evt, mp4/<id>.mp4), so a readable [label] such as
     * "Kakamega_vs_Ulinzi_53min_Cam2_2026-12-15_16-32-10" makes a shared clip understandable. Without a
     * label it falls back to event_<millis>. A numeric suffix keeps names unique.
     */
    private fun newEventId(label: String? = null): String {
        val base = sanitizeLabel(label)?.takeIf { it.isNotEmpty() } ?: "event_${System.currentTimeMillis()}"
        var id = base; var n = 2
        while (File(rawDir, id + RAW_EXT).exists() || File(mp4Dir, id + MP4_EXT).exists()) id = "${base}_${n++}"
        return id
    }

    /** Keeps letters, digits, '-' and '_' only (safe in any file system and in share targets) and caps the length. */
    private fun sanitizeLabel(label: String?): String? {
        if (label == null) return null
        val cleaned = label.trim().map { if (it.isWhitespace()) '-' else it }
            .filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            .joinToString("")
            .replace(Regex("-{2,}"), "-").replace(Regex("_{2,}"), "_")
            .trim('-', '_')
        return cleaned.take(MAX_LABEL_CHARS)
    }

    /** Event ids come from callers, so reject anything that could escape the raw directory. */
    private fun rawFile(eventId: String): File? {
        if (eventId.isEmpty() || eventId.contains('/') || eventId.contains('\\') || eventId.contains("..")) return null
        return File(rawDir, eventId + RAW_EXT)
    }

    private fun safeChild(relativePath: String): File? {
        val f = File(root, relativePath)
        return try {
            if (f.canonicalPath.startsWith(root.canonicalPath + File.separator)) f else null
        } catch (_: IOException) { null }
    }

    private fun relativePath(f: File): String = f.relativeTo(root).path

    private fun readFrames(file: File): List<EncodedFrame>? = try {
        DataInputStream(BufferedInputStream(FileInputStream(file), 64 * 1024)).use { inp ->
            if (inp.readInt() != MAGIC) throw IOException("bad magic")
            inp.readInt(); inp.readLong()
            val count = inp.readInt()
            inp.readLong()
            val list = ArrayList<EncodedFrame>(count)
            repeat(count) {
                val pts = inp.readLong()
                val len = inp.readInt()
                if (len < 0 || len > MAX_FRAME_BYTES) throw IOException("bad frame length $len")
                val data = ByteArray(len); inp.readFully(data)
                list.add(EncodedFrame(data, pts))
            }
            list
        }
    } catch (e: Exception) {
        ArenaLogger.e("EventManager: could not read ${file.name}", e); null
    }

    private fun MediaFormat.optInt(key: String): Int = if (containsKey(key)) getInteger(key) else 0

    /** Returns the [start, end) range of each NAL unit (start codes excluded) in an Annex-B buffer. */
    private fun splitAnnexB(d: ByteArray): List<NalRange> {
        val starts = ArrayList<Int>()      // index of first byte after each start code
        val codeAt = ArrayList<Int>()      // index of the first byte of each start code
        var i = 0
        while (i + 2 < d.size) {
            if (d[i] == 0.toByte() && d[i + 1] == 0.toByte()) {
                if (d[i + 2] == 1.toByte()) { codeAt.add(i); starts.add(i + 3); i += 3; continue }
                if (i + 3 < d.size && d[i + 2] == 0.toByte() && d[i + 3] == 1.toByte()) {
                    codeAt.add(i); starts.add(i + 4); i += 4; continue
                }
            }
            i++
        }
        val result = ArrayList<NalRange>()
        for (k in starts.indices) {
            val end = if (k + 1 < starts.size) codeAt[k + 1] else d.size
            if (end > starts[k]) result.add(NalRange(starts[k], end))
        }
        return result
    }

    private class NalRange(val start: Int, val end: Int)   // [start, end) — start code excluded

    private fun containsNal(d: ByteArray, type: Int): Boolean =
        splitAnnexB(d).any { (d[it.start].toInt() and 0x1F) == type }

    /** Removes SPS/PPS NALs, returning an Annex-B buffer of the remaining NALs (or null if none remain). */
    private fun stripParamSets(d: ByteArray): ByteArray? {
        val out = java.io.ByteArrayOutputStream(d.size)
        for (nal in splitAnnexB(d)) {
            val type = d[nal.start].toInt() and 0x1F
            if (type == NAL_SPS || type == NAL_PPS) continue
            out.write(0); out.write(0); out.write(0); out.write(1)
            out.write(d, nal.start, nal.end - nal.start)
        }
        return if (out.size() == 0) null else out.toByteArray()
    }

    /** MediaExtractor normally returns start-code NALs; if it handed back length-prefixed (AVCC) data, convert it. */
    private fun ensureAnnexB(s: ByteArray): ByteArray {
        val hasStartCode = s.size >= 4 && s[0] == 0.toByte() && s[1] == 0.toByte() &&
                (s[2] == 1.toByte() || (s[2] == 0.toByte() && s[3] == 1.toByte()))
        if (hasStartCode) return s
        val out = java.io.ByteArrayOutputStream(s.size + 16)
        var p = 0
        while (p + 4 <= s.size) {
            val len = ((s[p].toInt() and 0xFF) shl 24) or ((s[p + 1].toInt() and 0xFF) shl 16) or
                    ((s[p + 2].toInt() and 0xFF) shl 8) or (s[p + 3].toInt() and 0xFF)
            p += 4
            if (len <= 0 || p + len > s.size) return s       // not AVCC after all — leave untouched
            out.write(0); out.write(0); out.write(0); out.write(1)
            out.write(s, p, len); p += len
        }
        return out.toByteArray()
    }

    /** Reads the coded picture size from an SPS NAL (starting at the NAL header byte). */
    private fun parseSpsSize(sps: ByteArray): Pair<Int, Int>? = try {
        // Strip emulation-prevention bytes (00 00 03 -> 00 00) to get the raw RBSP.
        val rbsp = java.io.ByteArrayOutputStream()
        var zeros = 0
        for (k in 1 until sps.size) {
            val b = sps[k].toInt() and 0xFF
            if (zeros >= 2 && b == 3) { zeros = 0; continue }
            zeros = if (b == 0) zeros + 1 else 0
            rbsp.write(b)
        }
        val r = BitReader(rbsp.toByteArray())
        val profile = r.bits(8); r.bits(8); r.bits(8)
        r.ue()                                              // seq_parameter_set_id
        var chroma = 1
        if (profile in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            chroma = r.ue()
            if (chroma == 3) r.bits(1)
            r.ue(); r.ue(); r.bits(1)                       // bit depths, qpprime bypass
            if (r.bits(1) == 1) {                           // scaling matrix present
                for (n in 0 until (if (chroma != 3) 8 else 12)) {
                    if (r.bits(1) == 1) {
                        var last = 8; var next = 8
                        repeat(if (n < 6) 16 else 64) {
                            if (next != 0) next = (last + r.se() + 256) % 256
                            if (next != 0) last = next
                        }
                    }
                }
            }
        }
        r.ue()                                              // log2_max_frame_num_minus4
        when (r.ue()) {                                     // pic_order_cnt_type
            0 -> r.ue()
            1 -> { r.bits(1); r.se(); r.se(); repeat(r.ue()) { r.se() } }
        }
        r.ue(); r.bits(1)                                   // max_num_ref_frames, gaps
        val wMbs = r.ue() + 1
        val hMapUnits = r.ue() + 1
        val frameMbsOnly = r.bits(1)
        if (frameMbsOnly == 0) r.bits(1)
        r.bits(1)                                           // direct_8x8_inference
        var cl = 0; var cr = 0; var ct = 0; var cb = 0
        if (r.bits(1) == 1) { cl = r.ue(); cr = r.ue(); ct = r.ue(); cb = r.ue() }
        val cropX = if (chroma == 0 || chroma == 3) 1 else 2
        val cropY = (if (chroma == 1) 2 else 1) * (2 - frameMbsOnly)
        val width = wMbs * 16 - (cl + cr) * cropX
        val height = (2 - frameMbsOnly) * hMapUnits * 16 - (ct + cb) * cropY
        if (width > 0 && height > 0) width to height else null
    } catch (e: Exception) {
        ArenaLogger.w("EventManager: could not parse SPS size", e); null
    }

    private class BitReader(private val d: ByteArray) {
        private var pos = 0
        fun bits(n: Int): Int {
            var v = 0
            repeat(n) {
                if (pos >= d.size * 8) throw IndexOutOfBoundsException()
                v = (v shl 1) or ((d[pos shr 3].toInt() shr (7 - (pos and 7))) and 1)
                pos++
            }
            return v
        }
        fun ue(): Int {
            var zeros = 0
            while (bits(1) == 0) { zeros++; if (zeros > 31) throw IllegalStateException() }
            return if (zeros == 0) 0 else ((1 shl zeros) - 1) + bits(zeros)
        }
        fun se(): Int { val k = ue(); return if (k and 1 == 1) (k + 1) / 2 else -(k / 2) }
    }
}
