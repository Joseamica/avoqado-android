package com.avoqado.pos.onlineorders

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.onlineorders.domain.AccionResultado
import com.avoqado.pos.onlineorders.domain.ConteosPorPagar
import com.avoqado.pos.onlineorders.domain.CursoresPorPagar
import com.avoqado.pos.onlineorders.domain.DesenlaceDeGuardado
import com.avoqado.pos.onlineorders.domain.GuardadoParaCaja
import com.avoqado.pos.onlineorders.domain.Inbox
import com.avoqado.pos.onlineorders.domain.ListaPorCobrar
import com.avoqado.pos.onlineorders.domain.ListaPorPagar
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.OnlineOrderItem
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.onlineorders.domain.PedidoPorCobrar
import com.avoqado.pos.onlineorders.domain.ResultadoYaLlego
import com.avoqado.pos.onlineorders.domain.ResultadoYaLlegoPagado
import com.avoqado.pos.onlineorders.domain.SalidaDeClase
import com.avoqado.pos.onlineorders.domain.TarjetaPorAbrir
import com.avoqado.pos.onlineorders.presentation.ListaDeBandeja
import com.avoqado.pos.onlineorders.presentation.OnlineOrdersScreen
import com.avoqado.pos.onlineorders.presentation.OnlineOrdersViewModel
import com.avoqado.pos.onlineorders.presentation.SeccionesBandeja
import com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea
import com.avoqado.pos.onlineorders.presentation.seccionDeReparto
import com.avoqado.pos.onlineorders.presentation.seccionesDeFolios
import com.avoqado.pos.payment.domain.PaymentOverlayState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:a5bfc2b4:D1 · Lo que VE la cajera en «Pedidos en línea» de un pedido para la salida de una clase. El SERVIDOR va en el 5 de diciembre a
 * mediodía y el aparato trae la fecha en que corre la prueba: «hoy» y «mañana» sólo salen si la pantalla usa la hora del SERVIDOR.
 * La ventana es alta para que la lista pinte sus tres secciones.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w900dp-h2400dp")
class SalidaPantallaTest {

    @get:Rule val rule = createComposeRule()

    private val zonaDeAntes = VenueTimeZone.current

    @Before fun zonaDelNegocio() = VenueTimeZone.set("America/Mexico_City")

    @After fun restaurar() {
        VenueTimeZone.set(zonaDeAntes)
        PantallaDelPos.soltarTapada()
        PaymentOverlayState.setPaying(false)
    }

    /** La clase termina el 6 de diciembre a las 09:00. */
    private val deManana = SalidaDeClase(Instant.parse("2026-12-06T15:00:00Z"), "Yoga")

    private fun folio(id: String, salida: SalidaDeClase?, pagado: Boolean = false) = OnlineOrder(
        orderId = id, onlineOrderId = "oo-$id", orderNumber = "W7K3P",
        status = if (pagado) OnlineOrderStatus.ACCEPTED else OnlineOrderStatus.PENDING_ACCEPTANCE,
        paymentMode = "PAY_AT_PICKUP", paymentStatus = if (pagado) "PAID" else "PENDING", customerName = "Ana", customerPhone = null, note = null,
        createdAt = Instant.parse("2026-12-05T17:00:00Z"), acceptDeadlineAt = null, estimatedReadyAt = null,
        totalCents = 8400, remainingCents = if (pagado) 0 else 8400, needsPrint = false, items = emptyList(), requiresAcceptance = false,
        esDeSalida = salida != null, salida = salida,
    )

    private fun guardado(salida: SalidaDeClase?) = GuardadoParaCaja(
        "g1", "W4K7", "Ana", 8400, emptyList(), valeHasta = Instant.parse("2026-12-05T20:00:00Z"), abrimos = null,
        createdAt = Instant.parse("2026-12-04T23:00:00Z"), desenlace = null, salida = salida,
    )

    private val repo = mockk<OnlineOrdersRepository>()
    private lateinit var vm: OnlineOrdersViewModel
    /** Lo que contesta «Por pagar» en la siguiente lectura. */
    private var leida: Result<ListaPorPagar> = Result.success(lista())

    private fun lista(porPagar: List<OnlineOrder> = emptyList(), porEntregar: List<OnlineOrder> = emptyList(), alLlegar: List<GuardadoParaCaja> = emptyList()) =
        ListaPorPagar(
            true, true, 30, ConteosPorPagar(porPagar.size, porEntregar.size, alLlegar.size, enEspera = porEntregar.count { it.salida != null }),
            porPagar, porEntregar, CursoresPorPagar(null, null), alLlegar = alLlegar,
        )

    /** Los pedidos normales de la siguiente lectura de la bandeja. */
    private var enBandeja = emptyList<OnlineOrder>()

    private fun elServidorDice(hora: Instant, bandeja: List<OnlineOrder> = emptyList()) {
        enBandeja = bandeja
        coEvery { repo.inbox(any(), any(), any()) } coAnswers {
            Result.success(Inbox(hora, 0, 0, enBandeja.size, enBandeja, storeOff = false, truncated = false, nextCursor = null))
        }
    }

    private fun ver(
        porPagar: List<OnlineOrder> = emptyList(), porEntregar: List<OnlineOrder> = emptyList(), alLlegar: List<GuardadoParaCaja> = emptyList(),
        efectivoSinSubir: Map<String, Long> = emptyMap(), servidor: Instant = Instant.parse("2026-12-05T18:00:00Z"),
        bandeja: List<OnlineOrder> = emptyList(),
        /** El PIN que teclea un gerente; null = quien usa la caja ya tiene el permiso. */
        pinDelGerente: (() -> String?)? = null,
        inicial: ListaPorPagar = lista(porPagar, porEntregar, alLlegar),
        /** Lo que la app pinta encima de la pantalla. */
        encima: @Composable () -> Unit = {},
    ) {
        elServidorDice(servidor, bandeja)
        val guardada = inicial
        leida = Result.success(guardada)
        vm = OnlineOrdersViewModel(
            repositorio = repo, permisoActualizar = { pinDelGerente == null }, permisoCancelar = { true }, tienePlan = { true },
            hayPedidosAbiertos = { true }, permisoCobrar = { true }, leerPorPagar = { _, _, _ -> leida }, foliosGuardados = { guardada },
            efectivoEnCola = { efectivoSinSubir }, pinPrendido = { pinDelGerente != null }, pedirPin = { _, _, _ -> pinDelGerente?.invoke() },
        )
        rule.setContent { OnlineOrdersScreen(onDismiss = {}, viewModel = vm); encima() }
        rule.waitForIdle()
    }

    private fun releer() {
        vm.viewModelScope.launch { vm.refrescar() }
        rule.waitForIdle()
    }

    private fun seCaeLaRed() {
        coEvery { repo.inbox(any(), any(), any()) } returns Result.failure(IOException("sin red"))
        leida = Result.failure(IOException("sin red"))
        releer()
    }

