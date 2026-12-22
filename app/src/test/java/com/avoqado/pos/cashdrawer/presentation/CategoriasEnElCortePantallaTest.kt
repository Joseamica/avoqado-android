package com.avoqado.pos.cashdrawer.presentation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.CategoriasDelCorte
import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
import com.avoqado.pos.cashdrawer.data.VentasPorCategoria
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:310453f8:D3 · Lo que ve quien hace el corte en «Ventas por categoría», en cada estado. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CategoriasEnElCortePantallaTest {

    @get:Rule val rule = createComposeRule()

    private val abierta = CashDrawerSessionEntity(
        id = "srv-1", venueId = "venue-1", deviceName = "Caja 1", openedByStaffId = "st1", openedByName = "Ana Ruiz",
        openedAt = 1_785_000_000_000L, startingAmountCents = 50_000,
    )
    private val cerrada = abierta.copy(status = "CLOSED", closedAt = 1_785_030_000_000L, actualAmountCents = 50_000)
    private val lista = VentasPorCategoria.Lista(
        listOf(VentasPorCategoria.Renglon("Bebidas", 12, 24_000), VentasPorCategoria.Renglon("Devoluciones", null, -3_000)), 21_000,
    )

    private data class Caso(val ventas: VentasPorCategoria, val parcial: Boolean = false, val verEsperado: Boolean = true)

    @Test
    fun `cada estado dice lo suyo y el conteo ciego no enseña importes`() {
        var caso by mutableStateOf(Caso(lista))
        var reintentos = 0
        rule.setContent {
            DailyReportView(
                session = if (caso.parcial) abierta else cerrada,
                events = emptyList(),
                tenderBreakdown = listOf(CashDrawerRepository.TenderRow("CASH", 21_000)),
                isPartial = caso.parcial,
                showExpected = caso.verEsperado,
                ventasPorCategoria = caso.ventas,
                onRetryCategorias = { reintentos++ },
                onDismiss = {},
            )
        }
        fun ve(otro: Caso) { caso = otro; rule.waitForIdle() }

        rule.onNodeWithText("Bebidas · 12 unidades").assertExists()
        rule.onNodeWithText("$240.00").assertExists()
        rule.onNodeWithText("Devoluciones").assertExists()
        rule.onNodeWithText(CategoriasDelCorte.NO_CUADRA).assertDoesNotExist()

        ve(Caso(lista.copy(totalCents = 20_000)))
        rule.onNodeWithText(CategoriasDelCorte.NO_CUADRA).assertExists()

        ve(Caso(lista, parcial = true, verEsperado = false))
        rule.onNodeWithText(CorteTicketBuilder.OCULTO_CIEGO).assertExists()
        rule.onNodeWithText("$240.00").assertDoesNotExist()

        ve(Caso(VentasPorCategoria.Consultando))
        rule.onNodeWithText(CategoriasDelCorte.CONSULTANDO).assertExists()

        // El SERVIDOR todavía ve abierta la caja que aquí ya cerró.
        ve(Caso(VentasPorCategoria.Ocultas))
        rule.onNodeWithText(CategoriasDelCorte.NO_DISPONIBLE).assertExists()
        rule.onNodeWithText("Reintentar").performScrollTo().performClick()
        assertEquals(1, reintentos)

        ve(Caso(VentasPorCategoria.SinSoporte))
        rule.onNodeWithText(CategoriasDelCorte.TITULO).assertDoesNotExist()
    }
}
