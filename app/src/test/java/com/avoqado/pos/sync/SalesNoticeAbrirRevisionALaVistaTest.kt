package com.avoqado.pos.sync

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.payment.data.CapturaDelCobro
import com.avoqado.pos.payment.data.ConciliacionDelCobro
import com.avoqado.pos.sync.data.SalesNoticeSnapshot
import com.avoqado.pos.sync.presentation.SalesNoticeDetail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * D5 (hz:7790b122:D5): en la tablet en horizontal, el detalle de una venta «Necesita revisión» dice que un gerente la revise en
 * «Abrir revisión», pero ese botón era el último y quedaba bajo el borde (sólo se veían «Entendido» y «Copiar folio»).
 * Ahora va primero, a la vista sin deslizar; «Entendido» y «Copiar folio» siguen ahí.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // medidas de texto reales: con el modo viejo el texto no mide lo que en el aparato
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w900dp-h540dp-land")
class SalesNoticeAbrirRevisionALaVistaTest {

    @get:Rule val rule = createComposeRule()

    private val captura = CapturaDelCobro(venueId = "v1", key = "334c264d-b72f-4788-85d0-117e160ff959", amountCents = 3000,
        tipCents = 0, method = "CASH", cashTenderedCents = 4000, changeCents = 1000)

    private val fila = SalesNoticeSnapshot(
        venueId = "v1", origin = "PAYMENT", id = captura.key, createdAt = 1L, type = "ORDER", method = "CASH", amountCents = 3000,
        tipCents = 0, tenderTypeId = null, tenderRevision = null, reference = null, orderId = null, state = "FAILED",
        capture = ConciliacionDelCobro.guardarCaptura(captura), body = null, result = null, reason = null, error = null, code = null,
        reviewedAt = null, reviewedBy = null, reviewRole = null, cashTenderedCents = 4000, changeCents = 1000, splitType = null,
        customerId = null, failedGroup = 1, interruptedGroup = 0, q15Group = 0, rejectedGroup = 0,
        acknowledgedActor = null, acknowledgedAt = null,
    )

    @Test
    fun `en la tablet horizontal Abrir revision se ve sin deslizar y Entendido y Copiar folio siguen`() {
        rule.setContent {
            AvoqadoTheme(darkTheme = true) {
                Column(Modifier.fillMaxSize()) {
                    // Lo que en la foto del 8-dic ocupan el aviso de arriba, «Ventas», las pestañas y la barra de abajo (~170 dp).
                    Spacer(Modifier.height(170.dp))
                    Row(Modifier.weight(1f)) {
                        Spacer(Modifier.weight(0.4f))
                        SalesNoticeDetail(fila, false, false, {}, {}, {}, false, true, false, {}, Modifier.weight(0.6f).fillMaxHeight())
                    }
                }
            }
        }
        rule.onNodeWithText("Necesita revisión").assertIsDisplayed()
        rule.onNodeWithText("Abrir revisión").assertIsDisplayed()
        rule.onNodeWithText("Entendido").assertExists()
        rule.onNodeWithText("Copiar folio").assertExists()
    }
}
