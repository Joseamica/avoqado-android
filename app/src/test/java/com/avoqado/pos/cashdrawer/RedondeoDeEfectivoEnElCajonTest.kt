package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
import com.avoqado.pos.cashdrawer.data.EndOfDayResponse
import com.avoqado.pos.cashdrawer.data.PendingCashSales
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.data.local.database.SyncIntentPayload
import com.avoqado.pos.core.data.local.database.filaAlReemplazar
import com.avoqado.pos.payment.data.CapturaDelCobro
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.ConciliacionDelCobro
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.data.SalidaDelApartado
import com.avoqado.pos.printing.data.model.PaperWidth
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 🔴 DINERO — redondeo de efectivo en el cajón del aparato (Task 10). La venta de $39.92 cobrada en $40.00 deja en el cajón $40.00 con
 * su ajuste APARTE (`roundingCents` 8): el corte enseña «Ventas en efectivo $39.92» y «Redondeo de efectivo +$0.08», y el esperado
 * cuadra con el dinero físico. Con el redondeo muchas ventas quedan en $40.00 justos: la de otra caja ya no se lleva la de este aparato.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RedondeoDeEfectivoEnElCajonTest {

    private val abrio = haceMinutos(60)

    /** Codex POS r3 #2: la llave del cobro vive en cada movimiento del cajón (Room), no en un mapa aparte de las preferencias. */
    private fun almacen(): SecureStorage = cashDrawerSecureStorage()

    /** El evento del servidor con su redondeo como lo serializa Prisma (texto «"0.08"»). */
    private fun ventaDelServidor(id: String, pesos: String, redondeo: String = "0.00", llave: String? = null, createdAt: Long = haceMinutos(30)) =
        eventoJson(id, "CASH_SALE", pesos, paymentIdempotencyKey = llave, createdAt = createdAt)
            .replace("\"amount\":$pesos,", "\"amount\":$pesos,\"cashRoundingAmount\":\"$redondeo\",")

    private fun caja(vararg locales: CashDrawerEventEntity) = FakeCashDrawerDao().apply {
        sessions["srv-1"] = sesionLocal("srv-1", openedAt = abrio)
        locales.forEach { events[it.id] = it }
    }

    private fun copiaDe(llave: String, cents: Int, redondeo: Int, createdAt: Long = haceMinutos(10)) =
        eventoLocal(CashDrawerRepository.idDeLaVentaEnEfectivo(llave), "srv-1", "CASH_SALE", cents, createdAt = createdAt).copy(roundingCents = redondeo)

    private fun pendiente(id: String, amountCents: Int, redondeo: Int, estado: String = "PENDING") = PendingPaymentEntity(
        id = id, venueId = VENUE_ID, staffId = "staff-1", amountCents = amountCents, tipCents = 0, method = "CASH", paymentType = "FAST",
        syncStatus = estado, createdAt = haceMinutos(10), cashDrawerSessionId = "srv-1", cashRoundingCents = redondeo,
        cashRoundingMode = "UP".takeIf { redondeo != 0 },
    )

    /** Codex final #1: la sesión como sale cuando al SERVIDOR le falló la consulta de las llaves (`paymentKeysUnavailable: true`). */
    private fun conLlavesNoDisponibles(sesion: String) = sesion.replace("\"events\":[", "\"paymentKeysUnavailable\":true,\"events\":[")

    private fun cajon(
        dao: FakeCashDrawerDao,
        filas: List<PendingPaymentEntity>,
        storage: SecureStorage = almacen(),
        vararg eventosDelServidor: String,
        llavesNoDisponibles: Boolean = false,
    ) =
        cashDrawerRepo(
            dao,
            cashDrawerClient(
                "/cash-drawer/current" to sesionJson("srv-1", aperturaDelServer, *eventosDelServidor, openedAt = abrio)
                    .let { if (llavesNoDisponibles) conLlavesNoDisponibles(it) else it },
            ),
            pendingCashSales = colaDeCobros(cobros = filas),
            secureStorage = storage,
        )

    // MARK: - El cajón local guarda el redondeo

    @Test
    fun `la venta en efectivo del aparato suma el redondeo y lo guarda aparte`() = runTest {
        val dao = caja()
        val repo = cashDrawerRepo(dao, cashDrawerClient())

        val evento = repo.addCashSale(4_000, null, VENUE_ID, "staff-1", "Ana Ruiz", llaveDelCobro = "K", roundingCents = 8)

        assertEquals(4_000, evento?.amountCents)
        assertEquals(8, evento?.roundingCents)
        assertEquals("el esperado cuenta el dinero físico", FONDO_CENTS + 4_000, repo.computeExpectedAmount("srv-1", FONDO_CENTS))
    }

    @Test
    fun `al adoptar la copia del servidor se conserva su redondeo del JSON real`() = runTest {
        val dao = caja(copiaDe("K", 4_000, redondeo = 8))
        val repo = cajon(dao, emptyList(), almacen(), ventaDelServidor("srv-ev-K", "40.00", redondeo = "0.08", llave = "K"))

        repo.syncFromApi()

        val ventas = dao.events.values.filter { it.type == "CASH_SALE" }
        assertEquals("una sola fila: la del servidor", listOf("srv-ev-K"), ventas.map { it.id })
        assertEquals(8, ventas.single().roundingCents)
        assertEquals(4_000, ventas.single().amountCents)
    }

    @Test
    fun `un servidor de antes sin cashRoundingAmount deja el redondeo en 0`() = runTest {
        val dao = caja()
        val repo = cajon(dao, emptyList(), almacen(), eventoJson("srv-ev-vieja", "CASH_SALE", "39.92"))
        repo.syncFromApi()
        assertEquals(0, dao.events.getValue("srv-ev-vieja").roundingCents)
    }

    // MARK: - PendingCashSales empareja por lo que entró al cajón

    @Test
    fun `los cobros por subir de las dos colas cuentan su redondeo`() = runTest {
        val intent = SyncIntentPayload(
            payloadJson = """{"localOrderId":"mesa-1","amountCents":3992,"tipCents":0,"cashRoundingCents":8,"cashRoundingMode":"UP"}""",
            createdAt = haceMinutos(5), id = "PC-1",
        )
        val cola = colaDeCobros(cobros = listOf(pendiente("K", 3_992, redondeo = 8)), intents = listOf(intent))

        val totales = cola.sinReproducir(VENUE_ID, abrio).map { it.totalCents }

        assertEquals(listOf(4_000, 4_000), totales)
    }

    @Test
    fun `la venta de otra caja de 40 pesos con su llave no se lleva la venta tecleada que espera en la cola`() = runTest {
        val dao = caja(copiaDe("K", 4_000, redondeo = 8))
        val repo = cajon(dao, listOf(pendiente("K", 3_992, redondeo = 8)), almacen(), ventaDelServidor("srv-ev-otra", "40.00", llave = "K-otra"))

        repo.syncFromApi()

        assertTrue("la venta tecleada se conserva por su llave", dao.events.containsKey(CashDrawerRepository.idDeLaVentaEnEfectivo("K")))
        assertEquals("fondo + 40 de la otra caja + 40 de la tecleada", FONDO_CENTS + 8_000, repo.computeExpectedAmount("srv-1", FONDO_CENTS))
    }

    @Test
    fun `una venta de 40 sin llave reclama primero la copia que nadie protege y no la que espera por su llave`() = runTest {
        // La copia de K es la MÁS VIEJA: antes, el pareo por monto (de la más vieja hacia adelante) se la llevaba y el corte decía $40.00.
        val suelta = eventoLocal("venta-suelta", "srv-1", "CASH_SALE", 4_000, createdAt = haceMinutos(4))
        val dao = caja(copiaDe("K", 4_000, redondeo = 8, createdAt = haceMinutos(20)), suelta)
        val repo = cajon(dao, listOf(pendiente("K", 3_992, redondeo = 8)), almacen(), ventaDelServidor("srv-ev-otra", "40.00"))

        repo.syncFromApi()

        assertTrue(dao.events.containsKey(CashDrawerRepository.idDeLaVentaEnEfectivo("K")))
        assertFalse("la copia sin dueño es la que cede", dao.events.containsKey("venta-suelta"))
        assertEquals(FONDO_CENTS + 8_000, repo.computeExpectedAmount("srv-1", FONDO_CENTS))
    }

    @Test
    fun `control - en la misma respuesta llega primero la otra caja y despues la de K, y cada una cuenta una vez`() = runTest {
        val dao = caja(copiaDe("K", 4_000, redondeo = 8))
        val repo = cajon(
            dao, listOf(pendiente("K", 3_992, redondeo = 8)), almacen(),
            ventaDelServidor("srv-ev-otra", "40.00", llave = "K-otra"),
            ventaDelServidor("srv-ev-K", "40.00", redondeo = "0.08", llave = "K"),
        )

        repo.syncFromApi()

        assertEquals(setOf("srv-ev-otra", "srv-ev-K"), dao.events.values.filter { it.type == "CASH_SALE" }.map { it.id }.toSet())
        assertEquals(FONDO_CENTS + 8_000, repo.computeExpectedAmount("srv-1", FONDO_CENTS))
    }

    // MARK: - La salida del apartado busca su gemela por la llave

    /** La tabla `pending_payments` con la SQL que importa aquí (como `CashDrawerVentaDadaPorCobradaTest`). */
    private class Pagos(vararg iniciales: PendingPaymentEntity) {
        val filas = iniciales.associateBy { it.id }.toMutableMap()
        val dao = mockk<PendingPaymentDao>(relaxed = true).also { dao ->
            coEvery { dao.enVueloDelVenue(any()) } answers { filas.values.filter { it.venueId == firstArg<String>() && it.syncStatus == "EN_VUELO" } }
            coEvery { dao.enVueloDeTodas() } answers { filas.values.filter { it.syncStatus == "EN_VUELO" } }
            coEvery { dao.enVueloAPendiente(any()) } answers {
                val fila = filas[firstArg()]
                if (fila?.syncStatus == "EN_VUELO" && fila.q15CaptureJson != null && fila.q15Reason == null) {
                    filas[fila.id] = fila.copy(syncStatus = "PENDING"); 1
                } else 0
            }
            coEvery { dao.insert(any()) } answers { val f = firstArg<PendingPaymentEntity>(); filas[f.id] = filaAlReemplazar(filas[f.id], f) }
            coEvery { dao.findByIdQ15(any()) } answers { filas[firstArg()] }
            coEvery { dao.forVenue(any()) } answers { filas.values.filter { it.venueId == firstArg<String>() } }
            coEvery { dao.cobrosDeEfectivoVivos(any(), any(), any(), any(), any()) } answers { filas.values.toList().tandaDeVivos(arg(0), arg(1), arg(2), arg(3), arg(4)) }
            every { dao.getPendingCount() } returns flowOf(0)
            every { dao.getFailedCount() } returns flowOf(0)
        }
    }

    /** Un cobro de mostrador tecleado de $39.92, cobrado en $40.00, que la app apartó y que cayó a la cola sin respuesta (sin orden). */
    private fun apartadoSinRespuesta(id: String) = PendingPaymentEntity(
        id = id, venueId = VENUE_ID, staffId = "staff-1", amountCents = 3_992, tipCents = 0, method = "CASH", paymentType = "FAST",
        syncStatus = "EN_VUELO", createdAt = haceMinutos(5), cashDrawerSessionId = "srv-1", cashRoundingCents = 8, cashRoundingMode = "UP",
        q15CaptureJson = ConciliacionDelCobro.guardarCaptura(
            CapturaDelCobro(VENUE_ID, id, amountCents = 3_992, tipCents = 0, method = "CASH", daPorCobradaAlAbandonar = true),
        ),
    )

    private fun TestScope.barrido(pagos: Pagos, dao: FakeCashDrawerDao, cajon: CashDrawerRepository, storage: SecureStorage) =
        PaymentSyncService(
            pagos.dao, storage, mockk(relaxed = true), conectividadDePrueba(), cajon, mockk(relaxed = true),
            CashPaymentRepository(storage, pagos.dao, SalidaDelApartado(pagos.dao, dao, storage)),
        ).also { it.usarContextoDeSincronizacion(StandardTestDispatcher(testScheduler)) }

    private fun cajonDe(
        dao: FakeCashDrawerDao,
        pagos: Pagos,
        storage: SecureStorage,
        vararg eventosDelServidor: String,
        /** Codex POS r5 #3: al SERVIDOR le falló la consulta de las llaves; la sesión trae `paymentKeysUnavailable: true`. */
        llavesNoDisponibles: Boolean = false,
    ) = cashDrawerRepo(
        dao,
        cashDrawerClient(
            "/cash-drawer/current" to sesionJson("srv-1", aperturaDelServer, *eventosDelServidor, openedAt = abrio)
                .let { if (llavesNoDisponibles) conLlavesNoDisponibles(it) else it },
        ),
        pendingCashSales = PendingCashSales(intentDao = mockk { coEvery { pendingPayloads(any(), any()) } returns emptyList() }, pendingPaymentDao = pagos.dao),
        secureStorage = storage,
    )

    @Test
    fun `orden inverso - la venta de 40 de otra caja llego antes y la salida sin respuesta anota la suya`() = runTest {
        val storage = almacen()
        val dao = caja()
        val pagos = Pagos(apartadoSinRespuesta("K"))
        val cajon = cajonDe(dao, pagos, storage, ventaDelServidor("srv-ev-otra", "40.00", llave = "K-otra", createdAt = haceMinutos(3)))
        cajon.syncFromApi() // la de la otra caja entra a Room mientras K espera su orden

        barrido(pagos, dao, cajon, storage).darPorCobradasLasAbandonadasYa().join()

        val suya = dao.events[CashDrawerRepository.idDeLaVentaEnEfectivo("K")]
        assertEquals("la otra trae OTRA llave: no es su gemela", 4_000, suya?.amountCents)
        assertEquals(8, suya?.roundingCents)
        assertEquals(FONDO_CENTS + 8_000, cajon.computeExpectedAmount("srv-1", FONDO_CENTS))
    }

    @Test
    fun `control - si la venta que llego antes trae la llave de K, la salida no anota otra`() = runTest {
        val storage = almacen()
        val dao = caja()
        val pagos = Pagos(apartadoSinRespuesta("K"))
        val cajon = cajonDe(dao, pagos, storage, ventaDelServidor("srv-ev-K", "40.00", redondeo = "0.08", llave = "K", createdAt = haceMinutos(3)))
        cajon.syncFromApi()

        barrido(pagos, dao, cajon, storage).darPorCobradasLasAbandonadasYa().join()

        assertNull(dao.events[CashDrawerRepository.idDeLaVentaEnEfectivo("K")])
        assertEquals(FONDO_CENTS + 4_000, cajon.computeExpectedAmount("srv-1", FONDO_CENTS))
    }

    /** Una venta que escribió el SERVIDOR y cuyo pago NO trae llave (una liquidación del DASHBOARD): el campo viene, con `null`. */
    private fun ventaSinLlaveDeCobro(id: String, pesos: String, createdAt: Long) =
        ventaDelServidor(id, pesos, createdAt = createdAt).replace("\"createdAt\":", "\"paymentIdempotencyKey\":null,\"createdAt\":")

    @Test
    fun `la liquidacion de 40 del DASHBOARD sin llave no es la gemela de la venta tecleada y el corte suma 80`() = runTest {
        val storage = almacen()
        val dao = caja()
        val pagos = Pagos(apartadoSinRespuesta("K"))
        val cajon = cajonDe(dao, pagos, storage, ventaSinLlaveDeCobro("srv-ev-dash", "40.00", createdAt = haceMinutos(3)))
        cajon.syncFromApi() // la liquidación entra a Room mientras K espera su orden

        barrido(pagos, dao, cajon, storage).darPorCobradasLasAbandonadasYa().join()

        val suya = dao.events[CashDrawerRepository.idDeLaVentaEnEfectivo("K")]
        assertEquals("el SERVIDOR dijo que su pago no tiene llave: no es de ningún cobro del POS", 4_000, suya?.amountCents)
        assertEquals(8, suya?.roundingCents)
        assertEquals(FONDO_CENTS + 8_000, cajon.computeExpectedAmount("srv-1", FONDO_CENTS))
    }

    @Test
    fun `control - un SERVIDOR viejo sin el campo de la llave sigue pareando por importe como hoy`() = runTest {
        val storage = almacen()
        val dao = caja()
        val pagos = Pagos(apartadoSinRespuesta("K"))
        val cajon = cajonDe(dao, pagos, storage, ventaDelServidor("srv-ev-vieja", "40.00", createdAt = haceMinutos(3)))
        cajon.syncFromApi()

        barrido(pagos, dao, cajon, storage).darPorCobradasLasAbandonadasYa().join()

        assertNull(dao.events[CashDrawerRepository.idDeLaVentaEnEfectivo("K")])
        assertEquals(FONDO_CENTS + 4_000, cajon.computeExpectedAmount("srv-1", FONDO_CENTS))
    }

    @Test
    fun `orden inverso - la venta tecleada ya estaba en el cajon y la liquidacion del DASHBOARD sin llave no la borra`() = runTest {
        // Codex POS r2 #2: primero el movimiento local de K (su cobro sigue en la cola), después llega la liquidación sin llave.
        val storage = almacen()
        val dao = caja()
        val pagos = Pagos(apartadoSinRespuesta("K"))
        val cajon = cajonDe(dao, pagos, storage, ventaSinLlaveDeCobro("srv-ev-dash", "40.00", createdAt = haceMinutos(3)))
        barrido(pagos, dao, cajon, storage).darPorCobradasLasAbandonadasYa().join()
        assertEquals(4_000, dao.events[CashDrawerRepository.idDeLaVentaEnEfectivo("K")]?.amountCents)

        cajon.syncFromApi()

        val suya = dao.events[CashDrawerRepository.idDeLaVentaEnEfectivo("K")]
        assertEquals("una venta sin llave no reemplaza la copia de un cobro pendiente", 4_000, suya?.amountCents)
        assertEquals(8, suya?.roundingCents)
        assertEquals(FONDO_CENTS + 8_000, cajon.computeExpectedAmount("srv-1", FONDO_CENTS))
    }

    @Test
    fun `control orden inverso - un SERVIDOR viejo sin el campo de la llave sigue pareando por importe como hoy`() = runTest {
        val storage = almacen()
        val dao = caja()
        val pagos = Pagos(apartadoSinRespuesta("K"))
        val cajon = cajonDe(dao, pagos, storage, ventaDelServidor("srv-ev-vieja", "40.00", createdAt = haceMinutos(3)))
        barrido(pagos, dao, cajon, storage).darPorCobradasLasAbandonadasYa().join()
        assertEquals(4_000, dao.events[CashDrawerRepository.idDeLaVentaEnEfectivo("K")]?.amountCents)

        cajon.syncFromApi()

        assertNull(dao.events[CashDrawerRepository.idDeLaVentaEnEfectivo("K")])
        assertEquals(FONDO_CENTS + 4_000, cajon.computeExpectedAmount("srv-1", FONDO_CENTS))
    }

    // MARK: - Codex POS r3 #2: la llave del cobro vive en cada movimiento del cajón

    @Test
    fun `cada venta del servidor guarda en su fila la llave de su cobro, o que el SERVIDOR dijo que no tiene`() = runTest {
        val dao = caja()
        val repo = cajon(
            dao, emptyList(), almacen(),
            ventaDelServidor("srv-ev-otra", "40.00", llave = "K-otra"),
            ventaSinLlaveDeCobro("srv-ev-dash", "40.00", createdAt = haceMinutos(3)),
            ventaDelServidor("srv-ev-vieja", "12.00"),
        )

        repo.syncFromApi()

        assertEquals("K-otra" to true, dao.events.getValue("srv-ev-otra").let { it.paymentIdempotencyKey to it.paymentKeyKnown })
        assertEquals("el campo vino con null: se sabe que no tiene", null to true,
            dao.events.getValue("srv-ev-dash").let { it.paymentIdempotencyKey to it.paymentKeyKnown })
        assertEquals("servidor viejo, sin el campo: no se sabe", null to false,
            dao.events.getValue("srv-ev-vieja").let { it.paymentIdempotencyKey to it.paymentKeyKnown })
    }

    @Test
    fun `las ventas que escribe el aparato guardan la llave de su cobro`() = runTest {
        val dao = caja()
        val repo = cashDrawerRepo(dao, cashDrawerClient())
        val evento = repo.addCashSale(4_000, null, VENUE_ID, "staff-1", "Ana Ruiz", llaveDelCobro = "K", roundingCents = 8)
        assertEquals("K" to true, evento?.let { it.paymentIdempotencyKey to it.paymentKeyKnown })

        val storage = almacen()
        val pagos = Pagos(apartadoSinRespuesta("K2"))
        barrido(pagos, dao, cajonDe(dao, pagos, storage), storage).darPorCobradasLasAbandonadasYa().join()
        assertEquals("K2" to true, dao.events[CashDrawerRepository.idDeLaVentaEnEfectivo("K2")]?.let { it.paymentIdempotencyKey to it.paymentKeyKnown })
    }

    @Test
    fun `mas de 500 ventas - la liquidacion sin llave mas reciente no se pierde y la salida sin respuesta anota la suya`() = runTest {
        // El SERVIDOR manda de la más reciente a la más vieja: la liquidación de $40.00 del DASHBOARD va primero y detrás 600 ventas
        // con llave. Con el mapa de 500 llaves, la marca «sin llave» de la liquidación se perdía y se tomaba por la gemela de K.
        val storage = almacen()
        val dao = caja()
        val pagos = Pagos(apartadoSinRespuesta("K"))
        val otras = (1..600).map { ventaDelServidor("srv-ev-$it", "12.00", llave = "K-$it", createdAt = haceMinutos(50) + it) }
        val cajon = cajonDe(dao, pagos, storage, ventaSinLlaveDeCobro("srv-ev-dash", "40.00", createdAt = haceMinutos(3)), *otras.toTypedArray())
        cajon.syncFromApi()

        barrido(pagos, dao, cajon, storage).darPorCobradasLasAbandonadasYa().join()

        assertEquals("la liquidación y K son dos ventas distintas", 4_000, dao.events[CashDrawerRepository.idDeLaVentaEnEfectivo("K")]?.amountCents)
        assertEquals(FONDO_CENTS + 4_000 + 600 * 1_200 + 4_000, cajon.computeExpectedAmount("srv-1", FONDO_CENTS))
    }

    @Test
    fun `control mas de 500 - si la venta mas reciente trae la llave de K, la salida no anota otra`() = runTest {
        val storage = almacen()
        val dao = caja()
        val pagos = Pagos(apartadoSinRespuesta("K"))
        val otras = (1..600).map { ventaDelServidor("srv-ev-$it", "12.00", llave = "K-$it", createdAt = haceMinutos(50) + it) }
        val cajon = cajonDe(
            dao, pagos, storage,
            ventaDelServidor("srv-ev-K", "40.00", redondeo = "0.08", llave = "K", createdAt = haceMinutos(3)), *otras.toTypedArray(),
        )
        cajon.syncFromApi()

        barrido(pagos, dao, cajon, storage).darPorCobradasLasAbandonadasYa().join()

        assertNull(dao.events[CashDrawerRepository.idDeLaVentaEnEfectivo("K")])
        assertEquals(FONDO_CENTS + 600 * 1_200 + 4_000, cajon.computeExpectedAmount("srv-1", FONDO_CENTS))
    }

    // MARK: - Codex POS r4 #1: una certeza de llave nunca se degrada

    @Test
    fun `una segunda lectura sin el campo no borra que la liquidacion del DASHBOARD no tiene llave y el corte suma 80`() = runTest {
        // 1ª lectura: la liquidación trae `paymentIdempotencyKey: null` explícito. 2ª lectura, con K todavía en vuelo: al SERVIDOR le
        // falló la consulta de llaves y manda el mismo movimiento SIN el campo. Después K sale a la cola sin respuesta.
        val storage = almacen()
        val dao = caja()
        val pagos = Pagos(apartadoSinRespuesta("K"))
        cajonDe(dao, pagos, storage, ventaSinLlaveDeCobro("srv-ev-dash", "40.00", createdAt = haceMinutos(3))).syncFromApi()
        val cajon = cajonDe(dao, pagos, storage, ventaDelServidor("srv-ev-dash", "40.00", createdAt = haceMinutos(3)))
        cajon.syncFromApi()
        assertEquals("lo que ya se sabía se conserva", null to true,
            dao.events.getValue("srv-ev-dash").let { it.paymentIdempotencyKey to it.paymentKeyKnown })

        barrido(pagos, dao, cajon, storage).darPorCobradasLasAbandonadasYa().join()

        assertEquals("la liquidación no es la gemela de K", 4_000, dao.events[CashDrawerRepository.idDeLaVentaEnEfectivo("K")]?.amountCents)
        assertEquals(FONDO_CENTS + 8_000, cajon.computeExpectedAmount("srv-1", FONDO_CENTS))
    }

    @Test
    fun `control - un campo presente si cambia la certeza, y una lectura sin campo no borra una llave ya sabida`() = runTest {
        val dao = caja()
        cajon(dao, emptyList(), almacen(), ventaSinLlaveDeCobro("srv-ev-x", "40.00", createdAt = haceMinutos(3))).syncFromApi()
        cajon(dao, emptyList(), almacen(), ventaDelServidor("srv-ev-x", "40.00", llave = "K", createdAt = haceMinutos(3))).syncFromApi()
        assertEquals("K" to true, dao.events.getValue("srv-ev-x").let { it.paymentIdempotencyKey to it.paymentKeyKnown })

        cajon(dao, emptyList(), almacen(), ventaDelServidor("srv-ev-x", "40.00", createdAt = haceMinutos(3))).syncFromApi()
        assertEquals("K" to true, dao.events.getValue("srv-ev-x").let { it.paymentIdempotencyKey to it.paymentKeyKnown })
    }

    // MARK: - Codex final #1: una lectura con `paymentKeysUnavailable` se trata como una que falló

    private fun idsDeVentas(dao: FakeCashDrawerDao) = dao.events.values.filter { it.type == "CASH_SALE" }.map { it.id }.toSet()

    @Test
    fun `una sola venta de 39_92 cobrada en 40 con la respuesta perdida y una lectura sin llaves suma 40 y no 80`() = runTest {
        // K ya llegó al SERVIDOR pero se perdió la respuesta: su copia está en el cajón y K sigue en la cola. La lectura siguiente trae la
        // venta del SERVIDOR sin la llave K porque le falló la consulta de las llaves.
        val storage = almacen()
        val dao = caja(copiaDe("K", 4_000, redondeo = 8))
        val filas = listOf(pendiente("K", 3_992, redondeo = 8))
        val sesionAntes = dao.sessions.getValue("srv-1")
        val sinLlaves = cajon(
            dao, filas, storage, ventaDelServidor("srv-ev-K", "40.00", redondeo = "0.08", createdAt = haceMinutos(9)),
            llavesNoDisponibles = true,
        )

        sinLlaves.syncFromApi()

        assertEquals("no se adopta nada de esa lectura", setOf(CashDrawerRepository.idDeLaVentaEnEfectivo("K")), idsDeVentas(dao))
        assertEquals("la sesión del aparato queda tal cual", sesionAntes, dao.sessions.getValue("srv-1"))
        assertEquals("un solo cobro: $40.00, no $80.00", FONDO_CENTS + 4_000, sinLlaves.computeExpectedAmount("srv-1", FONDO_CENTS))

        // La lectura buena siguiente trae la llave K: la copia adopta el id del SERVIDOR (una sola fila).
        val buena = cajon(dao, filas, storage, ventaDelServidor("srv-ev-K", "40.00", redondeo = "0.08", llave = "K", createdAt = haceMinutos(9)))
        buena.syncFromApi()

        assertEquals(setOf("srv-ev-K"), idsDeVentas(dao))
        assertEquals(8, dao.events.getValue("srv-ev-K").roundingCents)
        assertEquals(FONDO_CENTS + 4_000, buena.computeExpectedAmount("srv-1", FONDO_CENTS))
    }

    @Test
    fun `la venta ajena de 40 de una lectura sin llaves no se lleva la de K que cae a la cola y todo conciliado suma 80`() = runTest {
        val storage = almacen()
        val dao = caja()
        val pagos = Pagos(apartadoSinRespuesta("K"))
        val ajena = ventaDelServidor("srv-ev-otra", "40.00", llave = "K-otra", createdAt = haceMinutos(3)).replace("\"paymentIdempotencyKey\":\"K-otra\",", "")
        val sinLlaves = cajonDe(dao, pagos, storage, ajena, llavesNoDisponibles = true)
        sinLlaves.syncFromApi()
        assertFalse("la lectura sin llaves no trae la ajena al cajón", dao.events.containsKey("srv-ev-otra"))

        barrido(pagos, dao, sinLlaves, storage).darPorCobradasLasAbandonadasYa().join()

        val suya = CashDrawerRepository.idDeLaVentaEnEfectivo("K")
        assertEquals("K anota la suya: nadie se la llevó", 4_000, dao.events[suya]?.amountCents)
        assertEquals(8, dao.events[suya]?.roundingCents)

        // Lectura buena: la ajena llega con SU llave y la copia de K, que sigue en la cola, se queda.
        val buena = cajonDe(dao, pagos, storage, ventaDelServidor("srv-ev-otra", "40.00", llave = "K-otra", createdAt = haceMinutos(3)))
        buena.syncFromApi()
        assertEquals(setOf("srv-ev-otra", suya), idsDeVentas(dao))
        assertEquals(FONDO_CENTS + 8_000, buena.computeExpectedAmount("srv-1", FONDO_CENTS))

        // Todo conciliado: K ya subió y el SERVIDOR trae las dos con su llave.
        pagos.filas.remove("K")
        val conciliada = cajonDe(
            dao, pagos, storage,
            ventaDelServidor("srv-ev-otra", "40.00", llave = "K-otra", createdAt = haceMinutos(3)),
            ventaDelServidor("srv-ev-K", "40.00", redondeo = "0.08", llave = "K", createdAt = haceMinutos(2)),
        )
        conciliada.syncFromApi()
        assertEquals(setOf("srv-ev-otra", "srv-ev-K"), idsDeVentas(dao))
        assertEquals(FONDO_CENTS + 8_000, conciliada.computeExpectedAmount("srv-1", FONDO_CENTS))
    }

    @Test
    fun `orden inverso - la venta tecleada ya estaba y una lectura sin llaves no toca el cajon`() = runTest {
        val storage = almacen()
        val dao = caja()
        val pagos = Pagos(apartadoSinRespuesta("K"))
        val sinLlaves = cajonDe(dao, pagos, storage, ventaDelServidor("srv-ev-dash", "40.00", createdAt = haceMinutos(3)), llavesNoDisponibles = true)
        barrido(pagos, dao, sinLlaves, storage).darPorCobradasLasAbandonadasYa().join()
        val antes = dao.events.toMap()

        sinLlaves.syncFromApi()

        assertEquals("ni agrega, ni borra, ni reclama", antes, dao.events.toMap())
        assertEquals(FONDO_CENTS + 4_000, sinLlaves.computeExpectedAmount("srv-1", FONDO_CENTS))
    }

    @Test
    fun `el historial se salta la caja cerrada sin llaves y adopta las demas`() = runTest {
        fun cerrada(id: String, vararg eventos: String) = sesionJson(id, *eventos, openedAt = abrio)
            .substringAfter("\"data\":").substringBeforeLast("}").replace("\"status\":\"OPEN\"", "\"status\":\"CLOSED\"")
        val dao = FakeCashDrawerDao()
        val repo = cashDrawerRepo(
            dao,
            cashDrawerClient(
                "/cash-drawer/current" to """{"success":true,"data":null}""",
                "/cash-drawer/history" to """{"sessions":[${conLlavesNoDisponibles(cerrada("h-1", ventaDelServidor("srv-ev-h1", "40.00")))},""" +
                    """${cerrada("h-2", ventaDelServidor("srv-ev-h2", "40.00", llave = "K2"))}]}""",
            ),
        )

        repo.syncFromApi()

        assertFalse(dao.sessions.containsKey("h-1"))
        assertFalse(dao.events.containsKey("srv-ev-h1"))
        assertTrue(dao.events.containsKey("srv-ev-h2"))
    }

    // MARK: - El corte: ventas exactas y el redondeo aparte

    private val abierta = CashDrawerSessionEntity(
        id = "s1", venueId = VENUE_ID, deviceName = "Caja 1", openedByStaffId = "st1", openedByName = "Ana Ruiz",
        openedAt = 1_785_000_000_000L, startingAmountCents = 10_000,
    )
    private val cerrada = abierta.copy(closedAt = 1_785_010_000_000L, actualAmountCents = 14_000)
    private fun venta(cents: Int, redondeo: Int) =
        eventoLocal("e-$cents-$redondeo", "s1", "CASH_SALE", cents).copy(roundingCents = redondeo)

    private fun papel(
        events: List<CashDrawerEventEntity>,
        tenders: List<CashDrawerRepository.TenderRow>?,
        session: CashDrawerSessionEntity = cerrada,
        isPartial: Boolean = false,
        showExpected: Boolean = true,
    ) = String(
        CorteTicketBuilder.build(session, events, tenders, "Un negocio", PaperWidth.MM80, isPartial = isPartial, showExpected = showExpected),
        Charsets.ISO_8859_1,
    )

    @Test
    fun `corte con red - ventas exactas, redondeo aparte y el esperado con lo fisico`() {
        val t = papel(listOf(venta(4_000, 8)), tenders = listOf(CashDrawerRepository.TenderRow("CASH", 3_992)))

        assertTrue(t, Regex("Ventas netas\\s+\\$39\\.92").containsMatchIn(t))
        assertTrue(t, Regex("Ventas en efectivo\\s+\\+\\$39\\.92").containsMatchIn(t))
        assertTrue(t, Regex("Redondeo de efectivo\\s+\\+\\$0\\.08").containsMatchIn(t))
        assertTrue(t, Regex("Efectivo esperado\\s+\\$140\\.00").containsMatchIn(t))
        assertTrue("contado 140 contra esperado 140: sin diferencia", Regex("Diferencia\\s+\\$0\\.00").containsMatchIn(t))
    }

    @Test
    fun `corte sin red - lo mismo desde los eventos locales`() {
        val t = papel(listOf(venta(4_000, 8)), tenders = null)

        assertTrue(t, Regex("Ventas en efectivo\\s+\\$39\\.92").containsMatchIn(t))
        assertTrue(t, Regex("Ticket promedio\\s+\\$39\\.92").containsMatchIn(t))
        assertTrue(t, Regex("Efectivo\\s+\\$39\\.92").containsMatchIn(t))
        assertTrue(t, Regex("Redondeo de efectivo\\s+\\+\\$0\\.08").containsMatchIn(t))
        assertTrue(t, Regex("Efectivo esperado\\s+\\$140\\.00").containsMatchIn(t))
    }

    @Test
    fun `hacia abajo el redondeo sale con su signo y el esperado sigue con lo fisico`() {
        val t = papel(listOf(venta(3_950, -42)), tenders = null, session = cerrada.copy(actualAmountCents = 13_950))
        assertTrue(t, Regex("Ventas en efectivo\\s+\\+\\$39\\.92").containsMatchIn(t))
        assertTrue(t, Regex("Redondeo de efectivo\\s+-\\$0\\.42").containsMatchIn(t))
        assertTrue(t, Regex("Efectivo esperado\\s+\\$139\\.50").containsMatchIn(t))
    }

    @Test
    fun `conteo ciego en el corte parcial tampoco ensena el redondeo`() {
        val t = papel(listOf(venta(4_000, 8)), tenders = null, session = abierta, isPartial = true, showExpected = false)
        assertFalse(t, t.contains("Redondeo de efectivo"))
        assertFalse(t, t.contains("Ventas en efectivo"))
        assertTrue(t, t.contains("Efectivo esperado: se revela al cerrar"))
    }

    @Test
    fun `sin redondeo el corte queda como hoy`() {
        val t = papel(listOf(venta(3_992, 0)), tenders = null, session = cerrada.copy(actualAmountCents = 13_992))
        assertFalse(t, t.contains("Redondeo"))
        assertTrue(t, Regex("Ventas en efectivo\\s+\\+\\$39\\.92").containsMatchIn(t))
    }

    @Test
    fun `la pantalla del corte usa las mismas cifras, con y sin red`() {
        val sinRed = CorteTicketBuilder.cifras(cerrada, listOf(venta(4_000, 8)), tenders = null)
        assertEquals(3_992, sinRed.ventasEnEfectivoCents)
        assertEquals(8, sinRed.redondeoCents)
        assertEquals(3_992, sinRed.ventasCents)
        assertEquals(3_992, sinRed.ticketPromedioCents)
        assertEquals(14_000, sinRed.esperadoCents)
        val conRed = CorteTicketBuilder.cifras(cerrada, listOf(venta(4_000, 8)), listOf(CashDrawerRepository.TenderRow("CASH", 3_992)))
        assertEquals("las ventas netas no cambian", 3_992, conRed.ventasCents)
        assertEquals(14_000, conRed.esperadoCents)
    }

    // MARK: - «Cierre del día»

    @Test
    fun `el Cierre del dia lee el redondeo del servidor y sin el campo no lo ensena`() {
        val json = Json { ignoreUnknownKeys = true }
        val con = json.decodeFromString<EndOfDayResponse>("""{"success":true,"data":{"sales":{"totalCents":3992},"cashRounding":0.08}}""")
        val sin = json.decodeFromString<EndOfDayResponse>("""{"success":true,"data":{"sales":{"totalCents":3992}}}""")
        assertEquals(8, con.data?.redondeoCents)
        assertNull("conteo ciego: el servidor no lo manda", sin.data?.redondeoCents)
        assertEquals("+\$0.08", CorteTicketBuilder.importeDelRedondeo(8))
    }
}
