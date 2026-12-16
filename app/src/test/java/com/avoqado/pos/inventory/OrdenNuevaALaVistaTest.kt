package com.avoqado.pos.inventory

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import com.avoqado.pos.inventory.data.model.PurchaseOrder
import com.avoqado.pos.inventory.presentation.InventoryViewModel
import com.avoqado.pos.inventory.presentation.purchaseorders.BorradorDeOrden
import com.avoqado.pos.inventory.presentation.purchaseorders.PurchaseOrdersView
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:99a60f18:D1 (full-testing en la SAMSUNG, 15-dic): la orden se creó después de salir de Inventario; al volver, la recarga la puso
 * arriba de la primera y la lista se quedó anclada: la nueva no se veía y parecía que no se había creado.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class OrdenNuevaALaVistaTest {

    @get:Rule val rule = createComposeRule()

    private fun orden(id: String) = PurchaseOrder(
        id = id,
        venueId = "venue-a",
        supplierName = "Proveedor $id",
        status = "DRAFT",
        createdAt = "2026-12-15T10:00:00.000Z",
        createdByName = "",
    )

    private val ordenes = MutableStateFlow((1..40).map { orden("vieja-$it") })

    private fun pinta() {
        val viewModel = mockk<InventoryViewModel>(relaxed = true) {
            every { purchaseOrders } returns ordenes
            every { purchaseOrdersLoadFailed } returns MutableStateFlow(false)
            every { poSearchQuery } returns MutableStateFlow("")
            every { nuevaOrden } returns MutableStateFlow<BorradorDeOrden?>(null)
        }
        rule.setContent { PurchaseOrdersView(viewModel) }
        rule.onNodeWithText("Proveedor vieja-1").assertIsDisplayed()
    }

    @Test
    fun `hasta arriba, la orden que llega con la recarga se ve`() {
        pinta()
        ordenes.value = listOf(orden("nueva")) + ordenes.value
        rule.waitForIdle()
        rule.onNodeWithText("Proveedor nueva").assertIsDisplayed()
    }

    @Test
    fun `quien ya bajo a ver una orden vieja no pierde su lugar`() {
        pinta()
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(25)
        rule.onNodeWithText("Proveedor vieja-26").assertIsDisplayed()
        ordenes.value = listOf(orden("nueva")) + ordenes.value
        rule.waitForIdle()
        rule.onNodeWithText("Proveedor vieja-26").assertIsDisplayed()
    }
}
