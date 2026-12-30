package com.avoqado.pos.escritorio.base

import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.pos.cashdrawer.data.CashDrawerDao
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.PendingCashSales
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.cashdrawer.data.model.horaQueSeEnsena
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.AvoqadoDatabase
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.escritorio.Inyector
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.payment.domain.TenderTypeOption
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * hz:ddb06eb6:D2 (Codex r1): la hora que «Movimientos» enseña de una venta en efectivo ANTES de subir es la misma que viaja con su cobro, así
 * que no cambia al sincronizar. Con la base REAL de WINDOWS y la captura de verdad (`reservarCobro`, `queueCashPayment`, el `PAY_CASH` de la
 * cola de mesas): ninguna fila se escribe aquí con la hora ya puesta. `createdAt` (las reglas de dinero) no se toca en ningún caso.
 */
class HoraDeLaVentaEnLaCajaRoomTest {
    private val carpeta = Files.createTempDirectory("fulltest-hora-de-la-venta")
    private val inyector = Inyector.crear(ActividadDeEscritorio(carpeta))
    private val storage = inyector.getInstance(SecureStorage::class.java).apply {
        venueId = VENUE; userId = "staff-1"; userFirstName = "Ana"; userLastName = "Ruiz"
    }
    private val pagos = inyector.getInstance(PendingPaymentDao::class.java)
    private val dao = inyector.getInstance(CashDrawerDao::class.java)
    private val cobros = inyector.getInstance(CashPaymentRepository::class.java)
    private val ahora = System.currentTimeMillis()
    private val abrio = ahora - 180 * MIN

    /** Lo que el SERVIDOR contesta en `/cash-drawer/current`; null = sin red. */
    private var delServidor: List<String>? = null

    @AfterTest fun cerrar() {
        runCatching { inyector.getInstance(AvoqadoDatabase::class.java).close() }
        carpeta.toFile().deleteRecursively()
    }

    private suspend fun abrirCaja() = dao.insertSession(CashDrawerSessionEntity("srv-1", VENUE, "PC", "staff-1", "Ana Ruiz", abrio, 50_000))

