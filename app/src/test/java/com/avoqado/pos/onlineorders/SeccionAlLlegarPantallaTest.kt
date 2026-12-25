package com.avoqado.pos.onlineorders

import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.onlineorders.domain.ConteosPorPagar
import com.avoqado.pos.onlineorders.domain.CursoresPorPagar
import com.avoqado.pos.onlineorders.domain.DesenlaceDeGuardado
import com.avoqado.pos.onlineorders.domain.GuardadoParaCaja
import com.avoqado.pos.onlineorders.domain.Inbox
import com.avoqado.pos.onlineorders.domain.ListaPorPagar
import com.avoqado.pos.onlineorders.domain.RenglonDeGuardado
import com.avoqado.pos.onlineorders.domain.ResultadoYaLlego
import com.avoqado.pos.onlineorders.presentation.CambioPendiente
import com.avoqado.pos.onlineorders.presentation.DialogoDeCambioDeTotal
import com.avoqado.pos.onlineorders.presentation.GuardadoCard
import com.avoqado.pos.onlineorders.presentation.OnlineOrdersScreen
import com.avoqado.pos.onlineorders.presentation.OnlineOrdersViewModel
import com.avoqado.pos.onlineorders.presentation.seccionAlLlegar
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * «Se prepara al llegar» en la pantalla: con SÓLO guardados (`showTile=false`, sin «Por pagar» ni «Por entregar») la sección, su nota y
 * el buscador se pintan, con plan o sin él (nunca el teaser). Los testTags son los que usa el recorrido del aparato.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SeccionAlLlegarPantallaTest {

    @get:Rule val rule = createComposeRule()

    private fun guardado(id: String, folio: String, nombre: String? = "Ana", desenlace: DesenlaceDeGuardado? = null) = GuardadoParaCaja(
        id, folio, nombre, 8400,
        listOf(RenglonDeGuardado("Café", 2, null, listOf("Leche de avena" to 1)), RenglonDeGuardado(null, 1, null, emptyList())),
        Instant.parse("2026-12-05T20:00:00Z"), null, Instant.parse("2026-12-04T23:00:00Z"), desenlace,
    )

    private fun lista(vararg g: GuardadoParaCaja) = ListaPorPagar(
        true, false, 30, ConteosPorPagar(0, 0, g.count { it.desenlace == null }), emptyList(), emptyList(),
        CursoresPorPagar(null, null, null), alLlegar = g.toList(),
    )

    private fun armar(
        lista: ListaPorPagar,
        tienePlan: Boolean = true,
        vigilanteVio: Boolean = true,
        repo: OnlineOrdersRepository = mockk(),
        leer: suspend () -> ListaPorPagar = { lista },
    ): OnlineOrdersViewModel {
        coEvery { repo.inbox(any(), any(), any()) } returns Result.success(
            Inbox(Instant.parse("2026-12-05T10:00:00Z"), 0, 0, 0, emptyList(), false, false, null),
        )
        return OnlineOrdersViewModel(
            repositorio = repo,
            permisoActualizar = { true },
            permisoCancelar = { true },
            tienePlan = { tienePlan },
            hayPedidosAbiertos = { vigilanteVio }, // el vigilante lo prende con guardados (`hayAlLlegar`)
            permisoCobrar = { true },
            leerPorPagar = { _, _, _ -> Result.success(leer()) },
            foliosGuardados = { lista },
        )
    }

    @Test
    fun conSoloGuardadosSeVeLaSeccionConSuNotaYElBuscador() {
        val vm = armar(lista(guardado("g1", "W4K7")))
        rule.setContent { OnlineOrdersScreen(onDismiss = {}, viewModel = vm) }
        rule.waitForIdle()
        rule.onNodeWithText("Se prepara al llegar · 1").assertExists()
        rule.onNodeWithText("Los pidieron antes de que abrieras caja. No van a cocina hasta que el cliente llegue y los cobres.").assertExists()
        rule.onNodeWithTag("buscador-folios").assertExists()
        rule.onNodeWithTag("seccion-al-llegar").assertExists()
        rule.onNodeWithTag("ya-llego-g1").assertExists()
        rule.onNodeWithTag("cancelar-guardado-g1").assertExists()
        rule.onNodeWithTag("teaser-pedidos").assertDoesNotExist()
    }

    @Test
    fun sinPlanTambienSeVeLaSeccionYNoElTeaser() {
        val vm = armar(lista(guardado("g1", "W4K7")), tienePlan = false)
        rule.setContent { OnlineOrdersScreen(onDismiss = {}, viewModel = vm) }
        rule.waitForIdle()
        rule.onNodeWithText("Se prepara al llegar · 1").assertExists()
        rule.onNodeWithTag("teaser-pedidos").assertDoesNotExist()
    }

    @Test
    fun sinPlanYSinRespuestaDelVigilanteLaListaPropiaQuitaElCandado() {
        // Codex r1 #7: el vigilante todavía no contesta; la pantalla ya tiene guardados (de su copia o del SERVIDOR).
        val vm = armar(lista(guardado("g1", "W4K7")), tienePlan = false, vigilanteVio = false)
        rule.setContent { OnlineOrdersScreen(onDismiss = {}, viewModel = vm) }
        rule.waitForIdle()
        rule.onNodeWithText("Se prepara al llegar · 1").assertExists()
        rule.onNodeWithTag("teaser-pedidos").assertDoesNotExist()
    }

    @Test
    fun alEscribirW4KSigueLaTarjetaDeW4K7() {
        val vm = armar(lista(guardado("g1", "W4K7"), guardado("g2", "Z9Q2", nombre = "Luis")))
        rule.setContent { OnlineOrdersScreen(onDismiss = {}, viewModel = vm) }
        rule.waitForIdle()
        rule.onNodeWithTag("buscador-folios").performTextInput("W4K")
        rule.waitForIdle()
        rule.onNodeWithTag("ya-llego-g1").assertExists()
        rule.onNodeWithTag("ya-llego-g2").assertDoesNotExist()
    }

    @Test
    fun cobrarDelFolioSeApagaMientrasYaLlego() {
        // Codex r2: un «Ya llegó» en curso apaga el «Cobrar» manual de los folios (y los demás «Ya llegó»); sólo el suyo dice «Abriendo…».
        val folio = com.avoqado.pos.onlineorders.domain.OnlineOrder(
            orderId = "o1", onlineOrderId = "oo-1", orderNumber = "W4K7",
            status = com.avoqado.pos.onlineorders.domain.OnlineOrderStatus.PENDING_ACCEPTANCE, paymentMode = "PAY_AT_PICKUP",
            paymentStatus = "PENDING", customerName = "Ana", customerPhone = null, note = null,
            createdAt = Instant.parse("2026-12-05T10:00:00Z"), acceptDeadlineAt = null, estimatedReadyAt = null,
            totalCents = 8400, remainingCents = 8400, needsPrint = false, items = emptyList(), requiresAcceptance = false,
        )
        val l = lista(guardado("g2", "W9P2"), guardado("g3", "Z9Q2", nombre = "Luis"))
            .copy(showTile = true, porPagar = listOf(folio), counts = ConteosPorPagar(1, 0, 2))
        val repo = mockk<OnlineOrdersRepository>()
        coEvery { repo.yaLlego("g2", null, null) } coAnswers { kotlinx.coroutines.CompletableDeferred<ResultadoYaLlego>().await() }
        val vm = armar(l, repo = repo)
        rule.setContent { OnlineOrdersScreen(onDismiss = {}, viewModel = vm) }
        rule.waitForIdle()
        rule.onNodeWithTag("folio-cobrar-o1").assertIsEnabled()
        // La tarjeta del guardado queda abajo de la lista (fuera de la ventana de Robolectric): el toque se hace por el ViewModel.
        rule.runOnIdle { vm.yaLlego(guardado("g2", "W9P2")) }
        rule.waitForIdle()
        // hz:23731050:D2: el folio de OTRO pedido sólo espera: apagado, sin «Abriendo…».
        rule.onNodeWithTag("folio-cobrar-o1").assertIsNotEnabled().assertTextEquals("Cobrar")
    }

    private fun folio(id: String, numero: String) = com.avoqado.pos.onlineorders.domain.OnlineOrder(
        orderId = id, onlineOrderId = "oo-$id", orderNumber = numero,
        status = com.avoqado.pos.onlineorders.domain.OnlineOrderStatus.PENDING_ACCEPTANCE, paymentMode = "PAY_AT_PICKUP",
        paymentStatus = "PENDING", customerName = "Ana", customerPhone = null, note = null,
        createdAt = Instant.parse("2026-12-05T10:00:00Z"), acceptDeadlineAt = null, estimatedReadyAt = null,
        totalCents = 8400, remainingCents = 8400, needsPrint = false, items = emptyList(), requiresAcceptance = false,
    )

    @Test
    fun elCobrarDelFolioQueNacioDeYaLlegoDiceAbriendoHastaQueTermina() {
        // hz:23731050:D2: el SERVIDOR contesta «Cobrar», el folio APARECE en «Por pagar» con la relectura y el cobro todavía lee el
        // saldo (red lenta): su «Cobrar» dice «Abriendo…» apagado, no gris sin texto. Al terminar (aquí, saldo no leído) vuelve a «Cobrar».
        var actual = lista(guardado("g2", "W9P2"), guardado("g3", "Z9Q2", nombre = "Luis"))
        val repo = mockk<OnlineOrdersRepository>()
        coEvery { repo.yaLlego("g2", null, null) } coAnswers {
            actual = lista(guardado("g3", "Z9Q2", nombre = "Luis")).copy(showTile = true, porPagar = listOf(folio("o1", "W9P2")),
                counts = ConteosPorPagar(1, 0, 1))
            ResultadoYaLlego.Cobrar("o1", "W9P2")
        }
        val saldo = kotlinx.coroutines.CompletableDeferred<Result<com.avoqado.pos.onlineorders.domain.SaldoDelPedido>>()
        coEvery { repo.saldoDelPedido("o1") } coAnswers { saldo.await() }
        val vm = armar(actual, repo = repo, leer = { actual })
        rule.setContent { OnlineOrdersScreen(onDismiss = {}, viewModel = vm) }
        rule.waitForIdle()
        rule.onNodeWithTag("folio-cobrar-o1").assertDoesNotExist()
        rule.runOnIdle { vm.yaLlego(guardado("g2", "W9P2")) }
        rule.waitForIdle()
        rule.onNodeWithTag("folio-cobrar-o1").assertIsNotEnabled().assertTextEquals("Abriendo…")
        rule.runOnIdle { saldo.complete(Result.failure(IllegalStateException("500"))) }
        rule.waitForIdle()
        rule.onNodeWithTag("folio-cobrar-o1").assertIsEnabled().assertTextEquals("Cobrar")
    }

    @Test
    fun cancelarElFolioNoDiceAbriendo() {
        // Codex D2 r1 #1: cancelar ocupa el mismo folio, pero no lo está abriendo: su «Cobrar» se apaga sin decir «Abriendo…».
        val l = lista().copy(showTile = true, porPagar = listOf(folio("o1", "W9P2")), counts = ConteosPorPagar(1, 0, 0))
        val repo = mockk<OnlineOrdersRepository>()
        coEvery { repo.cancel("o1") } coAnswers { kotlinx.coroutines.CompletableDeferred<com.avoqado.pos.onlineorders.domain.AccionResultado>().await() }
        val vm = armar(l, repo = repo)
        rule.setContent { OnlineOrdersScreen(onDismiss = {}, viewModel = vm) }
        rule.waitForIdle()
        rule.runOnIdle { vm.cancelar("o1") }
        rule.waitForIdle()
        rule.onNodeWithTag("folio-cobrar-o1").assertIsNotEnabled().assertTextEquals("Cobrar")
    }

    @Test
    fun sinRespuestaDiceQueHacerYNoHayBotonRevisar() {
        // Rumbo A: la caja no recuerda el guardado; el aviso dice qué hacer y se cierra con «Entendido».
        val repo = mockk<OnlineOrdersRepository>()
        coEvery { repo.yaLlego("g1", null, null) } returns ResultadoYaLlego.SinRespuesta
        val vm = armar(lista(guardado("g1", "W4K7")), repo = repo)
        rule.setContent { OnlineOrdersScreen(onDismiss = {}, viewModel = vm) }
        rule.waitForIdle()
        rule.runOnIdle { vm.yaLlego(guardado("g1", "W4K7")) }
        rule.waitForIdle()
        rule.onNodeWithText("No se pudo confirmar si ya llegó: vuelve a tocar «Ya llegó» o búscalo en «Por pagar»").assertExists()
        rule.onNodeWithText("Revisar").assertDoesNotExist()
        rule.onNodeWithText("Entendido").assertExists().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("No se pudo confirmar si ya llegó", substring = true).assertDoesNotExist()
    }

    @Test
    fun conOtroYaLlegoEnCaminoLaTarjetaEsperaSinAbriendo() {
        rule.setContent {
            GuardadoCard(guardado("g3", "Z9Q2"), puedeYaLlego = true, puedeCancelar = true, sinConexion = false, ocupado = false,
                onYaLlego = {}, onCancelar = {}, otroEnCurso = true)
        }
        rule.onNodeWithTag("ya-llego-g3").assertIsNotEnabled()
        rule.onNodeWithTag("cancelar-guardado-g3").assertIsNotEnabled()
        rule.onNodeWithText("Abriendo…").assertDoesNotExist()
    }

    private fun tarjeta(g: GuardadoParaCaja, puede: Boolean = true, sinConexion: Boolean = false, ocupado: Boolean = false, onYaLlego: () -> Unit = {}, onCancelar: () -> Unit = {}) {
        rule.setContent {
            GuardadoCard(g, puedeYaLlego = puede, puedeCancelar = true, sinConexion = sinConexion, ocupado = ocupado, onYaLlego = onYaLlego, onCancelar = onCancelar)
        }
    }

    @Test
    fun laTarjetaDiceSuContenidoYElBotonLlama() {
        var toques = 0
        tarjeta(guardado("g1", "W4K7"), onYaLlego = { toques++ })
        rule.onNodeWithText("2 × Café").assertExists()
        rule.onNodeWithText("Producto ya no disponible", substring = true).assertExists()
        rule.onNodeWithText("Ya llegó").assertIsEnabled()
        rule.mainClock.advanceTimeBy(600) // «Ya llegó» contesta medio segundo después de verse
        rule.onNodeWithText("Ya llegó").performClick()
        assertEquals(1, toques)
    }

    /** Termina el «Ya llegó» de otro y el botón se vuelve a habilitar: el dedo que venía repitiendo el toque no cuenta. */
    @Test
    fun `P1 Ya llego contesta medio segundo despues de volver a habilitarse`() {
        var otroEnCurso by androidx.compose.runtime.mutableStateOf(true)
        var toques = 0
        rule.setContent {
            GuardadoCard(guardado("g1", "W4K7"), puedeYaLlego = true, puedeCancelar = true, sinConexion = false, ocupado = false,
                onYaLlego = { toques++ }, onCancelar = {}, otroEnCurso = otroEnCurso)
        }
        rule.onNodeWithTag("ya-llego-g1").assertIsNotEnabled()
        rule.mainClock.advanceTimeBy(600)
        otroEnCurso = false
        rule.waitForIdle()
        rule.onNodeWithTag("ya-llego-g1").assertIsEnabled().performClick()
        assertEquals(0, toques)
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithTag("ya-llego-g1").performClick()
        assertEquals(1, toques)
    }

    @Test
    fun sinRedElBotonDiceNecesitaConexionYNoSeEsconde() {
        tarjeta(guardado("g1", "W4K7"), sinConexion = true)
        rule.onNodeWithTag("ya-llego-g1").assertIsNotEnabled()
        rule.onNodeWithTag("cancelar-guardado-g1").assertIsNotEnabled()
        rule.onAllNodesWithText("Necesita conexión").assertCountEquals(2)
    }

    @Test
    fun ocupadoDiceAbriendoYUnVencidoNoTraeBotones() {
        tarjeta(guardado("g1", "W4K7"), ocupado = true)
        rule.onNodeWithText("Abriendo…").assertIsNotEnabled()
    }

    @Test
    fun unGuardadoConDesenlaceDiceVencioSinBotones() {
        tarjeta(guardado("g1", "W4K7", desenlace = DesenlaceDeGuardado.VENCIDO))
        rule.onNodeWithText("Venció").assertExists()
        rule.onNodeWithTag("ya-llego-g1").assertDoesNotExist()
        rule.onNodeWithTag("cancelar-guardado-g1").assertDoesNotExist()
    }

    @Test
    fun sinPermisoDeCobroNoHayYaLlego() {
        tarjeta(guardado("g1", "W4K7"), puede = false)
        rule.onNodeWithTag("ya-llego-g1").assertDoesNotExist()
        rule.onNodeWithTag("cancelar-guardado-g1").assertExists()
    }

    @Test
    fun elDialogoDeCambioDeTotalTraeSusDosBotonesYSeApagaSinRed() {
        val cambio = CambioPendiente(guardado("g1", "W4K7"), ResultadoYaLlego.CambioDeTotal("84.00", "90.00", listOf("PUNTOS"), false))
        var cobrar = 0
        var no = 0
        var sinRed by androidx.compose.runtime.mutableStateOf(false)
        rule.setContent { DialogoDeCambioDeTotal(cambio, sinConexion = sinRed, onCobrar = { cobrar++ }, onNo = { no++ }) }
        rule.onNodeWithText("Cobrar $90.00").assertExists()
        // hz:24d26862:D5: sale encima de «Ya llegó»: el segundo toque no acepta un total que nadie ha leído.
        rule.onNodeWithTag("cambio-de-total-cobrar").performClick()
        assertEquals(0, cobrar)
        rule.mainClock.advanceTimeBy(600)
        rule.waitForIdle()
        rule.onNodeWithTag("cambio-de-total-cobrar").assertIsEnabled().performClick()
        rule.onNodeWithTag("cambio-de-total-no").performClick()
        assertEquals(1, cobrar)
        assertEquals(1, no)
        sinRed = true
        rule.waitForIdle()
        rule.onNodeWithTag("cambio-de-total-cobrar").assertIsNotEnabled()
    }

    // MARK: - hz:be9ff982:D1: los ya pagados en línea

    private fun pagado(orderId: String = "o1", folio: String = "W4K7", pagado: Boolean = true, desenlace: DesenlaceDeGuardado? = null) =
        guardado("x", folio, desenlace = desenlace).copy(guardadoId = null, orderId = orderId, pagado = pagado)

    private val vencio = "Venció: el dueño lo devuelve o lo marca entregado desde el panel. No lo cobres."

    private fun sinBotones() {
        rule.onNodeWithText("Ya llegó").assertDoesNotExist()
        rule.onNodeWithText("Cancelar pedido").assertDoesNotExist()
        rule.onNodeWithText("Cobrar", substring = true).assertDoesNotExist()
    }

    @Test
    fun `P1 un pagado dice Pagado con su monto y solo ofrece Ya llego`() {
        var toques = 0
        tarjeta(pagado(), onYaLlego = { toques++ })
        rule.onNodeWithText("Pagado").assertExists()
        rule.onNodeWithText("\$84.00").assertExists()
        rule.onNodeWithText("Cancelar pedido").assertDoesNotExist()
        rule.onNodeWithText("Cobrar", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Ya llegó").assertIsEnabled()
        rule.mainClock.advanceTimeBy(600) // «Ya llegó» contesta medio segundo después de verse
        rule.onNodeWithText("Ya llegó").performClick()
        assertEquals(1, toques)
    }

    /** Con el SERVIDOR colgado la relectura no termina: el botón que el aviso pide tocar ya sirve. */
    @Test
    fun `P1 un pagado sin respuesta deja Ya llego habilitado con su aviso a la vista aunque la lista siga leyendose`() {
        val repo = mockk<OnlineOrdersRepository>()
        coEvery { repo.yaLlegoPagado("o1", any(), any()) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlegoPagado.SinRespuesta
        var colgada: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        val l = lista(pagado())
        val vm = armar(l, repo = repo, leer = { colgada?.await(); l })
        rule.setContent { OnlineOrdersScreen(onDismiss = {}, viewModel = vm) }
        rule.waitForIdle()
        colgada = kotlinx.coroutines.CompletableDeferred()

        rule.runOnIdle { vm.yaLlego(pagado()) }
        rule.waitForIdle()
        rule.onNodeWithText("No se pudo confirmar si ya llegó: vuelve a tocar «Ya llegó»", substring = true).assertExists()
        rule.onNodeWithTag("ya-llego-o1").assertIsEnabled().assertTextEquals("Ya llegó")
        rule.runOnIdle { vm.yaLlego(pagado()) }
        rule.waitForIdle()
        coVerify(exactly = 2) { repo.yaLlegoPagado("o1", any(), any()) }
    }

    @Test
    fun `P1 con cuenta y sin pago confirmado dice Confirmando el pago y se puede volver a tocar`() {
        tarjeta(pagado(pagado = false))
        rule.onNodeWithText("Confirmando el pago").assertExists()
        rule.onNodeWithText("Pagado").assertDoesNotExist()
        rule.onNodeWithText("Cancelar pedido").assertDoesNotExist()
        rule.onNodeWithText("Cobrar", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Vale hasta", substring = true).assertExists()
        rule.onNodeWithText("Ya llegó").assertIsEnabled()
    }

    @Test
    fun `P1 un pagado vencido dice que lo resuelve el dueño y no trae botones`() {
        tarjeta(pagado(desenlace = DesenlaceDeGuardado.VENCIDO))
        rule.onNodeWithText("Pagado").assertExists()
        rule.onNodeWithText(vencio).assertExists()
        rule.onNodeWithText("Venció").assertDoesNotExist()
        sinBotones()
    }

    @Test
    fun `P1 uno vencido que el banco todavia confirma solo dice Confirmando el pago`() {
        tarjeta(pagado(pagado = false, desenlace = DesenlaceDeGuardado.VENCIDO))
        rule.onNodeWithText("Confirmando el pago").assertExists()
        rule.onNodeWithText("Venció", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Vale hasta", substring = true).assertDoesNotExist()
        sinBotones()
    }

    @Test
    fun `P1 un pagado cancelado solo dice Cancelado`() {
        tarjeta(pagado(desenlace = DesenlaceDeGuardado.CANCELADO))
        rule.onNodeWithText("Cancelado").assertExists()
        rule.onNodeWithText("Pagado").assertDoesNotExist()
        sinBotones()
    }

    @Test
    fun `P1 sin red el pagado se ve y su boton lo dice`() {
        tarjeta(pagado(), sinConexion = true)
        rule.onNodeWithText("Pagado").assertExists()
        rule.onNodeWithText("Necesita conexión").assertIsNotEnabled()
    }

    /** La sección entera, alta de sobra para que Robolectric componga todas sus tarjetas. */
    private fun seccion(vararg g: GuardadoParaCaja, ocupados: Set<String> = emptySet(), puedeYaLlego: Boolean = true) {
        rule.setContent {
            androidx.compose.foundation.lazy.LazyColumn(androidx.compose.ui.Modifier.requiredHeight(4000.dp)) {
                seccionAlLlegar(
                    guardados = g.toList(), numero = g.size, guardadoHaceMin = null, hayMas = false, totalDelServidor = g.size, sinConexion = false,
                    cargandoMas = false, ocupados = ocupados, puedeYaLlego = puedeYaLlego, puedeYaLlegoPagado = true, puedeCancelar = true,
                    onYaLlego = {}, onCancelar = {}, ahoraDelServidor = Instant.parse("2026-12-05T10:00:00Z"),
                ) {}
            }
        }
    }

    @Test
    fun `P1 un guardado y dos pagados con el mismo folio salen los tres, con la nota que no manda cobrar`() {
        seccion(guardado("g1", "W4K7"), pagado("o1"), pagado("o2"))
        rule.onAllNodesWithText("Ya llegó").assertCountEquals(3)
        rule.onAllNodesWithText("Pagado").assertCountEquals(2)
        rule.onAllNodesWithText("Cancelar pedido").assertCountEquals(1)
        rule.onNodeWithText("Los pidieron antes de que abrieras caja. No van a cocina hasta que el cliente llegue.").assertExists()
    }

    @Test
    fun `P1 sin permiso de cobrar el pagado conserva su Ya llego y el guardado no`() {
        seccion(guardado("g1", "W4K7"), pagado("o1"), puedeYaLlego = false)
        rule.onNodeWithTag("ya-llego-g1").assertDoesNotExist()
        rule.onNodeWithTag("ya-llego-o1").assertIsEnabled()
    }

    @Test
    fun `P1 el Ya llego de un pagado solo apaga su tarjeta y el de un guardado las apaga todas`() {
        var ocupados by androidx.compose.runtime.mutableStateOf(setOf("guardado:p:o1"))
        rule.setContent {
            androidx.compose.foundation.lazy.LazyColumn(androidx.compose.ui.Modifier.requiredHeight(4000.dp)) {
                seccionAlLlegar(
                    guardados = listOf(guardado("g1", "W9P2"), pagado("o1"), pagado("o2")), numero = 3, guardadoHaceMin = null, hayMas = false,
                    totalDelServidor = 3, sinConexion = false, cargandoMas = false, ocupados = ocupados, puedeYaLlego = true,
                    puedeYaLlegoPagado = true, puedeCancelar = true, onYaLlego = {}, onCancelar = {}, ahoraDelServidor = Instant.EPOCH,
                ) {}
            }
        }
        rule.onNodeWithTag("ya-llego-o1").assertIsNotEnabled().assertTextEquals("Avisando…")
        rule.onNodeWithTag("ya-llego-o2").assertIsEnabled()
        rule.onNodeWithTag("ya-llego-g1").assertIsEnabled()
        rule.runOnIdle { ocupados = setOf("ya-llego:g1") }
        rule.waitForIdle()
        for (id in listOf("o1", "o2", "g1")) rule.onNodeWithTag("ya-llego-$id").assertIsNotEnabled()
        rule.onNodeWithTag("ya-llego-g1").assertTextEquals("Abriendo…")
        rule.onAllNodesWithText("Avisando…").assertCountEquals(0)
    }

    @Test
    fun `P1 en la pantalla un puesto que actualiza y no cobra ve activo el Ya llego del pagado`() {
        val repo = mockk<OnlineOrdersRepository>()
        coEvery { repo.inbox(any(), any(), any()) } returns Result.success(Inbox(Instant.parse("2026-12-05T10:00:00Z"), 0, 0, 0, emptyList(), false, false, null))
        val l = lista(pagado("o1"))
        val vm = OnlineOrdersViewModel(
            repositorio = repo, permisoActualizar = { true }, permisoCancelar = { false }, tienePlan = { true }, hayPedidosAbiertos = { true },
            permisoCobrar = { false }, leerPorPagar = { _, _, _ -> Result.success(l) }, foliosGuardados = { l },
        )
        rule.setContent { OnlineOrdersScreen(onDismiss = {}, viewModel = vm) }
        rule.waitForIdle()
        rule.onNodeWithTag("ya-llego-o1").assertIsEnabled()
    }
}
