package com.avoqado.pos.auth.data

import com.avoqado.pos.bloqueo.ParaElRelevo
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.dactilar.AlmacenEnMemoria
import com.avoqado.pos.inventory.waste.data.WasteSyncCoordinator
import com.avoqado.pos.payment.AlmacenQuePuedeFallar
import com.avoqado.pos.payment.data.CancelacionDeCobroCoordinator
import com.avoqado.pos.payment.data.CancelacionDeCobroHttp
import com.avoqado.pos.payment.data.CancelacionesDeCobroEnTexto
import com.avoqado.pos.payment.data.FaseDeCancelacion
import com.avoqado.pos.payment.data.IntencionDeCancelarCobro
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.textosDeLaCancelacion
import com.avoqado.pos.settings.paraElRelevo
import com.avoqado.pos.timeclock.data.MemoriaDelChecador
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * hz:7f6c365e:D1 · Una cancelación de cobro que se quedó pendiente termina con la sesión y los permisos de quien canceló, esté quien esté en
 * la caja. El coordinador, el transporte y la cadena reales; el SERVIDOR de juguete anota de quién es la llave con que llega cada petición.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CancelarUnCobroConSuSesionTest : CajaConVariasSesiones() {

    private val disco = AlmacenQuePuedeFallar()
    private val store = CancelacionesDeCobroEnTexto(disco)
    private val alcance = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val terminal by lazy { TerminalPaymentService(almacen, cliente) }

    private fun coordinador() = CancelacionDeCobroCoordinator(
        store = store, transporte = CancelacionDeCobroHttp(terminal, OrderRepository(almacen, cliente)),
        conectado = MutableStateFlow(true), servidorAlcanzable = MutableStateFlow(true), scope = alcance,
        esperasDeSondeo = listOf(1L, 1L), sesiones = almacen,
    )

    /** Lo que guarda «Cancelar»: [de] es quien tenía la sesión (null = una de una versión anterior). */
    private fun intencion(de: String?, id: String = "req-1", fase: FaseDeCancelacion = FaseDeCancelacion.PEDIR_CANCEL) = IntencionDeCancelarCobro(
        id = id, requestId = id, venueId = "v1", terminalId = "t1", orderId = "ord-1", borrarOrden = true, actorStaffId = "staff-mesera",
        montoCents = 15_000, creadaEn = 1, fase = fase.name, operadorId = de?.let { "staff-$it" }, operadorNombre = de,
    )

    private val pedirAlto = "/mobile/venues/v1/terminal-payment/cancel"
    private val preguntar = "/mobile/venues/v1/terminal-payment/req-1"
    private val anular = "/mobile/venues/v1/orders/ord-1"
    private fun los3De(quien: String) = listOf("$pedirAlto $quien", "$preguntar $quien", "$anular $quien")

    /** La terminal aceptó el alto; [sinPermiso] = a quién no le deja cancelar cuentas. */
    private fun noSeCobro(vararg sinPermiso: String) {
        servidor.respuesta = { ruta, quien, _ ->
            when {
                ruta == pedirAlto -> json(200, """{"success":true}""")
                ruta == preguntar -> json(200, """{"status":"CANCELLED","inProgress":false,"cancelDisposition":"ACCEPTED"}""")
                quien in sinPermiso -> json(403, """{"message":"Permission 'orders:cancel-unpaid' required"}""")
                else -> json(200, """{"success":true}""")
            }
        }
    }

    private fun json(code: Int, cuerpo: String) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json")
        .setHeader("X-Correlation-ID", "cid").setBody(cuerpo)

    /** Lo que el coordinador corre por su cuenta (su propio alcance). */
    private suspend fun hasta(listo: () -> Boolean) = withTimeout(10_000) { while (!listo()) delay(5) }

    @Before fun principal() = kotlinx.coroutines.Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun soltarPrincipal() { alcance.cancel(); kotlinx.coroutines.Dispatchers.resetMain() }

    @Test fun `P1 la que dejo Ana termina con la sesion de Ana aunque este Beto, y la de Beto con la suya`() = runBlocking {
        noSeCobro()
        val c = coordinador()
        assertTrue(c.registrar(intencion("ana")))
        entraSinRed("beto")
        c.registrar(intencion("beto", id = "orden:ord-2", fase = FaseDeCancelacion.BORRAR_ORDEN).copy(requestId = null, orderId = "ord-2"))
        servidor.vence("ana")
        store.todas().forEach { c.procesar(it.id, ignorarEspera = false) }
        assertEquals(los3De("ana") + "/mobile/venues/v1/orders/ord-2 beto", servidor.atendidas.toList())
        assertTrue("No queda nada", store.todas().isEmpty())
    }

    @Test fun `P1 Ana no puede cancelar cuentas - no se cancela sola con el permiso de Beto, y si Beto lo pide sale con el suyo`() = runBlocking {
        noSeCobro("ana")
        val c = coordinador()
        c.registrar(intencion("ana"))
        entraSinRed("beto")
        c.procesar("req-1", ignorarEspera = false)
        c.procesar("req-1")
        assertEquals(los3De("ana") + "$anular ana", servidor.atendidas.toList())
        assertEquals(FaseDeCancelacion.BORRAR_ORDEN, store.leer("req-1")!!.faseActual)

        servidor.atendidas.clear()
        c.procesarPorToque("req-1")
        hasta { store.todas().isEmpty() }
        assertEquals(listOf("$anular beto"), servidor.atendidas.toList())
    }

    @Test fun `P1 Beto lo toca sin permiso de cobrar - la terminal recibe el alto en la siguiente vuelta, con la sesion de Ana`() = runBlocking {
        noSeCobro()
        val comoSiempre = servidor.respuesta
        var loRecibio = false
        servidor.respuesta = { ruta, quien, cuerpo ->
            when {
                ruta == pedirAlto && quien == "beto" -> json(403, """{"message":"Permission 'payments:create' required"}""")
                ruta == preguntar && !loRecibio -> json(200, """{"status":"SENT","inProgress":true}""")
                else -> comoSiempre(ruta, quien, cuerpo).also { if (ruta == pedirAlto) loRecibio = true }
            }
        }
        val c = coordinador()
        c.registrar(intencion("ana"))
        c.procesar("req-1", selloDeQuienToca = entraSinRed("beto"))
        assertEquals(setOf("$pedirAlto beto", "$preguntar beto"), servidor.atendidas.toSet())
        assertTrue("«Falta el permiso…»: ${textosDeLaCancelacion(store.todas().single())}", textosDeLaCancelacion(store.todas().single()).any { it.startsWith("Falta el permiso") })
        servidor.atendidas.clear()
        c.procesar("req-1")
        assertEquals(listOf("$preguntar ana") + los3De("ana"), servidor.atendidas.toList())
        assertTrue(store.todas().isEmpty())
    }

    @Test fun `P1 quien declara No se cobro termina con su sesion aunque una corrida de fondo con la de Ana ya este en camino`() = runBlocking {
        noSeCobro("ana")
        val c = coordinador()
        c.registrar(intencion("ana", fase = FaseDeCancelacion.BORRAR_ORDEN))
        entraSinRed("beto")
        val llega = retener(anular)
        val deFondo = async(Dispatchers.IO) { c.procesar("req-1", ignorarEspera = false) }
        esperar(llega)
        c.procesarTrasDeclarar("req-1")
        soltar(anular)
        deFondo.await()
        hasta { store.todas().isEmpty() }
        assertEquals(listOf("$anular ana", "$anular beto"), servidor.atendidas.toList())
    }

    @Test fun `P1 entra otra persona a media cancelacion - termina con la sesion de quien cancelo`() = runBlocking {
        noSeCobro()
        val c = coordinador()
        c.registrar(intencion("ana"))
        val llega = retener(pedirAlto)
        val corrida = async(Dispatchers.IO) { c.procesar("req-1") }
        esperar(llega)
        entraSinRed("beto")
        soltar(pedirAlto)
        corrida.await()
        assertEquals(los3De("ana"), servidor.atendidas.toList())
        assertTrue(store.todas().isEmpty())
    }

    @Test fun `una de una version anterior termina como hoy, con la sesion de quien esta`() = runBlocking {
        noSeCobro()
        disco.texto = """{"v":1,"intenciones":[{"id":"req-1","requestId":"req-1","venueId":"v1","terminalId":"t1","orderId":"ord-1","borrarOrden":true,"actorStaffId":"staff-ana","creadaEn":1,"fase":"PEDIR_CANCEL"}]}"""
        entraSinRed("beto")
        coordinador().procesar("req-1")
        assertEquals(los3De("beto"), servidor.atendidas.toList())
    }

    @Test fun `P1 la caja ya no tiene la sesion de Ana - termina con la de quien esta y no se queda atorada`() = runBlocking {
        noSeCobro()
        val c = coordinador()
        c.registrar(intencion("ana"))
        entraSinRed("beto")
        assertEquals("Beto ya abrió la suya: la de Ana se puede soltar", 200, pedir("/beto-1"))
        assertTrue(almacen.soltarGuardada("staff-ana") != null)
        c.procesar("req-1")
        assertEquals(listOf("/beto-1 beto") + los3De("beto"), servidor.atendidas.toList())
        assertTrue(store.todas().isEmpty())
    }

    @Test fun `la venta con premio que nacio sin respuesta tambien, y su no no le abre una ventana a quien esta trabajando`() = runBlocking {
        val cerrar = "/mobile/venues/v1/orders/by-external-id/llave-1/release"
        servidor.respuesta = { _, _, _ -> json(403, """{"message":"Permission 'orders:read' required"}""") }
        val c = coordinador()
        c.registrar(
            intencion("ana", id = "alta:llave-1", fase = FaseDeCancelacion.BUSCAR_POR_LLAVE).copy(requestId = null, orderId = null, externalId = "llave-1"),
        )
        c.procesar("alta:llave-1")
        assertEquals("Con Ana en la pantalla su no se ve, como hoy", emptyList<String>(), servidor.deFondo.toList())
        entraSinRed("beto")
        c.procesar("alta:llave-1")
        assertEquals(listOf("$cerrar ana", "$cerrar ana"), servidor.atendidas.toList())
        assertEquals(listOf(cerrar), servidor.deFondo.toList())
    }

    @Test fun `preguntar por un cobro fuera de una cancelacion sale con la sesion de quien esta`() = runBlocking {
        noSeCobro()
        coordinador().registrar(intencion("ana"))
        entraSinRed("beto")
        terminal.consultarEstado("req-1", venueId = "v1", enSegundoPlano = true)
        assertEquals(listOf("$preguntar beto"), servidor.atendidas.toList())
    }

    @Test fun `mientras le falte terminar una cancelacion, la sesion de Ana se conserva y nunca frena`() = runBlocking {
        val c = coordinador()
        val sinNada = mockk<PaymentSyncService> { coEvery { sinEnviarParaElRelevo() } returns 0; coEvery { enCaminoParaElRelevo() } returns 0 }
        val mesas = mockk<SyncOutbox> { coEvery { sinEnviarCount(any()) } returns 0; coEvery { enCaminoCount(any()) } returns 0 }
        val merma = mockk<WasteSyncCoordinator> { coEvery { faltaSubirDe(any()) } returns false }
        val memoria = MemoriaDelChecador(AlmacenEnMemoria()).apply { recordarAcceso("v1", "2468", persona("beto"), "sv-beto:1", "credencial-beto", epoca()) }
        suspend fun relevo() = paraElRelevo(sinNada, mesas, almacen, null, merma, memoria, null, null, c)
        assertEquals("No dejó nada", ParaElRelevo(), relevo())

        c.registrar(intencion("ana"))
        assertEquals(listOf(true, false), listOf("ana", "beto").map { c.faltaSubirDe("staff-$it") })
        assertTrue("Al reabrir la app también", coordinador().faltaSubirDe("staff-ana"))
        entraSinRed("beto")
        assertTrue("Ya guardada", c.faltaSubirDe("staff-ana"))
        assertEquals(ParaElRelevo(conservar = true), relevo())

        store.actualizar(intencion("ana", fase = FaseDeCancelacion.SE_COBRO))
        assertEquals("El aviso de un cobro que sí pasó no manda nada", false, coordinador().faltaSubirDe("staff-ana"))
    }

    @Test fun `una cancelacion de otra sucursal no conserva una sesion que no la puede terminar`() {
        val c = coordinador()
        c.registrar(intencion("ana").copy(venueId = "v2"))
        assertEquals("La de Ana es de v1", false, c.faltaSubirDe("staff-ana"))
        entraSinRed("beto")
        assertEquals("Ya guardada", false, c.faltaSubirDe("staff-ana"))
    }
}
