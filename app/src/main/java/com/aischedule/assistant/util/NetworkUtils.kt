package com.aischedule.assistant.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build

object NetworkUtils {
    /** Wi-Fi 또는 모바일 데이터(LTE/5G) 등 인터넷 연결 여부 */
    fun isNetworkAvailable(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                (
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    )
        }
        @Suppress("DEPRECATION")
        val info = cm.activeNetworkInfo
        @Suppress("DEPRECATION")
        return info?.isConnected == true
    }

    /**
     * 현재 기본 경로가 직접 Wi-Fi일 때만 해당 Network를 반환합니다.
     * VPN이나 Wi-Fi/셀룰러가 함께 표시되는 경로는 모바일 폴백 가능성을 없애기 위해 거부합니다.
     */
    fun activeWifiNetwork(context: Context): Network? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(network) ?: return null
        val directWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        return network.takeIf { directWifi }
    }

    /** 실제 Wi-Fi 전송 경로인지 확인합니다. 모바일 데이터·VPN·Ethernet은 제외합니다. */
    fun isWifiConnected(context: Context): Boolean = activeWifiNetwork(context) != null

    @Deprecated("Use isNetworkAvailable", ReplaceWith("isNetworkAvailable(context)"))
    fun isOnWifi(context: Context): Boolean = isNetworkAvailable(context)
}
