package com.avoqado.pos.auth.data

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.model.CreditPack
import com.avoqado.pos.bloqueo.ParaElRelevo
import com.avoqado.pos.cashdrawer.FakeCashDrawerDao
import com.avoqado.pos.cashdrawer.cashDrawerRepo
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.sesionJson
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.customers.data.IntentoDeCobro
import com.avoqado.pos.customers.data.LineaDePaquete
import com.avoqado.pos.customers.data.PendingGrantQueue
import com.avoqado.pos.dactilar.AlmacenEnMemoria
import com.avoqado.pos.inventory.waste.ColaDeMermaSobreSqlite
import com.avoqado.pos.inventory.waste.data.WasteCatalogItem
import com.avoqado.pos.inventory.waste.data.WasteRepository
import com.avoqado.pos.inventory.waste.data.WasteSyncCoordinator
import com.avoqado.pos.inventory.waste.domain.WasteReason
import com.avoqado.pos.payment.PrefsEnMemoria
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.ConciliacionDelCobro
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.data.TerminalPaymentResult
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.payment.domain.PendientesDeTarjeta
import com.avoqado.pos.settings.paraElRelevo
import com.avoqado.pos.timeclock.data.MemoriaDelChecador
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.Collections

/**
 * hz:45c542ef:D4 · Cada cola con su código real: se cae el internet, trabaja Ana, entra Beto sin red y trabaja Beto. Al volver la red, lo de Ana
 * llega con la sesión de Ana (aunque su llave ya venció) y lo de Beto con la de Beto, que se abre ahí mismo. La cola de Mesas, que habla por
 * Retrofit, está en `SyncOutboxCajonPrimeroTest`.
 */
class LoDeCadaQuienSubeConSuSesionTest : CajaConVariasSesiones() {

    @get:Rule val main = MainDispatcherRule()

    private val conRed = mockk<ConnectivityMonitor>(relaxed = true) {
        every { isConnected } returns MutableStateFlow(true)
        every { isServerReachable } returns MutableStateFlow(true)
    }

    @Test fun `la caja - Ana abre y mete cambio, Beto retira y cierra`() = runTest {
        val dao = FakeCashDrawerDao()
        val caja = cashDrawerRepo(dao, cliente, secureStorage = almacen)
        hayRed = false
        caja.openSession(100_000)
        caja.addPayIn(5_000, "cambio")
        entraSinRed("beto")
        caja.addPayOut(2_000, "hielo")
        caja.closeSession(dao.sessions.values.single().id, 103_000, null)
        assertEquals("La cerró Beto", "staff-beto", dao.sessions.values.single().closedByStaffId)
        assertEquals(listOf(true, true, false), listOf("ana", "beto", "carla").map { caja.faltaSubirDe("v1", "staff-$it") })

        servidor.vence("ana")
        servidor.respuesta = { ruta, _, _ ->
            MockResponse().setBody(if (ruta.endsWith("/open")) sesionJson("srv-1", cajaCreada = true).replace("venue-1", "v1") else "{}")
        }
        hayRed = true
        repeat(2) { caja.sincronizarCajonPrimero() }

        assertEquals(listOf("open ana", "pay-in ana", "pay-out beto", "close beto"), movimientosDeCaja())
        assertEquals(listOf(false, false), listOf("ana", "beto").map { caja.faltaSubirDe("v1", "staff-$it") })
    }

    private fun movimientosDeCaja() =
        servidor.atendidas.map { it.substringAfterLast("/") }.filter { it.substringBefore(" ") in setOf("open", "pay-in", "pay-out", "close") }

    @Test fun `P1 a Beto le cambiaron el PIN - lo entrega la sesion de Carla con la firma de Beto`() = runTest {
        val dao = FakeCashDrawerDao()
        val caja = cashDrawerRepo(dao, cliente, secureStorage = almacen)
        hayRed = false
        entraSinRed("beto")
        caja.openSession(100_000)
        caja.addPayIn(5_000, "cambio")
        caja.addPayOut(2_000, "hielo")
        caja.closeSession(dao.sessions.values.single().id, 103_000, null)
        entraSinRed("carla")

        servidor.credencialesMalas += "beto"
        val cuerpos = Collections.synchronizedMap(mutableMapOf<String, String>())
        servidor.respuesta = { ruta, _, cuerpo ->
            cuerpos[ruta.substringAfterLast("/")] = cuerpo
            MockResponse().setBody(if (ruta.endsWith("/open")) sesionJson("srv-1", cajaCreada = true).replace("venue-1", "v1") else "{}")
        }
        hayRed = true
        repeat(3) { caja.sincronizarCajonPrimero() }

        assertEquals("Ya no hay sesión de Beto: lo entrega la de Carla", listOf("open carla", "pay-in carla", "pay-out carla", "close carla"), movimientosDeCaja())
        for (que in listOf("open", "pay-in", "pay-out", "close")) {
            assertTrue("$que dice quién lo hizo: ${cuerpos[que]}", "\"staffId\":\"staff-beto\",\"firmaDelAutor\":\"credencial-beto\"" in cuerpos[que]!!)
        }
    }

