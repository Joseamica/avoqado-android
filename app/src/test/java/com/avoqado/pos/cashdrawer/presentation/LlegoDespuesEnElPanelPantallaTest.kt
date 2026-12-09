package com.avoqado.pos.cashdrawer.presentation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.avoqado.pos.cashdrawer.data.LlegoDespues
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:de3ca3e4:D1: bajo la frase del corte firmado, la línea que manda al panel sale sólo si el corte está firmado por el SERVIDOR y el
 * aparato ya no tiene su «Llegó después» al día. Sin firma, en un corte parcial, o con el dato al día, no sale.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LlegoDespuesEnElPanelPantallaTest {

    @get:Rule val rule = createComposeRule()

    private val caja = CashDrawerSessionEntity(
        id = "srv-1", venueId = "venue-1", deviceName = "Caja 1", openedByStaffId = "st1", openedByName = "Ana Ruiz",
        openedAt = 1_785_000_000_000L, startingAmountCents = 500_000, status = "CLOSED", closedAt = 1_785_030_000_000L,
        actualAmountCents = 528_000, overShortCents = 0,
    )

    private data class Caso(val firmado: Boolean, val enElPanel: Boolean, val parcial: Boolean = false)

    @Test
    fun `la linea del panel sale solo firmado y sin el dato al dia`() {
        var caso by mutableStateOf(Caso(firmado = true, enElPanel = true))
        rule.setContent {
            DailyReportView(
                session = caja,
                events = emptyList(),
                isPartial = caso.parcial,
                firmado = caso.firmado,
                llegoDespuesEnElPanel = caso.enElPanel,
                onDismiss = {},
            )
        }
        rule.onNodeWithText(LlegoDespues.FRASE_CORTE_FIRMADO).assertExists()
        rule.onNodeWithText(LlegoDespues.LINEA_DEL_PANEL).assertExists()

        caso = Caso(firmado = true, enElPanel = false)
        rule.waitForIdle()
        rule.onNodeWithText(LlegoDespues.FRASE_CORTE_FIRMADO).assertExists()
        rule.onNodeWithText(LlegoDespues.LINEA_DEL_PANEL).assertDoesNotExist()

        caso = Caso(firmado = false, enElPanel = true)
        rule.waitForIdle()
        rule.onNodeWithText(LlegoDespues.LINEA_DEL_PANEL).assertDoesNotExist()

        caso = Caso(firmado = true, enElPanel = true, parcial = true)
        rule.waitForIdle()
        rule.onNodeWithText(LlegoDespues.LINEA_DEL_PANEL).assertDoesNotExist()
    }
}
