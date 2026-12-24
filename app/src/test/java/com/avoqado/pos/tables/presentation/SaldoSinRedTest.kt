package com.avoqado.pos.tables.presentation

import android.content.Context
import com.avoqado.pos.core.data.local.database.FilaSinResolver
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.sync.FilaDeLaOrden
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.tables.data.ServiceChargeOption
import com.avoqado.pos.tables.data.TableSession
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** D5 · B2a: la función pura del saldo de una mesa abierta sin internet, su lectura de la cola y la cerca de la sesión. */
class SaldoSinRedTest {
    private fun item(cents: Int, cantidad: Int = 1, extra: Int = 0) = CartItem(type = CartItemType.CustomAmount, name = "Artículo",
        unitPrice = cents, quantity = cantidad, selectedModifiers = if (extra > 0) listOf(SelectedModifier("g", "Opciones", "m", "Extra", extra)) else emptyList())
    private fun fila(id: String, tipo: String, estado: String = "PENDING", importe: Int? = null) = FilaDeLaOrden(id, tipo, estado, importe)
    private val abierta = fila("open", "OPEN_TABLE")

    @Test fun `rondas en la cola menos el efectivo en la cola`() {
        val saldo = saldoDeMesaProvisional(mapOf("r1" to listOf(item(5000, 2, 500)), "r2" to listOf(item(2000))),
            listOf(abierta, fila("r1", "ADD_ITEMS"), fila("r2", "ADD_ITEMS", "HELD"), fila("c1", "PAY_CASH", importe = 3000)))
        assertEquals(SaldoSinRed.Conocido(13000, 3000, hayCobro = true), saldo)
    }

    @Test fun `abono y resto restan los dos`() {
        val saldo = saldoDeMesaProvisional(mapOf("r1" to listOf(item(10000))),
            listOf(abierta, fila("r1", "ADD_ITEMS"), fila("c1", "PAY_CASH", importe = 4000), fila("c2", "PAY_CASH", importe = 6000)))
        assertEquals(SaldoSinRed.Conocido(10000, 10000, hayCobro = true), saldo)
        assertEquals(0, (saldo as SaldoSinRed.Conocido).porPagarCents)
    }

    @Test fun `cortesia vale cero y una mesa sin rondas vale cero`() {
        val gratis = item(2000).apply { isCortesia = true }
        assertEquals(SaldoSinRed.Conocido(0, 0, hayCobro = false), saldoDeMesaProvisional(mapOf("r1" to listOf(gratis)), listOf(abierta, fila("r1", "ADD_ITEMS"))))
        assertEquals(SaldoSinRed.Conocido(0, 0, hayCobro = true), saldoDeMesaProvisional(mapOf("r1" to listOf(gratis)),
            listOf(abierta, fila("r1", "ADD_ITEMS"), fila("c1", "PAY_CASH", importe = 0))))
        assertEquals(SaldoSinRed.Conocido(0, 0, hayCobro = false), saldoDeMesaProvisional(emptyMap(), listOf(abierta)))
    }

    @Test fun `rechazo u otro cambio sin red deja la mesa en gris`() {
        for (otra in listOf(fila("x", "ADD_ITEMS", "REJECTED"), fila("x", "PAY_CASH", "REJECTED", 100), fila("x", "APPLY_DISCOUNT"),
            fila("x", "SPLIT_ORDER"), fila("x", "MERGE_ORDERS"), fila("x", "MOVE_ORDER"), fila("x", "CANCEL_ORDER"), fila("x", "COMP_ORDER"))) {
            val rondas = if (otra.id == "x" && otra.tipo == "ADD_ITEMS") mapOf("x" to listOf(item(100))) else emptyMap()
            val motivo = when {
                otra.estado == "REJECTED" -> motivoDeRechazo(otra.tipo == "PAY_CASH")
                otra.tipo == "SPLIT_ORDER" -> SEPARADA_POR_CONFIRMAR // hz:14c40593:D4: sin sus importes no se sabe cuánto quedó
                else -> CAMBIOS_SIN_SINCRONIZAR
            }
            assertEquals(otra.toString(), SaldoSinRed.EnGris(motivo), saldoDeMesaProvisional(rondas, listOf(abierta, otra)))
        }
    }

    @Test fun `sin su apertura en la cola la mesa espera al internet`() {
        assertEquals(SaldoSinRed.EnGris(SALDO_NO_RECUPERADO),
            saldoDeMesaProvisional(mapOf("r1" to listOf(item(100))), listOf(fila("r1", "ADD_ITEMS"))))
    }

