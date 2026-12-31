package com.avoqado.pos.auth.data

import com.avoqado.pos.auth.data.model.LoginResult
import com.avoqado.pos.bloqueo.RespuestaDelServidor
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.RefrescoExclusivo
import com.avoqado.pos.core.di.NetworkModule
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.dactilar.AlmacenEnMemoria
import com.avoqado.pos.dactilar.DedoAPin
import com.avoqado.pos.dactilar.HuellaDelPin
import com.avoqado.pos.timeclock.data.ESPERA_30_SEGUNDOS
import com.avoqado.pos.timeclock.data.MemoriaDelChecador
import com.avoqado.pos.timeclock.data.NO_TE_CONOCE_SIN_INTERNET
import com.avoqado.pos.timeclock.data.PersonaRecordada
import com.avoqado.pos.timeclock.data.Reconocido
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit

/**
 * hz:45c542ef:D4 · «Cambiar usuario» y destapar la pantalla cuando el SERVIDOR no contesta: entra quien ya entró en esta caja con su PIN, con lo
 * que podía hacer la última vez. El repositorio, la memoria, el almacén y la red son los de verdad.
 */
class EntrarSinInternetTest : CajaConVariasSesiones() {
    private var reloj = 1_000_000_000_000L
    private val almacenCifrado = AlmacenEnMemoria()
    private val memoria = MemoriaDelChecador(almacenCifrado).apply { ahora = { reloj } }
    private lateinit var repo: AuthRepository

