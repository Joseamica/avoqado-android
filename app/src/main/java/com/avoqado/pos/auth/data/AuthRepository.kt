package com.avoqado.pos.auth.data

import android.util.Log
import com.avoqado.pos.auth.data.model.marca
import com.avoqado.pos.auth.data.model.AuthError
import com.avoqado.pos.auth.data.model.GoogleCodeRequest
import com.avoqado.pos.auth.data.model.GoogleConfigResponse
import com.avoqado.pos.auth.data.model.GoogleStateRequest
import com.avoqado.pos.auth.data.model.LoginRequest
import com.avoqado.pos.auth.data.model.LoginResponse
import com.avoqado.pos.auth.data.model.PaseDeGoogle
import com.avoqado.pos.auth.data.model.LoginResult
import com.avoqado.pos.auth.data.model.RefreshRequest
import com.avoqado.pos.auth.data.model.RefreshResponse
import com.avoqado.pos.auth.data.model.SwitchUserRequest
import com.avoqado.pos.auth.data.model.VenueData
import com.avoqado.pos.core.data.local.MarcaDeSucursal
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.StoredVenue
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.RefrescoExclusivo
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.notifications.data.NotificationsRepository
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.PromotionsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.transactions.data.TransactionRepository
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

sealed interface ConfigDeGoogle {
    data class Lista(val config: GoogleConfigResponse) : ConfigDeGoogle
    data object SinRed : ConfigDeGoogle
    /** [texto]: lo que dijo el SERVIDOR, si hay que enseñarlo (un 429 dice cuándo reintentar). */
    data class NoDisponible(val texto: String? = null) : ConfigDeGoogle
}

