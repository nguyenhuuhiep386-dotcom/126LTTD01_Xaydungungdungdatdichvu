package vn.servio.partner.ui.order

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.RadioGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.radiobutton.MaterialRadioButton
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import vn.servio.core.ui.chat.ChatFragment
import vn.servio.core.utils.Money
import vn.servio.core.utils.Dialer
import vn.servio.core.utils.UiState
import vn.servio.core.utils.collectWhenStarted
import vn.servio.partner.R
import vn.servio.partner.data.location.DeviceLocation
import vn.servio.partner.data.model.OrderDetail
import vn.servio.partner.data.model.OrderStatus
import vn.servio.partner.data.repository.ConsentPurpose
import vn.servio.partner.data.repository.ConsentRepository
import vn.servio.partner.databinding.FragmentOrderDetailBinding
import vn.servio.partner.databinding.ItemStatusRowBinding
import vn.servio.partner.tracking.LocationTrackingService
import vn.servio.partner.ui.common.LoadStatus
import vn.servio.partner.ui.common.Texts
import vn.servio.partner.ui.common.withConsent
import vn.servio.partner.ui.order.OrderDetailViewModel.DisputeChoice
import vn.servio.partner.ui.order.OrderDetailViewModel.Event
import java.time.Duration
import java.time.ZonedDateTime
import javax.inject.Inject

/** PS-14 Chi tiết đơn (đối tác). One screen for every status; the bottom buttons follow the assignment status. */
@AndroidEntryPoint
class OrderDetailFragment : Fragment(R.layout.fragment_order_detail) {

    @Inject lateinit var deviceLocation: DeviceLocation
    @Inject lateinit var consents: ConsentRepository

    private val viewModel: OrderDetailViewModel by viewModels()
    private var countdownJob: Job? = null

    /** Location for #67 and the trip; notifications so the tracking notice is visible (Android 13+). */
    private val tripPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            val location = DeviceLocation.PERMISSIONS.any { grants[it] == true } || deviceLocation.hasPermission
            if (location) {
                viewModel.startMoving()
            } else {
                view?.let { Snackbar.make(it, R.string.order_trip_needs_location, Snackbar.LENGTH_LONG).show() }
            }
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val binding = FragmentOrderDetailBinding.bind(view)
        binding.toolbar.setNavigationOnClickListener { findNavController().navigateUp() }
        binding.swipeRefresh.setOnRefreshListener { viewModel.load(showSpinner = false) }

