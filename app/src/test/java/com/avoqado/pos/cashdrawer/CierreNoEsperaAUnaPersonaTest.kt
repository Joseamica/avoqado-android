package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.PendingCashSales
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.data.local.database.SyncIntentPayload
import com.avoqado.pos.payment.data.CapturaDelCobro
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.ConciliacionDelCobro
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.payment.domain.ManualPaymentMethod
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * hz:310453f8:D7: el cierre de la caja espera a las ventas que suben SOLAS, no a un cobro que sólo resuelve una persona.
 *
 * **CAJERA** cobra $100 con «Ya pagó de otra forma» → el SERVIDOR lo rechaza y queda en «Cobros interrumpidos» → cierra la caja → la banda
 * decía «El cierre de caja espera a que suba 1 venta» y el **GERENTE**, el único que resuelve ese cobro, no podía entrar con su PIN: el
 * cierre sin subir frena «Cambiar usuario» (saldría a nombre de quien entra). Lo esperaba 60 min y nunca iba a subir solo.
 *
 * Aquí deciden juntas las dos piezas de verdad: `PendingCashSales` (la barrera) y `CashPaymentRepository` (quién se resuelve solo, D53).
 */
class CierreNoEsperaAUnaPersonaTest {

    private class Aparato(vararg filas: PendingPaymentEntity, cola: String = CIERRE, deMesas: List<SyncIntentPayload> = emptyList()) {
        val tabla = filas.associateBy { it.id }.toMutableMap()
        val almacen = AlmacenDelCierre().also { it.cola = "[$cola]" }
        private val llamadas = mutableListOf<LlamadaCapturada>()

        /** Lo que pasa en el aparato justo después de que alguien leyó la tabla. */
        var trasLeerLaTabla: () -> Unit = {}
        private val pagos = mockk<PendingPaymentDao>(relaxed = true).also { d ->
            coEvery { d.forVenue(any()) } answers { tabla.values.toList().also { trasLeerLaTabla() } }
            coEvery { d.findForVenue(any(), any()) } answers { tabla[secondArg()] }
            coEvery { d.insert(any(), any()) } answers { firstArg<PendingPaymentEntity>().let { tabla[it.id] = it } }
        }
        val cobros = CashPaymentRepository(almacen.st, pagos)
        val porSubir = PendingCashSales(
            intentDao = mockk { coEvery { pendingPayloads(any(), any()) } returns deMesas },
            pendingPaymentDao = pagos,
            cobros = cobros,
        )
        val caja = cashDrawerRepo(
            dao = FakeCashDrawerDao().apply {
                sessions["srv-1"] = sesionLocal("srv-1", openedAt = haceMinutos(60), status = "CLOSED")
                sessions["prov-2"] = sesionLocal("prov-2", openedAt = haceMinutos(1))
            },
            client = cashDrawerClient(
                "/cash-drawer/close" to sesionJson("srv-1"),
                "/cash-drawer/open" to sesionJson("srv-2", openedAt = haceMinutos(1)),
                capturadas = llamadas,
            ),
            pendingCashSales = porSubir,
            conectividad = conectividadDePrueba(hayRed = true),
            secureStorage = almacen.st,
        )

        /** La cajera registra una transferencia y sigue en esa pantalla: su envío va en camino. */
        suspend fun registraTransferencia(caja: String? = "srv-1") = cobros.reservarCobro(
            CreateOrderRequest(emptyList(), subtotal = 10_000, total = 10_000, paymentMethod = "CASH"), "staff-1", null, null, null,
            idempotencyKey = "transferencia-1", manualMethod = ManualPaymentMethod.TRANSFER, venueId = VENUE_ID, cajaDelCobro = caja,
        )

        /** Lo que le llegó al SERVIDOR de la caja, en orden. */
        fun salieron() = llamadas.map { it.path.substringAfterLast('/') }.filter { it == "open" || it == "close" }
    }

    /** Un cobro apartado que nadie resolvió, con la captura que deja `reservarCobro` (la marca va también en «Ya pagó de otra forma»). */
    private fun aMedias(
        id: String,
        method: String = "CASH",
        tipoDelNegocio: String? = null,
        seDaPorCobrado: Boolean? = true,
        caja: String? = "srv-1",
    ) = cobroEncolado(id, 10_000, method = method, syncStatus = "EN_VUELO").copy(
        cashDrawerSessionId = caja,
        cajaDelCobro = "PRINCIPAL",
        tenderTypeId = tipoDelNegocio,
        q15CaptureJson = ConciliacionDelCobro.guardarCaptura(
            CapturaDelCobro(VENUE_ID, id, amountCents = 10_000, tipCents = 0, method = method, daPorCobradaAlAbandonar = seDaPorCobrado),
        ),
    )

    private suspend fun revisa(caso: String, cobro: PendingPaymentEntity, espera: Boolean) {
        val aparato = Aparato(cobro)
        aparato.caja.reproducirPendientes()
        assertEquals("$caso: ¿sale el cierre?", if (espera) emptyList() else listOf("close"), aparato.salieron())
        assertEquals("$caso: lo que dice la banda", if (espera) 1 else 0, aparato.caja.cierreEsperaVentas.value)
        assertEquals("$caso: lo que frena «Cambiar usuario»", if (espera) 1 else 0, aparato.caja.movimientosSinSubir(VENUE_ID))
        assertEquals("$caso: el cobro no se toca", mapOf(cobro.id to cobro), aparato.tabla)
    }