    @Test fun `ronda en la cola sin borrador no se adivina`() {
        assertEquals(SaldoSinRed.EnGris(SALDO_NO_RECUPERADO),
            saldoDeMesaProvisional(mapOf("r1" to listOf(item(100))), listOf(abierta, fila("r1", "ADD_ITEMS"), fila("r2", "ADD_ITEMS"))))
    }

    @Test fun `borrador sin fila espera a que se vuelva a encolar`() {
        assertEquals(SaldoSinRed.EnGris(CUENTA_SE_ACTUALIZA),
            saldoDeMesaProvisional(mapOf("r1" to listOf(item(100)), "r2" to listOf(item(200))), listOf(abierta, fila("r1", "ADD_ITEMS"))))
    }

    @Test fun `importe que no cabe o efectivo ilegible no se convierte en un numero`() {
        val grande = Int.MAX_VALUE / 2 + 1
        assertEquals(SaldoSinRed.EnGris(SALDO_NO_RECUPERADO), saldoDeMesaProvisional(mapOf("r1" to listOf(item(grande)), "r2" to listOf(item(grande))),
            listOf(abierta, fila("r1", "ADD_ITEMS"), fila("r2", "ADD_ITEMS"))))
        assertEquals(SaldoSinRed.EnGris(SALDO_NO_RECUPERADO), saldoDeMesaProvisional(emptyMap(),
            listOf(abierta, fila("c1", "PAY_CASH", importe = Int.MAX_VALUE), fila("c2", "PAY_CASH", importe = 1))))
        assertEquals(SaldoSinRed.EnGris(SALDO_NO_RECUPERADO), saldoDeMesaProvisional(emptyMap(), listOf(abierta, fila("c1", "PAY_CASH"))))
        assertEquals(SaldoSinRed.EnGris(SALDO_NO_RECUPERADO), saldoDeMesaProvisional(emptyMap(), listOf(abierta, fila("c1", "PAY_CASH", importe = -1))))
    }

    // MARK: - hz:28d26371:D2 · Un cobro por servicio puesto a mano sin internet

    private fun cobro(id: String, valor: Double, tipo: String = "PERCENTAGE") = ServiceChargeOption(id, "Servicio", tipo, valor)
    private fun filaDeCobro(id: String, cobro: ServiceChargeOption?, seq: Long = 5, estado: String = "PENDING") =
        FilaDeLaOrden(id, "APPLY_SERVICE_CHARGE", estado, null, seq, cobro = cobro)
    private fun ronda(id: String, seq: Long) = FilaDeLaOrden(id, "ADD_ITEMS", "PENDING", null, seq)
    private fun efectivo(cents: Int, seq: Long) = FilaDeLaOrden("c$seq", "PAY_CASH", "PENDING", cents, seq)

    @Test fun `el porcentaje va sobre todas las rondas, tambien la que se mando despues del cobro`() {
        val rondas = mapOf("r1" to listOf(item(10000)), "r2" to listOf(item(5000)))
        val saldo = saldoDeMesaProvisional(rondas, listOf(abierta, ronda("r1", 2), filaDeCobro("s", cobro("diez", 10.0), 3), ronda("r2", 4)))
        assertEquals(SaldoSinRed.Conocido(16500, 0, hayCobro = false, cargosCents = 1500), saldo)
    }

    @Test fun `un fijo suma lo suyo aunque la mesa no tenga productos, y se cobra completo o con abonos`() {
        val descorche = filaDeCobro("s", cobro("descorche", 150.0, "FIXED_AMOUNT"), 2)
        assertEquals(SaldoSinRed.Conocido(15000, 0, hayCobro = false, cargosCents = 15000), saldoDeMesaProvisional(emptyMap(), listOf(abierta, descorche)))
        val conAbono = saldoDeMesaProvisional(emptyMap(), listOf(abierta, descorche, efectivo(5000, 3)))
        assertEquals(SaldoSinRed.Conocido(15000, 5000, hayCobro = true, cargosCents = 15000), conAbono)
        assertEquals(10000, (conAbono as SaldoSinRed.Conocido).porPagarCents)
    }

    @Test fun `cada cobro se redondea aparte como en el SERVIDOR, y el mismo repetido cuenta una vez`() {
        // 12.5 % de $100.20 son $12.525: la mitad sube. Juntos darían $25.05.
        val rondas = mapOf("r1" to listOf(item(10020)))
        val base = listOf(abierta, ronda("r1", 2), filaDeCobro("s1", cobro("a", 12.5), 3), filaDeCobro("s2", cobro("b", 12.5), 4))
        assertEquals(SaldoSinRed.Conocido(10020 + 1253 * 2, 0, hayCobro = false, cargosCents = 1253 * 2), saldoDeMesaProvisional(rondas, base))
        assertEquals(SaldoSinRed.Conocido(10020 + 1253 * 2, 0, hayCobro = false, cargosCents = 1253 * 2),
            saldoDeMesaProvisional(rondas, base + filaDeCobro("s3", cobro("a", 12.5), 5)))
    }

