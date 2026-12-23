package com.avoqado.pos.escritorio

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.orders.data.model.OrderDetail
import com.avoqado.pos.orders.presentation.OrderTotalsSection
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

/** hz:c17d3715:D5: en «Pedidos», Subtotal $250 y Descuento $40 daban un Total de $231 sin decir los $21 del cargo por servicio. */
@OptIn(ExperimentalTestApi::class)
class CargoPorServicioEnPedidosTest {
    private fun orden(extra: String) = Json { ignoreUnknownKeys = true }.decodeFromString(
        OrderDetail.serializer(), """{"id":"o1","orderNumber":"42","subtotal":250,"discountAmount":40$extra}""",
    )

    @Test fun `el detalle dice el cargo por servicio antes del Total, y sin cargo no sale`() = runComposeUiTest {
        val order = mutableStateOf(orden(""","serviceChargeAmount":21,"total":231"""))
        setContent { AvoqadoTheme(darkTheme = false) { OrderTotalsSection(order.value) } }
        onNodeWithText("$21.00").assertExists()
        val (descuento, cargo, total) = listOf("Descuento", "Cargo por servicio", "Total").map { onNodeWithText(it).getUnclippedBoundsInRoot() }
        assertTrue(descuento.bottom <= cargo.top && cargo.bottom <= total.top)
        // En $0, o de un SERVIDOR que no lo manda: como antes.
        for (sinCargo in listOf(""","serviceChargeAmount":0,"total":210""", ""","total":210""")) {
            order.value = orden(sinCargo)
            waitForIdle()
            onNodeWithText("Cargo por servicio").assertDoesNotExist()
            onNodeWithText("$210.00").assertExists()
        }
    }

    // Auditoría r1 #1: al cobrar, el SERVIDOR mete la propina en el total; un pedido de plataforma la trae aparte.
    @Test fun `la propina que va dentro del Total sale antes del Total, y la que va aparte no`() = runComposeUiTest {
        val order = mutableStateOf(orden(""","serviceChargeAmount":21,"tipAmount":30,"total":261"""))
        setContent { AvoqadoTheme(darkTheme = false) { OrderTotalsSection(order.value) } }
        onNodeWithText("$30.00").assertExists()
        val (cargo, propina, total) = listOf("Cargo por servicio", "Propina", "Total").map { onNodeWithText(it).getUnclippedBoundsInRoot() }
        assertTrue(cargo.bottom <= propina.top && propina.bottom <= total.top)
        order.value = orden(""","tipAmount":30.1,"total":240.1""") // sin cargo también sale, y los centavos no la esconden
        waitForIdle()
        onNodeWithText("$30.10").assertExists()
        for (aparte in listOf(""","tipAmount":30,"total":210""", ""","total":210""")) {
            order.value = orden(aparte)
            waitForIdle()
            onNodeWithText("Propina").assertDoesNotExist()
        }
    }
}
