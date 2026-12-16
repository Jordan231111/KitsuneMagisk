package com.topjohnwu.magisk.core.utils

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.getSystemService
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.ktx.registerRuntimeReceiver

// All callbacks are serialized on the main thread. Compare routes, not just
// connectivity. A switch from mobile data to Wi-Fi can leave both validated.
internal class NetworkChanges<N : Any>(private val publish: (Boolean) -> Unit) {
    private var current: N? = null
    private var observed = false
    private var started = 0
    private var refreshOnReturn = false

    fun update(route: N?, force: Boolean = false) {
        if (!force && observed && current == route) return
        observed = true
        current = route
        publish(route != null)
    }

    fun start(route: N?) {
        started++
        update(route, refreshOnReturn)
        refreshOnReturn = false
    }

    fun stop(recreating: Boolean) {
        if (--started == 0) refreshOnReturn = !recreating
    }
}

class NetworkObserver(context: Context) {
    private val manager = context.getSystemService<ConnectivityManager>()!!
    private val main = Handler(Looper.getMainLooper())
    private val changes = NetworkChanges<Network> { connected ->
        Info.resetUpdate()
        Info.isConnected.postValue(connected)
    }
    private var idle = context.isIdleMode()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            // Before Android 8 the initial capability report is not guaranteed.
            if (Build.VERSION.SDK_INT < 26) main.post { changes.update(currentRoute()) }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (Build.VERSION.SDK_INT >= 24) {
                val valid = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                main.post { changes.update(network.takeIf { valid && !idle }) }
            }
        }

        override fun onLost(network: Network) {
            main.post { changes.update(currentRoute()) }
        }
    }

    private fun Context.isIdleMode(): Boolean {
        val pwm = getSystemService<PowerManager>() ?: return true
        return pwm.isDeviceIdleMode && !pwm.isIgnoringBatteryOptimizations(packageName)
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            idle = context.isIdleMode()
            changes.update(currentRoute())
        }
    }

    init {
        if (Build.VERSION.SDK_INT >= 24) {
            manager.registerDefaultNetworkCallback(networkCallback)
        } else {
            // Android 6 reports all matching routes. Resample the default route
            // outside the callback when a network gains or loses validation.
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                .build()
            manager.registerNetworkCallback(request, networkCallback)
        }
        val filter = IntentFilter(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        context.applicationContext.registerRuntimeReceiver(receiver, filter)
        changes.update(currentRoute())
    }

    private fun currentRoute(): Network? {
        if (idle) return null
        val network = manager.activeNetwork ?: return null
        return network.takeIf {
            manager.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }
    }

    fun onActivityStarted() = changes.start(currentRoute())

    fun onActivityStopped(recreating: Boolean) = changes.stop(recreating)

    companion object {
        fun init(context: Context) = NetworkObserver(context)
    }
}
