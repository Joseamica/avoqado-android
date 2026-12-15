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
import com.avoqado.pos.printing.data.AlmacenDeTexto
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.ReintentoDeComanda
import com.avoqado.pos.printing.data.ReplayDeComandasPendientes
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    private val disco = object : AlmacenDeTexto {
        var texto: String? = null
        override fun leer() = texto
        override fun escribir(texto: String): Boolean { this.texto = texto; return true }
        override fun borrar() { texto = null }
    }
    private val libreta = ComandasPendientesStore(disco).also { it.cargar("v1") }

    private val papel = mutableListOf<String>()
    private val apagadas = mutableSetOf<String>()
    private var alImprimir: suspend (String) -> Unit = {}

    private lateinit var despachador: ComandaDispatcher
    private lateinit var enLinea: ImpresionDePedidoEnLinea
    private lateinit var reloj: ReplayDeComandasPendientes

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
            papel += nombre + if (firstArg<KitchenTicketData>().encabezado.orEmpty().any { "POSIBLE REPETIDA" in it }) " (repetida)" else ""
        }
        coEvery { repo.reclamarComanda(any(), any()) } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint(any(), any()) } returns true
        elServidorDice(pedido())
        despachador = ComandaDispatcher(
            configuracion, ReintentoDeComanda(ComandaPrinter(impresoras), esperar = {}, reporteDeComandas = mockk(relaxed = true)), impresoras,
        )
        enLinea = ImpresionDePedidoEnLinea(repo, despachador, impresoras, configuracion, sesion, libreta)
        reloj = ReplayDeComandasPendientes(libreta, despachador, enLinea)
    }

    private fun elServidorDice(pedido: OnlineOrder?) {
        coEvery { repo.pedidoEnLinea(any(), any()) } returns
            (pedido?.let { Result.success(it) } ?: Result.failure(IOException("sin red")))
    }

    private fun pedido(estado: OnlineOrderStatus = OnlineOrderStatus.ACCEPTED, pideComanda: Boolean = false) = OnlineOrder(
        orderId = "p1", onlineOrderId = "o-p1", orderNumber = "W-17", status = estado,
        paymentMode = "PAY_AT_PICKUP", paymentStatus = "PENDING", customerName = "Ana", customerPhone = null, note = null,
        createdAt = Instant.parse("2026-12-15T10:00:00Z"), acceptDeadlineAt = null, estimatedReadyAt = null,
        totalCents = 20000, remainingCents = 20000, needsPrint = pideComanda,
        items = listOf(OnlineOrderItem("prod-1", "cat-1", "Taco", 2, null, emptyList())),
    )

    /** Cocina imprime y Barra no contesta; el pedido queda confirmado. */
    private suspend fun faltaBarra() {
        apagadas += "Barra"
        assertEquals(ResultadoImpresion.Parcial(listOf("Barra")), enLinea.imprimirSiToca(pedido(pideComanda = true), "dev-1"))
        assertEquals(listOf("Cocina"), papel)
        assertEquals(listOf("Barra"), libreta.pendiente.value?.estaciones)
    }

    // MARK: - Lo que se busca

    @Test
    fun `D7 el pedido en linea sale una vez en cada impresora de cocina y se confirma`() = runTest {
        assertEquals(ResultadoImpresion.Impresa, enLinea.imprimirSiToca(pedido(), "dev-1"))
        assertEquals(listOf("Cocina", "Barra"), papel)
        assertNull(libreta.pendiente.value)
        coVerify(exactly = 1) { repo.confirmPrint("p1", "dev-1") }
    }

    @Test
    fun `D7 si falla Barra se confirma, se avisa cual fue y sale sola cuando vuelve, sin repetir Cocina`() = runTest {
        faltaBarra()
        coVerify(exactly = 1) { repo.confirmPrint("p1", "dev-1") }
        reloj.intentarAhora()
        assertEquals("sigue apagada", listOf("Cocina"), papel)
        apagadas.clear()
        reloj.intentarAhora()
        reloj.intentarAhora()
        assertEquals(listOf("Cocina", "Barra"), papel)
        assertNull(libreta.pendiente.value)
    }

    @Test
    fun `D7 si no contesta ninguna no se confirma ni queda nada en la libreta, como hasta hoy`() = runTest {
        apagadas += listOf("Cocina", "Barra")
        assertEquals(ResultadoImpresion.NoSalio, enLinea.imprimirSiToca(pedido(), "dev-1"))
        assertNull(libreta.pendiente.value)
        coVerify(exactly = 0) { repo.confirmPrint(any(), any()) }
    }

    @Test
    fun `D7 con una sola impresora no cambia nada`() = runTest {
        conImpresoras("Cocina")
        assertEquals(ResultadoImpresion.Impresa, enLinea.imprimirSiToca(pedido(), "dev-1"))
        assertEquals(listOf("Cocina"), papel)
    }

    @Test
    fun `D7 con estaciones no cambia nada, lo parcial no se confirma ni va a la libreta`() = runTest {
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
        assertNull(libreta.pendiente.value)
        coVerify(exactly = 0) { repo.confirmPrint(any(), any()) }
    }

    /** Con estaciones y pantalla de cocina, el papel de respaldo de un pedido en línea sí llega a la libreta (`ReplayDeEntregasKds`). */
    @Test
    fun `D7 la hoja de una estacion sale sin preguntarle al servidor, como hasta hoy`() = runTest {
        faltaBarra()
        val caja = libreta.pendiente.value!!
        libreta.soloFaltaDelPedido("p1", null)
        conConfig(
            PrintConfig(
                printers = listOf(PrinterInfo("pr", "Plancha", "NETWORK", "10.0.0.5:9100")),
                stations = listOf(StationInfo("st", "Plancha", printerId = "pr", copies = 1, isDefault = true)),
                defaultStationId = "st",
            ),
        )
        val deEstacion = caja.trabajo!!.copy(planes = caja.trabajo!!.planes.map { it.copy(stationId = "st") }, copiasPendientes = mapOf("st" to 1))
        libreta.guardar(caja.copy(trabajo = deEstacion))
        libreta.soloFaltaDelPedido("p1", null)
        assertEquals("la de una estación no se suelta aquí", 1, libreta.pendientes.value.size)
        apagadas.clear()
        elServidorDice(null)
        reloj.intentarAhora()
        assertEquals(2, papel.size)
        assertNull(libreta.pendiente.value)
    }

    // MARK: - Caso 1: «Reimprimir» con la hoja de Barra pendiente

    @Test
    fun `P1 D7 caso 1 Reimprimir suelta lo pendiente y el reloj no manda otra a Barra`() = runTest {
        faltaBarra()
        apagadas.clear()
        assertEquals(ResultadoImpresion.Impresa, enLinea.reimprimir(pedido()))
        reloj.intentarAhora()
        assertEquals("la que pidió la cajera, en las dos, y ni una más", listOf("Cocina", "Cocina", "Barra"), papel)
    }

    @Test
    fun `P1 D7 caso 1 si Reimprimir no saca nada, lo pendiente no se pierde`() = runTest {
        faltaBarra()
        apagadas += "Cocina"
        assertEquals(ResultadoImpresion.NoSalio, enLinea.reimprimir(pedido()))
        assertEquals(listOf("Barra"), libreta.pendiente.value?.estaciones)
    }

    @Test
    fun `P1 D7 caso 1 mientras se reimprime el reloj no manda la misma hoja`() = runTest {
        faltaBarra()
        apagadas.clear()
        var una = true
        alImprimir = { if (una) { una = false; reloj.intentarAhora() } }
        enLinea.reimprimir(pedido())
        assertEquals(listOf("Cocina", "Cocina", "Barra"), papel)
    }

    @Test
    fun `P1 D7 caso 1 mientras el reloj manda la hoja, Reimprimir no la duplica`() = runTest {
        faltaBarra()
        apagadas.clear()
        var una = true
        alImprimir = { if (una) { una = false; assertEquals(ResultadoImpresion.YaEnCurso, enLinea.reimprimir(pedido())) } }
        reloj.intentarAhora()
        assertEquals(listOf("Cocina", "Barra"), papel)
    }

    // MARK: - Caso 2: la confirmación no llega

    @Test
    fun `P1 D7 caso 2 el pedido que se repite deja UNA entrada para Barra, no dos`() = runTest {
        coEvery { repo.confirmPrint(any(), any()) } returns false
        faltaBarra()
        coEvery { repo.reclamarComanda(any(), any()) } returns ReclamoDeImpresion(true, posibleRepetida = true)
        enLinea.imprimirSiToca(pedido(pideComanda = true), "dev-1")
        assertEquals(1, libreta.pendientes.value.size)
        apagadas.clear()
        reloj.intentarAhora()
        assertEquals(listOf("Cocina", "Cocina (repetida)", "Barra (repetida)"), papel)
    }

    @Test
    fun `P1 D7 caso 2 el reloj repite la confirmacion perdida y el pedido ya no sale entero otra vez`() = runTest {
        coEvery { repo.confirmPrint(any(), any()) } returns false
        faltaBarra()
        apagadas.clear()
        elServidorDice(pedido(pideComanda = true))
        reloj.intentarAhora()
        assertEquals("el pedido va a salir entero: mandar la hoja la duplicaría", listOf("Cocina"), papel)
        coEvery { repo.confirmPrint("p1", "dev-1") } returns true
        reloj.intentarAhora()
        assertEquals(listOf("Cocina", "Barra"), papel)
    }

    // MARK: - Caso 3: se cancela con la hoja de Barra pendiente

    @Test
    fun `P1 D7 caso 3 un pedido cancelado en cualquier lado no se imprime al volver Barra`() = runTest {
        for (estado in listOf(
            OnlineOrderStatus.CANCELLED_BY_STAFF, OnlineOrderStatus.CANCELLED_BY_CUSTOMER, OnlineOrderStatus.REJECTED, OnlineOrderStatus.EXPIRED,
        )) {
            papel.clear()
            faltaBarra()
            apagadas.clear()
            elServidorDice(pedido(estado))
            reloj.intentarAhora()
            assertEquals("$estado", listOf("Cocina"), papel)
            assertNull("$estado: se suelta, no se queda avisando", libreta.pendiente.value)
        }
    }

    @Test
    fun `P1 D7 caso 3 devuelto tampoco se imprime`() = runTest {
        faltaBarra()
        apagadas.clear()
        elServidorDice(pedido(OnlineOrderStatus.COMPLETED).copy(refundedAt = Instant.EPOCH))
        reloj.intentarAhora()
        assertEquals(listOf("Cocina"), papel)
        assertNull(libreta.pendiente.value)
    }

    @Test
    fun `P1 D7 caso 3 sin red la hoja espera con su aviso, y sale cuando el servidor contesta que sigue vivo`() = runTest {
        faltaBarra()
        apagadas.clear()
        elServidorDice(null)
        reloj.intentarAhora()
        assertEquals("no se sabe si lo cancelaron", listOf("Cocina"), papel)
        assertEquals(listOf("Barra"), libreta.pendiente.value?.estaciones)
        // Entregado solo por estar pagado y a su hora: Barra todavía lo debe.
        elServidorDice(pedido(OnlineOrderStatus.COMPLETED))
        reloj.intentarAhora()
        assertEquals(listOf("Cocina", "Barra"), papel)
    }

    @Test
    fun `P1 D7 sin red la hoja de una venta del POS sale igual y antes que la del pedido en linea`() = runTest {
        faltaBarra()
        val delPedido = libreta.pendiente.value!!
        libreta.guardar(delPedido.copy(orderNumber = "POS-1", trabajo = delPedido.trabajo!!.copy(orderNumber = "POS-1", orderId = "venta", encabezado = null)))
        apagadas.clear()
        coEvery { repo.pedidoEnLinea(any(), any()) } coAnswers {
            assertEquals("la venta del POS no espera al servidor", listOf("Cocina", "Barra"), papel)
            Result.failure(IOException("sin red"))
        }
        reloj.intentarAhora()
        assertEquals(listOf("W-17"), libreta.pendientes.value.map { it.orderNumber })
    }

    // MARK: - Caso 4: la sesión se cerró

    @Test
    fun `D7 caso 4 sin sesion la hoja de un pedido en linea no sale`() = runTest {
        faltaBarra()
        apagadas.clear()
        // Sin sesión `pedidoEnLinea` falla antes de tocar la red.
        coEvery { repo.pedidoEnLinea(any(), any()) } returns Result.failure(IllegalStateException("Sin sesión o sin sucursal"))
        reloj.intentarAhora()
        assertEquals(listOf("Cocina"), papel)
    }

    @Test
    fun `D7 la hoja pendiente sobrevive a que la app muera`() = runTest {
        faltaBarra()
        apagadas.clear()
        val otraVida = ComandasPendientesStore(disco).also { it.cargar("v1") }
        val impresion = ImpresionDePedidoEnLinea(repo, despachador, impresoras, configuracion, sesion, otraVida)
        ReplayDeComandasPendientes(otraVida, despachador, impresion).intentarAhora()
        assertEquals(listOf("Cocina", "Barra"), papel)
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
        // Nada sale solo: ni el reloj de la libreta ni otro sondeo. Sólo la persona, y sólo lo que faltó.
        reloj.intentarAhora()
        assertEquals(listOf("Cocina"), papel)
        val quedo = reparto.reimprimirLoQueFalto("k2")
        assertEquals(listOf("Cocina", "Barra"), papel)
        assertTrue(quedo!!.faltaron.isEmpty())
    }
}
