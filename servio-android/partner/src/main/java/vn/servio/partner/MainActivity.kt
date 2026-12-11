package vn.servio.partner

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.os.bundleOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import vn.servio.core.realtime.Realtime
import vn.servio.core.ui.chat.ChatFragment
import vn.servio.core.ui.MainHostActivity
import vn.servio.partner.data.model.QuoteAcceptedEvent
import vn.servio.partner.notifications.PartnerAlerts
import vn.servio.partner.ui.order.OrderDetailFragment
import javax.inject.Inject

/** ServioPartner. Tabs: PS-07 Newsfeed, PS-12 Báo giá, PS-13 Đơn hàng, PS-20 Tin nhắn, PS-21 Thu nhập. */
@AndroidEntryPoint
class MainActivity : MainHostActivity() {
    override val navGraphRes = R.navigation.nav_root
    override val bottomMenuRes = R.menu.bottom_nav
    override val topLevelDestinations = setOf(R.id.ps07, R.id.ps12, R.id.ps13, R.id.ps20, R.id.ps21)

    @Inject lateinit var realtime: Realtime
    @Inject lateinit var alerts: PartnerAlerts

    private var alertsJob: Job? = null
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Once in the main tabs, keep /hubs/orders open: a picked quote must reach the partner on any tab.
        navController.addOnDestinationChangedListener { _, destination, arguments ->
            alerts.openConversationId =
                if (destination.id == R.id.chat) arguments?.getString(ChatFragment.ARG_CONVERSATION_ID) else null
            if (destination.id !in topLevelDestinations || !tokenStore.hasSession) return@addOnDestinationChangedListener
            realtime.orders.start()
            startAlerts()
            lifecycleScope.launch { alerts.refresh() } // back from PS-28, a chat or an order: read state changed
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { alerts.unread.collect { badge(R.id.ps21, it) } }
                alerts.chatUnread.collect { badge(R.id.ps20, it) }
            }
        }
        openNotificationsIfAsked(intent)
        // F-ORD-01: the partner has 10 minutes to confirm, so say it right away instead of waiting for a tab change.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                realtime.orders.listen(EVENT_QUOTE_ACCEPTED, QuoteAcceptedEvent.serializer()).collect { event ->
                    val orderId = event.orderId ?: return@collect
                    if (navController.currentDestination?.id == R.id.ps14) return@collect
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle(R.string.quote_accepted_title)
                        .setMessage(R.string.quote_accepted_message)
                        .setNegativeButton(R.string.action_close, null)
                        .setPositiveButton(R.string.quote_accepted_open) { _, _ ->
                            navController.navigate(R.id.ps14, bundleOf(OrderDetailFragment.ARG_ORDER_ID to orderId))
                        }
                        .show()
                }
            }
        }
    }

    private fun badge(tab: Int, count: Int) {
        bottomNav.getOrCreateBadge(tab).apply {
            isVisible = count > 0
            number = count
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openNotificationsIfAsked(intent)
    }

    /** Heads-up notifications for the inbox, for as long as this activity lives (also in the background). */
    private fun startAlerts() {
        if (alertsJob?.isActive == true) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        alertsJob = lifecycleScope.launch { alerts.listen() }
    }

    /** A tap on one of [PartnerAlerts]' notifications: the inbox (PS-28) or the customer's chat. */
    private fun openNotificationsIfAsked(intent: Intent?) {
        if (intent == null || !tokenStore.hasSession) return
        intent.getStringExtra(EXTRA_OPEN_CHAT)?.let { conversationId ->
            intent.removeExtra(EXTRA_OPEN_CHAT)
            if (alerts.openConversationId != conversationId) {
                navController.navigate(R.id.chat, bundleOf(ChatFragment.ARG_CONVERSATION_ID to conversationId))
            }
            return
        }
        if (!intent.getBooleanExtra(EXTRA_OPEN_NOTIFICATIONS, false)) return
        intent.removeExtra(EXTRA_OPEN_NOTIFICATIONS)
        if (navController.currentDestination?.id != R.id.ps28) navController.navigate(R.id.ps28)
    }

    companion object {
        const val EXTRA_OPEN_NOTIFICATIONS = "open_notifications"
        const val EXTRA_OPEN_CHAT = "open_chat"
        private const val EVENT_QUOTE_ACCEPTED = "QuoteAccepted"
    }
}