    @Test
    fun `P1 las tres secciones dicen para que salida es, con la hora del SERVIDOR`() {
        ver(porPagar = listOf(folio("f1", deManana)), porEntregar = listOf(folio("e1", deManana, pagado = true)), alLlegar = listOf(guardado(deManana)))

        rule.onAllNodesWithText("Para la salida de mañana, 09:00 · Yoga").assertCountEquals(3)
        rule.onNodeWithTag("folio-salida-f1").assertExists()
        rule.onNodeWithTag("folio-salida-e1").assertExists()
        // El guardado lo dice en lugar de «Vale hasta las…», y la sección ya no habla de antes de abrir caja.
        rule.onNodeWithText("Vale hasta las", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Los pidieron para cuando termine su clase: cóbralos cuando pasen y salen solos a su hora.").assertExists()
        rule.onNodeWithText("Los pidieron antes de que abrieras caja", substring = true).assertDoesNotExist()
    }

    @Test
    fun `P1 sin salida las tres secciones se ven como hoy`() {
        ver(porPagar = listOf(folio("f1", null)), porEntregar = listOf(folio("e1", null, pagado = true)), alLlegar = listOf(guardado(null)))

        rule.onNodeWithTag("folio-f1").assertExists()
        rule.onNodeWithTag("folio-e1").assertExists()
        rule.onNodeWithText("Para la salida", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Vale hasta las 14:00").assertExists()
        rule.onNodeWithText("Los pidieron antes de que abrieras caja. No van a cocina hasta que el cliente llegue y los cobres.").assertExists()
        rule.onNodeWithText("Los pidieron para cuando termine su clase", substring = true).assertDoesNotExist()
    }

    /** hz:be9ff982:D1: el SERVIDOR trae en «Hoy» uno que se cerró hoy aunque se haya pedido días antes. */
    @Test
    fun `P1 el que no se pidio hoy dice su dia en las tres tarjetas, y el de hoy queda igual`() {
        val otroDia = Instant.parse("2026-12-03T04:40:00Z")
        fun cerrado(id: String) = folio(id, null, pagado = true).copy(status = OnlineOrderStatus.COMPLETED, requiresAcceptance = true)
        ver(
            porEntregar = listOf(folio("e1", null, pagado = true), folio("e2", null, pagado = true).copy(createdAt = otroDia)),
            alLlegar = listOf(
                guardado(null).copy(
                    guardadoId = null, orderId = "g2", pagado = true, desenlace = DesenlaceDeGuardado.VENCIDO, valeHasta = Instant.parse("2026-12-03T20:00:00Z"),
                ),
            ),
            bandeja = listOf(cerrado("h1"), cerrado("h2").copy(createdAt = otroDia)),
        )

        rule.onAllNodesWithText("11:00").assertCountEquals(2)
        rule.onAllNodesWithText("2 dic, 22:40").assertCountEquals(2)
        rule.onNodeWithText("Vale hasta el 3 dic a las 14:00").assertExists()
    }

    /** El efectivo cobrado en esta caja que todavía no sube pasa el folio a «Por entregar»: con su salida a la vista nadie lo prepara antes. */
    @Test
    fun `P1 lo cobrado aqui en efectivo que aun no sube dice para que salida es en Por entregar`() {
        val deHoy = SalidaDeClase(Instant.parse("2026-12-05T21:00:00Z"), "Yoga")
        ver(porPagar = listOf(folio("f1", deHoy)), efectivoSinSubir = mapOf("f1" to 8400L))

        rule.onNodeWithTag("folio-cobrar-f1").assertDoesNotExist()
        rule.onNodeWithTag("folio-guardado-f1").assertExists()
        rule.onNodeWithTag("folio-salida-f1").assertTextEquals("Para la salida de hoy, 15:00 · Yoga")
        // Espera su hora, pero el SERVIDOR aún no cuenta el cobro: ni se entrega ni se adelanta.
        rule.onNodeWithTag("seccion-salen-solos").assertTextEquals("Salen solos a su hora (1)")
        rule.onNodeWithText("Pagado en efectivo $84.00").assertExists()
        for (boton in listOf("folio-listo-f1", "folio-entregado-f1", "folio-preparar-f1")) rule.onNodeWithTag(boton).assertDoesNotExist()
    }

    /** Su papel no sale hasta que suba el cobro: a su hora, sin red, hay que prepararlo a mano. */
    @Test
    fun `P1 lo cobrado aqui en efectivo que aun no sube avisa que ya es su hora si no se puede leer la lista`() {
        val las8y45 = Instant.parse("2026-12-05T14:45:00Z")
        fun deLas9(prepararA: Instant?) = SalidaDeClase(Instant.parse("2026-12-05T15:00:00Z"), "Yoga", prepararA = prepararA)
        ver(
            porPagar = listOf(folio("f1", deLas9(las8y45)), folio("f2", deLas9(las8y45.plusSeconds(600))), folio("f3", deLas9(null)), folio("f4", deLas9(las8y45))),
            efectivoSinSubir = mapOf("f1" to 8400L, "f2" to 8400L, "f3" to 8400L), servidor = las8y45.plusSeconds(60),
        )
        rule.onAllNodesWithText("Pagado en efectivo $84.00").assertCountEquals(3)
        rule.onNodeWithText(yaEs).assertDoesNotExist()

        seCaeLaRed()
        rule.onAllNodesWithText(yaEs).assertCountEquals(1)
        rule.onAllNodesWithText("Pagado en efectivo $84.00").assertCountEquals(2) // la que aún no llega a su hora y la de un SERVIDOR viejo
        for (id in listOf("f1", "f2", "f3")) rule.onNodeWithTag("folio-guardado-$id").assertExists()
        rule.onNodeWithText("Preparar ya", substring = true).assertDoesNotExist()
        rule.onNodeWithTag("folio-cobrar-f4").assertExists() // la que nadie ha pagado, como siempre
    }

    @Test
    fun `P1 lo cobrado aqui con tarjeta que el SERVIDOR aun no cuenta avisa igual`() {
        val f1 = folio("f1", SalidaDeClase(Instant.parse("2026-12-05T15:00:00Z"), "Yoga", prepararA = sale))
        pintar(Vista(lista(porEntregar = listOf(f1)), ahora = sale.plusSeconds(60), conTarjeta = mapOf("f1" to 8400L)))
        rule.onNodeWithText("Pagado con tarjeta $84.00").assertExists()
        cambiar { copy(noSePudoLeer = true) }
        rule.onNodeWithText(yaEs).assertExists()
        rule.onNodeWithText("Pagado con tarjeta $84.00").assertDoesNotExist()
        rule.onNodeWithText("Se cobró con tarjeta en esta caja: se actualiza al volver la conexión").assertExists()
        cambiar { copy(ahora = sale.minusSeconds(60)) }
        rule.onNodeWithText("Pagado con tarjeta $84.00").assertExists()
    }

    // MARK: - Ya pagados: los que toca entregar y los que salen solos a su hora

    /** La clase termina a las 09:00 del negocio y el SERVIDOR lo suelta a las 08:45. */
    private val sale = Instant.parse("2026-12-05T14:45:00Z")
    private fun aLas(sale: Instant?, hora: Instant = Instant.parse("2026-12-05T15:00:00Z")) = SalidaDeClase(hora, "Yoga", sale)

    /** Lo que se está viendo; cambiarlo repinta la misma lista. */
    private data class Vista(
        val lista: ListaPorPagar, val ahora: Instant, val sinConexion: Boolean = false, val noSePudoLeer: Boolean = false,
        val busqueda: String = "", val muestraAcciones: Boolean = true, val ocupados: Set<String> = emptySet(), val conTarjeta: Map<String, Long> = emptyMap(),
        val puedeCobrar: Boolean = false,
    )

    private var vista by mutableStateOf<Vista?>(null)

    /** Lo que contestó «Listo» o «Entregado». */
    private val tocados = mutableListOf<String>()

    /** Sólo las secciones, con todo lo que cambia a la mano (la pantalla completa va en [ver]). */
    private fun pintar(inicial: Vista) {
        vista = inicial
        rule.setContent {
            val v = vista!!
            LazyColumn {
                seccionesDeFolios(
                    lista = v.lista, error = false, leyendo = false, busqueda = v.busqueda, ahora = v.ahora, ahoraDelServidor = v.ahora,
                    sinConexion = v.sinConexion, puedeActualizar = v.muestraAcciones, ocupados = v.ocupados, cargandoMas = false, onBuscar = {},
                    onListo = { tocados += "listo $it" }, onEntregado = { tocados += "entregado ${it.orderId}" }, onCargarMas = {}, onReintentar = {},
                    noSePudoLeer = v.noSePudoLeer, cobradosConTarjeta = v.conTarjeta,
                    puedeCobrar = v.puedeCobrar, onCobrar = { tocados += "cobrar ${it.orderId}" },
                )
            }
        }
    }

    private fun cambiar(cambio: Vista.() -> Vista) {
        vista = vista!!.cambio()
        rule.waitForIdle()
    }

    /** De arriba a abajo, como se ven. */
    private fun enOrden(vararg etiquetas: String) = etiquetas.sortedBy { rule.onNodeWithTag(it).fetchSemanticsNode().positionInRoot.y }

    private val mezclada = lista(
        porEntregar = listOf(
            folio("e1", aLas(sale), pagado = true),
            folio("n1", null, pagado = true).copy(orderNumber = "W9D5F", customerName = "Pau"),
            // Devuelto mientras esperaba: ya no dice a qué hora sale; se acomoda por la hora de su clase (08:30).
            folio("e2", aLas(null, hora = Instant.parse("2026-12-05T14:30:00Z")), pagado = true).copy(orderNumber = "W2B8N", refundedAt = Instant.parse("2026-12-05T13:00:00Z")),
            folio("n2", null, pagado = true).copy(orderNumber = "W3C4D", status = OnlineOrderStatus.READY),
            folio("e3", aLas(Instant.parse("2026-12-05T14:20:00Z")), pagado = true).copy(orderNumber = "W6M6M", customerName = "Zoe"),
        ),
    )

    @Test
    fun `P1 arriba lo que toca entregar y abajo lo que sale solo, cada uno con su numero y su orden`() {
        pintar(Vista(mezclada, ahora = sale.minusSeconds(3600)))
        rule.onNodeWithTag("seccion-por-entregar").assertTextEquals("Por entregar (2)")
        rule.onNodeWithTag("seccion-salen-solos").assertTextEquals("Salen solos a su hora (3)")
        assertEquals(
            listOf("seccion-por-entregar", "folio-n1", "folio-n2", "seccion-salen-solos", "folio-e3", "folio-e2", "folio-e1"),
            enOrden("folio-e1", "folio-e2", "folio-e3", "folio-n1", "folio-n2", "seccion-salen-solos", "seccion-por-entregar"),
        )
        // La búsqueda encuentra en los dos, y cada número es el de lo que se ve.
        cambiar { copy(busqueda = "6m6m") }
        rule.onNodeWithTag("seccion-salen-solos").assertTextEquals("Salen solos a su hora (1)")
        rule.onNodeWithTag("folio-e3").assertExists()
        rule.onNodeWithTag("seccion-por-entregar").assertDoesNotExist()
        cambiar { copy(busqueda = "pau") }
        rule.onNodeWithTag("seccion-por-entregar").assertTextEquals("Por entregar (1)")
        rule.onNodeWithTag("folio-n1").assertExists()
        rule.onNodeWithTag("seccion-salen-solos").assertDoesNotExist()
    }

    @Test
    fun `P1 con mas de una pagina los numeros son los del SERVIDOR y Cargar mas va despues de los dos`() {
        val pagina = mezclada.copy(counts = mezclada.counts.copy(toDeliver = 70, enEspera = 61), nextCursors = CursoresPorPagar(null, "c1"))
        pintar(Vista(pagina, ahora = sale.minusSeconds(3600)))
        rule.onNodeWithTag("seccion-por-entregar").assertTextEquals("Por entregar (9)")
        rule.onNodeWithTag("seccion-salen-solos").assertTextEquals("Salen solos a su hora (61)")
        rule.onNodeWithText("Mostrando 5 de 70").assertExists()
        assertEquals("cargar-mas-por-entregar", enOrden("cargar-mas-por-entregar", "folio-e1", "folio-n2").last())
        // En esta página sólo vienen los que esperan: los otros 9 están en la siguiente y se siguen anunciando.
        cambiar { copy(lista = pagina.copy(porEntregar = pagina.porEntregar.filter { it.salida != null })) }
        rule.onNodeWithTag("seccion-por-entregar").assertTextEquals("Por entregar (9)")
        // Y al revés.
        cambiar { copy(lista = pagina.copy(porEntregar = pagina.porEntregar.filter { it.salida == null })) }
        rule.onNodeWithTag("seccion-salen-solos").assertTextEquals("Salen solos a su hora (61)")
        // Todos esperan: no hay un «Por entregar (0)».
        cambiar { copy(lista = lista(porEntregar = listOf(folio("e1", aLas(sale), pagado = true)))) }
        rule.onNodeWithTag("seccion-por-entregar").assertDoesNotExist()
        rule.onNodeWithTag("seccion-salen-solos").assertTextEquals("Salen solos a su hora (1)")
    }

    private fun tocar(etiqueta: String) = rule.onNodeWithTag(etiqueta).performClick()

    /** Más que el medio segundo en que los botones que actúan no contestan. */
    private fun dejarPasar() {
        rule.mainClock.advanceTimeBy(600)
        rule.waitForIdle()
    }

    /** hz:be9ff982:D1: el toque repetido cae en lo que la lista acaba de poner ahí: «Entregado» no se deshace. */
    @Test
    fun `P1 Listo y Entregado contestan medio segundo despues de verse, de cambiar o de que la lista los mueva`() {
        val n1 = folio("n1", null, pagado = true)
        val otro = folio("n0", null, pagado = true)
        pintar(Vista(lista(porEntregar = listOf(n1)), ahora = sale))
        rule.waitForIdle()
        fun nadaYLuegoSi(caso: String, vararg etiquetas: String) {
            tocados.clear()
            etiquetas.forEach(::tocar)
            assertEquals("$caso: recién puesto", emptyList<String>(), tocados)
            dejarPasar()
            etiquetas.forEach(::tocar)
            assertEquals("$caso: ya se vio", etiquetas.map { it.removePrefix("folio-").replace('-', ' ') }, tocados)
        }
        nadaYLuegoSi("aparece", "folio-listo-n1", "folio-entregado-n1")

        // Pasa el tiempo o empieza una lectura y se repinta igual: siguen contestando.
        tocados.clear()
        cambiar { copy(ahora = ahora.plusSeconds(1), noSePudoLeer = true) }
        tocar("folio-listo-n1")
        assertEquals(listOf("listo n1"), tocados)

        // Otra caja lo marcó «Listo»: «Entregado» se corre a donde estaba.
        val listo = n1.copy(status = OnlineOrderStatus.READY)
        cambiar { copy(lista = lista(porEntregar = listOf(listo))) }
        rule.onNodeWithTag("folio-listo-n1").assertDoesNotExist()
        nadaYLuegoSi("se fue «Listo»", "folio-entregado-n1")

        // El que llega (o se va tras «Listo») arriba lo mueve: el toque repetido no marca el de otra persona.
        cambiar { copy(lista = lista(porEntregar = listOf(otro, listo))) }
        nadaYLuegoSi("lo empujan", "folio-entregado-n1")
        cambiar { copy(lista = lista(porEntregar = listOf(listo))) }
        nadaYLuegoSi("sube", "folio-entregado-n1")
        cambiar { copy(lista = lista(porPagar = listOf(folio("f1", null)), porEntregar = listOf(listo))) }
        nadaYLuegoSi("lo empuja uno por pagar", "folio-entregado-n1")
    }

    /** Uno ya pagado que está llegando: «Ya llegó» lo pasa a «Por entregar» y «Listo» le deja sólo «Entregado». */
    private fun verUnoPorLlegar(bandeja: List<OnlineOrder> = emptyList()) {
        val n1 = folio("n1", null, pagado = true)
        coEvery { repo.yaLlegoPagado("n1", any(), any()) } coAnswers {
            leida = Result.success(lista(porEntregar = listOf(n1)))
            ResultadoYaLlegoPagado.Entregar
        }
        coEvery { repo.ready("n1", any(), any()) } coAnswers {
            leida = Result.success(lista(porEntregar = listOf(n1.copy(status = OnlineOrderStatus.READY))))
            AccionResultado.Hecho
        }
        coEvery { repo.delivered("n1", any(), any()) } returns AccionResultado.Hecho
        ver(alLlegar = listOf(guardado(null).copy(guardadoId = null, orderId = "n1", pagado = true)), bandeja = bandeja)
    }

    /** Medido en una tableta: el segundo toque de «Ya llegó», ~670 ms después, cayó en «Listo» y a la clienta le salió «¡Listo para recoger!». */
    @Test
    fun `P1 repetir el toque de Ya llego no manda Listo, ni repetir el de Listo manda Entregado`() {
        verUnoPorLlegar()
        dejarPasar()

        tocar("ya-llego-n1"); rule.waitForIdle()
        tocar("folio-listo-n1"); rule.waitForIdle()
        coVerify(exactly = 0) { repo.ready(any(), any(), any()) }
        dejarPasar()
        tocar("folio-listo-n1"); rule.waitForIdle()
        coVerify(exactly = 1) { repo.ready("n1", any(), any()) }

        rule.onNodeWithTag("folio-listo-n1").assertDoesNotExist()
        tocar("folio-entregado-n1"); rule.waitForIdle()
        coVerify(exactly = 0) { repo.delivered(any(), any(), any()) }
        dejarPasar()
        tocar("folio-entregado-n1"); rule.waitForIdle()
        coVerify(exactly = 1) { repo.delivered("n1", any(), any()) }
    }

    /** Quien toca en ráfaga: el medio segundo empieza otra vez con cada toque ignorado, no una sola vez al verse la tarjeta. */
    @Test
    fun `P1 tocar en rafaga no manda Listo ni Entregado hasta medio segundo sin toques`() {
        fun rafaga(etiqueta: String) = repeat(5) {
            tocar(etiqueta)
            rule.mainClock.advanceTimeBy(300)
        }
        verUnoPorLlegar()
        dejarPasar()
        tocar("ya-llego-n1"); rule.waitForIdle()

        rafaga("folio-listo-n1"); rule.waitForIdle()
        coVerify(exactly = 0) { repo.ready(any(), any(), any()) }
        dejarPasar()
        tocar("folio-listo-n1"); rule.waitForIdle()
        coVerify(exactly = 1) { repo.ready("n1", any(), any()) }

        rule.onNodeWithTag("folio-listo-n1").assertDoesNotExist()
        rafaga("folio-entregado-n1"); rule.waitForIdle()
        coVerify(exactly = 0) { repo.delivered(any(), any(), any()) }
        dejarPasar()
        tocar("folio-entregado-n1"); rule.waitForIdle()
        coVerify(exactly = 1) { repo.delivered("n1", any(), any()) }
    }

    /**
     * Dos en espera y se repite el toque de uno: el otro queda debajo del dedo. El de abajo sube a llenar el hueco; el de arriba baja, porque el
     * folio del que llegó entra arriba, en «Por entregar». El toque a propósito, después, sí cuenta.
     */
    private fun repetirYaLlego(toco: String, otro: String) {
        val esperan = listOf("n1", "n2").map { guardado(null).copy(guardadoId = null, orderId = it, pagado = true) }
        val llegaron = mutableListOf<String>()
        coEvery { repo.yaLlegoPagado(any(), any(), any()) } coAnswers {
            llegaron += firstArg<String>()
            leida = Result.success(lista(porEntregar = llegaron.map { folio(it, null, pagado = true) }, alLlegar = esperan.filter { it.orderId !in llegaron }))
            ResultadoYaLlegoPagado.Entregar
        }
        ver(alLlegar = esperan)
        dejarPasar()

        tocar("ya-llego-$toco"); rule.waitForIdle()
        rule.onNodeWithTag("ya-llego-$toco").assertDoesNotExist()
        rule.onNodeWithTag("folio-entregado-$toco").assertExists()
        tocar("ya-llego-$otro"); rule.waitForIdle()
        assertEquals(listOf(toco), llegaron)

        dejarPasar()
        tocar("ya-llego-$otro"); rule.waitForIdle()
        assertEquals(listOf(toco, otro), llegaron)
    }

    @Test
    fun `P1 repetir Ya llego del primero no manda el de abajo`() = repetirYaLlego(toco = "n1", otro = "n2")

    @Test
    fun `P1 repetir Ya llego del segundo no manda el de arriba`() = repetirYaLlego(toco = "n2", otro = "n1")

    /** Sin pagar: el SERVIDOR contesta que la clienta lo canceló, su tarjeta pierde los botones y la de abajo sube. */
    @Test
    fun `P1 repetir Ya llego de uno sin pagar tampoco manda el de abajo`() {
        val esperan = listOf("g1", "g2").map { guardado(null).copy(guardadoId = it) }
        val mandados = mutableListOf<String>()
        coEvery { repo.yaLlego(any(), any(), any(), any(), any()) } coAnswers {
            mandados += firstArg<String>()
            leida = Result.success(lista(alLlegar = esperan.map { if (it.guardadoId in mandados) it.copy(desenlace = DesenlaceDeGuardado.CANCELADO) else it }))
            ResultadoYaLlego.SeCancelo
        }
        ver(alLlegar = esperan)
        dejarPasar()

        tocar("ya-llego-g1"); rule.waitForIdle()
        rule.onNodeWithTag("ya-llego-g1").assertDoesNotExist()
        tocar("ya-llego-g2"); rule.waitForIdle()
        assertEquals(listOf("g1"), mandados)

        dejarPasar()
        tocar("ya-llego-g2"); rule.waitForIdle()
        assertEquals(listOf("g1", "g2"), mandados)
    }

    // hz:24d26862:D4: lo mismo en los pedidos normales. Medido en una tableta: dos toques en «Listo» (431 ms) o en «Entregado» (387 ms)
    // marcaron también el siguiente, de otro cliente.

    /** Donde está el dedo: la lista se mueve, el dedo no. */
    private fun puntoDe(etiqueta: String) = rule.onNodeWithTag(etiqueta).fetchSemanticsNode().boundsInRoot.center

    private fun tocarEn(punto: Offset) {
        rule.onRoot().performTouchInput { click(punto) }
        rule.waitForIdle()
    }

    private fun normal(id: String, estado: OnlineOrderStatus) = folio(id, null, pagado = true).copy(status = estado, requiresAcceptance = true)

    /** El SERVIDOR pasa el pedido a [estado] y así sale en la siguiente lectura. Lo que se le mandó queda en [tocados]. */
    private fun loPasaA(que: String, id: String, estado: OnlineOrderStatus): AccionResultado {
        tocados += "$que $id"
        enBandeja = enBandeja.map { if (it.orderId == id) it.copy(status = estado) else it }
        return AccionResultado.Hecho
    }

    private fun elServidorMueveLosNormales() {
        coEvery { repo.ready(any(), any(), any()) } coAnswers { loPasaA("listo", firstArg(), OnlineOrderStatus.READY) }
        coEvery { repo.delivered(any(), any(), any()) } coAnswers { loPasaA("entregado", firstArg(), OnlineOrderStatus.COMPLETED) }
    }

    /** Dos en la misma sección y dos toques en el mismo punto: el segundo cae en el botón del que subió. A propósito, después, sí cuenta. */
    private fun repetirEnUnoNormal(boton: String, estado: OnlineOrderStatus) {
        elServidorMueveLosNormales()
        ver(bandeja = listOf(normal("o1", estado), normal("o2", estado)))
        dejarPasar()
        val dedo = puntoDe("$boton-o1")

        tocarEn(dedo)
        assertEquals(listOf("$boton o1"), tocados)
        assertEquals("el de abajo quedó bajo el dedo", dedo, puntoDe("$boton-o2"))
        tocarEn(dedo)
        assertEquals(listOf("$boton o1"), tocados)

        dejarPasar()
        tocarEn(dedo)
        assertEquals(listOf("$boton o1", "$boton o2"), tocados)
    }

    @Test
    fun `P1 repetir Listo en un pedido normal no marca el de abajo`() = repetirEnUnoNormal("listo", OnlineOrderStatus.ACCEPTED)

    @Test
    fun `P1 repetir Entregado en un pedido normal no entrega el de abajo`() = repetirEnUnoNormal("entregado", OnlineOrderStatus.READY)

    /** El que llega sale de «Se prepara al llegar» y entra arriba, en «Por entregar»: los normales se mueven. */
    @Test
    fun `P1 repetir Ya llego no marca un pedido normal`() {
        elServidorMueveLosNormales()
        verUnoPorLlegar(bandeja = listOf(normal("o1", OnlineOrderStatus.ACCEPTED), normal("o2", OnlineOrderStatus.READY)))
        dejarPasar()

        tocar("ya-llego-n1"); rule.waitForIdle()
        rule.onNodeWithTag("folio-entregado-n1").assertExists()
        for (boton in listOf("listo-o1", "entregado-o1", "entregado-o2")) { tocar(boton); rule.waitForIdle() }
        assertEquals(emptyList<String>(), tocados)

        dejarPasar()
        tocar("entregado-o2"); rule.waitForIdle()
        assertEquals(listOf("entregado o2"), tocados)
    }

    @Test
    fun `P1 con el PIN del gerente un toque a proposito marca uno, y repetirlo no pide otro PIN`() {
        var pines = 0
        elServidorMueveLosNormales()
        ver(bandeja = listOf("o1", "o2").map { normal(it, OnlineOrderStatus.ACCEPTED) }, pinDelGerente = { "tok${++pines}" })
        dejarPasar()
        val dedo = puntoDe("listo-o1")

        tocarEn(dedo)
        tocarEn(dedo)
        assertEquals(listOf("listo o1"), tocados)
        assertEquals(1, pines)

        dejarPasar()
        tocarEn(dedo)
        assertEquals(listOf("listo o1", "listo o2"), tocados)
        coVerify(exactly = 1) { repo.ready("o1", "tok1", any()) }
        coVerify(exactly = 1) { repo.ready("o2", "tok2", any()) }
    }

    /** Uno solo: tras «Listo», donde estaba quedan «Cobrar» (si debe) o «Reimprimir» (si ya pagó) del mismo pedido. */
    @Test
    fun `P1 repetir Listo no abre el cobro ni reimprime la comanda`() {
        val pagado = normal("o1", OnlineOrderStatus.ACCEPTED)
        var pedido by mutableStateOf(pagado)
        rule.setContent {
            ListaDeBandeja(
                secciones = SeccionesBandeja(
                    enPreparacion = listOf(pedido).filter { it.status == OnlineOrderStatus.ACCEPTED }, listos = listOf(pedido).filter { it.status == OnlineOrderStatus.READY },
                ),
                sinConexion = false, ocupados = emptySet(), hayMas = false, cargandoMas = false, hoyRecortado = false,
                puedeActualizar = true, puedeCancelar = true, puedeCobrar = true, onPedirDialogo = { _, _ -> },
                onListo = { tocados += "listo"; pedido = pedido.copy(status = OnlineOrderStatus.READY) }, onEntregado = { tocados += "entregado" },
                onCobrar = { tocados += "cobrar" }, onReimprimir = { tocados += "reimprimir" }, onCargarMas = {},
            )
        }
        for ((empieza, debajo) in listOf(pagado to "reimprimir", pagado.copy(paymentStatus = "PENDING", remainingCents = 8400) to "cobrar")) {
            tocados.clear()
            pedido = empieza
            rule.waitForIdle()
            dejarPasar()
            val dedo = puntoDe("listo-o1")
            tocarEn(dedo)
            tocarEn(dedo)
            assertEquals("$debajo: repetido", listOf("listo"), tocados)
            dejarPasar()
            tocarEn(dedo)
            assertEquals("$debajo: a propósito", listOf("listo", debajo), tocados)
        }
    }

    // hz:24d26862:D5: lo que faltaba: «Abrir y cobrar» (abrir es cobrar la tarjeta apartada y sacar la comanda) y las preguntas.

    private fun verPorAbrir() {
        val ids = mutableListOf("t1", "t2")
        fun quedan() = lista().copy(tarjetasPorAbrir = ids.map { TarjetaPorAbrir(it, "W$it", "Ana", 8400, Instant.parse("2026-12-05T17:00:00Z"), cobrando = false) })
        coEvery { repo.abrirPagadoEnLinea(any()) } coAnswers {
            tocados += "abrir ${firstArg<String>()}"
            ids -= firstArg<String>()
            leida = Result.success(quedan())
            AccionResultado.Hecho
        }
        ver(inicial = quedan())
        dejarPasar()
    }

    @Test
    fun `P1 repetir Abrir y cobrar no cobra el pedido que sube a ese lugar`() {
        verPorAbrir()
        tocar("pagado-en-linea-abrir-t1"); rule.waitForIdle()
        rule.onNodeWithTag("pagado-en-linea-t1").assertDoesNotExist()
        tocar("pagado-en-linea-abrir-t2"); rule.waitForIdle()
        assertEquals(listOf("abrir t1"), tocados)

        dejarPasar()
        tocar("pagado-en-linea-abrir-t2"); rule.waitForIdle()
        assertEquals(listOf("abrir t1", "abrir t2"), tocados)
    }

    /** Un aviso que sale o se quita arriba («Entendido», «Sin conexión…») recorre toda la lista: el dedo que ya iba cae en otra tarjeta. */
    @Test
    fun `P1 un aviso que se quita de arriba tambien hace esperar a los botones de abajo`() {
        elServidorMueveLosNormales()
        verPorAbrir()
        enBandeja = listOf(normal("o1", OnlineOrderStatus.ACCEPTED))
        tocar("pagado-en-linea-abrir-t1"); rule.waitForIdle()
        dejarPasar()
        rule.onNodeWithText(TextosPedidosEnLinea.ENTENDIDO).performClick(); rule.waitForIdle()
        tocar("pagado-en-linea-abrir-t2"); tocar("listo-o1"); rule.waitForIdle()
        assertEquals(listOf("abrir t1"), tocados)

        dejarPasar()
        tocar("listo-o1"); rule.waitForIdle()
        assertEquals(listOf("abrir t1", "listo o1"), tocados)
    }

    /** El segundo toque cae en la pregunta que el primero abrió: se contesta después de verla. */
    @Test
    fun `P1 dos toques en Preparar ya o en Cancelar solo preguntan`() {
        coEvery { repo.prepararYa(any(), any(), any()) } coAnswers { tocados += "preparar ${firstArg<String>()}"; AccionResultado.Hecho }
        coEvery { repo.cancel(any(), any(), any()) } coAnswers { tocados += "cancelar ${firstArg<String>()}"; AccionResultado.Hecho }
        ver(
            porEntregar = listOf(folio("e1", deManana.copy(sale = Instant.parse("2026-12-06T14:45:00Z")), pagado = true)),
            bandeja = listOf(normal("o1", OnlineOrderStatus.ACCEPTED).copy(paymentStatus = "PENDING", remainingCents = 8400)),
        )
        dejarPasar()
        for ((boton, si, manda) in listOf(Triple("folio-preparar-e1", "preparar-si", "preparar e1"), Triple("cancelar-o1", "cancelar-confirma", "cancelar o1"))) {
            tocados.clear()
            tocar(boton); tocar(si); rule.waitForIdle()
            assertEquals("$boton repetido", emptyList<String>(), tocados)
            dejarPasar()
            tocar(si); rule.waitForIdle()
            assertEquals("$boton a propósito", listOf(manda), tocados)
        }
    }

    /** Al abrirse el último pagado en línea, «Por pagar» sube a su lugar; y si otro de «Por pagar» se va, sube el de abajo. */
    @Test
    fun `P1 repetir el toque no abre el cobro del folio que sube a ese lugar`() {
        val f1 = folio("f1", null)
        val f2 = folio("f2", null)
        val porAbrir = TarjetaPorAbrir("t1", "Wt1", "Ana", 8400, Instant.parse("2026-12-05T17:00:00Z"), cobrando = false)
        pintar(Vista(lista(porPagar = listOf(f1, f2)).copy(tarjetasPorAbrir = listOf(porAbrir)), ahora = sale, puedeCobrar = true))
        dejarPasar()
        cambiar { copy(lista = lista(porPagar = listOf(f1, f2))) }
        tocar("folio-cobrar-f1")
        assertEquals("se fue el pagado en línea", emptyList<String>(), tocados)
        dejarPasar()
        cambiar { copy(lista = lista(porPagar = listOf(f2))) }
        tocar("folio-cobrar-f2")
        assertEquals("se fue el de arriba", emptyList<String>(), tocados)
        dejarPasar()
        tocar("folio-cobrar-f2")
        assertEquals(listOf("cobrar f2"), tocados)
    }

    @Test
    fun `P1 repetir el toque no abre el cobro del pedido de Rappi que sube a ese lugar`() {
        fun pedido(id: String) = PedidoPorCobrar(id, "R$id", "RAPPI", "Ana", Instant.parse("2026-12-05T17:00:00Z"), 8400, 8400, 0, 0, "Rappi")
        var pedidos by mutableStateOf(listOf(pedido("r1"), pedido("r2")))
        rule.setContent {
            LazyColumn {
                seccionDeReparto(ListaPorCobrar(pedidos, pedidos.size, false, null), true, emptySet(), false, false, { tocados += "cobrar ${it.orderId}" }, {})
            }
        }
        dejarPasar()
        tocar("cobrar-reparto-r1")
        pedidos = pedidos.drop(1); rule.waitForIdle()
        tocar("cobrar-reparto-r2")
        assertEquals(listOf("cobrar r1"), tocados)
        dejarPasar()
        tocar("cobrar-reparto-r2")
        assertEquals(listOf("cobrar r1", "cobrar r2"), tocados)
    }

    /** «No tienes permiso» y el PIN del gerente viven en la raíz de la app: el segundo toque que las cierra cae en la lista. */
    @Test
    fun `P1 al cerrarse una ventana de toda la app o destaparse la caja los botones de la lista esperan`() {
        elServidorMueveLosNormales()
        var abierta by mutableStateOf(false)
        ver(bandeja = listOf(normal("o1", OnlineOrderStatus.ACCEPTED), normal("o2", OnlineOrderStatus.ACCEPTED)), encima = {
            if (abierta) AvoqadoDialog(title = "No tienes permiso", onDismiss = {}) {}
        })
        fun esperan(caso: String, boton: String, quitar: () -> Unit) {
            tocados.clear()
            dejarPasar()
            quitar(); rule.waitForIdle()
            tocar(boton); rule.waitForIdle()
            assertEquals("$caso: recién quitada", emptyList<String>(), tocados)
            dejarPasar()
            tocar(boton); rule.waitForIdle()
            assertEquals("$caso: ya se vio", listOf(boton.replace('-', ' ')), tocados)
        }
        abierta = true
        esperan("la ventana", "listo-o1") { abierta = false }
        PantallaDelPos.marcarTapada(true)
        esperan("el candado", "listo-o2") { PantallaDelPos.soltarTapada() }
        PaymentOverlayState.setPaying(true)
        esperan("otro cobro", "entregado-o1") { PaymentOverlayState.setPaying(false) }
    }

    /** Un SERVIDOR viejo no manda ni `salida` ni el conteo; uno nuevo sin nadie esperando, tampoco. */
    @Test
    fun `P1 sin ninguno esperando Por entregar se ve como siempre`() {
        val deSiempre = listOf(folio("n1", null, pagado = true).copy(esDeSalida = true), folio("n2", null, pagado = true).copy(status = OnlineOrderStatus.READY))
        val base = lista(porEntregar = deSiempre)
        pintar(Vista(base.copy(counts = base.counts.copy(toDeliver = 80), nextCursors = CursoresPorPagar(null, "c1")), ahora = sale.plusSeconds(60)))
        rule.onNodeWithTag("seccion-por-entregar").assertTextEquals("Por entregar (80)")
        rule.onNodeWithTag("seccion-salen-solos").assertDoesNotExist()
        rule.onAllNodesWithText("Pagado $84.00").assertCountEquals(2)
        rule.onNodeWithTag("folio-listo-n1").assertIsEnabled()
        rule.onNodeWithTag("folio-listo-n2").assertDoesNotExist()
        rule.onNodeWithTag("folio-entregado-n1").assertIsEnabled()
        rule.onNodeWithTag("folio-entregado-n2").assertIsEnabled()
        rule.onNodeWithText("Preparar ya", substring = true).assertDoesNotExist()
        cambiar { copy(sinConexion = true) }
        rule.onAllNodesWithText("Pagado $84.00").assertCountEquals(2)
        rule.onNodeWithTag("folio-entregado-n1").assertIsNotEnabled()
        rule.onNodeWithText("Preparar ya", substring = true).assertDoesNotExist()
    }

    @Test
    fun `P1 el que espera dice a que hora sale y solo trae Preparar ya`() {
        val espera = folio("e1", aLas(sale), pagado = true).copy(
            note = "Clase cancelada: pregunta si lo quiere", paidAt = Instant.parse("2026-12-05T13:10:00Z"),
            items = listOf(OnlineOrderItem(null, null, "Shake de fresa", 2, null, emptyList())),
        )
        pintar(Vista(lista(porEntregar = listOf(espera)), ahora = sale.minusSeconds(3600)))
        for (texto in listOf(
            "Ana", "2 × Shake de fresa", "Nota: Clase cancelada: pregunta si lo quiere", "Para la salida de hoy, 09:00 · Yoga",
            "Pagado · sale sola a las 08:45", "Total $84.00 · Pagado a las 07:10",
        )) rule.onNodeWithText(texto).assertExists()
        rule.onNodeWithTag("folio-preparar-e1").assertIsEnabled().assertTextEquals("Preparar ya")
        for (texto in listOf("Listo", "Entregado", "Imprimir comanda", "Pagado $84.00")) rule.onNodeWithText(texto).assertDoesNotExist()
        // Mientras se manda no se puede tocar otra vez; y sin permiso ni PIN de gerente no se ofrece.
        cambiar { copy(ocupados = setOf("e1")) }
        rule.onNodeWithTag("folio-preparar-e1").assertIsNotEnabled()
        cambiar { copy(ocupados = emptySet(), muestraAcciones = false) }
        rule.onNodeWithTag("folio-preparar-e1").assertDoesNotExist()
        rule.onNodeWithText("Pagado · sale sola a las 08:45").assertExists()
    }

    /** No da por hecho que falte: otra caja con conexión pudo sacar su comanda. */
    private val yaEs = "Ya es su hora. Si su comanda no ha salido en otra caja, prepáralo: aquí puede salir después."

    @Test
    fun `P1 sin poder leer la lista avisa que ya es su hora solo cuando ya paso`() {
        val siempre = "Pagado · sale sola a las 08:45"
        pintar(Vista(lista(porEntregar = listOf(folio("e1", aLas(sale), pagado = true))), ahora = sale.minusSeconds(60), sinConexion = true))
        rule.onNodeWithText(siempre).assertExists()
        rule.onNodeWithText("«Preparar ya» vuelve con la conexión").assertExists()
        rule.onNodeWithTag("folio-preparar-e1").assertDoesNotExist()

        cambiar { copy(ahora = sale.plusSeconds(60)) }
        rule.onNodeWithText(yaEs).assertExists()
        rule.onNodeWithText(siempre).assertDoesNotExist()
        rule.onNodeWithText("Preparar ya", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Entregado").assertDoesNotExist()

        // Con red y ya pasada, como siempre: el SERVIDOR lo suelta en segundos.
        cambiar { copy(sinConexion = false) }
        rule.onNodeWithText(siempre).assertExists()
        rule.onNodeWithTag("folio-preparar-e1").assertIsEnabled()

        // Hay red pero el SERVIDOR no contesta: tampoco se sabe si ya lo soltó.
        cambiar { copy(noSePudoLeer = true) }
        rule.onNodeWithText(yaEs).assertExists()
        cambiar { copy(ahora = sale.minusSeconds(60)) }
        rule.onNodeWithText(siempre).assertExists()
    }

    @Test
    fun `P1 el que se devolvio mientras esperaba dice Devuelto y nadie lo prepara ni sin red`() {
        val pedida = Instant.parse("2026-12-05T13:00:00Z")
        val devuelto = folio("e1", aLas(null), pagado = true).copy(refundedAt = pedida)
        // Mientras se devuelve, igual, aunque todavía traiga su hora.
        val devolviendose = folio("e1", aLas(sale), pagado = true).copy(refundRequestedAt = pedida)
        pintar(Vista(lista(porEntregar = listOf(devuelto)), ahora = sale.plusSeconds(3600)))
        for ((pedido, dice) in listOf(devuelto to "Devuelto", devolviendose to TextosPedidosEnLinea.DEVOLVIENDO)) for (sinRed in listOf(false, true)) {
            cambiar { copy(lista = lista(porEntregar = listOf(pedido)), sinConexion = sinRed) }
            rule.onNodeWithTag("seccion-salen-solos").assertTextEquals("Salen solos a su hora (1)")
            rule.onNodeWithText(dice).assertExists()
            for (texto in listOf("prepáralo", "Preparar ya", "sale sola", "Entregado")) rule.onNodeWithText(texto, substring = true).assertDoesNotExist()
        }
    }

    @Test
    fun `P1 Preparar ya pregunta antes, con el si lo manda una vez y el pedido pasa a Por entregar aunque se vaya la red`() {
        coEvery { repo.prepararYa(any(), any(), any()) } returns AccionResultado.Hecho
        ver(porEntregar = listOf(folio("e1", deManana.copy(sale = Instant.parse("2026-12-06T14:45:00Z")), pagado = true)))
        rule.onNodeWithText("Pagado · sale sola mañana a las 08:45").assertExists()

        rule.onNodeWithTag("folio-preparar-e1").performClick()
        rule.onNodeWithText("¿Preparar W7K3P ya?").assertExists()
        rule.onNodeWithText("Es para la salida de mañana, 09:00. Si lo mandas ahora, sale su comanda en este momento.").assertExists()
        rule.onNodeWithTag("preparar-si").assertTextEquals("Sí, preparar")
        rule.onNodeWithTag("preparar-no").assertTextEquals("No").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("preparar-si").assertDoesNotExist()
        coVerify(exactly = 0) { repo.prepararYa(any(), any(), any()) }

        rule.onNodeWithTag("folio-preparar-e1").performClick()
        dejarPasar() // lee la pregunta (hz:24d26862:D5)
        rule.onNodeWithTag("preparar-si").performClick()
        rule.waitForIdle()
        coVerify(exactly = 1) { repo.prepararYa("e1", null, null) }
        rule.onNodeWithTag("preparar-si").assertDoesNotExist()
        rule.onNodeWithText("W7K3P se está preparando").assertExists()

        // La última lista todavía lo trae esperando: se ve y se cuenta donde se entrega, una sola vez y sin su botón.
        fun dondeSeEntrega() {
            rule.onNodeWithTag("seccion-por-entregar").assertTextEquals("Por entregar (1)")
            rule.onAllNodesWithTag("folio-e1").assertCountEquals(1)
            rule.onNodeWithTag("seccion-salen-solos").assertDoesNotExist()
            rule.onNodeWithTag("folio-preparar-e1").assertDoesNotExist()
        }
        dondeSeEntrega()
        seCaeLaRed()
        dondeSeEntrega()
        rule.onNodeWithTag("folio-entregado-e1").assertIsNotEnabled()

        // Vuelve la red y la lista ya lo trae suelto.
        elServidorDice(Instant.parse("2026-12-05T18:10:00Z"))
        leida = Result.success(lista(porEntregar = listOf(folio("e1", null, pagado = true).copy(esDeSalida = true))))
        releer()
        dondeSeEntrega()
        rule.onNodeWithTag("folio-entregado-e1").assertIsEnabled()
    }

    /** Otro aparato lo adelantó, o llegó su hora, con la pregunta abierta: ya no hay nada que mandar. */
    @Test
    fun `P1 la pregunta se cierra sola si el pedido deja de esperar`() {
        ver(porEntregar = listOf(folio("e1", aLas(Instant.parse("2026-12-05T20:45:00Z"), hora = Instant.parse("2026-12-05T21:00:00Z")), pagado = true)))
        rule.onNodeWithTag("folio-preparar-e1").performClick()
        rule.onNodeWithTag("preparar-si").assertExists()
        leida = Result.success(lista(porEntregar = listOf(folio("e1", null, pagado = true))))
        releer()
        rule.onNodeWithTag("preparar-si").assertDoesNotExist()
        rule.onNodeWithTag("folio-entregado-e1").assertExists()
    }

    // Sin red manda la última hora que dijo el SERVIDOR más lo que ha pasado: el reloj de la caja puede ir 20 minutos corrido.

    /** [saleEn] segundos después de la hora del SERVIDOR, que va [atras] minutos atrás (o, en negativo, adelante) del reloj de la caja. */
    private fun verConElRelojCorrido(atras: Long, saleEn: Long) {
        val servidor = Instant.now().minusSeconds(atras * 60)
        val sale = servidor.plusSeconds(saleEn)
        ver(porEntregar = listOf(folio("e1", SalidaDeClase(sale.plusSeconds(900), "Yoga", sale), pagado = true)), servidor = servidor)
        rule.onNodeWithText("Pagado · sale sola", substring = true).assertExists()
    }

    @Test
    fun `P1 sin red un minuto antes de su hora no se adelanta aunque el reloj de la caja vaya 20 minutos adelante`() {
        verConElRelojCorrido(atras = 20, saleEn = 60)
        seCaeLaRed()
        rule.onNodeWithText(TextosPedidosEnLinea.SIN_CONEXION_FOLIOS).assertExists()
        rule.onNodeWithText("Pagado · sale sola", substring = true).assertExists()
        rule.onNodeWithText("prepáralo", substring = true).assertDoesNotExist()
    }

    @Test
    fun `P1 sin red un minuto despues de su hora se avisa aunque el reloj de la caja vaya 20 minutos atras, y al volver manda la lista`() {
        verConElRelojCorrido(atras = -20, saleEn = -60)
        seCaeLaRed()
        rule.onNodeWithText(yaEs).assertExists()
        rule.onNodeWithText("Pagado · sale sola", substring = true).assertDoesNotExist()

        elServidorDice(Instant.now().plusSeconds(20 * 60))
        leida = Result.success(lista(porEntregar = listOf(folio("e1", null, pagado = true))))
        releer()
        rule.onNodeWithText("prepáralo", substring = true).assertDoesNotExist()
        rule.onNodeWithTag("seccion-salen-solos").assertDoesNotExist()
        rule.onNodeWithTag("folio-entregado-e1").assertIsEnabled()
    }

    /** El renglón ya no dice «no hay conexión»: lo dice la franja de arriba, y con un 4xx no es la conexión. */
    @Test
    fun `P1 cuando avisa que ya es su hora, arriba de la lista se ve por que esta caja no lo sabe`() {
        verConElRelojCorrido(atras = 0, saleEn = -60)
        fun arribaDelAviso(porque: String) {
            fun y(texto: String) = rule.onNodeWithText(texto).fetchSemanticsNode().positionInRoot.y
            assertTrue(porque, y(porque) < y(yaEs))
        }
        val negado = IllegalStateException("403")
        coEvery { repo.inbox(any(), any(), any()) } returns Result.failure(negado)
        leida = Result.failure(negado)
        releer()
        arribaDelAviso("No se pudo leer la bandeja. Reintentando…")
        rule.onNodeWithText("conexión", substring = true).assertDoesNotExist()

        seCaeLaRed()
        arribaDelAviso(TextosPedidosEnLinea.SIN_CONEXION_FOLIOS)
        assertTrue(TextosPedidosEnLinea.SIN_CONEXION_FOLIOS.startsWith("Sin conexión"))
    }
}
