package com.avoqado.pos.auth.presentation

import androidx.fragment.app.FragmentActivity
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.auth.data.BiometricAuthManager
import com.avoqado.pos.auth.data.model.LoginResult
import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.lang.reflect.Field
import java.util.regex.Pattern

/**
 * Defecto de producción (2.25.8, D3, 20-oct): entrar con contraseña → cerrar sesión → «Iniciar sesión» sin cerrar la
 * app mostraba el paso de contraseña con la contraseña ANTERIOR y el botón con la ruedita, deshabilitado.
 *
 * El ViewModel no muere al entrar: `LandingScreen` no vive en un NavHost, así que `hiltViewModel()` lo cuelga de la
 * Activity y la MISMA instancia se vuelve a pintar tras cerrar sesión. Por eso estas pruebas miran el estado de esa
 * instancia después del éxito: es exactamente lo que se ve al volver.
 */
class SignInViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val authRepository = mockk<AuthRepository>()
    private val biometricAuthManager = mockk<BiometricAuthManager>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val entrarConGoogle = mockk<com.avoqado.pos.auth.data.EntrarConGoogle>(relaxed = true)
    private val connectivityMonitor = mockk<com.avoqado.pos.core.util.ConnectivityMonitor>(relaxed = true)

    @Before
    fun patronDeCorreo() {
        // El android.jar de las pruebas JVM trae `Patterns.EMAIL_ADDRESS` en null (su `static {}` está vacío) y es
        // `static final`: se le pone el patrón real de AOSP para que `isEmailValid` funcione como en el aparato.
        // `sun.misc.Unsafe` va por reflexión porque el classpath de compilación es el de Android, que no lo trae.
        val campo = android.util.Patterns::class.java.getField("EMAIL_ADDRESS")
        if (campo.get(null) != null) return
        val patron = Pattern.compile(
            "[a-zA-Z0-9+._%\\-]{1,256}@[a-zA-Z0-9][a-zA-Z0-9\\-]{0,64}(\\.[a-zA-Z0-9][a-zA-Z0-9\\-]{0,25})+",
        )
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val base = unsafeClass.getMethod("staticFieldBase", Field::class.java).invoke(unsafe, campo)
        val offset = unsafeClass.getMethod("staticFieldOffset", Field::class.java).invoke(unsafe, campo) as Long
        unsafeClass.getMethod("putObject", Any::class.java, Long::class.javaPrimitiveType, Any::class.java)
            .invoke(unsafe, base, offset, patron)
    }

    @Test
    fun `tras entrar con contraseña, volver a la pantalla no queda cargando ni con la contraseña anterior`() {
        coEvery { authRepository.loginWithEmail(any(), any(), any()) } returns
            LoginResult.Success("u1", "cajera@avoqado.io", "Ana", null, emptyList())
        val viewModel = SignInViewModel(authRepository, biometricAuthManager, secureStorage, entrarConGoogle, connectivityMonitor)

        viewModel.onEmailChange("cajera@avoqado.io")
        viewModel.goToPassword()
        viewModel.onPasswordChange("contraseña-1")
        var entro = false
        viewModel.loginWithPassword { entro = true }

        assertTrue("el login debía terminar con éxito", entro)
        val alVolver = viewModel.uiState.value
        assertFalse("la ruedita no debe seguir girando", alVolver.isLoading)
        assertEquals("la contraseña anterior no debe quedar escrita", "", alVolver.password)
        assertEquals("debe arrancar en el paso del correo, como al abrir la app", SignInStep.EMAIL, alVolver.step)
    }

    @Test
    fun `tras entrar con huella, volver a la pantalla no queda cargando`() {
        every { secureStorage.isBiometricLoginEnabled } returns true
        every { secureStorage.biometricRefreshToken } returns "refresh-1"
        every { secureStorage.biometricUserEmail } returns "cajera@avoqado.io"
        every { secureStorage.biometricVenuesList } returns emptyList()
        coEvery { biometricAuthManager.authenticate(any()) } returns true
        coEvery { authRepository.entrarConHuella("refresh-1", any(), any()) } returns true
        val viewModel = SignInViewModel(authRepository, biometricAuthManager, secureStorage, entrarConGoogle, connectivityMonitor)

        var entro = false
        viewModel.loginWithBiometric(mockk<FragmentActivity>(relaxed = true)) { entro = true }

        assertTrue("el login con huella debía terminar con éxito", entro)
        val alVolver = viewModel.uiState.value
        assertFalse("la ruedita no debe seguir girando", alVolver.isLoading)
        assertTrue("la huella sigue disponible para la siguiente entrada", alVolver.canUseBiometric)
    }

    // ── hz:77a30fe8:D8: la huella guardada sólo se borra si el SERVIDOR dice que su llave ya no sirve. Antes la borraba cualquier
    //    fallo, también la falta de internet, y a todos les decía «Sesión expirada». ──

    private fun http(codigo: Int, cuerpo: String) =
        retrofit2.HttpException(retrofit2.Response.error<Any>(codigo, cuerpo.toResponseBody(null)))

    /** Entra con huella y falla con [error]: lo que lee la persona y si la huella se conservó. */
    private fun huellaQueFalla(error: Exception): Pair<String?, Boolean> {
        every { secureStorage.isBiometricLoginEnabled } returns true
        every { secureStorage.biometricRefreshToken } returns "refresh-1"
        every { secureStorage.biometricVenuesList } returns emptyList()
        coEvery { biometricAuthManager.authenticate(any()) } returns true
        coEvery { authRepository.entrarConHuella("refresh-1", any(), any()) } throws error
        val viewModel = SignInViewModel(authRepository, biometricAuthManager, secureStorage, entrarConGoogle, connectivityMonitor)

        viewModel.loginWithBiometric(mockk<FragmentActivity>(relaxed = true)) { throw AssertionError("no debía entrar") }

        val estado = viewModel.uiState.value
        assertFalse(estado.isLoading)
        verify(exactly = if (estado.canUseBiometric) 0 else 1) { secureStorage.clearBiometricCredentialsSiSigue("refresh-1") }
        return estado.errorMessage to estado.canUseBiometric
    }

    @Test
    fun `P1 D8 con la sucursal suspendida la huella se conserva y dice el motivo y como entrar a otra`() {
        assertEquals(
            "Esta sucursal está suspendida temporalmente. Para entrar a otra sucursal, inicia sesión sin la huella." to true,
            huellaQueFalla(http(401, """{"message":"Esta sucursal está suspendida temporalmente.","code":"VENUE_NOT_OPERATIONAL"}""")),
        )
    }

    @Test
    fun `P1 D8 sin internet la huella se conserva y lo dice`() {
        assertEquals(
            "Sin conexión. Revisa la red e inténtalo de nuevo." to true,
            huellaQueFalla(java.net.UnknownHostException("Unable to resolve host")),
        )
    }

    @Test
    fun `P2 D8 un 403 del SERVIDOR conserva la huella y ensena su motivo`() {
        assertEquals(
            "Ninguna de tus sucursales está operativa" to true,
            huellaQueFalla(http(403, """{"message":"Ninguna de tus sucursales está operativa"}""")),
        )
    }

    @Test
    fun `P2 D8 con el SERVIDOR caido o una red que intercepta, la huella se conserva`() {
        val texto = "No pudimos entrar con tu huella. Inténtalo otra vez o usa tu contraseña."
        assertEquals(texto to true, huellaQueFalla(http(502, "<html>Bad gateway</html>")))
        assertEquals(texto to true, huellaQueFalla(http(401, "<html>Login to WiFi</html>")))
    }

    @Test
    fun `P2 D8 si el SERVIDOR dice que la llave ya no sirve, la huella se borra como hoy`() {
        assertEquals(
            "Sesión expirada. Inicia sesión con tu contraseña." to false,
            huellaQueFalla(http(401, """{"message":"Token de refresco inválido o expirado"}""")),
        )
    }

    @Test
    fun `D4 H2-d una huella cuya respuesta llega despues de que entro otra persona no entra ni borra la huella`() {
        every { secureStorage.isBiometricLoginEnabled } returns true
        every { secureStorage.biometricRefreshToken } returns "refresh-1"
        every { secureStorage.biometricVenuesList } returns emptyList()
        coEvery { biometricAuthManager.authenticate(any()) } returns true
        coEvery { authRepository.entrarConHuella("refresh-1", any(), any()) } returns false // ya entró otra persona
        val viewModel = SignInViewModel(authRepository, biometricAuthManager, secureStorage, entrarConGoogle, connectivityMonitor)

        var entro = false
        viewModel.loginWithBiometric(mockk<FragmentActivity>(relaxed = true)) { entro = true }

        assertFalse("no navega como si hubiera entrado", entro)
        assertEquals(AuthRepository.OTRA_PERSONA_ENTRO, viewModel.uiState.value.errorMessage)
        verify(exactly = 0) { secureStorage.clearBiometricCredentials() }
        verify(exactly = 0) { secureStorage.clearBiometricCredentialsSiSigue(any()) }
    }

    // «¿Olvidaste tu contraseña?» no hacía nada en ANDROID (1-nov-2026). Mismo texto que iOS (LandingView.requestPasswordReset).
    @Test
    fun `olvide mi contraseña pide el enlace y avisa como iOS sin decir si la cuenta existe`() {
        coEvery { authRepository.pedirRestablecerContrasena("cajera@avoqado.io") } returns true
        val viewModel = SignInViewModel(authRepository, biometricAuthManager, secureStorage, entrarConGoogle, connectivityMonitor)

        viewModel.onEmailChange("cajera@avoqado.io")
        viewModel.goToPassword()
        viewModel.pedirEnlaceDeContrasena()

        coVerify(exactly = 1) { authRepository.pedirRestablecerContrasena("cajera@avoqado.io") }
        val estado = viewModel.uiState.value
        assertEquals(
            "Si existe una cuenta con cajera@avoqado.io, recibirás un enlace para restablecer tu contraseña.",
            estado.avisoContrasena,
        )
        assertFalse("la ruedita del enlace ya terminó", estado.pidiendoEnlace)
        assertNull(estado.errorMessage)

        viewModel.cerrarAvisoContrasena()
        assertNull(viewModel.uiState.value.avisoContrasena)
    }

    @Test
    fun `olvide mi contraseña sin red no promete un correo`() {
        coEvery { authRepository.pedirRestablecerContrasena(any()) } returns false
        val viewModel = SignInViewModel(authRepository, biometricAuthManager, secureStorage, entrarConGoogle, connectivityMonitor)

        viewModel.onEmailChange("cajera@avoqado.io")
        viewModel.goToPassword()
        viewModel.pedirEnlaceDeContrasena()

        val estado = viewModel.uiState.value
        assertNull("sin red no se dice que llegará un correo", estado.avisoContrasena)
        assertEquals(SignInViewModel.SIN_RED_PARA_EL_ENLACE, estado.errorMessage)
    }

    // ─── hz:23ae0a89:D3 · «¿A qué sucursal vas a entrar?» ───────────────────────────────────────────────────────────

    private fun sucursal(id: String) = com.avoqado.pos.auth.data.model.VenueData(id = id, name = "Sucursal $id")
    private val aMedias = com.avoqado.pos.auth.data.EntradaPendiente(
        com.avoqado.pos.auth.data.model.LoginResponse(success = true, refreshToken = "llave-0"), 7L, listOf(sucursal("centro"), sucursal("norte")),
    )
    private val exito = LoginResult.Success("u1", "cajera@avoqado.io", "Ana", null, emptyList())

    private fun conLaPregunta(): SignInViewModel {
        coEvery { authRepository.loginWithEmail(any(), any(), any()) } returns LoginResult.EligeSucursal(aMedias)
        coEvery { authRepository.avisarCierreAlServidor(any()) } returns Unit
        return SignInViewModel(authRepository, biometricAuthManager, secureStorage, entrarConGoogle, connectivityMonitor).apply {
            onEmailChange("cajera@avoqado.io")
            goToPassword()
            onPasswordChange("contraseña-1")
            loginWithPassword { throw AssertionError("todavía no entra") }
        }
    }

    @Test
    fun `falta elegir - sale la pregunta y al tocar una entra`() {
        val vm = conLaPregunta()
        assertEquals(SignInStep.SUCURSAL, vm.uiState.value.step)
        assertEquals(listOf("centro", "norte"), vm.uiState.value.sucursales.map { it.id })
        assertEquals("la contraseña no se queda en memoria", "", vm.uiState.value.password)
        assertFalse(vm.uiState.value.isLoading)

        coEvery { authRepository.entrarALaSucursal(aMedias, "norte") } returns exito
        var entro = 0
        vm.elegirSucursal("norte") { entro++ }
        assertEquals(1, entro)
        assertEquals(SignInStep.EMAIL, vm.uiState.value.step)
        coVerify(exactly = 0) { authRepository.avisarCierreAlServidor(any()) }
    }

    @Test
    fun `dos toques seguidos mandan una sola, y sin conexion la pregunta sigue para reintentar`() {
        val vm = conLaPregunta()
        val respuesta = kotlinx.coroutines.CompletableDeferred<LoginResult>()
        coEvery { authRepository.entrarALaSucursal(any(), any()) } coAnswers { respuesta.await() }
        vm.elegirSucursal("norte") {}
        vm.elegirSucursal("centro") {}
        assertEquals("norte", vm.uiState.value.entrandoA)
        coVerify(exactly = 1) { authRepository.entrarALaSucursal(any(), any()) }

        respuesta.complete(LoginResult.Error(AuthRepository.SIN_CONEXION_PARA_LA_SUCURSAL))
        val s = vm.uiState.value
        assertEquals(SignInStep.SUCURSAL, s.step)
        assertEquals(AuthRepository.SIN_CONEXION_PARA_LA_SUCURSAL, s.errorMessage)
        assertNull(s.entrandoA)
        assertFalse(s.isLoading)
    }

    @Test
    fun `Atras en la pregunta la descarta, avisa al SERVIDOR y la siguiente persona empieza de cero`() {
        val vm = conLaPregunta()
        vm.atras { throw AssertionError("primero vuelve al correo") }
        assertEquals(SignInStep.EMAIL, vm.uiState.value.step)
        assertEquals("cajera@avoqado.io", vm.uiState.value.email)
        assertTrue(vm.uiState.value.sucursales.isEmpty())
        coVerify(exactly = 1) { authRepository.avisarCierreAlServidor("llave-0") }

        vm.elegirSucursal("norte") { throw AssertionError("ya no hay a dónde entrar") }
        coVerify(exactly = 0) { authRepository.entrarALaSucursal(any(), any()) }
    }

    @Test
    fun `Atras con la eleccion en camino la corta y regresa a la pregunta, para tocar la buena`() {
        val vm = conLaPregunta()
        val respuesta = kotlinx.coroutines.CompletableDeferred<LoginResult>()
        coEvery { authRepository.entrarALaSucursal(any(), "centro") } coAnswers { respuesta.await() }
        coEvery { authRepository.entrarALaSucursal(aMedias, "norte") } returns exito
        vm.elegirSucursal("centro") { throw AssertionError("la tocó por error y se arrepintió") }

        vm.atras { throw AssertionError("primero vuelve a la pregunta") }
        respuesta.complete(exito)
        assertEquals("el SERVIDOR ya pudo anotar «centro»: volver al correo entraría directo ahí", SignInStep.SUCURSAL, vm.uiState.value.step)
        assertNull(vm.uiState.value.entrandoA)
        assertFalse("los renglones responden otra vez", vm.uiState.value.isLoading)

        var entro = 0
        vm.elegirSucursal("norte") { entro++ }
        assertEquals(1, entro)
    }

    @Test
    fun `dos Atras con la eleccion en camino salen al correo, sin ruedita`() {
        val vm = conLaPregunta()
        coEvery { authRepository.entrarALaSucursal(any(), any()) } coAnswers { kotlinx.coroutines.awaitCancellation() }
        vm.elegirSucursal("norte") {}
        repeat(2) { vm.atras { throw AssertionError("primero vuelve al correo") } }
        assertEquals(SignInStep.EMAIL, vm.uiState.value.step)
        assertFalse("«Siguiente» no se queda con la ruedita", vm.uiState.value.isLoading)
        coVerify(exactly = 1) { authRepository.avisarCierreAlServidor("llave-0") }
    }

    @Test
    fun `Cambiar con la contraseña en camino la corta - su pregunta no le sale a la siguiente persona`() {
        val respuesta = kotlinx.coroutines.CompletableDeferred<LoginResult>()
        coEvery { authRepository.loginWithEmail(any(), any(), any()) } coAnswers { respuesta.await() }
        val vm = SignInViewModel(authRepository, biometricAuthManager, secureStorage, entrarConGoogle, connectivityMonitor)
        vm.onEmailChange("cajera@avoqado.io")
        vm.goToPassword()
        vm.onPasswordChange("contraseña-1")
        vm.loginWithPassword { throw AssertionError("ya se había salido") }

        vm.goBackToEmail()
        respuesta.complete(LoginResult.EligeSucursal(aMedias))

        assertEquals(SignInStep.EMAIL, vm.uiState.value.step)
        assertFalse(vm.uiState.value.isLoading)
        assertNull(vm.uiState.value.errorMessage)
    }

    @Test
    fun `si la entrada vencio vuelve al correo con el porque`() {
        val vm = conLaPregunta()
        coEvery { authRepository.entrarALaSucursal(any(), any()) } returns LoginResult.Error(AuthRepository.ENTRADA_VENCIDA, volverAEntrar = true)
        vm.elegirSucursal("norte") {}
        assertEquals(SignInStep.EMAIL, vm.uiState.value.step)
        assertEquals(AuthRepository.ENTRADA_VENCIDA, vm.uiState.value.errorMessage)
    }
}
