package com.avoqado.pos.giftcards

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.giftcards.data.Cancelacion
import com.avoqado.pos.giftcards.data.CuentaDeTarjetas
import com.avoqado.pos.giftcards.data.FalloDeTarjeta
import com.avoqado.pos.giftcards.data.Respuesta
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas.CANCELAR_VENTA
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas.DEVUELVE_COMPLETO
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas.LIBERAR
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas.VOLVER_A_CONSULTAR_CUENTA
import com.avoqado.pos.giftcards.presentation.CuentaDeTarjetasViewModel
import com.avoqado.pos.giftcards.presentation.GestionDeCuentaDeTarjetas
import com.avoqado.pos.orders.data.model.OrderDetail
import com.avoqado.pos.orders.data.model.OrderPaymentInfo
import com.avoqado.pos.transactions.data.model.Transaction
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Permisos 4e-3 (hz:1c2e2347:D7): la CAJERA sin `giftCards:manage`, con «PIN de gerente» prendido. La ventana de «Cancelar venta» y de
 * «Liberar» es de UNA operación: se cierra cuando ésa terminó, con éxito o porque la cancelación cambió.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CuentaDeTarjetasConPinPantallaTest {
    @get:Rule val rule = createComposeRule()

    private val orden = "c323456789012345678901234"
    private val enCurso = Cancelacion(false, "IN_PROGRESS", desde = "2026-12-21T10:00:00.000Z")
    private val pin = MutableStateFlow(true)
    private var cancelacion = Cancelacion(true)
    private var alLeer: suspend () -> Respuesta<CuentaDeTarjetas>? = { null }
    /** Lo que contesta el SERVIDOR al cancelar o liberar. null = lo de siempre: cancela, y al liberar otra caja ya la había resuelto. */
    private var alMandar: suspend () -> Respuesta<Nothing>? = { null }
    private var actualizadas = 0
    private var puedeReembolsar = false
    private val cambio = "Esta cancelación cambió mientras la revisabas. Vuelve a abrir la venta para ver su estado."
    private val vm = CuentaDeTarjetasViewModel(
        repo = mockk {
            coEvery { cuenta(any(), any()) } coAnswers {
                alLeer() ?: Respuesta.Ok(CuentaDeTarjetas(orden, "1234", 500.0, "PAID", "COMPLETED", sobres = emptyList(), cancel = cancelacion))
            }
            coEvery { cancelarVenta(any(), any(), any(), any(), any()) } coAnswers { alMandar() ?: run { cancelacion = enCurso; Respuesta.Ok(listOf("t")) } }
            coEvery { liberarCancelacion(any(), any(), any(), any(), any(), any()) } coAnswers {
                alMandar() ?: run {
                    cancelacion = enCurso.copy(desde = "2026-12-21T11:30:00.000Z")
                    Respuesta.Rechazo(FalloDeTarjeta(409, "GIFT_CARD_CANCEL_CHANGED", cambio, null, null))
                }
            }
        },
        ordenes = mockk {
            coEvery { fetchOrderDetail(any()) } returns OrderDetail(orden, payments = listOf(OrderPaymentInfo("p1", status = "COMPLETED")))
        },
        transacciones = mockk {
            coEvery { fetchTransactionDetail(any()) } returns Transaction("p1", method = "CASH", remainingRefundable = 500.0)
        },
        almacen = mockk(relaxed = true) { every { venueId } returns "v"; every { userId } returns "u" },
        roles = mockk<RoleManager>(relaxed = true) {
            every { canReadGiftCards } returns true
            every { canIssueRefund } answers { puedeReembolsar }
        },
        red = mockk { every { isConnected } returns MutableStateFlow(true); every { isServerReachable } returns MutableStateFlow(true) },
        refundRepository = mockk(),
        terminalPaymentService = mockk(),
        ajustes = mockk { every { managerPinOverrideEnabled } returns pin },
        coordinador = mockk {
            coEvery { preauthorize(any(), any(), any()) } returns true
            every { tomarPreautorizado(any(), any()) } returns "tok"
        },
    )

    private fun pintar() {
        rule.setContent { GestionDeCuentaDeTarjetas(orden, onActualizada = { actualizadas++ }, viewModel = vm) }
        rule.waitForIdle()
    }
    private fun enPantalla(texto: String) = rule.onNode(hasText(texto) and hasClickAction() and !hasAnyAncestor(isDialog()))
    private fun enVentana(texto: String) = rule.onNode(hasText(texto) and hasClickAction() and hasAnyAncestor(isDialog()))
    private fun avisoEnVentana(texto: String) = rule.onNode(hasText(texto) and hasAnyAncestor(isDialog()))
    private fun casilla() = rule.onNode(isToggleable())
    private fun tocarEnVentana(texto: String) {
        enVentana(texto).performClick()
        rule.waitForIdle()
    }

    @Test fun `cancelar con PIN - la ventana se cierra, «Liberar» queda listo y el reembolso sigue pidiendo su permiso`() {
        pintar()
        enPantalla(CANCELAR_VENTA).performClick()
        tocarEnVentana(CANCELAR_VENTA)
        rule.onNode(isDialog()).assertDoesNotExist()
        assertEquals("La pantalla de la venta se vuelve a leer", 1, actualizadas)
        enPantalla(CANCELAR_VENTA).assertDoesNotExist()
        enPantalla(LIBERAR).assertIsEnabled()
        rule.onNode(hasText("Reembolsar completo", substring = true)).assertIsNotEnabled()
        rule.onNode(hasText("No tienes permiso para reembolsar. Pídeselo a tu gerente.")).assertExists()
    }

    @Test fun `409 al liberar - la ventana se cierra, el aviso se queda y la siguiente empieza con la casilla sin marcar`() {
        cancelacion = enCurso
        pintar()
        enPantalla(LIBERAR).performClick()
        casilla().performClick()
        tocarEnVentana(LIBERAR)
        rule.onNode(isDialog()).assertDoesNotExist()
        assertEquals(1, actualizadas)
        rule.onNode(hasText(cambio)).assertExists()
        enPantalla(LIBERAR).performClick()
        avisoEnVentana(cambio).assertDoesNotExist()
        casilla().assertIsOff()
        enVentana(LIBERAR).assertIsNotEnabled()
    }

    @Test fun `sin la fecha de la cancelación «Liberar» se apaga y «Volver a consultar la cuenta» la trae`() {
        pintar()
        enPantalla(CANCELAR_VENTA).performClick()
        // La cancelación entra y su relectura falla sin decir por qué: no hay ningún aviso que pintar.
        alLeer = { Respuesta.Rechazo(FalloDeTarjeta(500, null, null, null, null)) }
        tocarEnVentana(CANCELAR_VENTA)
        rule.onNode(isDialog()).assertDoesNotExist()
        enPantalla(LIBERAR).assertIsNotEnabled()
        alLeer = { null }
        enPantalla(VOLVER_A_CONSULTAR_CUENTA).performClick()
        rule.waitForIdle()
        enPantalla(LIBERAR).assertIsEnabled()
    }

    /** La CAJERA de fábrica sí puede reembolsar: tras cancelar, la hoja se le abre sola, pero sólo si la relectura dice que sigue en curso. */
    private fun cancelaYNoSeAbreElReembolso(relectura: suspend () -> Respuesta<CuentaDeTarjetas>?) {
        puedeReembolsar = true
        pintar()
        enPantalla(CANCELAR_VENTA).performClick()
        alLeer = relectura
        tocarEnVentana(CANCELAR_VENTA)
        assertEquals("La cancelación sí terminó", 1, actualizadas)
        rule.onNode(isDialog()).assertDoesNotExist()
        rule.onNode(hasText("Reembolsar completo", substring = true)).assertDoesNotExist()
    }

    @Test fun `puede reembolsar y la relectura falla tras cancelar - la hoja de reembolso no se abre`() =
        cancelaYNoSeAbreElReembolso { Respuesta.Rechazo(FalloDeTarjeta(500, null, null, null, null)) }

    @Test fun `puede reembolsar y otra caja ya devolvió - la hoja de reembolso no se abre`() =
        cancelaYNoSeAbreElReembolso { cancelacion = Cancelacion(false, "ALREADY_CANCELLED", "Esta venta de tarjetas ya se canceló."); null }

    // Como «Regresar el saldo» (4e-2): un botón prendido que no hace nada no se queda en la pantalla.
    @Test fun `apagan el PIN con la ventana abierta - su botón se apaga y «Cancelar venta» se va`() {
        pintar()
        enPantalla(CANCELAR_VENTA).performClick()
        enVentana(CANCELAR_VENTA).assertIsEnabled()
        pin.value = false
        rule.waitForIdle()
        enVentana(CANCELAR_VENTA).assertIsNotEnabled()
        enPantalla(CANCELAR_VENTA).assertDoesNotExist()
    }

    @Test fun `cierran la ventana mientras se relee la cuenta - la pantalla de la venta también se vuelve a leer, como en develop`() {
        pintar()
        enPantalla(CANCELAR_VENTA).performClick()
        val lectura = CompletableDeferred<Unit>()
        alLeer = { lectura.await(); null }
        tocarEnVentana(CANCELAR_VENTA)
        rule.onNode(hasContentDescription("Cerrar")).performClick()
        rule.waitForIdle()
        rule.onNode(isDialog()).assertDoesNotExist()
        lectura.complete(Unit)
        rule.waitForIdle()
        assertEquals(1, actualizadas)
        enPantalla(LIBERAR).assertIsEnabled()
    }

    /** Codex código 4e-3 r1 #1: la petición de «Cancelar venta» ya salió, la CAJERA cierra con la X y después el SERVIDOR [contesta]. */
    private fun cierraEnCamino(contesta: () -> Respuesta<Nothing>?) {
        val enCamino = CompletableDeferred<Unit>()
        alMandar = { enCamino.await(); contesta() }
        pintar()
        enPantalla(CANCELAR_VENTA).performClick()
        tocarEnVentana(CANCELAR_VENTA)
        rule.onNode(hasContentDescription("Cerrar")).performClick()
        rule.waitForIdle()
        rule.onNode(isDialog()).assertDoesNotExist()
        enCamino.complete(Unit)
        rule.waitForIdle()
        assertEquals("La pantalla de la venta se vuelve a leer", 1, actualizadas)
        enPantalla(CANCELAR_VENTA).assertDoesNotExist()
        enPantalla(LIBERAR).assertIsEnabled()
        rule.onNode(hasText(DEVUELVE_COMPLETO)).assertExists()
    }

    @Test fun `cierran la ventana con la petición en camino y sí se canceló - la página lo enseña`() = cierraEnCamino { null }

    @Test fun `cierran la ventana con la petición en camino y la respuesta se pierde - la página se vuelve a leer`() =
        cierraEnCamino { cancelacion = enCurso; Respuesta.SinRespuesta }

    @Test fun `la ventana de «Liberar» no repite el aviso de la página, y el suyo se ve aunque sea el mismo`() {
        val perdida = "No se pudo comprobar la liberación. Reintenta con esta misma ventana."
        cancelacion = enCurso
        alMandar = { Respuesta.SinRespuesta }
        pintar()
        // La página dice primero lo de la cuenta y después lo que quedó de la ventana anterior.
        for (enLaPagina in listOf(DEVUELVE_COMPLETO, perdida)) {
            rule.onNode(hasText(enLaPagina)).assertExists()
            enPantalla(LIBERAR).performClick()
            avisoEnVentana(enLaPagina).assertDoesNotExist()
            casilla().performClick()
            repeat(2) { tocarEnVentana(LIBERAR); avisoEnVentana(perdida).assertExists() }
            rule.onNode(hasContentDescription("Cerrar")).performClick()
            rule.waitForIdle()
        }
    }
}
