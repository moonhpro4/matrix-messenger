package com.moonlight.matrixmessenger

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.File
import java.nio.ByteBuffer

/**
 * Records voice notes like WhatsApp: pause and resume while recording,
 * listen to the draft before sending, and a live waveform.
 *
 * Each stretch between pauses is recorded to its own small file; when the
 * person pauses or sends, the pieces are joined into one .m4a file.
 * Loudness is sampled every [SAMPLE_MS] for the waveform.
 */
class VoiceRecorder(private val context: Context) {

    companion object {
        private const val SAMPLE_MS = 60L
    }

    private var recorder: MediaRecorder? = null
    private val segments = mutableListOf<File>()
    private var currentSegment: File? = null
    private var segmentStartedAt = 0L
    private var recordedBeforeSegmentMs = 0L

    /** Loudness samples, 0..1, one per [SAMPLE_MS]. */
    val amplitudes = mutableListOf<Float>()

    var isRecording = false
        private set
    var isPaused = false
        private set

    private val handler = Handler(Looper.getMainLooper())
    var onTick: ((elapsedMs: Long, level: Float) -> Unit)? = null

    private val sampler = object : Runnable {
        override fun run() {
            val r = recorder ?: return
            val level = try { (r.maxAmplitude / 22000f).coerceIn(0f, 1f) } catch (e: Exception) { 0f }
            amplitudes.add(level)
            onTick?.invoke(elapsedMs(), level)
            handler.postDelayed(this, SAMPLE_MS)
        }
    }

    fun elapsedMs(): Long =
        recordedBeforeSegmentMs + if (recorder != null) System.currentTimeMillis() - segmentStartedAt else 0L

    fun start() {
        segments.clear()
        amplitudes.clear()
        recordedBeforeSegmentMs = 0
        isPaused = false
        startSegment()
        isRecording = true
    }

    private fun startSegment() {
        val file = File.createTempFile("voiceseg", ".m4a", context.cacheDir)
        @Suppress("DEPRECATION")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(44100)
            r.setAudioEncodingBitRate(64000)
            r.setOutputFile(file.absolutePath)
            r.prepare()
            r.start()
        } catch (e: Exception) {
            r.release()
            file.delete()
            throw e
        }
        recorder = r
        currentSegment = file
        segmentStartedAt = System.currentTimeMillis()
        handler.removeCallbacks(sampler)
        handler.postDelayed(sampler, SAMPLE_MS)
    }

    /** Ends the current stretch; returns false if it was too short to keep. */
    private fun stopSegment() {
        handler.removeCallbacks(sampler)
        val r = recorder ?: return
        val file = currentSegment
        recorder = null
        currentSegment = null
        recordedBeforeSegmentMs += System.currentTimeMillis() - segmentStartedAt
        val ok = try { r.stop(); true } catch (e: Exception) { false } // too short to hold any audio
        r.release()
        if (file != null) {
            if (ok && file.length() > 0) segments.add(file) else file.delete()
        }
    }

    fun pause() {
        if (!isRecording || isPaused) return
        stopSegment()
        isPaused = true
    }

    fun resume() {
        if (!isRecording || !isPaused) return
        startSegment()
        isPaused = false
    }

    /** The recording so far as one playable file (for the draft preview). */
    fun draft(): File? {
        if (segments.isEmpty()) return null
        val out = File(context.cacheDir, "voice_draft.m4a")
        out.delete()
        return if (merge(segments, out)) out else null
    }

    data class Result(val file: File, val durationMs: Long, val waveform: ByteArray)

    /** Stops and returns the finished voice note, or null if nothing usable was recorded. */
    fun finish(): Result? {
        if (!isRecording) return null
        if (!isPaused) stopSegment()
        isRecording = false
        isPaused = false
        if (segments.isEmpty()) return null
        val out = File.createTempFile("voice", ".m4a", context.cacheDir)
        val merged = merge(segments, out)
        segments.forEach { it.delete() }
        segments.clear()
        if (!merged) { out.delete(); return null }
        val duration = readDuration(out).takeIf { it > 0 } ?: recordedBeforeSegmentMs
        return Result(out, duration, waveformBars(amplitudes))
    }

    fun cancel() {
        handler.removeCallbacks(sampler)
        recorder?.let { r ->
            try { r.stop() } catch (e: Exception) { }
            r.release()
        }
        recorder = null
        currentSegment?.delete()
        currentSegment = null
        segments.forEach { it.delete() }
        segments.clear()
        isRecording = false
        isPaused = false
        File(context.cacheDir, "voice_draft.m4a").delete()
    }

    private fun readDuration(file: File): Long = try {
        val mmr = MediaMetadataRetriever()
        mmr.setDataSource(file.absolutePath)
        val d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        mmr.release()
        d
    } catch (e: Exception) {
        0L
    }

    /** Joins AAC .m4a pieces into one file without re-encoding. */
    private fun merge(parts: List<File>, out: File): Boolean {
        if (parts.size == 1) {
            parts[0].copyTo(out, overwrite = true)
            return true
        }
        var muxer: MediaMuxer? = null
        return try {
            muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var track = -1
            var timeOffsetUs = 0L
            val buffer = ByteBuffer.allocate(256 * 1024)
            val info = MediaCodec.BufferInfo()
            for (part in parts) {
                val ex = MediaExtractor()
                ex.setDataSource(part.absolutePath)
                val audioIndex = (0 until ex.trackCount).firstOrNull {
                    ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                }
                if (audioIndex == null) { ex.release(); continue }
                ex.selectTrack(audioIndex)
                if (track == -1) {
                    track = muxer.addTrack(ex.getTrackFormat(audioIndex))
                    muxer.start()
                }
                var lastUs = 0L
                while (true) {
                    buffer.clear()
                    val size = ex.readSampleData(buffer, 0)
                    if (size < 0) break
                    info.offset = 0
                    info.size = size
                    info.presentationTimeUs = timeOffsetUs + ex.sampleTime
                    @Suppress("WrongConstant")
                    info.flags = ex.sampleFlags
                    muxer.writeSampleData(track, buffer, info)
                    lastUs = ex.sampleTime
                    ex.advance()
                }
                timeOffsetUs += lastUs + 23_000 // one AAC frame gap so timestamps keep increasing
                ex.release()
            }
            if (track == -1) return false
            muxer.stop()
            true
        } catch (e: Exception) {
            false
        } finally {
            try { muxer?.release() } catch (e: Exception) { }
        }
    }

    /** Shrinks the loudness samples to a fixed number of bars, 0..255. */
    private fun waveformBars(samples: List<Float>, bars: Int = MessageContent.WAVEFORM_BARS): ByteArray {
        if (samples.isEmpty()) return ByteArray(bars) { 20 }
        return ByteArray(bars) { i ->
            val from = i * samples.size / bars
            val to = maxOf(from + 1, (i + 1) * samples.size / bars).coerceAtMost(samples.size)
            val peak = samples.subList(from.coerceAtMost(samples.size - 1), to).maxOrNull() ?: 0f
            // A gentle curve so quiet speech still shows up.
            (Math.sqrt(peak.toDouble()) * 255).toInt().coerceIn(12, 255).toByte()
        }
    }
}