        collectWhenStarted(viewModel.state) { state ->
            binding.swipeRefresh.isRefreshing = false
            LoadStatus.bind(binding.status, state, binding.swipeRefresh) { viewModel.load() }
            binding.actionBar.isVisible = state is UiState.Content
            if (state is UiState.Content) bind(binding, state.data)
        }
        collectWhenStarted(viewModel.busy) { busy ->
            binding.primaryButton.isEnabled = !busy
            binding.secondaryButton.isEnabled = !busy
        }
        collectWhenStarted(viewModel.events) { event ->
            when (event) {
                is Event.Message -> Snackbar.make(view, event.text, Snackbar.LENGTH_LONG).show()
                is Event.StartedMoving -> {
                    LocationTrackingService.start(requireContext(), viewModel.orderId, event.assignmentId)
                    openNavigation()
                }
                Event.DisputeSent -> Snackbar.make(view, R.string.dispute_sent, Snackbar.LENGTH_LONG).show()
                Event.Rejected -> {
                    Snackbar.make(view, R.string.order_rejected, Snackbar.LENGTH_LONG).show()
                    findNavController().navigateUp()
                }
                Event.Cancelled -> {
                    LocationTrackingService.stop(requireContext())
                    Snackbar.make(view, R.string.order_cancelled_by_me, Snackbar.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onDestroyView() {
        countdownJob?.cancel()
        super.onDestroyView()
    }

    private fun bind(binding: FragmentOrderDetailBinding, content: OrderDetailViewModel.Content) {
        val order = content.order
        val assignment = order.assignment
        // A case freezes the whole order (DISPUTED) while the assignment keeps its own step: show the freeze.
        val status = if (order.status == OrderStatus.DISPUTED) OrderStatus.DISPUTED else assignment?.status ?: order.status
        val context = requireContext()
        binding.toolbar.title = getString(R.string.order_code, order.code)

        binding.title.text = order.title
        binding.category.text = order.categoryName
        val start = Texts.parse(assignment?.reservedStartAt ?: order.scheduledStartAt)
        binding.schedule.text = start?.let { getString(R.string.order_schedule, Texts.time(it), Texts.dayLabel(context, it)) }
            ?: getString(R.string.schedule_now)
        binding.address.text = order.address
        binding.addressNote.isVisible = status == OrderStatus.PENDING
        binding.description.text = order.description
        binding.description.isVisible = order.description.isNotBlank()

        val customer = order.customer
        binding.customerName.text = customer.displayName
        binding.customerInitial.text = customer.displayName.split(' ').filter { it.isNotBlank() }
            .takeLast(2).joinToString("") { it.take(1).uppercase() }
        binding.customerPhone.isVisible = customer.phoneNumber != null
        binding.customerPhone.text = customer.phoneNumber
        binding.callButton.isVisible = customer.phoneNumber != null
        binding.callButton.setOnClickListener {
            customer.phoneNumber?.let { Dialer.dial(this, it) }
        }
        binding.chatButton.isVisible = order.conversationId != null
        binding.chatButton.setOnClickListener {
            order.conversationId?.let {
                findNavController().navigate(R.id.chat, bundleOf(ChatFragment.ARG_CONVERSATION_ID to it))
            }
        }

        bindPricing(binding.pricing, order)
        binding.timeline.removeAllViews()
        content.timeline.forEach { entry ->
            addRow(binding.timeline, getString(OrderTexts.status(entry.status)), Texts.dateTime(entry.createdAt))
        }
        binding.trackingNote.isVisible = status == OrderStatus.ACCEPTED || status == OrderStatus.ON_THE_WAY
        bindState(binding, order, status)
        bindActions(binding, order, status)
        bindDispute(binding, content, status)
    }

    /** "Khiếu nại" in the toolbar while a case can be opened; the state card says how an open or closed case stands. */
    private fun bindDispute(binding: FragmentOrderDetailBinding, content: OrderDetailViewModel.Content, status: OrderStatus) {
        val open = content.disputes.firstOrNull { it.isOpen }
        val closed = content.disputes.firstOrNull { !it.isOpen && it.status.isNotEmpty() }
        binding.disputeNote.text = when {
            open != null -> getString(R.string.dispute_open_note, open.code, open.slaDueAt?.let(Texts::dateTime).orEmpty())
            closed != null -> getString(
                R.string.dispute_result_note, closed.code,
                closed.resolutionNote?.takeIf { it.isNotBlank() } ?: getString(R.string.dispute_result_done),
            )
            else -> ""
        }
        binding.disputeNote.isVisible = binding.disputeNote.text.isNotEmpty()
        binding.toolbar.menu.clear()
        if (open == null && status in DISPUTABLE) {
            binding.toolbar.menu.add(R.string.dispute_action).apply {
                setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                setOnMenuItemClickListener { askDispute(status); true }
            }
        }
    }

    /** Reason (the "khách chưa trả" one only once the work is reported done) and a 10+ character description. */
    private fun askDispute(status: OrderStatus) {
        val context = requireContext()
        val pad = resources.getDimensionPixelSize(vn.servio.core.R.dimen.screen_padding)
        val group = RadioGroup(context)
        DisputeChoice.entries.filter { it != DisputeChoice.UNPAID || status in UNPAID_REPORTABLE }.forEachIndexed { index, choice ->
            group.addView(MaterialRadioButton(context).apply {
                id = View.generateViewId()
                tag = choice
                isChecked = index == 0
                setText(
                    when (choice) {
                        DisputeChoice.UNPAID -> R.string.dispute_reason_unpaid
                        DisputeChoice.NO_SHOW -> R.string.dispute_reason_no_show
                        DisputeChoice.BEHAVIOR -> R.string.dispute_reason_behavior
                        DisputeChoice.OTHER -> R.string.dispute_reason_other
                    },
                )
            })
        }
        val layout = TextInputLayout(context).apply { hint = getString(R.string.dispute_hint) }
        val input = TextInputEditText(layout.context).apply { minLines = 3; gravity = Gravity.TOP or Gravity.START }
        layout.addView(input)
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(group)
            addView(layout)
        }
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.dispute_title)
            .setView(body)
            .setNegativeButton(R.string.action_close, null)
            .setPositiveButton(R.string.dispute_send) { _, _ ->
                val text = input.text?.toString()?.trim().orEmpty()
                val choice = group.findViewById<View>(group.checkedRadioButtonId)?.tag as? DisputeChoice
                when {
                    choice == null -> Unit
                    text.length >= MIN_DISPUTE -> viewModel.openDispute(choice, text)
                    else -> view?.let { Snackbar.make(it, R.string.dispute_too_short, Snackbar.LENGTH_LONG).show() }
                }
            }
            .show()
    }

    /** Top card: countdown while PENDING, otherwise the current status. */
    private fun bindState(binding: FragmentOrderDetailBinding, order: OrderDetail, status: OrderStatus) {
        countdownJob?.cancel()
        binding.stateTitle.setText(if (status == OrderStatus.PENDING) R.string.order_confirm_within else OrderTexts.status(status))
        binding.countdown.isVisible = status == OrderStatus.PENDING
        binding.stateNote.isVisible = true
        binding.stateNote.text = when (status) {
            OrderStatus.PENDING -> getString(R.string.order_confirm_note)
            OrderStatus.ACCEPTED -> getString(R.string.order_accepted_note)
            OrderStatus.CANCELLED -> order.cancelReason?.let { getString(R.string.order_cancel_reason, it) }.orEmpty()
            else -> ""
        }
        binding.stateNote.isVisible = binding.stateNote.text.isNotEmpty()
        if (status != OrderStatus.PENDING) return
        val deadline = Texts.parse(order.assignment?.acceptanceDeadlineAt) ?: return
        countdownJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                val left = Duration.between(ZonedDateTime.now(), deadline).seconds.coerceAtLeast(0)
                val text = "%02d:%02d".format(left / 60, left % 60)
                binding.countdown.text = text
                binding.primaryButton.text = getString(R.string.order_accept_with_time, text)
                if (left == 0L) {
                    viewModel.load(showSpinner = false)
                    break
                }
                delay(1_000)
            }
        }
    }

