package dev.tether.app.notify

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.tether.app.MainActivity
import dev.tether.app.R
import dev.tether.app.data.BridgeEvent
import dev.tether.app.data.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/** Tells the user when a session needs them or is done, while they are looking elsewhere. */
class Notifier(private val context: Context, private val store: Store) {
    private val manager = NotificationManagerCompat.from(context)

    init {
        manager.createNotificationChannelsCompat(
            listOf(
                channel(NEEDS_YOU, NotificationManagerCompat.IMPORTANCE_HIGH, "Needs you", "Approvals and questions"),
                channel(FINISHED, NotificationManagerCompat.IMPORTANCE_DEFAULT, "Finished", "A session is done or has failed"),
                channel(CONNECTION, NotificationManagerCompat.IMPORTANCE_LOW, "Connection", "Shown while Tether listens for updates"),
            ),
        )
        store.attention.onEach(::show).launchIn(CoroutineScope(SupervisorJob() + Dispatchers.Main))
    }

    private fun channel(id: String, importance: Int, name: String, description: String) =
        NotificationChannelCompat.Builder(id, importance).setName(name).setDescription(description).build()

    @SuppressLint("MissingPermission") // areNotificationsEnabled covers it.
    private fun show(event: BridgeEvent.Attention) {
        if (!store.notify.value || !manager.areNotificationsEnabled()) return
        val needsYou = event.reason == "needs_you"
        val notification = NotificationCompat.Builder(context, if (needsYou) NEEDS_YOU else FINISHED)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(event.title)
            .setContentText(event.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(event.body))
            .setSubText(
                when (event.reason) {
                    "needs_you" -> "Needs you"
                    "failed" -> "Failed"
                    else -> "Finished"
                },
            )
            .setContentIntent(openIntent(event.sessionId))
            .setAutoCancel(true)
            // Commands and file names don't belong on a locked screen.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        manager.notify(event.sessionId, SESSION, notification)
    }

    fun clear(sessionId: String) = manager.cancel(sessionId, SESSION)

    fun connection(text: String): Notification =
        NotificationCompat.Builder(context, CONNECTION)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(text)
            .setContentIntent(openIntent(null))
            .setOngoing(true)
            .setSilent(true)
            .build()

    private fun openIntent(sessionId: String?): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(MainActivity.EXTRA_SESSION, sessionId)
        return PendingIntent.getActivity(
            context,
            sessionId.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private companion object {
        const val NEEDS_YOU = "needs_you"
        const val FINISHED = "finished"
        const val CONNECTION = "connection"
        const val SESSION = 1
    }
}
