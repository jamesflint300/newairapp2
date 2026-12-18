package com.example.deviceclient

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvBadge: TextView
    private lateinit var tvDeviceInfo: TextView
    private var autoStarted = false

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val state = intent?.getStringExtra("state") ?: return
            val msg = intent.getStringExtra("msg") ?: ""
            updateUiState(state, msg)
        }
    }

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        requestScreenCapture()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        startCloudService(result.resultCode, result.data)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvBadge = findViewById(R.id.tvBadge)
        tvDeviceInfo = findViewById(R.id.tvDeviceInfo)
        val btnConnect = findViewById<Button>(R.id.btnConnect)
        val btnStop = findViewById<Button>(R.id.btnStop)

        tvDeviceInfo.text = "ডিভাইস: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})"

        btnConnect.setOnClickListener {
            beginPermissionAndConnectFlow()
        }

        btnStop.setOnClickListener {
            val stopIntent = Intent(this, CloudClientService::class.java).apply {
                action = CloudClientService.ACTION_STOP
            }
            startService(stopIntent)
            updateUiState("STOPPED", "সার্ভিস বন্ধ করা হয়েছে। আবার চালু করতে উপরের বাটনে ক্লিক করুন।")
        }

        if (CloudClientService.isConnected) {
            updateUiState("CONNECTED", "সার্ভারের সাথে সংযুক্ত আছে! কন্ট্রোলার অ্যাপ থেকে এই ডিভাইসটি এখন পরিচালনা করা যাবে।")
        } else if (!autoStarted) {
            autoStarted = true
            beginPermissionAndConnectFlow()
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(CloudClientService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(statusReceiver, filter)
        }
    }

    override fun onStop() {
        super.onStop()
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) {}
    }

    private fun beginPermissionAndConnectFlow() {
        val perms = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionsLauncher.launch(missing.toTypedArray())
        } else {
            requestScreenCapture()
        }
    }

    private fun requestScreenCapture() {
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
        } catch (_: Exception) {
            startCloudService(Activity.RESULT_CANCELED, null)
        }
    }

    private fun startCloudService(resultCode: Int, data: Intent?) {
        val serviceIntent = Intent(this, CloudClientService::class.java).apply {
            putExtra(CloudClientService.EXTRA_SERVER_URL, CloudClientService.DEFAULT_SERVER_URL)
            if (resultCode == Activity.RESULT_OK && data != null) {
                putExtra(CloudClientService.EXTRA_RESULT_CODE, resultCode)
                putExtra(CloudClientService.EXTRA_DATA, data)
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            updateUiState("CONNECTING", "ক্লাউড সার্ভারের সাথে সংযোগ স্থাপন করা হচ্ছে (সার্ভার চালু হতে ৩০-৫০ সেকেন্ড সময় লাগতে পারে)...")
            Toast.makeText(this, "অটো-কানেক্ট সার্ভিস চালু হয়েছে!", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            updateUiState("ERROR", "সার্ভিস চালু করতে সমস্যা হয়েছে: ${e.message}")
        }
    }

    private fun updateUiState(state: String, msg: String) {
        when (state) {
            "CONNECTED" -> {
                tvBadge.text = "● অনলাইন (সার্ভারে সংযুক্ত)"
                tvBadge.setTextColor(Color.parseColor("#059669"))
            }
            "CONNECTING" -> {
                tvBadge.text = "● কানেক্ট হচ্ছে..."
                tvBadge.setTextColor(Color.parseColor("#D97706"))
            }
            else -> {
                tvBadge.text = "● অফলাইন"
                tvBadge.setTextColor(Color.parseColor("#DC2626"))
            }
        }
        if (msg.isNotEmpty()) {
            tvStatus.text = msg
        }
    }
}