    /** Bottom buttons for each assignment status: confirm → move → work (PS-16) → cash (PS-19) → review (PS-27). */
    private fun bindActions(binding: FragmentOrderDetailBinding, order: OrderDetail, status: OrderStatus) {
        val primary = binding.primaryButton
        val secondary = binding.secondaryButton
        primary.isVisible = true
        secondary.isVisible = true
        when (status) {
            OrderStatus.PENDING -> {
                secondary.setText(R.string.order_reject)
                secondary.setOnClickListener { askReason(R.string.order_reject_title) { viewModel.reject(it) } }
                primary.setText(R.string.order_accept)
                primary.setOnClickListener { viewModel.accept() }
            }
            OrderStatus.ACCEPTED -> {
                secondary.setText(R.string.order_partner_cancel)
                secondary.setOnClickListener { askReason(R.string.order_partner_cancel_title) { viewModel.cancel(it) } }
                primary.setText(R.string.order_start_moving)
                primary.setOnClickListener {
                    withConsent(consents, listOf(ConsentPurpose.LOCATION_SHARING)) { requestTripPermissions() }
                }
            }
            OrderStatus.ON_THE_WAY -> {
                secondary.setText(R.string.order_partner_cancel)
                secondary.setOnClickListener { askReason(R.string.order_partner_cancel_title) { viewModel.cancel(it) } }
                primary.setText(R.string.order_open_navigation)
                primary.setOnClickListener {
                    // The service may have been killed by the system: start it again (idempotent).
                    order.assignment?.let { LocationTrackingService.start(requireContext(), order.id, it.id) }
                    openNavigation()
                }
            }
            OrderStatus.ARRIVED, OrderStatus.IN_PROGRESS -> {
                secondary.isVisible = false
                primary.setText(if (status == OrderStatus.ARRIVED) R.string.work_start else R.string.order_open_work)
                primary.setOnClickListener { openStep(R.id.ps16) }
            }
            OrderStatus.COMPLETED_BY_PARTNER, OrderStatus.AWAITING_PAYMENT -> {
                secondary.isVisible = false
                primary.setText(R.string.work_go_cash)
                primary.setOnClickListener { openStep(R.id.ps19) }
            }
            OrderStatus.COMPLETED -> {
                secondary.isVisible = false
                primary.setText(R.string.cash_rate_customer)
                primary.setOnClickListener { openStep(R.id.ps27) }
            }
            else -> {
                primary.isVisible = false
                secondary.isVisible = false
            }
        }
        binding.actionBar.isVisible = primary.isVisible || secondary.isVisible
    }

