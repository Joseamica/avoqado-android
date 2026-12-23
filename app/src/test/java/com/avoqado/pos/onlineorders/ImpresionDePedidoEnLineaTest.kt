package com.avoqado.pos.onlineorders

import com.avoqado.pos.onlineorders.data.ImpresionDePedidoEnLinea
import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.onlineorders.data.ResultadoImpresion
import com.avoqado.pos.onlineorders.data.encabezadoDeComanda
import com.avoqado.pos.onlineorders.data.hayImpresoraDeCocina
import com.avoqado.pos.onlineorders.data.sinCocina
import com.avoqado.pos.onlineorders.data.lineasDeComanda
import com.avoqado.pos.onlineorders.data.saleEnPantalla
import com.avoqado.pos.printing.data.model.MARCA_NEGRITA_ENCABEZADO
import com.avoqado.pos.printing.routing.PrinterInfo
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.OnlineOrderItem
import com.avoqado.pos.onlineorders.domain.OnlineOrderModifier
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.onlineorders.domain.ConfirmacionDeComanda
import com.avoqado.pos.onlineorders.domain.ReclamoDeImpresion
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.TrabajoPendiente
import com.avoqado.pos.printing.routing.CategoryRoute
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintRoutingMapper
import com.avoqado.pos.printing.routing.ProductOverride
import com.avoqado.pos.printing.routing.RoutableItem
import com.avoqado.pos.printing.routing.StationInfo
import io.mockk.every
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.time.Instant
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Task A4: la comanda del pedido en línea sale UNA vez, con reclamo, y sólo se confirma si el papel salió. */
class ImpresionDePedidoEnLineaTest {

    private val repo = mockk<OnlineOrdersRepository>()

    private class Despacho(var estado: EstadoDeComanda? = EstadoDeComanda.Salio) {
        var llamadas = 0
        var venue: String? = null
        var folio: String? = null
        var tipo: String? = null
        var orderId: String? = null
        var lineas: List<RoutableItem> = emptyList()
        var encabezado: List<String> = emptyList()
        var compuerta: CompletableDeferred<Unit>? = null
    }

    @Test fun `changing venue during claim never prints or confirms in the next venue`() = runTest {
        var venue = "v1"
        var prints = 0
        coEvery { repo.reclamarComanda("p1", "dev-1") } answers { venue = "v2"; ReclamoDeImpresion(true) }
        coEvery { repo.confirmPrint("p1", "dev-1") } returns true
        val sut = ImpresionDePedidoEnLinea(repo, { true }, { venue }, { _, _, _, _, _, _ -> prints++; EstadoDeComanda.Salio })
        assertEquals(ResultadoImpresion.NoSalio, sut.imprimirSiToca(pedido(), "dev-1"))
        assertEquals(0, prints)
        coVerify(exactly = 0) { repo.confirmPrint(any(), any()) }
    }

    @Test fun `dispatch never adopts a new venue config after the context check`() = runTest {
        var venue = "v1"
        var configReads = 0
        val storage = mockk<com.avoqado.pos.core.data.local.SecureStorage>()
        val configRepo = mockk<com.avoqado.pos.printing.routing.PrintConfigRepository>()
        val printers = mockk<com.avoqado.pos.printing.data.PrinterService>()
        val dispatcher = mockk<com.avoqado.pos.core.domain.printing.ComandaDispatcher>(relaxed = true)
        val config = PrintConfig(printers = listOf(PrinterInfo("p", "Cocina", "NETWORK", "192.168.1.50:9100")),
            stations = listOf(StationInfo("s", "Cocina", printerId = "p")))
        every { storage.venueId } answers { venue }
        every { printers.savedPrinters } returns kotlinx.coroutines.flow.MutableStateFlow(emptyList())
        every { configRepo.getCurrentConfig() } answers { if (++configReads > 1) venue = "v2"; config }
        coEvery { configRepo.savedConfig("v1") } coAnswers { venue = "v2"; config }
        coEvery { repo.reclamarComanda("p1", "dev-1") } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint("p1", "dev-1") } returns true
        coEvery { dispatcher.dispatch(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns EstadoDeComanda.Salio
        val sut = ImpresionDePedidoEnLinea(repo, dispatcher, printers, configRepo, storage)
        assertEquals(ResultadoImpresion.NoSalio, sut.imprimirSiToca(pedido(), "dev-1"))
    }

    @Test fun `unreadable saved route reports no print instead of escaping the task`() = runTest {
        val storage = mockk<com.avoqado.pos.core.data.local.SecureStorage>()
        val configRepo = mockk<com.avoqado.pos.printing.routing.PrintConfigRepository>()
        val printers = mockk<com.avoqado.pos.printing.data.PrinterService>()
        val dispatcher = mockk<com.avoqado.pos.core.domain.printing.ComandaDispatcher>(relaxed = true)
        every { storage.venueId } returns "v1"
        every { printers.savedPrinters } returns kotlinx.coroutines.flow.MutableStateFlow(emptyList())
        every { configRepo.getCurrentConfig() } returns PrintConfig(
            printers = listOf(PrinterInfo("p", "Cocina", "NETWORK", "192.168.1.50:9100")),
            stations = listOf(StationInfo("s", "Cocina", printerId = "p")))
        coEvery { configRepo.savedConfig("v1") } throws IllegalStateException("caché ilegible")
        coEvery { repo.reclamarComanda("p1", "dev-1") } returns ReclamoDeImpresion(true)
        val sut = ImpresionDePedidoEnLinea(repo, dispatcher, printers, configRepo, storage)
        assertEquals(ResultadoImpresion.NoSalio, sut.imprimirSiToca(pedido(), "dev-1"))
        coVerify(exactly = 0) { repo.confirmPrint(any(), any()) }
    }

    private var ahora = 1_000_000L

    private fun armar(despacho: Despacho = Despacho(), hayImpresora: Boolean = true, enPantalla: () -> Boolean = { false }) = ImpresionDePedidoEnLinea(
        repositorio = repo,
        hayImpresoraDeCocina = { hayImpresora },
        venueId = { "v1" },
        despachar = { venue, lineas, folio, tipo, orderId, encabezado ->
            despacho.llamadas++
            despacho.venue = venue; despacho.lineas = lineas; despacho.folio = folio; despacho.tipo = tipo; despacho.orderId = orderId; despacho.encabezado = encabezado
            despacho.compuerta?.await()
            despacho.estado
        },
        reloj = { ahora },
        relojMonotono = { ahora },
        enPantalla = { enPantalla() },
    )

    private fun pedido(items: List<OnlineOrderItem> = listOf(renglon("Taco", 2))) = OnlineOrder(
        orderId = "p1", onlineOrderId = "o-p1", orderNumber = "W-17", status = OnlineOrderStatus.ACCEPTED,
        paymentMode = "PAY_AT_PICKUP", paymentStatus = "PENDING", customerName = "Ana", customerPhone = "5512345678", note = null,
        createdAt = Instant.parse("2026-10-22T10:00:00Z"), acceptDeadlineAt = null, estimatedReadyAt = null,
        totalCents = 20000, remainingCents = 20000, needsPrint = true, items = items,
    )

    private fun renglon(
        nombre: String,
        cantidad: Int,
        productId: String? = "prod-1",
        categoryId: String? = "cat-1",
        nota: String? = null,
        mods: List<OnlineOrderModifier> = emptyList(),
    ) = OnlineOrderItem(productId, categoryId, nombre, cantidad, nota, mods)

    @Test
    fun `claims, prints and confirms once`() = runTest {
        coEvery { repo.reclamarComanda("p1", "dev-1") } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint("p1", "dev-1") } returns true
        val despacho = Despacho()
        val resultado = armar(despacho).imprimirSiToca(pedido(), "dev-1")
        assertEquals(ResultadoImpresion.Impresa, resultado)
        assertEquals(1, despacho.llamadas)
        assertEquals("W-17", despacho.folio)
        assertEquals("v1", despacho.venue)
        assertEquals("p1", despacho.orderId)
        coVerify(exactly = 1) { repo.reclamarComanda("p1", "dev-1") }
        coVerify(exactly = 1) { repo.confirmPrint("p1", "dev-1") }
    }

