package dev.tether.app.notify

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.tether.app.data.Link
import dev.tether.app.data.Store
import dev.tether.app.tether
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Keeps the connection open with the app closed, so notifications arrive without a push server. */
class WatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val store = tether.store
        if (!store.notify.value || store.pairing.value == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            show(text(store.link.value))
        } catch (e: IllegalStateException) {
            // Android sometimes refuses to restart this in the background; opening the app starts it again.
            Log.w("Tether", "Could not keep listening", e)
            stopSelf()
            return START_NOT_STICKY
        }
        store.acquire(Store.SERVICE)
        scope.launch {
            combine(store.link, store.notify) { link, on -> if (on) text(link) else null }
                .distinctUntilChanged()
                .collect { if (it == null) stopSelf() else show(it) }
        }
        return START_STICKY
    }

    private fun text(link: Link): String {
        val name = tether.store.pairing.value?.name ?: "your computer"
        return when (link) {
            Link.Online -> "Listening to $name"
            Link.Connecting -> "Connecting to $name"
            is Link.Offline -> link.message
        }
    }

    private fun show(text: String) {
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, 100, tether.notifier.connection(text), type)
    }

    override fun onDestroy() {
        scope.cancel()
        tether.store.release(Store.SERVICE)
    }

    companion object {
        /** Call while the app is on screen; Android doesn't allow it from the background. */
        fun start(context: Context) = ContextCompat.startForegroundService(context, Intent(context, WatchService::class.java))
    }
}
