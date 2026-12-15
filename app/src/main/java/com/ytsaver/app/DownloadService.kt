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
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 화면을 꺼도 계속 받도록 알림과 함께 도는 다운로드 서비스.
 * 설정한 개수(기본 4개)만큼 동시에 받는다.
 * 와이파이가 끊기면 멈춰서 기다리다가, 다시 연결되면 받던 데서 이어 받는다.
 * 안드로이드가 서비스를 강제로 끄면 START_STICKY로 다시 살아나서 이어 받는다.
 */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var workers = 0
    private var engine: Deferred<String?>? = null   // 엔진 준비 결과 (오류 메시지, 성공이면 null)
    @Volatile private var engineFailed = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastStartId = 0
    @Volatile private var lastNotif = 0L
    private var netJob: Job? = null
    private var waitLimit: Job? = null

    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = checkNetSoon()
        override fun onLost(network: Network) = checkNetSoon()
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = checkNetSoon()
    }

    /** 기다리는 중에 [모두 취소]를 누르면 서비스도 끝낸다 (일하는 중이면 일꾼이 알아서 끝낸다) */
    private val dmListener: () -> Unit = {
        synchronized(lock) { if (waitLimit != null && workers == 0 && !DownloadManager.isActive()) finishLocked() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        createChannels(this)
        DownloadManager.listeners.add(dmListener)
        try {
            getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(netCallback)
        } catch (e: Exception) {
            Log.w(TAG, "network callback", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(lock) {
            lastStartId = startId
            if (intent?.action == ACTION_CANCEL) DownloadManager.cancelAll()
            if (intent?.action == ACTION_MOBILE) DownloadManager.allowMobileNow()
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
            val why = Net.waitReason(this)
            if (why == null) resumeLocked() else waitLocked(why)
        }
        return START_STICKY
    }

    private fun resumeLocked() {
        waitLimit?.cancel()
        waitLimit = null
        DownloadManager.resume()
        acquireLocks()
        // 인터넷이 없을 때 실패한 준비는 다시 한다
        if (engine == null || engineFailed) {
            engineFailed = false
            engine = scope.async { prepareEngine() }
        }
        spawnWorkersLocked()
        updateNotif(force = true)
    }

    // ---- 와이파이(인터넷) 기다리기 ----

    /** 연결이 잠깐 끊겼다 붙는 건 무시하려고 조금 기다렸다가 확인한다 */
    private fun checkNetSoon() {
        synchronized(lock) {
            if (netJob != null) return
            netJob = scope.launch {
                delay(NET_SETTLE_MS)
                synchronized(lock) {
                    netJob = null   // 이 뒤에 또 바뀌면 다시 확인하도록
                    applyNetLocked()
                }
            }
        }
    }

    private fun applyNetLocked() {
        if (!DownloadManager.isActive()) return
        val why = Net.waitReason(this)
        if (why == null) {
            if (DownloadManager.waiting != null) resumeLocked()
        } else if (DownloadManager.waiting != why) waitLocked(why)
    }

    private fun waitLocked(why: String) {
        Log.i(TAG, "waiting: $why")
        DownloadManager.waitFor(why)
        releaseLocks()
        updateNotif(force = true)
        waitLimit?.cancel()
        // 오래 기다리게 되면 서비스는 끝내고, 연결되는 순간 안드로이드가 다시 깨워 주게 맡긴다
        waitLimit = scope.launch {
            delay(WAIT_LIMIT_MS)
            synchronized(lock) {
                if (DownloadManager.waiting != null) {
                    Watchdog.whenConnected(this@DownloadService, wifi = why == Net.WAIT_WIFI)
                    finishLocked()
                }
            }
        }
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
        engineFailed = true
        "준비하지 못했어요. 앱을 껐다 켜 주세요 (${e.message})"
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
                if (lowSpace()) break
                // 인터넷이 끊겼는데 다음 영상을 꺼내면 줄줄이 실패하니까 여기서 멈추고 기다린다
                val why = Net.waitReason(this)
                if (why != null) {
                    synchronized(lock) { if (DownloadManager.waiting != why) waitLocked(why) }
                    break
                }
                val task = DownloadManager.next() ?: break
                if (err != null) {
                    DownloadManager.finish(this, task, Downloader.Result.Failed(err))
                    continue
                }
                if (task.tries > 0) {
                    // 실패했던 영상은 조금 쉬었다가 다시
                    DownloadManager.setProgress(task.id, 0f, "다시 시도하는 중…")
                    delay(task.tries * 4000L)
                }
                val result = Downloader.download(this, task) { pct, stage ->
                    DownloadManager.setProgress(task.id, pct, stage)
                    updateNotif()
                }
                DownloadManager.finish(this, task, result)
                updateNotif(force = true)
            }
        } catch (e: Exception) {
            Log.e(TAG, "worker", e)
        } finally {
            if (!retired) synchronized(lock) {
                workers--
                if (DownloadManager.pendingCount() > 0 && !DownloadManager.paused) spawnWorkersLocked()
                else if (workers == 0 && DownloadManager.waiting == null) finishLocked()
            }
        }
    }

    /** 공간이 거의 없으면 받던 걸 대기열로 되돌리고 멈춘다 (남은 영상이 줄줄이 실패하지 않게) */
    private fun lowSpace(): Boolean {
        if (!MediaSaver.lowSpace(this)) return false
        if (DownloadManager.isActive() && !DownloadManager.paused) {
            DownloadManager.lastMessage = "휴대폰 저장 공간이 부족해서 멈췄어요. 본 영상을 지우고 앱을 다시 열면 이어서 받아요"
            DownloadManager.pauseAll()
        }
        return true
    }

    private fun finishLocked() {
        releaseLocks()
        waitLimit?.cancel()
        waitLimit = null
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
        val waiting = dm.waiting
        val title = when {
            waiting != null -> waiting
            total == 0 -> "받을 준비 중…"
            total == 1 -> "영상 받는 중"
            else -> "영상 받는 중 ($fin/$total)"
        }
        val lines = run.map { "${it.percent.toInt()}%  ${it.task.title.ifBlank { it.task.videoId }}" }
        val text = when {
            waiting != null -> "연결되면 남은 영상 ${total - fin}개를 이어서 받아요"
            run.isEmpty() -> Engine.message
            run.size == 1 -> "${run[0].task.title.ifBlank { run[0].task.videoId }} · ${run[0].stage}"
            else -> lines.joinToString("  |  ")
        }
        val pct = dm.overallPercent()
        fun action(code: Int, name: String): PendingIntent {
            val intent = Intent(this, DownloadService::class.java).setAction(name)
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            return if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(this, code, intent, flags)
            else PendingIntent.getService(this, code, intent, flags)
        }
        return NotificationCompat.Builder(this, CH_PROGRESS)
            .setSmallIcon(if (waiting == null) android.R.drawable.stat_sys_download else android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(if (run.size > 1) lines.joinToString("\n") else text))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openLibraryIntent(this))
            .apply {
                if (waiting == null) setProgress(1000, (pct.coerceIn(0f, 100f) * 10).toInt(), run.isEmpty() && fin == 0)
                if (waiting == Net.WAIT_WIFI) addAction(0, "모바일 데이터로 받기", action(2, ACTION_MOBILE))
            }
            .addAction(0, "모두 취소", action(1, ACTION_CANCEL))
            .build()
    }

    private fun showDoneNotification() {
        val dm = DownloadManager
        val total = dm.finishedCount()
        val stopped = dm.isActive()   // 아직 남았는데 멈춘 경우 (시간 제한, 저장 공간 부족)
        if (total == 0 && !stopped || dm.cancelled && !stopped) return
        val text = if (stopped && dm.waiting != null) {
            (if (dm.waiting == Net.WAIT_WIFI) "와이파이" else "인터넷") + "에 연결한 다음 앱을 열면 남은 영상을 이어서 받아요"
        } else if (stopped) dm.lastMessage else buildString {
            append("저장 ${dm.doneCount}개")
            if (dm.skipCount > 0) append(" · 건너뜀 ${dm.skipCount}개")
            if (dm.failed.isNotEmpty()) append(" · 못 받음 ${dm.failed.size}개")
        }
        val head = when {
            stopped -> "잠시 멈췄어요"
            dm.failed.isEmpty() -> "다 받았어요! 눌러서 보기"
            dm.doneCount == 0 -> "영상을 못 받았어요. 눌러서 이유 보기"
            else -> "다운로드가 끝났어요. 눌러서 보기"
        }
        val n = NotificationCompat.Builder(this, CH_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(head)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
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
        DownloadManager.listeners.remove(dmListener)
        try { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(netCallback) } catch (_: Exception) {}
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "DownloadService"
        const val ACTION_CANCEL = "com.ytsaver.app.CANCEL"
        const val ACTION_MOBILE = "com.ytsaver.app.MOBILE"
        private const val NET_SETTLE_MS = 3000L
        private const val WAIT_LIMIT_MS = 20 * 60_000L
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
                NotificationChannel(CH_PROGRESS, "받는 중 표시", NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(CH_DONE, "다 받으면 알림", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }

        fun openLibraryIntent(ctx: Context): PendingIntent = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, LibraryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
