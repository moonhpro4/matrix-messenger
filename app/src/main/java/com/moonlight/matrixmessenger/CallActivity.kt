package com.moonlight.matrixmessenger

import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.webrtc.*
import java.util.concurrent.ConcurrentHashMap

class CallActivity : AppCompatActivity() {

    private lateinit var eglBase: EglBase
    private lateinit var peerConnectionFactory: PeerConnectionFactory
    private lateinit var peerConnection: PeerConnection
    private lateinit var audioManager: AudioManager

    private var localAudioTrack: AudioTrack? = null
    private var localVideoTrack: VideoTrack? = null
    private var cameraCapturer: CameraVideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null

    private var micEnabled = true
    private var cameraEnabled = false // starts false for a voice-only call
    private var speakerOn = true

    private var ringtonePlayer: MediaPlayer? = null
    private var callingSoundPlayer: MediaPlayer? = null

    private lateinit var remoteVideoView: SurfaceViewRenderer
    private lateinit var localVideoView: SurfaceViewRenderer
    private lateinit var muteButton: ImageButton
    private lateinit var cameraToggleButton: ImageButton
    private lateinit var switchCameraButton: ImageButton
    private var usingFrontCamera = true
    private val iceSender = java.util.concurrent.Executors.newSingleThreadExecutor()
    private lateinit var speakerToggleButton: ImageButton
    private lateinit var hangUpButton: ImageButton
    private lateinit var callStatusText: TextView

    private lateinit var otherUsername: String
    private lateinit var currentUsername: String
    private var isIncomingCall = false
    private val callService = CallService(CloudflareKvClient())

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val seenRemoteIceCandidates = ConcurrentHashMap.newKeySet<String>()
    private var signalingActive = true
    private var signalingStarted = false
    @Volatile private var remoteDescriptionSet = false
    private var markedAnswered = false

    // caller/callee, in the sense CallService's KV keys use
    private val callerUsername: String get() = if (isIncomingCall) otherUsername else currentUsername
    private val calleeUsername: String get() = if (isIncomingCall) currentUsername else otherUsername

    private var videoTransceiver: RtpTransceiver? = null

