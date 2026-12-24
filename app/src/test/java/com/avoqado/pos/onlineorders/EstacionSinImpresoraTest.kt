package com.avoqado.pos.onlineorders

import android.os.SystemClock
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.kds.data.AvisosDeReparto
import com.avoqado.pos.kds.data.ImpresionDeComandasDeReparto
import com.avoqado.pos.kds.data.KDSRepository
import com.avoqado.pos.kds.domain.KDSOrder
import com.avoqado.pos.kds.domain.KDSOrderItem
import com.avoqado.pos.kds.domain.KDSOrderStatus
import com.avoqado.pos.onlineorders.data.ImpresionDePedidoEnLinea
import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.onlineorders.data.ResultadoImpresion
import com.avoqado.pos.onlineorders.domain.ComandaPorImprimir
import com.avoqado.pos.onlineorders.domain.ConteosPorPagar
import com.avoqado.pos.onlineorders.domain.CursoresPorPagar
import com.avoqado.pos.onlineorders.domain.ListaPorPagar
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.OnlineOrderItem
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.onlineorders.domain.ReclamoDeImpresion
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.ReintentoDeComanda
import com.avoqado.pos.printing.data.model.KitchenTicketData
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.printing.routing.CategoryRoute
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.PrinterInfo
import com.avoqado.pos.printing.routing.RoutableItem
import com.avoqado.pos.printing.routing.StationInfo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.IOException
import java.time.Instant
import javax.inject.Provider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * hz:a5bfc2b4:D1: un pedido en línea con productos de una estación sin impresora en esta caja. Lo que no lleva papel («No lleva comanda» o «sólo
 * pantalla») no deja la comanda como «no salió»; lo que sí lleva se avisa, y su hoja sale UNA vez. Todo es de verdad menos el SERVIDOR y las
 * impresoras: la caja no tiene ninguna guardada y «Shakes» es de red, del panel.
 */
class EstacionSinImpresoraTest {

    private val repo = mockk<OnlineOrdersRepository>()
    private val impresoras = mockk<PrinterService>(relaxed = true)
    private val configuracion = mockk<PrintConfigRepository>(relaxed = true)
    private val sesion = mockk<SecureStorage>()
    private val papel = mutableListOf<String>()
    private val apagadas = mutableSetOf<String>()
    private var reloj = 0L

    private lateinit var despachador: ComandaDispatcher
    private lateinit var enLinea: ImpresionDePedidoEnLinea

    private val shakes = StationInfo("st-shakes", "Shakes", printerId = "pr-shakes")
    private val vitrina = StationInfo("st-vitrina", "Vitrina", sendsComanda = false)
    private val pantalla = StationInfo("st-pantalla", "Cocina", hasKitchenDisplay = true)

    /** Su impresora es la USB de otra caja: aquí el panel no trae a dónde mandarle. */
    private val barra = StationInfo("st-barra", "Barra")

    /** Con pantalla y, además, la impresora integrada de otra caja: la cocina ya la ve y su hoja se debe igual. */
    private val barraConPantalla = StationInfo("st-barra-3", "Barra", printerId = "pr-integrada", hasKitchenDisplay = true)

    /** Cada producto va a la estación de su categoría, que se llama igual que la estación. */
    private fun conEstaciones(vararg estaciones: StationInfo) {
        val config = PrintConfig(
            printers = listOf(PrinterInfo("pr-shakes", "Shakes", "NETWORK", "10.0.0.5:9100"), PrinterInfo("pr-integrada", "Integrada", "POS_INTERNAL"),
                PrinterInfo("pr-usb", "USB", "USB_SPOOLER", "la-de-otra-caja"), PrinterInfo("pr-bt", "Azul", "BLUETOOTH", "00:11:22:33:44:55")),
            stations = estaciones.toList(), categoryRouting = estaciones.map { CategoryRoute("de-${it.id}", it.id) },
        )
        every { configuracion.getCurrentConfig() } returns config
        coEvery { configuracion.savedConfig("v1") } returns config
    }