    @Test fun `lo de quien tiene su sesion no lleva firma`() = runTest {
        val caja = cashDrawerRepo(FakeCashDrawerDao(), cliente, secureStorage = almacen)
        val cuerpos = Collections.synchronizedList(mutableListOf<String>())
        servidor.respuesta = { ruta, _, cuerpo ->
            if (ruta.endsWith("/open")) cuerpos += cuerpo
            MockResponse().setBody(sesionJson("srv-1", cajaCreada = true).replace("venue-1", "v1"))
        }
        caja.openSession(100_000)
        assertTrue("\"staffId\":\"staff-ana\"" in cuerpos.first())
        assertTrue("firmaDelAutor" !in cuerpos.first())
    }

    /** Beto entró sin internet, cobra con tarjeta y el SERVIDOR todavía no le abre su sesión: el cobro nunca llegó, y se dice. */
    @Test fun `P1 el cobro con tarjeta de quien aun no tiene sesion no queda en duda`() = runBlocking {
        entraSinRed("beto")
        servidor.caido = true
        val r = TerminalPaymentService(almacen, cliente).sendPaymentToTerminal("terminal-1", 45_000, orderId = "orden-1")
        assertTrue("Fue $r", r is TerminalPaymentResult.Error && r.noSeCreo)
        assertTrue("No queda nada por preguntar", PendientesDeTarjeta.leer(almacen.pendingCardChargesJson).isEmpty())
        assertTrue(servidor.atendidas.isEmpty())
    }

    @Test fun `con su sesion abierta y vencida el cobro con tarjeta se sigue preguntando como siempre`() = runBlocking {
        servidor.vence("ana")
        servidor.caido = true
        val r = TerminalPaymentService(almacen, cliente).sendPaymentToTerminal("terminal-1", 45_000, orderId = "orden-1")
        assertTrue("Fue $r", r is TerminalPaymentResult.Undetermined)
    }

    @Test fun `los paquetes - el que vendio Ana sale con su sesion aunque este Beto`() = runTest {
        val paquetes = PendingGrantQueue(
            PrefsEnMemoria().context, ArticlesRepository(almacen, cliente, mockk(relaxed = true)), almacen, mockk(relaxed = true), mockk(relaxed = true), conRed,
        )
        val pack = CreditPack(id = "pack-1", name = "10 clases", price = 500.0, saleProof = "firma-1")
        assertTrue(paquetes.guardarVentaDeFicha(pack, "cli-1", "Lupita") != null)
        entraSinRed("beto")
        assertEquals(listOf(true, false), listOf("ana", "beto").map { paquetes.faltaSubirDe("staff-$it") })
        servidor.vence("ana")
        paquetes.drenar()
        assertFalse(paquetes.faltaSubirDe("staff-ana"))
        assertEquals(listOf("sell ana"), servidor.atendidas.map { it.substringAfterLast("/") })
        assertTrue(paquetes.filas.value.isEmpty())
    }

    /** La app murió entre cobrar y confirmar: el cobro de Ana ya subió, pero su paquete todavía espera saberlo para entregarse solo. */
    @Test fun `P1 los paquetes - uno cuyo cobro aun no se confirma tambien le falta a Ana, y conserva su sesion`() = runTest {
        val prefs = PrefsEnMemoria()
        fun cola() = PendingGrantQueue(
            prefs.context, ArticlesRepository(almacen, cliente, mockk(relaxed = true)), almacen, mockk(relaxed = true), mockk(relaxed = true), conRed,
        )
        val paquetes = cola()
        val sinNada = mockk<PaymentSyncService> { coEvery { sinEnviarParaElRelevo() } returns 0; coEvery { enCaminoParaElRelevo() } returns 0 }
        val mesas = mockk<SyncOutbox> { coEvery { sinEnviarCount(any()) } returns 0; coEvery { enCaminoCount(any()) } returns 0 }
        val merma = mockk<WasteSyncCoordinator> { coEvery { faltaSubirDe(any()) } returns false }
        val memoria = MemoriaDelChecador(AlmacenEnMemoria()).apply { recordarAcceso("v1", "2468", persona("beto"), "sv-beto:1", "credencial-beto", epoca()) }
        suspend fun relevo() = paraElRelevo(sinNada, mesas, almacen, null, merma, memoria, paquetes, null, null)
        assertEquals("No dejó nada", ParaElRelevo(), relevo())

        val linea = LineaDePaquete("linea-1", "pack-1", "10 clases", 50_000, "firma-1")
        assertTrue(paquetes.armar("venta-1", listOf(linea), "cli-1", "Lupita"))
        assertFalse("Todavía no se intenta cobrar", paquetes.faltaSubirDe("staff-ana"))
        assertTrue(paquetes.anotarIntento("venta-1", IntentoDeCobro(IntentoDeCobro.Tipo.EFECTIVO, "cobro-1")))
        assertTrue("Al reabrir la app también", cola().faltaSubirDe("staff-ana"))
        assertEquals("Es lo único que dejó y conserva su sesión", ParaElRelevo(conservar = true), relevo())
    }

