package com.marvis.bandtube.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class WakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val svc = Intent(context, BandTubeService::class.java).apply {
            action = BandTubeService.ACTION_START
        }
        ContextCompat.startForegroundService(context, svc)
    }
}
