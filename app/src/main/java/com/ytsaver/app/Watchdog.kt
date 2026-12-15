package com.ytsaver.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * 받을 영상이 남아 있는데 다운로드 서비스가 죽어 있으면 다시 살린다.
 *  - 15분마다 확인 (휴대폰을 껐다 켜도 안드로이드가 기억했다가 다시 실행)
 *  - 휴대폰이 켜지면 인터넷 연결되는 대로 바로 한 번 확인
 * 백그라운드에서 서비스를 다시 띄우려면 "배터리 최적화 제외"가 허용돼 있어야 한다(안드로이드 12+).
 */
object Watchdog {
    private const val PERIODIC = "download-watchdog"
    private const val ONCE = "download-watchdog-once"

    private val net = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun schedule(ctx: Context) {
        try {
            val req = PeriodicWorkRequestBuilder<WatchdogWorker>(15, TimeUnit.MINUTES)
                .setConstraints(net)
                .setInitialDelay(15, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req)
        } catch (e: Exception) {
            Log.w("Watchdog", "schedule", e)
        }
    }

    fun checkSoon(ctx: Context) {
        try {
            val req = OneTimeWorkRequestBuilder<WatchdogWorker>().setConstraints(net).build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(ONCE, ExistingWorkPolicy.REPLACE, req)
        } catch (e: Exception) {
            Log.w("Watchdog", "checkSoon", e)
        }
    }

    /** 와이파이(인터넷)에 연결되는 순간 이어서 받기 */
    fun whenConnected(ctx: Context, wifi: Boolean) {
        try {
            val c = Constraints.Builder().setRequiredNetworkType(if (wifi) NetworkType.UNMETERED else NetworkType.CONNECTED).build()
            val req = OneTimeWorkRequestBuilder<WatchdogWorker>().setConstraints(c).build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(ONCE, ExistingWorkPolicy.REPLACE, req)
        } catch (e: Exception) {
            Log.w("Watchdog", "whenConnected", e)
        }
    }

    fun cancel(ctx: Context) {
        try {
            WorkManager.getInstance(ctx).cancelUniqueWork(PERIODIC)
        } catch (_: Exception) {
        }
    }
}

class WatchdogWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        if (!DownloadManager.isActive()) {
            Watchdog.cancel(ctx)
            return Result.success()
        }
        if (!DownloadService.running && !MediaSaver.lowSpace(ctx) && Net.waitReason(ctx) == null) {
            try {
                DownloadManager.startService(ctx)
                Log.i("Watchdog", "restarted download service")
            } catch (e: Exception) {
                // 배터리 최적화 예외가 없으면 막힐 수 있다 → 다음에 앱을 열 때 이어 받음
                Log.w("Watchdog", "could not restart service", e)
            }
        }
        return Result.success()
    }
}

/** 휴대폰을 다시 켰을 때 남은 다운로드 이어 받기 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != "android.intent.action.QUICKBOOT_POWERON") return
        if (DownloadManager.isActive()) Watchdog.checkSoon(context)
    }
}
