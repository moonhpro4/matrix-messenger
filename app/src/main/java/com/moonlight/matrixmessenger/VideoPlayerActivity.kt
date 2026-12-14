package com.moonlight.matrixmessenger

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import java.io.File

class VideoPlayerActivity : AppCompatActivity() {

    companion object {
        fun open(context: Context, file: File, title: String, mime: String) {
            context.startActivity(Intent(context, VideoPlayerActivity::class.java)
                .putExtra("path", file.path)
                .putExtra("title", title)
                .putExtra("mime", mime))
        }

        private val SPEEDS = floatArrayOf(1f, 1.25f, 1.5f, 2f, 0.5f, 0.75f)
    }

    private var player: ExoPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var controls: View
    private lateinit var playPause: ImageButton
    private lateinit var seekBar: SeekBar
    private lateinit var positionText: TextView
    private lateinit var durationText: TextView
    private lateinit var speedButton: TextView
    private var dragging = false
    private var speedIndex = 0
    private var resumeAt = 0L
    private var playWhenReady = true

    private val tick = object : Runnable {
        override fun run() {
            updateProgress()
            handler.postDelayed(this, 250)
        }
    }
    private val hideControls = Runnable { if (player?.isPlaying == true) controls.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_video_player)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        resumeAt = savedInstanceState?.getLong("position") ?: 0L
        playWhenReady = savedInstanceState?.getBoolean("playing") ?: true

        controls = findViewById(R.id.controls)
        playPause = findViewById(R.id.playPause)
        seekBar = findViewById(R.id.seekBar)
        positionText = findViewById(R.id.positionText)
        durationText = findViewById(R.id.durationText)
        speedButton = findViewById(R.id.speedButton)
        findViewById<TextView>(R.id.titleText).text = intent.getStringExtra("title") ?: "Video"

        findViewById<View>(R.id.closeButton).setOnClickListener { finish() }
        findViewById<View>(R.id.root).setOnClickListener { toggleControls() }
        controls.setOnClickListener { toggleControls() }
        playPause.setOnClickListener {
            val p = player ?: return@setOnClickListener
            if (p.playbackState == Player.STATE_ENDED) p.seekTo(0)
            p.playWhenReady = !p.isPlaying
            showControls()
        }
        speedButton.setOnClickListener {
            speedIndex = (speedIndex + 1) % SPEEDS.size
            player?.setPlaybackSpeed(SPEEDS[speedIndex])
            speedButton.text = formatSpeed(SPEEDS[speedIndex])
            showControls()
        }
        findViewById<View>(R.id.rotateButton).setOnClickListener {
            val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        findViewById<View>(R.id.openWithButton).setOnClickListener { openElsewhere() }
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) positionText.text = formatTime(positionFor(progress))
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { dragging = true; handler.removeCallbacks(hideControls) }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                dragging = false
                player?.seekTo(positionFor(seekBar.progress))
                showControls()
            }
        })
    }

    override fun onStart() {
        super.onStart()
        val path = intent.getStringExtra("path")
        if (path == null || !File(path).exists()) {
            showError("This video isn't on your phone any more.")
            return
        }
        VoicePlayer.stop()
        // Prefer the phone's own decoders, fall back to software ones where they exist.
        val renderers = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
        val p = ExoPlayer.Builder(this, renderers).build()
        player = p
        findViewById<PlayerView>(R.id.playerView).player = p
        p.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playPause.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
                if (isPlaying) scheduleHide() else showControls(autoHide = false)
            }
            override fun onPlaybackStateChanged(state: Int) {
                findViewById<View>(R.id.buffering).visibility =
                    if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                if (state == Player.STATE_READY) updateProgress()
                if (state == Player.STATE_ENDED) showControls(autoHide = false)
            }
            override fun onPlayerError(error: PlaybackException) {
                showError("This video's format can't be played on this phone.")
            }
        })
        p.setMediaItem(MediaItem.fromUri(Uri.fromFile(File(path))))
        p.setPlaybackSpeed(SPEEDS[speedIndex])
        p.prepare()
        if (resumeAt > 0) p.seekTo(resumeAt)
        p.playWhenReady = playWhenReady
        handler.post(tick)
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(tick)
        handler.removeCallbacks(hideControls)
        player?.let {
            resumeAt = it.currentPosition
            playWhenReady = it.playWhenReady
            it.release()
        }
        player = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong("position", player?.currentPosition ?: resumeAt)
        outState.putBoolean("playing", player?.playWhenReady ?: playWhenReady)
    }

    private fun positionFor(progress: Int): Long {
        val d = player?.duration ?: 0L
        return if (d > 0) d * progress / 1000 else 0L
    }

    private fun updateProgress() {
        val p = player ?: return
        val d = p.duration
        if (d > 0) {
            durationText.text = formatTime(d)
            if (!dragging) {
                seekBar.progress = (p.currentPosition * 1000 / d).toInt()
                seekBar.secondaryProgress = (p.bufferedPosition * 1000 / d).toInt()
                positionText.text = formatTime(p.currentPosition)
            }
        }
    }

    private fun toggleControls() {
        if (controls.visibility == View.VISIBLE && player?.isPlaying == true) {
            controls.visibility = View.GONE
        } else {
            showControls()
        }
    }

    private fun showControls(autoHide: Boolean = true) {
        controls.visibility = View.VISIBLE
        handler.removeCallbacks(hideControls)
        if (autoHide) scheduleHide()
    }

    private fun scheduleHide() {
        handler.removeCallbacks(hideControls)
        handler.postDelayed(hideControls, 3000)
    }

    private fun showError(message: String) {
        controls.visibility = View.GONE
        findViewById<View>(R.id.buffering).visibility = View.GONE
        findViewById<View>(R.id.errorBox).visibility = View.VISIBLE
        findViewById<TextView>(R.id.errorText).text = message
        findViewById<View>(R.id.root).setOnClickListener(null)
    }

    private fun openElsewhere() {
        val path = intent.getStringExtra("path") ?: return
        val file = File(path)
        if (!file.exists() || !LocalMedia.open(this, file, intent.getStringExtra("mime") ?: "video/*")) {
            Toast.makeText(this, "No other app on this phone can open this video", Toast.LENGTH_SHORT).show()
        }
    }

    private fun formatTime(ms: Long) : String {
        val s = (ms / 1000).coerceAtLeast(0)
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60)
        else "%d:%02d".format(s / 60, s % 60)
    }

    private fun formatSpeed(v: Float) =
        (if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString()) + "x"
}