    @Test fun `un cobro que no dice cuanto vale, o detras de un abono, deja la mesa en gris`() {
        val rondas = mapOf("r1" to listOf(item(10000)))
        val gris = SaldoSinRed.EnGris(CAMBIOS_SIN_SINCRONIZAR)
        // Lo encoló una versión anterior: sin su valor no se adivina.
        assertEquals(gris, saldoDeMesaProvisional(rondas, listOf(abierta, ronda("r1", 2), filaDeCobro("s", null, 3))))
        // Con el abono antes, el SERVIDOR lo rechaza al subir.
        assertEquals(gris, saldoDeMesaProvisional(rondas, listOf(abierta, ronda("r1", 2), efectivo(4000, 3), filaDeCobro("s", cobro("a", 10.0), 4))))
    }

    @Test fun `un cobro junto a una separacion sigue en gris`() {
        val separada = FilaDeLaOrden("x", "SPLIT_ORDER", "PENDING", 4000, 3, cuentaSeparada = "L-2", restoCents = 6000, sinAjustes = true)
        assertEquals(SaldoSinRed.EnGris(CAMBIOS_SIN_SINCRONIZAR), saldoDeMesaProvisional(mapOf("r1" to listOf(item(10000))),
            listOf(abierta, ronda("r1", 2), separada, filaDeCobro("s", cobro("a", 10.0), 4)), setOf("L-1"), 6000))
    }

    @Test fun `un cobro rechazado, negativo o que no cabe no se convierte en un numero`() {
        val rondas = mapOf("r1" to listOf(item(10000)))
        fun con(fila: FilaDeLaOrden) = saldoDeMesaProvisional(rondas, listOf(abierta, ronda("r1", 2), fila))
        assertEquals(SaldoSinRed.EnGris(MESA_CAMBIO_RECHAZADO), con(filaDeCobro("s", cobro("a", 10.0), 3, "REJECTED")))
        assertEquals(SaldoSinRed.EnGris(SALDO_NO_RECUPERADO), con(filaDeCobro("s", cobro("a", -10.0), 3)))
        assertEquals(SaldoSinRed.EnGris(SALDO_NO_RECUPERADO), con(filaDeCobro("s", cobro("a", 99_999_999.0, "FIXED_AMOUNT"), 3)))
    }

    @Test fun `la cola dice cuanto vale el cobro que el MESERO vio, y sin eso no lo inventa`() = runTest {
        val dao = mockk<SyncIntentDao>(relaxed = true)
        coEvery { dao.filasSinResolver("v1") } returns listOf(
            FilaSinResolver("s1", "APPLY_SERVICE_CHARGE", "PENDING",
                """{"localOrderId":"L-1","serviceChargeId":"a","cobro":{"id":"a","name":"Servicio","type":"PERCENTAGE","value":12.5}}"""),
            FilaSinResolver("s2", "APPLY_SERVICE_CHARGE", "PENDING", """{"localOrderId":"L-1","serviceChargeId":"b"}"""),
            FilaSinResolver("s3", "APPLY_SERVICE_CHARGE", "PENDING", """{"localOrderId":"L-1","serviceChargeId":"c","cobro":{"id":"c","type":"PERCENTAGE"}}"""),
        )
        assertEquals(listOf(ServiceChargeOption("a", "Servicio", "PERCENTAGE", 12.5), null, null),
            outbox(dao).filasSinResolverDeLaOrden("v1", setOf("L-1")).map { it.cobro })
    }

    // MARK: - La lectura de la cola (SyncOutbox) y la cerca de la sesión

    private fun outbox(dao: SyncIntentDao) = SyncOutbox(dao, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        mockk(relaxed = true), mockk<Context>(relaxed = true), mockk(relaxed = true))

