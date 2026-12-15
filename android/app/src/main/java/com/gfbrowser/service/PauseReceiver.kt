package com.gfbrowser.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.gfbrowser.GfApp

/** Notification action: instant panic pause from the shade. */
class PauseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != GfModeService.ACTION_PAUSE) return
        val app = context.applicationContext as GfApp
        app.layer.setPaused(true)
        app.engine.disableCdpInputNow()
    }
}
