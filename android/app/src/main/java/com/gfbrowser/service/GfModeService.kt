package com.gfbrowser.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.gfbrowser.GfApp
import com.gfbrowser.R
import com.gfbrowser.core.ActivityEvent
import com.gfbrowser.core.ActivityNotificationPolicy
import com.gfbrowser.ui.MainActivity
import com.gfbrowser.ui.SetupActivity

/**
 * Foreground service intended to improve GF Mode reliability (OEM behavior varies).
 * Started only while GF Mode is ON; holds a partial wakelock only during active
 * agent sessions (command in flight) — never permanently.
 */
class GfModeService : Service() {
    private val wakeLockGuard = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var shuttingDown = false
    private var observersRegistered = false
    private val workObserver: (Boolean) -> Unit = { active -> updateWorkWakeLock(active) }
    private val activityObserver: (ActivityEvent) -> Unit = { event -> runCatching { updateNotification(ActivityNotificationPolicy.label(event)) }; Unit }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as GfApp
        if (!app.state.gfMode) {
            stopSelf()
            return START_NOT_STICKY
        }
        val notification = buildNotification(app.relayStatus())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        if (!observersRegistered) {
            observersRegistered = true
            app.activityLog.addListener(activityObserver)
            app.layer.workTracker.attach(workObserver)
        }
        return START_STICKY
    }

    private fun updateWorkWakeLock(active: Boolean) = synchronized(wakeLockGuard) {
        if (shuttingDown) return@synchronized
        runCatching {
            if (active) {
                val lock = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gf:agent-session").apply {
                        setReferenceCounted(false)
                        wakeLock = this
                    }
                // A timeout is a safety backstop, not a battery-soak guarantee.
                if (!lock.isHeld) lock.acquire(10 * 60 * 1000L)
            } else if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
            Unit
        }
        Unit
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "GF मोड",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "GF मोड के सक्रिय रहने पर यह सूचना दिखाई देती है।"
                setShowBadge(false)
            }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    private var lastNotificationText: String = ""

    @Synchronized private fun updateNotification(text: String) {
        if (shuttingDown || text == lastNotificationText) return
        lastNotificationText = text
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification((application as GfApp).relayStatus(), text))
    }

    private fun buildNotification(relay: String, latest: String? = null): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val pause = PendingIntent.getBroadcast(
            this,
            1,
            Intent(ACTION_PAUSE).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val setup = PendingIntent.getActivity(
            this,
            2,
            Intent(this, SetupActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_gf)
            .setContentTitle("GF मोड चालू है")
            .setContentText(latest ?: "रिले: $relay · 127.0.0.1:8787")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "GF रोकें", pause)
            .addAction(0, "तैयारी", setup)
        return builder.build()
    }

    override fun onDestroy() {
        // A copied ActivityLog listener may already be in flight: serialize its
        // final update with shutdown so it cannot resurrect the notification.
        synchronized(this) { shuttingDown = true }
        val app = application as GfApp
        if (observersRegistered) {
            app.layer.workTracker.detach(workObserver)
            app.activityLog.removeListener(activityObserver)
            observersRegistered = false
        }
        synchronized(wakeLockGuard) {
            runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
            wakeLock = null
        }
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // ColorOS may kill the task; keep service alive when GF Mode is ON.
        val app = application as GfApp
        if (app.state.gfMode) {
            val restart = Intent(applicationContext, GfModeService::class.java)
            val pending = PendingIntent.getService(
                this,
                99,
                restart,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
            )
            val alarm = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            alarm.set(
                android.app.AlarmManager.ELAPSED_REALTIME,
                android.os.SystemClock.elapsedRealtime() + 2000,
                pending,
            )
        }
        super.onTaskRemoved(rootIntent)
    }

    companion object {
        const val CHANNEL_ID = "gf_mode"
        const val NOTIFICATION_ID = 4242
        const val ACTION_PAUSE = "com.gfbrowser.action.PAUSE_GF"

        fun start(context: Context) {
            val intent = Intent(context, GfModeService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, GfModeService::class.java))
        }
    }
}
