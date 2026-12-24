package com.avoqado.pos.onlineorders

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.kds.data.AvisosDeReparto
import com.avoqado.pos.kds.data.ImpresionDeComandasDeReparto
import com.avoqado.pos.kds.domain.KDSOrder
import com.avoqado.pos.kds.domain.KDSOrderItem
import com.avoqado.pos.kds.domain.KDSOrderStatus
import com.avoqado.pos.kds.data.KDSRepository
import com.avoqado.pos.onlineorders.data.ImpresionDePedidoEnLinea
import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.onlineorders.data.ResultadoImpresion
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.OnlineOrderItem
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.onlineorders.domain.ReclamoDeImpresion
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.ReintentoDeComanda
import com.avoqado.pos.printing.data.model.KitchenTicketData
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.PrinterInfo
import com.avoqado.pos.printing.routing.StationInfo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.time.Instant
import javax.inject.Provider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * hz:d97109a2:D7: un negocio SIN estaciones de cocina y con dos impresoras de cocina en la caja (Cocina y Barra). Los pedidos en línea y
 * de reparto salen UNA vez en cada una. Todo es de verdad menos el SERVIDOR y las impresoras: el papel se cuenta en [papel].
 */
class PedidoEnDosImpresorasTest {

    private val repo = mockk<OnlineOrdersRepository>()
    private val impresoras = mockk<PrinterService>(relaxed = true)
    private val configuracion = mockk<PrintConfigRepository>(relaxed = true)
    private val sesion = mockk<SecureStorage>()
    private val papel = mutableListOf<String>()
    private val apagadas = mutableSetOf<String>()
    private var alImprimir: suspend (String) -> Unit = {}

    private lateinit var despachador: ComandaDispatcher
    private lateinit var enLinea: ImpresionDePedidoEnLinea

    private fun impresora(nombre: String) = SavedPrinter(
        id = nombre, name = nombre, connectionType = "wifi", address = "10.0.0.9", port = 9100,
        roles = listOf(PrinterRole.KITCHEN.value), autoPrintKitchenTickets = true,
    )

    private fun conImpresoras(vararg nombres: String) {
        val lista = nombres.map(::impresora)
        every { impresoras.savedPrinters } returns MutableStateFlow(lista)
        every { impresoras.getPrinters(PrinterRole.KITCHEN) } returns lista
        every { impresoras.getDefaultPrinter(PrinterRole.KITCHEN) } returns lista.firstOrNull()
    }

    private fun conConfig(config: PrintConfig) {
        every { configuracion.getCurrentConfig() } returns config
        coEvery { configuracion.savedConfig("v1") } returns config
    }

