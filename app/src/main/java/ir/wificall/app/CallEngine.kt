package ir.wificall.app

import android.content.Context
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Offline WebRTC media engine. ICE servers are intentionally empty: peers exchange
 * host candidates over the existing Wi-Fi Direct TCP signaling channel.
 */
class CallEngine(
    context: Context,
    private val onSignal: (String) -> Unit,
    private val onStatus: (String) -> Unit
) {
    private val egl = EglBase.create()
    private val audioDeviceModule = JavaAudioDeviceModule.builder(context.applicationContext).createAudioDeviceModule()
    private val factory: PeerConnectionFactory
    private var peer: PeerConnection? = null
    private var remoteDescriptionReady = false
    private val pendingIceCandidates = mutableListOf<IceCandidate>()
    private val pendingLocalIceCandidates = mutableListOf<IceCandidate>()
    private var localDescriptionSent = false
    private var capturer: CameraVideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var audioSource: AudioSource? = null
    private var localVideoTrack: VideoTrack? = null
    private var localAudioTrack: AudioTrack? = null
    private var localRenderer: SurfaceViewRenderer? = null
    private var remoteRenderer: SurfaceViewRenderer? = null
    private val localFrameSeen = AtomicBoolean(false)
    private val remoteFrameSeen = AtomicBoolean(false)
    private var remoteVideoTrack: VideoTrack? = null
    private val localFrameSink = object : VideoSink {
        override fun onFrame(frame: VideoFrame) {
            localRenderer?.onFrame(frame)
            if (localFrameSeen.compareAndSet(false, true)) onStatus("فریم دوربین به Renderer محلی تحویل شد؛ منتظر رندر روی صفحه…")
        }
    }
    private val remoteFrameSink = object : VideoSink {
        override fun onFrame(frame: VideoFrame) {
            val renderer = remoteRenderer
            renderer?.onFrame(frame)
            if (remoteFrameSeen.compareAndSet(false, true)) {
                val frameWidth = frame.buffer.width
                val frameHeight = frame.buffer.height
                val rotation = frame.rotation
                renderer?.post {
                    val surfaceValid = renderer.holder.surface?.isValid == true
                    onStatus(
                        "اولین فریم دریافتی: ${frameWidth}×${frameHeight}، چرخش: ${rotation}°؛ " +
                            "نمایشگر: ${renderer.width}×${renderer.height}، " +
                            "قابل‌مشاهده: ${renderer.isShown}، سطح تصویر آماده: ${surfaceValid}"
                    )
                } ?: onStatus("اولین فریم گوشی مقابل دریافت شد، اما Renderer هنوز متصل نیست")
            }
        }
    }
    private val appContext = context.applicationContext

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext).createInitializationOptions()
        )
        val encoder = DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
        val decoder = DefaultVideoDecoderFactory(egl.eglBaseContext)
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audioDeviceModule)
            .setVideoEncoderFactory(encoder)
            .setVideoDecoderFactory(decoder)
            .createPeerConnectionFactory()
    }

    fun attachRenderers(local: SurfaceViewRenderer, remote: SurfaceViewRenderer) {
        localRenderer = local
        remoteRenderer = remote
        local.init(egl.eglBaseContext, object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {
                onStatus("تصویر دوربین خودتان واقعاً روی صفحه رندر شد")
            }
            override fun onFrameResolutionChanged(videoWidth: Int, videoHeight: Int, rotation: Int) {
                onStatus("وضوح تصویر محلی: ${videoWidth}×${videoHeight}")
            }
        })
        remote.init(egl.eglBaseContext, object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {
                onStatus("تصویر گوشی مقابل واقعاً روی صفحه رندر شد")
            }
            override fun onFrameResolutionChanged(videoWidth: Int, videoHeight: Int, rotation: Int) {
                onStatus("وضوح تصویر دریافتی: ${videoWidth}×${videoHeight}")
            }
        })
        // Keep remote video as the base surface and local preview as media overlay.
        remote.setZOrderMediaOverlay(false)
        local.setZOrderMediaOverlay(true)
        remote.visibility = android.view.View.VISIBLE
        local.visibility = android.view.View.VISIBLE
        local.setMirror(true)
        remote.setMirror(false)
        local.setEnableHardwareScaler(true)
        remote.setEnableHardwareScaler(true)
        local.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        remote.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        remote.requestLayout()
        local.requestLayout()
        remote.post {
            onStatus("نمایشگر تصویر مقابل آماده است: ${remote.width}×${remote.height}")
        }
    }

    fun startAsOfferer() {
        if (!ensurePeer()) return
        val connection = peer ?: return
        localDescriptionSent = false
        connection.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(description: SessionDescription) {
                connection.setLocalDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        publishLocalDescription("offer", description.description)
                        onStatus("درخواست تماس ارسال شد؛ منتظر پاسخ گوشی مقابل…")
                    }
                    override fun onSetFailure(error: String) { onStatus("ثبت پیشنهاد تماس ناموفق بود: $error") }
                }, description)
            }
            override fun onCreateFailure(error: String) { onStatus("ساخت پیشنهاد تماس ناموفق بود: $error") }
        }, MediaConstraints())
    }

    fun acceptOffer(sdp: String) {
        if (!ensurePeer()) return
        val connection = peer ?: return
        localDescriptionSent = false
        connection.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                remoteDescriptionReady = true
                flushPendingIce()
                connection.createAnswer(object : SimpleSdpObserver() {
                    override fun onCreateSuccess(description: SessionDescription) {
                        connection.setLocalDescription(object : SimpleSdpObserver() {
                            override fun onSetSuccess() {
                                publishLocalDescription("answer", description.description)
                                onStatus("پاسخ تماس ارسال شد؛ در حال برقراری رسانه…")
                            }
                            override fun onSetFailure(error: String) { onStatus("ثبت پاسخ تماس ناموفق بود: $error") }
                        }, description)
                    }
                    override fun onCreateFailure(error: String) { onStatus("ساخت پاسخ تماس ناموفق بود: $error") }
                }, MediaConstraints())
            }
            override fun onSetFailure(error: String) { onStatus("پذیرش پیشنهاد تماس ناموفق بود: $error") }
        }, SessionDescription(SessionDescription.Type.OFFER, sdp))
    }

    fun acceptAnswer(sdp: String) {
        peer?.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                remoteDescriptionReady = true
                flushPendingIce()
                onStatus("پاسخ دریافت شد؛ در حال اتصال صوت و تصویر…")
            }
            override fun onSetFailure(error: String) { onStatus("ثبت پاسخ تماس ناموفق بود: $error") }
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    @Synchronized
    private fun publishLocalDescription(type: String, sdp: String) {
        onSignal("""{"type":${JSONObjectEscaper.quote(type)},"sdp":${JSONObjectEscaper.quote(sdp)}}""")
        localDescriptionSent = true
        pendingLocalIceCandidates.forEach { sendLocalCandidate(it) }
        pendingLocalIceCandidates.clear()
    }

    @Synchronized
    private fun sendLocalCandidate(candidate: IceCandidate) {
        onSignal(
            """{"type":"ice","mid":${JSONObjectEscaper.quote(candidate.sdpMid ?: "")},"line":${candidate.sdpMLineIndex},"candidate":${JSONObjectEscaper.quote(candidate.sdp)}}"""
        )
    }
    @Synchronized
    fun addRemoteCandidate(mid: String?, lineIndex: Int, candidate: String) {
        val ice = IceCandidate(mid, lineIndex, candidate)
        if (remoteDescriptionReady) peer?.addIceCandidate(ice) else pendingIceCandidates.add(ice)
    }

    @Synchronized
    private fun flushPendingIce() {
        val connection = peer ?: return
        pendingIceCandidates.forEach { connection.addIceCandidate(it) }
        pendingIceCandidates.clear()
    }

    private fun ensurePeer(): Boolean {
        if (peer != null) return true
        localFrameSeen.set(false)
        remoteFrameSeen.set(false)
        remoteVideoTrack = null
        val audioConstraints = MediaConstraints()
        audioSource = factory.createAudioSource(audioConstraints)
        localAudioTrack = factory.createAudioTrack("wificall_audio", audioSource)
        val videoConstraints = MediaConstraints()
        videoSource = factory.createVideoSource(false)
        val enumerator = Camera2Enumerator(appContext)
        val cameraName = enumerator.deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
            ?: enumerator.deviceNames.firstOrNull()
        if (cameraName == null) {
            endCall()
            onStatus("دوربین سازگار پیدا نشد؛ منابع تماس آزاد شدند")
            return false
        }
        val cameraEvents = object : CameraVideoCapturer.CameraEventsHandler {
            override fun onCameraError(errorDescription: String) {
                onStatus("خطای دوربین: $errorDescription")
            }
            override fun onCameraDisconnected() {
                onStatus("دوربین قطع شد؛ مجوز و وضعیت دوربین را بررسی کنید")
            }
            override fun onCameraFreezed(errorDescription: String) {
                onStatus("تصویر دوربین متوقف شد: $errorDescription")
            }
            override fun onCameraOpening(cameraName: String) {
                onStatus("در حال باز کردن دوربین: $cameraName")
            }
            override fun onFirstFrameAvailable() {
                onStatus("دوربین فعال است و فریم تصویر تولید می‌کند")
            }
            override fun onCameraClosed() {
                onStatus("دوربین بسته شد")
            }
        }
        capturer = enumerator.createCapturer(cameraName, cameraEvents)
        val helper = SurfaceTextureHelper.create("WiFiCallCamera", egl.eglBaseContext)
        surfaceTextureHelper = helper
        capturer?.initialize(helper, appContext, videoSource!!.capturerObserver)
        try {
            capturer?.startCapture(640, 480, 20)
        } catch (error: Exception) {
            endCall()
            onStatus("راه‌اندازی دوربین ناموفق بود: ${error.message}")
            return false
        }
        localVideoTrack = factory.createVideoTrack("wificall_video", videoSource)
        localVideoTrack?.addSink(localFrameSink)

        // No public STUN/TURN server: this app is designed for a direct local Wi-Fi network.
        val config = PeerConnection.RTCConfiguration(emptyList())
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        peer = factory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                onStatus(when (state) {
                    PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> "تماس صوتی/تصویری برقرار شد"
                    PeerConnection.IceConnectionState.DISCONNECTED -> "ارتباط رسانه‌ای ناپایدار است"
                    PeerConnection.IceConnectionState.FAILED -> "اتصال رسانه‌ای ناموفق بود؛ Wi-Fi را بررسی کنید"
                    else -> "در حال اتصال رسانه‌ها…"
                })
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
            override fun onIceCandidate(candidate: IceCandidate) {
                synchronized(this@CallEngine) {
                    if (localDescriptionSent) sendLocalCandidate(candidate)
                    else pendingLocalIceCandidates.add(candidate)
                }
            }
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
            override fun onAddStream(stream: MediaStream) {}
            override fun onRemoveStream(stream: MediaStream) {}
            override fun onDataChannel(channel: DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver, mediaStreams: Array<out MediaStream>) {
                (receiver.track() as? VideoTrack)?.let { attachRemoteVideoTrack(it) }
            }
            override fun onTrack(transceiver: RtpTransceiver) {
                (transceiver.receiver.track() as? VideoTrack)?.let { attachRemoteVideoTrack(it) }
            }
        }) ?: run {
            endCall()
            onStatus("ساخت اتصال WebRTC ناموفق بود؛ منابع تماس آزاد شدند")
            return false
        }
        peer?.addTrack(localAudioTrack, listOf("wificall_stream"))
        peer?.addTrack(localVideoTrack, listOf("wificall_stream"))
        return true
    }

    @Synchronized
    private fun attachRemoteVideoTrack(track: VideoTrack) {
        if (remoteVideoTrack === track) return
        remoteVideoTrack?.removeSink(remoteFrameSink)
        remoteVideoTrack = track
        track.addSink(remoteFrameSink)
        onStatus("ترک ویدئویی گوشی مقابل دریافت شد؛ منتظر فریم تصویر…")
    }

    fun setMicrophoneEnabled(enabled: Boolean) {
        localAudioTrack?.setEnabled(enabled)
    }

    fun setCameraEnabled(enabled: Boolean) {
        localVideoTrack?.setEnabled(enabled)
    }

    fun switchCamera() {
        val activeCapturer = capturer
        if (activeCapturer == null) {
            onStatus("دوربین هنوز آماده نیست")
            return
        }
        activeCapturer.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(isFrontCamera: Boolean) {
                onStatus(if (isFrontCamera) "دوربین جلو فعال شد" else "دوربین پشت فعال شد")
                localRenderer?.setMirror(isFrontCamera)
            }
            override fun onCameraSwitchError(errorDescription: String) {
                onStatus("تعویض دوربین ناموفق بود: $errorDescription")
            }
        })
    }

    /** Ends only the current call; keeps EGL, factory and renderers alive for another call. */
    fun endCall() {
        try { capturer?.stopCapture() } catch (_: Exception) {}
        capturer?.dispose()
        capturer = null
        surfaceTextureHelper?.dispose()
        surfaceTextureHelper = null
        localVideoTrack?.removeSink(localFrameSink)
        localVideoTrack?.dispose()
        localVideoTrack = null
        remoteVideoTrack?.removeSink(remoteFrameSink)
        remoteVideoTrack = null
        localAudioTrack?.dispose()
        localAudioTrack = null
        videoSource?.dispose()
        videoSource = null
        audioSource?.dispose()
        audioSource = null
        peer?.close()
        peer?.dispose()
        peer = null
        remoteDescriptionReady = false
        pendingIceCandidates.clear()
        pendingLocalIceCandidates.clear()
        localDescriptionSent = false
    }

    fun close() {
        endCall()
        localRenderer?.release()
        remoteRenderer?.release()
        localRenderer = null
        remoteRenderer = null
        factory.dispose()
        audioDeviceModule.release()
        egl.release()
    }
}

open class SimpleSdpObserver : SdpObserver {
    override fun onCreateSuccess(description: SessionDescription) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(error: String) {}
    override fun onSetFailure(error: String) {}
}

private object JSONObjectEscaper {
    fun quote(value: String): String = org.json.JSONObject.quote(value)
}
