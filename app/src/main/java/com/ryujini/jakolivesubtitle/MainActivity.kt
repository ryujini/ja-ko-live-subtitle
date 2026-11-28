package com.ryujini.jakolivesubtitle

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var overlayRow: TextView
    private lateinit var micRow: TextView
    private lateinit var statusText: TextView
    private var waitingForOverlayPermission = false

    private val captureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == RESULT_OK && data != null) {
                toast("플로팅 자막을 시작합니다")
                SubtitleService.start(this, result.resultCode, data)
                statusText.text = "자막이 켜졌습니다. 다른 앱을 열어 일본어 소리를 재생해 보세요."
                moveTaskToBack(true)
            } else {
                statusText.text = "화면 캡처 허용이 필요합니다. '자막 시작'을 다시 눌러 주세요."
            }
        }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val denied = result.filterValues { granted -> !granted }.keys
            if (denied.isEmpty()) {
                requestScreenCapture()
            } else {
                statusText.text =
                    "권한이 거부되었습니다: " + denied.joinToString(", ") { it.substringAfterLast('.') }
            }
        }

    private val exitReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            finishAndRemoveTask()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        overlayRow = findViewById(R.id.overlayRow)
        micRow = findViewById(R.id.micRow)
        statusText = findViewById(R.id.statusText)

        findViewById<Button>(R.id.startButton).setOnClickListener { beginStart() }
        overlayRow.setOnClickListener { openOverlaySettings() }

        if (intent?.getBooleanExtra(EXTRA_START_CAPTURE, false) == true) {
            statusText.text = "화면 캡처를 허용하면 자막이 다시 시작됩니다."
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_START_CAPTURE, false)) {
            beginStart()
        }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            exitReceiver,
            IntentFilter(SubtitleService.ACTION_EXIT_APP),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStop() {
        try {
            unregisterReceiver(exitReceiver)
        } catch (e: Exception) {
            // not registered
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionRows()
        if (waitingForOverlayPermission && Settings.canDrawOverlays(this)) {
            waitingForOverlayPermission = false
            beginStart()
        }
    }

    private fun beginStart() {
        if (!Settings.canDrawOverlays(this)) {
            waitingForOverlayPermission = true
            toast("'다른 앱 위에 표시' 권한을 켜 주세요")
            openOverlaySettings()
            return
        }
        val missing = ArrayList<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
            return
        }
        requestScreenCapture()
    }

    private fun requestScreenCapture() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            captureLauncher.launch(manager.createScreenCaptureIntent())
        } catch (e: Exception) {
            statusText.text = "화면 캡처를 열지 못했습니다: ${e.message}"
        }
    }

    private fun openOverlaySettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        }
    }

    private fun refreshPermissionRows() {
        val overlayOk = Settings.canDrawOverlays(this)
        overlayRow.text = if (overlayOk) {
            "✅ 다른 앱 위에 표시 — 허용됨"
        } else {
            "⚠️ 다른 앱 위에 표시 — 눌러서 허용"
        }
        overlayRow.setTextColor(ContextCompat.getColor(this, if (overlayOk) R.color.ok else R.color.warn))

        val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val notifOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        val allOk = micOk && notifOk
        micRow.text = if (allOk) {
            "✅ 마이크 · 알림 — 허용됨"
        } else {
            "⚠️ 마이크 · 알림 — '자막 시작'을 누르면 요청합니다"
        }
        micRow.setTextColor(ContextCompat.getColor(this, if (allOk) R.color.ok else R.color.warn))
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_START_CAPTURE = "start_capture"
    }
}
