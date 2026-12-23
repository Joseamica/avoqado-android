package com.avoqado.pos.auth.presentation

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.auth.data.BiometricAuthManager
import com.avoqado.pos.auth.data.ConfigDeGoogle
import com.avoqado.pos.auth.data.EntradaPendiente
import com.avoqado.pos.auth.data.EntrarConGoogle
import com.avoqado.pos.auth.data.model.PaseDeGoogle
import com.avoqado.pos.core.util.ConnectivityMonitor
import kotlinx.coroutines.Job
import com.avoqado.pos.auth.data.model.LoginResult
import com.avoqado.pos.auth.data.model.VenueData
import com.avoqado.pos.core.data.local.SecureStorage
import dagger.hilt.android.lifecycle.HiltViewModel
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import com.avoqado.pos.core.data.network.SUCURSAL_NO_OPERA
import com.avoqado.pos.core.data.network.ServerErrorText

enum class SignInStep { EMAIL, PASSWORD, SUCURSAL }

data class SignInUiState(
    val step: SignInStep = SignInStep.EMAIL,
    val email: String = "",
    val password: String = "",
    val isPasswordVisible: Boolean = false,
    val isLoading: Boolean = false,
    /** WINDOWS: el navegador está abierto y se espera a Google (hz:6bfcd3a1:D1). */
    val esperandoNavegador: Boolean = false,
    /** El pase ya va al SERVIDOR: cortarlo aquí no deshace la sesión que él emita; ni «Cancelar» ni Atrás lo cortan. */
    val enviandoGoogle: Boolean = false,
    val errorMessage: String? = null,
    val canUseBiometric: Boolean = false,
    val biometricEmail: String? = null,
    /** «¿Olvidaste tu contraseña?»: el pedido va en camino. */
    val pidiendoEnlace: Boolean = false,
    /** El aviso tras pedir el enlace (mismo texto que iOS); null = cerrado. */
    val avisoContrasena: String? = null,
    /** hz:23ae0a89:D3: entre cuáles elige quien entra por primera vez en este aparato (paso [SignInStep.SUCURSAL]). */
    val sucursales: List<VenueData> = emptyList(),
    /** La que tocó, mientras contesta el SERVIDOR. */
    val entrandoA: String? = null,
) {
    val isEmailValid: Boolean
        // Real format check — "a@" used to advance to the password step and
        // only fail as a server 401 after the user also typed a password.
        get() = android.util.Patterns.EMAIL_ADDRESS.matcher(email.trim()).matches()
}

