package com.avoqado.pos.cashdrawer.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.cashdrawer.FakeCashDrawerDao
import com.avoqado.pos.cashdrawer.conectividadDePrueba
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.EstadoDeLaApertura
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.esperarSuTrabajo
import com.avoqado.pos.cashdrawer.eventoJson
import com.avoqado.pos.cashdrawer.haceMinutos
import com.avoqado.pos.cashdrawer.llamadaFalsa
import com.avoqado.pos.cashdrawer.sesionJson
import com.avoqado.pos.cashdrawer.sesionLocal
import com.avoqado.pos.cashdrawer.sinCobrosEnCola
import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test

/**
 * hz:bac4f430:D9 — la pantalla «Caja» con WiFi malo o el SERVIDOR colgado (medido el 9-dic: 4 s y 30 s diciendo «No hay turno de
 * caja abierto» con la caja ya guardada en el aparato).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CajaAbreSinEsperarAlServidorTest {
    @get:Rule val main = MainDispatcherRule(UnconfinedTestDispatcher())

    private val contesta = CountDownLatch(1)
    private val pantallas = mutableListOf<CashDrawerViewModel>()

    @After
    fun soltar() {
        contesta.countDown()
        pantallas.forEach { it.esperarSuTrabajo() }
    }

    private fun almacen() = mockk<SecureStorage>(relaxed = true).also { st ->
        var cola: String? = null
        every { st.venueId } returns "venue-1"
        every { st.userId } returns "staff-1"
        every { st.userFirstName } returns "Ana"
        every { st.userLastName } returns "Ruiz"
        every { st.pendingDrawerOpsJson(any()) } answers { cola }
        every { st.setPendingDrawerOpsJson(any(), any()) } answers { cola = secondArg() }
    }

    /** Sólo [ruta] se programa; lo demás es «sin red». */
    private fun cliente(ruta: String = "/open", open: () -> Pair<Int, String>): OkHttpClient = mockk {
        every { newCall(any()) } answers {
            val request = firstArg<Request>()
            val call = llamadaFalsa()
            every { call.execute() } answers {
                if (!request.url.encodedPath.endsWith(ruta)) throw UnknownHostException("sin red")
                val (code, body) = open()
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("x")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }
            call
        }
    }

    private fun repositorio(
        ruta: String = "/open", dao: FakeCashDrawerDao = FakeCashDrawerDao(), almacen: SecureStorage = almacen(), open: () -> Pair<Int, String>,
    ) = CashDrawerRepository(
        dao = dao,
        secureStorage = almacen,
        client = cliente(ruta, open),
        pendingCashSales = sinCobrosEnCola(),
        conectividad = conectividadDePrueba(),
    )

    private fun pantalla(repo: CashDrawerRepository) = CashDrawerViewModel(
        repository = repo,
        printerService = mockk(relaxed = true),
        roleManager = mockk(relaxed = true),
        tpvSettingsRepository = mockk(relaxed = true),
        conectividad = mockk(relaxed = true),
        permissionOverrideRepository = mockk(relaxed = true),
        comprobantes = mockk(relaxed = true),
        secureStorage = mockk(relaxed = true),
    ).also { pantallas += it }

    private fun esperar(que: String, cond: () -> Boolean) {
        val limite = System.currentTimeMillis() + 4_000
        while (System.currentTimeMillis() < limite) {
            if (cond()) return
            Thread.sleep(10)
        }
        fail(que)
    }

    @Test
    fun `con el servidor sin contestar la caja se pinta ya y sin decir que no hay conexion`() {
        val repo = repositorio {
            if (!contesta.await(8, TimeUnit.SECONDS)) throw IOException("colgado")
            201 to sesionJson("srv-1", cajaCreada = true, startingAmount = 500.00)
        }
        val vm = pantalla(repo)

        vm.openSession(50_000)

        esperar("la caja no se pintó mientras el servidor no contestaba") { vm.currentSession.value != null }
        assertEquals(50_000, vm.expectedAmountCents.value)
        assertEquals(EstadoDeLaApertura.CONFIRMADA, vm.estadoDeLaApertura.value)

        contesta.countDown()
        esperar("al contestar, la pantalla no quedó en la caja del servidor") { vm.currentSession.value?.id == "srv-1" }
    }

    /** Codex D9 r1 #1: la hora de apertura de la nueva queda después de lo que se manda de la anterior. */
    @Test
    fun `con algo pendiente de antes se manda primero y con la cola vacia no se toca la red`() = runBlocking {
        var hayRed = false
        var llegaron = 0
        val repo = repositorio {
            if (!hayRed) throw UnknownHostException("sin red")
            llegaron++
            201 to sesionJson("srv-$llegaron", cajaCreada = true, startingAmount = 500.00)
        }
        var alPintar = -1
        repo.openSession(50_000) { alPintar = llegaron }
        assertEquals("con la cola vacía no se espera a nadie", 0, alPintar)

        hayRed = true
        repo.openSession(50_000) { alPintar = llegaron }
        assertEquals("lo pendiente tenía que salir antes de guardar la nueva", 1, alPintar)
    }

    @Test
    fun `cuando la cola confirma despues el aviso de sin conexion se quita sin salir de Caja`() {
        var hayRed = false
        val repo = repositorio {
            if (!hayRed) throw UnknownHostException("sin red")
            201 to sesionJson("srv-1", cajaCreada = true, startingAmount = 500.00)
        }
        val vm = pantalla(repo)
        vm.openSession(50_000)
        esperar("sin red no salió el aviso") { vm.estadoDeLaApertura.value == EstadoDeLaApertura.PENDIENTE }

        hayRed = true
        runBlocking { repo.reproducirPendientes() } // el sincronizador, con la pantalla abierta
        vm.alCambiarLasMarcas() // lo que hace la pantalla cuando cambia el cajón

        esperar("el aviso se quedó puesto") { vm.estadoDeLaApertura.value == EstadoDeLaApertura.CONFIRMADA }
        esperar("la pantalla no quedó en la caja del servidor") { vm.currentSession.value?.id == "srv-1" }
    }

    /** Codex D9 r3 #2: el aviso de «ya estaba abierta» se guarda justo después de la caja; una relectura en medio lo perdía. */
    @Test
    fun `P1 el aviso de caja ligada que llega despues de la relectura si se ensena`() {
        val repo = mockk<CashDrawerRepository>(relaxed = true)
        var avisos = emptyList<CashDrawerRepository.CajaAdoptada>()
        every { repo.cajasAdoptadas() } answers { avisos }
        val vm = pantalla(repo)

        avisos = listOf(CashDrawerRepository.CajaAdoptada("srv-1", "Beto", 1L, 10_000, 5_000))
        vm.alCambiarLasMarcas()

        assertEquals(avisos, vm.cajasAdoptadas.value)
    }

    // MARK: - hz:b258abec:D3: la entrada de efectivo (visto en WINDOWS el 15-dic: 37 s sin aparecer con la respuesta perdida)

    private fun conCajaAbierta() = FakeCashDrawerDao().apply {
        runBlocking { insertSession(sesionLocal("srv-1", openedAt = haceMinutos(60), startingAmountCents = 50_000)) }
    }

    @Test
    fun `P1 con el servidor sin contestar la entrada de efectivo ya sale en Caja`() {
        val dao = conCajaAbierta()
        val vm = pantalla(repositorio("/pay-in", dao) {
            if (!contesta.await(8, TimeUnit.SECONDS)) throw IOException("colgado")
            201 to """{"success":true,"data":${eventoJson("srv-in", "PAY_IN", "42.00", localId = dao.events.values.single().id)}}"""
        })
        vm.esperarSuTrabajo() // la carga con que abre Caja también relee: sin esto la pintaba de rebote

        vm.addPayIn(4_200, "Cambio")

        esperar("la entrada no salió mientras el servidor no contestaba") { vm.expectedAmountCents.value == 54_200 }
        assertEquals(listOf(4_200), vm.events.value.map { it.amountCents })
        assertEquals("el servidor todavía no contesta", 1L, contesta.count)

        contesta.countDown()
        esperar("al contestar no quedó la del servidor") { vm.events.value.singleOrNull()?.id == "srv-in" }
        assertEquals("se contó dos veces", 54_200, vm.expectedAmountCents.value)
        assertEquals(null, vm.errorMessage.value)
    }

    /** Codex r8 #3: se reabre la app con algo por subir y el servidor colgado: la caja abierta se ve ya, no «No hay caja abierta». */
    @Test
    fun `P1 al entrar a Caja con algo por subir y el servidor colgado se ve la caja abierta`() {
        val dao = conCajaAbierta()
        val disco = almacen()
        runBlocking { repositorio("/pay-in", dao, disco) { throw UnknownHostException("sin red") }.addPayIn(4_200, "Cambio") }
        // Codex r9 #4: y la app murió antes de guardar su fila: sale ya repuesta, o la cajera la registraría otra vez.
        dao.events.clear()
        disco.setPendingDrawerOpsJson("venue-1", disco.pendingDrawerOpsJson("venue-1")!!.replace("\"localId\"", "\"sinFila\":true,\"localId\""))

        val vm = pantalla(repositorio("/pay-in", dao, disco) { contesta.await(8, TimeUnit.SECONDS); throw IOException("colgado") })

        esperar("no enseñó la caja mientras el servidor no contestaba") { vm.expectedAmountCents.value == 54_200 }
        assertEquals(1L, contesta.count)
    }

    @Test
    fun `P1 una entrada que el aparato no guardo lo dice y no queda contada`() {
        val sinDisco = almacen().also { every { it.setPendingDrawerOpsJson(any(), any()) } throws IllegalStateException("disco lleno") }
        val dao = conCajaAbierta()
        var llegaron = 0
        val vm = pantalla(repositorio("/pay-in", dao, sinDisco) { llegaron++; throw UnknownHostException("sin red") })

        vm.addPayIn(4_200, "Cambio")

        esperar("no avisó") { vm.errorMessage.value != null }
        assertEquals("No se pudo guardar la entrada en el aparato. Intenta de nuevo.", vm.errorMessage.value)
        assertEquals("quedó una entrada que nunca va a subir", emptyList<Any>(), dao.events.values.toList())
        assertEquals("se mandó una entrada que se le dijo que no quedó", 0, llegaron)
    }

    @Test
    fun `P1 una entrada sin caja abierta no se pierde en silencio`() {
        val vm = pantalla(repositorio("/pay-in") { throw UnknownHostException("sin red") })
        vm.addPayIn(4_200, "Cambio")
        esperar("no avisó") { vm.errorMessage.value != null }
        assertEquals("No se registró la entrada: no hay una caja abierta.", vm.errorMessage.value)
    }
    /**
     * hz:133bb4b6:D3 (visto en la SAMSUNG, 15-dic): la entrada hecha sin red vuelve con 403 mientras Caja está abierta. La tarjeta
     * «Un movimiento no se registró» sólo salía al salir y volver a entrar; la cajera podía cerrar sin anotar ese movimiento.
     */
    @Test
    fun `P1 la entrada que el servidor rechaza con Caja abierta sale en la tarjeta sin volver a entrar`() {
        val dao = conCajaAbierta()
        var hayRed = false
        val repo = repositorio("/pay-in", dao) {
            if (!hayRed) throw UnknownHostException("sin red")
            403 to """{"success":false,"message":"No tienes permiso para registrar entradas."}"""
        }
        val vm = pantalla(repo)
        vm.esperarSuTrabajo()
        vm.addPayIn(1_000, "Cambio")
        vm.esperarSuTrabajo() // la entrada y su relectura terminaron: nada más relee la caja por su cuenta
        assertEquals(51_000, vm.expectedAmountCents.value)
        assertEquals(emptyList<Any>(), vm.rechazadas.value)

        hayRed = true
        runBlocking { repo.reproducirPendientes() } // el sincronizador, con la pantalla abierta
        assertEquals("el aparato no la marcó rechazada", listOf("PAY_IN"), repo.operacionesRechazadas().map { it.kind })
        vm.alCambiarLasMarcas() // lo que hace la pantalla cuando cambia el cajón
        vm.esperarSuTrabajo()

        assertEquals("la tarjeta del rechazo no salió con Caja abierta", listOf("PAY_IN"), vm.rechazadas.value.map { it.kind })
        // hz:da5edf63:D1: y lo rechazado deja de contar en esa misma pantalla, antes y después de «Ya lo vi».
        assertEquals("el esperado sigue sumando lo rechazado", 50_000, vm.expectedAmountCents.value)
        assertEquals("«Entradas» sigue sumando lo rechazado", 0, vm.payInsTotal())
        vm.descartarRechazada(vm.rechazadas.value.single())
        vm.esperarSuTrabajo()
        assertEquals(50_000, vm.expectedAmountCents.value)
        assertEquals(listOf("PAY_IN_NO_REGISTRADA"), vm.events.value.map { it.type })
    }

    /** Codex r1 #5: una relectura que empezó antes de apartar el renglón y termina después no puede volver a pintarlo como bueno. */
    @Test
    fun `P1 una lectura vieja de la caja no tapa a la que ya vio el rechazo`() {
        val soltarLaVieja = CompletableDeferred<Unit>()
        var lecturaLenta = false
        val dao = object : FakeCashDrawerDao() {
            override suspend fun getSessionEvents(sessionId: String): List<CashDrawerEventEntity> {
                val leido = super.getSessionEvents(sessionId)
                if (lecturaLenta) { lecturaLenta = false; soltarLaVieja.await() }
                return leido
            }
        }.apply { runBlocking { insertSession(sesionLocal("srv-1", openedAt = haceMinutos(60), startingAmountCents = 50_000)) } }
        var hayRed = false
        val repo = repositorio("/pay-in", dao) {
            if (!hayRed) throw UnknownHostException("sin red")
            403 to """{"success":false,"message":"No tienes permiso para registrar entradas."}"""
        }
        val vm = pantalla(repo)
        vm.esperarSuTrabajo()
        vm.addPayIn(1_000, "Cambio")
        vm.esperarSuTrabajo()
        hayRed = true
        runBlocking { repo.reproducirPendientes() }
        val apartada = dao.events.values.single { it.type == "PAY_IN_NO_REGISTRADA" }

        runBlocking { dao.insertEvent(apartada.copy(type = "PAY_IN")) } // la foto de antes de apartarla
        lecturaLenta = true
        vm.alCambiarLasMarcas()
        runBlocking { dao.insertEvent(apartada) }
        vm.alCambiarLasMarcas()
        soltarLaVieja.complete(Unit)
        vm.esperarSuTrabajo()

        assertEquals(listOf("PAY_IN_NO_REGISTRADA"), vm.events.value.map { it.type })
        assertEquals(50_000, vm.expectedAmountCents.value)
    }

    /** Codex r1 #1 (visto en la D3): el SERVIDOR sí la tenía. Al traerla, la tarjeta se va y la entrada vuelve a contar, sin salir de Caja. */
    @Test
    fun `P1 si el servidor si tenia la entrada, la pantalla vuelve a contarla y quita el aviso`() {
        val dao = conCajaAbierta()
        val almacen = almacen()
        var hayRed = false
        val repo = repositorio("/pay-in", dao, almacen) {
            if (!hayRed) throw UnknownHostException("sin red")
            403 to """{"success":false,"message":"No tienes permiso para registrar entradas."}"""
        }
        val vm = pantalla(repo)
        vm.esperarSuTrabajo()
        vm.addPayIn(1_000, "Cambio")
        vm.esperarSuTrabajo()
        hayRed = true
        runBlocking { repo.reproducirPendientes() }
        vm.alCambiarLasMarcas()
        vm.esperarSuTrabajo()
        assertEquals(50_000, vm.expectedAmountCents.value)

        val mia = dao.events.values.single { it.type == "PAY_IN_NO_REGISTRADA" }
        val caja = sesionJson(mia.sessionId, eventoJson("srv-in", "PAY_IN", "10.00", localId = mia.id), startingAmount = 500.00)
        runBlocking { repositorio("/cash-drawer/current", dao, almacen) { 200 to caja }.syncFromApi() }
        vm.alCambiarLasMarcas()
        vm.esperarSuTrabajo()

        assertEquals("la tarjeta sigue diciendo que no cuenta", emptyList<Any>(), vm.rechazadas.value)
        assertEquals("la pantalla se quedó sin contarla", 51_000, vm.expectedAmountCents.value)
    }
}