    private fun bindPricing(container: ViewGroup, order: OrderDetail) {
        container.removeAllViews()
        val pricing = order.pricing
        addRow(container, getString(R.string.order_price_quote), Money.format(pricing.subTotal))
        if (pricing.extraChargeTotal > 0) {
            addRow(container, getString(R.string.order_price_extra), Money.format(pricing.extraChargeTotal))
        }
        pricing.commissionAmount?.let { commission ->
            val rate = pricing.commissionRate?.let { "%.0f".format(it) } ?: "15"
            addRow(container, getString(R.string.order_price_commission, rate), getString(R.string.quote_minus, Money.format(commission)))
        }
        addRow(container, getString(R.string.order_price_payment), getString(R.string.order_payment_cash))
        pricing.partnerEarning?.let { addRow(container, getString(R.string.order_price_earning), Money.format(it)) }
    }

    private fun addRow(container: ViewGroup, label: String, value: String) {
        val row = ItemStatusRowBinding.inflate(layoutInflater, container, false)
        row.label.text = label
        row.value.text = value
        container.addView(row.root)
    }

    private fun requestTripPermissions() {
        val wanted = buildList {
            addAll(DeviceLocation.PERMISSIONS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        tripPermissions.launch(wanted.toTypedArray())
    }

    /** Asks for a 3–500 character reason (#66, #152), then calls [onReason]. */
    private fun askReason(titleRes: Int, onReason: (String) -> Unit) {
        val context = requireContext()
        val layout = TextInputLayout(context).apply {
            setPadding(resources.getDimensionPixelSize(vn.servio.core.R.dimen.screen_padding), 0,
                resources.getDimensionPixelSize(vn.servio.core.R.dimen.screen_padding), 0)
            hint = getString(R.string.order_reason_hint)
        }
        val input = TextInputEditText(layout.context)
        layout.addView(input)
        MaterialAlertDialogBuilder(context)
            .setTitle(titleRes)
            .setView(layout)
            .setNegativeButton(R.string.action_close, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val reason = input.text?.toString()?.trim().orEmpty()
                if (reason.length >= MIN_REASON) {
                    onReason(reason)
                } else {
                    view?.let { Snackbar.make(it, R.string.order_reason_invalid, Snackbar.LENGTH_LONG).show() }
                }
            }
            .show()
    }

    private fun openStep(destination: Int) {
        findNavController().navigate(destination, bundleOf(ARG_ORDER_ID to viewModel.orderId))
    }

    private fun openNavigation() {
        findNavController().navigate(R.id.ps15, bundleOf(ARG_ORDER_ID to viewModel.orderId))
    }

    companion object {
        const val ARG_ORDER_ID = "orderId"
        private const val MIN_REASON = 3
        private const val MIN_DISPUTE = 10

        /** #146 accepts these assignment statuses (the server also checks the window after completion). */
        private val DISPUTABLE = setOf(
            OrderStatus.ACCEPTED, OrderStatus.ON_THE_WAY, OrderStatus.ARRIVED, OrderStatus.IN_PROGRESS,
            OrderStatus.COMPLETED_BY_PARTNER, OrderStatus.COMPLETED,
        )

        /** #177 "khách chưa trả" exists from the moment the work is reported done. */
        private val UNPAID_REPORTABLE = setOf(OrderStatus.COMPLETED_BY_PARTNER, OrderStatus.COMPLETED)
    }
}