    @Test
    fun `P1 el cierre no espera a un cobro que solo resuelve una persona`() = runTest {
        revisa("transferencia rechazada o a medias", aMedias("a", method = "BANK_TRANSFER"), espera = false)
        revisa("forma de pago del negocio (vale)", aMedias("b", tipoDelNegocio = "tender-vale"), espera = false)
        revisa("efectivo que pide la aprobación de un encargado", aMedias("c", seDaPorCobrado = null), espera = false)
        revisa("fila de la app de antes, sin captura", aMedias("d").copy(q15CaptureJson = null), espera = false)
        revisa("transferencia de antes de abrir", aMedias("e", method = "BANK_TRANSFER", caja = null), espera = false)
    }

    @Test
    fun `P1 el cierre sigue esperando a las ventas que suben solas`() = runTest {
        revisa("efectivo a medias: se da por cobrado y sube", aMedias("a"), espera = true)
        revisa("efectivo a medias de antes de abrir", aMedias("b", caja = null), espera = true)
        revisa("transferencia sin red, en la cola", aMedias("c", method = "BANK_TRANSFER").copy(syncStatus = "PENDING"), espera = true)
    }

    /** La otra cola: un cobro de Mesas retenido con motivo tampoco sale solo (`SyncOutbox` corta antes de él). */
    @Test
    fun `P1 un cobro de Mesas retenido con motivo no detiene el cierre y uno normal si`() = runTest {
        fun deMesas(motivo: String?) = listOf(
            SyncIntentPayload("""{"orderId":"o-1","amountCents":10000,"tipCents":0,"cashDrawerSessionId":"srv-1"}""", haceMinutos(5), "pay-1", motivo),
        )
        val retenido = Aparato(deMesas = deMesas(ConciliacionDelCobro.CAPTURA_SIN_EVIDENCIA))
        retenido.caja.reproducirPendientes()
        assertEquals(listOf("close"), retenido.salieron())

        val normal = Aparato(deMesas = deMesas(motivo = null))
        normal.caja.reproducirPendientes()
        assertEquals(emptyList<String>(), normal.salieron())
        assertEquals(1, normal.caja.cierreEsperaVentas.value)
    }

    /** Mientras la cajera sigue en ese cobro, todavía puede entrar (o pasar a la cola sin red): el cierre lo espera. */
    @Test
    fun `P1 el cobro de un flujo vivo detiene el cierre hasta que la app lo suelta`() = runTest {
        val aparato = Aparato()
        aparato.registraTransferencia()

        aparato.caja.reproducirPendientes()
        assertEquals("el cobro va en camino", emptyList<String>(), aparato.salieron())

        aparato.cobros.olvidarReservaEnMemoria("transferencia-1") // el SERVIDOR lo rechazó: queda para una persona
        aparato.caja.reproducirPendientes()
        assertEquals(listOf("close"), aparato.salieron())
    }

    /** El envío falla JUSTO mientras el cierre hace su cuenta: pasa a la cola y la pantalla lo suelta. Esa venta sube sola, así que cuenta. */
    @Test
    fun `P1 un envio que falla a media cuenta sigue deteniendo el cierre`() = runTest {
        fun Aparato.elEnvioFalla() {
            trasLeerLaTabla = {
                tabla["transferencia-1"] = tabla.getValue("transferencia-1").copy(syncStatus = "PENDING")
                cobros.olvidarReservaEnMemoria("transferencia-1")
            }
        }
        val conCaja = Aparato().apply { registraTransferencia(); elEnvioFalla() }
        assertEquals(listOf("srv-1"), conCaja.porSubir.cajasDeCobrosPorSubir(VENUE_ID))

        val deAntesDeAbrir = Aparato().apply { registraTransferencia(caja = null); elEnvioFalla() }
        assertEquals(1, deAntesDeAbrir.porSubir.cobrosSinCajaPorSubir(VENUE_ID, "PRINCIPAL", hastaMillis = Long.MAX_VALUE))
    }

    /** La caja del turno siguiente tampoco se queda detrás del cierre: antes sus ventas con tarjeta caían en el corte anterior. */
    @Test
    fun `P1 la apertura de la caja siguiente sale en la misma vuelta`() = runTest {
        val apertura = """{"kind":"OPEN","sessionId":"prov-2","amountCents":50000,"localId":"abrir-2","at":${haceMinutos(1)}}"""
        val aparato = Aparato(aMedias("a", method = "BANK_TRANSFER"), cola = "$CIERRE,$apertura")

        aparato.caja.reproducirPendientes()

        assertEquals(listOf("close", "open"), aparato.salieron())
    }

    private companion object {
        val CIERRE = """{"kind":"CLOSE","sessionId":"srv-1","amountCents":25000,"localId":"cerrar-1","at":${haceMinutos(2)}}"""
    }
}