    @Before
    fun armar() {
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } answers { reloj }
        every { sesion.venueId } returns "v1"
        every { impresoras.savedPrinters } returns MutableStateFlow(emptyList())
        every { impresoras.getPrinters(any()) } returns emptyList()
        every { impresoras.getDefaultPrinter(any()) } returns null
        coEvery { impresoras.internalPrinterForRouting() } returns null
        every { impresoras.estaEmparejada(any()) } returns false
        coEvery { impresoras.printKitchenTicket(any(), any()) } coAnswers {
            val nombre = secondArg<SavedPrinter>().name
            if (nombre in apagadas) throw IOException("no contesta")
            papel += "$nombre: " + firstArg<KitchenTicketData>().items.joinToString { it.name }
        }
        coEvery { repo.reclamarComanda(any(), any()) } returns ReclamoDeImpresion(true)
        coEvery { repo.confirmPrint(any(), any()) } returns true
        despachador = ComandaDispatcher(
            configuracion, ReintentoDeComanda(ComandaPrinter(impresoras), esperar = {}, reporteDeComandas = mockk(relaxed = true)), impresoras,
        )
        enLinea = ImpresionDePedidoEnLinea(repo, despachador, impresoras, configuracion, sesion)
    }

    @After fun soltar() = unmockkStatic(SystemClock::class)

    /** Un pedido con un producto de cada estación; null = sin estación. [deSalida]: el SERVIDOR la pide sola; si no, «Mi equipo». */
    private fun pedido(vararg estaciones: StationInfo?, id: String = "p1", deSalida: Boolean = true) = OnlineOrder(
        orderId = id, onlineOrderId = "o-$id", orderNumber = "W7K3P", status = OnlineOrderStatus.ACCEPTED,
        paymentMode = "PAY_AT_PICKUP", paymentStatus = "PAID", customerName = "Ana", customerPhone = null, note = null,
        createdAt = Instant.parse("2026-12-15T10:00:00Z"), acceptDeadlineAt = null, estimatedReadyAt = null,
        totalCents = 20000, remainingCents = 0, needsPrint = true, requiresAcceptance = !deSalida, esDeSalida = deSalida,
        items = estaciones.map { OnlineOrderItem(null, it?.let { e -> "de-${e.id}" }, "de ${it?.name ?: "nadie"}", 1, null, emptyList()) },
    )

    private fun avisos() = enLinea.incompletas.value.map { it.pedido.orderNumber to it.faltan }

    private fun confirmadas(veces: Int) = coVerify(exactly = veces) { repo.confirmPrint(any(), any()) }

    // MARK: - Lo que falta no lleva papel

    @Test
    fun `P1 shake y agua que no lleva comanda sale una hoja, se confirma y no se avisa`() = runTest {
        conEstaciones(shakes, vitrina)
        assertEquals(ResultadoImpresion.Impresa, enLinea.imprimirSiToca(pedido(shakes, vitrina), "dev-1"))
        assertEquals(listOf("Shakes: de Shakes"), papel)
        assertTrue(avisos().isEmpty())
        confirmadas(1)
    }

    @Test
    fun `P1 si nada lleva comanda se confirma sin papel, y a mano no dice que salio`() = runTest {
        conEstaciones(shakes, vitrina)
        val agua = pedido(vitrina)
        assertEquals(ResultadoImpresion.Impresa, enLinea.imprimirSiToca(agua, "dev-1"))
        assertTrue(papel.isEmpty() && avisos().isEmpty())
        confirmadas(1)
        assertEquals("«Comanda enviada a la impresora» sería mentira", ResultadoImpresion.NoSalio, enLinea.reimprimir(agua))
        assertTrue(avisos().isEmpty())
    }

    @Test
    fun `P1 shake y otra estacion que solo tiene pantalla se confirma y no se avisa`() = runTest {
        conEstaciones(shakes, pantalla)
        for (deSalida in listOf(true, false)) {
            assertEquals(ResultadoImpresion.Impresa, enLinea.imprimirSiToca(pedido(shakes, pantalla, id = "p-$deSalida", deSalida = deSalida), "dev-1"))
        }
        assertEquals(List(2) { "Shakes: de Shakes" }, papel)
        assertTrue(avisos().isEmpty())
        confirmadas(2)
        assertEquals(ResultadoImpresion.Impresa, enLinea.reimprimir(pedido(shakes, pantalla)))
    }

    /** Confirmado sin papel, el SERVIDOR lo entregaría solo a su hora si ya está pagado; hoy espera «Listo» o «Entregado». */
    @Test
    fun `P1 uno de Mi equipo sin ni una hoja no se confirma, y el que el SERVIDOR pide solo si`() = runTest {
        conEstaciones(shakes, pantalla, vitrina)
        for (estacion in listOf(pantalla, vitrina)) {
            val normal = pedido(estacion, id = "n-${estacion.id}", deSalida = false)
            assertEquals(ResultadoImpresion.NoSalio, enLinea.imprimirSiToca(normal, "dev-1"))
            assertFalse("en su descanso, como hoy", enLinea.puedeIntentar(normal.orderId))
        }
        confirmadas(0)
        assertEquals(ResultadoImpresion.Impresa, enLinea.imprimirSiToca(pedido(pantalla), "dev-1"))
        assertTrue(papel.isEmpty() && avisos().isEmpty())
        confirmadas(1)
    }

    // MARK: - Con pantalla y con impresora: su hoja se debe

    @Test
    fun `P1 a una con pantalla y la integrada de otra caja se le debe su hoja, y no se avisa porque la cocina ya la ve`() = runTest {
        conEstaciones(barraConPantalla)
        for (deSalida in listOf(true, false)) enLinea.imprimirSiToca(pedido(barraConPantalla, id = "p-$deSalida", deSalida = deSalida), "dev-1")
        reloj += 600_000; enLinea.revisarAdelantados(setOf("p-true"))
        assertTrue(papel.isEmpty() && avisos().isEmpty())
        confirmadas(0)
    }

    @Test
    fun `P1 si aqui sale una y falta la de otra caja no se confirma, y solo se avisa si alguna no se ve en pantalla`() = runTest {
        val shakesConPantalla = shakes.copy(hasKitchenDisplay = true)
        conEstaciones(shakesConPantalla, barraConPantalla)
        val falta = ResultadoImpresion.Parcial(listOf("Barra"), enOtraCaja = true)
        for (deSalida in listOf(true, false)) {
            assertEquals(falta, enLinea.imprimirSiToca(pedido(shakesConPantalla, barraConPantalla, id = "p-$deSalida", deSalida = deSalida), "dev-1"))
        }
        repeat(3) { reloj += 180_000; enLinea.revisarAdelantados(setOf("p-true")) }
        assertEquals(2, papel.size)
        assertTrue(avisos().isEmpty())

        conEstaciones(shakes, barraConPantalla)
        assertEquals(falta, enLinea.imprimirSiToca(pedido(shakes, barraConPantalla, id = "p3"), "dev-1"))
        assertEquals(listOf("W7K3P" to listOf("Barra")), avisos())
        confirmadas(0)
    }

    // MARK: - Falta una que sí lleva papel

    @Test
    fun `P1 falta la de otra caja, su hoja sale una vez aqui, no se confirma y el aviso nombra la estacion`() = runTest {
        conEstaciones(shakes, barra, vitrina)
        val mezcla = pedido(shakes, barra, vitrina)
        assertEquals(ResultadoImpresion.Parcial(listOf("Barra"), enOtraCaja = true), enLinea.imprimirSiToca(mezcla, "dev-1"))
        assertEquals(listOf("W7K3P" to listOf("Barra")), avisos())

        // El SERVIDOR la sigue pidiendo: 2 h de vueltas y ni un reclamo más de esta caja (se lo quitaría a la que tiene la impresora).
        repeat(40) {
            reloj += 180_000
            enLinea.revisarAdelantados(setOf("p1"))
            assertFalse(enLinea.puedeIntentar("p1"))
            assertEquals(ResultadoImpresion.OtroAparato, enLinea.imprimirSiToca(mezcla, "dev-1"))
        }
        assertEquals(1, papel.size)
        assertEquals(listOf("W7K3P" to listOf("Barra")), avisos())
        coVerify(exactly = 1) { repo.reclamarComanda(any(), any()) }
        confirmadas(0)
    }

    @Test
    fun `P1 su aviso se va cuando el SERVIDOR deja de pedirla, vuelve si la pide otra vez, y Entendido lo calla`() = runTest {
        conEstaciones(shakes, barra)
        enLinea.imprimirSiToca(pedido(shakes, barra), "dev-1")
        reloj += 89_000; enLinea.revisarAdelantados(emptySet())
        assertEquals("no la pide porque esta caja la tiene reclamada", 1, avisos().size)
        reloj += 2_000; enLinea.revisarAdelantados(emptySet())
        assertEquals("el SERVIDOR armó esa lista con el reclamo todavía vivo", 1, avisos().size)
        reloj += 14_000; enLinea.revisarAdelantados(emptySet())
        assertTrue("otra caja la sacó", avisos().isEmpty())
        reloj += 90_000; enLinea.revisarAdelantados(setOf("p1"))
        assertEquals("la reclamó otra y tampoco le salió", listOf("W7K3P" to listOf("Barra")), avisos())
        enLinea.entendido("p1")
        reloj += 30_000; enLinea.revisarAdelantados(setOf("p1"))
        assertTrue(avisos().isEmpty())
        assertFalse(enLinea.puedeIntentar("p1"))
    }

    /** Uno de «Mi equipo» el SERVIDOR nunca lo trae en `comandasPorImprimir`: que no lo pida no dice que ya salió. */
    @Test
    fun `P1 uno que se acepto a mano conserva su aviso hasta que alguien lo toca`() = runTest {
        conEstaciones(shakes, barra)
        val aceptado = pedido(shakes, barra, deSalida = false)
        enLinea.imprimirSiToca(aceptado, "dev-1")
        reloj += 600_000; enLinea.revisarAdelantados(emptySet())
        assertEquals(listOf("W7K3P" to listOf("Barra")), avisos())
        assertEquals("la bandeja lo vuelve a pedir en cada vuelta", ResultadoImpresion.OtroAparato, enLinea.imprimirSiToca(aceptado, "dev-1"))
        assertEquals(1, papel.size)

        // Ya le pusieron impresora a «Barra»: «Reimprimir» la saca completa y el aviso se va.
        conEstaciones(shakes, barra.copy(printerId = "pr-shakes"))
        assertEquals(ResultadoImpresion.Impresa, enLinea.reimprimir(enLinea.incompletas.value.single()))
        assertTrue(avisos().isEmpty())
    }

    @Test
    fun `P1 lo que no tiene estacion si lleva papel`() = runTest {
        conEstaciones(shakes, vitrina)
        assertEquals(ResultadoImpresion.Parcial(listOf("SIN ESTACIÓN"), enOtraCaja = true), enLinea.imprimirSiToca(pedido(shakes, null), "dev-1"))
        assertEquals(listOf("W7K3P" to listOf("SIN ESTACIÓN")), avisos())
        confirmadas(0)
    }

    @Test
    fun `P1 decide por estacion y no por nombre`() = runTest {
        val otraBarra = StationInfo("st-barra-2", "Barra", sendsComanda = false)
        conEstaciones(shakes, otraBarra, barra)
        assertEquals(ResultadoImpresion.Impresa, enLinea.imprimirSiToca(pedido(shakes, otraBarra), "dev-1"))
        assertEquals(
            ResultadoImpresion.Parcial(listOf("Barra"), enOtraCaja = true), enLinea.imprimirSiToca(pedido(shakes, barra, id = "p2"), "dev-1"),
        )
    }

    // MARK: - Ninguna de sus hojas sale en esta caja

    /** Reclamarla se la quitaría 90 s a la caja que sí tiene la impresora, y ésta diría que no salió. */
    @Test
    fun `P1 la que solo puede sacar otra caja no se reclama aqui, y si nadie la saca se dice a los 2 min 30 s`() = runTest {
        val conUsb = StationInfo("st-usb", "Barra", printerId = "pr-usb")
        val integrada = StationInfo("st-int", "Barra", printerId = "pr-integrada")
        conEstaciones(shakes, conUsb, integrada, vitrina)
        for (estacion in listOf(conUsb, integrada, null)) {
            assertEquals(ResultadoImpresion.OtroAparato, enLinea.imprimirSiToca(pedido(estacion, vitrina), "dev-1"))
        }
        assertTrue("sin descanso: si le ligan una impresora, sale en la siguiente vuelta", enLinea.puedeIntentar("p1"))
        coVerify(exactly = 0) { repo.reclamarComanda(any(), any()) }

        enLinea.anotarSalidas(
            ListaPorPagar(
                disponible = true, showTile = true, pollSeconds = 30, counts = ConteosPorPagar(0, 1), porPagar = emptyList(),
                porEntregar = listOf(pedido(integrada)), nextCursors = CursoresPorPagar(null, null),
                comandasPorImprimir = listOf(ComandaPorImprimir("p1", "W7K3P")), horaDelServidor = Instant.parse("2026-12-15T10:00:00Z"),
            ),
            "v1",
        )
        enLinea.revisarAdelantados(setOf("p1"))
        reloj = 149_000; enLinea.revisarAdelantados(setOf("p1"))
        assertTrue(avisos().isEmpty())
        reloj = 150_000; enLinea.revisarAdelantados(setOf("p1"))
        assertEquals(listOf("W7K3P" to emptyList<String>()), avisos())
    }

    /** Uno que su paquete dejó en $0: nadie lo cobra, así que el SERVIDOR también se lo pide a todas las cajas. */
    @Test
    fun `P1 la de un pedido en cero que solo puede sacar otra caja tampoco se reclama aqui`() = runTest {
        val integrada = StationInfo("st-int", "Barra", printerId = "pr-integrada")
        conEstaciones(shakes, integrada)
        val enCero = pedido(integrada, deSalida = false).copy(requiresAcceptance = false, totalCents = 0)
        assertEquals(ResultadoImpresion.OtroAparato, enLinea.imprimirSiToca(enCero, "dev-1"))
        coVerify(exactly = 0) { repo.reclamarComanda(any(), any()) }

        assertEquals(ResultadoImpresion.Impresa, enLinea.imprimirSiToca(enCero.copy(orderId = "p2", items = pedido(shakes).items), "dev-1"))
        assertEquals(listOf("Shakes: de Shakes"), papel)
    }

    @Test
    fun `P1 con la impresora en esta caja si se reclama, sea la integrada o una de cocina guardada`() = runTest {
        val integrada = StationInfo("st-int", "Barra", printerId = "pr-integrada")
        conEstaciones(integrada)
        val deAqui = SavedPrinter(id = "deAqui", name = "Guardada", connectionType = "internal", address = "internal", roles = listOf("kitchen"))
        coEvery { impresoras.internalPrinterForRouting() } returns deAqui
        assertEquals(ResultadoImpresion.Impresa, enLinea.imprimirSiToca(pedido(integrada), "dev-1"))

        coEvery { impresoras.internalPrinterForRouting() } returns null
        every { impresoras.savedPrinters } returns MutableStateFlow(listOf(deAqui))
        every { impresoras.getPrinters(any()) } returns listOf(deAqui)
        every { impresoras.getDefaultPrinter(any()) } returns deAqui
        assertEquals(ResultadoImpresion.Impresa, enLinea.imprimirSiToca(pedido(integrada, id = "p2"), "dev-1"))
        assertEquals(listOf("Integrada: de Barra", "Guardada: de Barra"), papel)
        confirmadas(2)
    }

    @Test
    fun `P1 una Bluetooth del panel solo la reclama la caja que la tiene emparejada`() = runTest {
        val azul = StationInfo("st-bt", "Barra", printerId = "pr-bt")
        conEstaciones(azul)
        assertEquals(ResultadoImpresion.OtroAparato, enLinea.imprimirSiToca(pedido(azul), "dev-1"))
        coVerify(exactly = 0) { repo.reclamarComanda(any(), any()) }

        every { impresoras.estaEmparejada("00:11:22:33:44:55") } returns true
        assertEquals(ResultadoImpresion.Impresa, enLinea.imprimirSiToca(pedido(azul), "dev-1"))
        assertEquals(listOf("Azul: de Barra"), papel)
        confirmadas(1)
    }

    // MARK: - Como hoy

    @Test
    fun `P1 si no salio nada de uno de Mi equipo y falta una con papel es como hoy`() = runTest {
        conEstaciones(shakes, barra, vitrina)
        assertEquals(ResultadoImpresion.NoSalio, enLinea.imprimirSiToca(pedido(barra, vitrina, deSalida = false), "dev-1"))
        coVerify(exactly = 1) { repo.reclamarComanda(any(), any()) }
        assertTrue(avisos().isEmpty())
        confirmadas(0)
        assertFalse("en su descanso", enLinea.puedeIntentar("p1"))
    }

    @Test
    fun `P1 si una impresora fallo es como hoy aunque lo demas no lleve papel`() = runTest {
        conEstaciones(shakes, vitrina)
        apagadas += "Shakes"
        assertEquals(ResultadoImpresion.NoSalio, enLinea.imprimirSiToca(pedido(shakes, vitrina), "dev-1"))
        confirmadas(0)
        assertEquals("la de uno de salida que falló aquí se dice ya", listOf("W7K3P" to emptyList<String>()), avisos())
    }

    /** Mesas y mostrador no piden papel para «No lleva comanda»; Uber y Rappi sin ticket de empaque sí lo avisan. Ninguno pasa por aquí. */
    @Test
    fun `P2 mostrador, mesas y reparto siguen igual`() = runTest {
        conEstaciones(shakes, vitrina)
        fun linea(e: StationInfo) = RoutableItem("i-${e.id}", null, "de-${e.id}", "de ${e.name}", 1)
        val lineas = listOf(linea(shakes), linea(vitrina))
        assertEquals(EstadoDeComanda.Salio, despachador.dispatch("v1", lineas, "17", "Mesa 4", omitirSinComanda = true))
        val falto = despachador.dispatch("v1", lineas, "18", "A domicilio", maxIntentos = 1) as EstadoDeComanda.NoSalio
        assertEquals(listOf("Vitrina"), falto.estaciones)

        val kds = mockk<KDSRepository>(relaxed = true)
        every { kds.venueIdActual() } returns "v1"
        coEvery { kds.reclamarImpresion(any(), any()) } returns true
        val cola = mockk<SyncOutbox>(relaxed = true) { every { deviceId } returns "dev-1" }
        val avisosDeReparto = AvisosDeReparto()
        ImpresionDeComandasDeReparto(kds, despachador, configuracion, Provider { cola }, avisosDeReparto).imprimirPendientes(
            listOf(
                KDSOrder(
                    id = "k1", orderId = "o-k1", orderNumber = "U-9", orderType = "Delivery", needsPrint = true, needsAcceptance = false,
                    items = listOf(shakes, vitrina).map { KDSOrderItem(it.id, "de ${it.name}", 1, categoryId = "de-${it.id}") }, createdAt = 1_000,
                    status = KDSOrderStatus.NEW,
                ),
            ),
        )
        coVerify(exactly = 1) { kds.marcarImpresion("k1", "dev-1", "confirm-print") }
        assertEquals(listOf("Vitrina"), avisosDeReparto.avisos.value.single().faltaron)
    }
}