    private fun cajon(pendientes: PendingCashSales = inyector.getInstance(PendingCashSales::class.java)) = CashDrawerRepository(
        dao, storage,
        okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val eventos = delServidor?.takeIf { chain.request().url.encodedPath.endsWith("/cash-drawer/current") } ?: throw java.io.IOException("sin red")
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .header("X-Correlation-ID", chain.request().header("X-Correlation-ID").orEmpty()).body(
                """{"success":true,"data":{"id":"srv-1","venueId":"$VENUE","deviceName":"PC","status":"OPEN","openedByStaffId":"staff-1",
                "openedByName":"Ana Ruiz","openedAt":"${iso(abrio)}","startingAmount":500.00,"events":[${eventos.joinToString(",")}]}}""".toResponseBody(),
            ).build()
        }.build(),
        pendientes, inyector.getInstance(ConnectivityMonitor::class.java), inyector.getInstance(AvoqadoDatabase::class.java),
    )

    /** La venta del cobro [llave] como la manda el SERVIDOR: `createdAt` = la llegada. [hora] sin comillas = `null` explícito; null = no viene el campo. */
    private fun ventaDelServidor(llave: String, llegada: Long, hora: String?) = """{"id":"cmh0servidor$llave","type":"CASH_SALE","amount":100.00,"note":null,
        "staffId":"staff-1","staffName":"Ana Ruiz","orderId":"orden-$llave","localId":"srv-cash-sale:$llave","paymentIdempotencyKey":"$llave",
        ${hora?.let { "\"horaDelCobro\":$it," }.orEmpty()}"createdAt":"${iso(llegada)}"}"""

    private fun iso(ms: Long) = java.time.Instant.ofEpochMilli(ms).toString()
    private fun horaIso(ms: Long) = "\"${iso(ms)}\""

    /** «Movimientos» tal como se pinta: la llave y la hora de cada venta, la más nueva arriba. */
    private suspend fun movimientos(): List<Pair<String?, Long>> = dao.getSessionEvents("srv-1").filter { it.type == "CASH_SALE" }
        .sortedByDescending { it.horaQueSeEnsena }.map { it.paymentIdempotencyKey to it.horaQueSeEnsena }

    private suspend fun venta(): CashDrawerEventEntity = dao.getSessionEvents("srv-1").single { it.type == "CASH_SALE" }

    private val pedido = CreateOrderRequest(items = emptyList(), subtotal = 10_000, total = 10_000, paymentMethod = "CASH")

    private suspend fun apartar(llave: String, en: Long) = cobros.reservarCobro(
        pedido, "staff-1", 10_000, 0, null, idempotencyKey = llave, venueId = VENUE, cajaDelCobro = "srv-1", capturadaEn = en,
    )

    private suspend fun encolar(llave: String, tipo: TenderTypeOption? = null, en: Long? = null) = cobros.queueCashPayment(
        pedido, "staff-1", 10_000, 0, null, idempotencyKey = llave, tenderType = tipo, venueId = VENUE, cajaDelCobro = "srv-1", capturadaEn = en,
    )

    /** Codex r1 #1: cobró a las 14:30 sin respuesta, tocó «Reintentar» a las 14:32 y quedó en la cola; subió a las 15:00. */
    @Test fun `un reintento sigue diciendo la hora del primer intento y su lugar no cambia al subir`() = runBlocking {
        abrirCaja()
        val (a1430, a1431, a1432, a1500) = listOf(40L, 39L, 38L, 10L).map { ahora - it * MIN }
        apartar("k1", a1430)
        apartar("k2", a1431); encolar("k2")
        apartar("k1", a1432); encolar("k1")

        val antesDeSubir = movimientos()
        assertEquals(listOf<Pair<String?, Long>>("k2" to a1431, "k1" to a1430), antesDeSubir)
        assertEquals(a1432, dao.getEvent(CashDrawerRepository.idDeLaVentaEnEfectivo("k1"))!!.createdAt, "las reglas de dinero siguen con la fila")

        delServidor = listOf(ventaDelServidor("k1", a1500, horaIso(a1430)), ventaDelServidor("k2", a1500 + 1_000, horaIso(a1431)))
        assertTrue(cajon().syncFromApi(), "sí se aplicó lo del servidor")

        assertEquals(antesDeSubir, movimientos(), "ni la hora ni el orden cambian al sincronizar")
    }

    /** El reintento que SÍ contestó en línea: el SERVIDOR lo guarda con la hora de esa petición, no con la del primer toque. */
    @Test fun `un reintento con respuesta en linea dice la hora de ese intento`() = runBlocking {
        abrirCaja()
        val (a1430, a1432) = listOf(40L, 38L).map { ahora - it * MIN }
        apartar("k1", a1430); apartar("k1", a1432)

        cobros.darPorCobrado("k1", importeCents = 10_000)

        assertEquals(a1432, venta().horaQueSeEnsena)
    }

    /** Codex r1 #2: una forma de pago del catálogo que abre el cajón, capturada sin red al filo del minuto. */
    @Test fun `la venta que escribe addCashSale dice la hora de su cobro en la cola y no la de cuando se escribio`() = runBlocking {
        abrirCaja()
        val captura = ahora - 70_000
        encolar("k1", tipo = TenderTypeOption("vale", 1, "Vale", false, "OTHER", false, "PRIMARY", 0, opensCashDrawer = true), en = captura)

        cajon().addCashSale(10_000, null, VENUE, "staff-1", "Ana Ruiz", llaveDelCobro = "k1")

        assertEquals(captura, venta().horaQueSeEnsena)
        assertNotEquals(captura, venta().createdAt, "createdAt sigue siendo cuando se escribió")
        delServidor = listOf(ventaDelServidor("k1", ahora, horaIso(captura)))
        cajon().syncFromApi()
        assertEquals(captura, venta().horaQueSeEnsena)
    }

    /** Codex r1 #2: la mesa provisional, por la cola de mesas (`PAY_CASH`, cuyo id es la llave del cobro). */
    @Test fun `el efectivo de una mesa provisional dice la hora que viaja en su PAY_CASH`() = runBlocking {
        abrirCaja()
        val captura = ahora - 70_000
        inyector.getInstance(SyncOutbox::class.java).enqueue(
            VENUE, SyncIntentTypes.PAY_CASH,
            buildJsonObject { put("localOrderId", "mesa-local"); put("amountCents", 10_000); put("tipCents", 0); put("cashDrawerSessionId", "srv-1") },
            id = "k1", createdAtLocal = captura,
        )

        cajon().addCashSale(10_000, "mesa-local", VENUE, "staff-1", "Ana Ruiz", llaveDelCobro = "k1")

        assertEquals(captura, venta().horaQueSeEnsena)
        delServidor = listOf(ventaDelServidor("k1", ahora, horaIso(captura)))
        cajon().syncFromApi()
        assertEquals(captura, venta().horaQueSeEnsena)
    }

    @Test fun `con red no hay hora de cola y la columna queda vacia`() = runBlocking {
        abrirCaja()
        encolar("k1", en = ahora - 70_000); pagos.updateStatus("k1", "SYNCED") // se cobró en línea: el SERVIDOR usa la llegada

        cajon().addCashSale(10_000, null, VENUE, "staff-1", "Ana Ruiz", llaveDelCobro = "k1")

        assertEquals(null, venta().horaDelCobro)
    }

    /** La hora es un adorno: si la cola no se puede leer, la venta entra igual al cajón. */
    @Test fun `si falla la lectura de la hora la venta se anota igual`() = runBlocking {
        abrirCaja()
        val rota = object : PendingPaymentDao by pagos {
            override suspend fun findForVenue(venueId: String, id: String) = throw IllegalStateException("disco")
        }

        assertNotNull(cajon(PendingCashSales(inyector.getInstance(SyncIntentDao::class.java), rota)).addCashSale(10_000, null, VENUE, "staff-1", "Ana Ruiz", llaveDelCobro = "k1"))

        assertEquals(10_000, venta().amountCents)
    }

    /** Codex r1 #3: SERVIDOR nuevo → uno anterior (trae la llave, no la hora) → nuevo. */
    @Test fun `un SERVIDOR anterior no borra la hora que ya se sabia y un null del nuevo si manda`() = runBlocking {
        abrirCaja()
        val (cobrada, llegada) = listOf(40L, 10L).map { ahora - it * MIN }
        apartar("k1", cobrada); encolar("k1")

        for ((contesta, seVe) in listOf(null to cobrada, horaIso(cobrada) to cobrada, null to cobrada, horaIso(cobrada) to cobrada, "null" to llegada)) {
            delServidor = listOf(ventaDelServidor("k1", llegada, contesta))
            cajon().syncFromApi()
            assertEquals(seVe, venta().horaQueSeEnsena, "con horaDelCobro=$contesta")
            assertEquals(llegada, venta().createdAt)
        }
    }

    private companion object {
        const val VENUE = "FULLTEST-HORA-DE-LA-VENTA"
        const val MIN = 60_000L
    }
}
