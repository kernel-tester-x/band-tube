package com.marvis.bandtube

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.marvis.bandtube.service.BandTubeService
import com.marvis.bandtube.service.BandTubeState

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvHint: TextView
    private lateinit var tvLogs: TextView
    private lateinit var scrollLogs: ScrollView
    private lateinit var btnMute: Button

    private val stateListener: () -> Unit = {
        tvStatus.text = BandTubeState.statusText
        tvHint.text = "Headless mode: switch apps or lock screen — band keeps playing"
        btnMute.text = if (BandTubeState.muted) "Muted" else "Sound"
        tvLogs.text = BandTubeState.snapshotLogs()
        scrollLogs.post { scrollLogs.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tv_status)
        tvHint = findViewById(R.id.tv_hint)
        tvLogs = findViewById(R.id.tv_logs)
        scrollLogs = findViewById(R.id.scroll_logs)
        btnMute = findViewById(R.id.btn_haptic)

        btnMute.setOnClickListener {
            startServiceAction(BandTubeService.ACTION_TOGGLE_MUTE)
        }
        findViewById<Button>(R.id.btn_reconnect).setOnClickListener {
            startServiceAction(BandTubeService.ACTION_RECONNECT)
        }
        findViewById<Button>(R.id.btn_launch_band).setOnClickListener {
            startServiceAction(BandTubeService.ACTION_OPEN_BAND)
        }

        requestNeededPerms()
        startServiceAction(BandTubeService.ACTION_START)
    }

    override fun onStart() {
        super.onStart()
        BandTubeState.addListener(stateListener)
        stateListener()
    }

    override fun onStop() {
        BandTubeState.removeListener(stateListener)
        super.onStop()
    }

    private fun startServiceAction(action: String) {
        val intent = Intent(this, BandTubeService::class.java).apply { this.action = action }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun requestNeededPerms() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_CONNECT
            perms += Manifest.permission.BLUETOOTH_SCAN
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.POST_NOTIFICATIONS
        }
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 101)
    }
}
