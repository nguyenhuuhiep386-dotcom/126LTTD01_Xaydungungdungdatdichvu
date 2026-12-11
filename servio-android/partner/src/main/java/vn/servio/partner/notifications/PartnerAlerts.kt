package vn.servio.partner.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import vn.servio.core.data.model.MessageType
import vn.servio.core.data.model.SenderRole
import vn.servio.core.data.repository.ChatRepository
import vn.servio.core.network.ApiResult
import vn.servio.core.realtime.Realtime
import vn.servio.partner.MainActivity
import vn.servio.partner.R
import vn.servio.partner.data.model.AppNotification
import vn.servio.partner.data.repository.AccountRepository
import javax.inject.Inject
import javax.inject.Singleton
import vn.servio.core.R as CoreR

/**
 * PS-28 bell: [unread] feeds the badges, and every inbox row the backend pushes on /hubs/orders ("Notification")
 * pops up as a heads-up notification with the Servio sound (channel [CHANNEL_ID]). PS-20: [chatUnread] feeds the
 * "Tin nhắn" badge, and a customer's message pops up the same way unless that chat is open ([openConversationId]).
 *
 * ponytail: only while the app process is alive (the hub is open); alerts with the app killed need FCM, which needs a
 * Firebase project + google-services.json. The backend already sends FCM once devices register a token.
 */
@Singleton
class PartnerAlerts @Inject constructor(
    @ApplicationContext private val context: Context,
    private val realtime: Realtime,
    private val accounts: AccountRepository,
    private val chat: ChatRepository,
) {
    private val _unread = MutableStateFlow(0)
    val unread: StateFlow<Int> = _unread.asStateFlow()

    private val _chatUnread = MutableStateFlow(0)
    val chatUnread: StateFlow<Int> = _chatUnread.asStateFlow()

    /** The conversation shown on screen right now (set by MainActivity), so its messages do not ring. */
    @Volatile var openConversationId: String? = null

    suspend fun refresh() {
        (accounts.unreadNotifications() as? ApiResult.Success)?.let { _unread.value = it.data }
        (chat.unreadCount() as? ApiResult.Success)?.let { _chatUnread.value = it.data }
    }

    /** Runs until the caller's scope is cancelled. */
    suspend fun listen() = coroutineScope {
        ensureChannel()
        realtime.orders.start()
        refresh()
        launch { realtime.orders.reconnected.collect { refresh() } } // events missed while offline are not replayed
        launch { chat.reconnected().collect { refresh() } }
        launch {
            chat.incoming().collect { message ->
                if (message.senderRole != SenderRole.CUSTOMER) return@collect
                refresh()
                if (message.conversationId == openConversationId) return@collect
                val body = when (message.type) {
                    MessageType.IMAGE -> context.getString(R.string.alerts_chat_image)
                    else -> message.content
                }
                show(message.conversationId.hashCode(), context.getString(R.string.alerts_chat_title), body) {
                    putExtra(MainActivity.EXTRA_OPEN_CHAT, message.conversationId)
                }
            }
        }
        realtime.orders.listen(EVENT, AppNotification.serializer()).collect { notification ->
            _unread.update { it + 1 }
            show(notification.id.hashCode(), notification.title, notification.body) {
                putExtra(MainActivity.EXTRA_OPEN_NOTIFICATIONS, true)
            }
        }
    }

    /** One heads-up notification; [target] says where a tap goes. Same [id] replaces the previous one (one per chat). */
    private fun show(id: Int, title: String, body: String, target: Intent.() -> Unit) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return // POST_NOTIFICATIONS refused: the badge still counts it
        val open = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .apply(target)
        val pending = PendingIntent.getActivity(
            context, id, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val built = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bell)
            .setColor(context.getColor(CoreR.color.servio_text_accent))
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH) // heads-up below Android 8 channels too
            .setSound(soundUri())
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        try {
            manager.notify(id, built)
        } catch (_: SecurityException) {
            // Permission revoked between the check and the call.
        }
    }

    private fun ensureChannel() {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, context.getString(R.string.alerts_channel), NotificationManager.IMPORTANCE_HIGH).apply {
            description = context.getString(R.string.alerts_channel_description)
            setSound(
                soundUri(),
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            enableVibration(true)
        }
        manager.createNotificationChannel(channel)
    }

    private fun soundUri(): Uri =
        Uri.parse("${ContentResolver.SCHEME_ANDROID_RESOURCE}://${context.packageName}/${R.raw.servio_alert}")

    private companion object {
        const val EVENT = "Notification"

        /** A channel's sound is fixed once created: change the id if the sound ever changes. */
        const val CHANNEL_ID = "servio_alerts_v1"
    }
}
