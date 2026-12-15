package com.ytsaver.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** 지금 어떤 인터넷에 연결돼 있는지 */
object Net {
    /** MOBILE: 모바일 데이터나 다른 휴대폰 핫스팟처럼 쓴 만큼 요금이 나올 수 있는 연결 */
    enum class Kind { WIFI, MOBILE, NONE }

    const val WAIT_WIFI = "와이파이를 기다리는 중"
    const val WAIT_NET = "인터넷을 기다리는 중"

    fun kind(ctx: Context): Kind {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return Kind.WIFI
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return Kind.NONE) ?: return Kind.NONE
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return Kind.NONE
        return if (cm.isActiveNetworkMetered) Kind.MOBILE else Kind.WIFI
    }

    fun online(ctx: Context) = kind(ctx) != Kind.NONE

    /** 지금 받지 않고 기다려야 하는 까닭. 바로 받아도 되면 null */
    fun waitReason(ctx: Context): String? = when (kind(ctx)) {
        Kind.WIFI -> null
        Kind.MOBILE -> if (Prefs.get(ctx).wifiOnly && !DownloadManager.allowMobile) WAIT_WIFI else null
        Kind.NONE -> WAIT_NET
    }
}