    @Test
    fun `the web ticket carries customer, ready time, payment and note as header lines`() = runTest {
        coEvery { repo.reclamarComanda(any(), any()) } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint(any(), any()) } returns true
        val despacho = Despacho()
        val base = pedido()
        val conTodo = base.copy(note = "Sin salsa", estimatedReadyAt = Instant.parse("2026-10-22T20:30:00Z"), remainingCents = 18550, totalCents = 18550)
        armar(despacho).imprimirSiToca(conTodo, "dev-1")
        val hora = com.avoqado.pos.core.util.VenueTimeZone.at(conTodo.estimatedReadyAt!!).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
        assertEquals(
            listOf("Ana", "5512345678", "Listo a las $hora", "${MARCA_NEGRITA_ENCABEZADO}Cobrar al recoger \$185.50", "Nota: Sin salsa"),
            despacho.encabezado,
        )
        // Pagado, sin hora ni nota ni teléfono: sólo lo que hay.
        val pagado = base.copy(paymentStatus = "PAID", remainingCents = 0, customerPhone = null, estimatedReadyAt = null, note = " ")
        armar(despacho).imprimirSiToca(pagado, "dev-1")
        assertEquals(listOf("Ana", "${MARCA_NEGRITA_ENCABEZADO}Pagado"), despacho.encabezado)
    }

    @Test
    fun `Ruling 9 a claim granted over an expired unconfirmed one prints POSIBLE REPETIDA on top, a normal claim does not`() = runTest {
        // Antes de la salida física del papel: el aparato que reclamó primero murió sin confirmar; el reclamo vence y otro lo toma.
        coEvery { repo.reclamarComanda("p1", "dev-1") } returns ReclamoDeImpresion(true, posibleRepetida = true)
        coEvery { repo.confirmPrint(any(), any()) } returns true
        val despacho = Despacho()
        assertEquals(ResultadoImpresion.Impresa, armar(despacho).imprimirSiToca(pedido(), "dev-1"))
        assertEquals("${MARCA_NEGRITA_ENCABEZADO}POSIBLE REPETIDA: revisa si ya salió", despacho.encabezado.first())
        assertEquals("y debajo, la comanda de siempre", encabezadoDeComanda(pedido()), despacho.encabezado.drop(1))
        // Un reclamo normal (el primero, o después de un papel confirmado) no lleva la marca.
        coEvery { repo.reclamarComanda("p1", "dev-1") } returns ReclamoDeImpresion(true)
        armar(despacho).imprimirSiToca(pedido(), "dev-1")
        assertFalse(despacho.encabezado.any { it.contains("POSIBLE REPETIDA") })
    }

    @Test
    fun `lost claim prints nothing`() = runTest {
        coEvery { repo.reclamarComanda("p1", "dev-1") } returns ReclamoDeImpresion(false)
        val despacho = Despacho()
        val resultado = armar(despacho).imprimirSiToca(pedido(), "dev-1")
        assertEquals(ResultadoImpresion.OtroAparato, resultado)
        assertEquals(0, despacho.llamadas)
        coVerify(exactly = 0) { repo.confirmPrint(any(), any()) }
    }

    @Test
    fun `printer failure does not confirm`() = runTest {
        coEvery { repo.reclamarComanda("p1", "dev-1") } returns ReclamoDeImpresion(true)
        for (estado in listOf<EstadoDeComanda?>(EstadoDeComanda.NoSalio(listOf("Cocina"), "sin papel", "W-17"), null)) {
            val resultado = armar(Despacho(estado)).imprimirSiToca(pedido(), "dev-1")
            assertEquals(ResultadoImpresion.NoSalio, resultado)
        }
        coVerify(exactly = 0) { repo.confirmPrint(any(), any()) }
    }

    @Test
    fun `ticket says Para recoger and never Delivery`() = runTest {
        coEvery { repo.reclamarComanda(any(), any()) } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint(any(), any()) } returns true
        val despacho = Despacho()
        armar(despacho).imprimirSiToca(pedido(), "dev-1")
        assertEquals("Para recoger", despacho.tipo)
        assertFalse(despacho.tipo!!.contains("Delivery", ignoreCase = true) || despacho.tipo!!.contains("domicilio", ignoreCase = true))
        // Lo que el cliente pidió llega a la comanda con su cantidad, notas y modificadores.
        val r = armar(despacho)
        r.imprimirSiToca(
            pedido(listOf(renglon("Burger", 3, nota = "sin cebolla", mods = listOf(OnlineOrderModifier("Queso", 1), OnlineOrderModifier("Tocino", 2))))),
            "dev-1",
        )
        val linea = despacho.lineas.single()
        assertEquals("Burger", linea.productName)
        assertEquals(3, linea.quantity)
        assertEquals("sin cebolla", linea.notes)
        assertEquals(listOf("Queso", "2 × Tocino"), linea.modifiers)
    }

    @Test
    fun `routes by productId and categoryId and falls back to default station`() {
        val config = PrintConfig(
            stations = listOf(StationInfo(id = "cocina", name = "Cocina", isDefault = true), StationInfo(id = "barra", name = "Barra"), StationInfo(id = "postres", name = "Postres")),
            defaultStationId = "cocina",
            categoryRouting = listOf(CategoryRoute("cat-bebidas", "barra")),
            productOverrides = listOf(ProductOverride("prod-flan", "postres")),
        )
        val lineas = lineasDeComanda(
            pedido(
                listOf(
                    renglon("Agua", 1, productId = "prod-agua", categoryId = "cat-bebidas"),
                    renglon("Flan", 1, productId = "prod-flan", categoryId = "cat-bebidas"),
                    renglon("Taco", 2, productId = "prod-taco", categoryId = "cat-tacos"),
                    renglon("Viejo", 1, productId = null, categoryId = null),
                ),
            ),
        )
        val planes = PrintRoutingMapper.buildComandas(lineas, config).associate { it.stationId to it.lines.map { l -> l.productName }.toSet() }
        assertEquals(setOf("Agua"), planes["barra"])
        assertEquals(setOf("Flan"), planes["postres"])
        // Un producto de otra categoría y uno SIN ids (servidor viejo) caen en la estación por defecto.
        assertEquals(setOf("Taco", "Viejo"), planes["cocina"])
    }

    private fun paquete() = OnlineOrderItem(null, null, "5 clases", 1, null, emptyList(), creditPackId = "pack-1")

    @Test
    fun `D7 a class pack never goes to the kitchen, the rest of the order does`() = runTest {
        coEvery { repo.reclamarComanda(any(), any()) } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint(any(), any()) } returns true
        val despacho = Despacho()
        armar(despacho).imprimirSiToca(pedido(listOf(paquete(), renglon("Taco", 2))), "dev-1")
        assertEquals(listOf("Taco"), despacho.lineas.map { it.productName })
        val otra = Despacho()
        armar(otra).reimprimir(pedido(listOf(paquete(), renglon("Taco", 2))))
        assertEquals(listOf("Taco"), otra.lineas.map { it.productName })
    }

    @Test
    fun `D7 an order with only class packs neither claims nor prints`() = runTest {
        val despacho = Despacho()
        assertEquals(ResultadoImpresion.NoSalio, armar(despacho).imprimirSiToca(pedido(listOf(paquete())), "dev-1"))
        assertEquals(0, despacho.llamadas)
        coVerify(exactly = 0) { repo.reclamarComanda(any(), any()) }
    }

    @Test
    fun `no kitchen printer means no claim`() = runTest {
        val despacho = Despacho()
        val resultado = armar(despacho, hayImpresora = false).imprimirSiToca(pedido(), "dev-1")
        assertEquals(ResultadoImpresion.NoSalio, resultado)
        assertEquals(0, despacho.llamadas)
        coVerify(exactly = 0) { repo.reclamarComanda(any(), any()) }
    }

    @Test
    fun `same order never prints twice at once from the same device`() = runTest {
        coEvery { repo.reclamarComanda(any(), any()) } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint(any(), any()) } returns true
        val despacho = Despacho().apply { compuerta = CompletableDeferred() }
        val impresion = armar(despacho)
        val primera = async { impresion.imprimirSiToca(pedido(), "dev-1") }
        testScheduler.runCurrent()
        val segunda = impresion.imprimirSiToca(pedido(), "dev-1")
        assertEquals(ResultadoImpresion.YaEnCurso, segunda)
        despacho.compuerta!!.complete(Unit)
        assertEquals(ResultadoImpresion.Impresa, primera.await())
        coVerify(exactly = 1) { repo.reclamarComanda("p1", "dev-1") }
        assertEquals(1, despacho.llamadas)
        // Terminada la primera, el pedido se puede volver a intentar (p. ej. el servidor lo pide otra vez).
        assertTrue(impresion.imprimirSiToca(pedido(), "dev-1") != ResultadoImpresion.YaEnCurso)
    }

    @Test
    fun `reprint does not claim and does not confirm`() = runTest {
        val despacho = Despacho()
        val resultado = armar(despacho).reimprimir(pedido())
        assertEquals(ResultadoImpresion.Impresa, resultado)
        assertEquals(1, despacho.llamadas)
        assertEquals("Para recoger", despacho.tipo)
        coVerify(exactly = 0) { repo.reclamarComanda(any(), any()) }
        coVerify(exactly = 0) { repo.confirmPrint(any(), any()) }
    }

    @Test
    fun `reprint reports failure when the printer does not answer or there is none`() = runTest {
        assertEquals(ResultadoImpresion.NoSalio, armar(Despacho(null)).reimprimir(pedido()))
        val sin = Despacho()
        assertEquals(ResultadoImpresion.NoSalio, armar(sin, hayImpresora = false).reimprimir(pedido()))
        assertEquals(0, sin.llamadas)
    }

    @Test
    fun `after a NoSalio this device does not claim that order again for 3 minutes`() = runTest {
        coEvery { repo.reclamarComanda(any(), any()) } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint(any(), any()) } returns true
        val despacho = Despacho(EstadoDeComanda.NoSalio(listOf("Cocina"), "sin papel", "W-17"))
        val impresion = armar(despacho)
        assertEquals(ResultadoImpresion.NoSalio, impresion.imprimirSiToca(pedido(), "dev-1"))
        coVerify(exactly = 1) { repo.reclamarComanda("p1", "dev-1") }
        // Dentro de los 3 minutos: ni reclamo ni papel (otro aparato la puede tomar).
        ahora += 179_000
        assertEquals(ResultadoImpresion.NoSalio, impresion.imprimirSiToca(pedido(), "dev-1"))
        coVerify(exactly = 1) { repo.reclamarComanda("p1", "dev-1") }
        assertEquals(1, despacho.llamadas)
        // «Reimprimir» ignora el descanso.
        despacho.estado = EstadoDeComanda.Salio
        assertEquals(ResultadoImpresion.Impresa, impresion.reimprimir(pedido()))
        // Pasados los 3 minutos vuelve a reclamar.
        ahora += 2_000
        assertEquals(ResultadoImpresion.Impresa, impresion.imprimirSiToca(pedido(), "dev-1"))
        coVerify(exactly = 2) { repo.reclamarComanda("p1", "dev-1") }
    }

    /** Revisión del PR #308 (Important #2): el vigilante pregunta esto ANTES de leer el pedido del servidor. Las mismas puertas, sin red. */
    @Test
    fun `puedeIntentar answers from the device alone - kitchen printer, rest after a failure and work in progress`() = runTest {
        // Sin impresora de cocina: no.
        assertFalse(armar(hayImpresora = false).puedeIntentar("p1"))
        coEvery { repo.reclamarComanda(any(), any()) } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint(any(), any()) } returns true
        val despacho = Despacho(EstadoDeComanda.NoSalio(listOf("Cocina"), "sin papel", "W-17")).apply { compuerta = CompletableDeferred() }
        val impresion = armar(despacho)
        // Con impresora y nada pendiente: sí.
        assertTrue(impresion.puedeIntentar("p1"))
        // Mientras ESE pedido se imprime aquí: no (otro pedido sí).
        val enCurso = async { impresion.imprimirSiToca(pedido(), "dev-1") }
        testScheduler.runCurrent()
        assertFalse(impresion.puedeIntentar("p1"))
        assertTrue(impresion.puedeIntentar("p2"))
        // No salió: el mismo descanso de 3 minutos que el reclamo.
        despacho.compuerta!!.complete(Unit)
        assertEquals(ResultadoImpresion.NoSalio, enCurso.await())
        assertFalse(impresion.puedeIntentar("p1"))
        ahora += 179_000
        assertFalse(impresion.puedeIntentar("p1"))
        ahora += 2_000
        assertTrue(impresion.puedeIntentar("p1"))
        // Preguntar nunca toca al servidor: el único reclamo es el de la impresión de arriba.
        coVerify(exactly = 1) { repo.reclamarComanda(any(), any()) }
    }

    /** R2-6 (menor de la re-revisión): sin renglones, o con la lectura fallida, el pedido descansa 3 min como una comanda que no salió. */
    @Test
    fun `R2-6 an order without items and an order whose read failed rest 3 minutes like a failed print`() = runTest {
        val impresion = armar()
        assertEquals(ResultadoImpresion.NoSalio, impresion.imprimirSiToca(pedido(emptyList()), "dev-1"))
        assertFalse("sin renglones: descansa", impresion.puedeIntentar("p1"))
        impresion.descansar("p9") // el vigilante no pudo leer p9
        assertFalse(impresion.puedeIntentar("p9"))
        ahora += 181_000
        assertTrue(impresion.puedeIntentar("p1"))
        assertTrue(impresion.puedeIntentar("p9"))
        coVerify(exactly = 0) { repo.reclamarComanda(any(), any()) }
    }

    /** R2-5: la configuración que nunca se cargó (arranque sin copia y sin red) se vuelve a pedir, una vez por vuelta, y sale la comanda. */
    @Test
    fun `R2-5 a register whose print configuration never loaded refreshes it once per walk and then prints`() = runTest {
        var cargada = false
        var hayCocina = false
        var redVolvio = false
        var servidorConCocina = true
        var refrescos = 0
        coEvery { repo.reclamarComanda(any(), any()) } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint(any(), any()) } returns true
        val despacho = Despacho()
        val impresion = ImpresionDePedidoEnLinea(
            repositorio = repo,
            hayImpresoraDeCocina = { hayCocina },
            venueId = { "v1" },
            despachar = { _, _, _, _, _, _ -> despacho.llamadas++; despacho.estado },
            reloj = { ahora },
            configSinDescargar = { !cargada },
            refrescarConfig = { refrescos++; if (redVolvio) { cargada = true; hayCocina = servidorConCocina } },
        )
        // La descarga inicial falló y no hay copia: se pide otra vez antes de decidir; sigue sin red.
        assertFalse(impresion.puedeIntentar("p1"))
        assertEquals(1, refrescos)
        // La misma vuelta (y lo que siga dentro de 30 s) no la vuelve a pedir.
        assertFalse(impresion.puedeIntentar("p2"))
        ahora += 29_000
        assertFalse(impresion.puedeIntentar("p1"))
        assertEquals(1, refrescos)
        // Volvió la red: la siguiente vuelta la refresca, ya hay impresora de cocina y la comanda sale.
        redVolvio = true
        ahora += 2_000
        assertTrue(impresion.puedeIntentar("p1"))
        assertEquals(2, refrescos)
        assertEquals(ResultadoImpresion.Impresa, impresion.imprimirSiToca(pedido(), "dev-1"))
        assertEquals(1, despacho.llamadas)
        // Ya cargada y SIN impresora de cocina (un café). Ruling 80 (ronda 5): ese «no» descargado también se vuelve a preguntar, a lo más
        // una vez cada 30 s (antes se le creía para siempre).
        servidorConCocina = false
        hayCocina = false
        ahora += 60_000
        assertFalse(impresion.puedeIntentar("p3"))
        assertEquals(3, refrescos)
        ahora += 29_000
        assertFalse(impresion.puedeIntentar("p3"))
        assertEquals("a lo más una vez por intervalo", 3, refrescos)
    }

    // MARK: - Ronda 3 · Familia 2 (Ruling 49): «no hay impresora de cocina» sólo vale con la configuración del SERVIDOR

    /** La copia del aparato (o nada) dice «sin cocina»: antes de saltarse el papel se vuelve a pedir, también en el camino de «Mi equipo». */
    @Test
    fun `R3 Family 2 a negative from the device copy is refreshed before skipping, also when the screen prints`() = runTest {
        var descargada = false
        var hayCocina = false
        var refrescos = 0
        coEvery { repo.reclamarComanda(any(), any()) } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint(any(), any()) } returns true
        val despacho = Despacho()
        val impresion = ImpresionDePedidoEnLinea(
            repositorio = repo, hayImpresoraDeCocina = { hayCocina }, venueId = { "v1" },
            despachar = { _, _, _, _, _, _ -> despacho.llamadas++; despacho.estado }, reloj = { ahora },
            configSinDescargar = { !descargada },
            // El SERVIDOR ya tiene la impresora que el dueño agregó en el panel después de la última descarga buena.
            refrescarConfig = { refrescos++; descargada = true; hayCocina = true },
        )
        // La bandeja (o la aceptación de «Mi equipo») manda imprimir directo, sin pasar por el vigilante.
        assertEquals(ResultadoImpresion.Impresa, impresion.imprimirSiToca(pedido(), "dev-1"))
        assertEquals(1, refrescos)
        assertEquals(1, despacho.llamadas)
    }

    /** Descargada del SERVIDOR en este arranque y sin cocina (un café): se salta como hoy, sin volver a pedirla. */
    @Test
    fun `R3 Family 2 a fresh server configuration without kitchen is trusted, no refresh`() = runTest {
        var refrescos = 0
        val despacho = Despacho()
        val impresion = ImpresionDePedidoEnLinea(
            repositorio = repo, hayImpresoraDeCocina = { false }, venueId = { "v1" },
            despachar = { _, _, _, _, _, _ -> despacho.llamadas++; despacho.estado }, reloj = { ahora },
            configSinDescargar = { false }, refrescarConfig = { refrescos++ },
        )
        assertFalse(impresion.puedeIntentar("p1"))
        assertEquals(ResultadoImpresion.NoSalio, impresion.imprimirSiToca(pedido(), "dev-1"))
        assertEquals(0, refrescos)
        assertEquals(0, despacho.llamadas)
        coVerify(exactly = 0) { repo.reclamarComanda(any(), any()) }
    }

    /**
     * Con las piezas reales: una copia del aparato SIN cocina, la primera descarga falla, y luego el SERVIDOR ya trae la impresora de cocina
     * que se agregó en el panel. La comanda sale sin reiniciar y sin otra venta.
     */
    @Test
    fun `R3 Family 2 with the real configuration repository a stale copy without kitchen recovers and the ticket prints`() = kotlinx.coroutines.runBlocking {
        val api = mockk<com.avoqado.pos.core.data.network.ApiService>()
        val cache = mockk<com.avoqado.pos.core.data.local.PayloadCache>(relaxed = true)
        val sinCocina = PrintConfig(printers = listOf(PrinterInfo("pr_caja", "Caja", "NETWORK", "192.168.1.9:9100")))
        val conCocina = PrintConfig(
            printers = listOf(PrinterInfo("pr_cocina", "Cocina", "NETWORK", "192.168.1.50:9100")),
            stations = listOf(StationInfo("st", "Cocina", printerId = "pr_cocina")),
        )
        coEvery { cache.load(com.avoqado.pos.core.data.local.PayloadCache.TYPE_PRINT_CONFIG, "v1") } returns
            com.avoqado.pos.core.data.local.PayloadCache.Cached(kotlinx.serialization.json.Json.encodeToString(PrintConfig.serializer(), sinCocina), 600)
        var descargas = 0
        coEvery { api.getPrintConfig("v1") } answers {
            if (++descargas == 1) throw java.io.IOException("sin red al arrancar")
            com.avoqado.pos.printing.routing.PrintConfigResponse(true, conCocina)
        }
        val configRepo = com.avoqado.pos.printing.routing.PrintConfigRepository(api, cache)
        val storage = mockk<com.avoqado.pos.core.data.local.SecureStorage>()
        every { storage.venueId } returns "v1"
        val printers = mockk<com.avoqado.pos.printing.data.PrinterService>()
        every { printers.savedPrinters } returns kotlinx.coroutines.flow.MutableStateFlow(emptyList())
        val dispatcher = mockk<com.avoqado.pos.core.domain.printing.ComandaDispatcher>()
        coEvery { dispatcher.dispatch(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns EstadoDeComanda.Salio
        coEvery { repo.reclamarComanda("p1", "dev-1") } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint("p1", "dev-1") } returns true
        // Arranque: la descarga falla y queda la copia del aparato, sin cocina.
        configRepo.refresh("v1")
        assertTrue(configRepo.getCurrentConfig().stations.isEmpty())
        val impresion = ImpresionDePedidoEnLinea(repo, dispatcher, printers, configRepo, storage)
        // Volvió la red: antes de saltarse el papel se vuelve a pedir, y ya hay impresora de cocina.
        assertTrue(impresion.puedeIntentar("p1"))
        assertEquals(ResultadoImpresion.Impresa, impresion.imprimirSiToca(pedido(), "dev-1"))
        assertEquals(2, descargas)
        coVerify(exactly = 1) { repo.confirmPrint("p1", "dev-1") }
    }

    /**
     * Ronda 4 · menor 2: A se descargó del SERVIDOR (sin cocina); la caja cambia a B sin red y sin copia, y regresa a A sin red y sin la
     * copia de A. Lo que hay en memoria es la nada de la rama sin copia: no es la descarga de A, así que su «no hay cocina» se vuelve a
     * preguntar.
     */
    @Test
    fun `R4 Minor 2 back at a venue without its device copy the empty configuration is not trusted and the refresh runs`() = kotlinx.coroutines.runBlocking {
        val api = mockk<com.avoqado.pos.core.data.network.ApiService>()
        val cache = mockk<com.avoqado.pos.core.data.local.PayloadCache>(relaxed = true)
        coEvery { cache.load(any(), any()) } returns null
        var descargasDeA = 0
        coEvery { api.getPrintConfig("v1") } answers {
            if (++descargasDeA == 1) com.avoqado.pos.printing.routing.PrintConfigResponse(true, PrintConfig()) else throw java.io.IOException("sin red")
        }
        coEvery { api.getPrintConfig("v2") } throws java.io.IOException("sin red")
        val configRepo = com.avoqado.pos.printing.routing.PrintConfigRepository(api, cache)
        var sucursal = "v1"
        val storage = mockk<com.avoqado.pos.core.data.local.SecureStorage>()
        every { storage.venueId } answers { sucursal }
        val printers = mockk<com.avoqado.pos.printing.data.PrinterService>()
        every { printers.savedPrinters } returns kotlinx.coroutines.flow.MutableStateFlow(emptyList())
        configRepo.refresh("v1")
        sucursal = "v2"
        configRepo.refresh("v2")
        sucursal = "v1"
        configRepo.refresh("v1")
        assertFalse("la memoria vacía no es la descarga de A", configRepo.descargadaDelServidor("v1"))
        val dispatcher = mockk<com.avoqado.pos.core.domain.printing.ComandaDispatcher>(relaxed = true)
        val impresion = ImpresionDePedidoEnLinea(repo, dispatcher, printers, configRepo, storage)
        assertFalse("sigue sin red: no hay cocina", impresion.puedeIntentar("p1"))
        assertEquals("antes de saltarse el papel se volvió a pedir la configuración de A", 3, descargasDeA)
    }

    // MARK: - Ronda 5 · Familia 2 (Ruling 80): un «no hay cocina» descargado también se vuelve a preguntar

    /**
     * La caja DESCARGÓ del SERVIDOR una configuración sin cocina. Durante el turno el dueño agrega y liga la única impresora de cocina en el
     * panel. Sin reiniciar y sin otra venta (una caja que sólo atiende pedidos en línea), la siguiente vuelta pasado a lo más un intervalo
     * vuelve a pedir la configuración y la comanda sale. Dentro del intervalo no se vuelve a pedir.
     */
    @Test
    fun `R5 Family 2 a downloaded no-kitchen answer is asked again within one interval and the ticket prints without a restart or a sale`() =
        kotlinx.coroutines.runBlocking {
            val api = mockk<com.avoqado.pos.core.data.network.ApiService>()
            val cache = mockk<com.avoqado.pos.core.data.local.PayloadCache>(relaxed = true)
            coEvery { cache.load(any(), any()) } returns null
            val sinCocina = PrintConfig(printers = listOf(PrinterInfo("pr_caja", "Caja", "NETWORK", "192.168.1.9:9100")))
            val conCocina = PrintConfig(
                printers = listOf(PrinterInfo("pr_cocina", "Cocina", "NETWORK", "192.168.1.50:9100")),
                stations = listOf(StationInfo("st", "Cocina", printerId = "pr_cocina")),
            )
            var enElPanel = sinCocina
            var descargas = 0
            coEvery { api.getPrintConfig("v1") } answers { descargas++; com.avoqado.pos.printing.routing.PrintConfigResponse(true, enElPanel) }
            val configRepo = com.avoqado.pos.printing.routing.PrintConfigRepository(api, cache)
            configRepo.refresh("v1")
            assertTrue("descargada del SERVIDOR, sin cocina", configRepo.descargadaDelServidor("v1"))
            coEvery { repo.reclamarComanda("p1", "dev-1") } returns ReclamoDeImpresion(true)
            coEvery { repo.confirmPrint("p1", "dev-1") } returns true
            val despacho = Despacho()
            // El cableado de producción, con el reloj de la prueba.
            val impresion = ImpresionDePedidoEnLinea(
                repositorio = repo,
                hayImpresoraDeCocina = { hayImpresoraDeCocina(false, configRepo.getCurrentConfig()) },
                venueId = { "v1" },
                despachar = { _, _, _, _, _, _ -> despacho.llamadas++; despacho.estado },
                reloj = { ahora },
                configSinDescargar = { !configRepo.descargadaDelServidor("v1") },
                refrescarConfig = { configRepo.refreshConTope("v1") },
            )
            assertFalse("la descarga recién llegada dice que no", impresion.puedeIntentar("p1"))
            assertEquals(1, descargas)
            enElPanel = conCocina // el dueño agrega y liga la impresora de cocina en el panel
            ahora += 10_000
            assertFalse("dentro del intervalo no se vuelve a pedir", impresion.puedeIntentar("p1"))
            assertEquals(1, descargas)
            ahora += 21_000
            assertTrue("pasado el intervalo se vuelve a pedir y ya hay cocina", impresion.puedeIntentar("p1"))
            assertEquals(2, descargas)
            assertEquals(ResultadoImpresion.Impresa, impresion.imprimirSiToca(pedido(), "dev-1"))
            assertEquals(1, despacho.llamadas)
        }

    /**
     * D661 · Ruling 94 (Codex ANDROID r4): el vigilante y «Reimprimir», en hilos distintos y justo al vencer el intervalo, leían el mismo
     * plazo vencido antes de que cualquiera lo apartara y los dos descargaban la configuración. El turno se aparta de una vez: un
     * intervalo, una descarga. La prueba junta a los dos dos veces: al entrar (antes de leer el plazo; ahí no hay candado y siempre se
     * encuentran) y en el reloj, justo después de leerlo: si el turno no es atómico, los dos lo leyeron vencido; si lo es, el segundo espera
     * el candado, ese encuentro no ocurre (medio segundo y sigue) y al entrar ya ve la revisión del primero.
     */
    @Test
    fun `R94 the watcher and Reimprimir at the edge of the interval share one download`() = kotlinx.coroutines.runBlocking {
        val descargas = java.util.concurrent.atomic.AtomicInteger()
        // El reloj sólo junta a los dos DESPUÉS de que entraron (el vigilante también lo lee antes, para su descanso).
        val yaEntraron = java.util.concurrent.atomic.AtomicBoolean(false)
        val alEntrar = java.util.concurrent.CyclicBarrier(2) { yaEntraron.set(true) }
        val trasLeerElPlazo = java.util.concurrent.CyclicBarrier(2)
        val enCarrera = java.util.concurrent.atomic.AtomicBoolean(false)
        val preguntasDeCocina = java.util.concurrent.atomic.AtomicInteger()
        val impresion = ImpresionDePedidoEnLinea(
            repositorio = repo,
            hayImpresoraDeCocina = {
                // Las dos primeras preguntas de la carrera son la entrada de cada camino.
                if (enCarrera.get() && preguntasDeCocina.incrementAndGet() <= 2) alEntrar.await(10, java.util.concurrent.TimeUnit.SECONDS)
                false
            },
            venueId = { "v1" },
            despachar = { _, _, _, _, _, _ -> null },
            reloj = {
                if (yaEntraron.get()) runCatching { trasLeerElPlazo.await(500, java.util.concurrent.TimeUnit.MILLISECONDS) }
                ahora
            },
            configSinDescargar = { true },
            refrescarConfig = { descargas.incrementAndGet() },
        )
        assertFalse(impresion.puedeIntentar("p2"))
        assertEquals(1, descargas.get())
        ahora += 30_000 // justo en el borde: el plazo de los dos ya venció
        enCarrera.set(true)
        val delVigilante = async(kotlinx.coroutines.Dispatchers.IO) { impresion.puedeIntentar("p2") }
        val deReimprimir = async(kotlinx.coroutines.Dispatchers.IO) { impresion.reimprimir(pedido()) }
        assertFalse(delVigilante.await())
        assertEquals(ResultadoImpresion.NoSalio, deReimprimir.await())
        assertEquals("un intervalo, una descarga", 2, descargas.get())
    }

    @Test
    fun `a business printer that is only the receipt printer gives no claim`() {
        val recibo = PrinterInfo("pr_caja", "Caja", "NETWORK", "192.168.1.9:9100")
        val cocina = PrinterInfo("pr_cocina", "Cocina", "NETWORK", "192.168.1.50:9100")
        // Impresora activa sin estación: es la de recibos.
        assertFalse(hayImpresoraDeCocina(false, PrintConfig(printers = listOf(recibo))))
        // Con estación activa que la usa: es de cocina.
        assertTrue(hayImpresoraDeCocina(false, PrintConfig(printers = listOf(recibo, cocina), stations = listOf(StationInfo("st", "Cocina", printerId = "pr_cocina")))))
        // Estación apagada o impresora apagada: no cuenta.
        assertFalse(hayImpresoraDeCocina(false, PrintConfig(printers = listOf(cocina), stations = listOf(StationInfo("st", "Cocina", printerId = "pr_cocina", active = false)))))
        assertFalse(hayImpresoraDeCocina(false, PrintConfig(printers = listOf(cocina.copy(active = false)), stations = listOf(StationInfo("st", "Cocina", printerId = "pr_cocina")))))
        // Una cocina local del aparato basta.
        assertTrue(hayImpresoraDeCocina(true, PrintConfig()))
    }

    /** hz:a5bfc2b4:D1: sólo es «no hay comandas» si nadie en el negocio las puede recibir, ni en papel ni en pantalla. */
    @Test
    fun `P1 un negocio sin cocina no tiene impresora de cocina, ni aqui ni en el panel, ni una estacion con pantalla`() {
        val recibo = PrinterInfo("pr_caja", "Caja", "NETWORK", "192.168.1.9:9100")
        val cocina = PrinterInfo("pr_cocina", "Cocina", "NETWORK", "192.168.1.50:9100")
        val barra = StationInfo("st", "Barra")
        assertTrue(sinCocina(false, PrintConfig()))
        assertTrue("la de los recibos no cuenta", sinCocina(false, PrintConfig(printers = listOf(recibo), stations = listOf(barra))))
        assertTrue("una pantalla apagada tampoco", sinCocina(false, PrintConfig(stations = listOf(barra.copy(hasKitchenDisplay = true, active = false)))))
        assertFalse("la guardada en esta caja", sinCocina(true, PrintConfig()))
        assertFalse("la del panel", sinCocina(false, PrintConfig(printers = listOf(cocina), stations = listOf(barra.copy(printerId = "pr_cocina")))))
        assertFalse("con pantalla", sinCocina(false, PrintConfig(stations = listOf(barra.copy(hasKitchenDisplay = true)))))
    }

    @Test
    fun `an order with no items is never claimed`() = runTest {
        val despacho = Despacho()
        val resultado = armar(despacho).imprimirSiToca(pedido(emptyList()), "dev-1")
        assertEquals(ResultadoImpresion.NoSalio, resultado)
        assertEquals(0, despacho.llamadas)
        coVerify(exactly = 0) { repo.reclamarComanda(any(), any()) }
    }

    @Test
    fun `the payment line of the header is marked bold and the others are not`() {
        val cobrar = encabezadoDeComanda(pedido().copy(remainingCents = 18550))
        assertTrue(cobrar.single { it.contains("Cobrar al recoger") }.startsWith(MARCA_NEGRITA_ENCABEZADO))
        assertEquals(listOf("Ana", "5512345678"), cobrar.filterNot { it.contains("Cobrar al recoger") })
        val pagado = encabezadoDeComanda(pedido().copy(paymentStatus = "PAID", remainingCents = 0))
        assertTrue(pagado.single { it.contains("Pagado") }.startsWith(MARCA_NEGRITA_ENCABEZADO))
    }

    // MARK: - Permisos 4e-1 (hz:1c2e2347:D7): el PIN con que se aceptó también saca la comanda

    private var personaEnSesion: String? = "persona-1"

    private fun armarConPersona() = ImpresionDePedidoEnLinea(
        repositorio = repo,
        hayImpresoraDeCocina = { true },
        venueId = { "v1" },
        despachar = { _, _, _, _, _, _ -> EstadoDeComanda.Salio },
        reloj = { ahora },
        personaEnSesion = { personaEnSesion },
    )

    @Test
    fun `P1 el PIN recordado de quien esta en la sesion reclama y confirma y se olvida al confirmar`() = runTest {
        coEvery { repo.reclamarComanda("p1", "dev-1", "tok") } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmarComanda("p1", "dev-1", "tok") } returns ConfirmacionDeComanda.CONFIRMADA
        coEvery { repo.reclamarComanda("p1", "dev-1", null) } returns ReclamoDeImpresion(false)
        val sut = armarConPersona()
        sut.recordarAutorizacionDeComanda("p1", "persona-1", "tok")
        assertEquals(ResultadoImpresion.Impresa, sut.imprimirSiToca(pedido(), "dev-1"))
        // Ya confirmada: el siguiente intento va sin el token, con los permisos propios de hoy.
        assertEquals(ResultadoImpresion.OtroAparato, sut.imprimirSiToca(pedido(), "dev-1"))
        coVerify(exactly = 1) { repo.reclamarComanda("p1", "dev-1", "tok") }
        coVerify(exactly = 1) { repo.reclamarComanda("p1", "dev-1", null) }
        coVerify(exactly = 0) { repo.confirmPrint(any(), any(), any()) }
    }

    @Test
    fun `P1 con otra persona en la sesion la comanda sale sin el PIN de la anterior`() = runTest {
        coEvery { repo.reclamarComanda("p1", "dev-1", null) } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint("p1", "dev-1", null) } returns true
        val sut = armarConPersona()
        sut.recordarAutorizacionDeComanda("p1", "persona-1", "tok")
        personaEnSesion = "persona-2"
        assertEquals(ResultadoImpresion.Impresa, sut.imprimirSiToca(pedido(), "dev-1"))
        personaEnSesion = null
        assertEquals(ResultadoImpresion.Impresa, sut.imprimirSiToca(pedido(), "dev-1"))
        coVerify(exactly = 0) { repo.reclamarComanda(any(), any(), "tok") }
        coVerify(exactly = 0) { repo.confirmarComanda(any(), any(), any()) }
    }

    @Test
    fun `P1 si cambia la persona entre el reclamo y la confirmacion la confirmacion va sin el PIN de la anterior`() = runTest {
        coEvery { repo.reclamarComanda("p1", "dev-1", "tok") } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint("p1", "dev-1", null) } returns true
        val sut = ImpresionDePedidoEnLinea(
            repositorio = repo,
            hayImpresoraDeCocina = { true },
            venueId = { "v1" },
            // Cambio de usuario a media impresión: ya reclamó con el PIN de persona-1, pero al confirmar manda persona-2.
            despachar = { _, _, _, _, _, _ -> personaEnSesion = "persona-2"; EstadoDeComanda.Salio },
            reloj = { ahora },
            personaEnSesion = { personaEnSesion },
        )
        sut.recordarAutorizacionDeComanda("p1", "persona-1", "tok")
        assertEquals(ResultadoImpresion.Impresa, sut.imprimirSiToca(pedido(), "dev-1"))
        coVerify(exactly = 1) { repo.confirmPrint("p1", "dev-1", null) }
        coVerify(exactly = 0) { repo.confirmarComanda(any(), any(), any()) }
    }

    @Test
    fun `P1 el PIN que ya no sirve al reclamar se olvida y el siguiente intento va sin el`() = runTest {
        coEvery { repo.reclamarComanda("p1", "dev-1", "tok") } returns ReclamoDeImpresion(false, pinNoSirve = true)
        coEvery { repo.reclamarComanda("p1", "dev-1", null) } returns ReclamoDeImpresion(false)
        val sut = armarConPersona()
        sut.recordarAutorizacionDeComanda("p1", "persona-1", "tok")
        assertEquals(ResultadoImpresion.OtroAparato, sut.imprimirSiToca(pedido(), "dev-1"))
        assertEquals(ResultadoImpresion.OtroAparato, sut.imprimirSiToca(pedido(), "dev-1"))
        coVerify(exactly = 1) { repo.reclamarComanda("p1", "dev-1", "tok") }
        coVerify(exactly = 1) { repo.reclamarComanda("p1", "dev-1", null) }
    }

    @Test
    fun `P1 el PIN que ya no sirve al confirmar se olvida`() = runTest {
        coEvery { repo.reclamarComanda("p1", "dev-1", "tok") } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmarComanda("p1", "dev-1", "tok") } returns ConfirmacionDeComanda.PIN_NO_SIRVE
        coEvery { repo.reclamarComanda("p1", "dev-1", null) } returns ReclamoDeImpresion(false)
        val sut = armarConPersona()
        sut.recordarAutorizacionDeComanda("p1", "persona-1", "tok")
        assertEquals(ResultadoImpresion.Impresa, sut.imprimirSiToca(pedido(), "dev-1"))
        sut.confirmarLoQueYaSalio("dev-1") // contestó: no se insiste sin el PIN
        coVerify(exactly = 0) { repo.confirmPrint(any(), any(), any()) }
        sut.imprimirSiToca(pedido(), "dev-1")
        coVerify(exactly = 1) { repo.reclamarComanda("p1", "dev-1", "tok") }
        coVerify(exactly = 1) { repo.reclamarComanda("p1", "dev-1", null) }
    }

    // MARK: - Se adelantó aquí con «Preparar ya» y su comanda no sale (hz:a5bfc2b4:D1)

    /** Lo que dice la franja: folio -> impresoras que faltaron. Sin impresoras = no salió nada. */
    private fun ImpresionDePedidoEnLinea.avisos() = incompletas.value.map { it.pedido.orderNumber to it.faltan }

    private val noSalio = listOf("W-17" to emptyList<String>())

    /** El vigilante lee la lista [segundos] después de la vez anterior; el SERVIDOR pide la comanda de [ids]. Devuelve lo que dice la franja. */
    private fun ImpresionDePedidoEnLinea.lee(segundos: Int, vararg ids: String): List<Pair<String, List<String>>> {
        ahora += segundos * 1_000L
        revisarAdelantados(ids.toSet())
        return avisos()
    }

    @Test
    fun `P1 la de uno adelantado aqui que falla en esta caja avisa en ese momento y hasta que salga en otra`() = runTest {
        coEvery { repo.reclamarComanda("p1", "dev-1") } returns ReclamoDeImpresion(true)
        val sut = armar(Despacho(EstadoDeComanda.NoSalio(listOf("Cocina"), "sin papel", "W-17")))
        sut.adelantadoAqui(pedido())
        assertTrue("todavía no se intenta", sut.lee(0, "p1").isEmpty())
        assertEquals(ResultadoImpresion.NoSalio, sut.imprimirSiToca(pedido(), "dev-1"))
        assertEquals(noSalio, sut.avisos())
        assertEquals("sólo se ve en su sucursal", "v1", sut.incompletas.value.single().sucursal)

        // El SERVIDOR no la pide mientras vive el reclamo de ESTA caja (90 s): eso no es que haya salido en otra.
        assertEquals(noSalio, sut.lee(30))
        assertEquals(noSalio, sut.lee(59))
        assertEquals("venció y la vuelve a pedir", noSalio, sut.lee(31, "p1"))
        assertTrue("otra caja la sacó", sut.lee(30).isEmpty())
    }

    @Test
    fun `P1 si el SERVIDOR contesto que no lo adelanto, no avisa como adelantado`() = runTest {
        val sut = armar(hayImpresora = false)
        sut.adelantadoAqui(pedido())
        sut.noSeAdelanto("p1")
        sut.lee(0, "p1")
        assertTrue(sut.lee(60, "p1").isEmpty())
        sut.adelantadoAqui(pedido())
        assertEquals("otro toque, éste sin respuesta", noSalio, sut.lee(1, "p1"))
    }

    /** Sin impresora de cocina, o el reclamo no se concedió: lo ganó otra caja, el SERVIDOR lo negó (403) o se perdió la respuesta. */
    @Test
    fun `P1 la que esta caja no puede sacar avisa solo si nadie la saca en 45 segundos`() = runTest {
        coEvery { repo.reclamarComanda("p1", "dev-1") } returns ReclamoDeImpresion(false)
        for (hayImpresora in listOf(false, true)) {
            val sut = armar(hayImpresora = hayImpresora)
            sut.adelantadoAqui(pedido())
            assertTrue("se tocó sin señal: cuenta desde que el SERVIDOR la pide", sut.lee(300, "p1").isEmpty())
            sut.imprimirSiToca(pedido(), "dev-1")
            assertTrue("las demás cajas leen cada 30 s", sut.lee(44, "p1").isEmpty())
            assertEquals(noSalio, sut.lee(1, "p1"))
            assertEquals("uno por pedido", noSalio, sut.lee(30, "p1"))
            assertTrue("otra caja la sacó", sut.lee(30).isEmpty())
            assertEquals("esa caja tampoco pudo: ya no se espera otra vez", noSalio, sut.lee(90, "p1"))
        }
    }

    @Test
    fun `P1 ni la que salio aqui, ni la de otro pedido, ni la que ya se ve en la pantalla de cocina avisan`() = runTest {
        coEvery { repo.reclamarComanda("p1", "dev-1") } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint("p1", "dev-1") } returns null // salió y se perdió la confirmación: el SERVIDOR la vuelve a pedir
        val salio = armar()
        salio.adelantadoAqui(pedido())
        salio.lee(0, "p1")
        assertEquals(ResultadoImpresion.Impresa, salio.imprimirSiToca(pedido(), "dev-1"))
        assertTrue(salio.lee(120, "p1").isEmpty())

        val noSeAdelantoAqui = armar(Despacho(EstadoDeComanda.NoSalio(listOf("Cocina"), "sin papel", "W-17")))
        noSeAdelantoAqui.lee(0, "p1")
        assertEquals(ResultadoImpresion.NoSalio, noSeAdelantoAqui.imprimirSiToca(pedido(), "dev-1"))
        assertTrue("como siempre", noSeAdelantoAqui.lee(120, "p1").isEmpty())

        val conPantalla = armar(Despacho(EstadoDeComanda.NoSalio(listOf("Cocina"), "sin papel", "W-17")), enPantalla = { true })
        conPantalla.adelantadoAqui(pedido())
        conPantalla.lee(0, "p1")
        assertEquals(ResultadoImpresion.NoSalio, conPantalla.imprimirSiToca(pedido(), "dev-1"))
        assertTrue("la cocina ya la tiene enfrente", conPantalla.lee(120, "p1").isEmpty())
    }

    /** hz:d97109a2:D7: ese aviso lo quita el papel o una persona, nunca la lista: ya está confirmada y el SERVIDOR no la vuelve a pedir. */
    @Test
    fun `P1 la de uno adelantado aqui que falto en una impresora conserva su aviso de siempre`() = runTest {
        coEvery { repo.reclamarComanda("p1", "dev-1") } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint("p1", "dev-1") } returns true
        val loQueFalta = TrabajoPendiente(
            planes = emptyList(), config = PrintConfig(), orderNumber = "W-17", orderType = "", serverName = null, comboNames = emptyMap(), venueId = "v1", orderId = "p1",
        )
        val sut = armar(Despacho(EstadoDeComanda.NoSalio(listOf("Barra"), "no contesta", "W-17", loQueFalta, algoSalio = true)))
        sut.adelantadoAqui(pedido())
        sut.lee(0, "p1")
        assertEquals(ResultadoImpresion.Parcial(listOf("Barra")), sut.imprimirSiToca(pedido(), "dev-1"))
        assertEquals(listOf("W-17" to listOf("Barra")), sut.lee(120))
    }

    @Test
    fun `P1 tras Entendido no se vuelve a decir aunque la comanda siga sin salir`() = runTest {
        val sut = armar(hayImpresora = false)
        sut.adelantadoAqui(pedido())
        sut.lee(0, "p1")
        assertEquals(noSalio, sut.lee(45, "p1"))
        sut.entendido("p1")
        assertTrue(sut.lee(300, "p1").isEmpty())
    }

    /** El vigilante la imprime en otro hilo: el toque puede caer entre que ve que falló y que lo dice. Ese aviso ya no lo quitaría nadie. */
    @Test
    fun `P1 un Entendido en el instante en que la impresora falla no deja el aviso puesto`() = runTest {
        coEvery { repo.reclamarComanda("p1", "dev-1") } returns ReclamoDeImpresion(true)
        lateinit var sut: ImpresionDePedidoEnLinea
        lateinit var toque: Thread
        sut = armar(Despacho(EstadoDeComanda.NoSalio(listOf("Cocina"), "sin papel", "W-17")), enPantalla = {
            toque = thread { sut.entendido("p1") }.apply { join(500) }
            false
        })
        sut.adelantadoAqui(pedido())
        assertEquals(ResultadoImpresion.NoSalio, sut.imprimirSiToca(pedido(), "dev-1"))
        toque.join()
        assertTrue(sut.avisos().isEmpty())
    }

    @Test
    fun `P1 se ve en la pantalla de cocina solo si la tienen todas sus estaciones`() {
        val config = PrintConfig(
            stations = listOf(
                StationInfo("cocina", "Cocina", hasKitchenDisplay = true), StationInfo("barra", "Barra", printerId = "p"), StationInfo("tienda", "Tienda", sendsComanda = false),
            ),
            categoryRouting = listOf(CategoryRoute("cat-1", "cocina"), CategoryRoute("cat-2", "barra"), CategoryRoute("cat-3", "tienda")),
        )
        val taco = renglon("Taco", 1)
        val botella = renglon("Agua", 1, productId = "prod-3", categoryId = "cat-3")
        val jugo = renglon("Jugo", 1, productId = "prod-2", categoryId = "cat-2")
        val sinEstacion = renglon("Shake", 1, productId = null, categoryId = null)
        assertTrue(saleEnPantalla(pedido(listOf(taco)), config))
        assertFalse("la barra la recibe en papel", saleEnPantalla(pedido(listOf(taco, jugo)), config))
        assertTrue("lo que no lleva comanda no va a cocina", saleEnPantalla(pedido(listOf(taco, botella)), config))
        assertTrue("sin estación, el SERVIDOR lo pone en todas las pantallas", saleEnPantalla(pedido(listOf(sinEstacion)), config))
        assertFalse("ninguna pantalla", saleEnPantalla(pedido(listOf(sinEstacion)), PrintConfig()))
        assertFalse("la estación está apagada", saleEnPantalla(pedido(listOf(taco)), config.copy(stations = config.stations.map { it.copy(active = false) })))
    }

    @Test
    fun `P1 una falla de red al reclamar o al confirmar conserva el PIN para el siguiente intento`() = runTest {
        // El reclamo sin respuesta (red o 5xx) llega como no reclamado, sin la marca del PIN.
        coEvery { repo.reclamarComanda("p1", "dev-1", "tok") } returnsMany listOf(ReclamoDeImpresion(false), ReclamoDeImpresion(true))
        coEvery { repo.confirmarComanda("p1", "dev-1", "tok") } returnsMany
            listOf(ConfirmacionDeComanda.SIN_CONFIRMAR, ConfirmacionDeComanda.NO_QUEDO, ConfirmacionDeComanda.CONFIRMADA)
        val sut = armarConPersona()
        sut.recordarAutorizacionDeComanda("p1", "persona-1", "tok")
        assertEquals(ResultadoImpresion.OtroAparato, sut.imprimirSiToca(pedido(), "dev-1"))
        repeat(3) { assertEquals(ResultadoImpresion.Impresa, sut.imprimirSiToca(pedido(), "dev-1")) }
        coVerify(exactly = 4) { repo.reclamarComanda("p1", "dev-1", "tok") }
        coVerify(exactly = 0) { repo.reclamarComanda("p1", "dev-1", null) }
    }

    // MARK: - Lo que ya salió aquí se confirma, no se imprime otra vez (hz:a5bfc2b4:D1)

    @Test
    fun `P1 la que salio y no tuvo respuesta se confirma con el PIN de quien este en la sesion en ese momento`() = runTest {
        coEvery { repo.reclamarComanda("p1", "dev-1", "tok") } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmarComanda("p1", "dev-1", "tok") } returns ConfirmacionDeComanda.SIN_CONFIRMAR
        coEvery { repo.confirmPrint("p1", "dev-1", null) } returnsMany listOf(null, true)
        val sut = armarConPersona()
        sut.recordarAutorizacionDeComanda("p1", "persona-1", "tok")
        assertEquals(ResultadoImpresion.Impresa, sut.imprimirSiToca(pedido(), "dev-1"))
        sut.confirmarLoQueYaSalio("dev-1")
        personaEnSesion = "persona-2"
        repeat(3) { sut.confirmarLoQueYaSalio("dev-1") }
        coVerify(exactly = 2) { repo.confirmarComanda("p1", "dev-1", "tok") }
        coVerify(exactly = 2) { repo.confirmPrint("p1", "dev-1", null) } // la segunda ya tuvo respuesta
    }

    @Test
    fun `P1 mientras su confirmacion sigue en camino no se manda otra`() = runTest {
        val respuesta = CompletableDeferred<Boolean?>()
        var mandadas = 0
        coEvery { repo.reclamarComanda("p1", "dev-1") } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint("p1", "dev-1") } coAnswers { mandadas++; respuesta.await() }
        val sut = armar()
        val primera = async { sut.imprimirSiToca(pedido(), "dev-1") }
        testScheduler.runCurrent()
        val otra = async { sut.confirmarLoQueYaSalio("dev-1") }
        testScheduler.runCurrent()
        val conLaPrimeraEnCamino = mandadas
        respuesta.complete(null)
        assertEquals(ResultadoImpresion.Impresa, primera.await())
        otra.await()
        assertEquals(1, conLaPrimeraEnCamino)
        sut.confirmarLoQueYaSalio("dev-1")
        assertEquals(2, mandadas)
    }

    @Test
    fun `P1 si cambian de sucursal mientras confirma varias, las que faltan se quedan para cuando vuelvan`() = runTest {
        var venue = "v1"
        var contesta: () -> Boolean? = { null }
        coEvery { repo.reclamarComanda(any(), any()) } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint(any(), any()) } coAnswers { contesta() }
        val sut = ImpresionDePedidoEnLinea(repo, { true }, { venue }, { _, _, _, _, _, _ -> EstadoDeComanda.Salio })
        for (id in listOf("p1", "p2")) sut.imprimirSiToca(pedido().copy(orderId = id), "dev-1")
        contesta = { venue = "v2"; true }
        sut.confirmarLoQueYaSalio("dev-1")
        coVerify(exactly = 1) { repo.confirmPrint("p2", "dev-1") }
        venue = "v1"
        sut.confirmarLoQueYaSalio("dev-1")
        coVerify(exactly = 2) { repo.confirmPrint("p1", "dev-1") }
        coVerify(exactly = 2) { repo.confirmPrint("p2", "dev-1") }
    }

    @Test
    fun `P2 recuerda las ultimas 200 que salieron aqui`() = runTest {
        coEvery { repo.reclamarComanda(any(), any()) } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint(any(), any()) } returns null
        val despacho = Despacho()
        val sut = armar(despacho)
        for (i in 0..200) sut.imprimirSiToca(pedido().copy(orderId = "p$i"), "dev-1")
        assertEquals(201, despacho.llamadas)
        sut.imprimirSiToca(pedido().copy(orderId = "p1"), "dev-1")
        assertEquals("sigue recordada", 201, despacho.llamadas)
        sut.imprimirSiToca(pedido().copy(orderId = "p0"), "dev-1")
        assertEquals("la más vieja ya no cabe", 202, despacho.llamadas)
    }
}
