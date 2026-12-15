package com.ytsaver.app

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Library.load(this)
        Watched.load(this)
        History.load(this)
        DownloadManager.load(this)
        Importer.checkFirstRun(this)
        Engine.warmUp(this)
        scope.launch { Housekeeping.onAppStart(this@App) }
    }

    companion object {
        /** 앱 전체에서 쓰는 백그라운드 작업 범위 */
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
