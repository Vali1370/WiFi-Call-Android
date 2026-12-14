package ir.wificall.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val camera = result[Manifest.permission.CAMERA] == true || has(Manifest.permission.CAMERA)
        val mic = result[Manifest.permission.RECORD_AUDIO] == true || has(Manifest.permission.RECORD_AUDIO)
        status.text = if (camera && mic) "مجوزهای دوربین و میکروفون آماده‌اند" else "برای تماس، مجوز دوربین و میکروفون لازم است"
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        findViewById<Button>(R.id.permissions).setOnClickListener { requestCallPermissions() }
        findViewById<Button>(R.id.host).setOnClickListener {
            status.text = "حالت میزبان انتخاب شد؛ مرحله اتصال محلی هنوز در دست توسعه است"
            requestCallPermissions()
        }
        findViewById<Button>(R.id.join).setOnClickListener {
            status.text = "حالت پیوستن انتخاب شد؛ مرحله کشف دستگاه هنوز در دست توسعه است"
            requestCallPermissions()
        }
    }
    private fun has(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    private fun requestCallPermissions() {
        val needed = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.NEARBY_WIFI_DEVICES
        else needed += Manifest.permission.ACCESS_FINE_LOCATION
        permissionLauncher.launch(needed.filterNot(::has).toTypedArray())
    }
}
