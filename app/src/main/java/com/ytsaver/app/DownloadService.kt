package com.ytsaver.app

import android.annotation.SuppressLint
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
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 화면을 꺼도 계속 받도록 알림과 함께 도는 다운로드 서비스.
 * 설정한 개수(기본 4개)만큼 동시에 받는다.
 * 안드로이드가 서비스를 강제로 끄면 START_STICKY로 다시 살아나서 이어 받는다.
 */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var workers = 0
    private var engine: Deferred<String?>? = null   // 엔진 준비 결과 (오류 메시지, 성공이면 null)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastStartId = 0
    @Volatile private var lastNotif = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        createChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(lock) {
            lastStartId = startId
            if (intent?.action == ACTION_CANCEL) DownloadManager.cancelAll()
            try {
                startFg(buildNotification())
            } catch (e: Exception) {
                // 배터리 최적화 예외가 없으면 안드로이드 12+ 는 백그라운드에서 다시 시작하는 걸 막는다.
                // 대기열은 저장돼 있으니 다음에 앱을 열거나 허용되는 순간 이어서 받는다.
                Log.w(TAG, "startForeground not allowed", e)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            if (!DownloadManager.isActive()) {
                if (workers == 0) finishLocked()
                return START_NOT_STICKY
            }
            DownloadManager.resume()
            acquireLocks()
            if (engine == null) engine = scope.async { prepareEngine() }
            spawnWorkersLocked()
        }
        return START_STICKY
    }

    private fun startFg(n: Notification) {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        ServiceCompat.startForeground(this, NOTIF_PROGRESS, n, type)
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        if (wakeLock?.isHeld != true) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ytsaver:download").apply { acquire() }
        }
        if (wifiLock?.isHeld != true) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ytsaver:wifi").apply { acquire() }
        }
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
    }

    private suspend fun prepareEngine(): String? = try {
        updateNotif(force = true)
        Engine.ensureReady(this)
        null
    } catch (e: Exception) {
        Log.e(TAG, "engine", e)
        "다운로드 엔진을 준비하지 못했어요: ${e.message}"
    }

    /** 동시에 받을 개수만큼 일꾼을 띄운다 (lock 안에서 호출) */
    private fun spawnWorkersLocked() {
        val want = Prefs.get(this).parallel.coerceIn(1, MAX_PARALLEL)
        val n = minOf(want - workers, DownloadManager.pendingCount())
        for (i in 0 until n) {
            workers++
            // 한꺼번에 몰리지 않게 조금씩 간격을 두고 시작
            scope.launch { worker(startDelay = i * 800L) }
        }
    }

    private suspend fun worker(startDelay: Long) {
        var retired = false
        try {
            val err = engine?.await()
            if (startDelay > 0) delay(startDelay)
            while (scope.isActive) {
                // 동시 개수를 줄였으면 남는 일꾼은 여기서 그만둔다
                synchronized(lock) {
                    if (workers > Prefs.get(this).parallel.coerceIn(1, MAX_PARALLEL)) { workers--; retired = true }
                }
                if (retired) return
                val task = DownloadManager.next() ?: break
                if (err != null) {
                    DownloadManager.finish(task, Downloader.Result.Failed(err))
                    continue
                }
                val result = Downloader.download(this, task) { pct, stage ->
                    DownloadManager.setProgress(task.id, pct, stage)
                    updateNotif()
                }
                DownloadManager.finish(task, result)
                updateNotif(force = true)
            }
        } catch (e: Exception) {
            Log.e(TAG, "worker", e)
        } finally {
            if (!retired) synchronized(lock) {
                workers--
                if (workers == 0) {
                    if (DownloadManager.pendingCount() > 0 && !DownloadManager.paused) spawnWorkersLocked()
                    else finishLocked()
                }
            }
        }
    }

    private fun finishLocked() {
        releaseLocks()
        if (!DownloadManager.isActive()) Watchdog.cancel(this)
        showDoneNotification()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // 그사이 새로 시작 요청이 왔으면(새 startId) 멈추지 않는다
        stopSelf(lastStartId)
    }

    private fun updateNotif(force: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastNotif < 700) return
        lastNotif = now
        try {
            NotificationManagerCompat.from(this).notify(NOTIF_PROGRESS, buildNotification())
        } catch (_: SecurityException) {
        }
    }

    private fun buildNotification(): Notification {
        val dm = DownloadManager
        val run = dm.runningList()
        val total = dm.totalInSession()
        val fin = dm.finishedCount()
        val title = when {
            total == 0 -> "다운로드 준비 중…"
            run.size > 1 -> "받는 중 $fin/$total · ${run.size}개 동시에"
            else -> "받는 중 $fin/$total"
        }
        val lines = run.map { "${it.percent.toInt()}%  ${it.task.title.ifBlank { it.task.videoId }}" }
        val text = when {
            run.isEmpty() -> Engine.message
            run.size == 1 -> "${run[0].task.title.ifBlank { run[0].task.videoId }} · ${run[0].stage}"
            else -> lines.joinToString("  |  ")
        }
        val pct = dm.overallPercent()
        val cancelIntent = Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val cancel = if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(this, 1, cancelIntent, flags)
        else PendingIntent.getService(this, 1, cancelIntent, flags)
        return NotificationCompat.Builder(this, CH_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(if (run.size > 1) lines.joinToString("\n") else text))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openLibraryIntent(this))
            .setProgress(1000, (pct.coerceIn(0f, 100f) * 10).toInt(), run.isEmpty() && fin == 0)
            .addAction(0, "모두 취소", cancel)
            .build()
    }

    private fun showDoneNotification() {
        val dm = DownloadManager
        val total = dm.finishedCount()
        if (total == 0) return
        val text = buildString {
            append("저장 ${dm.doneCount}개")
            if (dm.skipCount > 0) append(" · 건너뜀 ${dm.skipCount}개")
            if (dm.failed.isNotEmpty()) append(" · 실패 ${dm.failed.size}개")
        }
        val n = NotificationCompat.Builder(this, CH_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(if (dm.isActive()) "다운로드 멈춤" else "다운로드 끝")
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openLibraryIntent(this))
            .build()
        try {
            NotificationManagerCompat.from(this).notify(NOTIF_DONE, n)
        } catch (_: SecurityException) {
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // 안드로이드 15: 데이터 동기화 서비스는 하루 6시간 제한. 받던 영상은 대기열로 되돌리고 멈춘다.
        DownloadManager.lastMessage = "안드로이드 시간 제한(6시간)으로 멈췄어요. 앱을 다시 열면 이어서 받아요"
        DownloadManager.pauseAll()
        synchronized(lock) { finishLocked() }
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "DownloadService"
        const val ACTION_CANCEL = "com.ytsaver.app.CANCEL"
        const val CH_PROGRESS = "progress"
        const val CH_DONE = "done"
        const val NOTIF_PROGRESS = 1
        const val NOTIF_DONE = 2
        const val MAX_PARALLEL = 6

        @Volatile var running = false
            private set

        fun createChannels(ctx: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CH_PROGRESS, "다운로드 진행", NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(CH_DONE, "다운로드 완료", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }

        fun openLibraryIntent(ctx: Context): PendingIntent = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, LibraryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
