package com.ytsaver.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast

/** 배터리 최적화에서 빠져 있으면 화면을 꺼도, 다른 앱을 써도 다운로드가 안 끊긴다 */
object Battery {
    fun exempt(ctx: Context): Boolean =
        ctx.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(ctx.packageName) == true

    @SuppressLint("BatteryLife")
    fun request(act: Activity) {
        val pkg = Uri.parse("package:${act.packageName}")
        try {
            act.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg))
        } catch (e: Exception) {
            try {
                act.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg))
                Toast.makeText(act, "[배터리] → [제한 없음]을 골라 주세요", Toast.LENGTH_LONG).show()
            } catch (_: Exception) {
            }
        }
    }
}
