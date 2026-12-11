package vn.servio.customer.ui.profile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import vn.servio.core.data.model.Gender
import vn.servio.core.data.model.Me
import vn.servio.core.data.model.UpdateMeRequest
import vn.servio.core.data.repository.AuthRepository
import vn.servio.core.network.ApiResult
import java.time.LocalDate
import javax.inject.Inject

/**
 * Sửa hồ sơ (from CS-29): #9 fills the form, #10 PATCH /users/me saves it. The server changes only the fields it
 * receives and cannot clear one, so a saved email can be replaced but not emptied.
 */
@HiltViewModel
class EditProfileViewModel(
    private val authRepository: AuthRepository,
    private val today: () -> LocalDate,
) : ViewModel() {

    @Inject
    constructor(authRepository: AuthRepository) : this(authRepository, LocalDate::now)

    enum class FieldError { NAME_LENGTH, EMAIL_INVALID, EMAIL_REQUIRED, BIRTH_DATE_FUTURE }

    data class State(
        val loading: Boolean = true,
        val loadError: String? = null,
        val fullName: String = "",
        val email: String = "",
        val dateOfBirth: LocalDate? = null,
        val gender: Gender? = null,
        val nameError: FieldError? = null,
        val emailError: FieldError? = null,
        val birthDateError: FieldError? = null,
        /** Message the server attached to a field (e.g. "Email đã được sử dụng"); shown instead of the local one. */
        val serverNameError: String? = null,
        val serverEmailError: String? = null,
        val saving: Boolean = false,
    )

    sealed interface Event {
        data object Saved : Event
        data class Message(val text: String) : Event
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val _events = Channel<Event>(Channel.BUFFERED)
    val events: Flow<Event> = _events.receiveAsFlow()

    /** Email as saved on the server: it can be changed but not removed. */
    private var savedEmail: String? = null

    init {
        load()
    }

    fun load() {
        _state.update { it.copy(loading = true, loadError = null) }
        viewModelScope.launch {
            when (val result = authRepository.getMe()) {
                is ApiResult.Success -> fill(result.data)
                is ApiResult.Failure -> _state.update { it.copy(loading = false, loadError = result.message) }
            }
        }
    }

    fun setFullName(value: String) = _state.update { it.copy(fullName = value, nameError = null, serverNameError = null) }

    fun setEmail(value: String) = _state.update { it.copy(email = value, emailError = null, serverEmailError = null) }

    fun setDateOfBirth(value: LocalDate?) = _state.update { it.copy(dateOfBirth = value, birthDateError = null) }

    fun setGender(value: Gender?) = _state.update { it.copy(gender = value) }

    fun save() {
        val current = _state.value
        if (current.loading || current.saving || current.loadError != null) return
        val name = current.fullName.trim()
        val email = current.email.trim()
        val nameError = if (name.length !in NAME_LENGTH) FieldError.NAME_LENGTH else null
        val emailError = when {
            email.isEmpty() && savedEmail != null -> FieldError.EMAIL_REQUIRED
            email.isNotEmpty() && (email.length > EMAIL_MAX || !EMAIL.matches(email)) -> FieldError.EMAIL_INVALID
            else -> null
        }
        val birthDateError = if (current.dateOfBirth?.isAfter(today()) == true) FieldError.BIRTH_DATE_FUTURE else null
        if (nameError != null || emailError != null || birthDateError != null) {
            _state.update { it.copy(nameError = nameError, emailError = emailError, birthDateError = birthDateError) }
            return
        }

        _state.update { it.copy(saving = true) }
        viewModelScope.launch {
            val request = UpdateMeRequest(
                fullName = name,
                email = email.ifEmpty { null },
                dateOfBirth = current.dateOfBirth?.toString(),
                gender = current.gender,
            )
            when (val result = authRepository.updateMe(request)) {
                is ApiResult.Success -> {
                    fill(result.data)
                    _events.send(Event.Saved)
                }
                is ApiResult.Failure -> {
                    _state.update {
                        when (result.field?.lowercase()) {
                            "fullname" -> it.copy(saving = false, serverNameError = result.message)
                            "email" -> it.copy(saving = false, serverEmailError = result.message)
                            else -> it.copy(saving = false)
                        }
                    }
                    if (result.field?.lowercase() !in setOf("fullname", "email")) _events.send(Event.Message(result.message))
                }
            }
        }
    }

    private fun fill(me: Me) {
        savedEmail = me.email?.takeIf { it.isNotBlank() }
        _state.value = State(
            loading = false,
            fullName = me.fullName,
            email = me.email.orEmpty(),
            dateOfBirth = me.dateOfBirth?.let { runCatching { LocalDate.parse(it.take(10)) }.getOrNull() },
            gender = me.gender,
        )
    }

    companion object {
        /** Same limits as the server (UpdateMeRequest). */
        val NAME_LENGTH = 2..100
        const val EMAIL_MAX = 256
        private val EMAIL = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
    }
}
