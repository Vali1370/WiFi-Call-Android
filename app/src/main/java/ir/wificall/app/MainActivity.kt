package ir.wificall.app

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.webrtc.SurfaceViewRenderer
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

class MainActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var manager: WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    private lateinit var signaling: LocalSignaling
    private var callEngine: CallEngine? = null
    private var receiverRegistered = false
    private var peers: List<WifiP2pDevice> = emptyList()
    private var hostMode = false
    private var microphoneEnabled = true
    private var cameraEnabled = true
    private var pendingCallStart = false
    private var pendingOffer: String? = null
    private val pendingIceSignals = mutableListOf<JSONObject>()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val enabled = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    status.text = if (enabled) "Wi-Fi Direct فعال است" else "لطفاً Wi-Fi را روشن کنید"
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    if (!hasP2pPermission()) return
                    val activeChannel = channel ?: return
                    manager.requestPeers(activeChannel) { list ->
                        peers = list.deviceList.toList()
                        if (peers.isEmpty()) status.text = "دستگاهی پیدا نشد؛ جست‌وجو را دوباره انجام دهید"
                        else showPeers()
                    }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    if (!hasP2pPermission()) return
                    val activeChannel = channel ?: return
                    manager.requestConnectionInfo(activeChannel) { info ->
                        if (!info.groupFormed) {
                            signaling.close()
                            callEngine?.endCall()
                            status.text = "اتصال Wi-Fi Direct برقرار نیست"
                            return@requestConnectionInfo
                        }
                        if (info.isGroupOwner) {
                            status.text = "گروه محلی آماده است؛ در حال راه‌اندازی کانال پیام…"
                            signaling.startServer()
                        } else {
                            val address = info.groupOwnerAddress?.hostAddress
                            if (address.isNullOrBlank()) {
                                status.text = "نشانی میزبان شبکه دریافت نشد"
                            } else {
                                status.text = "به میزبان متصل شدید؛ در حال اتصال کانال پیام…"
                                signaling.connect(address)
                            }
                        }
                    }
                }
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasP2pPermission()) startP2p() else status.text = "مجوز دستگاه‌های نزدیک لازم است"
    }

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
        manager = getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
        channel = manager.initialize(this, mainLooper) { status.text = "ارتباط Wi-Fi Direct قطع شد؛ دوباره تلاش کنید" }
        findViewById<Button>(R.id.host).setOnClickListener { if (validPairingCode()) { signaling.close(); hostMode = true; ensurePermissionsAndStart() } }
        findViewById<Button>(R.id.join).setOnClickListener { if (validPairingCode()) { signaling.close(); hostMode = false; ensurePermissionsAndStart() } }
        findViewById<Button>(R.id.hotspotHost).setOnClickListener { startHotspotServer() }
        findViewById<Button>(R.id.hotspotConnect).setOnClickListener { connectViaHotspot() }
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
        val addresses = try {
            Collections.list(NetworkInterface.getNetworkInterfaces())
                .flatMap { network -> Collections.list(network.inetAddresses) }
                .filterIsInstance<Inet4Address>()
                .filter { !it.isLoopbackAddress && it.isSiteLocalAddress && it.hostAddress != null }
                .mapNotNull { it.hostAddress }
                .distinct()
        } catch (_: Exception) { emptyList() }
        signaling.close()
        signaling.startServer(addresses)
        if (addresses.isEmpty()) {
            status.text = "سرور در حال آماده‌سازی است؛ هات‌اسپات را روشن کنید و نشانی IPv4 میزبان را در تنظیمات شبکه پیدا کنید."
        }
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
        status.text = "در حال اتصال به میزبان هات‌اسپات $address …"
        signaling.connect(address)
    }

    private fun startCall() {
        if (!signalingConnectedHint()) {
            status.text = "ابتدا هر دو گوشی را از طریق Wi-Fi Direct یا هات‌اسپات به یک شبکه محلی متصل کنید"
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
        val local = findViewById<SurfaceViewRenderer>(R.id.localVideo)
        val remote = findViewById<SurfaceViewRenderer>(R.id.remoteVideo)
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

    private fun ensurePermissionsAndStart() {
        if (!validPairingCode()) return
        val missing = requiredP2pPermissions().filterNot(::has)
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray()) else startP2p()
    }

    private fun startP2p() {
        registerP2pReceiver()
        if (!hasP2pPermission()) return
        val activeChannel = channel ?: run {
            status.text = "راه‌اندازی Wi-Fi Direct ناموفق بود"
            return
        }
        if (hostMode) {
            status.text = "در حال ایجاد گروه Wi-Fi Direct…"
            manager.createGroup(activeChannel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { status.text = "گروه ایجاد شد؛ گوشی دوم را جست‌وجو و متصل کنید" }
                override fun onFailure(reason: Int) { status.text = "ایجاد گروه ناموفق بود (کد $reason). Wi-Fi را بررسی کنید." }
            })
        } else {
            status.text = "در حال جست‌وجوی گوشی‌های نزدیک…"
            manager.discoverPeers(activeChannel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { status.text = "جست‌وجو آغاز شد؛ منتظر فهرست دستگاه‌ها…" }
                override fun onFailure(reason: Int) { status.text = "جست‌وجو ناموفق بود (کد $reason). Wi-Fi و مجوزها را بررسی کنید." }
            })
        }
    }

    private fun showPeers() {
        val labels = peers.map { device -> device.deviceName.ifBlank { "دستگاه اندرویدی" } + " • " + device.statusLabel() }.toTypedArray()
        AlertDialog.Builder(this).setTitle("انتخاب گوشی برای اتصال").setItems(labels) { _, index -> connectTo(peers[index]) }
            .setNegativeButton("بستن", null).show()
    }

    private fun connectTo(device: WifiP2pDevice) {
        if (!hasP2pPermission()) return
        val activeChannel = channel ?: return
        val config = WifiP2pConfig().apply { deviceAddress = device.deviceAddress }
        status.text = "در حال اتصال به " + device.deviceName + "…"
        manager.connect(activeChannel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { status.text = "درخواست اتصال ارسال شد؛ منتظر تأیید گوشی مقابل…" }
            override fun onFailure(reason: Int) { status.text = "اتصال ناموفق بود (کد $reason)" }
        })
    }

    private fun WifiP2pDevice.statusLabel(): String = when (status) {
        WifiP2pDevice.AVAILABLE -> "آماده"
        WifiP2pDevice.INVITED -> "دعوت‌شده"
        WifiP2pDevice.CONNECTED -> "متصل"
        WifiP2pDevice.FAILED -> "ناموفق"
        else -> "در حال بررسی"
    }

    private fun registerP2pReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(receiver, filter)
        receiverRegistered = true
    }

    private fun requiredP2pPermissions(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
        else add(Manifest.permission.ACCESS_FINE_LOCATION)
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
    private fun hasP2pPermission() = if (Build.VERSION.SDK_INT >= 33) has(Manifest.permission.NEARBY_WIFI_DEVICES) else has(Manifest.permission.ACCESS_FINE_LOCATION)

    override fun onDestroy() {
        callEngine?.close()
        callEngine = null
        pendingIceSignals.clear()
        signaling.dispose()
        if (receiverRegistered) { unregisterReceiver(receiver); receiverRegistered = false }
        super.onDestroy()
    }
}
