package com.moonlight.matrixmessenger

import android.content.Context
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.File

/**
 * One shared player for voice notes and audio files, like WhatsApp:
 *  - playing one message stops any other
 *  - 1x / 1.5x / 2x speed (Android 6+)
 *  - remembers where you stopped in each message
 *  - keeps playing when you leave the chat (Home shows a small player bar)
 */
object VoicePlayer {

    val SPEEDS = floatArrayOf(1f, 1.5f, 2f)
    val speedSupported: Boolean get() = Build.VERSION.SDK_INT >= 23

    private const val PREFS = "matrix_playback"

    private var player: MediaPlayer? = null
    private val handler = Handler(Looper.getMainLooper())

    /** Message currently loaded in the player (playing or paused). */
    var currentId: String? = null
        private set
    /** Who sent the current message, for the out-of-chat player bar. */
    var currentLabel: String = ""
        private set
    var isPlaying = false
        private set
    var speed = 1f
        private set

    /** Remembered positions (ms) for messages that were paused part-way. */
    private val positions = HashMap<String, Int>()

    private val listeners = LinkedHashSet<() -> Unit>()
    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    private fun notifyListeners() { listeners.toList().forEach { it() } }

    private val ticker = object : Runnable {
        override fun run() {
            notifyListeners()
            if (isPlaying) handler.postDelayed(this, 50)
        }
    }

    fun loadSettings(context: Context) {
        speed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat("speed", 1f)
    }

    fun positionMs(id: String): Int =
        if (id == currentId) (try { player?.currentPosition } catch (e: Exception) { null } ?: 0)
        else positions[id] ?: 0

    fun durationMs(id: String): Int =
        if (id == currentId) (try { player?.duration } catch (e: Exception) { null } ?: 0) else 0

    fun hasProgress(id: String): Boolean = id == currentId || (positions[id] ?: 0) > 0

    /** Starts (or resumes) [id] from [file]. */
    fun play(context: Context, id: String, file: File, label: String) {
        if (id == currentId && player != null) {
            resume()
            return
        }
        stopCurrent(remember = true)
        try {
            val p = MediaPlayer()
            p.setDataSource(file.absolutePath)
            p.prepare()
            val startAt = positions[id] ?: 0
            if (startAt in 1 until p.duration - 300) p.seekTo(startAt)
            p.setOnCompletionListener {
                positions.remove(id)
                isPlaying = false
                stopCurrent(remember = false)
            }
            player = p
            currentId = id
            currentLabel = label
            applySpeed(p)
            p.start()
            isPlaying = true
            handler.removeCallbacks(ticker)
            handler.post(ticker)
        } catch (e: Exception) {
            stopCurrent(remember = false)
            throw e
        }
    }

    fun pause() {
        val p = player ?: return
        try { p.pause() } catch (e: Exception) { }
        isPlaying = false
        currentId?.let { positions[it] = p.currentPosition }
        notifyListeners()
    }

    fun resume() {
        val p = player ?: return
        try {
            applySpeed(p)
            p.start()
            isPlaying = true
            handler.removeCallbacks(ticker)
            handler.post(ticker)
        } catch (e: Exception) { }
    }

    fun toggle(context: Context, id: String, file: File, label: String) {
        if (id == currentId && isPlaying) pause() else play(context, id, file, label)
    }

    /** Seeks message [id] to [fraction] (0..1) of its length. */
    fun seek(id: String, fraction: Float, knownDurationMs: Long) {
        if (id == currentId && player != null) {
            val p = player!!
            p.seekTo((p.duration * fraction).toInt())
        } else {
            positions[id] = (knownDurationMs * fraction).toInt()
        }
        notifyListeners()
    }

    /** Cycles 1x -> 1.5x -> 2x and remembers it for next time. */
    fun cycleSpeed(context: Context): Float {
        val i = SPEEDS.indexOfFirst { it == speed }
        speed = SPEEDS[(i + 1) % SPEEDS.size]
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putFloat("speed", speed).apply()
        player?.let { if (isPlaying) applySpeed(it) }
        notifyListeners()
        return speed
    }

    private fun applySpeed(p: MediaPlayer) {
        if (Build.VERSION.SDK_INT >= 23) {
            try {
                p.playbackParams = (p.playbackParams ?: PlaybackParams()).setSpeed(speed)
            } catch (e: Exception) { }
        }
    }

    /** Stops playback entirely (the close button on the player bar). */
    fun stop() = stopCurrent(remember = true)

    private fun stopCurrent(remember: Boolean) {
        val p = player
        val id = currentId
        if (p != null && id != null && remember) {
            try { positions[id] = p.currentPosition } catch (e: Exception) { }
        }
        try { p?.release() } catch (e: Exception) { }
        player = null
        currentId = null
        isPlaying = false
        handler.removeCallbacks(ticker)
        notifyListeners()
    }

    fun speedLabel(s: Float = speed): String = when (s) {
        1f -> "1×"
        1.5f -> "1.5×"
        2f -> "2×"
        else -> "${s}×"
    }
}
