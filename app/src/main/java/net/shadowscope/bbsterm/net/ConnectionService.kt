package net.shadowscope.bbsterm.net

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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import net.shadowscope.bbsterm.MainActivity
import net.shadowscope.bbsterm.R

/**
 * Keeps the BBS connection alive while the app is in the background.
 *
 * Android stops background apps' network access and may kill their process;
 * an app showing an ongoing "foreground service" notification is allowed to
 * keep running.  The notification shows which board is connected, opens the
 * terminal when tapped, and has a Hang up button.  The service follows
 * [Sessions.current] and stops itself as soon as nothing is connected.
 */
class ConnectionService : Service() {

    private var watched: Session? = null
    private val listener: () -> Unit = { onSessionState() }
    private val transferListener: (net.shadowscope.bbsterm.transfer.Transfer) -> Unit = { onTransfer(it) }
    private var lastTransferNote = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_HANG_UP) {
            Sessions.current?.disconnect()
            stopNow()
            return START_NOT_STICKY
        }
        val s = Sessions.current
        if (s == null || s.state == Session.State.DISCONNECTED) { stopNow(); return START_NOT_STICKY }
        ensureChannels(this)
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, ONGOING_ID, ongoing(s), type)
        if (watched !== s) {
            watched?.removeStateListener(listener)
            watched?.removeTransferListener(transferListener)
            watched = s
            s.addStateListener(listener)
            s.addTransferListener(transferListener)
        }
        return START_NOT_STICKY
    }

    private fun onSessionState() {
        val s = watched ?: return
        val nm = getSystemService(NotificationManager::class.java)
        if (s.state == Session.State.DISCONNECTED) {
            // a newer session may have replaced this one (Reconnect); only stop if not
            val cur = Sessions.current
            if (cur != null && cur !== s && cur.state != Session.State.DISCONNECTED) return
            if (!s.hungUpByUser && !appVisible) {
                nm.notify(DROPPED_ID, NotificationCompat.Builder(this, CH_EVENTS)
                    .setSmallIcon(R.drawable.ic_stat_terminal)
                    .setContentTitle("Disconnected from ${s.entry.name.ifBlank { s.entry.host }}")
                    .setContentText(s.statusMessage)
                    .setContentIntent(openApp())
                    .setAutoCancel(true)
                    .build())
            }
            stopNow()
        } else {
            nm.notify(ONGOING_ID, ongoing(s))
        }
    }

    /** Show download progress in the ongoing notification; say when one finishes in the background. */
    private fun onTransfer(t: net.shadowscope.bbsterm.transfer.Transfer) {
        val s = watched ?: return
        if (s.state == Session.State.DISCONNECTED) return
        val p = t.progress
        val now = System.currentTimeMillis()
        if (!p.finished && now - lastTransferNote < 1000) return
        lastTransferNote = now
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(ONGOING_ID, ongoing(s))
        if (p.finished && !appVisible) {
            nm.notify(TRANSFER_ID, NotificationCompat.Builder(this, CH_EVENTS)
                .setSmallIcon(R.drawable.ic_stat_terminal)
                .setContentTitle(when (p.status) {
                    net.shadowscope.bbsterm.transfer.Progress.Status.DONE -> if (p.upload) "Upload finished" else "Download finished"
                    net.shadowscope.bbsterm.transfer.Progress.Status.CANCELLED -> if (p.upload) "Upload cancelled" else "Download cancelled"
                    else -> if (p.upload) "Upload failed" else "Download failed"
                })
                .setContentText(when {
                    p.saved.isEmpty() -> p.message
                    p.upload -> "Sent " + p.saved.joinToString { it.name }
                    else -> p.saved.joinToString { it.name } + " · " + p.saved.first().location
                })
                .setContentIntent(openApp())
                .setAutoCancel(true)
                .build())
        }
    }

    private fun ongoing(s: Session): Notification {
        val hangUp = PendingIntent.getService(
            this, 1, Intent(this, ConnectionService::class.java).setAction(ACTION_HANG_UP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val name = s.entry.name.ifBlank { s.entry.host }
        val p = s.transfer?.progress
        val b = NotificationCompat.Builder(this, CH_CONNECTION)
        if (p != null && !p.finished) {
            val pct = if (p.fileSize > 0) (p.bytes * 100 / p.fileSize).toInt().coerceIn(0, 100) else -1
            b.setProgress(100, pct.coerceAtLeast(0), pct < 0)
            b.setSubText((if (p.upload) "Uploading" else "Downloading") + if (p.fileName.isNotEmpty()) " ${p.fileName}" else "")
        }
        return b
            .setSmallIcon(R.drawable.ic_stat_terminal)
            .setContentTitle(if (s.state == Session.State.CONNECTING) "Connecting to $name" else "Connected to $name")
            .setContentText("${s.entry.host}:${s.entry.port} · tap to return")
            .setContentIntent(openApp())
            .addAction(0, "Hang up", hangUp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun stopNow() {
        watched?.removeStateListener(listener)
        watched?.removeTransferListener(transferListener)
        watched = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        watched?.removeStateListener(listener)
        watched?.removeTransferListener(transferListener)
        super.onDestroy()
    }

    companion object {
        private const val ACTION_HANG_UP = "net.shadowscope.bbsterm.HANG_UP"
        private const val CH_CONNECTION = "connection"
        private const val CH_EVENTS = "events"
        private const val ONGOING_ID = 1
        private const val DROPPED_ID = 2
        private const val TRANSFER_ID = 3

        /** Set by MainActivity: is the app on screen? */
        @Volatile var appVisible = false

        /** Call after starting a session (while the app is on screen). */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, ConnectionService::class.java))
            } catch (_: Exception) {
                // not allowed right now (e.g. started from the background); the
                // connection still works, it just isn't protected in the background
            }
        }

        fun ensureChannels(c: Context) {
            val nm = c.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH_CONNECTION, "Connection", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while connected to a BBS, so the connection stays open in the background"
                setShowBadge(false)
            })
            nm.createNotificationChannel(NotificationChannel(CH_EVENTS, "Disconnects", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "When a BBS hangs up while the app is in the background"
            })
        }
    }
}
