package vn.servio.customer.ui.profile

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import vn.servio.core.data.model.AuthResult
import vn.servio.core.data.model.Gender
import vn.servio.core.data.model.Me
import vn.servio.core.data.model.OtpRequestResult
import vn.servio.core.data.model.UpdateMeRequest
import vn.servio.core.data.repository.AuthRepository
import vn.servio.core.network.ApiResult
import vn.servio.customer.ui.profile.EditProfileViewModel.Event
import vn.servio.customer.ui.profile.EditProfileViewModel.FieldError
import java.time.LocalDate

@OptIn(ExperimentalCoroutinesApi::class)
class EditProfileViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    private val today = LocalDate.of(2026, 12, 11)

    private val me = Me(
        id = "u1", phoneNumber = "+84911022155", fullName = "Lê Văn Test",
        email = null, dateOfBirth = "1995-03-04", gender = Gender.MALE,
    )

    private class Server(var me: Me) : AuthRepository {
        val getAnswers = ArrayDeque<ApiResult<Me>>()
        var updateAnswer: ApiResult<Me>? = null
        val updates = mutableListOf<UpdateMeRequest>()

        override val hasSession = true
        override suspend fun requestOtp(phoneNumber: String): ApiResult<OtpRequestResult> = error("unused")
        override suspend fun verifyOtp(otpId: String, code: String): ApiResult<AuthResult> = error("unused")
        override suspend fun getMe(): ApiResult<Me> = getAnswers.removeFirstOrNull() ?: ApiResult.Success(me)
        override suspend fun updateMe(request: UpdateMeRequest): ApiResult<Me> {
            updates += request
            return updateAnswer ?: ApiResult.Success(
                me.copy(
                    fullName = request.fullName ?: me.fullName,
                    email = request.email ?: me.email,
                    dateOfBirth = request.dateOfBirth ?: me.dateOfBirth,
                    gender = request.gender ?: me.gender,
                ).also { me = it },
            )
        }
        override suspend fun logout() = Unit
        override fun clearLocalSession() = Unit
    }

    private fun vm(server: Server) = EditProfileViewModel(server) { today }

    @Test
    fun `the form starts with the saved profile and saves trimmed values`() = runTest(dispatcher) {
        val server = Server(me)
        val vm = vm(server)
        advanceUntilIdle()
        with(vm.state.value) {
            assertFalse(loading)
            assertEquals("Lê Văn Test", fullName)
            assertEquals("", email)
            assertEquals(LocalDate.of(1995, 3, 4), dateOfBirth)
            assertEquals(Gender.MALE, gender)
        }

        vm.setFullName("  Lê Văn Mới  ")
        vm.setEmail(" moi@servio.vn ")
        vm.setDateOfBirth(LocalDate.of(1996, 1, 2))
        vm.setGender(Gender.FEMALE)
        vm.save()
        advanceUntilIdle()

        assertEquals(UpdateMeRequest("Lê Văn Mới", null, "1996-01-02", Gender.FEMALE, "moi@servio.vn"), server.updates.single())
        assertEquals(Event.Saved, vm.events.first())
        assertEquals("Lê Văn Mới", vm.state.value.fullName)
        assertFalse(vm.state.value.saving)
    }

    @Test
    fun `wrong input is caught before calling the server`() = runTest(dispatcher) {
        val server = Server(me)
        val vm = vm(server)
        advanceUntilIdle()

        vm.setFullName(" A ")
        vm.setEmail("khong-phai-email")
        vm.setDateOfBirth(today.plusDays(1))
        vm.save()
        advanceUntilIdle()

        assertTrue(server.updates.isEmpty())
        with(vm.state.value) {
            assertEquals(FieldError.NAME_LENGTH, nameError)
            assertEquals(FieldError.EMAIL_INVALID, emailError)
            assertEquals(FieldError.BIRTH_DATE_FUTURE, birthDateError)
        }

        vm.setFullName("Lê Văn Test") // typing clears that field's error only
        assertNull(vm.state.value.nameError)
        assertEquals(FieldError.EMAIL_INVALID, vm.state.value.emailError)

        vm.setFullName("x".repeat(101))
        vm.setEmail("")
        vm.setDateOfBirth(today) // born today is allowed
        vm.save()
        assertEquals(FieldError.NAME_LENGTH, vm.state.value.nameError)
        assertNull(vm.state.value.emailError) // no saved email: leaving it empty is fine
        assertNull(vm.state.value.birthDateError)
    }

    @Test
    fun `a saved email can be changed but not emptied`() = runTest(dispatcher) {
        val server = Server(me.copy(email = "cu@servio.vn"))
        val vm = vm(server)
        advanceUntilIdle()
        assertEquals("cu@servio.vn", vm.state.value.email)

        vm.setEmail("   ")
        vm.save()
        assertEquals(FieldError.EMAIL_REQUIRED, vm.state.value.emailError)
        assertTrue(server.updates.isEmpty())
    }

    @Test
    fun `an email already used shows under the email field`() = runTest(dispatcher) {
        val server = Server(me).apply { updateAnswer = ApiResult.Failure("CONFLICT", "Email đã được sử dụng", "email") }
        val vm = vm(server)
        advanceUntilIdle()

        vm.setEmail("trung@servio.vn")
        vm.save()
        assertTrue(vm.state.value.saving)
        vm.save() // a second tap while saving sends nothing more
        advanceUntilIdle()

        assertEquals(1, server.updates.size)
        assertEquals("Email đã được sử dụng", vm.state.value.serverEmailError)
        assertFalse(vm.state.value.saving)
        vm.setEmail("khac@servio.vn")
        assertNull(vm.state.value.serverEmailError)
    }

    @Test
    fun `a network error keeps the form and says why`() = runTest(dispatcher) {
        val server = Server(me).apply { updateAnswer = ApiResult.Failure("NETWORK_ERROR", "Không có kết nối mạng") }
        val vm = vm(server)
        advanceUntilIdle()

        vm.setFullName("Tên Mới")
        vm.save()
        advanceUntilIdle()

        assertEquals(Event.Message("Không có kết nối mạng"), vm.events.first())
        assertEquals("Tên Mới", vm.state.value.fullName) // what was typed is not lost
        assertFalse(vm.state.value.saving)
    }

    @Test
    fun `a failed load shows the error and retry fills the form`() = runTest(dispatcher) {
        val server = Server(me).apply { getAnswers += ApiResult.Failure("NETWORK_ERROR", "Không có kết nối mạng") }
        val vm = vm(server)
        advanceUntilIdle()
        assertEquals("Không có kết nối mạng", vm.state.value.loadError)

        vm.save() // nothing to save while the form is not loaded
        vm.load()
        advanceUntilIdle()
        assertNull(vm.state.value.loadError)
        assertEquals("Lê Văn Test", vm.state.value.fullName)
        assertTrue(server.updates.isEmpty())
    }
}
