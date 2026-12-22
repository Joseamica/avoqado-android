package com.avoqado.pos.onlineorders

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.onlineorders.domain.ConteosPorPagar
import com.avoqado.pos.onlineorders.domain.CursoresPorPagar
import com.avoqado.pos.onlineorders.domain.GuardadoParaCaja
import com.avoqado.pos.onlineorders.domain.Inbox
import com.avoqado.pos.onlineorders.domain.ListaPorPagar
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.onlineorders.domain.SalidaDeClase
import com.avoqado.pos.onlineorders.presentation.OnlineOrdersScreen
import com.avoqado.pos.onlineorders.presentation.OnlineOrdersViewModel
import io.mockk.coEvery
import io.mockk.mockk
import java.time.Instant
import org.junit.After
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

    @After fun restaurar() = VenueTimeZone.set(zonaDeAntes)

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

    private fun ver(
        porPagar: List<OnlineOrder>, porEntregar: List<OnlineOrder> = emptyList(), alLlegar: List<GuardadoParaCaja> = emptyList(),
        efectivoSinSubir: Map<String, Long> = emptyMap(),
    ) {
        val repo = mockk<OnlineOrdersRepository>()
        coEvery { repo.inbox(any(), any(), any()) } returns Result.success(
            Inbox(Instant.parse("2026-12-05T18:00:00Z"), 0, 0, 0, emptyList(), storeOff = false, truncated = false, nextCursor = null),
        )
        val lista = ListaPorPagar(
            true, true, 30, ConteosPorPagar(porPagar.size, porEntregar.size, alLlegar.size), porPagar, porEntregar,
            CursoresPorPagar(null, null), alLlegar = alLlegar,
        )
        val vm = OnlineOrdersViewModel(
            repositorio = repo, permisoActualizar = { true }, permisoCancelar = { true }, tienePlan = { true }, hayPedidosAbiertos = { true },
            permisoCobrar = { true }, leerPorPagar = { _, _, _ -> Result.success(lista) }, foliosGuardados = { lista },
            efectivoEnCola = { efectivoSinSubir },
        )
        rule.setContent { OnlineOrdersScreen(onDismiss = {}, viewModel = vm) }
        rule.waitForIdle()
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
        rule.onNodeWithText("Los pidieron antes de que abrieras caja. No van a cocina hasta que la clienta llegue y los cobres.").assertExists()
        rule.onNodeWithText("Los pidieron para cuando termine su clase", substring = true).assertDoesNotExist()
    }

    /** El efectivo cobrado en esta caja que todavía no sube pasa el folio a «Por entregar»: con su salida a la vista nadie lo prepara antes. */
    @Test
    fun `P1 lo cobrado aqui en efectivo que aun no sube dice para que salida es en Por entregar`() {
        val deHoy = SalidaDeClase(Instant.parse("2026-12-05T21:00:00Z"), "Yoga")
        ver(porPagar = listOf(folio("f1", deHoy)), efectivoSinSubir = mapOf("f1" to 8400L))

        rule.onNodeWithTag("folio-cobrar-f1").assertDoesNotExist()
        rule.onNodeWithTag("folio-guardado-f1").assertExists()
        rule.onNodeWithTag("folio-salida-f1").assertTextEquals("Para la salida de hoy, 15:00 · Yoga")
    }
}