    @Test fun `los cobros en efectivo - cada uno con la sesion de quien lo cobro, aunque la venta sea de otra mesera`() = runTest {
        val dao = mockk<PendingPaymentDao>(relaxed = true)
        val guardados = Collections.synchronizedList(mutableListOf<PendingPaymentEntity>())
        coEvery { dao.getPendingCount() } returns flowOf(0)
        coEvery { dao.getFailedCount() } returns flowOf(0)
        coEvery { dao.findForVenue(any(), any()) } returns null
        coEvery { dao.insert(any(), any()) } answers { guardados += firstArg<PendingPaymentEntity>() }
        coEvery { dao.getPendingPayments(any()) } answers { guardados.toList() }
        val cobros = CashPaymentRepository(almacen, dao)
        val venta = CreateOrderRequest(items = emptyList(), subtotal = 10_000, total = 10_000, paymentMethod = "CASH")
        cobros.queueCashPayment(venta, "staff-mesera", 10_000, 0, null, idempotencyKey = "cobro-de-ana")
        entraSinRed("beto")
        cobros.queueCashPayment(venta, "staff-mesera", 10_000, 0, null, idempotencyKey = "cobro-de-beto")
        assertEquals(listOf("staff-ana", "staff-beto"), guardados.map { ConciliacionDelCobro.leerCaptura(it.q15CaptureJson, "v1", it.id)?.operadorId })

        servidor.vence("ana")
        val llego = Collections.synchronizedMap(mutableMapOf<String, String>())
        servidor.respuesta = { ruta, quien, cuerpo ->
            if (ruta.endsWith("/fast")) guardados.first { it.id in cuerpo }.let { llego[it.id] = quien; guardados.remove(it) }
            // Sin una respuesta que lo confirme, la cola se detiene ahí a propósito y no manda el siguiente.
            MockResponse().setBody("""{"success":true,"data":{"id":"pago-1","orderId":"orden-1","venueId":"v1","status":"COMPLETED","amount":"100.00","tipAmount":"0.00","method":"CASH"}}""")
        }
        val cajon = mockk<CashDrawerRepository>(relaxed = true)
        coEvery { cajon.sincronizarCajonPrimero() } returns true
        val mesas = mockk<SyncOutbox>(relaxed = true)
        coEvery { mesas.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
        coEvery { dao.getUnsyncedPayments() } answers { guardados.toList() }
        coEvery { dao.enVueloDelVenue(any()) } returns emptyList()
        coEvery { dao.registrarResultadoQ15(any(), any(), any(), any(), any(), any()) } returns 1
        val cola = PaymentSyncService(dao, almacen, cliente, conRed, cajon, mesas, cobros)
        assertEquals("La mesera no cobró: a ella no se le espera", listOf(true, true, false), listOf("ana", "beto", "mesera").map { cola.faltaSubirDe("staff-$it") })
        try {
            cola.start()
            val hasta = System.nanoTime() + 10_000_000_000L
            while (llego.size < 2 && System.nanoTime() < hasta) Thread.sleep(10)
        } finally { cola.stop() }
        assertEquals(mapOf("cobro-de-ana" to "ana", "cobro-de-beto" to "beto"), llego.toMap())
    }

    @Test fun `la merma - la de Ana ya no espera a que Ana vuelva a entrar`() = runTest {
        val cola = ColaDeMermaSobreSqlite()
        val motor = WasteSyncCoordinator(cola, WasteRepository(cliente, mockk(relaxed = true)), almacen, conRed, mockk(relaxed = true))
        val aguacate = WasteCatalogItem("RAW_MATERIAL", "rm-1", "Aguacate", "AGU-01", "kg")
        assertTrue(motor.registrar("v1", "staff-ana", aguacate, "3", WasteReason.SPOILED, null).isSuccess)
        entraSinRed("beto")
        assertTrue(motor.registrar("v1", "staff-beto", aguacate, "1", WasteReason.SPOILED, null).isSuccess)

        assertEquals(listOf(true, true, false), listOf("ana", "beto", "carla").map { motor.faltaSubirDe("staff-$it") })

        servidor.vence("ana")
        servidor.respuesta = { _, _, _ -> MockResponse().setResponseCode(201).setBody("""{"reportId":"r1"}""") }
        motor.drenarAhora()
        assertFalse(motor.faltaSubirDe("staff-ana"))

        assertEquals(listOf("ana", "beto"), servidor.atendidas.map { it.substringAfterLast(" ") }.sorted())
        assertTrue("Nada se queda en la tablet", cola.todas().isEmpty())
    }
}