    companion object {
        // So the background service doesn't ring again while this screen is up.
        @Volatile var isOpen = false

        private val ICE_SERVERS = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_call)
        isOpen = true
        CallNotifications.stopRinging(this)
        // Ring over the lock screen and turn the screen on, like a phone call.
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }

        currentUsername = intent.getStringExtra("username") ?: "unknown"
        otherUsername = intent.getStringExtra("otherUsername") ?: "unknown"
        val startAsVideo = intent.getBooleanExtra("startAsVideo", false)
        isIncomingCall = intent.getBooleanExtra("isIncoming", false)
        cameraEnabled = startAsVideo

        // Calls need the microphone (and camera for video): ask now if we can't use them yet.
        val needed = listOfNotNull(
            android.Manifest.permission.RECORD_AUDIO,
            if (startAsVideo) android.Manifest.permission.CAMERA else null
        ).filter { androidx.core.content.ContextCompat.checkSelfPermission(this, it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (needed.isNotEmpty()) androidx.core.app.ActivityCompat.requestPermissions(this, needed.toTypedArray(), 77)

        bindViews()
        if (!initWebRtc()) {
            finish()
            return
        }
        setUpLocalAudio()
        if (startAsVideo) {
            enableCamera()
        } else {
            localVideoView.visibility = android.view.View.INVISIBLE
            showCameraButton(false)
        }
        wireButtonListeners()
        showToggle(muteButton, micEnabled, "Microphone")
        showToggle(speakerToggleButton, speakerOn, "Speaker")

        if (isIncomingCall) {
            callStatusText.text = "${Avatars.displayName(otherUsername)} is calling..."
            pollForCallerHangUp()
            if (intent.getBooleanExtra("autoAnswer", false)) {
                acceptIncoming()
            } else {
                // Ring until they answer or decline.
                playRingtone()
                findViewById<android.view.View>(R.id.callControls).visibility = android.view.View.GONE
                findViewById<android.view.View>(R.id.incomingControls).visibility = android.view.View.VISIBLE
                findViewById<android.view.View>(R.id.acceptButton).setOnClickListener { acceptIncoming() }
                findViewById<android.view.View>(R.id.declineButton).setOnClickListener { declineIncoming() }
            }
        } else {
            callStatusText.text = "Calling $otherUsername..."
            playCallingSound()
            pollForCalleeResponse()
            startCallerSignaling()
        }

        pollForRemoteIceCandidates()
    }

    private fun bindViews() {
        remoteVideoView = findViewById(R.id.remoteVideoView)
        localVideoView = findViewById(R.id.localVideoView)
        muteButton = findViewById(R.id.muteButton)
        cameraToggleButton = findViewById(R.id.cameraToggleButton)
        switchCameraButton = findViewById(R.id.switchCameraButton)
        speakerToggleButton = findViewById(R.id.speakerToggleButton)
        hangUpButton = findViewById(R.id.hangUpButton)
        callStatusText = findViewById(R.id.callStatusText)
    }

    private fun initWebRtc(): Boolean {
        eglBase = EglBase.create()

        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(applicationContext)
                .createInitializationOptions()
        )

        peerConnectionFactory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
            .createPeerConnectionFactory()

        remoteVideoView.init(eglBase.eglBaseContext, null)
        localVideoView.init(eglBase.eglBaseContext, null)
        // Two video surfaces overlap: keep your small preview above the other person's video,
        // otherwise once both cameras are on Android can draw one over the other and hide it.
        localVideoView.setZOrderMediaOverlay(true)
        localVideoView.setMirror(true)

        // Includes the TURN relay when our server has one.
        TurnConfig.ensure()
        val rtcConfig = PeerConnection.RTCConfiguration(TurnConfig.servers()).apply {
            // Browsers only speak Unified Plan, so calls with the web need it too.
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }

        val newPeerConnection = peerConnectionFactory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate == null) return
                val json = """{"sdpMid":"${candidate.sdpMid}","sdpMLineIndex":${candidate.sdpMLineIndex},"candidate":"${candidate.sdp.replace("\"", "\\\"")}"}"""
                // One at a time, in order: sent in parallel they overwrite each other on the server,
                // and the other side never learns how to reach us (e.g. through the relay).
                try { iceSender.execute { try { callService.addIceCandidate(otherUsername, currentUsername, json) } catch (e: Exception) { } } } catch (e: java.util.concurrent.RejectedExecutionException) { }
            }

            override fun onAddStream(stream: MediaStream?) {
                runOnUiThread {
                    stream?.videoTracks?.firstOrNull()?.addSink(remoteVideoView)
                    // Audio plays automatically once the track is added - no explicit sink needed.
                }
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                runOnUiThread {
                    if (newState == PeerConnection.PeerConnectionState.CONNECTED) {
                        callStatusText.text = "Connected"
                        stopAllCallSounds()
                        // Tell the caller we picked up.
                        if (isIncomingCall && !markedAnswered) {
                            markedAnswered = true
                            Thread { try { callService.answerCall(currentUsername) } catch (e: Exception) {} }.start()
                        }
                    }
                }
            }

            override fun onIceConnectionChange(p0: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(p0: Boolean) {}
            override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
            override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
            override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                // Unified Plan delivers the other side's video here (onAddStream may not fire).
                val track = receiver?.track()
                if (track is VideoTrack) runOnUiThread { track.addSink(remoteVideoView) }
            }
            override fun onRemoveStream(p0: MediaStream?) {}
            override fun onDataChannel(p0: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
        })

        if (newPeerConnection == null) {
            Toast.makeText(this, "Couldn't start the call - please try again", Toast.LENGTH_LONG).show()
            return false
        }
        peerConnection = newPeerConnection
        return true
    }

    private fun setUpLocalAudio() {
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        audioManager.isSpeakerphoneOn = speakerOn

        val audioConstraints = MediaConstraints()
        val audioSource = peerConnectionFactory.createAudioSource(audioConstraints)
        localAudioTrack = peerConnectionFactory.createAudioTrack("audio0", audioSource)
        localAudioTrack?.setEnabled(micEnabled)
        peerConnection.addTrack(localAudioTrack)
        // The caller always offers video too, so either side can turn the camera on mid-call.
        if (!isIncomingCall) {
            videoTransceiver = peerConnection.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV)
            )
        }
    }

    private fun startCallerSignaling() {
        if (!signalingStarted) {
            signalingStarted = true
            // A new call: clear any answer and candidates left over from an old one, then offer.
            Thread {
                try { callService.clearSignaling(currentUsername, otherUsername) } catch (e: Exception) {}
                runOnUiThread { if (signalingActive) createAndSendOffer() }
            }.start()
        } else {
            createAndSendOffer()
        }
    }

    private fun createAndSendOffer() {
        val sdpConstraints = MediaConstraints()
        peerConnection.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(desc: SessionDescription?) {
                if (desc == null) return
                peerConnection.setLocalDescription(SimpleSdpObserver(), desc)
                Thread { callService.sendOffer(otherUsername, desc.description) }.start()
                pollForAnswer()
            }
        }, sdpConstraints)
    }

    private fun pollForAnswer() {
        Thread {
            var answer: String? = null
            while (signalingActive && answer == null) {
                answer = callService.getAnswer(currentUsername)
                if (answer == null) Thread.sleep(2000)
            }
            if (answer != null && signalingActive) {
                val desc = SessionDescription(SessionDescription.Type.ANSWER, answer)
                runOnUiThread {
                    peerConnection.setRemoteDescription(object : SimpleSdpObserver() {
                        override fun onSetSuccess() { remoteDescriptionSet = true }
                    }, desc)
                }
            }
        }.start()
    }

    private fun startAnswererSignaling() {
        signalingStarted = true
        Thread {
            var offer: String? = null
            while (signalingActive && offer == null) {
                offer = callService.getOffer(currentUsername)
                if (offer == null) Thread.sleep(2000)
            }
            if (offer != null && signalingActive) {
                val desc = SessionDescription(SessionDescription.Type.OFFER, offer)
                runOnUiThread {
                    peerConnection.setRemoteDescription(object : SimpleSdpObserver() {
                        override fun onSetSuccess() {
                            remoteDescriptionSet = true
                            // Be ready to send video back on the video line the caller offered.
                            runOnUiThread { adoptVideoTransceiver() }
                            val sdpConstraints = MediaConstraints()
                            peerConnection.createAnswer(object : SimpleSdpObserver() {
                                override fun onCreateSuccess(answerDesc: SessionDescription?) {
                                    if (answerDesc == null) return
                                    peerConnection.setLocalDescription(SimpleSdpObserver(), answerDesc)
                                    Thread { callService.sendAnswer(otherUsername, answerDesc.description) }.start()
                                }
                            }, sdpConstraints)
                        }
                    }, desc)
                }
            }
        }.start()
    }

    private fun pollForRemoteIceCandidates() {
        Thread {
            while (signalingActive) {
                val candidates = callService.getIceCandidates(currentUsername, otherUsername)
                candidates.forEach { json ->
                    // Too early: candidates can only be added after the offer/answer is applied.
                    // Leave them unseen so the next poll tries again.
                    if (!remoteDescriptionSet) return@forEach
                    if (seenRemoteIceCandidates.add(json)) {
                        try {
                            val map = SimpleJson.parseObject(json)
                            val candidate = IceCandidate(
                                map["sdpMid"] as String,
                                (map["sdpMLineIndex"] as String).toInt(),
                                map["candidate"] as String
                            )
                            runOnUiThread { peerConnection.addIceCandidate(candidate) }
                        } catch (e: Exception) {
                            // malformed candidate - skip it rather than crash the call
                        }
                    }
                }
                Thread.sleep(2000)
            }
        }.start()
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(p0: String?) {}
        override fun onSetFailure(p0: String?) {}
    }

    private fun playRingtone() {
        stopAllCallSounds()

        // Resolved dynamically from RingtoneService's single shared list -
        // can never drift out of sync with RingtoneSettingsActivity's copy.
        val builtInResIds = RingtoneService.BUILT_IN_RINGTONES.map { (_, resFileName) ->
            resources.getIdentifier(resFileName, "raw", packageName)
        }

        // Toy mode or Custom theme: its own ringtone instead of the chosen one.
        CallSounds.ringtonePlayer(this)?.let { p ->
            ringtonePlayer = p.apply { isLooping = true; start() }
            return
        }

        val ringtoneService = RingtoneService(CloudflareKvClient())
        Thread {
            val selectedId = ringtoneService.getSelectedRingtoneId(currentUsername)

            when {
                selectedId == null -> {
                    runOnUiThread { playBuiltInRingtone(builtInResIds[0]) }
                }
                selectedId.startsWith("builtin:") -> {
                    val index = selectedId.removePrefix("builtin:").toIntOrNull()
                    val resId = if (index != null && index in builtInResIds.indices) builtInResIds[index] else builtInResIds[0]
                    runOnUiThread { playBuiltInRingtone(resId) }
                }
                else -> {
                    val customAudio = ringtoneService.getCustomRingtoneAudio(currentUsername, selectedId)
                    runOnUiThread {
                        if (customAudio != null) {
                            try {
                                val tempFile = java.io.File.createTempFile("ringtone", ".mp3", cacheDir)
                                tempFile.writeBytes(customAudio)
                                ringtonePlayer = MediaPlayer().apply {
                                    setDataSource(tempFile.absolutePath)
                                    isLooping = true
                                    prepare()
                                    start()
                                }
                            } catch (e: Exception) {
                                playBuiltInRingtone(builtInResIds[0])
                            }
                        } else {
                            playBuiltInRingtone(builtInResIds[0])
                        }
                    }
                }
            }
        }.start()
    }

    private fun playBuiltInRingtone(resId: Int) {
        ringtonePlayer = MediaPlayer.create(this, resId)?.apply {
            isLooping = true
            start()
        }
    }

    private fun playCallingSound() {
        stopAllCallSounds()
        callingSoundPlayer = CallSounds.callingPlayer(this)?.apply {
            isLooping = true
            start()
        }
    }

    private fun playHangUpSound() {
        stopAllCallSounds()
        MediaPlayer.create(this, R.raw.hang_up)?.apply {
            setOnCompletionListener { it.release() }
            start()
        }
    }

    private fun stopAllCallSounds() {
        ringtonePlayer?.stop(); ringtonePlayer?.release(); ringtonePlayer = null
        callingSoundPlayer?.stop(); callingSoundPlayer?.release(); callingSoundPlayer = null
    }

    private fun acceptIncoming() {
        stopAllCallSounds()
        findViewById<android.view.View>(R.id.incomingControls).visibility = android.view.View.GONE
        findViewById<android.view.View>(R.id.callControls).visibility = android.view.View.VISIBLE
        callStatusText.text = "Connecting..."
        if (!markedAnswered) {
            markedAnswered = true
            Thread { try { callService.answerCall(currentUsername) } catch (e: Exception) {} }.start()
        }
        startAnswererSignaling()
    }

    private fun declineIncoming() {
        signalingActive = false
        stopAllCallSounds()
        Thread { try { callService.declineCall(currentUsername) } catch (e: Exception) {} }.start()
        finish()
    }

    // On an incoming call: notice when the caller hangs up or gives up.
    private fun pollForCallerHangUp() {
        val poll = object : Runnable {
            override fun run() {
                if (!signalingActive) return
                Thread {
                    val status = try { callService.checkCallStatus(currentUsername) } catch (e: Exception) { null }
                    runOnUiThread {
                        when (status?.status) {
                            CallStatus.ENDED, CallStatus.MISSED, CallStatus.DECLINED -> {
                                signalingActive = false
                                playHangUpSound()
                                callStatusText.text = "Call ended"
                                handler.postDelayed({ finish() }, 1500)
                            }
                            else -> handler.postDelayed(this, 3000)
                        }
                    }
                }.start()
            }
        }
        handler.postDelayed(poll, 3000)
    }

    private fun pollForCalleeResponse() {
        val pollRunnable = object : Runnable {
            override fun run() {
                Thread {
                    val status = callService.checkCallStatus(otherUsername)
                    runOnUiThread {
                        when (status?.status) {
                            CallStatus.ANSWERED -> {
                                stopAllCallSounds()
                                // Picked up; "Connected" shows once audio and video actually link.
                                if (peerConnection.connectionState() != PeerConnection.PeerConnectionState.CONNECTED) {
                                    callStatusText.text = "Connecting..."
                                }
                            }
                            CallStatus.DECLINED, CallStatus.MISSED, CallStatus.ENDED -> {
                                playHangUpSound()
                                callStatusText.text = "Call ended"
                                handler.postDelayed({ finish() }, 1500)
                            }
                            else -> handler.postDelayed(this, 3000)
                        }
                    }
                }.start()
            }
        }
        handler.postDelayed(pollRunnable, 3000)
    }

    private fun toggleMute() {
        micEnabled = !micEnabled
        localAudioTrack?.setEnabled(micEnabled)
        showToggle(muteButton, micEnabled, "Microphone")
    }

    private fun toggleCamera() {
        if (cameraEnabled) { disableCamera(); return }
        if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            androidx.core.app.ActivityCompat.requestPermissions(this, arrayOf(android.Manifest.permission.CAMERA), 78)
            return
        }
        enableCamera()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 78 && grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) enableCamera()
    }

    private fun enableCamera() {
        val cameraEnumerator = Camera2Enumerator(this)
        val frontCameraName = cameraEnumerator.deviceNames.firstOrNull { cameraEnumerator.isFrontFacing(it) }
            ?: cameraEnumerator.deviceNames.firstOrNull()

        if (frontCameraName == null) {
            callStatusText.text = "No camera available"
            return
        }

        cameraCapturer = cameraEnumerator.createCapturer(frontCameraName, null)
        usingFrontCamera = cameraEnumerator.isFrontFacing(frontCameraName)
        localVideoView.setMirror(usingFrontCamera)
        // The flip button only shows when this phone has both a front and a back camera.
        val names = cameraEnumerator.deviceNames
        val hasBoth = names.any { cameraEnumerator.isFrontFacing(it) } && names.any { cameraEnumerator.isBackFacing(it) }
        switchCameraButton.visibility = if (hasBoth) android.view.View.VISIBLE else android.view.View.GONE

        val newVideoSource = peerConnectionFactory.createVideoSource(false)
        videoSource = newVideoSource

        surfaceTextureHelper = SurfaceTextureHelper.create("CaptureThread", eglBase.eglBaseContext)
        cameraCapturer?.initialize(surfaceTextureHelper, this, newVideoSource.capturerObserver)
        cameraCapturer?.startCapture(1280, 720, 30)

        localVideoTrack = peerConnectionFactory.createVideoTrack("video0", newVideoSource)
        localVideoTrack?.addSink(localVideoView)
        localVideoTrack?.setEnabled(true)
        localVideoView.visibility = android.view.View.VISIBLE
        val transceiver = videoTransceiver
        if (transceiver != null) {
            // No renegotiation needed: just start sending on the existing video line.
            transceiver.sender.setTrack(localVideoTrack, false)
            cameraEnabled = true
            showCameraButton(true)
            return
        }
        if (isIncomingCall) {
            // Answering: the camera joins the caller's video line once we have their offer.
            if (remoteDescriptionSet) Toast.makeText(this, "The other person needs to update Matrix to see your camera", Toast.LENGTH_LONG).show()
            cameraEnabled = true
            showCameraButton(true)
            return
        }
        peerConnection.addTrack(localVideoTrack)

        cameraEnabled = true
        showCameraButton(true)

        // Adding a track after the initial offer/answer requires renegotiating -
        // re-running the signaling exchange so the other side receives this video.
        // (Only once a call is under way: at the start the first offer already includes it.)
        if (::peerConnection.isInitialized && signalingStarted) {
            if (isIncomingCall) startAnswererSignaling() else startCallerSignaling()
        }
    }

    // Every on/off button: white = on, black = off.
    private fun showToggle(button: ImageButton, on: Boolean, what: String) {
        button.alpha = 1.0f
        button.setBackgroundColor(if (on) android.graphics.Color.WHITE else android.graphics.Color.BLACK)
        button.imageTintList = android.content.res.ColorStateList.valueOf(
            if (on) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        )
        button.contentDescription = if (on) "$what is on, tap to turn off" else "$what is off, tap to turn on"
    }

    private fun showCameraButton(on: Boolean) = showToggle(cameraToggleButton, on, "Camera")

    // Front <-> back camera, without interrupting the call.
    private fun switchCamera() {
        val capturer = cameraCapturer ?: return
        val enumerator = Camera2Enumerator(this)
        val target = enumerator.deviceNames.firstOrNull {
            if (usingFrontCamera) enumerator.isBackFacing(it) else enumerator.isFrontFacing(it)
        } ?: return
        switchCameraButton.isEnabled = false
        capturer.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(isFrontCamera: Boolean) {
                runOnUiThread {
                    usingFrontCamera = isFrontCamera
                    localVideoView.setMirror(isFrontCamera)
                    switchCameraButton.isEnabled = true
                }
            }
            override fun onCameraSwitchError(error: String?) {
                runOnUiThread {
                    switchCameraButton.isEnabled = true
                    Toast.makeText(this@CallActivity, "Couldn't switch camera", Toast.LENGTH_SHORT).show()
                }
            }
        }, target)
    }

    private fun disableCamera() {
        if (::switchCameraButton.isInitialized) switchCameraButton.visibility = android.view.View.GONE
        videoTransceiver?.sender?.setTrack(null, false)
        try { cameraCapturer?.stopCapture() } catch (e: Exception) { }
        cameraCapturer?.dispose()
        cameraCapturer = null
        if (::localVideoView.isInitialized) localVideoView.visibility = android.view.View.INVISIBLE
        localVideoTrack?.setEnabled(false)
        localVideoTrack = null
        surfaceTextureHelper?.dispose()
        surfaceTextureHelper = null

        cameraEnabled = false
        showCameraButton(false)
    }

    private fun toggleSpeaker() {
        speakerOn = !speakerOn
        audioManager.isSpeakerphoneOn = speakerOn
        showToggle(speakerToggleButton, speakerOn, "Speaker")
    }

    private fun wireButtonListeners() {
        muteButton.setOnClickListener { toggleMute() }
        cameraToggleButton.setOnClickListener { toggleCamera() }
        switchCameraButton.setOnClickListener { switchCamera() }
        speakerToggleButton.setOnClickListener { toggleSpeaker() }
        hangUpButton.setOnClickListener { hangUp() }
    }

    private fun hangUp() {
        signalingActive = false
        // The call is stored under the callee, whichever side hangs up.
        Thread { try { callService.endCall(calleeUsername) } catch (e: Exception) {} }.start()
        Thread { callService.clearSignaling(callerUsername, calleeUsername) }.start()
        playHangUpSound()
        disableCamera()
        handler.postDelayed({ finish() }, 800)
    }

    // On an incoming call, find the video line from the caller's offer and make it two-way.
    private fun adoptVideoTransceiver() {
        if (videoTransceiver != null) return
        val t = peerConnection.transceivers.firstOrNull { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO } ?: return
        try { t.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_RECV) } catch (e: Exception) { }
        videoTransceiver = t
        localVideoTrack?.let { t.sender.setTrack(it, false) }
    }

    override fun onDestroy() {
        super.onDestroy()
        iceSender.shutdown()
        isOpen = false
        signalingActive = false
        stopAllCallSounds()
        if (::audioManager.isInitialized) audioManager.mode = AudioManager.MODE_NORMAL
        if (::remoteVideoView.isInitialized) remoteVideoView.release()
        if (::localVideoView.isInitialized) localVideoView.release()
        if (::peerConnection.isInitialized) peerConnection.close()
        if (::peerConnectionFactory.isInitialized) peerConnectionFactory.dispose()
        if (::eglBase.isInitialized) eglBase.release()
    }
}
