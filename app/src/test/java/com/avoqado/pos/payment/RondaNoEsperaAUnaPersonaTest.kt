package com.avoqado.pos.payment

import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import com.avoqado.pos.payment.data.CapturaDelCobro
import com.avoqado.pos.payment.data.ConciliacionDelCobro
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.payment.domain.ManualPaymentMethod
import io.mockk.coEvery
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * hz:d4a69b04:D1: un cobro que sólo resuelve una persona no detiene las rondas guardadas sin internet.
 *
 * **MESERO** registra «Ya pagó de otra forma» en la mesa 1 → el SERVIDOR lo rechaza y queda por revisar → se cae el WiFi → manda una ronda a
 * la mesa 1 y otra a la 2 → vuelve el WiFi y no subía NINGUNA (la cola es una sola fila), y el **GERENTE**, el único que resuelve ese cobro,
 * no podía entrar: «Hay 2 operaciones sin enviar». Con internet, esas mismas rondas salen directo sin mirar ese cobro.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RondaNoEsperaAUnaPersonaTest {
    private val venue = Q16PrecioCapturadoTest.VENUE

    /** Un cobro de la mesa 1 guardado en el aparato antes que las rondas, con la captura que deja `reservarCobro`. */
    private fun cobro(estado: String, metodo: String = "BANK_TRANSFER", motivo: String? = null, seDaPorCobrado: Boolean? = true, ref: String = "mesa-1") =
        PendingPaymentEntity(
            "cobro", venue, "mesero", 10_000, 0, metodo, "ORDER", orderId = ref, capturedOrderRef = ref, syncStatus = estado, q15Reason = motivo, createdAt = 1,
            q15CaptureJson = ConciliacionDelCobro.guardarCaptura(
                CapturaDelCobro(venue, "cobro", ref, 10_000, 0, method = metodo, daPorCobradaAlAbandonar = seDaPorCobrado),
            ),
        )

    /** Una parte de la mesa dividida: lleva pedido, pero nadie lo mandó nunca (la cuenta ya existía), así que preguntar por él no la suelta. */
    private fun parteDeLaMesa() = cobro("PENDING", "CASH", ConciliacionDelCobro.PRICE_PROOF_PENDING)
        .copy(splitType = "CUSTOMAMOUNT", orderRequestJson = """{"externalId":"offline-order:cobro"}""")

    /** Una venta de mostrador cuya orden sí se creó con esa llave: el SERVIDOR la encuentra y se suelta sola. */
    private fun ventaDeMostrador() = cobro("PENDING", "CASH", ConciliacionDelCobro.PRICE_PROOF_PENDING).copy(orderRequestJson = """{"externalId":"cobro"}""")

    /** …y la que se vendió sin red: su orden la crea la cola. */
    private fun ventaSinRed() = ventaDeMostrador().copy(
        orderId = null, capturedOrderRef = "offline-order:cobro", orderRequestJson = """{"externalId":"offline-order:cobro"}""",
    )

    private fun Q16OutboxPrecioTest.Fixture.dosRondas(en: Long = 2) {
        add("ronda-1", 1, ref = "mesa-1", llave = "orderId", en = en)
        add("ronda-2", 2, ref = "mesa-2", llave = "orderId", en = en)
    }

    /** Las rondas que le llegaron al SERVIDOR, en orden. */
    private fun Q16OutboxPrecioTest.Fixture.subieron(): List<String> = buildList {
        while (true) {
            val peticion = disk.server.takeRequest(50, TimeUnit.MILLISECONDS) ?: break
            if (!peticion.path!!.endsWith("/sync/intents")) continue
            val mandados = JSONObject(peticion.body.readUtf8()).getJSONArray("intents")
            repeat(mandados.length()) { add(mandados.getJSONObject(it).getString("id")) }
        }
    }

    private suspend fun revisa(caso: String, cobro: PendingPaymentEntity, suben: List<String>) = Q16OutboxPrecioTest.Fixture().use { f ->
        f.disk.insertCaptured(cobro)
        val antes = f.disk.row("cobro")
        f.dosRondas()
        f.drain()
        assertEquals(caso, suben, f.subieron())
        assertEquals("$caso: el cobro no se toca", antes, f.disk.row("cobro"))
    }

    @Test fun `P1 las rondas no esperan a un cobro que solo resuelve una persona`() = runTest {
        val todas = listOf("ronda-1", "ronda-2")
        revisa("transferencia rechazada o a medias", cobro("EN_VUELO"), todas)
        revisa("efectivo que pide la aprobación de un encargado", cobro("EN_VUELO", "CASH", seDaPorCobrado = null), todas)
        revisa("fila de la app de antes, sin captura", cobro("EN_VUELO").copy(q15CaptureJson = null), todas)
        revisa("conservado para revisión", cobro("EN_VUELO", motivo = ConciliacionDelCobro.RESULTADO_NO_COMPROBADO), todas)
        revisa("rechazado de la cola de cobros", cobro("FAILED", "CASH"), todas)
        revisa("retenido con motivo en la cola de cobros", cobro("PENDING", "CASH", ConciliacionDelCobro.CAPTURA_SIN_EVIDENCIA), todas)
        // La espera de precio sólo se suelta sola en una venta de mostrador, que no tiene rondas.
        revisa("cobro de mesa en espera de precio", cobro("PENDING", "CASH", ConciliacionDelCobro.PRICE_PROOF_PENDING), todas)
        revisa("una parte de la mesa dividida, en espera de precio", parteDeLaMesa(), todas)
    }

    @Test fun `P1 las rondas de la mesa siguen esperando al cobro que sube solo`() = runTest {
        revisa("efectivo en la cola", cobro("PENDING", "CASH"), emptyList())
        revisa("efectivo subiendo", cobro("SYNCING", "CASH"), emptyList())
        revisa("efectivo a medias: se da por cobrado y sube", cobro("EN_VUELO", "CASH"), emptyList())
        revisa("transferencia sin red, en la cola", cobro("PENDING"), emptyList())
    }

    /** El cobro de otra mesa nunca detuvo; aquí se cuida que siga igual. */
    @Test fun `P1 el cobro de otra mesa no detiene`() = runTest {
        revisa("efectivo en la cola, de otra mesa", cobro("PENDING", "CASH", ref = "mesa-9"), listOf("ronda-1", "ronda-2"))
    }

    /** Un cobro en efectivo de Mesas rechazado no tiene «Marcar resuelta»: detenía la cola para siempre. */
    @Test fun `P1 un cobro de Mesas rechazado no detiene las rondas que vienen despues`() = runTest {
        Q16OutboxPrecioTest.Fixture().use { f ->
            f.add("pago", 1, ref = "mesa-1", llave = "orderId", type = SyncIntentTypes.PAY_CASH)
            f.disk.sql("UPDATE pos_sync_intents SET status='REJECTED',capturedOrderRef='mesa-1' WHERE id='pago'")
            f.add("ronda-1", 2, ref = "mesa-1", llave = "orderId")
            f.add("ronda-2", 3, ref = "mesa-2", llave = "orderId")
            f.drain()
            assertEquals(listOf("ronda-1", "ronda-2"), f.subieron())
            assertEquals("REJECTED", f.row("pago")["status"])
        }
    }

    /** Mientras el envío de la cajera va en camino todavía puede entrar: la ronda espera hasta que la app lo suelta. */
    @Test fun `P1 el cobro de un flujo vivo detiene la ronda hasta que la app lo suelta`() = runTest {
        Q16OutboxPrecioTest.Fixture().use { f ->
            f.disk.realWriters()
            f.cobros.reservarCobro(
                CreateOrderRequest(emptyList(), subtotal = 10_000, total = 10_000, paymentMethod = "CASH"), "mesero", null, null, null,
                orderId = "mesa-1", idempotencyKey = "cobro", manualMethod = ManualPaymentMethod.TRANSFER, venueId = venue,
            )
            f.dosRondas(en = System.currentTimeMillis() + 1)
            f.drain()
            assertEquals("el cobro va en camino", emptyList<String>(), f.subieron())

            f.cobros.olvidarReservaEnMemoria("cobro") // el SERVIDOR lo rechazó: queda para una persona
            f.vacio()
            f.drain()
            assertEquals(listOf("ronda-1", "ronda-2"), f.subieron())
        }
    }

    /** Los aparatos que ya tienen la cola detenida: se suelta sola con la app nueva. */
    @Test fun `P1 lo que ya estaba detenido se suelta solo`() = runTest {
        Q16OutboxPrecioTest.Fixture().use { f ->
            f.disk.insertCaptured(cobro("EN_VUELO"))
            f.dosRondas()
            f.hold("ronda-1")
            f.vacio()
            f.drain()
            assertEquals(listOf("ronda-1", "ronda-2"), f.subieron())
        }
    }

    /** Un borrador de antes no sabe todos los folios de su mesa: ahí se mira toda la sucursal, con la misma regla. */
    @Test fun `P1 sin el historial de la mesa manda la misma regla`() = runTest {
        for ((cobro, suben) in listOf(cobro("EN_VUELO", ref = "otro-folio") to listOf("ronda-1", "ronda-2"), cobro("PENDING", "CASH", ref = "otro-folio") to emptyList())) {
            Q16OutboxPrecioTest.Fixture().use { f ->
                f.historical("mesa-1")
                f.disk.insertCaptured(cobro)
                f.dosRondas()
                f.drain()
                assertEquals(cobro.syncStatus, suben, f.subieron())
            }
        }
    }

    /** Lo que nadie sube solo tampoco frena «Cambiar usuario»: el gerente entra a resolverlo. */
    @Test fun `P1 un cobro de la cola retenido con motivo no frena Cambiar usuario`() = runTest {
        for ((cobro, frena) in listOf(
            cobro("PENDING", "CASH", ConciliacionDelCobro.CAPTURA_SIN_EVIDENCIA) to 0,
            cobro("PENDING", "CASH", ConciliacionDelCobro.PRICE_PROOF_PENDING) to 0,
            parteDeLaMesa() to 0,
            ventaDeMostrador() to 1,
            ventaSinRed() to 1,
            ventaSinRed().copy(orderId = "orden-creada") to 1, // la cola ya le creó su orden
            cobro("PENDING", "CASH") to 1,
        )) Q16PrecioCapturadoTest.Fixture().use { f ->
            coEvery { f.dao.getUnsyncedPayments() } returns listOf(cobro)
            assertEquals("${cobro.q15Reason} ${cobro.orderId} ${cobro.orderRequestJson}", frena, f.service.sinEnviarParaElRelevo())
        }
    }
}
