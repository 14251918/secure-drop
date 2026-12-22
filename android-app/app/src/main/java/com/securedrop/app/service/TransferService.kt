package com.securedrop.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.securedrop.app.net.PhoneHostServer
import com.securedrop.app.net.ReceiveEngine
import com.securedrop.app.net.TransferEngine

/**
 * Foreground transfer service with guaranteed clean notification dismissal:
 * - Active transfer runs on ID_ONGOING (4711) with setOngoing(true).
 * - On completion/cancel/error: calls stopForeground(STOP_FOREGROUND_REMOVE) so the sticky FGS
 *   notification is completely destroyed, then posts a separate, normal, swipeable & Clear-All
 *   dismissible summary notification on ID_RESULT (4712) with setOngoing(false) + setAutoCancel(true).
 */
class TransferService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile private var isRx: Boolean = false
    @Volatile private var isHost: Boolean = false
    @Volatile private var hostMonitorThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            TransferEngine.cancel()
            ReceiveEngine.cancel()
            if (PhoneHostServer.isRunning) {
                PhoneHostServer.stop()
            }
            return START_NOT_STICKY
        }
        ensureChannels(this)
        // Clear any old finished summary when a new transfer starts
        nm().cancel(ID_RESULT)

        val mode = intent?.getStringExtra(EXTRA_MODE)
        if (mode == MODE_HOST) {
            val initial = buildOngoingNotification(
                text = PhoneHostServer.notificationLine(),
                pct = 0,
                indeterminate = false,
                icon = ICON_RX,
                cancelLabel = "Остановить"
            )
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(ID_ONGOING, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(ID_ONGOING, initial)
            }
            if (!PhoneHostServer.isRunning) {
                removeForegroundAndStop()
                return START_NOT_STICKY
            }
            isHost = true
            acquireLocks()
            if (hostMonitorThread?.isAlive != true) {
                hostMonitorThread = Thread({
                    while (PhoneHostServer.isRunning) {
                        val st = PhoneHostServer.state.value
                        nm().notify(
                            ID_ONGOING,
                            buildOngoingNotification(
                                text = PhoneHostServer.notificationLine(),
                                pct = if (st.receivingActive) st.rxPercent else 0,
                                indeterminate = false,
                                icon = ICON_RX,
                                cancelLabel = "Остановить"
                            )
                        )
                        try {
                            Thread.sleep(700)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                    isHost = false
                    releaseLocks()
                    removeForegroundAndStop()
                }, "sd-host-monitor").apply { start() }
            }
            return START_NOT_STICKY
        }

        val wantRx = mode == MODE_RX
        val initial = buildOngoingNotification(
            text = if (wantRx) "Подключение..." else "Подготовка передачи...",
            pct = 0,
            indeterminate = true,
            icon = if (wantRx) ICON_RX else ICON_TX
        )
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(ID_ONGOING, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(ID_ONGOING, initial)
        }

        val claimed = if (wantRx) ReceiveEngine.claim() else TransferEngine.claim()
        if (!claimed) {
            if (!TransferEngine.running && !ReceiveEngine.running) {
                removeForegroundAndStop()
            }
            return START_NOT_STICKY
        }

        isRx = wantRx
        acquireLocks()

        Thread({
            val worker = Thread({
                try {
                    if (isRx) ReceiveEngine.run(applicationContext) else TransferEngine.run(applicationContext)
                } catch (_: Exception) {}
            }, "sd-svc-worker")
            worker.start()

            while (worker.isAlive) {
                if (isRx) ReceiveEngine.tickSpeed() else TransferEngine.tickSpeed()
                val text = if (isRx) ReceiveEngine.notificationLine(false) else TransferEngine.notificationLine(false)
                val pct = if (isRx) ReceiveEngine.percent() else TransferEngine.percent()
                nm().notify(
                    ID_ONGOING,
                    buildOngoingNotification(text, pct, false, if (isRx) ICON_RX else ICON_TX)
                )
                try {
                    worker.join(600)
                } catch (_: InterruptedException) {
                    break
                }
            }
            finishService()
        }, "sd-svc-monitor").start()

        return START_NOT_STICKY
    }

    private fun finishService() {
        releaseLocks()
        // Remove foreground notification cleanly so completed summary can be dismissed
        stopForeground(STOP_FOREGROUND_REMOVE)
        nm().cancel(ID_ONGOING)

        val good = if (isRx) ReceiveEngine.succeeded() else TransferEngine.succeeded()
        val icon = when {
            !good -> android.R.drawable.stat_notify_error
            isRx -> android.R.drawable.stat_sys_download_done
            else -> android.R.drawable.stat_sys_upload_done
        }
        val summary = if (isRx) ReceiveEngine.notificationLine(true) else TransferEngine.notificationLine(true)
        nm().notify(ID_RESULT, buildResultNotification(summary, icon))
        stopSelf()
    }

    private fun removeForegroundAndStop() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        nm().cancel(ID_ONGOING)
        stopSelf()
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "securedrop:transfer").apply {
                acquire(6 * 60 * 60 * 1000L)
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wm.createWifiLock(mode, "securedrop:wifi").apply { acquire() }
        } catch (_: Exception) {}
    }

    private fun releaseLocks() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wakeLock = null
        wifiLock = null
    }

    override fun onDestroy() {
        releaseLocks()
        nm().cancel(ID_ONGOING)
        super.onDestroy()
    }

    private fun nm() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun launchIntent(): PendingIntent? {
        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return null
        return PendingIntent.getActivity(
            this, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun cancelIntent(): PendingIntent {
        val i = Intent(this, TransferService::class.java).apply { action = ACTION_CANCEL }
        return PendingIntent.getService(
            this, 1, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    @Suppress("DEPRECATION")
    private fun buildOngoingNotification(
        text: String,
        pct: Int,
        indeterminate: Boolean,
        icon: Int,
        cancelLabel: String = "Отмена"
    ): Notification {
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH_ONGOING) else Notification.Builder(this)
        b.setSmallIcon(icon)
            .setContentTitle("Secure Drop")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, cancelLabel, cancelIntent()).build())
        if (indeterminate || pct > 0) {
            b.setProgress(100, pct, indeterminate)
        }
        launchIntent()?.let { b.setContentIntent(it) }
        return b.build()
    }

    @Suppress("DEPRECATION")
    private fun buildResultNotification(text: String, icon: Int): Notification {
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH_RESULT) else Notification.Builder(this)
        b.setSmallIcon(icon)
            .setContentTitle("Secure Drop")
            .setContentText(text)
            .setOngoing(false)
            .setAutoCancel(true)
        launchIntent()?.let { b.setContentIntent(it) }
        return b.build()
    }

    companion object {
        const val ID_ONGOING = 4711
        const val ID_RESULT = 4712
        const val CH_ONGOING = "securedrop_ongoing"
        const val CH_RESULT = "securedrop_result"
        const val EXTRA_MODE = "mode"
        const val MODE_RX = "rx"
        const val MODE_HOST = "host"
        const val ACTION_CANCEL = "com.securedrop.app.action.CANCEL"
        private const val ICON_TX = android.R.drawable.stat_sys_upload
        private const val ICON_RX = android.R.drawable.stat_sys_download

        fun ensureChannels(ctx: Context) {
            if (Build.VERSION.SDK_INT >= 26) {
                val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                mgr.createNotificationChannel(
                    NotificationChannel(CH_ONGOING, "Активная передача", NotificationManager.IMPORTANCE_LOW)
                )
                mgr.createNotificationChannel(
                    NotificationChannel(CH_RESULT, "Завершенные передачи", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
        }

        fun clearResultNotification(ctx: Context) {
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.cancel(ID_RESULT)
        }

        fun launch(ctx: Context, isReceive: Boolean) {
            val i = Intent(ctx, TransferService::class.java)
            if (isReceive) i.putExtra(EXTRA_MODE, MODE_RX)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun launchHost(ctx: Context) {
            val i = Intent(ctx, TransferService::class.java).putExtra(EXTRA_MODE, MODE_HOST)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }
}