    @Before
    fun armar() {
        every { sesion.venueId } returns "v1"
        conImpresoras("Cocina", "Barra")
        conConfig(PrintConfig())
        coEvery { impresoras.printKitchenTicket(any(), any()) } coAnswers {
            val nombre = secondArg<SavedPrinter>().name
            alImprimir(nombre)
            if (nombre in apagadas) throw IOException("no contesta")
            val arriba = firstArg<KitchenTicketData>().encabezado.orEmpty()
            papel += nombre + (if (arriba.any { "POSIBLE REPETIDA" in it }) " (repetida)" else "") + if (arriba.any { "REIMPRESIÓN" in it }) " (reimpresión)" else ""
        }
        coEvery { repo.reclamarComanda(any(), any()) } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint(any(), any()) } returns true
        despachador = ComandaDispatcher(
            configuracion, ReintentoDeComanda(ComandaPrinter(impresoras), esperar = {}, reporteDeComandas = mockk(relaxed = true)), impresoras,
        )
        enLinea = ImpresionDePedidoEnLinea(repo, despachador, impresoras, configuracion, sesion)
    }

    private fun pedido(id: String = "p1", folio: String = "W-17") = OnlineOrder(
        orderId = id, onlineOrderId = "o-$id", orderNumber = folio, status = OnlineOrderStatus.ACCEPTED,
        paymentMode = "PAY_AT_PICKUP", paymentStatus = "PENDING", customerName = "Ana", customerPhone = null, note = null,
        createdAt = Instant.parse("2026-12-15T10:00:00Z"), acceptDeadlineAt = null, estimatedReadyAt = null,
        totalCents = 20000, remainingCents = 20000, needsPrint = true,
        items = listOf(OnlineOrderItem("prod-1", "cat-1", "Taco", 2, null, emptyList())),
    )

    /** Cocina imprime y Barra no contesta; el pedido queda confirmado. */
    private suspend fun faltaBarra(pedido: OnlineOrder = pedido()) {
        apagadas += "Barra"
        assertEquals(ResultadoImpresion.Parcial(listOf("Barra")), enLinea.imprimirSiToca(pedido, "dev-1"))
    }

    /** Lo que dice la franja: folio -> impresoras. */
    private fun avisos() = enLinea.incompletas.value.map { it.pedido.orderNumber to it.faltan }

    @Test
    fun `D7 el pedido en linea sale una vez en cada impresora de cocina y se confirma`() = runTest {
        assertEquals(ResultadoImpresion.Impresa, enLinea.imprimirSiToca(pedido(), "dev-1"))
        assertEquals(listOf("Cocina", "Barra"), papel)
        assertTrue(avisos().isEmpty())
        coVerify(exactly = 1) { repo.confirmPrint("p1", "dev-1") }
    }

    @Test
    fun `D7 si falla Barra se confirma y el aviso dice folio e impresora, y Reimprimir saca el pedido marcado en las dos`() = runTest {
        faltaBarra()
        assertEquals(listOf("Cocina"), papel)
        coVerify(exactly = 1) { repo.confirmPrint("p1", "dev-1") }
        assertEquals(listOf("W-17" to listOf("Barra")), avisos())

        enLinea.reimprimir(enLinea.incompletas.value.single())
        assertEquals("sigue apagada: el aviso se queda", listOf("W-17" to listOf("Barra")), avisos())

        papel.clear()
        apagadas.clear()
        assertEquals(ResultadoImpresion.Impresa, enLinea.reimprimir(enLinea.incompletas.value.single()))
        assertEquals(listOf("Cocina (reimpresión)", "Barra (reimpresión)"), papel)
        assertTrue(avisos().isEmpty())
        coVerify(exactly = 1) { repo.confirmPrint(any(), any()) }
    }

    @Test
    fun `D7 si al reimprimir sale Barra y ahora falla Cocina, el aviso y la bandeja dicen Cocina`() = runTest {
        faltaBarra()
        apagadas.clear()
        apagadas += "Cocina"
        assertEquals(ResultadoImpresion.Parcial(listOf("Cocina")), enLinea.reimprimir(pedido()))
        assertEquals(listOf("Cocina", "Barra (reimpresión)"), papel)
        assertEquals(listOf("W-17" to listOf("Cocina")), avisos())
    }

    @Test
    fun `P1 D7 si la confirmacion se pierde y el pedido se repite hay UN aviso, y se quita al salir completo`() = runTest {
        coEvery { repo.confirmPrint(any(), any()) } returns null
        faltaBarra()
        coEvery { repo.reclamarComanda(any(), any()) } returns ReclamoDeImpresion(true, posibleRepetida = true)
        enLinea.imprimirSiToca(pedido(), "dev-1")
        assertEquals(listOf("W-17" to listOf("Barra")), avisos())
        enLinea.confirmarLoQueYaSalio("dev-1")
        coVerify(exactly = 2) { repo.confirmPrint(any(), any()) } // las dos de arriba: a medias no cuenta como que ya salió
        apagadas.clear()
        enLinea.imprimirSiToca(pedido(), "dev-1")
        assertTrue(avisos().isEmpty())
        assertEquals(listOf("Cocina", "Cocina (repetida)", "Cocina (repetida)", "Barra (repetida)"), papel)
    }

    @Test
    fun `P1 D7 con dos pedidos, Reimprimir y Entendido solo tocan el suyo`() = runTest {
        faltaBarra()
        faltaBarra(pedido("p2", "W-18"))
        assertEquals(listOf("W-17", "W-18"), avisos().map { it.first })
        enLinea.entendido("p1")
        assertEquals(listOf("W-18"), avisos().map { it.first })
        faltaBarra()
        apagadas.clear()
        enLinea.reimprimir(enLinea.incompletas.value.first { it.pedido.orderId == "p2" })
        assertEquals(listOf("W-17"), avisos().map { it.first })
    }

    @Test
    fun `P1 D7 el aviso de otra sucursal no imprime aqui y se va al cambiar`() = runTest {
        faltaBarra()
        val aviso = enLinea.incompletas.value.single()
        apagadas.clear()
        papel.clear()
        every { sesion.venueId } returns "v2"
        assertEquals(ResultadoImpresion.NoSalio, enLinea.reimprimir(aviso))
        assertTrue(papel.isEmpty())
        enLinea.retirarAvisosDeOtrasSucursales("v1")
        assertEquals(1, avisos().size)
        enLinea.retirarAvisosDeOtrasSucursales("v2")
        assertTrue(avisos().isEmpty())
    }

    @Test
    fun `P1 D7 si cambian de sucursal mientras Barra no contesta, el aviso no aparece alla`() = runTest {
        apagadas += "Barra"
        alImprimir = { if (it == "Barra") every { sesion.venueId } returns "v2" }
        enLinea.imprimirSiToca(pedido(), "dev-1")
        assertTrue("la franja sólo pinta los de aquí", enLinea.incompletas.value.none(enLinea::esDeAqui))
    }

    @Test
    fun `P1 D7 Reimprimir del aviso espera a que termine la confirmacion lenta en vez de ignorar el toque`() = runTest {
        val confirmacion = CompletableDeferred<Boolean>()
        coEvery { repo.confirmPrint(any(), any()) } coAnswers { confirmacion.await() }
        apagadas += "Barra"
        val primera = async { enLinea.imprimirSiToca(pedido(), "dev-1") }
        testScheduler.runCurrent()
        apagadas.clear()
        val toque = async { enLinea.reimprimir(enLinea.incompletas.value.single()) }
        testScheduler.advanceTimeBy(5_000)
        assertEquals(listOf("Cocina"), papel)
        confirmacion.complete(true)
        assertEquals(ResultadoImpresion.Parcial(listOf("Barra")), primera.await())
        assertEquals(ResultadoImpresion.Impresa, toque.await())
        assertEquals(listOf("Cocina", "Cocina (reimpresión)", "Barra (reimpresión)"), papel)
    }

    @Test
    fun `D7 si no contesta ninguna no se confirma ni hay aviso de impresora, como hasta hoy`() = runTest {
        apagadas += listOf("Cocina", "Barra")
        assertEquals(ResultadoImpresion.NoSalio, enLinea.imprimirSiToca(pedido(), "dev-1"))
        assertTrue(avisos().isEmpty())
        coVerify(exactly = 0) { repo.confirmPrint(any(), any()) }
    }

    /** hz:a5bfc2b4:D1: salió a medias: el aviso de la impresora que faltó es el de siempre, y lo quita el papel o una persona, no la lista. */
    @Test
    fun `P1 el que se adelanto aqui y salio solo en Cocina conserva el aviso de Barra`() = runTest {
        enLinea.adelantadoAqui(pedido())
        faltaBarra()
        enLinea.revisarAdelantados(setOf("p1"))
        enLinea.revisarAdelantados(emptySet())
        assertEquals(listOf("W-17" to listOf("Barra")), avisos())

        // No salió en ninguna: el aviso de que no salió nada, que hasta ahora no existía.
        apagadas += "Cocina"
        enLinea.adelantadoAqui(pedido("p2", "W-18"))
        assertEquals(ResultadoImpresion.NoSalio, enLinea.imprimirSiToca(pedido("p2", "W-18"), "dev-1"))
        assertEquals(listOf("W-17" to listOf("Barra"), "W-18" to emptyList()), avisos())
    }

    @Test
    fun `D7 con una sola impresora no cambia nada`() = runTest {
        conImpresoras("Cocina")
        assertEquals(ResultadoImpresion.Impresa, enLinea.imprimirSiToca(pedido(), "dev-1"))
        assertEquals(listOf("Cocina"), papel)
    }

    @Test
    fun `D7 con estaciones no cambia nada, lo parcial no se confirma ni avisa`() = runTest {
        conConfig(
            PrintConfig(
                printers = listOf(PrinterInfo("pr", "Plancha", "NETWORK", "10.0.0.5:9100")),
                stations = listOf(StationInfo("st", "Plancha", printerId = "pr", copies = 2, isDefault = true)),
                defaultStationId = "st",
            ),
        )
        var hojas = 0
        alImprimir = { if (++hojas == 2) throw IOException("sin papel en la segunda copia") }
        assertEquals(ResultadoImpresion.NoSalio, enLinea.imprimirSiToca(pedido(), "dev-1"))
        assertEquals("sólo en la de su estación", 1, papel.size)
        assertTrue(avisos().isEmpty())
        coVerify(exactly = 0) { repo.confirmPrint(any(), any()) }
    }

    // MARK: - Uber y Rappi

    private fun reparto(avisos: AvisosDeReparto, kds: KDSRepository): ImpresionDeComandasDeReparto {
        every { kds.venueIdActual() } returns "v1"
        coEvery { kds.reclamarImpresion(any(), any()) } returns true
        val cola = mockk<SyncOutbox>(relaxed = true)
        every { cola.deviceId } returns "dev-1"
        return ImpresionDeComandasDeReparto(kds, despachador, configuracion, Provider { cola }, avisos)
    }

    private val deUber = KDSOrder(
        id = "k1", orderId = "o-k1", orderNumber = "U-9", orderType = "Delivery", needsPrint = true, needsAcceptance = false,
        items = listOf(KDSOrderItem(id = "i1", productName = "Taco", quantity = 1)), createdAt = 1_000, status = KDSOrderStatus.NEW,
    )

    @Test
    fun `P1 D7 reparto sale en las dos, lo parcial se confirma y Reimprimir manda solo la que falto`() = runTest {
        val avisos = AvisosDeReparto()
        val kds = mockk<KDSRepository>(relaxed = true)
        val reparto = reparto(avisos, kds)
        reparto.imprimirPendientes(listOf(deUber))
        assertEquals(listOf("Cocina", "Barra"), papel)

        papel.clear()
        apagadas += "Barra"
        reparto.imprimirPendientes(listOf(deUber.copy(id = "k2")))
        assertEquals(listOf("Cocina"), papel)
        coVerify(exactly = 1) { kds.marcarImpresion("k2", "dev-1", "confirm-print") }
        apagadas.clear()
        // Sólo la persona, y sólo lo que faltó.
        val quedo = reparto.reimprimirLoQueFalto("k2")
        assertEquals(listOf("Cocina", "Barra"), papel)
        assertTrue(quedo!!.faltaron.isEmpty())
    }
}
