package ir.wificall.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

class MainActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var signaling: LocalSignaling
    private var callEngine: CallEngine? = null
    private var localVideoRenderer: TextureViewRenderer? = null
    private var remoteVideoRenderer: TextureViewRenderer? = null
    private var microphoneEnabled = true
    private var cameraEnabled = true
    private var pendingCallStart = false
    private var pendingOffer: String? = null
    private val pendingIceSignals = mutableListOf<JSONObject>()

    private val callPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val granted = result[Manifest.permission.CAMERA] == true && result[Manifest.permission.RECORD_AUDIO] == true
        if (granted) {
            initializeCallEngine()
            status.text = "دوربین و میکروفون آماده‌اند"
            pendingOffer?.let { offer ->
                pendingOffer = null
                callEngine?.acceptOffer(offer)
            }
            if (pendingCallStart) {
                pendingCallStart = false
                beginCallIfAllowed()
            }
        } else {
            pendingCallStart = false
            status.text = "برای تماس، مجوز دوربین و میکروفون لازم است"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        signaling = LocalSignaling(
            onStatus = { message -> runOnUiThread { status.text = message } },
            onMessage = { message -> runOnUiThread { handleSignalingMessage(message) } },
            onConnected = { runOnUiThread { status.text = "اتصال امن برقرار شد؛ برای شروع تماس مجوز دوربین و میکروفون را بدهید" } },
            pairingCode = { findViewById<EditText>(R.id.pairingCode).text.toString().trim() }
        )
        findViewById<Button>(R.id.host).setOnClickListener { startHotspotServer() }
        findViewById<Button>(R.id.join).setOnClickListener { connectViaHotspot() }
        findViewById<Button>(R.id.permissions).setOnClickListener { requestCallPermissions() }
        findViewById<Button>(R.id.startCall).setOnClickListener { startCall() }
        findViewById<Button>(R.id.endCall).setOnClickListener {
            if (signaling.isConnected) signaling.send("""{"type":"hangup"}""")
            finishCurrentCall("تماس پایان یافت")
        }
        findViewById<Button>(R.id.toggleMic).setOnClickListener {
            microphoneEnabled = !microphoneEnabled
            callEngine?.setMicrophoneEnabled(microphoneEnabled)
            (it as Button).text = if (microphoneEnabled) "قطع میکروفون" else "روشن کردن میکروفون"
        }
        findViewById<Button>(R.id.toggleCamera).setOnClickListener {
            cameraEnabled = !cameraEnabled
            callEngine?.setCameraEnabled(cameraEnabled)
            (it as Button).text = if (cameraEnabled) "خاموش کردن دوربین" else "روشن کردن دوربین"
        }
        findViewById<Button>(R.id.switchCamera).setOnClickListener {
            callEngine?.switchCamera() ?: run { status.text = "ابتدا تماس را شروع کنید" }
        }
        findViewById<Button>(R.id.sendMessage).setOnClickListener {
            val input = findViewById<EditText>(R.id.messageInput)
            val message = input.text.toString().trim()
            if (message.isNotEmpty()) {
                signaling.send(message)
                input.text.clear()
            }
        }
    }

    private fun startHotspotServer() {
        if (!validPairingCode()) return
        signaling.close()
        val addresses = try {
            Collections.list(NetworkInterface.getNetworkInterfaces())
                .flatMap { network -> Collections.list(network.inetAddresses) }
                .filterIsInstance<Inet4Address>()
                .filter { !it.isLoopbackAddress && it.isSiteLocalAddress }
                .mapNotNull { it.hostAddress }
                .distinct()
        } catch (_: Exception) { emptyList() }
        status.text = if (addresses.isEmpty()) "سرور در حال آماده‌سازی است؛ IP گوشی را از تنظیمات Wi-Fi پیدا کنید." else "در حال راه‌اندازی سرور؛ IP این گوشی: ${addresses.joinToString()}"
        signaling.startServer(addresses)
    }

    private fun connectViaHotspot() {
        if (!validPairingCode()) return
        val address = findViewById<EditText>(R.id.hotspotAddress).text.toString().trim()
        if (address.isBlank()) {
            status.text = "نشانی IP گوشی میزبان را وارد کنید"
            return
        }
        if (!address.matches(Regex("""^(\d{1,3}\.){3}\d{1,3}$""")) || address.split(".").any { it.toIntOrNull() !in 0..255 }) {
            status.text = "نشانی باید به شکل IPv4 باشد؛ نمونه: 192.168.43.1"
            return
        }
        signaling.close()
        status.text = "در حال اتصال به سرور محلی $address …"
        signaling.connect(address)
    }

    private fun startCall() {
        if (!signalingConnectedHint()) {
            status.text = "ابتدا هر دو گوشی را به یک هات‌اسپات یا شبکه Wi-Fi یکسان متصل کنید"
            return
        }
        if (!signaling.isCallInitiator) {
            status.text = "گوشی میزبان تماس را آغاز می‌کند؛ منتظر تماس ورودی بمانید"
            return
        }
        if (!has(Manifest.permission.CAMERA) || !has(Manifest.permission.RECORD_AUDIO)) {
            pendingCallStart = true
            requestCallPermissions()
            return
        }
        beginCallIfAllowed()
    }

    private fun beginCallIfAllowed() {
        if (!signaling.isConnected) {
            status.text = "ارتباط امن قطع شده است؛ ابتدا دوباره متصل شوید"
            return
        }
        if (!signaling.isCallInitiator) {
            status.text = "گوشی میزبان تماس را آغاز می‌کند؛ منتظر تماس ورودی بمانید"
            return
        }
        initializeCallEngine()
        callEngine?.startAsOfferer()
    }

    // The TCP transport reports readiness in the UI; a null engine alone does not mean disconnected.
    private fun signalingConnectedHint(): Boolean = signaling.isConnected

    private fun initializeCallEngine() {
        if (callEngine != null) return
        // Create EGL-backed TextureViews only when media permissions are granted
        // and a call is actually being prepared. Inflating EGL renderers during
        // Activity startup can terminate the app on devices with driver quirks.
        val videoContainer = findViewById<android.widget.LinearLayout>(R.id.videoContainer)
        if (localVideoRenderer == null || remoteVideoRenderer == null) {
            val remote = TextureViewRenderer(this).apply {
                setBackgroundColor(android.graphics.Color.rgb(20, 46, 64))
                contentDescription = "تصویر گوشی مقابل"
            }
            val local = TextureViewRenderer(this).apply {
                setBackgroundColor(android.graphics.Color.rgb(32, 61, 80))
                contentDescription = "پیش‌نمایش دوربین"
            }
            val params = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            videoContainer.addView(remote, params)
            val localParams = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = (8 * resources.displayMetrics.density).toInt()
            }
            videoContainer.addView(local, localParams)
            remoteVideoRenderer = remote
            localVideoRenderer = local
        }
        val local = localVideoRenderer ?: return
        val remote = remoteVideoRenderer ?: return
        callEngine = CallEngine(
            this,
            onSignal = { payload -> signaling.send(payload) },
            onStatus = { message -> runOnUiThread { status.text = message } }
        ).also { engine ->
            engine.attachRenderers(local, remote)
            pendingIceSignals.toList().forEach { ice ->
                engine.addRemoteCandidate(ice.optString("mid").ifBlank { null }, ice.optInt("line"), ice.optString("candidate"))
            }
            pendingIceSignals.clear()
        }
    }

    private fun finishCurrentCall(message: String) {
        callEngine?.endCall()
        pendingOffer = null
        pendingIceSignals.clear()
        pendingCallStart = false
        microphoneEnabled = true
        cameraEnabled = true
        findViewById<Button>(R.id.toggleMic).text = "قطع میکروفون"
        findViewById<Button>(R.id.toggleCamera).text = "خاموش کردن دوربین"
        status.text = message
    }

    private fun handleSignalingMessage(message: String) {
        val json = try { JSONObject(message) } catch (_: Exception) {
            status.text = "پیام آزمایشی دریافت شد: $message"
            return
        }
        when (json.optString("type")) {
            "offer" -> {
                val sdp = json.optString("sdp")
                if (!has(Manifest.permission.CAMERA) || !has(Manifest.permission.RECORD_AUDIO)) {
                    pendingOffer = sdp
                    requestCallPermissions()
                } else {
                    initializeCallEngine()
                    callEngine?.acceptOffer(sdp)
                }
            }
            "answer" -> callEngine?.acceptAnswer(json.optString("sdp"))
            "hangup" -> finishCurrentCall("تماس توسط گوشی مقابل پایان یافت")
            "ice" -> {
                val engine = callEngine
                if (engine == null) pendingIceSignals.add(json)
                else engine.addRemoteCandidate(
                    json.optString("mid").ifBlank { null },
                    json.optInt("line"),
                    json.optString("candidate")
                )
            }
            else -> status.text = "پیام محلی دریافت شد: " + json.optString("text", message)
        }
    }

    private fun validPairingCode(): Boolean {
        val code = findViewById<EditText>(R.id.pairingCode).text.toString().trim()
        if (!code.matches(Regex("[0-9]{6}"))) {
            status.text = "یک کد جفت‌سازی شش‌رقمی وارد کنید؛ در هر دو گوشی باید یکسان باشد"
            return false
        }
        return true
    }

    private fun requestCallPermissions() {
        val permissions = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        val missing = permissions.filterNot(::has)
        if (missing.isEmpty()) {
            initializeCallEngine()
            status.text = "مجوز دوربین و میکروفون قبلاً داده شده است"
        } else callPermissionLauncher.launch(missing.toTypedArray())
    }

    private fun has(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    override fun onDestroy() {
        callEngine?.close()
        callEngine = null
        pendingIceSignals.clear()
        signaling.dispose()
        super.onDestroy()
    }
}
