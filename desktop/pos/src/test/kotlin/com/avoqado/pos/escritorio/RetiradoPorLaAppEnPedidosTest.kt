package com.avoqado.pos.escritorio

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import com.avoqado.pos.orders.data.model.OrderDetail
import com.avoqado.pos.orders.presentation.OrderItemsSection
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

/** hz:4e5813dd:D2: en «Pedidos», lo que Uber o Rappi retiró del pedido salía como un producto normal. */
@OptIn(ExperimentalTestApi::class)
class RetiradoPorLaAppEnPedidosTest {
    private fun orden(retirado: String) = Json { ignoreUnknownKeys = true }.decodeFromString(
        OrderDetail.serializer(),
        """{"id":"o1","items":[{"id":"a","productName":"Platillo","total":50},{"id":"b","productName":"Bebida","total":30$retirado}]}""",
    )

    @Test fun `sólo lo retirado lo dice, debajo de su nombre y con su importe`() = runComposeUiTest {
        setContent { MaterialTheme { OrderItemsSection(orden(""","retirado":true""")) } }
        onAllNodesWithText("Retirado por la app").assertCountEquals(1)
        val (platillo, bebida, aviso) = listOf("Platillo", "Bebida", "Retirado por la app").map { onNodeWithText(it).getUnclippedBoundsInRoot() }
        assertTrue(platillo.bottom <= bebida.top && bebida.bottom <= aviso.top)
        onNodeWithText("$30.00").assertExists()
    }

    @Test fun `con un SERVIDOR anterior se ve como antes`() = runComposeUiTest {
        setContent { MaterialTheme { OrderItemsSection(orden("")) } }
        onNodeWithText("Bebida").assertExists()
        onNodeWithText("Retirado por la app").assertDoesNotExist()
    }
}