@Singleton
class AuthRepository @Inject constructor(
    private val apiService: ApiService,
    private val secureStorage: SecureStorage,
    private val productsRepository: ProductsRepository,
    private val discountsRepository: DiscountsRepository,
    private val promotionsRepository: PromotionsRepository,
    private val tpvSettingsRepository: TpvSettingsRepository,
    private val savedCartsRepository: SavedCartsRepository,
    private val inventoryRepository: InventoryRepository,
    private val transactionRepository: TransactionRepository,
    private val notificationsRepository: NotificationsRepository,
    /**
     * 🔴 El MISMO candado que usa `TokenRefreshAuthenticator`. Los dos refrescos de la app
     * salían por caminos distintos sin verse: el 2026-09-02 se solaparon en una Sunmi D3 y
     * el segundo, al presentar un refresh token que el servidor acababa de rotar, tumbó la
     * sesión del cajero. Ver `RefrescoExclusivo`.
     */
    private val refrescoExclusivo: RefrescoExclusivo,
    /** Huella (hz:45c542ef:D1): la lista y los PINs son de la sucursal; se vacían al cambiar de sucursal. Default para las pruebas de JVM. */
    private val almacenDactilar: com.avoqado.pos.dactilar.AlmacenDactilar? = null,
    /** Huella: el sondeo de la sucursal anterior se detiene ANTES de vaciar (Codex windows r1 #4). Default para las pruebas de JVM. */
    private val sincronizadorDeHuellas: com.avoqado.pos.dactilar.SincronizadorDeHuellas? = null,
    /** hz:fa9f0001:D3: la renovación con plazo total del autenticador, para ligar la sucursal. Default (Retrofit) para las pruebas de JVM. */
    private val renovador: com.avoqado.pos.core.data.network.TokenRefreshAuthenticator? = null,
    /** hz:45c542ef:D4: a quién deja entrar esta caja cuando el SERVIDOR no contesta. Default para las pruebas de JVM. */
    private val memoria: com.avoqado.pos.timeclock.data.MemoriaDelChecador? = null,
) {
    // Event emitted when venue changes — CartViewModel observes this to clear the cart
    private val _venueSwitched = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val venueSwitched: SharedFlow<Unit> = _venueSwitched.asSharedFlow()

    /**
     * hz:fa9f0001:D3 (dirección A): los ajustes de la sucursal nueva llegaron por detrás, ya soltada la ventana «Cambiando a…». La
     * pantalla recalcula sólo sus pestañas (p. ej. «Calendario») sin rehacer la navegación: una venta empezada entretanto se queda.
     */
    @Volatile var alLlegarAjustesDeLaSucursal: (() -> Unit)? = null

    /**
     * «¿Olvidaste tu contraseña?» (1-nov-2026: en ANDROID no hacía nada; iOS ya lo pedía). Devuelve `false` sólo si no
     * hubo red: cualquier respuesta del servidor cuenta como pedida, igual que en iOS, para no revelar si la cuenta existe.
     */
    suspend fun pedirRestablecerContrasena(email: String): Boolean = try {
        apiService.pedirRestablecerContrasena(
            com.avoqado.pos.auth.data.model.RestablecerContrasenaRequest(email.trim().lowercase()),
        )
        true
    } catch (e: java.io.IOException) {
        Log.w("🔐", "Restablecer contraseña sin red: ${e.message}")
        false
    } catch (e: retrofit2.HttpException) {
        Log.w("🔐", "Restablecer contraseña: HTTP ${e.code()} (no se le dice a quien lo pidió)")
        true
    }

    suspend fun loginWithEmail(
        email: String,
        password: String,
        rememberMe: Boolean = true,
    ): LoginResult {
        Log.d("🔐", "loginWithEmail - email: $email, rememberMe: $rememberMe")
        // D4: si mientras viaja este login entra o sale alguien, su respuesta tardía no se instala.
        val sello = secureStorage.generacion

        return try {
            val response = apiService.login(
                LoginRequest(
                    email = email.trim().lowercase(),
                    password = password,
                    rememberMe = rememberMe,
                ),
            )

            if (response.success && response.accessToken != null && response.user != null) {
                instalarOPreguntar(response, sello)
            } else {
                val message = response.message ?: "Error al iniciar sesión"
                Log.e("🔐", "❌ Login failed: $message")
                LoginResult.Error(message)
            }
        } catch (e: retrofit2.HttpException) {
            val errorMessage = when (e.code()) {
                401 -> "Correo electrónico o contraseña incorrectos."
                403 -> parseForbiddenError(e)
                else -> "Error del servidor (${e.code()})"
            }
            Log.e("🔐", "❌ Login HTTP error: ${e.code()} - $errorMessage")
            LoginResult.Error(errorMessage)
        } catch (e: Exception) {
            Log.e("🔐", "❌ Login exception: ${e.message}")
            LoginResult.Error(textoDeFalloAlEntrar(e))
        }
    }

    /** hz:23ae0a89:D3: si el SERVIDOR dice que falta elegir sucursal, no se guarda nada: contesta con qué preguntar. */
    private fun instalarOPreguntar(response: LoginResponse, sello: Long): LoginResult {
        val entre = response.elegirSucursalEntre.orEmpty().mapNotNull { id -> response.user?.venues?.firstOrNull { it.id == id } }
        return if (entre.size < 2) instalarLogin(response, sello) else LoginResult.EligeSucursal(EntradaPendiente(response, sello, entre))
    }

    /**
     * hz:23ae0a89:D3: termina de entrar a la sucursal que tocó la persona y ahí, por fin, guarda la sesión en el aparato.
     *
     * 🔴 Si se pierde la respuesta de un intento y luego se toca OTRA sucursal, el SERVIDOR contesta con la llave que ya había emitido
     * para la primera: el acceso sale de una y la llave de la otra. Por eso, si con esta llave se mandó antes otra sucursal, se renueva
     * una vez más con la que acaba de llegar. La llave vigente se cambia en cuanto llega cada respuesta, nunca al final.
     */
    suspend fun entrarALaSucursal(pendiente: EntradaPendiente, venueId: String): LoginResult = try {
        val tokens = withTimeoutOrNull(PLAZO_DEL_PIN_MS) {
            suspend fun renovar(): RefreshResponse {
                pendiente.enviadas += venueId
                return apiService.entrarALaSucursal(RefreshRequest(pendiente.llave, venueId))
            }
            var r = renovar()
            val pudoSerDeOtra = pendiente.enviadas.any { it != venueId }
            pendiente.recibir(r.refreshToken)
            if (pudoSerDeOtra) {
                r = renovar()
                pendiente.recibir(r.refreshToken)
            }
            r
        } ?: throw java.net.SocketTimeoutException("elegir sucursal sin respuesta en $PLAZO_DEL_PIN_MS ms")
        val entrada = pendiente.respuesta.copy(accessToken = tokens.accessToken, refreshToken = tokens.refreshToken, selectedVenueId = venueId)
        // Si el aparato no la pudo guardar, el sello de esta entrada ya no sirve: se vuelve a empezar.
        instalarLogin(entrada, pendiente.sello, tokens.marcasDeSucursal).let { if (it is LoginResult.Error) it.copy(volverAEntrar = true) else it }
    } catch (e: retrofit2.HttpException) {
        if (e.code() == 401) LoginResult.Error(ENTRADA_VENCIDA, volverAEntrar = true)
        else LoginResult.Error(mensajeDelServidor(e) ?: "Error del servidor (${e.code()})")
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("🔐", "Entrar a la sucursal elegida: ${e.javaClass.simpleName}")
        LoginResult.Error(SIN_CONEXION_PARA_LA_SUCURSAL)
    }

    /**
     * El guardado compartido del correo y de Google: la sucursal la elige el SERVIDOR (`selectedVenueId`), si no, la primera.
     * [marcas]: si las ventas de cada sucursal están prendidas; vacía, las que venían con la entrada.
     */
    private fun instalarLogin(response: LoginResponse, sello: Long, marcas: List<MarcaDeSucursal> = emptyList()): LoginResult {
        val user = response.user!!
        val venues = user.venues
        val primaryVenue = venues.firstOrNull { it.id == response.selectedVenueId } ?: venues.firstOrNull()

        if (primaryVenue == null) {
            Log.e("🔐", "Login failed: no venues")
            return LoginResult.Error("No tienes acceso a ninguna sucursal.")
        }

        // hz:45c542ef:D4: si la caja le guardaba otra sesión (le faltaba algo por subir), ésta la reemplaza: se cierra también en el SERVIDOR.
        val anterior = secureStorage.sesionesGuardadas.firstOrNull { it.staffId == user.id }?.refresh

        // Save session data (y la lista de venues del MISMO login, en el mismo paso: D4)
        var guardada = true
        val instalada = secureStorage.instalarSiSigue(sello) {
            // hz:66afeac5:D6: son dos archivos. Primero «Vendiendo» y las sucursales, y AL FINAL las llaves: si se va la luz en medio, la
            // caja abre en «Iniciar sesión» y nunca con quien entra «Vendiendo» como quien salió. Si algo no se guarda, ya no se sigue.
            guardada = venderComoQuienEntra(primaryVenue.id, user.id, user.firstName, user.lastName, user.email) &&
                secureStorage.guardarSucursales(venues.map { it.toStoredVenue() }) &&
                secureStorage.saveLogin(
                    userId = user.id,
                    email = user.email,
                    firstName = user.firstName,
                    lastName = user.lastName,
                    venueId = primaryVenue.id,
                    venueName = primaryVenue.name,
                    venueSlug = primaryVenue.slug,
                    role = primaryVenue.role,
                    accessToken = response.accessToken!!,
                    refreshToken = response.refreshToken ?: "",
                    venueTimezone = primaryVenue.timezone,
                    venuePermissions = primaryVenue.permisosPorGuardar,
                    permisosVigentes = primaryVenue.permisosVigentes,
                )
            secureStorage.anotarMarcas(marcas.ifEmpty { venues.map { it.marca() } })
        }
        if (instalada == null) {
            Log.w("🔐", "Login tardío: ya entró otra persona en este aparato, no se instala")
            return LoginResult.Error(OTRA_PERSONA_ENTRO)
        }
        if (!guardada) {
            // hz:66afeac5:D6: el disco no aceptó la entrada (en WINDOWS la memoria vuelve a la sesión anterior): se cierra, como el relevo.
            Log.e("🔐", "La entrada no se pudo guardar en el aparato: se cierra la sesión")
            secureStorage.clearSessionSiSigueLaGeneracion(instalada)
            return LoginResult.Error(NO_SE_GUARDO_LA_ENTRADA)
        }

        anterior?.let { alcanceDeLaRed.launch { avisarCierreAlServidor(it) } }
        Log.d("🔐", "✅ Login successful - user: ${user.id}, venue: ${primaryVenue.name}")

        return LoginResult.Success(
            userId = user.id,
            email = user.email,
            firstName = user.firstName,
            lastName = user.lastName,
            venues = venues,
        )
    }

    /** ¿Este servidor y este aparato pueden entrar con Google? (hz:6bfcd3a1:D1) */
    suspend fun configDeGoogle(): ConfigDeGoogle = try {
        val c = apiService.configDeGoogle()
        if (c.android || c.windows) ConfigDeGoogle.Lista(c) else ConfigDeGoogle.NoDisponible()
    } catch (e: java.io.IOException) {
        ConfigDeGoogle.SinRed
    } catch (e: retrofit2.HttpException) {
        // 429: el SERVIDOR dice cuándo reintentar y eso se enseña (Codex r3 #4); lo demás es «no disponible».
        ConfigDeGoogle.NoDisponible(if (e.code() == 429) mensajeDelServidor(e) else null)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        // Un 200 que no es JSON (portal cautivo) es «sin internet de verdad».
        ConfigDeGoogle.SinRed
    }

    /** Entrar con el pase de Google. El [sello] se toma ANTES de pedirlo (D4), como en `loginWithEmail`. */
    suspend fun loginWithGoogle(pase: PaseDeGoogle, sello: Long, rememberMe: Boolean = true): LoginResult = try {
        val response = when (pase) {
            is PaseDeGoogle.Vuelta -> apiService.loginWithGoogleState(GoogleStateRequest(pase.state, pase.codeVerifier, rememberMe))
            is PaseDeGoogle.Codigo -> apiService.loginWithGoogleCode(
                GoogleCodeRequest(pase.code, pase.codeVerifier, pase.redirectUri, rememberMe),
            )
            is PaseDeGoogle.Fallo -> return LoginResult.Error(pase.texto)
            PaseDeGoogle.Cancelado -> return LoginResult.Error(NO_SE_PUDO_ENTRAR)
        }
        if (response.success && response.accessToken != null && response.user != null) instalarOPreguntar(response, sello)
        else LoginResult.Error(response.message ?: NO_SE_PUDO_ENTRAR)
    } catch (e: retrofit2.HttpException) {
        LoginResult.Error(mensajeDelServidor(e) ?: "Error del servidor (${e.code()})")
    } catch (e: java.io.IOException) {
        LoginResult.Error(SIN_CONEXION_PARA_GOOGLE)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        LoginResult.Error(SIN_CONEXION_PARA_GOOGLE)
    }

    /**
     * Cambiar de usuario con PIN, sin cerrar sesión.
     *
     * Lo pidió el founder así (2026-08-29): «en lugar de que tenga que cerrar sesión y poner su
     * mail y contraseña otra vez… que salga el pinpad», y **«es como un logout login pero con
     * pin»**. Esa frase es el contrato: el servidor devuelve la MISMA forma que el login
     * (`LoginResponse`), así que aquí se guarda con el MISMO `saveLogin` — un segundo camino de
     * guardado es justo donde se quedaría un permiso viejo sin que nadie se entere.
     *
     * 🔴 Lo que NO se toca: el selector «Vendiendo: X» de la pantalla de cobro sigue siendo libre
     * y sin PIN (decisión del founder). Cambiar de vendedor es un gesto de mostrador; cambiar de
     * usuario es tomar posesión del aparato.
     *
     * Sin respuesta del SERVIDOR entra quien ya entró en este aparato con su PIN (founder, 25-dic, hz:45c542ef:D4): [entrarDeMemoria].
     *
     * [huella]: el PIN viene de la cajita de esa persona (hz:45c542ef:D1); sin ella, el cuerpo es el de hoy. [laCajitaSigue]: ¿la cajita aún
     * lo guarda para ella?
     * [conservar]: quien sale tiene algo por subir; no pierde su sesión hasta que suba.
     */
    suspend fun switchUser(
        pin: String,
        huella: com.avoqado.pos.dactilar.HuellaDelPin? = null,
        conservar: Boolean = false,
        laCajitaSigue: (() -> Boolean)? = null,
    ): SwitchUserResult {
        val venueId = secureStorage.venueId
        if (venueId.isNullOrBlank()) {
            Log.e("🔐", "switchUser sin venue local")
            return SwitchUserResult.Error("Vuelve a iniciar sesión para continuar.")
        }

        // D4: un PIN cuya respuesta llega después de que entró o salió alguien no se instala. Si la sesión de quien sale
        // se cierra sola mientras viaja (el SERVIDOR la revoca al aceptar el PIN), la pantalla ya volvió al acceso y esta
        // petición se cancela con ella, como hoy: se vuelve a entrar (decisión documentada en el plan v3).
        val sello = secureStorage.generacion
        val epoca = epocaDeLaMemoria()

        return try {
            enRelevo(pin) { derivado ->
                // hz:4e87da3e:D15: tope total sólo a la llamada (nunca a la instalación): con el SERVIDOR mudo la CAJERA esperaba ~40 s.
                // Si vence, la caja se queda con quien estaba; perder la respuesta es seguro desde D2 (la sesión nueva queda pendiente).
                val response = kotlinx.coroutines.withTimeoutOrNull(PLAZO_DEL_PIN_MS) {
                    apiService.switchUser(venueId, SwitchUserRequest(pin, huella?.paraStaffVenueId, huella?.huellaRevision, conservar.takeIf { it }))
                } ?: throw java.net.SocketTimeoutException("switch-user sin respuesta en $PLAZO_DEL_PIN_MS ms")
                recordarAcceso(venueId, pin, response.user, response.pinVersion, response.credencialDeRelevo, epoca)
                instalarRelevo(response, sello, derivado, conservar)
            }
        } catch (e: retrofit2.HttpException) {
            if (e.code() >= 500) return sinRespuestaAlCambiar(pin, venueId, sello, huella, laCajitaSigue)
            // hz:45c542ef:D1: el `code` del SERVIDOR (sólo en el 422 de la huella) viaja con el rechazo.
            var codigo: String? = null
            // 401 es el rechazo esperado del PIN; el resto se nombra sin adornos.
            val message = when (e.code()) {
                // Un 422 con `code` (p. ej. `HUELLA_PIN_VIEJO`) trae su texto tal cual; sin `code`, lo de hoy.
                422 -> mensajeYCodigoDelServidor(e).let { (texto, c) ->
                    codigo = c
                    if (c != null && texto != null) texto else "Error del servidor (422)"
                }
                // hz:4e87da3e:D5: la sesión de este aparato ya se cerró (la sacaron desde el panel, se cerró en otro lado): no es el PIN.
                401 -> if (esSesionCerrada(e)) SESION_YA_CERRADA else "PIN incorrecto".also { olvidarAcceso(venueId, pin) }
                429 -> "Demasiados intentos. Espera unos minutos o inicia sesión con tu contraseña."
                // 🔴 [Auditoría 2026-08-30] Un 403 aquí NO es un PIN equivocado: es el servidor
                // diciendo por qué ESTA sesión no puede relevar (el negocio está suspendido, o la
                // sesión nació sin aparato y hay que volver a entrar con contraseña). Ese texto ya
                // viene escrito para el usuario, así que se muestra tal cual en vez de taparlo con
                // "Error del servidor (403)", que no le dice a nadie qué hacer.
                //
                // Se lee el CAMPO `message` del JSON, nunca buscando palabras dentro del cuerpo:
                // el `parseForbiddenError` de este mismo archivo hace substring matching y es el
                // antipatrón que ya costó un botón fantasma en la PAX. Un cuerpo ilegible cae al
                // texto por defecto, nunca a una interpretación inventada.
                403 -> mensajeDelServidor(e) ?: "No puedes cambiar de usuario en este aparato."
                else -> "Error del servidor (${e.code()})"
            }
            Log.e("🔐", "❌ switchUser HTTP ${e.code()}")
            if (codigo == com.avoqado.pos.dactilar.DedoAPin.HUELLA_PIN_VIEJO) olvidarAcceso(venueId, pin)
            SwitchUserResult.Error(message, codigo)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e   // cerraron la hoja: nadie entra
        } catch (e: Exception) {
            Log.w("🔐", "switchUser sin respuesta: ${e.javaClass.simpleName}")
            sinRespuestaAlCambiar(pin, venueId, sello, huella, laCajitaSigue)
        }
    }

    // MARK: - Entrar sin internet (hz:45c542ef:D4)

    private suspend fun sinRespuestaAlCambiar(
        pin: String, venueId: String, sello: Long, huella: com.avoqado.pos.dactilar.HuellaDelPin?, laCajitaSigue: (() -> Boolean)?,
    ): SwitchUserResult = when (val r = entrarDeMemoria(pin, venueId, sello, huella, laCajitaSigue)) {
        is com.avoqado.pos.bloqueo.RespuestaDelServidor.Abierto, is com.avoqado.pos.bloqueo.RespuestaDelServidor.Entro ->
            SwitchUserResult.Success(userId = secureStorage.userId.orEmpty(), firstName = secureStorage.userFirstName, role = secureStorage.userRole)
        is com.avoqado.pos.bloqueo.RespuestaDelServidor.Mensaje -> SwitchUserResult.Error(r.texto)
        is com.avoqado.pos.bloqueo.RespuestaDelServidor.Espera -> SwitchUserResult.Error(com.avoqado.pos.timeclock.data.ESPERA_30_SEGUNDOS)
        else -> SwitchUserResult.Error(com.avoqado.pos.timeclock.data.NO_TE_CONOCE_SIN_INTERNET)
    }

    /**
     * El SERVIDOR no contestó: entra quien ya entró en este aparato con ese PIN, con lo que podía hacer la última vez. Su sesión se abre sola
     * cuando vuelve la red, y quien sale conserva la suya hasta que sube lo que dejó. `SinRespuesta` = la caja no conoce ese PIN (o el de otra
     * persona con [puedeRelevo] en falso).
     */
    private suspend fun entrarDeMemoria(
        pin: String,
        venueId: String,
        sello: Long,
        huella: com.avoqado.pos.dactilar.HuellaDelPin?,
        laCajitaSigue: (() -> Boolean)?,
        puedeRelevo: Boolean = true,
    ): com.avoqado.pos.bloqueo.RespuestaDelServidor {
        val memoria = memoria ?: return com.avoqado.pos.bloqueo.RespuestaDelServidor.SinRespuesta
        val acceso = when (val r = withContext(Dispatchers.IO) { memoria.acceso(venueId, pin) }) {
            is com.avoqado.pos.timeclock.data.Reconocido.Es -> r.quien
            is com.avoqado.pos.timeclock.data.Reconocido.Espera -> return com.avoqado.pos.bloqueo.RespuestaDelServidor.Espera(r.ms)
            com.avoqado.pos.timeclock.data.Reconocido.NoLoConoce -> return com.avoqado.pos.bloqueo.RespuestaDelServidor.SinRespuesta
        }
        // Con el dedo entra sólo la persona del dedo («<id de StaffVenue>:<versión>»), y si la cajita todavía guarda ese PIN para ella.
        if (huella != null && (acceso.pinVersion.substringBefore(':') != huella.paraStaffVenueId || laCajitaSigue?.invoke() == false)) {
            return com.avoqado.pos.bloqueo.RespuestaDelServidor.Mensaje(com.avoqado.pos.dactilar.DedoAPin.TEXTO_PIN_VIEJO)
        }
        val quien = acceso.quien
        if (quien.id == secureStorage.userId) return com.avoqado.pos.bloqueo.RespuestaDelServidor.Abierto(acceso.pinVersion)
        if (!puedeRelevo) return com.avoqado.pos.bloqueo.RespuestaDelServidor.SinRespuesta
        if (secureStorage.sucursalPorLigar()) return com.avoqado.pos.bloqueo.RespuestaDelServidor.Mensaje(CAMBIAR_PIDE_INTERNET)
        // El candado de la pantalla la reconoce sin internet desde ahora. El `sid` se lo pone [SecureStorage.entrarSinRed].
        val verificador = withContext(Dispatchers.Default) {
            com.avoqado.pos.bloqueo.VerificadorDePin.crear(pin, com.avoqado.pos.bloqueo.SesionDelCandado(quien.id, venueId, sid = ""), acceso.pinVersion)
        }
        return when (entrarConservando(quien, sello) { secureStorage.entrarSinRed(sello, quien, acceso.credencial, verificador) }) {
            true -> com.avoqado.pos.bloqueo.RespuestaDelServidor.Entro(quien.firstName).also { Log.d("🔐", "✅ Cambio de usuario sin internet") }
            false -> com.avoqado.pos.bloqueo.RespuestaDelServidor.Mensaje(NO_SE_PUDO_CAMBIAR)
            null -> com.avoqado.pos.bloqueo.RespuestaDelServidor.Mensaje(OTRA_PERSONA_ENTRO)
        }
    }

    /**
     * Entra [quien] y quien sale conserva su sesión: [meterSuSesion] es la escritura de las llaves, al final como siempre (hz:66afeac5:D6).
     * `false` = el disco no la aceptó: sigue quien estaba, también en «Vendiendo» y en sus sucursales. `null` = ya entró alguien más.
     */
    private fun entrarConservando(quien: com.avoqado.pos.auth.data.model.UserData, sello: Long, meterSuSesion: () -> Boolean): Boolean? {
        val venue = quien.venues.firstOrNull() ?: return false
        var entro = false
        secureStorage.instalarSiSigue(sello) {
            val sucursales = secureStorage.venuesList
            val vendiendo = secureStorage.selectedStaffIdForCurrentVenue
            val vendiendoNombre = secureStorage.selectedStaffNameForCurrentVenue
            entro = venderComoQuienEntra(venue.id, quien.id, quien.firstName, quien.lastName, quien.email) &&
                secureStorage.guardarSucursales(listOf(venue.toStoredVenue())) && meterSuSesion()
            if (entro) {
                secureStorage.anotarMarcas(quien.venues.map { it.marca() })
                notificationsRepository.clearCache()   // hz:4e87da3e:D8: ver [instalarRelevo]
            } else {
                secureStorage.venuesList = sucursales
                if (vendiendo != null) secureStorage.saveSelectedStaffForCurrentVenue(vendiendo, vendiendoNombre.orEmpty())
                else secureStorage.clearSelectedStaffForCurrentVenue()
            }
        } ?: return null
        return entro
    }

    /**
     * El SERVIDOR aceptó el PIN de [quien]: desde ahora puede entrar aquí sin internet. Se guarda antes de ponerla en la pantalla: si la app muere
     * justo después, la caja ya la conoce. Cuesta ~0.2 s en una D3.
     */
    private suspend fun recordarAcceso(
        venueId: String, pin: String, quien: com.avoqado.pos.auth.data.model.UserData?, pinVersion: String?, credencial: String?, epoca: Long,
    ) {
        if (memoria == null || quien == null || pinVersion == null || credencial == null) return
        val recordar = { memoria.recordarAcceso(venueId, pin, quien, pinVersion, credencial, epoca) }
        // El almacén cifrado puede tropezar una vez. Si tampoco a la segunda, entra igual: sin internet se le dirá que la caja no conoce su PIN.
        withContext(Dispatchers.IO) { recordar() || recordar() }
    }

    /**
     * De quien está en la pantalla, la copia de su PIN lleva los permisos de su sesión: sin internet no vuelve con lo que ya le quitaron. Se
     * llama DESPUÉS de guardar esa copia con algo leído o pedido antes; lo que cambie más tarde lo pone `TpvSettingsRepository`. No va al
     * entrar con PIN: ahí lo que dice el SERVIDOR es más nuevo que la sesión que sale (Codex ANDROID r2 y r3).
     */
    private suspend fun igualarCopiaConLaPantalla(venueId: String) {
        val memoria = memoria ?: return
        withContext(Dispatchers.IO) {
            do {
                val sello = secureStorage.generacion
                val quien = secureStorage.userId ?: return@withContext
                val permisos = secureStorage.venuePermissions
                if (secureStorage.venueId != venueId || !secureStorage.listaDePermisosVigente || secureStorage.generacion != sello) return@withContext
                memoria.ponerPermisosAlDia(venueId, quien, permisos)
                // Si cambiaron entre leerlos y guardarlos, otra vuelta.
            } while (secureStorage.venuePermissions != permisos)
        }
    }


    /** La del aparato ANTES de preguntar: si mientras tanto se cierra su sesión, lo que llegue ya no se recuerda. */
    private suspend fun epocaDeLaMemoria(): Long = memoria?.let { withContext(Dispatchers.IO) { it.epoca() } } ?: 0L

    private suspend fun olvidarAcceso(venueId: String, pin: String) = withContext(Dispatchers.IO) { memoria?.olvidar(venueId, pin) }

    /** Quien tiene la caja, con la forma en que la manda el SERVIDOR. */
    private fun quienEsta(): com.avoqado.pos.auth.data.model.UserData? {
        val venue = secureStorage.venuesList.firstOrNull { it.id == secureStorage.venueId } ?: return null
        return com.avoqado.pos.auth.data.model.UserData(
            id = secureStorage.userId ?: return null,
            email = secureStorage.userEmail.orEmpty(),
            firstName = secureStorage.userFirstName,
            lastName = secureStorage.userLastName,
            venues = listOf(
                VenueData(
                    id = venue.id, name = venue.name, slug = venue.slug, logo = venue.logo, role = secureStorage.userRole,
                    roleDisplayName = secureStorage.nombreDelPuesto, timezone = venue.timezone, permissions = secureStorage.venuePermissions,
                    organizationId = venue.organizationId, type = venue.venueType, permisosVigentes = secureStorage.listaDePermisosVigente,
                ),
            ),
        )
    }

    /**
     * De quienes entran aquí sin internet, el SERVIDOR dice quiénes siguen trabajando con ese mismo PIN y qué pueden hacer hoy; a los demás se
     * les olvida. Sin una respuesta suya no se olvida a nadie. La corre [SesionesDeLaCaja].
     */
    suspend fun confirmarAccesos() {
        val memoria = memoria ?: return
        val venueId = secureStorage.venueId ?: return
        withContext(Dispatchers.IO) { memoria.accesos(venueId) }.chunked(PERSONAS_POR_PREGUNTA).forEach { grupo ->
            val vigentes = try {
                apiService.relevoVigentes(
                    venueId,
                    com.avoqado.pos.auth.data.model.RelevoVigentesRequest(
                        grupo.map { com.avoqado.pos.auth.data.model.PersonaDeLaCaja(it.quien.id, it.pinVersion) },
                    ),
                ).personas
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("🔐", "No se pudo confirmar quién entra sin internet: ${e.javaClass.simpleName}")
                return
            }
            withContext(Dispatchers.IO) { memoria.confirmarAccesos(venueId, grupo, vigentes.associate { it.pinVersion to it.user }) }
            igualarCopiaConLaPantalla(venueId)
        }
    }

    /**
     * «Cambiar usuario» de hoy, tal cual: instala la sesión de quien entró con su PIN. Lo usan Más (`switch-user`) y el candado de la
     * pantalla (`screen-unlock` con `SWITCHED`), con el MISMO código (bloqueo de pantalla, hz:5e806e4b).
     *
     * 🔴 El verificador local del PIN de quien entra se guarda en la MISMA escritura que su sesión (si el SERVIDOR mandó su
     * `pinVersion`): nunca queda en disco una sesión de B sin su verificador ni con el de A. Se calcula ANTES (PBKDF2 tarda) y fuera
     * del candado.
     */
    private suspend fun instalarRelevo(
        response: com.avoqado.pos.auth.data.model.LoginResponse,
        sello: Long,
        derivado: kotlinx.coroutines.Deferred<com.avoqado.pos.bloqueo.PinDerivado>,
        conservar: Boolean = false,
    ): SwitchUserResult {
        val user = response.user
        val venue = user?.venues?.firstOrNull()

        if (!response.success || response.accessToken == null || user == null || venue == null) {
            return SwitchUserResult.Error(response.message ?: "No se pudo cambiar de usuario.")
        }
        val esLaMisma = user.id == secureStorage.userId
        // hz:45c542ef:D4: el SERVIDOR que sabe conservar siempre manda la credencial. Si regresaron el anterior, cerraría la sesión de quien sale
        // en cuanto se use la nueva: no se usa (avisarle que se cierre ya sería usarla) y espera a que suba lo suyo, como antes de D4.
        if (conservar && !esLaMisma && response.credencialDeRelevo == null) return SwitchUserResult.Error(HAY_SIN_ENVIAR)
        val verificador = verificadorDeQuienEntra(derivado, user.id, venue.id, response.accessToken, response.pinVersion)

        // hz:45c542ef:D4: la sesión que esta persona ya tenía en la caja (guardada, o la de la pantalla si puso su propio PIN) la reemplaza la
        // nueva: se cierra también en el SERVIDOR, que no lo sabe.
        val anterior = if (esLaMisma) secureStorage.refreshToken.takeIf { conservar } else secureStorage.sesionesGuardadas.firstOrNull { it.staffId == user.id }?.refresh
        fun cerrarLaAnterior() { anterior?.let { alcanceDeLaRed.launch { avisarCierreAlServidor(it) } } }
        if (conservar && !esLaMisma) {
            val entro = entrarConservando(user, sello) {
                secureStorage.entrarConSuSesion(sello, user, response.accessToken, response.refreshToken.orEmpty(), verificador)
            }
            if (entro == true) {
                cerrarLaAnterior()
                return SwitchUserResult.Success(userId = user.id, firstName = user.firstName, role = venue.role)
            }
            // La que el SERVIDOR acaba de abrir no la usará nadie, y quien estaba sigue con la suya.
            alcanceDeLaRed.launch { avisarCierreAlServidor(response.refreshToken) }
            return SwitchUserResult.Error(if (entro == null) OTRA_PERSONA_ENTRO else NO_SE_PUDO_CAMBIAR)
        }

        // Reemplaza la sesión ENTERA: rol y permisos incluidos. Es lo que hace que el menú, los
        // botones y lo que se ve se repinten para quien acaba de entrar.
        // ponytail: entre que el SERVIDOR cierra la sesión de quien sale y aquí se instala la de quien entra hay ~0.1-1 s en que una
        // consulta de rutina con la llave vieja puede recibir 401 y cerrar la sesión. Es el mismo hueco de «Cambiar usuario» de hoy; se
        // anota como deuda aparte (el verificador ya no lo alarga: se calcula en paralelo).
        var guardada = true
        val instalada = secureStorage.instalarSiSigue(sello) {
            // hz:66afeac5:D6: el mismo orden que al entrar con contraseña (ver `instalarLogin`): las llaves, al final.
            // 🔴 La venta se atribuye a quien acaba de entrar. Sin esto, entra Ana y las ventas
            // siguen saliendo a nombre del anterior. El cajero puede cambiarlo enseguida desde
            // Cobrar, sin PIN — eso no se toca.
            guardada = venderComoQuienEntra(venue.id, user.id, user.firstName, user.lastName, user.email) &&
                // 🔴 `venuesList` TAMBIÉN se reemplaza. Se descubrió en el simulador de iPad, donde la
                // tarjeta de identidad saca el rol de esta lista y no de `saveLogin`: con sólo
                // `saveLogin`, el nombre cambiaba a la persona nueva y la píldora seguía diciendo
                // «Propietario». Un rol que miente sobre lo que alguien puede hacer es peor que no
                // mostrarlo. Se arregla en las DOS apps aunque el síntoma se viera en una: la lista
                // la leen varias pantallas y el dato quedaba viejo igual.
                secureStorage.guardarSucursales(listOf(venue.toStoredVenue())) &&
                secureStorage.saveLogin(
                    userId = user.id,
                    email = user.email,
                    firstName = user.firstName,
                    lastName = user.lastName,
                    venueId = venue.id,
                    venueName = venue.name,
                    venueSlug = venue.slug,
                    role = venue.role,
                    accessToken = response.accessToken,
                    refreshToken = response.refreshToken ?: "",
                    venueTimezone = venue.timezone,
                    venuePermissions = venue.permisosPorGuardar,
                    permisosVigentes = venue.permisosVigentes,
                    // El verificador del PIN de quien entra va en la MISMA escritura que su sesión (Codex bloqueo r1 #4).
                    verificadorDePin = verificador,
                )
            secureStorage.anotarMarcas(user.venues.map { it.marca() })

            // hz:4e87da3e:D8 (Codex r1): los avisos personales de quien salió no se le enseñan a quien entra, ni un instante al abrir
            // «Notificaciones»: se vacían en la misma instalación.
            notificationsRepository.clearCache()
        }
        if (instalada == null) {
            Log.w("🔐", "PIN tardío: ya entró otra persona en este aparato, no se instala")
            return SwitchUserResult.Error(OTRA_PERSONA_ENTRO)
        }
        if (!guardada) {
            // El disco no aceptó la sesión de quien entró (se espera al disco; hz:66afeac5:D6 también sin verificador): no se dice «listo» con una sesión
            // que se perdería al reiniciar. Se cierra (como una sesión vencida) y se vuelve a entrar con contraseña.
            Log.e("🔐", "El relevo no se pudo guardar en el aparato: se cierra la sesión")
            secureStorage.clearSessionSiSigueLaGeneracion(instalada)
            return SwitchUserResult.Error("No se pudo guardar el cambio de usuario en este aparato. Vuelve a iniciar sesión.")
        }

        cerrarLaAnterior()
        Log.d("🔐", "✅ Cambio de usuario: ${user.email} (${venue.role})")
        return SwitchUserResult.Success(userId = user.id, firstName = user.firstName, role = venue.role)
    }

    private suspend fun verificadorDeQuienEntra(
        derivado: kotlinx.coroutines.Deferred<com.avoqado.pos.bloqueo.PinDerivado>,
        staffId: String,
        venueId: String,
        token: String,
        pinVersion: String?,
    ): com.avoqado.pos.bloqueo.VerificadorDePin? {
        val version = pinVersion ?: return null
        val sid = com.avoqado.pos.bloqueo.sidDelToken(token) ?: return null
        return derivado.await().para(com.avoqado.pos.bloqueo.SesionDelCandado(staffId, venueId, sid), version)
    }

    /**
     * Un relevo por PIN: el PBKDF2 del PIN de quien entra se calcula AL MISMO TIEMPO que la petición (QA D1 en la D3), y al llegar la
     * respuesta se instala en seguida, en la misma escritura que su sesión.
     */
    private suspend fun <T> enRelevo(
        pin: String,
        esRelevo: Boolean = true,
        bloque: suspend (kotlinx.coroutines.Deferred<com.avoqado.pos.bloqueo.PinDerivado>) -> T,
    ): T {
        // hz:5e806e4b:D7 (B′): desde antes de mandar el PIN hasta terminar de instalar, un rechazo «fue un relevo» del SERVIDOR a
        // una consulta de quien sale no saca a nadie a «Iniciar sesión». Si al terminar no entró nadie y el SERVIDOR ya cerró a
        // quien salía, se cierra entonces (`terminarRelevo`), como hoy.
        if (esRelevo) secureStorage.empezarRelevo()
        try {
            return kotlinx.coroutines.coroutineScope {
                bloque(async(Dispatchers.Default) { com.avoqado.pos.bloqueo.VerificadorDePin.derivar(pin) })
            }
        } finally {
            if (esRelevo && secureStorage.terminarRelevo()) Log.w("🔐", "El SERVIDOR cerró la sesión por un relevo que no se instaló: se cierra")
        }
    }

    /**
     * Bloqueo de pantalla con PIN (hz:5e806e4b): `screen-unlock`. Con [puedeRelevo] y el PIN de otra persona, el SERVIDOR corre el
     * «Cambiar usuario» de hoy y aquí se instala con [instalarRelevo]. Sin respuesta (sin red, DNS, plazo vencido) o con 5xx ⇒
     * [com.avoqado.pos.bloqueo.RespuestaDelServidor.SinRespuesta]; cualquier otra respuesta se respeta.
     */
    suspend fun destaparPantalla(
        pin: String,
        puedeRelevo: Boolean,
        huella: com.avoqado.pos.dactilar.HuellaDelPin? = null,
        conservar: Boolean = false,
        laCajitaSigue: (() -> Boolean)? = null,
    ): com.avoqado.pos.bloqueo.RespuestaDelServidor {
        val venueId = secureStorage.venueId
            ?: return com.avoqado.pos.bloqueo.RespuestaDelServidor.Mensaje("Vuelve a iniciar sesión para continuar.")
        val sello = secureStorage.generacion
        val epoca = epocaDeLaMemoria()
        val titular = memoria?.let { quienEsta() }
        return try {
            // Sólo con [puedeRelevo] el SERVIDOR puede relevar (y cerrar la sesión de quien la tiene): sólo entonces cuenta.
            enRelevo(pin, esRelevo = puedeRelevo) { derivado ->
                val r = apiService.screenUnlock(
                    venueId,
                    com.avoqado.pos.auth.data.model.ScreenUnlockRequest(pin, puedeRelevo, huella?.paraStaffVenueId, huella?.huellaRevision, conservar.takeIf { it }),
                )
                when (r.result) {
                    "UNLOCKED" -> com.avoqado.pos.bloqueo.RespuestaDelServidor.Abierto(r.pinVersion)
                        .also {
                            recordarAcceso(venueId, pin, titular, r.pinVersion, r.credencialDeRelevo, epoca)
                            igualarCopiaConLaPantalla(venueId)
                        }
                    "SWITCHED" -> {
                        recordarAcceso(venueId, pin, r.user, r.pinVersion, r.credencialDeRelevo, epoca)
                        when (val entro = instalarRelevo(r.comoLogin(), sello, derivado, conservar)) {
                            is SwitchUserResult.Success -> com.avoqado.pos.bloqueo.RespuestaDelServidor.Entro(entro.firstName)
                            is SwitchUserResult.Error -> com.avoqado.pos.bloqueo.RespuestaDelServidor.Mensaje(entro.message)
                        }
                    }
                    else -> com.avoqado.pos.bloqueo.RespuestaDelServidor.Mensaje("No se pudo abrir la caja. Inténtalo de nuevo.")
                }
            }
        } catch (e: retrofit2.HttpException) {
            Log.w("🔒", "screen-unlock HTTP ${e.code()}")
            when (val r = respuestaDelCandado(e)) {
                com.avoqado.pos.bloqueo.RespuestaDelServidor.SinRespuesta -> entrarDeMemoria(pin, venueId, sello, huella, laCajitaSigue, puedeRelevo)
                // Con [puedeRelevo] en falso el SERVIDOR dice lo mismo de un PIN bueno que es de otra persona: no se olvida.
                com.avoqado.pos.bloqueo.RespuestaDelServidor.Incorrecto -> r.also { if (puedeRelevo) olvidarAcceso(venueId, pin) }
                else -> r
            }
        } catch (e: java.io.IOException) {
            Log.w("🔒", "screen-unlock sin respuesta: ${e.javaClass.simpleName}")
            entrarDeMemoria(pin, venueId, sello, huella, laCajitaSigue, puedeRelevo)
        }
    }

    /** Bloqueo de pantalla (hz:5e806e4b): `screen-lock/learn`. 200 ⇒ su `pinVersion`; 422 ⇒ no es el PIN de quien tiene la sesión. */
    suspend fun aprenderPinDelCandado(pin: String): com.avoqado.pos.bloqueo.RespuestaDelServidor {
        val venueId = secureStorage.venueId
            ?: return com.avoqado.pos.bloqueo.RespuestaDelServidor.Mensaje("Vuelve a iniciar sesión para continuar.")
        return try {
            val epoca = epocaDeLaMemoria()
            val titular = memoria?.let { quienEsta() }
            val r = apiService.screenLockLearn(venueId, com.avoqado.pos.auth.data.model.AprenderPinRequest(pin))
            recordarAcceso(venueId, pin, titular, r.pinVersion, r.credencialDeRelevo, epoca)
            igualarCopiaConLaPantalla(venueId)
            com.avoqado.pos.bloqueo.RespuestaDelServidor.Abierto(r.pinVersion)
        } catch (e: retrofit2.HttpException) {
            Log.w("🔒", "screen-lock/learn HTTP ${e.code()}")
            respuestaDelCandado(e)
        } catch (e: java.io.IOException) {
            com.avoqado.pos.bloqueo.RespuestaDelServidor.SinRespuesta
        }
    }

    private fun respuestaDelCandado(e: retrofit2.HttpException): com.avoqado.pos.bloqueo.RespuestaDelServidor = when {
        // hz:45c542ef:D1: un 422 de la huella (`HUELLA_*`) NO es «PIN incorrecto»: trae su `code` y su texto tal cual.
        e.code() == 422 -> mensajeYCodigoDelServidor(e).let { (texto, c) ->
            if (c != null && c.startsWith("HUELLA_") && texto != null) com.avoqado.pos.bloqueo.RespuestaDelServidor.Mensaje(texto, c)
            else com.avoqado.pos.bloqueo.RespuestaDelServidor.Incorrecto
        }
        e.code() >= 500 -> com.avoqado.pos.bloqueo.RespuestaDelServidor.SinRespuesta
        e.code() == 429 -> com.avoqado.pos.bloqueo.RespuestaDelServidor.Mensaje(
            mensajeDelServidor(e) ?: "Demasiados intentos. Espera unos minutos.",
        )
        else -> com.avoqado.pos.bloqueo.RespuestaDelServidor.Mensaje(mensajeDelServidor(e) ?: "Error del servidor (${e.code()})")
    }

    /**
     * Corre el refresco bajo el candado compartido, sin bloquear el hilo principal.
     *
     * `withContext(Dispatchers.IO)`: `RefrescoExclusivo` usa un `ReentrantLock` —el único
     * candado que pueden tomar los dos mundos, el hilo de OkHttp del autenticador y esta
     * corrutina— y esperarlo bloquea el hilo que lo pide. En IO eso es lo esperado; en Main
     * congelaría la pantalla mientras el otro refresco termina.
     */
    private suspend fun <T> enExclusiva(quien: String?, bloque: suspend () -> T): T =
        withContext(Dispatchers.IO) {
            // runBlocking DENTRO del candado a propósito: un ReentrantLock pertenece al HILO
            // que lo tomó, así que si el bloque suspendiera y se reanudara en otro hilo, el
            // unlock reventaría con IllegalMonitorStateException. Así todo —tomar, ejecutar,
            // soltar— ocurre en el mismo hilo de IO.
            refrescoExclusivo.enExclusiva(quien) { runBlocking { bloque() } }
        }

    /**
     * Entra con la huella (D4). Pide la renovación con la llave de la huella y, dentro del mismo candado, guarda la llave
     * rotada en la reserva de la huella SIEMPRE (comparando con la enviada: con la vieja, la siguiente huella mandaría un
     * refresh consumido y el servidor revocaría la sesión, Codex plan r1 #2) y luego instala la sesión, llaves e
     * identidad juntas, sólo si nadie entró ni salió desde [sello]. `false` = ya entró otra persona: no se instala.
     */
    suspend fun entrarConHuella(refreshToken: String, venue: StoredVenue?, sello: Long): Boolean {
        Log.d("🔐", "entrarConHuella - refreshing...")
        if (venue == null || secureStorage.biometricUserId == null) throw IllegalStateException("Missing biometric session data")

        return enExclusiva(secureStorage.biometricUserId) {
            // Antes de MANDAR la llave (Codex código r4 #1): si mientras esperaba turno ya entró alguien (por ejemplo, otro
            // toque de huella que terminó primero), esta llave puede estar consumida y mandarla revocaría la sesión nueva.
            if (!secureStorage.siSigueLaGeneracion(sello)) return@enExclusiva false
            val response = apiService.refreshToken(RefreshRequest(refreshToken, sucursalDeLaCaja = venue.id))
            secureStorage.guardarRotadaDeLaHuellaSiSigue(refreshToken, response.refreshToken)
            val instalada = secureStorage.instalarSiSigue(sello) {
                secureStorage.updateTokens(accessToken = response.accessToken, refreshToken = response.refreshToken)
                secureStorage.anotarMarcas(response.marcasDeSucursal)
                if (secureStorage.restoreBiometricSession(venue)) {
                    secureStorage.userId?.let { venderComoQuienEntra(venue.id, it, null, null, secureStorage.userEmail) }
                }
            }
            Log.d("🔐", if (instalada != null) "✅ Biometric login" else "Huella tardía: ya entró otra persona, no se instala")
            instalada != null
        }
    }

    /**
     * Re-emite la sesión para el venue que ya está seleccionado localmente.
     *
     * Esto repara sesiones creadas por versiones anteriores donde el storage
     * cambió de venue, pero el JWT conservó el venue previo. Debe ejecutarse
     * antes de arrancar cualquier cola offline: `sync/intents` sí exige que el
     * venue de la URL coincida con el del token.
     *
     * Falla abierto cuando no hay red. El POS conserva su sesión y puede seguir
     * trabajando offline; el siguiente arranque o cambio de venue reintentará.
     */
    /**
     * hz:fa9f0001:D3: liga la sesión a la sucursal sólo si el cambio de sucursal todavía no lo logró ([SecureStorage.sucursalPorLigar]).
     * La usa la cola de Mesas antes de mandar: así una liga que falló (sin red, el SERVIDOR mudo) se reintenta con sus disparadores.
     */
    suspend fun ligarSiFalta(): Boolean = !secureStorage.sucursalPorLigar() || repairCurrentVenueBinding(soloSiFalta = true)

    suspend fun repairCurrentVenueBinding(soloSiFalta: Boolean = false): Boolean {
        // D4: si la sucursal cambia con la renovación en vuelo, las llaves rotadas se guardan igual (tirarlas deja un
        // refresh consumido) y se da UNA vuelta más por la sucursal que quedó (Codex plan r1 #4). Las dos vueltas son de
        // la sesión con que empezó: si mientras tanto entró otra persona, la segunda no la adopta (Codex código r1 #4).
        val sello = secureStorage.generacion
        repeat(2) {
            when (ligarAlVenueActual(sello, soloSiFalta)) {
                Ligado.SI -> return true
                Ligado.NO -> return false
                Ligado.CAMBIO_LA_SUCURSAL -> Log.w("🔄", "La sucursal cambió mientras se ligaba: otra vuelta por la vigente")
            }
        }
        return false
    }

    private enum class Ligado { SI, NO, CAMBIO_LA_SUCURSAL }

    private suspend fun ligarAlVenueActual(sello: Long, soloSiFalta: Boolean = false): Ligado {
        val venueId = secureStorage.venueId?.takeIf { it.isNotBlank() } ?: return Ligado.NO

        return try {
            // 🔴 El refresh token se relee DENTRO del candado: si el autenticador acaba de
            // rotarlo mientras esperábamos turno, el de fuera ya está consumido y mandarlo
            // sería exactamente el doble refresco que este candado existe para evitar.
            // Pedir y GUARDAR van los dos adentro: guardando afuera, otro renovador podía tomar turno con el refresh
            // que esta petición acababa de consumir (Codex plan r1).
            enExclusiva(secureStorage.userId) {
                // hz:fa9f0001:D3: otro ya la ligó mientras esta esperaba turno: no se rota el token otra vez.
                if (soloSiFalta && !secureStorage.sucursalPorLigar()) return@enExclusiva Ligado.SI
                // Si mientras esperaba turno entró o salió alguien, o se eligió otra sucursal, no se pide nada: esta
                // reparación ya no es de la sesión ni del local que hay (D4; el cambio de sucursal pide la suya).
                // Sesión, sucursal y llave se leen en un solo paso: entre mirar y leer no se cuela otra persona.
                val vigente = secureStorage.refreshSiSigue(sello, venueId) ?: return@enExclusiva Ligado.NO
                val tokens = renovador?.let { it.renovarParaLaSucursal(vigente, venueId) ?: return@enExclusiva Ligado.NO }
                    ?: apiService.refreshToken(RefreshRequest(vigente, venueId = venueId))
                // hz:ddfcd1d0:D5: es un dato de las sucursales, no de la sesión: se guarda aunque la sesión ya sea otra.
                secureStorage.anotarMarcas(tokens.marcasDeSucursal)
                // Si mientras tanto entró otra persona o se cerró la sesión, no se pisa (Codex, D9 del Cambio, 29-oct).
                if (!secureStorage.updateTokensSiSigue(vigente, tokens.accessToken, tokens.refreshToken)) {
                    Log.w("🔄", "La sesión cambió mientras se ligaba al venue: no se guarda")
                    Ligado.NO
                } else if (secureStorage.venueId != venueId) {
                    Ligado.CAMBIO_LA_SUCURSAL
                } else {
                    Log.d("🔄", "✅ Token ligado al venue actual")
                    secureStorage.marcarLigada(sello)
                    Ligado.SI
                }
            }
        } catch (e: Exception) {
            Log.w("🔄", "No se pudo ligar el token al venue actual: ${e.message}")
            Ligado.NO
        }
    }

    /** hz:fa9f0001:D3: donde corre la red del cambio de sucursal; no depende de la pantalla. Una prueba pone el suyo. */
    internal var alcanceDeLaRed: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * La red del cambio de sucursal, por detrás: primero el token ([ligarLaSucursal]), después el catálogo, los descuentos, las promociones y los
     * ajustes, como siempre. Si mientras tanto se eligió otra sucursal, no se pide nada: esa trae su propio refresco.
     */
    private suspend fun refrescarLaSucursal(venueId: String, sello: Long, liga: Job) {
        liga.join()
        // Dirección A: por generación, no sólo por sucursal (Centro → Norte → Centro: el primer Centro ya caducó).
        if (secureStorage.selloYSucursal() != (sello to venueId)) return

        // 3. Refetch essential data for the new venue
        // Codex r4 #6 y r6 #2: van «de fondo», con la venta quizá ya empezada: un 403 no abre el PIN de gerente encima de la caja.
        productsRepository.fetchProducts(venueId, enSegundoPlano = true)
        discountsRepository.fetchDiscounts(venueId, enFondo = true)
        promotionsRepository.refresh(venueId)
        tpvSettingsRepository.refreshSettingsForVenue(venueId)
        if (secureStorage.selloYSucursal() == (sello to venueId)) alLlegarAjustesDeLaSucursal?.invoke()
    }

    /**
     * hz:fa9f0001:D3 (Codex r1 #5): ligar el token a la sucursal nueva, que puede seguir en vuelo cuando la ventana ya se soltó. Quien
     * mande algo que el SERVIDOR compara contra el token (`sync/intents`) espera a que termine: [AppState] arranca la cola de Mesas detrás.
     */
    @Volatile
    var ligaDeLaSucursal: Job? = null
        private set

    private suspend fun ligarLaSucursal() {
        // 1.b 🔴 Re-emitir el token para el local nuevo.
        //
        // Sin esto la sesión quedaba partida: el storage decía un local y el
        // token seguía diciendo el anterior. Casi todo seguía "funcionando"
        // porque el server lee el venue de la URL, pero `sync/intents` compara
        // la URL contra el token y respondía 403 en bucle: los cobros hechos sin
        // red se quedaban atorados en el outbox sin subir nunca, sin aviso.
        //
        // Si falla (sin red), NO se aborta el cambio de local: el POS tiene que
        // poder vender igual. El token se re-emitirá en el siguiente refresh,
        // que ya conserva el venue.
        if (!repairCurrentVenueBinding() && secureStorage.refreshToken.isNullOrBlank()) {
            // Sin refresh token no hay forma de re-emitir: la sesión queda atada
            // al local anterior hasta el siguiente login. Se avisa en vez de
            // callar, que es justo lo que escondía el desajuste.
            Log.w("🔄", "Sin refresh token guardado: el token sigue apuntando al local anterior")
        }
    }

    /** `false` = el aparato no lo pudo guardar (o la sesión ya se cerró): sigue en la sucursal anterior y aquí no se tocó nada. */
    suspend fun switchVenue(venue: StoredVenue): Boolean {
        Log.d("🔄", "Switching to venue: ${venue.name}")

        // 1. Update SecureStorage with new venue
        if (!secureStorage.switchVenue(venue)) {
            Log.e("🔄", "❌ El cambio de sucursal no quedó guardado en el aparato: sigue en la anterior")
            return false
        }
        // Huella (hz:45c542ef:D1): la lista y los PINs eran de la sucursal anterior (la época sube: lo que venía en camino no escribe).
        // El secreto de cada caja se queda: la activación vive en el SERVIDOR. Primero se detiene el sondeo de la anterior: un tic suyo
        // después de vaciar preguntaría ya con la época nueva (Codex windows r1 #4); arranca otra vez con la nueva al rearmar la sesión.
        // Vaciar abre y escribe el archivo cifrado: fuera del hilo de pantalla, y antes de seguir (revisión final, menor 4).
        sincronizadorDeHuellas?.detener()
        almacenDactilar?.let { almacen -> withContext(Dispatchers.IO) { almacen.vaciar() } }
        // 1.a D8: los carritos guardados ya no se borran: cada uno se queda con su sucursal y se enseña sólo en ella.
        savedCartsRepository.alCambiarLaSesion()

        // 2. Clear ALL venue-specific cached data
        productsRepository.clearCache()
        discountsRepository.clearCache()
        promotionsRepository.clearCache()
        tpvSettingsRepository.clearCache()
        inventoryRepository.clearCache()
        transactionRepository.clearCache()
        notificationsRepository.clearCache()

        // 2.b hz:fa9f0001:D3: lo guardado en el aparato de la sucursal nueva, sin red: catálogo y ajustes (sin ellos un cobro saldría
        // con los de fábrica). Es lo mismo que queda hoy al cambiar SIN WiFi, cuando cada petición falla al instante.
        productsRepository.hidratarDelDisco(venue.id)
        tpvSettingsRepository.hidratarDelDisco(venue.id)

        // 3. La red, en su orden de siempre (ligar el token y luego pedir), en un alcance propio que no se corta: la ventana
        // «Cambiando a …» la espera a lo más [ESPERA_CON_LA_VENTANA_MS] y lo que falte sigue por detrás. Con el SERVIDOR mudo cada
        // petición esperaba hasta 30 s y la ventana tapaba la caja más de un minuto (medido en la SAMSUNG el 15-dic).
        val sello = secureStorage.generacion
        val liga = alcanceDeLaRed.launch { ligarLaSucursal() }.also { ligaDeLaSucursal = it }
        val red = alcanceDeLaRed.launch { refrescarLaSucursal(venue.id, sello, liga) }
        withTimeoutOrNull(ESPERA_CON_LA_VENTANA_MS) { red.join() }
            ?: Log.w("🔄", "La sucursal sigue refrescándose por detrás: el SERVIDOR tarda")

        // 4. Notify observers (CartViewModel) to clear cart
        _venueSwitched.tryEmit(Unit)

        Log.d("🔄", "✅ Switched to venue: ${venue.name}")
        return true
    }

    /** D66: toda sesión nueva vende a nombre de quien entró (ver [SecureStorage.venderComoQuienEntra]). */
    private fun venderComoQuienEntra(venueId: String, userId: String, firstName: String?, lastName: String?, email: String?) =
        secureStorage.venderComoQuienEntra(
            venueId = venueId,
            staffId = userId,
            staffName = listOfNotNull(firstName, lastName).joinToString(" ").ifBlank { email.orEmpty() }.ifBlank { "Staff" },
        )

    fun logout() {
        Log.d("🔐", "logout - clearing session")
        secureStorage.clearSession()
    }

    /**
     * hz:4e87da3e:D7 · después de «Cerrar sesión» (ya cerrada en la tablet), le avisa al SERVIDOR para que cierre la sesión de su
     * lado; antes seguía viva allá y su llave de renovación servía días. Sin red o con error no pasa nada: la tablet ya salió y la
     * sesión vence sola. Nunca frena ni deshace el cierre.
     */
    suspend fun avisarCierreAlServidor(refreshToken: String?) {
        if (refreshToken.isNullOrBlank()) return
        try {
            apiService.cerrarSesionEnElServidor(com.avoqado.pos.auth.data.model.CerrarSesionRequest(refreshToken))
        } catch (e: Exception) {
            Log.w("🔐", "No se pudo avisar el cierre al SERVIDOR (${e.javaClass.simpleName}): la sesión vence sola")
        }
    }

    fun isLoggedIn(): Boolean = secureStorage.isLoggedIn

    companion object {
        /** Un intento de entrar cuya respuesta llegó después de que entró o salió alguien (D4). */
        /** hz:fa9f0001:D3: lo más que la ventana «Cambiando a …» espera a la red; con red normal termina antes. */
        const val ESPERA_CON_LA_VENTANA_MS = 5_000L

        const val OTRA_PERSONA_ENTRO = "Ya entró otra persona en este aparato."
        const val HAY_SIN_ENVIAR = "Hay operaciones sin enviar. Espera a que se sincronicen antes de cambiar de usuario."
        /** hz:45c542ef:D4: el aparato no pudo guardar a quien entra; sigue quien estaba. */
        const val NO_SE_PUDO_CAMBIAR = "No se pudo cambiar de usuario en este aparato. Inténtalo de nuevo."

        /** Recién cambiada la sucursal, el SERVIDOR todavía no liga a nadie a ella: no hay con qué entrar. */
        const val CAMBIAR_PIDE_INTERNET = "Sin conexión. Para cambiar de usuario necesitas internet."

        /** Lo más que acepta el SERVIDOR en `relevo/vigentes`. */
        private const val PERSONAS_POR_PREGUNTA = 50

        const val NO_SE_GUARDO_LA_ENTRADA = "No se pudo guardar tu sesión. Vuelve a intentarlo. Si sigue igual, avisa a tu encargado: puede faltar espacio en este aparato."

        /**
         * C2 (ensayo 16-nov, `hz:033d44ca:D9`): entrar con correo y contraseña sin internet decía «Error de conexión. Verifica tu
         * internet.» en rojo, como si algo estuviera roto. Sin red es un estado normal: se dice qué pasa y qué hacer, en gris.
         */
        const val SIN_CONEXION_PARA_ENTRAR =
            "Sin conexión: para entrar con correo y contraseña se necesita internet. Inténtalo cuando vuelva la conexión."
        const val SIN_CONEXION_PARA_GOOGLE = "Sin conexión: conéctate a internet para entrar con Google."
        const val NO_SE_PUDO_ENTRAR = "No se pudo iniciar sesión. Inténtalo de nuevo."

        /** hz:23ae0a89:D3: al tocar la sucursal no hubo respuesta (sin internet o el SERVIDOR tarda). La pregunta sigue en pantalla. */
        const val SIN_CONEXION_PARA_LA_SUCURSAL = "Sin conexión con Avoqado: revisa tu internet y vuelve a tocar la sucursal."
        const val ENTRADA_VENCIDA = "Tu sesión venció. Vuelve a iniciar sesión."

        /** hz:4e87da3e:D5: «Cambiar usuario» con la sesión del aparato ya cerrada en el SERVIDOR (`code: SESSION_CLOSED`). */
        const val SESION_YA_CERRADA = "Esta sesión ya se cerró (por ejemplo, desde el panel). Vuelve a iniciar sesión."

        /** Los avisos de «sin conexión» de la entrada: van en gris, no como error (C2). PURA. */
        fun esAvisoSinConexion(mensaje: String): Boolean =
            mensaje == SIN_CONEXION_PARA_ENTRAR || mensaje == SIN_CONEXION_PARA_GOOGLE || mensaje == SIN_CONEXION_PARA_LA_SUCURSAL

        /** Un fallo de red (sin respuesta del servidor) es «sin conexión»; otra excepción, un fallo genérico. PURA. */
        fun textoDeFalloAlEntrar(e: Throwable): String = if (e is java.io.IOException) SIN_CONEXION_PARA_ENTRAR else NO_SE_PUDO_ENTRAR
    }

    /** hz:4e87da3e:D5: ¿el 401 dice que la sesión ya está cerrada (`code: SESSION_CLOSED`)? Un cuerpo ilegible no lo prueba. */
    private fun esSesionCerrada(e: retrofit2.HttpException): Boolean = try {
        val cuerpo = e.response()?.errorBody()?.string()
        (kotlinx.serialization.json.Json.parseToJsonElement(cuerpo ?: "") as? kotlinx.serialization.json.JsonObject)
            ?.get("code")?.let { it as? kotlinx.serialization.json.JsonPrimitive }?.content == "SESSION_CLOSED"
    } catch (_: Exception) {
        false
    }

    /**
     * El campo `message` del cuerpo de error, o null si no se puede leer.
     *
     * Lee la LLAVE, no el texto: comparar palabras dentro del cuerpo (como hace
     * `parseForbiddenError` aquí abajo) rompe en cuanto alguien reescribe una frase en el
     * servidor, y falla en silencio — el usuario ve el mensaje genérico y nadie se entera.
     */
    private fun mensajeDelServidor(e: retrofit2.HttpException): String? = try {
        mensajeDelCuerpo(e.response()?.errorBody()?.string())
    } catch (_: Exception) {
        null
    }

    /** `message` y `code` del cuerpo de error global (`{ message, code? }`), leído UNA vez; lo que no se pueda leer, `null`. */
    private fun mensajeYCodigoDelServidor(e: retrofit2.HttpException): Pair<String?, String?> =
        ServerErrorText.mensajeYCodigo(runCatching { e.response()?.errorBody()?.string() }.getOrNull())

    /** El cuerpo de un error sólo se puede leer UNA vez: quien ya lo leyó le pasa el texto. */
    private fun mensajeDelCuerpo(body: String?): String? = try {
        if (body.isNullOrBlank()) null
        else org.json.JSONObject(body).optString("message").takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    private fun parseForbiddenError(e: retrofit2.HttpException): String {
        return try {
            val body = e.response()?.errorBody()?.string() ?: ""
            when {
                body.contains("verify", ignoreCase = true) ->
                    "Por favor verifica tu correo electrónico antes de iniciar sesión."
                body.contains("locked", ignoreCase = true) ->
                    "Cuenta bloqueada temporalmente. Intenta de nuevo más tarde."
                body.contains("NO_VENUE_ACCESS", ignoreCase = true) ->
                    "No tienes acceso a ninguna sucursal."
                // Cualquier otro rechazo (negocio suspendido o cerrado, alta sin terminar…) trae en `message` qué pasa
                // y qué hacer: se muestra tal cual. «Acceso denegado.» a secas no le decía nada al dueño (D7, 26-oct).
                else -> mensajeDelCuerpo(body) ?: "Acceso denegado."
            }
        } catch (_: Exception) {
            "Acceso denegado."
        }
    }
}

internal fun VenueData.toStoredVenue() = StoredVenue(
    id = id,
    name = name,
    slug = slug,
    logo = logo,
    role = role,
    roleDisplayName = roleDisplayName,
    timezone = timezone,
    permissions = permisosPorGuardar,
    organizationId = organizationId,
    venueType = type,
    permisosVigentes = permisosVigentes,
    listaConSecciones = true,
    listaConCajon = true,
)

/**
 * hz:23ae0a89:D3 · Entrada a medias: la persona ya se identificó y falta que elija sucursal. Vive SÓLO en memoria: si la app se cierra
 * antes de elegir, se vuelve a iniciar sesión y se vuelve a preguntar.
 */
class EntradaPendiente internal constructor(
    internal val respuesta: LoginResponse,
    internal val sello: Long,
    val sucursales: List<VenueData>,
) {
    /** La última llave de renovación que mandó el SERVIDOR. */
    var llave: String = respuesta.refreshToken.orEmpty()
        private set

    /** Sucursales que ya viajaron con [llave]: si hay más de una, la siguiente llave puede ser de cualquiera. */
    internal val enviadas = mutableSetOf<String>()

    internal fun recibir(nueva: String) {
        llave = nueva
        enviadas.clear()
    }
}

/** Resultado de cambiar de usuario con PIN. */
/** D15: lo más que espera la CAJERA a que el SERVIDOR conteste su PIN en «Cambiar usuario» (regla offline §2.5: 15 s en total). */
internal const val PLAZO_DEL_PIN_MS = 15_000L

sealed class SwitchUserResult {
    data class Success(val userId: String, val firstName: String?, val role: String?) : SwitchUserResult()
    /** [code]: el `code` del SERVIDOR cuando contesta uno (hz:45c542ef:D1: `HUELLA_PIN_VIEJO`); si no, `null` y todo como hoy. */
    data class Error(val message: String, val code: String? = null) : SwitchUserResult()
}
