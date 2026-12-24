package com.avoqado.pos.inventory

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferApi
import com.avoqado.pos.inventory.presentation.traslados.InterVenueTransfersView
import com.avoqado.pos.inventory.presentation.traslados.InterVenueTransfersViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:1e91f553:D5: sin el plan, «Traslados» se dibuja borrosa detrás del aviso del plan. No le pide nada al SERVIDOR (contestaba
 * 403) ni abre su ventana de error, que salía encima de ese aviso.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TrasladosSinPlanPantallaTest {

    @get:Rule val rule = createComposeRule()

    private val api = mockk<InterVenueTransferApi>(relaxed = true) {
        coEvery { list() } returns Result.failure(IllegalStateException("Sin acceso"))
    }
    private val viewModel = InterVenueTransfersViewModel(
        api = api,
        secureStorage = mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue-1" },
        roleManager = mockk(relaxed = true),
        stockRefresher = mockk(relaxed = true),
    )

    @Test
    fun `sin el plan no pide la lista ni abre la ventana de error`() {
        rule.setContent { InterVenueTransfersView(bloqueado = true, viewModel = viewModel) }
        rule.waitForIdle()

        coVerify(exactly = 0) { api.list() }
        rule.onNodeWithText("No se pudo completar").assertDoesNotExist()
    }

    /** El plan se sabe tarde: la lista ya se pidió y ya falló cuando aparece el aviso del plan. */
    @Test
    fun `un error de antes tampoco sale encima del aviso del plan`() {
        viewModel.refresh()
        rule.setContent { InterVenueTransfersView(bloqueado = true, viewModel = viewModel) }
        rule.waitForIdle()

        rule.onNodeWithText("No se pudo completar").assertDoesNotExist()
        // Tampoco se queda guardado para salir al contratar el plan.
        assertNull(viewModel.error.value)
    }

    @Test
    fun `con el plan pide la lista y su error si se ve`() {
        rule.setContent { InterVenueTransfersView(bloqueado = false, viewModel = viewModel) }
        rule.waitForIdle()

        coVerify(exactly = 1) { api.list() }
        rule.onNodeWithText("No se pudo completar").assertIsDisplayed()
    }
}
