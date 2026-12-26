package com.avoqado.pos.giftcards

import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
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
import com.avoqado.pos.transactions.data.PendingRefund
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.transactions.presentation.ConexionDeDevolucionViewModel
import com.avoqado.pos.transactions.presentation.EstadoDelReembolso
import com.avoqado.pos.transactions.presentation.ReembolsoEnPantalla
import com.avoqado.pos.transactions.presentation.SaldoAFavorDelReembolsoViewModel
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
    private val yaCancelada = Cancelacion(false, "ALREADY_CANCELLED", "Esta venta de tarjetas ya se canceló.")
    private var cancelacion = Cancelacion(true)
    private var alLeer: suspend () -> Respuesta<CuentaDeTarjetas>? = { null }
    /** Lo que contesta el SERVIDOR al cancelar o liberar. null = lo de siempre: cancela, y al liberar otra caja ya la había resuelto. */
    private var alMandar: suspend () -> Respuesta<Nothing>? = { null }
    /** La cancelación que se revisó en cada «Liberar» que salió. */
    private val fechas = mutableListOf<String?>()
    private var actualizadas = 0
    private var puedeReembolsar = false
    private var porDevolver = 500.0
    private var guardado: PendingRefund? = null
    private var sesion = 1L
    private val cambio = "Esta cancelación cambió mientras la revisabas. Vuelve a abrir la venta para ver su estado."
    private val vm = CuentaDeTarjetasViewModel(
        repo = mockk {
            coEvery { cuenta(any(), any()) } coAnswers {
                alLeer() ?: Respuesta.Ok(CuentaDeTarjetas(orden, "1234", 500.0, "PAID", "COMPLETED", sobres = emptyList(), cancel = cancelacion))
            }
            coEvery { cancelarVenta(any(), any(), any(), any(), any()) } coAnswers { alMandar() ?: run { cancelacion = enCurso; Respuesta.Ok(listOf("t")) } }
            coEvery { liberarCancelacion(any(), any(), any(), any(), any(), any()) } coAnswers {
                fechas += arg<String?>(3)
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
            coEvery { fetchTransactionDetail(any()) } answers { Transaction("p1", method = "CASH", remainingRefundable = porDevolver) }
        },
        almacen = mockk(relaxed = true) { every { venueId } returns "v"; every { userId } returns "u"; every { generacion } answers { sesion } },
        roles = mockk<RoleManager>(relaxed = true) {
            every { canReadGiftCards } returns true
            every { canIssueRefund } answers { puedeReembolsar }
        },
        red = mockk { every { isConnected } returns MutableStateFlow(true); every { isServerReachable } returns MutableStateFlow(true) },
        refundRepository = mockk(),
        terminalPaymentService = mockk(),
        ajustes = mockk { every { managerPinOverrideEnabled } returns pin },
        reembolsos = mockk { coEvery { deLaSucursal(any()) } answers { listOfNotNull(guardado) } },
        coordinador = mockk {
            coEvery { preauthorize(any(), any(), any()) } returns true
            every { tomarPreautorizado(any(), any()) } returns "tok"
        },
    )

    /** La hoja de reembolso pide los suyos con hiltViewModel(): aquí ya están puestos, sin Hilt. */
    private val dueno = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }.also {
        val deLaHoja = listOf<ViewModel>(
            mockk<ConexionDeDevolucionViewModel>(relaxed = true) {
                every { conectado } returns MutableStateFlow(true)
                every { servidor } returns MutableStateFlow(true)
            },
            mockk<SaldoAFavorDelReembolsoViewModel>(relaxed = true) {
                every { storeCreditOnly } returns MutableStateFlow(false)
                every { storeCreditAvailable } returns MutableStateFlow(false)
                every { cliente } returns MutableStateFlow(null)
                every { guardando } returns MutableStateFlow(false)
                every { mensaje } returns MutableStateFlow(null)
            },
        )
        val puestos = ViewModelProvider(it, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = deLaHoja.first(modelClass::isInstance) as T
        })
        puestos[ConexionDeDevolucionViewModel::class.java]
        puestos[SaldoAFavorDelReembolsoViewModel::class.java]
    }

    private fun pintar() {
        rule.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides dueno) {
                GestionDeCuentaDeTarjetas(orden, onActualizada = { actualizadas++ }, viewModel = vm)
            }
        }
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
    private fun cerrarVentana() {
        rule.onNode(hasContentDescription("Cerrar")).performClick()
        rule.waitForIdle()
    }
    private fun hojaDeReembolso() = rule.onNode(hasText("Emitir reembolso"))

    /** hz:801a9cf9:D2 (Codex r7 #7): la página que se rehace a medio envío leyó la venta de antes, y ofrecía reembolsar otra vez lo mismo. */
    @Test fun `si la tableta gira con un reembolso en camino, la página se relee cuando se sabe cómo quedó`() {
        var lecturas = 0
        alLeer = { lecturas++; null }
        ReembolsoEnPantalla.estado.value = EstadoDelReembolso.EnCamino(1, "Reembolsando $500.00…")
        try {
            pintar()
            assertEquals(1 to 0, lecturas to actualizadas)
            ReembolsoEnPantalla.estado.value = EstadoDelReembolso.Termino(1, "Reembolso completado", null, hecho = true)
            rule.waitForIdle()
            assertEquals("la cuenta y la venta", 2 to 1, lecturas to actualizadas)
        } finally { ReembolsoEnPantalla.estado.value = null }
    }

    @Test fun `con un reembolso sin confirmar sólo se ofrece confirmarlo - ni otro, ni liberar`() {
        cancelacion = enCurso
        puedeReembolsar = true
        guardado = PendingRefund("v", "p1", "{}", "llave", staffName = "Ana", orderId = orden, importeCents = 50000)
        pintar()
        rule.onNode(hasText("Reembolso de $500.00 sin confirmar (lo pidió Ana)")).assertExists()
        enPantalla("Confirmar estado").assertIsEnabled()
        rule.onNode(hasText("Reembolsar completo", substring = true)).assertDoesNotExist()
        enPantalla(LIBERAR).assertIsNotEnabled()
        guardado = guardado!!.copy(orderId = "otra-venta")
        rule.runOnIdle { vm.refrescar() }
        rule.waitForIdle()
        rule.onNode(hasText("Confirmar estado")).assertDoesNotExist()
        enPantalla(LIBERAR).assertIsEnabled()
        rule.onNode(hasText("Reembolsar completo", substring = true)).assertIsEnabled()
    }

    @Test fun `si contestó mientras la tableta giraba, la venta de abajo también se entera`() {
        ReembolsoEnPantalla.estado.value = EstadoDelReembolso.Termino(1, "Reembolso completado", null, hecho = true)
        try { pintar(); assertEquals(1, actualizadas) } finally { ReembolsoEnPantalla.estado.value = null }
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
        // La cancelación entra y su relectura falla sin decir por qué: la página lo dice de todos modos.
        alLeer = { Respuesta.Rechazo(FalloDeTarjeta(500, null, null, null, null)) }
        tocarEnVentana(CANCELAR_VENTA)
        rule.onNode(isDialog()).assertDoesNotExist()
        rule.onNode(hasText("No se pudo consultar la cuenta. Reintenta.")).assertExists()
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
        cancelaYNoSeAbreElReembolso { cancelacion = yaCancelada; porDevolver = 0.0; null }

    /** Codex r15: al «no» le caía encima la hoja del cobro que falta. Se lee primero, y el botón queda en la página. */
    @Test fun `otra caja ya la canceló y falta un cobro - la hoja no se abre sola, la página lo ofrece`() {
        puedeReembolsar = true
        pintar()
        enPantalla(CANCELAR_VENTA).performClick()
        alMandar = { cancelacion = yaCancelada; Respuesta.Rechazo(FalloDeTarjeta(409, "GIFT_CARD_SALE_ALREADY_CANCELLED", yaCancelada.message, null, null)) }
        tocarEnVentana(CANCELAR_VENTA)
        rule.onNode(isDialog()).assertDoesNotExist()
        hojaDeReembolso().assertDoesNotExist()
        rule.onNode(hasText("Reembolsar completo", substring = true)).assertIsEnabled()
    }

    /** Codex r16: la relectura dice «en curso», pero la empezó otra caja: a ésta le contestaron que no. */
    @Test fun `a esta ventana le dicen que no y otra caja la empezó a cancelar - la hoja no se abre sola, la página lo ofrece`() {
        puedeReembolsar = true
        pintar()
        enPantalla(CANCELAR_VENTA).performClick()
        val bloqueada = "Una de las tarjetas de esta venta está bloqueada por otro motivo."
        alMandar = { cancelacion = enCurso; Respuesta.Rechazo(FalloDeTarjeta(409, "GIFT_CARD_BLOCKED", bloqueada, null, null)) }
        tocarEnVentana(CANCELAR_VENTA)
        rule.onNode(isDialog()).assertDoesNotExist()
        hojaDeReembolso().assertDoesNotExist()
        rule.onNode(hasText(bloqueada)).assertExists()
        rule.onNode(hasText("Reembolsar completo", substring = true)).assertIsEnabled()
    }

    @Test fun `otra caja lo devolvió con esta pantalla abierta - al tocarlo se vuelve a leer y ya no se ofrece`() {
        puedeReembolsar = true
        for (estado in listOf(enCurso, yaCancelada)) {
            cancelacion = estado; porDevolver = 500.0
            if (estado == enCurso) pintar() else { rule.runOnIdle { vm.refrescar() }; rule.waitForIdle() }
            val antes = actualizadas
            cancelacion = yaCancelada; porDevolver = 0.0
            rule.onNode(hasText("Reembolsar completo", substring = true)).performClick()
            rule.waitForIdle()
            hojaDeReembolso().assertDoesNotExist()
            rule.onNode(hasText("Reembolsar completo", substring = true)).assertDoesNotExist()
            assertEquals("La pantalla de la venta se vuelve a leer", antes + 1, actualizadas)
        }
    }

    /** hz:801a9cf9:D2: pagada en dos cobros, tras devolver el primero la venta ya está cancelada y falta el otro. */
    @Test fun `ya cancelada y con un cobro sin devolver - lo dice y lo ofrece, sin «Liberar»`() {
        puedeReembolsar = true
        cancelacion = yaCancelada
        pintar()
        rule.onNode(hasText("Esta venta de tarjetas ya se canceló.")).assertExists()
        rule.onNode(hasText("Todavía falta reembolsar esto:")).assertExists()
        rule.onNode(hasText("Reembolsar completo", substring = true)).assertIsEnabled().performClick()
        hojaDeReembolso().assertExists()
        enPantalla(LIBERAR).assertDoesNotExist()
        enPantalla(CANCELAR_VENTA).assertDoesNotExist()
    }

    @Test fun `puede reembolsar y se cancela con la ventana abierta - la hoja de reembolso se abre sola`() {
        puedeReembolsar = true
        pintar()
        enPantalla(CANCELAR_VENTA).performClick()
        tocarEnVentana(CANCELAR_VENTA)
        assertEquals(1, actualizadas)
        hojaDeReembolso().assertExists()
    }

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
        cerrarVentana()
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
        cerrarVentana()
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

    // La que cerró pudo abrir otra ventana de la venta («Cambiar destino»): la hoja le caería encima. La página ya trae su botón.
    @Test fun `puede reembolsar y cerró la ventana antes de la respuesta - la hoja de reembolso no se abre sola`() {
        puedeReembolsar = true
        cierraEnCamino { null }
        hojaDeReembolso().assertDoesNotExist()
        rule.onNode(hasText("Reembolsar completo", substring = true)).assertIsEnabled()
    }

    @Test fun `la respuesta se pierde y cierran la ventana con la X - se vuelven a leer la cuenta y la venta`() {
        pintar()
        enPantalla(CANCELAR_VENTA).performClick()
        cerrarVentana()
        assertEquals("De esa ventana no salió nada", 0, actualizadas)
        alMandar = { cancelacion = enCurso; Respuesta.SinRespuesta }
        enPantalla(CANCELAR_VENTA).performClick()
        tocarEnVentana(CANCELAR_VENTA)
        avisoEnVentana("No se pudo comprobar la cancelación. Reintenta con esta misma ventana.").assertExists()
        assertEquals("Con la ventana abierta se reintenta en ella", 0, actualizadas)
        cerrarVentana()
        rule.onNode(isDialog()).assertDoesNotExist()
        assertEquals("La pantalla de la venta se vuelve a leer", 1, actualizadas)
        rule.onNode(hasText("Reintenta con esta misma ventana", substring = true)).assertDoesNotExist()
        rule.onNode(hasText(DEVUELVE_COMPLETO)).assertExists()
        enPantalla(CANCELAR_VENTA).assertDoesNotExist()
        enPantalla(LIBERAR).assertIsEnabled()
    }

    @Test fun `se pierden la respuesta y la relectura - no se ofrece nada y queda «Volver a consultar la cuenta»`() {
        alMandar = { Respuesta.SinRespuesta }
        pintar()
        enPantalla(CANCELAR_VENTA).performClick()
        tocarEnVentana(CANCELAR_VENTA)
        alLeer = { Respuesta.Rechazo(FalloDeTarjeta(404, null, null, null, null)) }
        cerrarVentana()
        enPantalla(CANCELAR_VENTA).assertDoesNotExist()
        enPantalla(LIBERAR).assertDoesNotExist()
        alLeer = { null }
        enPantalla(VOLVER_A_CONSULTAR_CUENTA).performClick()
        rule.waitForIdle()
        enPantalla(CANCELAR_VENTA).assertIsEnabled()
    }

    // Codex código 4e-3 r3 #3: la casilla y la fecha de esa ventana eran de la cancelación que se revisó antes.
    @Test fun `vuelve a entrar la misma persona con la petición en camino - la ventana se cierra sola y la siguiente es de la cancelación de ahora`() {
        val deAhora = "2026-12-21T11:30:00.000Z"
        cancelacion = enCurso
        pintar()
        enPantalla(LIBERAR).performClick()
        casilla().performClick()
        alMandar = { sesion++; cancelacion = enCurso.copy(desde = deAhora); Respuesta.SinRespuesta }
        tocarEnVentana(LIBERAR)
        rule.onNode(isDialog()).assertDoesNotExist()
        assertEquals("La pantalla de la venta se vuelve a leer", 1, actualizadas)
        enPantalla(LIBERAR).performClick()
        casilla().assertIsOff()
        enVentana(LIBERAR).assertIsNotEnabled()
        casilla().performClick()
        tocarEnVentana(LIBERAR)
        assertEquals(listOf(enCurso.desde, deAhora), fechas)
    }

    @Test fun `la ventana de «Liberar» no repite el aviso de la página, y el suyo se ve aunque sea el mismo`() {
        val perdida = "No se pudo comprobar la liberación. Reintenta con esta misma ventana."
        val rechazada = "Esta venta no se puede liberar ahora."
        cancelacion = enCurso
        pintar()
        // Al cerrar se relee: la página dice lo de la cuenta, o lo que contestó el SERVIDOR si la cerraron antes de que rechazara.
        for ((enLaPagina, enSuVentana, cierraAntes) in listOf(Triple(DEVUELVE_COMPLETO, perdida, false), Triple(DEVUELVE_COMPLETO, rechazada, true),
            Triple(rechazada, rechazada, false))) {
            var enCamino = CompletableDeferred(Unit)
            alMandar = {
                enCamino.await()
                if (enSuVentana == perdida) Respuesta.SinRespuesta else Respuesta.Rechazo(FalloDeTarjeta(422, "OTRO", rechazada, null, null))
            }
            rule.onNode(hasText(enLaPagina)).assertExists()
            enPantalla(LIBERAR).performClick()
            avisoEnVentana(enLaPagina).assertDoesNotExist()
            casilla().performClick()
            repeat(2) { tocarEnVentana(LIBERAR); avisoEnVentana(enSuVentana).assertExists() }
            if (cierraAntes) { enCamino = CompletableDeferred(); tocarEnVentana(LIBERAR) }
            cerrarVentana()
            enCamino.complete(Unit)
            rule.waitForIdle()
            rule.onNode(hasText(perdida)).assertDoesNotExist()
        }
        rule.onNode(hasText(DEVUELVE_COMPLETO)).assertExists()
        assertEquals("Al cerrar cada una también se vuelve a leer la venta", 3, actualizadas)
    }
}
