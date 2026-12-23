package com.avoqado.pos.tables.presentation

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:ffa5d034:D4: la tarjeta «Por sincronizar — enviado a cocina» ofrece el mismo «…» por tiempo que lo ya enviado. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MarcharPorSincronizarPantallaTest {

    @get:Rule
    val compose = createComposeRule()

    private val postres = ServiceCourseSnapshot("desserts", "Postres", "STANDARD")

    private fun linea(id: String, nombre: String, tiempo: ServiceCourseSnapshot) =
        PendingLine(CartItem(id = id, type = CartItemType.ProductItem("p-$id"), name = nombre, unitPrice = 8000, serviceCourse = tiempo), null,
            externalId = "sync:r1:$id")

    private val tocados = mutableListOf<Pair<String?, String>>()

    private fun pintar(lineas: List<PendingLine>, rechazada: Boolean = false) = compose.setContent {
        AvoqadoTheme { QueuedRoundsCard(lineas, rechazada) { curso, nombre -> tocados += curso to nombre } }
    }

    @Test
    fun `cada tiempo trae un solo menu con su nombre`() {
        pintar(listOf(linea("0", "Flan", postres), linea("1", "Sopa", ServiceCourseSnapshot("immediate", "Inmediato", "IMMEDIATE")), linea("2", "Pay", postres)))

        compose.onAllNodesWithContentDescription("Acciones del tiempo").assertCountEquals(2)
        compose.onNodeWithText("Postres").assertExists()
        compose.onAllNodesWithContentDescription("Acciones del tiempo")[0].performClick()
        compose.onAllNodesWithContentDescription("Acciones del tiempo")[1].performClick()
        assertEquals(listOf<Pair<String?, String>>("Postres" to "Postres", null to "Inmediato"), tocados)
    }

    /** hz:f9598584:D1: sin internet, la única puerta para liberarlo era la de lo ya sincronizado. */
    @Test
    fun `lo que se libera por producto trae el mismo menu mientras sincroniza`() {
        pintar(listOf(linea("0", "Flan", postres.copy(preparationVersion = 1)), linea("1", "Pay", postres.copy(preparationVersion = 1))))
        compose.onAllNodesWithContentDescription("Acciones del tiempo").assertCountEquals(1)
        compose.onAllNodesWithContentDescription("Acciones del tiempo")[0].performClick()
        assertEquals(listOf<Pair<String?, String>>("Postres" to "Postres"), tocados)
    }

    @Test
    fun `una ronda rechazada que se libera por producto tampoco trae menu`() {
        pintar(listOf(linea("0", "Flan", postres.copy(preparationVersion = 1))), rechazada = true)
        compose.onAllNodesWithContentDescription("Acciones del tiempo").assertCountEquals(0)
    }

    /** Codex r1 #8: «Importe personalizado» en un tiempo por producto estrenaba un menú con «0 productos». */
    @Test
    fun `un tiempo que solo tiene un importe suelto no trae menu`() {
        val importe = CartItem(id = "9", type = CartItemType.CustomAmount, name = "Importe personalizado", unitPrice = 5000,
            serviceCourse = postres.copy(preparationVersion = 1))
        pintar(listOf(PendingLine(importe, null, externalId = "sync:r1:9")))
        compose.onAllNodesWithContentDescription("Acciones del tiempo").assertCountEquals(0)
        compose.onNodeWithText("1× Importe personalizado · Postres").assertExists()
    }

    @Test
    fun `una ronda rechazada no trae menu`() {
        pintar(listOf(linea("0", "Flan", postres)), rechazada = true)
        compose.onAllNodesWithContentDescription("Acciones del tiempo").assertCountEquals(0)
        compose.onNodeWithText("1× Flan · Postres").assertExists()
    }
}
