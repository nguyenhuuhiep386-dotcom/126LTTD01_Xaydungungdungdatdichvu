package vn.servio.customer.ui.profile

import android.app.DatePickerDialog
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.findNavController
import com.google.android.material.snackbar.Snackbar
import dagger.hilt.android.AndroidEntryPoint
import vn.servio.core.data.model.Gender
import vn.servio.core.utils.collectWhenStarted
import vn.servio.customer.R
import vn.servio.customer.databinding.FragmentEditProfileBinding
import vn.servio.customer.ui.profile.EditProfileViewModel.Event
import vn.servio.customer.ui.profile.EditProfileViewModel.FieldError
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Sửa hồ sơ, opened by "Sửa" on CS-29. CS-29 reloads on resume, so going back shows the saved values. */
@AndroidEntryPoint
class EditProfileFragment : Fragment(R.layout.fragment_edit_profile) {

    private val viewModel: EditProfileViewModel by viewModels()

    private val chips: Map<Gender, Int> = mapOf(
        Gender.MALE to R.id.chipMale,
        Gender.FEMALE to R.id.chipFemale,
        Gender.OTHER to R.id.chipOther,
    )

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val binding = FragmentEditProfileBinding.bind(view)
        binding.toolbar.setNavigationOnClickListener { findNavController().navigateUp() }
        binding.retryButton.setOnClickListener { viewModel.load() }
        binding.saveButton.setOnClickListener { viewModel.save() }
        binding.birthDateInput.setOnClickListener { pickBirthDate() }

        // The ViewModel owns the values: the inputs are written only when they differ (after loading or saving).
        binding.fullNameInput.doAfterTextChanged { viewModel.setFullName(it?.toString().orEmpty()) }
        binding.emailInput.doAfterTextChanged { viewModel.setEmail(it?.toString().orEmpty()) }
        binding.genderChips.setOnCheckedStateChangeListener { _, checkedIds ->
            viewModel.setGender(chips.entries.firstOrNull { it.value == checkedIds.firstOrNull() }?.key)
        }

        collectWhenStarted(viewModel.state) { state ->
            binding.progress.isVisible = state.loading
            binding.errorGroup.isVisible = !state.loading && state.loadError != null
            binding.errorText.text = state.loadError
            val showForm = !state.loading && state.loadError == null
            binding.form.isVisible = showForm
            binding.bottomBar.isVisible = showForm
            if (!showForm) return@collectWhenStarted

            if (binding.fullNameInput.text?.toString() != state.fullName) binding.fullNameInput.setText(state.fullName)
            if (binding.emailInput.text?.toString() != state.email) binding.emailInput.setText(state.email)
            binding.birthDateInput.setText(state.dateOfBirth?.format(DATE_FORMAT).orEmpty())
            // The server keeps a gender once saved (it cannot clear one), so a chosen chip cannot be un-chosen.
            binding.genderChips.isSelectionRequired = state.gender != null
            val chipId = state.gender?.let(chips::getValue) ?: View.NO_ID
            if (binding.genderChips.checkedChipId != chipId) {
                if (chipId == View.NO_ID) binding.genderChips.clearCheck() else binding.genderChips.check(chipId)
            }

            binding.fullNameLayout.error = state.serverNameError ?: state.nameError?.let(::message)
            binding.emailLayout.error = state.serverEmailError ?: state.emailError?.let(::message)
            binding.birthDateLayout.error = state.birthDateError?.let(::message)

            binding.fullNameInput.isEnabled = !state.saving
            binding.emailInput.isEnabled = !state.saving
            binding.birthDateInput.isEnabled = !state.saving
            chips.values.forEach { binding.genderChips.findViewById<View>(it).isEnabled = !state.saving }
            binding.saveButton.isEnabled = !state.saving
            binding.saveButton.setText(if (state.saving) R.string.edit_profile_saving else R.string.edit_profile_save)
        }
        collectWhenStarted(viewModel.events) { event ->
            when (event) {
                Event.Saved -> {
                    Toast.makeText(requireContext(), R.string.edit_profile_saved, Toast.LENGTH_SHORT).show()
                    findNavController().navigateUp()
                }
                is Event.Message -> Snackbar.make(view, event.text, Snackbar.LENGTH_LONG).show()
            }
        }
    }

    private fun pickBirthDate() {
        val today = LocalDate.now()
        val shown = viewModel.state.value.dateOfBirth ?: today.minusYears(DEFAULT_AGE)
        DatePickerDialog(
            requireContext(),
            { _, year, month, day -> viewModel.setDateOfBirth(LocalDate.of(year, month + 1, day)) },
            shown.year, shown.monthValue - 1, shown.dayOfMonth,
        ).apply {
            datePicker.maxDate = today.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            datePicker.minDate = LocalDate.of(MIN_YEAR, 1, 1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.show()
    }

    private fun message(error: FieldError): String = getString(
        when (error) {
            FieldError.NAME_LENGTH -> R.string.edit_profile_name_invalid
            FieldError.EMAIL_INVALID -> R.string.edit_profile_email_invalid
            FieldError.EMAIL_REQUIRED -> R.string.edit_profile_email_required
            FieldError.BIRTH_DATE_FUTURE -> R.string.edit_profile_birth_date_future
        },
    )

    private companion object {
        val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy")
        const val DEFAULT_AGE = 25L
        const val MIN_YEAR = 1900
    }
}