@HiltViewModel
class SignInViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val biometricAuthManager: BiometricAuthManager,
    private val secureStorage: SecureStorage,
    private val entrarConGoogle: EntrarConGoogle,
    private val connectivityMonitor: ConnectivityMonitor,
) : ViewModel() {

    /** El intento de Google vivo (si hay): «Cancelar» y Atrás lo cortan. */
    private var intentoDeGoogle: Job? = null

    /** Contraseña o sucursal elegida en camino: Atrás lo corta, y así lo que conteste después no le aparece a la siguiente persona. */
    private var enCamino: Job? = null

    /** hz:23ae0a89:D3: la entrada a medias, sólo en memoria. */
    private var pendiente: EntradaPendiente? = null

    private val _uiState = MutableStateFlow(estadoInicial())
    val uiState: StateFlow<SignInUiState> = _uiState.asStateFlow()

    /** Lo que ve quien abre la app: paso del correo, sin contraseña ni ruedita, y la huella si hay con qué. */
    private fun estadoInicial(): SignInUiState {
        val hasBiometric = secureStorage.isBiometricLoginEnabled &&
            secureStorage.biometricRefreshToken != null
        return SignInUiState(
            canUseBiometric = hasBiometric,
            biometricEmail = if (hasBiometric) secureStorage.biometricUserEmail else null,
        )
    }

    /**
     * 🔴 Tras entrar, la pantalla vuelve a su estado inicial. Este ViewModel NO muere al entrar: `LandingScreen` no
     * vive en un NavHost, así que `hiltViewModel()` lo cuelga de la Activity (en Windows, de la raíz de la ventana)
     * y al cerrar sesión se pinta la MISMA instancia. Antes se quedaba con `isLoading = true` y la contraseña
     * anterior: el botón salía con la ruedita, deshabilitado, y sólo cerrar la app lo destrababa (D3, 2.25.8, 20-oct).
     */
    private fun alEntrar(onSuccess: () -> Unit) {
        pendiente = null
        onSuccess()
        _uiState.value = estadoInicial()
    }

    /** hz:23ae0a89:D3: «¿A qué sucursal vas a entrar?». Conserva el correo escrito, por si toca Atrás; la contraseña no. */
    private fun preguntarSucursal(entrada: EntradaPendiente) {
        pendiente = entrada
        _uiState.value = estadoInicial().copy(
            step = SignInStep.SUCURSAL,
            email = _uiState.value.email,
            sucursales = entrada.sucursales,
        )
    }

    /** La persona tocó una sucursal. Volver a tocar tras «Sin conexión» es el reintento. */
    fun elegirSucursal(venueId: String, onSuccess: () -> Unit) {
        val entrada = pendiente ?: return
        if (_uiState.value.isLoading) return
        _uiState.update { it.copy(isLoading = true, entrandoA = venueId, errorMessage = null) }

        enCamino = viewModelScope.launch {
            val r = authRepository.entrarALaSucursal(entrada, venueId)
            ensureActive()
            when (r) {
                is LoginResult.Success -> alEntrar(onSuccess)
                is LoginResult.EligeSucursal -> preguntarSucursal(r.pendiente)
                is LoginResult.Error -> {
                    val texto = ServerErrorText.humanize(r.message)
                    if (r.volverAEntrar) volverAlCorreo(texto)
                    else _uiState.update { it.copy(isLoading = false, entrandoA = null, errorMessage = texto) }
                }
            }
        }
    }

    fun onEmailChange(email: String) {
        _uiState.update { it.copy(email = email, errorMessage = null) }
    }

    fun onPasswordChange(password: String) {
        _uiState.update { it.copy(password = password, errorMessage = null) }
    }

    fun togglePasswordVisibility() {
        _uiState.update { it.copy(isPasswordVisible = !it.isPasswordVisible) }
    }

    fun goToPassword() {
        // El «Siguiente» del teclado no mira el botón: con Google en curso no se cambia de pantalla (Codex r2 #5).
        if (_uiState.value.isLoading) return
        _uiState.update { it.copy(step = SignInStep.PASSWORD, errorMessage = null) }
    }

    /**
     * «Cambiar» y Atrás: corta lo que va en camino y descarta la entrada a medias (avisándole al SERVIDOR, sin esperarlo). Este
     * ViewModel no muere al salir a la portada: sin esto, a la siguiente persona le saldría la pregunta de la anterior.
     */
    fun goBackToEmail() {
        enCamino?.cancel()
        volverAlCorreo(null)
    }

    private fun volverAlCorreo(aviso: String?) {
        enCamino = null
        pendiente?.llave?.let { llave -> viewModelScope.launch { authRepository.avisarCierreAlServidor(llave) } }
        pendiente = null
        _uiState.update {
            it.copy(
                step = SignInStep.EMAIL,
                password = "",
                errorMessage = aviso,
                isPasswordVisible = false,
                isLoading = false,
                sucursales = emptyList(),
                entrandoA = null,
            )
        }
    }

    /**
     * «¿Olvidaste tu contraseña?» (1-nov-2026: en ANDROID no hacía nada). Como iOS: pide el enlace al correo ya escrito
     * y avisa con el mismo texto, exista o no la cuenta. Sin red no promete un correo: lo dice.
     */
    fun pedirEnlaceDeContrasena() {
        val state = _uiState.value
        if (state.pidiendoEnlace || state.isLoading || !state.isEmailValid) return
        val correo = state.email.trim()
        viewModelScope.launch {
            _uiState.update { it.copy(pidiendoEnlace = true, errorMessage = null) }
            val salio = authRepository.pedirRestablecerContrasena(correo)
            _uiState.update {
                it.copy(
                    pidiendoEnlace = false,
                    avisoContrasena = if (salio) {
                        "Si existe una cuenta con $correo, recibirás un enlace para restablecer tu contraseña."
                    } else {
                        null
                    },
                    errorMessage = if (salio) null else SIN_RED_PARA_EL_ENLACE,
                )
            }
        }
    }

    fun cerrarAvisoContrasena() {
        _uiState.update { it.copy(avisoContrasena = null) }
    }

    fun loginWithPassword(onSuccess: () -> Unit) {
        val state = _uiState.value
        // El «Done» del teclado no mira si ya hay un login en camino: dos seguidos con distinto correo cruzaban sesiones (D4).
        if (state.isLoading || !state.isEmailValid || state.password.length < 4) return

        enCamino = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }

            val result = authRepository.loginWithEmail(state.email, state.password)
            ensureActive()
            when (result) {
                is LoginResult.Success -> {
                    Log.d("🔐", "✅ Login success, navigating...")
                    alEntrar(onSuccess)
                }
                is LoginResult.EligeSucursal -> preguntarSucursal(result.pendiente)
                is LoginResult.Error -> {
                    _uiState.update { it.copy(isLoading = false, errorMessage = ServerErrorText.humanize(result.message)) }
                }
            }
        }
    }

    fun loginWithBiometric(activity: FragmentActivity, onSuccess: () -> Unit) {
        // Un segundo toque mientras el primero espera la red mandaría la misma llave dos veces (D4, Codex código r4 #1).
        if (_uiState.value.isLoading) return
        val refreshToken = secureStorage.biometricRefreshToken ?: return
        // D4: si mientras se pone la huella y viaja la renovación entra o sale alguien, esta entrada no se instala.
        val sello = secureStorage.generacion

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }

            try {
                val didAuthenticate = biometricAuthManager.authenticate(activity)
                if (!didAuthenticate) {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = biometricAuthManager.error.value,
                        )
                    }
                    return@launch
                }

                val biometricVenues = secureStorage.biometricVenuesList
                val restoredVenue = biometricVenues.firstOrNull { it.id == secureStorage.biometricVenueId }
                    ?: biometricVenues.firstOrNull()

                if (!authRepository.entrarConHuella(refreshToken, restoredVenue, sello)) {
                    // No es que la huella haya vencido: entró otra persona. Sus credenciales se quedan.
                    _uiState.update { it.copy(isLoading = false, errorMessage = AuthRepository.OTRA_PERSONA_ENTRO) }
                    return@launch
                }

                Log.d("🔐", "✅ Biometric login success")
                alEntrar(onSuccess)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("🔐", "❌ Biometric login failed: ${e.message}")
                val (texto, yaNoSirve) = falloDeLaHuella(e)
                _uiState.update { it.copy(isLoading = false, errorMessage = texto, canUseBiometric = it.canUseBiometric && !yaNoSirve) }
                // Clear expired biometric credentials (sólo si siguen siendo las que mandó ESTE intento)
                if (yaNoSirve) secureStorage.clearBiometricCredentialsSiSigue(refreshToken)
            }
        }
    }

    /**
     * «Continuar con Google» (hz:6bfcd3a1:D1). Comparte `isLoading` con contraseña y huella: un solo intento vivo.
     * El sello se toma AL TOCAR (D4): si mientras Google espera entra o sale alguien, esta entrada no se instala.
     */
    fun loginWithGoogle(activity: FragmentActivity, onSuccess: () -> Unit) {
        if (_uiState.value.isLoading) return
        val sello = secureStorage.generacion
        _uiState.update {
            it.copy(
                isLoading = true,
                esperandoNavegador = entrarConGoogle.abreNavegador,
                enviandoGoogle = false,
                errorMessage = null,
            )
        }

        intentoDeGoogle = viewModelScope.launch {
            val config = when (val c = authRepository.configDeGoogle()) {
                is ConfigDeGoogle.Lista -> c.config
                ConfigDeGoogle.SinRed -> return@launch falloDeGoogle(AuthRepository.SIN_CONEXION_PARA_GOOGLE)
                is ConfigDeGoogle.NoDisponible -> return@launch falloDeGoogle(c.texto ?: TEXTO_SERVIDOR_SIN_GOOGLE)
            }
            when (val pase = entrarConGoogle.pedirPase(activity, config)) {
                // Cerrar la pestaña también es lo que se hace cuando Google no carga: la misma sonda dice si fue la red
                // (Codex r4 #5); si no, callado.
                PaseDeGoogle.Cancelado -> falloDeGoogle(if (sinInternet()) AuthRepository.SIN_CONEXION_PARA_GOOGLE else null)
                is PaseDeGoogle.Fallo -> {
                    Log.w("🔐", "Google: ${pase.causa}")
                    falloDeGoogle(if (sinInternet()) AuthRepository.SIN_CONEXION_PARA_GOOGLE else pase.texto)
                }
                else -> {
                    // Desde aquí el intento ya no se cancela y «Cancelar» desaparece (Codex r2 #4).
                    _uiState.update { it.copy(esperandoNavegador = false, enviandoGoogle = true) }
                    when (val r = authRepository.loginWithGoogle(pase, sello)) {
                        is LoginResult.Success -> alEntrar(onSuccess)
                        is LoginResult.EligeSucursal -> preguntarSucursal(r.pendiente)
                        is LoginResult.Error -> falloDeGoogle(ServerErrorText.humanize(r.message))
                    }
                }
            }
        }
    }

    /**
     * ¿El fallo de Google fue por falta de internet? Con Wi‑Fi pero sin internet el monitor todavía dice «en línea»
     * (Codex r2 #7): ANDROID le pregunta al SERVIDOR. WINDOWS no: su texto de los 3 min ya dice la verdad.
     */
    private suspend fun sinInternet(): Boolean =
        !connectivityMonitor.isOnline() ||
            (!entrarConGoogle.abreNavegador && sondaAlServidor() == ConfigDeGoogle.SinRed)

    /** A lo más [SONDA_MS]: un SERVIDOR que acepta y no contesta no detiene la salida a contraseña (Codex r3 #3). */
    private suspend fun sondaAlServidor(): ConfigDeGoogle =
        withTimeoutOrNull(SONDA_MS) { authRepository.configDeGoogle() } ?: ConfigDeGoogle.SinRed

    private fun falloDeGoogle(texto: String?) {
        _uiState.update { it.copy(isLoading = false, esperandoNavegador = false, enviandoGoogle = false, errorMessage = texto) }
    }

    /**
     * El botón Atrás de la entrada. Con el pase ya enviado no hace nada: salir de la pantalla dejaría que el login, al
     * terminar, metiera a la persona desde la portada (Codex r3 #1). Esperando el navegador, cancela como siempre.
     */
    fun atras(onBack: () -> Unit) {
        if (_uiState.value.enviandoGoogle) return
        cancelarGoogle()
        when {
            // hz:23ae0a89:D3: regresa a la pregunta y no al correo. El SERVIDOR pudo anotar ya la que tocó por error, y al volver a poner su
            // contraseña entraría directo a ésa; desde la pregunta toca la buena, que queda anotada al final.
            _uiState.value.entrandoA != null -> {
                enCamino?.cancel()
                _uiState.update { it.copy(isLoading = false, entrandoA = null) }
            }
            _uiState.value.step != SignInStep.EMAIL -> goBackToEmail()
            else -> onBack()
        }
    }

    /** «Cancelar» y Atrás: el intento de Google se descarta y no se instala nada. */
    fun cancelarGoogle() {
        // Atrás se pulsa también con contraseña o huella en camino: sólo se corta un intento de Google vivo.
        val job = intentoDeGoogle?.takeIf { it.isActive && !_uiState.value.enviandoGoogle } ?: return
        entrarConGoogle.cancelar()
        job.cancel()
        intentoDeGoogle = null
        falloDeGoogle(null)
    }

    companion object {
        private const val SONDA_MS = 5_000L

        private const val TEXTO_SERVIDOR_SIN_GOOGLE =
            "Entrar con Google no está disponible por ahora. Entra con tu correo y contraseña."

        const val SIN_RED_PARA_EL_ENLACE = "Sin conexión: conéctate a internet para recibir el enlace."
    }
}

/**
 * hz:77a30fe8:D8: qué lee la persona cuando su huella no entró y si la huella guardada ya no sirve. Sólo la mata un 401 del SERVIDOR que no
 * sea por su sucursal, o que al aparato le falten sus datos. Antes la borraba cualquier fallo, también la falta de internet.
 */
private fun falloDeLaHuella(e: Exception): Pair<String, Boolean> {
    val vencida = "Sesión expirada. Inicia sesión con tu contraseña." to true
    if (e is IllegalStateException) return vencida
    val noSePudo = "No pudimos entrar con tu huella. Inténtalo otra vez o usa tu contraseña."
    if (e !is retrofit2.HttpException) return ServerErrorText.humanize(e, noSePudo) to false
    val (mensaje, codigo) = ServerErrorText.mensajeYCodigo(runCatching { e.response()?.errorBody()?.string() }.getOrNull())
    return when {
        mensaje == null -> noSePudo to false // no contestó el SERVIDOR (un proxy, un 502)
        codigo == SUCURSAL_NO_OPERA -> "$mensaje Para entrar a otra sucursal, inicia sesión sin la huella." to false
        e.code() == 401 -> vencida
        else -> ServerErrorText.humanize(mensaje, noSePudo) to false
    }
}
