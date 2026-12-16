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
    private var pendingLocalDescriptionType: String? = null
    private var localDescriptionReady = false
    private var iceGatheringComplete = false
    private var localDescriptionPublished = false
    private var capturer: CameraVideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var audioSource: AudioSource? = null
    private var localVideoTrack: VideoTrack? = null
    private var localAudioTrack: AudioTrack? = null
    private var localRenderer: TextureViewRenderer? = null
    private var remoteRenderer: TextureViewRenderer? = null
    @Volatile private var localIceCandidateCount = 0
    @Volatile private var remoteIceCandidateCount = 0
    private var remoteVideoTrack: VideoTrack? = null
    private val localGlProbeReported = AtomicBoolean(false)
    private val remoteGlProbeReported = AtomicBoolean(false)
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

    fun attachRenderers(local: TextureViewRenderer, remote: TextureViewRenderer) {
        localRenderer = local
        remoteRenderer = remote
        local.init(egl.eglBaseContext, object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {
                onStatus("فریم دوربین به ورودی Renderer رسید؛ تأیید نهایی GL در انتظار است")
            }
            override fun onFrameResolutionChanged(videoWidth: Int, videoHeight: Int, rotation: Int) {
                onStatus("وضوح تصویر محلی: ${videoWidth}×${videoHeight}")
            }
        })
        remote.init(egl.eglBaseContext, object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {
                onStatus("فریم گوشی مقابل به ورودی Renderer رسید؛ تأیید نهایی GL در انتظار است")
            }
            override fun onFrameResolutionChanged(videoWidth: Int, videoHeight: Int, rotation: Int) {
                onStatus("وضوح تصویر دریافتی: ${videoWidth}×${videoHeight}")
            }
        })

        // SurfaceEglRenderer's first-frame event is raised when a frame enters
        // onFrame(), before the GL draw. These one-shot probes capture a tiny
        // bitmap from EglRenderer after its draw/swap path to distinguish the
        // incoming-frame event from a functioning GL render pipeline.
        local.addFrameListener({ bitmap ->
            if (localGlProbeReported.compareAndSet(false, true)) {
                val detail = bitmap?.let { frame ->
                    val result = "${frame.width}×${frame.height}"
                    frame.recycle()
                    result
                } ?: "تصویر خروجی ساخته نشد"
                onStatus("تأیید GL تصویر محلی: $detail")
            } else {
                bitmap?.recycle()
            }
        }, 0.10f)
        remote.addFrameListener({ bitmap ->
            if (remoteGlProbeReported.compareAndSet(false, true)) {
                val detail = bitmap?.let { frame ->
                    val result = "${frame.width}×${frame.height}"
                    frame.recycle()
                    result
                } ?: "تصویر خروجی ساخته نشد"
                onStatus("تأیید GL تصویر گوشی مقابل: $detail")
            } else {
                bitmap?.recycle()
            }
        }, 0.10f)
        // Keep remote video as the base surface and local preview as media overlay.
        remote.visibility = android.view.View.VISIBLE
        local.visibility = android.view.View.VISIBLE
        local.setMirror(true)
        remote.setMirror(false)
        local.setEnableHardwareScaler(false)
        remote.setEnableHardwareScaler(false)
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
        prepareLocalDescription("offer")
        connection.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(description: SessionDescription) {
                connection.setLocalDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        markLocalDescriptionReady()
                        onStatus("پیشنهاد تماس ثبت شد؛ در حال تکمیل مسیرهای شبکه…")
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
        prepareLocalDescription("answer")
        connection.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                remoteDescriptionReady = true
                flushPendingIce()
                connection.createAnswer(object : SimpleSdpObserver() {
                    override fun onCreateSuccess(description: SessionDescription) {
                        connection.setLocalDescription(object : SimpleSdpObserver() {
                            override fun onSetSuccess() {
                                markLocalDescriptionReady()
                                onStatus("پاسخ تماس ثبت شد؛ در حال تکمیل مسیرهای شبکه…")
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
    private fun prepareLocalDescription(type: String) {
        pendingLocalDescriptionType = type
        localDescriptionReady = false
        iceGatheringComplete = false
        localDescriptionPublished = false
    }

    @Synchronized
    private fun markLocalDescriptionReady() {
        localDescriptionReady = true
        publishGatheredLocalDescriptionIfReady()
    }

    @Synchronized
    private fun publishGatheredLocalDescriptionIfReady() {
        val type = pendingLocalDescriptionType ?: return
        if (!localDescriptionReady || !iceGatheringComplete || localDescriptionPublished) return
        val completeSdp = peer?.localDescription?.description
        if (completeSdp.isNullOrBlank()) {
            onStatus("خطا: SDP نهایی پس از جمع‌آوری مسیرهای شبکه خالی است")
            return
        }
        // Send the final SDP only after ICE gathering completes. This embeds all
        // host candidates in the SDP and avoids a race between SDP and trickle ICE.
        localDescriptionPublished = true
        pendingLocalDescriptionType = null
        onSignal("""{"type":${JSONObjectEscaper.quote(type)},"sdp":${JSONObjectEscaper.quote(completeSdp)}}""")
        onStatus("SDP نهایی همراه با مسیرهای شبکه ارسال شد؛ تعداد مسیرهای محلی=$localIceCandidateCount")
    }
    @Synchronized
    fun addRemoteCandidate(mid: String?, lineIndex: Int, candidate: String) {
        val ice = IceCandidate(mid, lineIndex, candidate)
        if (remoteDescriptionReady) {
            val accepted = peer?.addIceCandidate(ice) == true
            if (accepted) remoteIceCandidateCount++
            onStatus("نامزد شبکه گوشی مقابل: ${if (accepted) "پذیرفته شد" else "رد شد"}؛ تعداد پذیرفته‌شده: $remoteIceCandidateCount")
        } else {
            pendingIceCandidates.add(ice)
            onStatus("نامزد شبکه گوشی مقابل دریافت شد و در صف انتظار پاسخ SDP قرار گرفت: ${pendingIceCandidates.size}")
        }
    }

    @Synchronized
    private fun flushPendingIce() {
        val connection = peer ?: return
        var acceptedCount = 0
        var rejectedCount = 0
        pendingIceCandidates.forEach {
            if (connection.addIceCandidate(it)) acceptedCount++ else rejectedCount++
        }
        remoteIceCandidateCount += acceptedCount
        val total = pendingIceCandidates.size
        pendingIceCandidates.clear()
        if (total > 0) onStatus("بررسی نامزدهای شبکه گوشی مقابل: $acceptedCount پذیرفته، $rejectedCount ردشده از $total")
    }

    private fun ensurePeer(): Boolean {
        if (peer != null) return true
        localIceCandidateCount = 0
        remoteIceCandidateCount = 0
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
        localRenderer?.let { renderer -> localVideoTrack?.addSink(renderer) }

        // No public STUN/TURN server: this app is designed for a direct local Wi-Fi network.
        val config = PeerConnection.RTCConfiguration(emptyList())
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        peer = factory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                val detail = "ICE=${state.name}؛ نامزدهای محلی=$localIceCandidateCount؛ نامزدهای پذیرفته‌شده مقابل=$remoteIceCandidateCount"
                onStatus(when (state) {
                    PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> "تماس رسانه‌ای برقرار شد؛ $detail"
                    PeerConnection.IceConnectionState.DISCONNECTED -> "ارتباط رسانه‌ای ناپایدار است؛ $detail"
                    PeerConnection.IceConnectionState.FAILED -> "اتصال رسانه‌ای شکست خورد؛ $detail"
                    PeerConnection.IceConnectionState.CHECKING -> "در حال آزمایش مسیر شبکه؛ $detail"
                    PeerConnection.IceConnectionState.NEW -> "ICE ایجاد شد؛ منتظر نامزدهای شبکه؛ $detail"
                    else -> "وضعیت اتصال رسانه: $detail"
                })
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {
                onStatus("دریافت بسته‌های ICE از سمت مقابل: ${if (receiving) "فعال" else "غیرفعال"}")
            }
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                onStatus("جمع‌آوری مسیرهای شبکه: ${state.name}؛ نامزدهای محلی=$localIceCandidateCount")
                if (state == PeerConnection.IceGatheringState.COMPLETE) {
                    synchronized(this@CallEngine) {
                        iceGatheringComplete = true
                        publishGatheredLocalDescriptionIfReady()
                    }
                }
            }
            override fun onIceCandidate(candidate: IceCandidate) {
                synchronized(this@CallEngine) {
                    localIceCandidateCount++
                    val candidateType = Regex(""" typ (host|srflx|relay)""").find(candidate.sdp)?.groupValues?.getOrNull(1) ?: "unknown"
                    onStatus("مسیر شبکه محلی پیدا شد: نوع $candidateType؛ تعداد=$localIceCandidateCount")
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
        remoteVideoTrack?.let { previous -> remoteRenderer?.let(previous::removeSink) }
        remoteVideoTrack = track
        val renderer = remoteRenderer
        if (renderer == null) {
            onStatus("ترک ویدئویی دریافت شد، اما نمایشگر مقصد متصل نیست")
            return
        }
        // Attach the WebRTC track directly to the renderer, matching the VideoSink
        // path used by mature Android WebRTC clients.
        track.addSink(renderer)
        onStatus("ترک ویدئویی گوشی مقابل مستقیماً به نمایشگر متصل شد؛ منتظر رندر واقعی…")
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
        localVideoTrack?.let { track -> localRenderer?.let(track::removeSink) }
        localVideoTrack?.dispose()
        localVideoTrack = null
        remoteVideoTrack?.let { track -> remoteRenderer?.let(track::removeSink) }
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
        pendingLocalDescriptionType = null
        localDescriptionReady = false
        iceGatheringComplete = false
        localDescriptionPublished = false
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