    @Test fun `la cola da sus filas de la orden con id y el importe del efectivo`() = runTest {
        val dao = mockk<SyncIntentDao>(relaxed = true)
        coEvery { dao.filasSinResolver("v1") } returns listOf(
            FilaSinResolver("open", "OPEN_TABLE", "PENDING", """{"tableId":"t1","localOrderId":"L-1"}"""),
            FilaSinResolver("r1", "ADD_ITEMS", "PENDING", """{"localOrderId":"L-1","items":[]}"""),
            FilaSinResolver("c1", "PAY_CASH", "PENDING", """{"localOrderId":"L-1","amountCents":5000,"tipCents":500}"""),
            FilaSinResolver("otra", "PAY_CASH", "PENDING", """{"orderId":"o-otra","amountCents":9900}"""),
            FilaSinResolver("libera", "CLEAR_TABLE", "PENDING", """{"tableId":"t1"}"""),
        )
        assertEquals(listOf(FilaDeLaOrden("open", "OPEN_TABLE", "PENDING", null), FilaDeLaOrden("r1", "ADD_ITEMS", "PENDING", null),
            FilaDeLaOrden("c1", "PAY_CASH", "PENDING", 5000)), outbox(dao).filasSinResolverDeLaOrden("v1", setOf("L-1")))
    }

    @Test fun `D75 liberar la mesa que nombra su cuenta no es fila de la orden`() = runTest {
        val dao = mockk<SyncIntentDao>(relaxed = true)
        coEvery { dao.filasSinResolver("v1") } returns listOf(
            FilaSinResolver("c1", "PAY_CASH", "PENDING", """{"localOrderId":"L-1","amountCents":5000}"""),
            FilaSinResolver("libera", "CLEAR_TABLE", "PENDING", """{"tableId":"t1","localOrderId":"L-1"}"""),
        )
        assertEquals(listOf(FilaDeLaOrden("c1", "PAY_CASH", "PENDING", 5000)), outbox(dao).filasSinResolverDeLaOrden("v1", setOf("L-1")))
    }

    @Test fun `efectivo ilegible en la cola falla en vez de leerse como cero`() = runTest {
        val dao = mockk<SyncIntentDao>(relaxed = true)
        coEvery { dao.filasSinResolver("v1") } returns listOf(FilaSinResolver("c1", "PAY_CASH", "PENDING", """{"localOrderId":"L-1","amountCents":"5000"}"""))
        assertTrue(runCatching { outbox(dao).filasSinResolverDeLaOrden("v1", setOf("L-1")) }.isFailure)
    }

    @Test fun `la sesion sólo guarda el saldo de disco si nada cambio mientras se leia`() {
        val session = TableSession()
        val abiertaSinRed = TableSession.Active("t1", "5", null, "L-1", "LOCAL", 1, 0, TableSession.Mode.ORDERING, isProvisional = true,
            saldoSinRedConocido = false)
        session.start(abiertaSinRed, "v1")
        val revision = session.revisionActual()
        session.sumarRondaSinRed(0) // otra escritura de la sesión durante la lectura
        assertFalse(session.rehidratarSaldoSinRed("v1", session.current()!!, revision, 3000))
        assertFalse(session.current()!!.saldoSinRedConocido)
        assertFalse(session.rehidratarSaldoSinRed("otra", session.current()!!, session.revisionActual(), 3000))
        assertTrue(session.rehidratarSaldoSinRed("v1", session.current()!!, session.revisionActual(), 3000))
        assertEquals(3000, session.current()!!.valorRondasSinRedCents); assertTrue(session.current()!!.saldoSinRedConocido)
        // Ya conocida: lo de disco manda sobre lo de memoria (Codex b2a-r2).
        assertTrue(session.rehidratarSaldoSinRed("v1", session.current()!!, session.revisionActual(), 1))
        assertEquals(1, session.current()!!.valorRondasSinRedCents)
    }

    /** D68 #6: «Libera la mesa» sólo si el plano no la trae ya libre; sin plano o provisional, el texto de siempre. */
    @Test fun `D68 cuenta pagada con la mesa ya libre no pide liberarla`() {
        val libre = com.avoqado.pos.tables.data.DiningTable(id = "m1", number = "1")
        val ocupada = libre.copy(openOrders = listOf(com.avoqado.pos.tables.data.OpenCheckSummary(id = "o1")))
        assertEquals(CUENTA_PAGADA_MESA_LIBRE, textoDeCuentaYaPagada(libre, provisional = false))
        assertEquals(CUENTA_PAGADA_LIBERA_LA_MESA, textoDeCuentaYaPagada(ocupada, provisional = false))
        assertEquals(CUENTA_PAGADA_LIBERA_LA_MESA, textoDeCuentaYaPagada(null, provisional = false))
        assertEquals(CUENTA_PAGADA_LIBERA_LA_MESA, textoDeCuentaYaPagada(libre, provisional = true))
    }
}