    @Before fun armar() {
        val api = Retrofit.Builder().baseUrl(server.url("/api/v1/")).client(cliente)
            .addConverterFactory(NetworkModule.provideJson().asConverterFactory("application/json".toMediaType())).build().create(ApiService::class.java)
        repo = AuthRepository(
            api, almacen, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), RefrescoExclusivo(), memoria = memoria,
        ).apply { alcanceDeLaRed = CoroutineScope(Dispatchers.Unconfined) }
    }

    /** Beto y Ana entraron hoy con su PIN y con internet; se queda Ana en la pantalla y se cae la red. */
    private suspend fun yaEntraronBetoYAna() {
        assertEquals(SwitchUserResult.Success("staff-beto", "beto", "CASHIER"), repo.switchUser("2468"))
        assertEquals(SwitchUserResult.Success("staff-ana", "ana", "CASHIER"), repo.switchUser("1234"))
        hayRed = false
    }

    private fun error(r: SwitchUserResult) = (r as SwitchUserResult.Error).message

    /** De quién cerró sesiones la caja en el SERVIDOR: el aviso viaja aparte, así que se le espera. */
    private fun cierres(): List<String> {
        repeat(100) { if (servidor.cierres.isEmpty()) Thread.sleep(50) }
        return servidor.cierres.toList()
    }

    // MARK: - Cambiar usuario

    @Test fun `entra quien ya entro aqui, con sus permisos, y al volver la red su sesion se abre sola`() = runBlocking {
        yaEntraronBetoYAna()
        val ana = almacen.generacion
        assertEquals(SwitchUserResult.Success("staff-beto", "beto", "CASHIER"), repo.switchUser("2468"))

        assertEquals("staff-beto", almacen.userId)
        assertEquals("La venta sale a su nombre", "staff-beto", almacen.selectedStaffIdForCurrentVenue)
        assertEquals(listOf("orders:create"), almacen.venuePermissions)
        assertTrue("El candado ya lo reconoce", almacen.verificadorDePin!!.coincide("2468"))
        assertEquals(listOf("staff-ana"), almacen.sesionesGuardadas.map { it.staffId })

        hayRed = true
        assertEquals(200, pedir("/beto-cobro"))
        assertEquals(200, pedir("/ana-cobro", ana))
        assertEquals(listOf("beto"), servidor.aperturas.toList())
    }

    @Test fun `quien nunca ha entrado aqui no puede, y se lo dice`() = runBlocking {
        yaEntraronBetoYAna()
        assertEquals(NO_TE_CONOCE_SIN_INTERNET, error(repo.switchUser("1357")))
        assertEquals("staff-ana", almacen.userId)
    }

    @Test fun `un SERVIDOR que truena cuenta como sin internet`() = runBlocking {
        yaEntraronBetoYAna()
        hayRed = true
        servidor.caido = true
        assertTrue(repo.switchUser("2468") is SwitchUserResult.Success)
        assertEquals("staff-beto", almacen.userId)
    }

    @Test fun `P1 si el SERVIDOR dice que no, la caja no lo deja entrar por su cuenta, ni despues sin internet`() = runBlocking {
        yaEntraronBetoYAna()
        hayRed = true
        servidor.pines -= "2468"   // le cambiaron el PIN
        assertEquals("PIN incorrecto", error(repo.switchUser("2468")))
        hayRed = false
        assertEquals(NO_TE_CONOCE_SIN_INTERNET, error(repo.switchUser("2468")))
        assertEquals("staff-ana", almacen.userId)
    }

    /** El gerente le cambió el PIN un momento y se lo regresó. El reloj checador preguntó después que «Cambiar usuario», y le contestaron antes. */
    @Test fun `el rechazo que llega tarde no borra a quien se identifico despues con ese PIN (Codex r7 #2)`() = runBlocking {
        val beto = PersonaRecordada("staff-beto", "beto", firma = "f", vistoEn = reloj)
        for ((ruta, pregunta) in listOf<Pair<String, suspend () -> Any>>(
            abrirOtra to { repo.switchUser("2468") }, abrirOtra.replace("switch-user", "screen-unlock") to { repo.destaparPantalla("2468", puedeRelevo = true) },
        )) {
            servidor.pines -= "2468"
            val llegando = retener(ruta)
            val cambio = async(Dispatchers.IO) { pregunta() }
            esperar(llegando)
            memoria.recordar("v1", "2468", beto, memoria.epoca())
            soltar(ruta)
            assertTrue("$ruta: ${cambio.await()}", cambio.await().let { it is SwitchUserResult.Error || it is RespuestaDelServidor.Incorrecto })
            assertEquals(ruta, Reconocido.Es(beto), memoria.buscar("v1", "2468"))
        }
    }

    @Test fun `P1 cerrar la hoja a media espera no mete a nadie`() = runBlocking {
        yaEntraronBetoYAna()
        hayRed = true
        val llegando = retener(abrirOtra)
        val cambio = async(Dispatchers.IO) { repo.switchUser("2468") }
        esperar(llegando)
        cambio.cancel()
        cambio.join()
        assertEquals("staff-ana", almacen.userId)
        assertTrue(almacen.sesionesGuardadas.isEmpty())
    }

    @Test fun `P1 si el aparato no puede guardar a quien entra, sigue quien estaba`() = runBlocking {
        yaEntraronBetoYAna()
        fallaElDisco = true
        assertEquals(AuthRepository.NO_SE_PUDO_CAMBIAR, error(repo.switchUser("2468")))
        assertEquals("staff-ana", almacen.userId)
        assertEquals("staff-ana", almacen.selectedStaffIdForCurrentVenue)
    }

    /** hz:15ec4b14:D12 (Codex r3 #5): Ana entró con su correo; que Beto no haya podido entrar con PIN no la vuelve a ella «con PIN». */
    @Test fun `si el aparato no puede guardar a quien entra, quien estaba con su correo sigue con su correo`() = runBlocking {
        assertTrue(repo.loginWithEmail("ana@x.com", "secreta") is LoginResult.Success)
        assertFalse(almacen.entroConPin)
        fallaElDisco = true
        assertEquals(AuthRepository.NO_SE_PUDO_CAMBIAR, error(repo.switchUser("2468", conservar = true)))
        assertFalse(almacen.entroConPin)
    }

    /** Si la app muere en cuanto entró, al reabrir sin internet la caja ya la conoce: se recuerda antes de instalarla, no por detrás. */
    @Test fun `P1 la caja ya conoce a quien entra por primera vez cuando aparece en la pantalla`() = runBlocking {
        repo.alcanceDeLaRed = CoroutineScope(Job().apply { cancel() })   // lo que corre por detrás ya no alcanza a correr
        fallaElDisco = true
        assertEquals(AuthRepository.NO_SE_PUDO_CAMBIAR, error(repo.switchUser("2468", conservar = true)))
        assertEquals("Antes de instalarla", listOf("staff-beto"), memoria.accesos("v1").map { it.quien.id })
        fallaElDisco = false
        almacenCifrado.tropiezos = 1   // el almacén cifrado falla una vez
        assertEquals(RespuestaDelServidor.Entro("carla"), repo.destaparPantalla("1357", puedeRelevo = true, conservar = true))
        assertEquals(setOf("staff-beto", "staff-carla"), memoria.accesos("v1").map { it.quien.id }.toSet())
    }

    /** Ana dejó algo por subir, Beto cerró la sesión de la caja y Ana regresa con su correo: su sesión de antes ya no la usa nadie. */
    @Test fun `con correo vuelve quien tenia una sesion guardada - la de antes se cierra tambien en el SERVIDOR`() = runBlocking {
        assertTrue(repo.switchUser("2468", conservar = true) is SwitchUserResult.Success)
        almacen.clearSession()
        assertEquals(listOf("staff-ana"), almacen.sesionesGuardadas.map { it.staffId })
        assertTrue(repo.loginWithEmail("ana@x.com", "secreta") is LoginResult.Success)
        assertTrue(almacen.sesionesGuardadas.isEmpty())
        assertEquals(listOf("ana"), cierres())
        assertEquals("La nueva sigue viva", 200, pedir("/ana-cobro"))
    }

    @Test fun `con su propio PIN no cambia nada`() = runBlocking {
        yaEntraronBetoYAna()
        val antes = almacen.generacion
        assertEquals(SwitchUserResult.Success("staff-ana", "ana", "CASHIER"), repo.switchUser("1234"))
        assertEquals(antes, almacen.generacion)
        assertTrue(almacen.sesionesGuardadas.isEmpty())
    }

    @Test fun `P1 tras tres PIN que nadie conoce no se revisa ninguno en 30 segundos`() = runBlocking {
        yaEntraronBetoYAna()
        for (pin in listOf("0001", "0002", "0003")) assertEquals(NO_TE_CONOCE_SIN_INTERNET, error(repo.switchUser(pin)))
        assertEquals("Ni el bueno", ESPERA_30_SEGUNDOS, error(repo.switchUser("2468")))
        assertTrue("En el candado es la misma cuenta", repo.destaparPantalla("2468", puedeRelevo = true) is RespuestaDelServidor.Espera)
        reloj += 31_000
        assertTrue(repo.switchUser("2468") is SwitchUserResult.Success)
    }

    @Test fun `con el dedo entra solo la persona del dedo, y si la cajita todavia tiene su PIN`() = runBlocking {
        yaEntraronBetoYAna()
        assertEquals(DedoAPin.TEXTO_PIN_VIEJO, error(repo.switchUser("2468", HuellaDelPin("sv-carla", "rev-1")) { true }))
        assertEquals(DedoAPin.TEXTO_PIN_VIEJO, error(repo.switchUser("2468", HuellaDelPin("sv-beto", "rev-1")) { false }))
        assertEquals("staff-ana", almacen.userId)
        assertTrue(repo.switchUser("2468", HuellaDelPin("sv-beto", "rev-1")) { true } is SwitchUserResult.Success)
    }

    // MARK: - Con internet y algo por subir

    @Test fun `P1 quien sale con algo por subir conserva su sesion, y sin nada no`() = runBlocking {
        val ana = almacen.generacion
        assertTrue(repo.switchUser("2468", conservar = true) is SwitchUserResult.Success)
        assertEquals("staff-beto", almacen.userId)
        assertNotEquals(ana, almacen.generacion)
        assertEquals("Lo de Ana sale con lo de Ana", 200, pedir("/ana-cobro", almacen.selloDe("staff-ana", almacen.generacion)))
        assertEquals(200, pedir("/beto-cobro"))

        assertTrue(repo.switchUser("1357") is SwitchUserResult.Success)
        assertEquals("Beto no dejó nada: su sesión se cerró, como siempre", listOf("staff-ana"), almacen.sesionesGuardadas.map { it.staffId })
    }

    @Test fun `P1 si Ana vuelve a entrar, la sesion que tenia guardada se cierra tambien en el SERVIDOR`() = runBlocking {
        assertTrue(repo.switchUser("2468", conservar = true) is SwitchUserResult.Success)
        assertTrue(repo.switchUser("1234", conservar = true) is SwitchUserResult.Success)
        assertEquals("staff-ana", almacen.userId)
        assertEquals(listOf("ana"), cierres())
        assertEquals(listOf("staff-beto"), almacen.sesionesGuardadas.map { it.staffId })
        assertEquals(200, pedir("/ana-cobro"))
    }

    @Test fun `P1 regresaron el SERVIDOR al de antes - nadie entra encima de lo que Ana tiene por subir, y su sesion sigue viva`() = runBlocking {
        yaEntraronBetoYAna()
        hayRed = true
        servidor.deAntes = true
        assertEquals(AuthRepository.HAY_SIN_ENVIAR, error(repo.switchUser("2468", conservar = true)))
        assertEquals(RespuestaDelServidor.Mensaje(AuthRepository.HAY_SIN_ENVIAR), repo.destaparPantalla("2468", puedeRelevo = true, conservar = true))
        assertEquals("staff-ana", almacen.userId)
        assertEquals("Lo de Ana todavía puede subir", 200, pedir("/ana-cobro"))
        assertTrue("Sin nada por subir, entra como siempre", repo.switchUser("2468") is SwitchUserResult.Success)
        assertEquals(200, pedir("/beto-cobro"))
    }

    // MARK: - El candado de la pantalla

    @Test fun `sin internet destapa quien esta y entra quien la caja conoce`() = runBlocking {
        yaEntraronBetoYAna()
        assertTrue(repo.destaparPantalla("1234", puedeRelevo = true) is RespuestaDelServidor.Abierto)
        assertEquals(RespuestaDelServidor.SinRespuesta, repo.destaparPantalla("2468", puedeRelevo = false))
        assertEquals("staff-ana", almacen.userId)
        assertEquals(RespuestaDelServidor.Entro("beto"), repo.destaparPantalla("2468", puedeRelevo = true))
        assertEquals("staff-beto", almacen.userId)
    }

    @Test fun `destapar con internet tambien ensena a la caja quien es`() = runBlocking {
        assertTrue(repo.destaparPantalla("1234", puedeRelevo = true) is RespuestaDelServidor.Abierto)
        assertEquals(listOf("staff-ana"), memoria.accesos("v1").map { it.quien.id })
        assertEquals("credencial-ana", memoria.accesos("v1").single().credencial)
    }

    // MARK: - Quién sigue pudiendo

    @Test fun `a quien dieron de baja se le olvida, y sin respuesta no se olvida a nadie`() = runBlocking {
        yaEntraronBetoYAna()
        repo.confirmarAccesos()
        assertEquals(setOf("staff-ana", "staff-beto"), memoria.accesos("v1").map { it.quien.id }.toSet())

        hayRed = true
        servidor.respuesta = { _, _, _ -> MockResponse().setBody("""{"success":true}""") }   // un portal del WiFi, no el SERVIDOR
        repo.confirmarAccesos()
        assertEquals(2, memoria.accesos("v1").size)

        val ana = NetworkModule.provideJson().encodeToString(com.avoqado.pos.auth.data.model.UserData.serializer(), persona("ana").copy(firstName = "Ana María"))
        servidor.respuesta = { _, _, _ -> MockResponse().setBody("""{"personas":[{"pinVersion":"sv-ana:1","user":$ana}]}""") }
        repo.confirmarAccesos()
        assertEquals(listOf("Ana María"), memoria.accesos("v1").map { it.quien.firstName })
        hayRed = false
        assertEquals(NO_TE_CONOCE_SIN_INTERNET, error(repo.switchUser("2468")))
    }

    // MARK: - Soltar lo guardado

    @Test fun `la sesion guardada se cierra cuando ya no le falta nada por subir, y nunca sin internet`() = runBlocking {
        assertTrue(repo.switchUser("2468", conservar = true) is SwitchUserResult.Success)
        var enLinea = false
        var falta = true
        var faltaUnaCuenta = false
        var faltaUnaCancelacion = false
        val sesiones = SesionesDeLaCaja(
            almacen, repo,
            cobros = mockk { coEvery { faltaSubirDe(any()) } returns false },
            mesas = mockk { coEvery { faltaSubirDe("v1", "staff-ana") } answers { falta } },
            cajon = mockk { every { faltaSubirDe("v1", any()) } returns false },
            merma = mockk { coEvery { faltaSubirDe(any()) } returns false },
            paquetes = mockk { every { faltaSubirDe(any()) } returns false },
            pagarDespues = mockk { every { faltaSubirDe("staff-ana") } answers { faltaUnaCuenta } },
            cancelaciones = mockk { every { faltaSubirDe("staff-ana") } answers { faltaUnaCancelacion } },
            conexion = mockk<ConnectivityMonitor> { every { isOnline() } answers { enLinea } },
        )
        enLinea = true
        sesiones.soltarLasQueYaSubieron()
        assertEquals("Todavía le falta una ronda", listOf("staff-ana"), almacen.sesionesGuardadas.map { it.staffId })

        falta = false
        faltaUnaCuenta = true
        sesiones.soltarLasQueYaSubieron()
        assertEquals("Y una cuenta de «Pagar después» (hz:5e806e4b:D10)", 1, almacen.sesionesGuardadas.size)

        faltaUnaCuenta = false
        faltaUnaCancelacion = true
        sesiones.soltarLasQueYaSubieron()
        assertEquals("Y una cancelación de cobro (hz:7f6c365e:D1)", 1, almacen.sesionesGuardadas.size)

        faltaUnaCancelacion = false
        enLinea = false
        sesiones.soltarLasQueYaSubieron()
        assertEquals(1, almacen.sesionesGuardadas.size)

        enLinea = true
        sesiones.soltarLasQueYaSubieron()
        assertTrue(almacen.sesionesGuardadas.isEmpty())
        assertEquals(listOf("ana"), cierres())
        assertEquals("La de la pantalla sigue", 200, pedir("/beto-cobro"))
    }
}
