package com.avoqado.pos.auth.data

import com.avoqado.pos.auth.data.model.LoginResponse
import com.avoqado.pos.auth.data.model.LoginResult
import com.avoqado.pos.auth.data.model.RefreshRequest
import com.avoqado.pos.auth.data.model.RefreshResponse
import com.avoqado.pos.auth.data.model.SwitchUserRequest
import com.avoqado.pos.auth.data.model.UserData
import com.avoqado.pos.auth.data.model.VenueData
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.StoredVenue
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.RefrescoExclusivo
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.notifications.data.NotificationsRepository
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.PromotionsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import com.avoqado.pos.transactions.data.TransactionRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import okhttp3.MediaType.Companion.toMediaType
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cambiar de usuario con PIN — «es como un logout login pero con pin» (founder, 2026-08-29).
 *
 * Lo que estas pruebas protegen: que el relevo REEMPLACE la sesión guardada. Si el rol o los
 * permisos del anterior sobreviven, la app sigue pintando su menú y sus botones para la persona
 * nueva — que es exactamente el defecto que esta función viene a evitar.
 */
class AuthRepositorySwitchUserTest {
    private val avisos = mockk<NotificationsRepository>(relaxed = true)


    private val apiService = mockk<ApiService>()
    private val secureStorage = mockk<SecureStorage>(relaxed = true) {
        // D4: por defecto nadie entra ni sale mientras viaja el PIN.
        every { instalarSiSigue(any(), any()) } answers { secondArg<() -> Unit>().invoke(); 1L }
        // hz:66afeac5:D6: el disco guarda la entrada (sesión, sucursales y vendedor esperan al disco; un mock relajado diría que no).
        every { saveLogin(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns true
        every { guardarSucursales(any(), any()) } returns true
        every { venderComoQuienEntra(any(), any(), any()) } returns true
    }
    private val repository = AuthRepository(
        apiService = apiService,
        secureStorage = secureStorage,
        productsRepository = mockk<ProductsRepository>(relaxed = true),
        discountsRepository = mockk<DiscountsRepository>(relaxed = true),
        promotionsRepository = mockk<PromotionsRepository>(relaxed = true),
        tpvSettingsRepository = mockk<TpvSettingsRepository>(relaxed = true),
        savedCartsRepository = mockk<SavedCartsRepository>(relaxed = true),
        inventoryRepository = mockk<InventoryRepository>(relaxed = true),
        transactionRepository = mockk<TransactionRepository>(relaxed = true),
        notificationsRepository = avisos,
        refrescoExclusivo = RefrescoExclusivo(),
    )

    private fun respuestaDeGerente() = LoginResponse(
        success = true,
        accessToken = "access-gerente",
        refreshToken = "refresh-gerente",
        user = UserData(
            id = "staff-ana",
            email = "ana@x.com",
            firstName = "Ana",
            lastName = "Ruiz",
            venues = listOf(
                VenueData(
                    id = "venue-1",
                    name = "Amaena",
                    slug = "amaena",
                    role = "MANAGER",
                    permissions = listOf("orders:read", "shifts:close"),
                ),
            ),
        ),
    )

    @Test
    fun `el PIN correcto REEMPLAZA la sesion guardada con el rol y los permisos de quien entra`() = runTest {
        every { secureStorage.venueId } returns "venue-1"
        coEvery { apiService.switchUser("venue-1", SwitchUserRequest("9335")) } returns respuestaDeGerente()

        val r = repository.switchUser("9335")

        assertTrue(r is SwitchUserResult.Success)
        verify(exactly = 1) {
            secureStorage.saveLogin(
                userId = "staff-ana",
                email = "ana@x.com",
                firstName = "Ana",
                lastName = "Ruiz",
                venueId = "venue-1",
                venueName = "Amaena",
                venueSlug = "amaena",
                role = "MANAGER",
                accessToken = "access-gerente",
                refreshToken = "refresh-gerente",
                venueTimezone = any(),
                venuePermissions = listOf("orders:read", "shifts:close"),
            )
        }
    }

    @Test
    fun `D4 H2-c un PIN cuya respuesta llega despues de que entro o salio alguien no se instala`() = runTest {
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.generacion } returns 3L
        every { secureStorage.instalarSiSigue(3L, any()) } returns null // mientras viajaba, la sesión cambió
        coEvery { apiService.switchUser("venue-1", SwitchUserRequest("9335")) } returns respuestaDeGerente()

        val r = repository.switchUser("9335")

        assertEquals(SwitchUserResult.Error(AuthRepository.OTRA_PERSONA_ENTRO), r)
        verify(exactly = 0) { secureStorage.saveLogin(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { secureStorage.venderComoQuienEntra(any(), any(), any()) }
    }

    @Test
    fun `D4 H2-a un login con contrasena que llega despues de que entro otra persona no la reinstala`() = runTest {
        every { secureStorage.generacion } returns 7L
        every { secureStorage.instalarSiSigue(7L, any()) } returns null
        coEvery { apiService.login(any()) } returns respuestaDeGerente()

        val r = repository.loginWithEmail("ana@x.com", "contraseña")

        assertEquals(LoginResult.Error(AuthRepository.OTRA_PERSONA_ENTRO), r)
        verify(exactly = 0) { secureStorage.saveLogin(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `D4 un login con contrasena sin nadie en medio se instala con su lista de venues`() = runTest {
        coEvery { apiService.login(any()) } returns respuestaDeGerente()

        assertTrue(repository.loginWithEmail("ana@x.com", "contraseña") is LoginResult.Success)
        verify(exactly = 1) { secureStorage.saveLogin(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        verify(exactly = 1) { secureStorage.guardarSucursales(any(), any()) }
    }

    @Test
    fun `D4 H2-d y H2-g la huella tardia guarda su llave rotada en la reserva y no instala nada`() = runTest {
        // Codex código r1 #6: la prueba del ViewModel sustituía todo; aquí corre la renovación y el guardado de verdad.
        val venue = StoredVenue(id = "venue-1", name = "Amaena")
        every { secureStorage.biometricUserId } returns "staff-ana"
        every { secureStorage.siSigueLaGeneracion(9L, any()) } returns true
        every { secureStorage.instalarSiSigue(9L, any()) } returns null // mientras viajaba, entró otra persona
        coEvery { apiService.refreshToken(RefreshRequest("huella-1", sucursalDeLaCaja = venue.id)) } returns
            RefreshResponse(accessToken = "access-2", refreshToken = "huella-2")

        assertFalse(repository.entrarConHuella("huella-1", venue, 9L))

        verify(exactly = 1) { secureStorage.guardarRotadaDeLaHuellaSiSigue("huella-1", "huella-2") }
        verify(exactly = 0) { secureStorage.updateTokens(any(), any()) }
        verify(exactly = 0) { secureStorage.restoreBiometricSession(any()) }
    }

    @Test
    fun `D4 la huella sin nadie en medio instala llaves e identidad y guarda la rotada`() = runTest {
        val venue = StoredVenue(id = "venue-1", name = "Amaena")
        every { secureStorage.biometricUserId } returns "staff-ana"
        every { secureStorage.siSigueLaGeneracion(9L, any()) } returns true
        every { secureStorage.restoreBiometricSession(venue) } returns true
        coEvery { apiService.refreshToken(RefreshRequest("huella-1", sucursalDeLaCaja = venue.id)) } returns
            RefreshResponse(accessToken = "access-2", refreshToken = "huella-2")

        assertTrue(repository.entrarConHuella("huella-1", venue, 9L))

        verify(exactly = 1) { secureStorage.guardarRotadaDeLaHuellaSiSigue("huella-1", "huella-2") }
        verify(exactly = 1) { secureStorage.updateTokens(accessToken = "access-2", refreshToken = "huella-2") }
        verify(exactly = 1) { secureStorage.restoreBiometricSession(venue) }
    }

    @Test
    fun `D4 una huella que espero turno mientras entro otra persona no manda su llave`() = runTest {
        // Codex código r4 #1: otro toque de huella terminó primero. Esta llave puede estar consumida: mandarla revocaría
        // la sesión que acaba de entrar. No se manda nada ni se toca la reserva.
        val venue = StoredVenue(id = "venue-1", name = "Amaena")
        every { secureStorage.biometricUserId } returns "staff-ana"
        every { secureStorage.siSigueLaGeneracion(9L, any()) } returns false

        assertFalse(repository.entrarConHuella("huella-1", venue, 9L))

        coVerify(exactly = 0) { apiService.refreshToken(any()) }
        verify(exactly = 0) { secureStorage.guardarRotadaDeLaHuellaSiSigue(any(), any()) }
    }

    @Test
    fun `un PIN incorrecto NO toca la sesion guardada — el anterior sigue trabajando`() = runTest {
        every { secureStorage.venueId } returns "venue-1"
        coEvery { apiService.switchUser("venue-1", SwitchUserRequest("0000")) } throws
            retrofit2.HttpException(retrofit2.Response.error<Any>(401, okhttp3.ResponseBody.create(null, "")))

        val r = repository.switchUser("0000")

        assertTrue(r is SwitchUserResult.Error)
        verify(exactly = 0) { secureStorage.saveLogin(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `hz-4e87da3e-D8 al entrar otra persona con su PIN se vacian los avisos de quien salio`() = runTest {
        every { secureStorage.venueId } returns "venue-1"
        coEvery { apiService.switchUser("venue-1", SwitchUserRequest("9335")) } returns respuestaDeGerente()

        assertTrue(repository.switchUser("9335") is SwitchUserResult.Success)

        verify(exactly = 1) { avisos.clearCache() }
    }

    @Test
    fun `hz-4e87da3e-D5 si sacaron la tablet desde el panel la hoja no dice PIN incorrecto`() = runTest {
        // El caso: CAJERA teclea su PIN en «Cambiar usuario» → el DUEÑO sacó la tablet desde el panel → el SERVIDOR contesta 401
        // `SESSION_CLOSED` → ⚠️ antes la hoja decía «PIN incorrecto» y la cajera lo volvía a teclear.
        every { secureStorage.venueId } returns "venue-1"
        coEvery { apiService.switchUser("venue-1", SwitchUserRequest("1234")) } throws retrofit2.HttpException(
            retrofit2.Response.error<Any>(401, okhttp3.ResponseBody.create(null, """{"message":"Sesión cerrada. Inicia sesión de nuevo.","code":"SESSION_CLOSED"}""")),
        )

        val r = repository.switchUser("1234")

        assertEquals(AuthRepository.SESION_YA_CERRADA, (r as SwitchUserResult.Error).message)
    }

    @Test
    fun `un 401 sin marca sigue siendo PIN incorrecto`() = runTest {
        every { secureStorage.venueId } returns "venue-1"
        coEvery { apiService.switchUser("venue-1", SwitchUserRequest("0000")) } throws retrofit2.HttpException(
            retrofit2.Response.error<Any>(401, okhttp3.ResponseBody.create(null, """{"message":"PIN incorrecto"}""")),
        )

        assertEquals("PIN incorrecto", (repository.switchUser("0000") as SwitchUserResult.Error).message)
    }

    @Test
    fun `hz-4e87da3e-D7 al cerrar sesion se le avisa al SERVIDOR con la llave de renovacion y un fallo no truena`() = runTest {
        coEvery { apiService.cerrarSesionEnElServidor(any()) } returns Unit
        repository.avisarCierreAlServidor("r-de-la-caja")
        io.mockk.coVerify(exactly = 1) {
            apiService.cerrarSesionEnElServidor(com.avoqado.pos.auth.data.model.CerrarSesionRequest("r-de-la-caja"))
        }

        coEvery { apiService.cerrarSesionEnElServidor(any()) } throws java.io.IOException("sin red")
        repository.avisarCierreAlServidor("r-de-la-caja") // sin red: la tablet ya salió, no pasa nada

        repository.avisarCierreAlServidor(null)
        io.mockk.coVerify(exactly = 2) { apiService.cerrarSesionEnElServidor(any()) }
    }

    @Test
    fun `P1 sin red NO se cambia de usuario, y el mensaje lo dice — no se guarda nada a medias`() = runTest {
        every { secureStorage.venueId } returns "venue-1"
        coEvery { apiService.switchUser(any(), any()) } throws java.io.IOException("sin red")

        val r = repository.switchUser("9335")

        assertTrue(r is SwitchUserResult.Error)
        assertTrue((r as SwitchUserResult.Error).message.contains("conexión", ignoreCase = true))
        verify(exactly = 0) { secureStorage.saveLogin(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `sin venue local no se llama al servidor — no hay sobre qué relevar`() = runTest {
        every { secureStorage.venueId } returns ""

        val r = repository.switchUser("9335")

        assertTrue(r is SwitchUserResult.Error)
    }

    /**
     * H3 (A): el SERVIDOR marca `permisosVigentes` cuando la lista del venue es la que él calculó. El login y el cambio de usuario la
     * instalan con esa marca: una lista vigente sin el retiro manda, aunque el rol sea de gerente (y aunque no haya red después).
     */
    @Test
    fun `H3 el login y el PIN instalan la marca de lista vigente que manda el servidor`() = runTest {
        every { secureStorage.venueId } returns "venue-1"
        val vigente = respuestaDeGerente().let { r ->
            r.copy(user = r.user!!.copy(venues = r.user!!.venues.map { it.copy(permissions = listOf("orders:read"), permisosVigentes = true) }))
        }
        coEvery { apiService.login(any()) } returns vigente
        coEvery { apiService.switchUser("venue-1", SwitchUserRequest("9335")) } returns vigente

        repository.loginWithEmail("ana@x.com", "contraseña")
        repository.switchUser("9335")

        verify(exactly = 2) {
            secureStorage.saveLogin(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                venuePermissions = listOf("orders:read"),
                permisosVigentes = true,
            )
        }
        verify { secureStorage.guardarSucursales(match { l -> l.single().permisosVigentes }, conPin = true) }
    }

    @Test
    fun `H3 el campo permisosVigentes viaja en el JSON del login y falta en un servidor viejo`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val nuevo = json.decodeFromString<VenueData>("""{"id":"v","name":"N","permissions":[],"permisosVigentes":true}""")
        val viejo = json.decodeFromString<VenueData>("""{"id":"v","name":"N","permissions":["orders:read"]}""")
        assertTrue(nuevo.permisosVigentes)
        assertFalse(viejo.permisosVigentes)
    }

    @Test
    fun `P1 el rol nuevo queda accesible de inmediato para que la UI se repinte`() = runTest {
        every { secureStorage.venueId } returns "venue-1"
        coEvery { apiService.switchUser(any(), any()) } returns respuestaDeGerente()

        val r = repository.switchUser("9335") as SwitchUserResult.Success

        assertEquals("MANAGER", r.role)
        assertEquals("Ana", r.firstName)
    }

    /**
     * hz:4e87da3e:D15: con el SERVIDOR que acepta y no contesta, la CAJERA esperaba ~40 s (plazo general de 30 s + reintento) antes de
     * «Sin conexión…». Ahora el PIN tiene un tope total de [PLAZO_DEL_PIN_MS]; si vence, la caja se queda con quien estaba (D2: el
     * SERVIDOR deja la sesión nueva pendiente y no saca a nadie).
     */
    @Test
    fun `P1 con el SERVIDOR mudo el PIN se rinde al tope y la caja se queda con quien estaba`() = runTest {
        every { secureStorage.venueId } returns "venue-1"
        coEvery { apiService.switchUser("venue-1", SwitchUserRequest("9335")) } coAnswers { awaitCancellation() }

        val r = repository.switchUser("9335")

        assertEquals(SwitchUserResult.Error(com.avoqado.pos.timeclock.data.NO_TE_CONOCE_SIN_INTERNET), r)
        assertEquals(PLAZO_DEL_PIN_MS, currentTime)
        verify(exactly = 0) { secureStorage.instalarSiSigue(any(), any()) }
    }

    /** El `@Body` real: ApiService de Retrofit con el `Json` compartido de producción sobre un MockWebServer. */
    private fun apiReal(server: okhttp3.mockwebserver.MockWebServer): ApiService =
        retrofit2.Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(
                com.avoqado.pos.core.di.NetworkModule.provideJson()
                    .asConverterFactory("application/json".toMediaType()),
            )
            .build()
            .create(ApiService::class.java)

    @Test
    fun `con paraStaffVenueId lo manda, sin él el cuerpo es el de hoy - switch-user y screen-unlock`() = runTest {
        val server = okhttp3.mockwebserver.MockWebServer().apply { start() }
        try {
            val api = apiReal(server)
            val persona = "csv0000000000000000000001"
            val revision = "crv0000000000000000000001"
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("""{"success":true}"""))
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("""{"success":true}"""))
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("""{"result":"UNLOCKED"}"""))
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("""{"result":"UNLOCKED"}"""))

            api.switchUser("v1", SwitchUserRequest("1234", persona, revision))
            api.switchUser("v1", SwitchUserRequest("1234"))
            api.screenUnlock("v1", com.avoqado.pos.auth.data.model.ScreenUnlockRequest("1234", true, persona, revision))
            api.screenUnlock("v1", com.avoqado.pos.auth.data.model.ScreenUnlockRequest("1234", true))

            fun cuerpo() = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.body.readUtf8()
            assertEquals("""{"pin":"1234","paraStaffVenueId":"$persona","huellaRevision":"$revision"}""", cuerpo())
            assertEquals("""{"pin":"1234"}""", cuerpo())
            assertEquals("""{"pin":"1234","puedeRelevo":true,"paraStaffVenueId":"$persona","huellaRevision":"$revision"}""", cuerpo())
            assertEquals("""{"pin":"1234","puedeRelevo":true}""", cuerpo())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `el repositorio pasa la huella a switch-user y a screen-unlock`() = runTest {
        val huella = com.avoqado.pos.dactilar.HuellaDelPin("csv0000000000000000000001", "crv0000000000000000000001")
        every { secureStorage.venueId } returns "venue-1"
        val enviados = mutableListOf<SwitchUserRequest>()
        coEvery { apiService.switchUser(any(), capture(enviados)) } throws java.io.IOException("sin red")
        coEvery { apiService.screenUnlock(any(), any()) } throws java.io.IOException("sin red")

        repository.switchUser("1234", huella)
        repository.switchUser("1234")
        repository.destaparPantalla("1234", false, huella)

        assertEquals(
            listOf(SwitchUserRequest("1234", huella.paraStaffVenueId, huella.huellaRevision), SwitchUserRequest("1234")),
            enviados,
        )
        coVerify {
            apiService.screenUnlock(
                "venue-1",
                com.avoqado.pos.auth.data.model.ScreenUnlockRequest("1234", false, huella.paraStaffVenueId, huella.huellaRevision),
            )
        }
    }

    private fun http(codigo: Int, cuerpo: String) =
        retrofit2.HttpException(retrofit2.Response.error<Any>(codigo, okhttp3.ResponseBody.create(null, cuerpo)))

    private val rechazoDeLaHuella =
        """{"success":false,"code":"HUELLA_PIN_VIEJO","message":"No pude usar tu huella: escribe tu PIN"}"""

    @Test
    fun `un 422 HUELLA_PIN_VIEJO trae su code y su mensaje - switch-user`() = runTest {
        every { secureStorage.venueId } returns "venue-1"
        coEvery { apiService.switchUser(any(), any()) } throws http(422, rechazoDeLaHuella)

        val r = repository.switchUser("1234", com.avoqado.pos.dactilar.HuellaDelPin("csv0000000000000000000001", "crv0000000000000000000001"))

        assertEquals(com.avoqado.pos.auth.data.SwitchUserResult.Error("No pude usar tu huella: escribe tu PIN", "HUELLA_PIN_VIEJO"), r)
    }

    @Test
    fun `un 422 HUELLA_PIN_VIEJO trae su code y su mensaje - screen-unlock`() = runTest {
        every { secureStorage.venueId } returns "venue-1"
        coEvery { apiService.screenUnlock(any(), any()) } throws http(422, rechazoDeLaHuella)

        val r = repository.destaparPantalla("1234", true, com.avoqado.pos.dactilar.HuellaDelPin("csv0000000000000000000001", "crv0000000000000000000001"))

        assertEquals(com.avoqado.pos.bloqueo.RespuestaDelServidor.Mensaje("No pude usar tu huella: escribe tu PIN", "HUELLA_PIN_VIEJO"), r)
    }

    @Test
    fun `un 401, 403 y 429 dejan el resultado de hoy y sin code - switch-user y screen-unlock`() = runTest {
        every { secureStorage.venueId } returns "venue-1"
        coEvery { apiService.switchUser(any(), any()) } throws http(401, """{"message":"x"}""")
        assertEquals(com.avoqado.pos.auth.data.SwitchUserResult.Error("PIN incorrecto"), repository.switchUser("1234"))
        coEvery { apiService.switchUser(any(), any()) } throws http(403, """{"message":"Sin permiso en este aparato"}""")
        assertEquals(com.avoqado.pos.auth.data.SwitchUserResult.Error("Sin permiso en este aparato"), repository.switchUser("1234"))
        coEvery { apiService.switchUser(any(), any()) } throws http(429, "{}")
        assertEquals(
            com.avoqado.pos.auth.data.SwitchUserResult.Error("Demasiados intentos. Espera unos minutos o inicia sesión con tu contraseña."),
            repository.switchUser("1234"),
        )
        // Un 422 sin code sigue diciendo lo de siempre.
        coEvery { apiService.switchUser(any(), any()) } throws http(422, """{"message":"otra cosa"}""")
        assertEquals(com.avoqado.pos.auth.data.SwitchUserResult.Error("Error del servidor (422)"), repository.switchUser("1234"))

        coEvery { apiService.screenUnlock(any(), any()) } throws http(422, """{"code":"PIN_INCORRECTO","message":"PIN incorrecto"}""")
        assertEquals(com.avoqado.pos.bloqueo.RespuestaDelServidor.Incorrecto, repository.destaparPantalla("1234", true))
        coEvery { apiService.screenUnlock(any(), any()) } throws http(429, """{"message":"Calma"}""")
        assertEquals(com.avoqado.pos.bloqueo.RespuestaDelServidor.Mensaje("Calma"), repository.destaparPantalla("1234", true))
        coEvery { apiService.screenUnlock(any(), any()) } throws http(403, """{"message":"No"}""")
        assertEquals(com.avoqado.pos.bloqueo.RespuestaDelServidor.Mensaje("No"), repository.destaparPantalla("1234", true))
    }
}
