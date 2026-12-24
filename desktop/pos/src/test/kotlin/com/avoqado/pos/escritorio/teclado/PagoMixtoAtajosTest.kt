package com.avoqado.pos.escritorio.teclado

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.escritorio.Bitacora
import com.avoqado.escritorio.Escritorio
import com.avoqado.escritorio.configuracionDeAndroid
import com.avoqado.pos.designsystem.components.AtajosDeTeclado
import com.avoqado.pos.designsystem.components.BarreraDeAtajos
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.escritorio.Inyector
import com.avoqado.pos.giftcards.data.PruebaDeTarjeta
import com.avoqado.pos.giftcards.data.TarjetaConsultada
import com.avoqado.pos.giftcards.data.TarjetaIdentificada
import com.avoqado.pos.giftcards.domain.ConductaDeTarjeta
import com.avoqado.pos.giftcards.domain.FilaDeLaCaja
import com.avoqado.pos.giftcards.domain.MontoOfrecido
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas
import com.avoqado.pos.giftcards.presentation.MontoConSaldoSheet
import com.avoqado.pos.payment.data.OnlineTerminal
import com.avoqado.pos.payment.data.model.PaymentContext
import com.avoqado.pos.payment.domain.EstadoDeLaCuenta
import com.avoqado.pos.payment.domain.FormaPreparadaDeMesa
import com.avoqado.pos.payment.domain.ManualPaymentChoice
import com.avoqado.pos.payment.domain.ManualPaymentMethod
import com.avoqado.pos.payment.domain.PagoDeLaCuenta
import com.avoqado.pos.payment.domain.PagoPreparadoDeMesa
import com.avoqado.pos.payment.domain.PreparacionDeMesa
import com.avoqado.pos.payment.domain.TenderTypeOption
import com.avoqado.pos.payment.domain.UltimoPagoDeMesa
import com.avoqado.pos.payment.presentation.CambioConfirmadoDeMesa
import com.avoqado.pos.payment.presentation.EditorDeMontoMixto
import com.avoqado.pos.payment.presentation.HojaDeSaldo
import com.avoqado.pos.payment.presentation.PagoMixtoVisible
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.payment.presentation.PaymentMethodSelectionScreen
import com.avoqado.pos.payment.presentation.TerminalSelectionScreen
import java.nio.file.Files
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PagoMixtoAtajosTest {
    @BeforeTest fun contextoDeEscritorio() {
        if (runCatching { Escritorio.contexto }.isSuccess) return
        val carpeta = Files.createTempDirectory("Avoqado pago mixto atajos")
        Bitacora.iniciar(carpeta)
        val actividad = ActividadDeEscritorio(carpeta)
        Escritorio.instalar(actividad, Inyector.crear(actividad))
    }

    private val cuenta = EstadoDeLaCuenta(
        totalCents = 100_000, pagadoCents = 0, faltaCents = 100_000, propinaPagadaCents = 0,
        pagada = false, pagos = emptyList(),
    )

    private fun selector(
        cuentaVisible: EstadoDeLaCuenta,
        recibido: Int?,
        onTarjeta: (Int) -> Unit,
        onExacto: (Int) -> Unit = {},
        recepcionMixtaEsUltima: Boolean = false,
        onEfectivo: (Int, Boolean) -> Unit,
    ) = PagoMixtoVisible(
        cuentaVisible, "sesion", "Mesa 4 · Cuenta", recibido, emptyMap(), {},
        onTarjeta, onEfectivo, { _, _ -> }, {}, false, null,
        onEfectivoExacto = onExacto,
        recepcionMixtaEsUltima = recepcionMixtaEsUltima,
    )

    @Test fun `el aviso conserva fija la tecla cero en pantalla chica con letra grande`() = runComposeUiTest {
        val saldo = 123_456
        var monto by mutableStateOf(saldo)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 2f)) {
                MaterialTheme {
                    Box(Modifier.width(240.dp)) {
                        EditorDeMontoMixto(monto, saldo, true, { monto = it.toInt() }, { monto = 0 })
                    }
                }
            }
        }
        val cero = onNodeWithText("0", useUnmergedTree = true)
        val posicionInicial = cero.getUnclippedBoundsInRoot().top
        onNodeWithText("4", useUnmergedTree = true).performClick()
        onNodeWithText("Quedarán $1,234.52 por pagar").assertExists()
        assertEquals(posicionInicial, cero.getUnclippedBoundsInRoot().top)
    }

    @Test fun `P1 F4 y Tarjeta usan monto vivo y la pistola nunca cobra`() = runComposeUiTest {
        val solicitudes = mutableListOf<Int>()
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    Box(Modifier.onKeyEvent { it.type == KeyEventType.KeyDown && AtajosDeTeclado.atender(it.key) }) {
                        PaymentMethodSelectionScreen(
                            paymentContext = PaymentContext(subtotalCents = 100_000),
                            onMethodSelected = {}, onCancel = {},
                            pagoMixto = selector(cuenta, null, { solicitudes += it }) { _, _ -> },
                        )
                    }
                }
            }
        }
        onNodeWithText("Monto de este pago", useUnmergedTree = true).assertExists()
        val teclaCero = onNodeWithText("0", useUnmergedTree = true)
        val posicionInicialDelCero = teclaCero.getUnclippedBoundsInRoot().top
        onNodeWithText("4", useUnmergedTree = true).performClick()
        assertEquals(posicionInicialDelCero, teclaCero.getUnclippedBoundsInRoot().top)
        repeat(4) { teclaCero.performClick() }
        onNodeWithText("Quedarán $600.00 por pagar").assertExists()
        onNodeWithText("Tarjeta").performClick()
        runOnIdle { assertEquals(listOf(40_000), solicitudes) }
        onNode(isFocused()).performKeyInput {
            pressKey(Key.Backspace)
            pressKey(Key.Four)
            pressKey(Key.Enter)
            pressKey(Key.Spacebar)
            pressKey(Key.F4)
        }
        runOnIdle { assertEquals(listOf(40_000, 40_004), solicitudes) }
    }

    @Test fun `CERO Mesas empieza en cero y Usar todo el saldo se sustituye con el primer digito`() = runComposeUiTest {
        val tarjetas = mutableListOf<Int>()
        val efectivo = mutableListOf<Int>()
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    PaymentMethodSelectionScreen(
                        paymentContext = PaymentContext(subtotalCents = 100_000),
                        onMethodSelected = {}, onCancel = {},
                        pagoMixto = selector(cuenta, null, { tarjetas += it }, onExacto = { efectivo += it }) { _, _ -> },
                    )
                }
            }
        }
        onNodeWithText("Monto de este pago").assertExists()
        onNodeWithText("$0.00").assertExists()
        onNodeWithText("Por pagar").assertExists()
        onNodeWithText("Efectivo exacto").assertIsNotEnabled()
        onNodeWithText("Otro billete").assertIsNotEnabled()
        onNodeWithText("Tarjeta").assertIsNotEnabled()
        onNodeWithText("Otra forma de pago").assertIsNotEnabled()
        runOnIdle {
            assertTrue(!AtajosDeTeclado.atender(Key.F4))
            assertTrue(!AtajosDeTeclado.atender(Key.F5))
            assertTrue(tarjetas.isEmpty() && efectivo.isEmpty())
        }

        onNodeWithText("Todo lo que falta").assertIsEnabled().performClick()
        onNodeWithText("Efectivo exacto").assertIsEnabled()
        onNodeWithText("Tarjeta").assertIsEnabled()
        onNode(isFocused()).performKeyInput { pressKey(Key.Four) }
        onNodeWithText("$0.04").assertExists()
        onNodeWithText("Tarjeta").performClick()
        runOnIdle { assertEquals(listOf(4), tarjetas) }
    }

    /** hz:d5513640:D6: sin las teclas en la pantalla, las de la PC seguían escribiendo el monto detrás de «Entrega el cambio». */
    @Test fun `con un cambio por entregar el teclado de la PC tampoco escribe hasta tocar Listo`() = runComposeUiTest {
        var cambios by mutableStateOf(listOf(PaymentFlowViewModel.CambioDeMesa("p1", 4_000, 4_000, 5_000)))
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    PaymentMethodSelectionScreen(
                        paymentContext = PaymentContext(subtotalCents = 100_000),
                        onMethodSelected = {}, onCancel = {},
                        pagoMixto = selector(cuenta, null, {}) { _, _ -> },
                        avisosDeMesa = { cambios.takeIf { it.isNotEmpty() }?.let { CambioConfirmadoDeMesa(it) { cambios = emptyList() } } },
                        cambioPorEntregar = cambios.isNotEmpty(),
                    )
                }
            }
        }
        onNode(isFocused()).performKeyInput { pressKey(Key.Four) }
        onNodeWithText("$0.04").assertDoesNotExist()
        runOnIdle { assertTrue(!AtajosDeTeclado.atender(Key.F4) && !AtajosDeTeclado.atender(Key.F5)) }
        onNodeWithText("Listo").performClick() // el clic se lleva el foco, como el mouse en la PC
        onNode(isFocused()).performKeyInput { pressKey(Key.Four) }
        onNodeWithText("$0.04").assertExists()
    }

    @Test fun `BORRAR C y el control sólo limpian el importe de Mesas`() = runComposeUiTest {
        val saldo = EstadoDeLaCuenta(12_000, 2_000, 10_000, 0, false,
            listOf(PagoDeLaCuenta("anterior", "Transferencia", 2_000, 0)))
        val cobros = mutableListOf<Int>()
        var recepcion by mutableStateOf<Int?>(null)
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    PaymentMethodSelectionScreen(
                        paymentContext = PaymentContext(subtotalCents = 10_000),
                        onMethodSelected = {}, onCancel = {},
                        onCashCustomSelected = { cobros += it },
                        pagoMixto = selector(saldo, recepcion, { cobros += it }, onExacto = { cobros += it }) { monto, _ ->
                            recepcion = monto
                        },
                    )
                }
            }
        }
        val borrar = onNodeWithContentDescription("Borrar monto")
        borrar.assertIsNotEnabled()
        val area = borrar.getUnclippedBoundsInRoot()
        assertTrue(area.bottom - area.top >= 44.dp && area.right - area.left >= 44.dp)
        onNode(isFocused()).performKeyInput {
            pressKey(Key.Five)
            repeat(3) { pressKey(Key.Zero) }
            withKeyDown(Key.CtrlLeft) { pressKey(Key.C) }
            withKeyDown(Key.MetaLeft) { pressKey(Key.C) }
        }
        borrar.assertIsEnabled()
        onNodeWithText("$50.00").assertExists()
        onNodeWithText("Otro billete").performClick()
        onNodeWithText("Escribir cuánto recibí").performClick()
        onNodeWithText("Monto recibido").performKeyInput { pressKey(Key.C) }
        runOnIdle { recepcion = null }
        onNodeWithText("$50.00").assertExists()
        onNode(isFocused()).performKeyInput { pressKey(Key.Backspace) }
        onNodeWithText("$5.00").assertExists()
        onNode(isFocused()).performKeyInput { pressKey(Key.C) }
        onNodeWithText("$0.00").assertExists()
        onNodeWithContentDescription("Pago registrado").assertExists()
        onNodeWithText("Por pagar").assertExists()
        borrar.assertIsNotEnabled()
        runOnIdle {
            assertTrue(!AtajosDeTeclado.atender(Key.F4))
            assertTrue(!AtajosDeTeclado.atender(Key.F5))
        }
        onNodeWithText("Todo lo que falta").assertIsEnabled().performClick()
        onNodeWithText("Efectivo exacto").assertIsEnabled()
        onNode(isFocused()).performKeyInput { pressKey(Key.Backspace) }
        onNodeWithText("$10.00").assertExists()
        borrar.assertIsEnabled().performClick()
        onNodeWithText("$0.00").assertExists()
        onNodeWithContentDescription("Pago registrado").assertExists()
        runOnIdle { assertTrue(cobros.isEmpty()) }
    }

    @Test fun `CERO al continuar tras un abono el editor vuelve a cero y conserva el saldo`() = runComposeUiTest {
        var saldo by mutableStateOf(cuenta)
        var contexto by mutableStateOf(PaymentContext(30_000, splitType = "CUSTOMAMOUNT"))
        val aplicados = mutableListOf<Int>()
        setContent {
            MaterialTheme {
                PaymentMethodSelectionScreen(
                    paymentContext = contexto, onMethodSelected = {}, onCancel = {},
                    pagoMixto = selector(saldo, null, {}, onExacto = { monto ->
                        aplicados += monto
                        saldo = cuenta.copy(pagadoCents = monto, faltaCents = cuenta.faltaCents - monto,
                            pagos = listOf(PagoDeLaCuenta("abono", "Efectivo", monto, 0)))
                        contexto = PaymentContext(saldo.faltaCents)
                    }) { _, _ -> },
                )
            }
        }
        onNodeWithText("$300.00").assertExists()
        onNodeWithText("Efectivo exacto").assertIsEnabled().performClick()
        onNodeWithText("$0.00").assertExists()
        onNodeWithText("Por pagar").assertExists()
        onNodeWithText("$700.00").assertExists()
        onNodeWithText("Efectivo exacto").assertIsNotEnabled()
        onNodeWithText("Todo lo que falta").assertIsEnabled().performClick()
        onNodeWithText("Efectivo exacto").assertIsEnabled()
        runOnIdle { assertEquals(listOf(30_000), aplicados) }
    }

    @Test fun `PREPARADOS un pago se puede editar y quitar antes de registrar el mismo saldo`() = runComposeUiTest {
        val saldo = EstadoDeLaCuenta(10_000, 0, 10_000, 0, false, emptyList())
        var preparacion by mutableStateOf(PreparacionDeMesa(propinaPendienteCents = 2_000))
        val envios = mutableListOf<Pair<PreparacionDeMesa, Long>>()
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    Box(Modifier.width(840.dp)) {
                        PaymentMethodSelectionScreen(
                            paymentContext = PaymentContext(subtotalCents = 10_000, tipCents = 2_000),
                            onMethodSelected = {}, onCancel = {},
                            pagoMixto = PagoMixtoVisible(
                                saldo, "mesa", "Mesa 4 · Cuenta", null, emptyMap(), {},
                                {}, { _, _ -> }, { _, _ -> }, {}, false, null,
                                preparacion = preparacion,
                                onPrepararEfectivo = { monto, recibido ->
                                    preparacion = preparacion.copy(pagos = listOf(PagoPreparadoDeMesa(1L, monto, FormaPreparadaDeMesa.Efectivo(recibido))))
                                },
                                onModificarPreparado = { numero, monto ->
                                    preparacion = preparacion.copy(pagos = preparacion.pagos.map {
                                        if (it.numero == numero) it.copy(montoCents = monto) else it
                                    })
                                },
                                onQuitarPreparado = { numero ->
                                    preparacion = preparacion.copy(pagos = preparacion.pagos.filterNot { it.numero == numero })
                                },
                                onRegistrarAbono = { foto, numero -> envios += foto to numero },
                            ),
                        )
                    }
                }
            }
        }
        onNodeWithText("Saldo de la mesa").assertDoesNotExist()
        onNode(isFocused()).performKeyInput {
            pressKey(Key.Two)
            repeat(3) { pressKey(Key.Zero) }
        }
        onNodeWithText("Exacto $20.00").performClick()
        // Sin «Por registrar» (v5): la fila lista sólo lleva el lápiz; «Por pagar» ya bajó y el saldo real queda arriba.
        onNode(hasText("Efectivo") and hasText("$20.00")).assertIsDisplayed()
        onNodeWithText("Por registrar").assertDoesNotExist()
        onNodeWithText("Saldo de la mesa").assertIsDisplayed()
        onNode(hasText("$120.00") and hasAnySibling(hasText("Saldo de la mesa"))).assertIsDisplayed()
        onNode(hasText("$100.00") and hasAnySibling(hasText("Por pagar"))).assertIsDisplayed()
        onNodeWithText("$0.00").assertExists()
        val registrar = onNodeWithText("Cobrar abono de $20.00").assertIsDisplayed().assertIsEnabled()
        runOnIdle { assertTrue(envios.isEmpty()) }
        onNode(hasText("Efectivo") and hasText("$20.00")).performClick()
        onNodeWithText("Modificar monto").assertIsDisplayed()
        onNode(isFocused() and hasAnyDescendant(hasText("Modificar monto"))).performKeyInput {
            pressKey(Key.Three)
            repeat(3) { pressKey(Key.Zero) }
        }
        onNodeWithText("Guardar monto").performClick()
        onNodeWithText("Cobrar abono de $30.00").assertIsEnabled().performClick()
        runOnIdle {
            val (foto, numero) = envios.single()
            assertEquals(1L, numero)
            assertEquals(3_000, foto.pagos.single().montoCents)
        }
        onNode(hasText("Efectivo") and hasText("$30.00")).performClick()
        onNodeWithText("Quitar de este cobro").performClick()
        onNode(hasText("Efectivo") and hasText("$30.00")).assertDoesNotExist()
        onNodeWithText("Saldo de la mesa").assertDoesNotExist()
        registrar.assertDoesNotExist()
        runOnIdle { assertEquals(1, envios.size) }
    }

    @Test fun `TOAST billete ofrece cambio antes de agregar efectivo y un solo abono se autoriza`() = runComposeUiTest {
        val saldo = EstadoDeLaCuenta(10_000, 0, 10_000, 0, false, emptyList())
        var preparacion by mutableStateOf(PreparacionDeMesa(propinaPendienteCents = 2_000))
        val enviados = mutableListOf<Long>()
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    Box(Modifier.width(840.dp)) {
                        PaymentMethodSelectionScreen(
                            paymentContext = PaymentContext(subtotalCents = 10_000, tipCents = 2_000),
                            onMethodSelected = {}, onCancel = {},
                            pagoMixto = PagoMixtoVisible(
                                saldo, "mesa", "Mesa A3 · Cuenta", null, emptyMap(), {},
                                {}, { _, _ -> }, { _, _ -> }, {}, false, null,
                                preparacion = preparacion,
                                onPrepararEfectivo = { monto, recibido ->
                                    preparacion = requireNotNull(preparacion.agregar(monto, FormaPreparadaDeMesa.Efectivo(recibido)))
                                },
                                onRegistrarAbono = { _, numero -> enviados += numero },
                            ),
                        )
                    }
                }
            }
        }
        onNodeWithContentDescription("Recibí $50").assertDoesNotExist()
        onNode(isFocused()).performKeyInput {
            pressKey(Key.Two)
            repeat(3) { pressKey(Key.Zero) }
        }
        val billete = onNodeWithContentDescription("Recibí $50").assertIsDisplayed()
        val zona = billete.getUnclippedBoundsInRoot()
        assertTrue(zona.bottom - zona.top >= 48.dp)
        onNodeWithContentDescription("Recibí $100").assertIsDisplayed()
        onNodeWithContentDescription("Recibí $200").assertIsDisplayed()
        billete.performClick()
        onNodeWithTag("CasillaRecibi").assertTextContains("Devuelve").assertTextContains("$30.00").assertTextContains("Recibí $50.00")
        // Los métodos siguen a la vista (v5): el billete ya no abre un panel aparte.
        onNodeWithText("Tarjeta").assertIsDisplayed()
        runOnIdle {
            assertTrue(preparacion.pagos.isEmpty())
            assertTrue(enviados.isEmpty())
            assertTrue(!AtajosDeTeclado.atender(Key.F12))
        }
        onNodeWithText("Devuelve $30.00").performClick()
        onNodeWithText("Recibido $50.00 · Cambio $30.00").assertIsDisplayed()
        onNodeWithText("Por pagar").assertIsDisplayed()
        runOnIdle {
            assertEquals(2_000, preparacion.pagos.single().montoCents)
            assertTrue(enviados.isEmpty())
            preparacion = requireNotNull(preparacion.agregar(1_000, FormaPreparadaDeMesa.Otro(ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER))))
        }
        onNodeWithText("Cobrar abono de $20.00 · Efectivo").assertIsEnabled().performClick()
        runOnIdle { assertEquals(listOf(1L), enviados) }
    }

    @Test fun `RECIBI el teclado escribe en la casilla y el efectivo sólo se agrega si alcanza`() = runComposeUiTest {
        val saldo = EstadoDeLaCuenta(10_000, 0, 10_000, 0, false, emptyList())
        var preparacion by mutableStateOf(PreparacionDeMesa())
        val recibidos = mutableListOf<Pair<Int, Int?>>()
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    Box(Modifier.width(840.dp)) {
                        PaymentMethodSelectionScreen(
                            paymentContext = PaymentContext(subtotalCents = 10_000),
                            onMethodSelected = {}, onCancel = {},
                            pagoMixto = PagoMixtoVisible(
                                saldo, "mesa", "Mesa A3 · Cuenta", null, emptyMap(), {},
                                {}, { _, _ -> }, { _, _ -> }, {}, false, null,
                                preparacion = preparacion,
                                onPrepararEfectivo = { monto, recibido ->
                                    recibidos += monto to recibido
                                    preparacion = requireNotNull(preparacion.agregar(monto, FormaPreparadaDeMesa.Efectivo(recibido)))
                                },
                            ),
                        )
                    }
                }
            }
        }
        onNode(isFocused()).performKeyInput { pressKey(Key.Two); repeat(3) { pressKey(Key.Zero) } }
        onNodeWithTag("CasillaRecibi").assertTextContains("Recibí en efectivo").performClick()
        // Codex v5 #2: «Recibí» abierta y vacía no es «exacto»: Efectivo espera lo que te dieron.
        onNode(hasText("Efectivo") and hasText("Escribe lo que te dieron")).assertIsNotEnabled()
        runOnIdle { assertTrue(!AtajosDeTeclado.atender(Key.F5) || recibidos.isEmpty()); assertTrue(recibidos.isEmpty()) }
        onNode(isFocused()).performKeyInput { pressKey(Key.One); repeat(3) { pressKey(Key.Zero) } }
        // $10 recibidos para un pago de $20: falta, el monto no cambia y Efectivo no se puede tocar.
        onNodeWithTag("CasillaRecibi").assertTextContains("Falta $10.00")
        onNodeWithText("$20.00").assertExists()
        onNodeWithText("Falta recibir $10.00").assertIsNotEnabled()
        onNode(isFocused()).performKeyInput { pressKey(Key.C) }
        onNodeWithTag("CasillaRecibi").assertTextContains("Recibí en efectivo").performClick()
        onNode(isFocused()).performKeyInput { pressKey(Key.Seven); repeat(3) { pressKey(Key.Zero) } }
        onNodeWithTag("CasillaRecibi").assertTextContains("Devuelve").assertTextContains("$50.00")
        runOnIdle { assertTrue(AtajosDeTeclado.atender(Key.F5)) }
        runOnIdle { assertEquals<List<Pair<Int, Int?>>>(listOf(2_000 to 7_000), recibidos.toList()) }
        onNodeWithText("Recibido $70.00 · Cambio $50.00").assertIsDisplayed()
        // Codex v5 #3: borrar el monto borra también lo recibido; al escribir otro monto no regresa el billete anterior.
        onNode(isFocused()).performKeyInput { pressKey(Key.Three); repeat(3) { pressKey(Key.Zero) } }
        onNodeWithContentDescription("Recibí $100").performClick()
        onNodeWithTag("CasillaRecibi").assertTextContains("Devuelve").assertTextContains("$70.00")
        onNode(isFocused()).performKeyInput { pressKey(Key.C) }
        onNode(isFocused()).performKeyInput { pressKey(Key.Three); repeat(3) { pressKey(Key.Zero) } }
        onNodeWithTag("CasillaRecibi").assertTextContains("Recibí en efectivo")
        // Codex v5 #1: lo capturado viaja aunque sea exacto.
        onNodeWithTag("CasillaRecibi").performClick()
        onNode(isFocused()).performKeyInput { pressKey(Key.Three); repeat(3) { pressKey(Key.Zero) } }
        runOnIdle { assertTrue(AtajosDeTeclado.atender(Key.F5)) }
        runOnIdle { assertEquals<Pair<Int, Int?>>(3_000 to 3_000, recibidos.last()) }
    }

    @Test fun `SOBRE si los pagos listos suman más de lo que se debe no se puede finalizar y se dice por qué`() = runComposeUiTest {
        // Otra caja cobró mientras ésta preparaba: la lectura nueva deja la fila de $150 por encima de los $120 que se deben.
        val saldo = EstadoDeLaCuenta(10_000, 0, 10_000, 0, false, emptyList())
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    Box(Modifier.width(840.dp)) {
                        PaymentMethodSelectionScreen(
                            paymentContext = PaymentContext(subtotalCents = 10_000, tipCents = 2_000),
                            onMethodSelected = {}, onCancel = {},
                            pagoMixto = PagoMixtoVisible(
                                saldo, "mesa", "Mesa A3 · Cuenta", null, emptyMap(), {},
                                {}, { _, _ -> }, { _, _ -> }, {}, false, null,
                                preparacion = PreparacionDeMesa(
                                    propinaPendienteCents = 2_000,
                                    pagos = listOf(PagoPreparadoDeMesa(1L, 15_000, FormaPreparadaDeMesa.Efectivo(null))),
                                ),
                            ),
                        )
                    }
                }
            }
        }
        onAllNodesWithText("Los pagos listos suman más de lo que debe la mesa. Corrige o quita uno.").onFirst().assertExists()
        onNodeWithText("Finalizar cobro").assertIsNotEnabled()
        runOnIdle { assertTrue(!AtajosDeTeclado.atender(Key.F12)) }
    }

    @Test fun `RECIBI borrar con retroceso hasta cero quita también lo recibido`() = runComposeUiTest {
        // Codex v5 r2 #3: con ⌫ hasta $0, el billete anterior no regresa al escribir otro monto.
        val saldo = EstadoDeLaCuenta(10_000, 0, 10_000, 0, false, emptyList())
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    Box(Modifier.width(840.dp)) {
                        PaymentMethodSelectionScreen(
                            paymentContext = PaymentContext(subtotalCents = 10_000),
                            onMethodSelected = {}, onCancel = {},
                            pagoMixto = PagoMixtoVisible(
                                saldo, "mesa", "Mesa A3 · Cuenta", null, emptyMap(), {},
                                {}, { _, _ -> }, { _, _ -> }, {}, false, null,
                                preparacion = PreparacionDeMesa(),
                            ),
                        )
                    }
                }
            }
        }
        onNode(isFocused()).performKeyInput { pressKey(Key.Two); repeat(3) { pressKey(Key.Zero) } }
        onNodeWithContentDescription("Recibí $100").performClick()
        onNodeWithTag("CasillaRecibi").assertTextContains("Devuelve").assertTextContains("$80.00")
        onNode(isFocused()).performKeyInput { repeat(4) { pressKey(Key.Backspace) } }
        onNode(isFocused()).performKeyInput { pressKey(Key.Three); repeat(3) { pressKey(Key.Zero) } }
        onNodeWithTag("CasillaRecibi").assertTextContains("Recibí en efectivo")
    }

    @Test fun `SIN RED sólo un efectivo que liquida deja finalizar y lo demás dice por qué no`() = runComposeUiTest {
        // Codex v5 r2 #8: una transferencia sin red no deja F12 activo, y el texto ya no invita a «Finalizar cobro».
        val saldo = EstadoDeLaCuenta(10_000, 0, 10_000, 0, false, emptyList())
        val transferencia = FormaPreparadaDeMesa.Otro(ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER))
        var forma by mutableStateOf<FormaPreparadaDeMesa>(transferencia)
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    Box(Modifier.width(840.dp)) {
                        PaymentMethodSelectionScreen(
                            paymentContext = PaymentContext(subtotalCents = 10_000),
                            onMethodSelected = {}, onCancel = {},
                            sinRed = true,
                            pagoMixto = PagoMixtoVisible(
                                saldo, "mesa", "Mesa A3 · Cuenta", null, emptyMap(), {},
                                {}, { _, _ -> }, { _, _ -> }, {}, false, null,
                                preparacion = PreparacionDeMesa(pagos = listOf(PagoPreparadoDeMesa(1L, 10_000, forma))),
                            ),
                        )
                    }
                }
            }
        }
        onAllNodesWithText("Conéctate para cobrar estos pagos. Quedan guardados en este aparato.").onFirst().assertExists()
        runOnIdle { assertTrue(!AtajosDeTeclado.atender(Key.F12)) }
        runOnIdle { forma = FormaPreparadaDeMesa.Efectivo(null) }
        onAllNodesWithText("Conéctate para cobrar estos pagos. Quedan guardados en este aparato.").assertCountEquals(0)
    }

    @Test fun `SIN RED una cuenta abierta sin internet no ofrece finalizar aunque vuelva la red`() = runComposeUiTest {
        // Codex v5 r3 #8: el registro sigue las reglas sin red de la apertura; el selector dice lo mismo y no invita a F12.
        val saldo = EstadoDeLaCuenta(10_000, 0, 10_000, 0, false, emptyList())
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    Box(Modifier.width(840.dp)) {
                        PaymentMethodSelectionScreen(
                            paymentContext = PaymentContext(subtotalCents = 10_000),
                            onMethodSelected = {}, onCancel = {},
                            sinRed = false,
                            pagoMixto = PagoMixtoVisible(
                                saldo, "mesa", "Mesa A3 · Cuenta", null, emptyMap(), {},
                                {}, { _, _ -> }, { _, _ -> }, {}, false, null,
                                preparacion = PreparacionDeMesa(pagos = listOf(
                                    PagoPreparadoDeMesa(1L, 4_000, FormaPreparadaDeMesa.Efectivo(null)),
                                    PagoPreparadoDeMesa(2L, 6_000, FormaPreparadaDeMesa.Efectivo(null)),
                                )),
                                abiertaSinRed = true,
                            ),
                        )
                    }
                }
            }
        }
        onAllNodesWithText("Esta cuenta se abrió sin internet. Vuelve a abrirla desde Mesas para cobrar estos pagos.").onFirst().assertExists()
        runOnIdle { assertTrue(!AtajosDeTeclado.atender(Key.F12)) }
    }

    @Test fun `TRES COLUMNAS con 1280 dp los métodos del negocio quedan a la vista y preparan su pago`() = runDesktopComposeUiTest(1400, 900) {
        val saldo = EstadoDeLaCuenta(10_000, 0, 10_000, 0, false, emptyList())
        val otros = mutableListOf<Pair<Int, ManualPaymentChoice>>()
        val ancho = mutableStateOf(1280.dp)
        val vales = TenderTypeOption("vales", 1, "Vales de despensa", false, "OTHER", true, "MORE", 0)
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    Box(Modifier.width(ancho.value)) {
                        PaymentMethodSelectionScreen(
                            paymentContext = PaymentContext(subtotalCents = 10_000),
                            onMethodSelected = {}, onCancel = {},
                            tenderTypes = listOf(TenderTypeOption("efectivo", 1, "Efectivo", true, "CASH", true, "PRIMARY", 0), vales),
                            pagoMixto = PagoMixtoVisible(
                                saldo, "mesa", "Mesa A3 · Cuenta", null, emptyMap(), {},
                                {}, { _, _ -> }, { _, _ -> }, {}, false, null,
                                preparacion = PreparacionDeMesa(),
                                onPrepararOtro = { monto, opcion -> otros += monto to opcion },
                            ),
                        )
                    }
                }
            }
        }
        onNodeWithTag("MetodosPagoMixto").assertIsDisplayed()
        onNodeWithText("¿CÓMO PAGA?").assertIsDisplayed()
        onNodeWithText("Vales de despensa").assertIsDisplayed().assertIsNotEnabled()
        onNode(isFocused()).performKeyInput { pressKey(Key.Five); repeat(3) { pressKey(Key.Zero) } }
        onNodeWithText("Vales de despensa").assertIsEnabled().performClick()
        runOnIdle { assertEquals<List<Pair<Int, ManualPaymentChoice>>>(listOf(5_000 to ManualPaymentChoice.Tender(vales)), otros.toList()) }
        runOnIdle { ancho.value = 840.dp }
        onNodeWithTag("MetodosPagoMixto").assertDoesNotExist()
        onNodeWithText("Otra forma de pago").assertIsDisplayed()
    }

    @Test fun `CERO una parte explícita igual al saldo permanece al volver al selector`() = runComposeUiTest {
        val aplicados = mutableListOf<Int>()
        setContent {
            MaterialTheme {
                PaymentMethodSelectionScreen(
                    paymentContext = PaymentContext(100_000, splitType = "CUSTOMAMOUNT"),
                    onMethodSelected = {}, onCancel = {},
                    pagoMixto = selector(cuenta, null, {}, onExacto = { aplicados += it }) { _, _ -> },
                )
            }
        }
        onNodeWithText("Todo lo que falta").assertDoesNotExist()
        onNodeWithText("Efectivo exacto").assertIsEnabled().performClick()
        runOnIdle { assertEquals(listOf(100_000), aplicados) }
    }

    @Test fun `P1 efectivo exacto entrega al motor el monto de la parte y mostrador conserva los importes directos`() = runComposeUiTest {
        val solicitudes = mutableListOf<Int>()
        val mixto = mutableStateOf(true)
        val saldo = cuenta.copy(pagadoCents = 40_000, faltaCents = 60_000)
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    PaymentMethodSelectionScreen(
                        paymentContext = PaymentContext(subtotalCents = 60_000),
                        onMethodSelected = {}, onCancel = {},
                        onCashPresetSelected = { solicitudes += it },
                        pagoMixto = if (mixto.value) selector(saldo, null, {}, onExacto = { solicitudes += it }) { _, _ -> } else null,
                    )
                }
            }
        }
        onNodeWithText("Todo lo que falta").performClick()
        onNodeWithText("Efectivo exacto").performClick()
        onNodeWithText("Monto recibido").assertDoesNotExist()
        runOnIdle { assertEquals(listOf(60_000), solicitudes) }
        listOf("4", "0", "0", "0", "0").forEach { onNodeWithText(it, useUnmergedTree = true).performClick() }
        runOnIdle { assertTrue(AtajosDeTeclado.atender(Key.F5)) }
        runOnIdle { assertEquals(listOf(60_000, 40_000), solicitudes) }
        runOnIdle { mixto.value = false }
        onNodeWithText("Monto de este pago").assertDoesNotExist()
        onNodeWithText("$600").performClick()
        runOnIdle { assertEquals(listOf(60_000, 40_000, 60_000), solicitudes) }
    }

    @Test fun `P1 solo la hoja interpreta lo recibido y el teclado de la cuenta exige un monto aplicable`() = runComposeUiTest {
        val aplicados = mutableListOf<Int>()
        val recibidos = mutableListOf<Int>()
        val tarjetas = mutableListOf<Int>()
        val nominal = 6_008
        val redondeado = 6_050
        val saldo = cuenta.copy(faltaCents = nominal)
        setContent {
            var montoRecibido by remember { mutableStateOf<Int?>(null) }
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    PaymentMethodSelectionScreen(
                        paymentContext = PaymentContext(subtotalCents = nominal),
                        onMethodSelected = {}, onCancel = {},
                        onCashCustomSelected = { recibidos += it },
                        efectivoCents = redondeado,
                        lineaDeRedondeo = "Redondeo +$0.42 · hacia arriba",
                        pagoMixto = selector(saldo, montoRecibido, { tarjetas += it }, onExacto = { aplicados += it }, recepcionMixtaEsUltima = true) { monto, tecleado ->
                            assertTrue(!tecleado)
                            aplicados += monto
                            montoRecibido = redondeado
                        },
                    )
                }
            }
        }

        listOf("7", "0", "0", "0").forEach { onNodeWithText(it, useUnmergedTree = true).performClick() }
        onNodeWithText("Efectivo exacto").assertIsNotEnabled()
        onNodeWithText("Otro billete").assertIsNotEnabled()
        onNodeWithText("Tarjeta").assertIsNotEnabled()
        onNodeWithText("Otra forma de pago").assertIsNotEnabled()
        onNodeWithText("Puedes aplicar hasta $60.08 a la cuenta.").assertExists()
        runOnIdle {
            AtajosDeTeclado.atender(Key.F4)
            AtajosDeTeclado.atender(Key.F5)
            assertTrue(tarjetas.isEmpty() && aplicados.isEmpty())
        }
        onNodeWithText("Todo lo que falta").performClick()
        onNodeWithText("Otro billete").performClick()
        runOnIdle { assertEquals(listOf(nominal), aplicados) }
        onNodeWithText("Escribir cuánto recibí").performClick()
        onNodeWithText("Monto recibido").performKeyInput {
            pressKey(Key.Seven)
            repeat(3) { pressKey(Key.Zero) }
        }
        onNodeWithText("Cambio a devolver").assertExists()
        onNodeWithText("$9.50").assertExists()
        val revisar = onNodeWithText("Revisar último pago")
        revisar.performSemanticsAction(SemanticsActions.RequestFocus)
        revisar.performKeyInput {
            pressKey(Key.Enter)
            pressKey(Key.NumPadEnter)
            pressKey(Key.Spacebar)
            pressKey(Key.F12)
        }
        runOnIdle { assertTrue(recibidos.isEmpty()) }
        revisar.performKeyInput { pressKey(Key.F5) }
        runOnIdle { assertEquals(listOf(7_000), recibidos) }
    }

    @Test fun `redondear hacia abajo el saldo completo no cambia lo que aplica un abono`() = runComposeUiTest {
        val aplicados = mutableListOf<Int>()
        val saldo = cuenta.copy(faltaCents = 6_008)
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    PaymentMethodSelectionScreen(
                        paymentContext = PaymentContext(subtotalCents = 6_008),
                        onMethodSelected = {}, onCancel = {},
                        efectivoCents = 6_000,
                        lineaDeRedondeo = "Redondeo −$0.08 · hacia abajo",
                        pagoMixto = selector(saldo, null, {}, onExacto = { aplicados += it }) { _, _ -> },
                    )
                }
            }
        }
        listOf("6", "0", "0", "0").forEach { onNodeWithText(it, useUnmergedTree = true).performClick() }
        onNodeWithText("Quedarán $0.08 por pagar").assertExists()
        onNodeWithText("Efectivo exacto").performClick()
        onNodeWithText("Todo lo que falta").performClick()
        onNodeWithText("Efectivo exacto").performClick()
        runOnIdle { assertEquals(listOf(6_000, 6_008), aplicados) }
    }

    @Test fun `P1 otro billete registra el abono con cambio y F12 nunca lo adelanta`() = runComposeUiTest {
        val solicitudes = mutableListOf<Pair<Int, Int>>()
        val cuentaConAbono = cuenta.copy(pagadoCents = 40_000, faltaCents = 60_000,
            pagos = listOf(PagoDeLaCuenta("anterior", "Transferencia", 40_000, 0)))
        setContent {
            var montoRecibido by remember { mutableStateOf<Int?>(null) }
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    PaymentMethodSelectionScreen(
                        paymentContext = PaymentContext(subtotalCents = 60_000),
                        onMethodSelected = {}, onCancel = {},
                        onCashCustomSelected = { solicitudes += checkNotNull(montoRecibido) to it },
                        pagoMixto = selector(cuentaConAbono, montoRecibido, {}) { monto, _ -> montoRecibido = monto },
                    )
                }
            }
        }
        onNodeWithText("PAGOS").assertExists()
        onNodeWithText("Transferencia").assertExists()
        listOf("4", "0", "0", "0", "0").forEach { onNodeWithText(it, useUnmergedTree = true).performClick() }
        onNodeWithText("Otro billete").performClick()
        onNodeWithText("¿Cuánto recibiste?").assertExists()
        runOnIdle {
            assertTrue(!AtajosDeTeclado.atender(Key.F12))
            assertTrue(solicitudes.isEmpty())
        }
        onNodeWithText("Recibí $500").performClick()
        runOnIdle { assertEquals(listOf(40_000 to 50_000), solicitudes) }
    }

    @Test fun `P1 el teclado de otro billete no cambia la parte ni deja finalizar detras de la hoja`() = runComposeUiTest {
        val solicitudes = mutableListOf<Int>()
        val cuentaConAbono = cuenta.copy(pagadoCents = 40_000, faltaCents = 60_000)
        setContent {
            var montoRecibido by remember { mutableStateOf<Int?>(null) }
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    PaymentMethodSelectionScreen(
                        paymentContext = PaymentContext(subtotalCents = 60_000),
                        onMethodSelected = {},
                        onCancel = {},
                        onCashCustomSelected = { solicitudes += it },
                        pagoMixto = PagoMixtoVisible(
                            cuentaConAbono, "mesa", "Mesa 4 · Cuenta", montoRecibido, emptyMap(), {},
                            { solicitudes += it }, { monto, _ -> montoRecibido = monto },
                            { _, monto -> solicitudes += monto }, { montoRecibido = null }, false, null,
                        ),
                    )
                }
            }
        }
        listOf("4", "0", "0", "0", "0").forEach { onNodeWithText(it, useUnmergedTree = true).performClick() }
        onNodeWithText("Otro billete", substring = true).performClick()
        onNodeWithText("¿Cuánto recibiste?").assertIsDisplayed()
        onNodeWithText("Escribir cuánto recibí").performClick()
        onNodeWithText("Monto recibido").assertIsDisplayed()
        runOnIdle {
            assertTrue(!AtajosDeTeclado.atender(Key.F12))
            assertTrue(!AtajosDeTeclado.atender(Key.F4))
            assertTrue(solicitudes.isEmpty())
        }
        onNodeWithText("Efectivo recibido").assertIsDisplayed()
        val montoRecibido = onNodeWithText("Monto recibido")
        montoRecibido.performKeyInput {
            pressKey(Key.Five)
            repeat(4) { pressKey(Key.Zero) }
        }
        onNodeWithText("$100.00").assertIsDisplayed()
        montoRecibido.performKeyInput { pressKey(Key.Escape) }
        onNodeWithText("Quedarán $200.00 por pagar").assertIsDisplayed()
    }

    @Test fun `P1 después de quitar propina el texto del efectivo usa la parte preparada`() = runComposeUiTest {
        val recibidos = mutableListOf<Int>()
        var saldoPorMostrar by mutableStateOf(12_000)
        var partePreparada by mutableStateOf<Int?>(null)
        val cuentaConPropina = cuenta.copy(totalCents = 10_000, faltaCents = 10_000)
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    PaymentMethodSelectionScreen(
                        paymentContext = PaymentContext(
                            subtotalCents = 10_000,
                            tipCents = saldoPorMostrar - 10_000,
                            totalCents = saldoPorMostrar,
                        ),
                        onMethodSelected = {},
                        onCancel = {},
                        onCashCustomSelected = { recibidos += it },
                        pagoMixto = selector(cuentaConPropina, partePreparada, {}) { aplicado, _ ->
                            partePreparada = aplicado
                            saldoPorMostrar = 10_000
                        },
                    )
                }
            }
        }
        listOf("1", "0", "0", "0").forEach { onNodeWithText(it, useUnmergedTree = true).performClick() }
        onNodeWithText("Otro billete").performClick()
        onNodeWithText("Abono a la mesa").assertIsDisplayed()
        onNodeWithText("Escribir cuánto recibí").performClick()
        onNodeWithText("Registrar $10.00 en efectivo").assertIsDisplayed()
        onNodeWithText("Revisar último pago").assertDoesNotExist()
        onNodeWithText("Monto recibido").performKeyInput {
            pressKey(Key.Two)
            repeat(3) { pressKey(Key.Zero) }
        }
        onNodeWithText("Registrar $10.00 en efectivo").performClick()
        runOnIdle { assertEquals(listOf(2_000), recibidos) }
    }

    // Los números y el Enter de una pistola no son efectivo (hz:f28a005c:D9): la captura es con los botones de la pantalla.
    @Test fun `en un CPad las teclas no capturan efectivo y los botones abren la revisión del total`() = runComposeUiTest {
        val recibidos = mutableListOf<Int>()
        val finalizados = mutableListOf<UltimoPagoDeMesa>()
        var recepcion by mutableStateOf<Int?>(10_000)
        var ultimo by mutableStateOf<UltimoPagoDeMesa?>(null)
        val saldo = cuenta.copy(totalCents = 10_000, faltaCents = 10_000)
        setContent {
            MaterialTheme {
                Box(Modifier.size(673.dp, 504.dp)) {
                    PaymentMethodSelectionScreen(
                        paymentContext = PaymentContext(subtotalCents = 10_000),
                        onMethodSelected = {}, onCancel = {},
                        onCashCustomSelected = {
                            recibidos += it
                            recepcion = null
                            ultimo = UltimoPagoDeMesa(10_000, "Efectivo", recibidoCents = it, cambioCents = it - 10_000)
                        },
                        pagoMixto = PagoMixtoVisible(
                            saldo, "mesa", "Mesa 4 · Cuenta", recepcion, emptyMap(), {},
                            {}, { _, _ -> }, { _, _ -> }, {}, false, null,
                            ultimoPago = ultimo,
                            onFinalizar = { finalizados += it },
                            recepcionMixtaEsUltima = true,
                        ),
                    )
                }
            }
        }
        onNodeWithText("Escribir cuánto recibí").performClick()
        onNodeWithText("Monto recibido").performKeyInput {
            pressKey(Key.Two)
            repeat(4) { pressKey(Key.Zero) }
            pressKey(Key.Enter)
        }
        runOnIdle { assertTrue(recibidos.isEmpty()) }
        onNodeWithText("Revisar último pago").assertIsNotEnabled()
        listOf("2", "0", "0", "0", "0").forEach {
            onAllNodesWithText(it, useUnmergedTree = true).onLast().performClick()
        }
        onNodeWithText("Revisar último pago").performScrollTo().performClick()
        onNodeWithText("Último pago por confirmar").assertIsDisplayed()
        onNodeWithText("Cambio a devolver").assertIsDisplayed()
        onNodeWithText("Finalizar cobro").assertIsEnabled()
        runOnIdle {
            assertEquals(listOf(20_000), recibidos)
            assertTrue(finalizados.isEmpty())
        }
    }

    @Test fun `P1 solo F12 o clic finalizan lo que se revisa y Escape vuelve a elegir`() = runComposeUiTest {
        val finalizados = mutableListOf<UltimoPagoDeMesa>()
        var loQueSeRevisa by mutableStateOf<UltimoPagoDeMesa?>(null)
        var avisoEncima by mutableStateOf(false)
        var eligiendoTerminal by mutableStateOf(false)
        var fueraDePagar by mutableStateOf(false)
        var eleccionesDeTarjeta = 0
        var eleccionesDeEfectivo = 0
        var cancelaciones = 0
        val pago = UltimoPagoDeMesa(100_000, "Tarjeta", nombreTerminal = "Caja")
        val terminalCaja = OnlineTerminal("caja", "Caja")
        val terminalBarra = OnlineTerminal("barra", "Barra")
        var terminales by mutableStateOf(listOf(terminalCaja, terminalBarra))
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    Box(Modifier.onKeyEvent { it.type == KeyEventType.KeyDown && AtajosDeTeclado.atender(it.key) }) {
                        if (fueraDePagar) {
                            TextButton(onClick = { fueraDePagar = false }) { Text("Pagar") }
                        } else if (eligiendoTerminal) {
                            TerminalSelectionScreen(
                                terminals = terminales,
                                onTerminalSelected = {
                                    assertEquals("caja", it)
                                    eleccionesDeTarjeta++
                                    eligiendoTerminal = false
                                    loQueSeRevisa = pago
                                },
                                onCancel = {
                                    eligiendoTerminal = false
                                    fueraDePagar = true
                                },
                                avisoDeOtroCobro = null,
                                onRevisarAviso = {},
                                onEntendidoAviso = {},
                            )
                        } else PaymentMethodSelectionScreen(
                            paymentContext = PaymentContext(subtotalCents = 100_000),
                            onMethodSelected = {},
                            onCancel = { cancelaciones++ },
                            terminalsUnavailable = terminales.isEmpty(),
                            pagoMixto = PagoMixtoVisible(
                                cuenta, "mesa", "Mesa 4 · Cuenta", null, emptyMap(), {},
                                { eligiendoTerminal = true },
                                { _, _ -> }, { _, _ -> }, {}, false, null,
                                ultimoPago = loQueSeRevisa,
                                onFinalizar = { finalizados += it; loQueSeRevisa = null },
                                onCambiarUltimo = { loQueSeRevisa = null },
                                onEfectivoExacto = { eleccionesDeEfectivo++ },
                                terminalDelUltimoPagoDisponible = terminales.any { it.terminalId == terminalCaja.terminalId },
                            ),
                        )
                        if (avisoEncima) BarreraDeAtajos()
                    }
                }
            }
        }
        onNodeWithText("Finalizar cobro").assertIsNotEnabled()
        onNodeWithText("Todo lo que falta").performClick()
        onNodeWithText("Tarjeta").performClick()
        val caja = onNodeWithText("Caja")
        caja.performSemanticsAction(SemanticsActions.RequestFocus)
        caja.performKeyInput {
            pressKey(Key.Enter)
            pressKey(Key.NumPadEnter)
            pressKey(Key.Spacebar)
            pressKey(Key.F12)
        }
        runOnIdle { assertEquals(0, eleccionesDeTarjeta) }
        caja.performKeyInput { pressKey(Key.Escape) }
        // La escena prueba el callback del selector y simula la salida de Pagar.
        onNodeWithText("Finalizar cobro").assertDoesNotExist()
        onNodeWithText("Pagar").performClick()
        onNodeWithText("Finalizar cobro").assertIsNotEnabled()
        onNodeWithText("Todo lo que falta").performClick()
        runOnIdle { assertTrue(AtajosDeTeclado.atender(Key.F4)) }
        caja.assertExists()
        runOnIdle { assertTrue(AtajosDeTeclado.atender(Key.F4)) }
        onNodeWithText("Último pago por confirmar").assertExists()
        onNodeWithText("Caja").assertExists()
        runOnIdle { terminales = listOf(terminalBarra) }
        onNodeWithText("La terminal Caja se desconectó. Puedes cambiar el último pago.").assertExists()
        onNodeWithText("Finalizar cobro").assertIsNotEnabled()
        onNodeWithText("Cambiar último pago").assertIsEnabled()
        runOnIdle {
            assertTrue(!AtajosDeTeclado.atender(Key.F12))
            assertTrue(finalizados.isEmpty())
            terminales = listOf(terminalCaja, terminalBarra)
        }
        val finalizar = onNodeWithText("Finalizar cobro").assertIsEnabled()
        finalizar.performSemanticsAction(SemanticsActions.RequestFocus)
        finalizar.performKeyInput {
            pressKey(Key.Enter)
            pressKey(Key.NumPadEnter)
            pressKey(Key.Spacebar)
            pressKey(Key.F5)
            pressKey(Key.F4)
        }
        runOnIdle {
            assertTrue(finalizados.isEmpty())
            assertEquals(1, eleccionesDeTarjeta)
            assertEquals(0, eleccionesDeEfectivo)
            avisoEncima = true
        }
        finalizar.performKeyInput { pressKey(Key.F12) }
        runOnIdle {
            assertTrue(finalizados.isEmpty())
            avisoEncima = false
        }
        onNode(isFocused()).performKeyInput { pressKey(Key.Escape) }
        onNodeWithText("Último pago por confirmar").assertDoesNotExist()
        onNodeWithText("Todo lo que falta").performClick()
        onNodeWithText("Tarjeta").performClick()
        caja.performClick()
        onNode(isFocused()).performKeyInput { pressKey(Key.F12) }
        runOnIdle {
            assertEquals(listOf(pago), finalizados)
            assertEquals(0, cancelaciones)
        }
        onNodeWithText("Todo lo que falta").performClick()
        onNodeWithText("Tarjeta").performClick()
        caja.performClick()
        onNodeWithText("Finalizar cobro").performClick()
        runOnIdle { assertEquals(listOf(pago, pago), finalizados) }
    }

    @Test fun `P1 Otro metodo enseña todo el catalogo y conserva las puertas de tarjeta externa y de regalo`() = runComposeUiTest {
        val catalogo = (1..9).map { numero ->
            TenderTypeOption("tipo-$numero", 1, "Convenio $numero", false, "OTHER", true, if (numero == 1) "PRIMARY" else "MORE", numero)
        }
        val elecciones = mutableListOf<Pair<ManualPaymentChoice, Int>>()
        val finalizados = mutableListOf<UltimoPagoDeMesa>()
        val pagoExterno = UltimoPagoDeMesa(100_000, ManualPaymentMethod.CARD_EXTERNAL.label)
        var ultimoPago by mutableStateOf<UltimoPagoDeMesa?>(null)
        var regalo = 0
        setContent {
            CompositionLocalProvider(
                LocalEsEscritorio provides true,
                LocalConfiguration provides configuracionDeAndroid(1280.dp, 800.dp, 1f),
            ) {
                MaterialTheme {
                    PaymentMethodSelectionScreen(
                        paymentContext = PaymentContext(subtotalCents = 100_000),
                        onMethodSelected = {},
                        onCancel = {},
                        tenderTypes = catalogo,
                        conductaDeSaldo = ConductaDeTarjeta(FilaDeLaCaja.T8, visible = true, habilitada = true, motivo = null),
                        onSaldoSelected = { regalo++ },
                        pagoMixto = PagoMixtoVisible(
                            cuenta, "mesa", "Mesa 4 · Cuenta", null, emptyMap(), {},
                            {}, { _, _ -> },
                            { medio, monto ->
                                elecciones += medio to monto
                                ultimoPago = pagoExterno
                            },
                            {}, false, null,
                            ultimoPago = ultimoPago,
                            onFinalizar = {
                                finalizados += it
                                ultimoPago = null
                            },
                        ),
                    )
                }
            }
        }
        onNodeWithText("Todo lo que falta").performClick()
        onNodeWithText("Otra forma de pago").performClick()
        catalogo.forEach { onNodeWithText(it.name).assertExists() }
        ManualPaymentMethod.entries.forEach { onNodeWithText(it.label).assertExists() }
        onNodeWithText(ManualPaymentMethod.CARD_EXTERNAL.label).performScrollTo().performClick()
        val registrarExterna = "Fue otra terminal · Revisar último pago"
        onNodeWithText(registrarExterna).assertIsDisplayed().assertIsEnabled()
        runOnIdle { assertTrue(elecciones.isEmpty()) }
        onNodeWithText(registrarExterna).performClick()
        onNodeWithText(registrarExterna).assertDoesNotExist()
        onNodeWithText("Último pago por confirmar").assertIsDisplayed()
        runOnIdle {
            val (medio, monto) = elecciones.single()
            assertEquals<ManualPaymentChoice>(ManualPaymentChoice.Fixed(ManualPaymentMethod.CARD_EXTERNAL), medio)
            assertEquals(100_000, monto)
            assertTrue(finalizados.isEmpty())
        }
        onNodeWithText("Finalizar cobro").assertIsEnabled().performClick()
        runOnIdle { assertEquals(listOf(pagoExterno), finalizados) }

        onNodeWithText("Otra forma de pago").performClick()
        onNodeWithText("Tarjeta de regalo").performScrollTo().performClick()
        runOnIdle { assertEquals(1, regalo) }
        onNodeWithText("4", useUnmergedTree = true).performClick()
        onNodeWithText("Otra forma de pago").performClick()
        onNodeWithText("Tarjeta de regalo").performScrollTo().assertIsNotEnabled()
        onNodeWithText("Disponible al cobrar el saldo completo.").assertExists()
    }

    @Test fun `P1 al volver de terminal la parte nunca sustituye Por pagar ni anuncia el último pago`() = runComposeUiTest {
        val otraTerminal = ManualPaymentChoice.Fixed(ManualPaymentMethod.CARD_EXTERNAL)
        val elecciones = mutableListOf<Pair<ManualPaymentChoice, Int>>()
        val saldo = EstadoDeLaCuenta(10_000, 0, 10_000, 0, false, emptyList())
        setContent {
            CompositionLocalProvider(
                LocalEsEscritorio provides true,
                LocalConfiguration provides configuracionDeAndroid(673.dp, 504.dp, 1f),
            ) {
                MaterialTheme {
                    Box(Modifier.size(673.dp, 504.dp)) {
                        PaymentMethodSelectionScreen(
                            paymentContext = PaymentContext(subtotalCents = 3_000),
                            onMethodSelected = {}, onCancel = {},
                            pagoMixto = PagoMixtoVisible(
                                saldo, "mesa", "Mesa 4 · Cuenta", null, emptyMap(), {},
                                {}, { _, _ -> }, { metodo, monto -> elecciones += metodo to monto }, {}, false, null,
                            ),
                        )
                    }
                }
            }
        }
        onNodeWithText("Por pagar").assertIsDisplayed()
        onNodeWithText("$100.00").assertIsDisplayed()
        onNodeWithText("$30.00").assertIsDisplayed()
        onNodeWithText("Quedarán $70.00 por pagar").assertIsDisplayed()
        onNodeWithText("Otra forma de pago").performClick()
        onNodeWithText(otraTerminal.method.label).performClick()
        onNodeWithText("Fue otra terminal · Revisar último pago").assertDoesNotExist()
        onNodeWithText("Fue otra terminal: registrar $30.00").assertIsEnabled().performClick()
        runOnIdle { assertEquals(otraTerminal to 3_000, elecciones.single()) }

        onNodeWithText("Todo lo que falta").performClick()
        onAllNodesWithText("$100.00").assertCountEquals(2)
        onNodeWithText("Otra forma de pago").performClick()
        onNodeWithText(otraTerminal.method.label).performClick()
        onNodeWithText("Fue otra terminal · Revisar último pago").assertIsDisplayed()
    }

    @Test fun `R4 mientras se registra el ultimo pago tambien sale el aviso del cambio`() = runComposeUiTest {
        // Codex v5 r4 #1: en «Cobrando…» y «Falta confirmar el saldo» la revisión no dice el cambio; lo dice el aviso único.
        val saldo = EstadoDeLaCuenta(30_000, 20_000, 10_000, 0, false,
            listOf(PagoDeLaCuenta("abono", "Transferencia", 20_000, 0)))
        val pago = UltimoPagoDeMesa(10_000, "Efectivo", recibidoCents = 15_000, cambioCents = 5_000)
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    Box(Modifier.width(840.dp)) {
                        PaymentMethodSelectionScreen(
                            paymentContext = PaymentContext(subtotalCents = 10_000),
                            onMethodSelected = {}, onCancel = {},
                            metodosHabilitados = false,
                            saldoPorConfirmar = true,
                            avisosDeMesa = { Text("Entrega el cambio · aviso único") },
                            pagoMixto = PagoMixtoVisible(
                                saldo, "mesa", "Mesa 4 · Cuenta", null, emptyMap(), {},
                                {}, { _, _ -> }, { _, _ -> }, {}, false, null,
                                ultimoPago = pago,
                                registrando = true,
                            ),
                        )
                    }
                }
            }
        }
        onNodeWithText("Entrega el cambio · aviso único").assertExists()
        onNodeWithText("Cambio a devolver").assertDoesNotExist()
    }

    @Test fun `P1 durante el registro final siguen a la vista la cuenta el saldo y el importe recibido`() = runComposeUiTest {
        val saldo = EstadoDeLaCuenta(30_000, 20_000, 10_000, 0, false,
            listOf(PagoDeLaCuenta("abono", "Transferencia", 20_000, 0)))
        val pago = UltimoPagoDeMesa(10_000, "Efectivo", recibidoCents = 15_000, cambioCents = 5_000)
        var registrando by mutableStateOf(false)
        var llamadas = 0
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    Box(Modifier.width(840.dp)) {
                        PaymentMethodSelectionScreen(
                            paymentContext = PaymentContext(subtotalCents = 10_000),
                            onMethodSelected = {}, onCancel = {},
                            pagoMixto = PagoMixtoVisible(
                                saldo, "mesa", "Mesa 4 · Cuenta", null, emptyMap(), {},
                                {}, { _, _ -> }, { _, _ -> }, {}, false, null,
                                ultimoPago = pago,
                                onFinalizar = {
                                    llamadas++
                                    registrando = true
                                },
                                registrando = registrando,
                            ),
                        )
                    }
                }
            }
        }
        // Antes de cobrar, la revisión enseña el cambio como vista previa.
        onNodeWithText("Cambio a devolver").assertIsDisplayed()
        onNodeWithText("Finalizar cobro").assertIsEnabled().performClick()
        onNodeWithText("Cobrando…").assertIsDisplayed()
        onNodeWithText("Mesa 4 · Cuenta").assertIsDisplayed()
        onAllNodesWithContentDescription("Pago registrado").onFirst().assertIsDisplayed()
        onNodeWithText("Por pagar").assertIsDisplayed()
        onNodeWithText("Efectivo recibido").assertIsDisplayed()
        // Codex v5 r3: mientras cobra, ya no; el cambio lo dice el aviso único cuando se abre el cajón.
        onNodeWithText("Cambio a devolver").assertDoesNotExist()
        onNodeWithText("Cambiar último pago").assertDoesNotExist()
        onNodeWithContentDescription("Regresar").assertDoesNotExist()
        onNodeWithText("Finalizar cobro").assertIsNotEnabled()
        runOnIdle {
            assertTrue(!AtajosDeTeclado.atender(Key.F12))
            assertTrue(!AtajosDeTeclado.atender(Key.Escape))
            assertEquals(1, llamadas)
        }
    }

    @Test fun `R4 si cae la red con un abono en Otro billete no se puede confirmar y se explica qué pasó`() = runComposeUiTest {
        val saldo = EstadoDeLaCuenta(10_000, 0, 10_000, 0, false, emptyList())
        var sinRed by mutableStateOf(false)
        var recepcion by mutableStateOf<Int?>(null)
        val registrados = mutableListOf<Int>()
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    PaymentMethodSelectionScreen(
                        paymentContext = PaymentContext(subtotalCents = 5_000),
                        onMethodSelected = {},
                        onCancel = {},
                        onCashCustomSelected = { registrados += it },
                        sinRed = sinRed,
                        pagoMixto = selector(saldo, recepcion, {}) { monto, _ -> recepcion = monto },
                    )
                }
            }
        }
        onNodeWithText("Otro billete").performClick()
        onNodeWithText("¿Cuánto recibiste?").assertIsDisplayed()
        onNodeWithText("Escribir cuánto recibí").performClick()
        onNode(isFocused()).performKeyInput {
            pressKey(Key.One); pressKey(Key.Zero); pressKey(Key.Zero); pressKey(Key.Zero); pressKey(Key.Zero)
        }
        val registrar = onNodeWithText("Registrar $50.00 en efectivo")
        registrar.assertIsEnabled()
        runOnIdle { sinRed = true }
        onNodeWithText("Se perdió la conexión. El abono no se registró.").assertIsDisplayed()
        registrar.assertDoesNotExist()
        onNode(isFocused()).performKeyInput { pressKey(Key.F5) }
        runOnIdle {
            assertTrue(!AtajosDeTeclado.atender(Key.F5))
            assertTrue(registrados.isEmpty())
            recepcion = null
            sinRed = false
        }
        onNodeWithText("Otro billete").performClick()
        onNodeWithText("Recibí $100").assertIsEnabled()
        runOnIdle { sinRed = true }
        onNodeWithText("Se perdió la conexión. El abono no se registró.").assertIsDisplayed()
        onNodeWithText("Recibí $100").assertDoesNotExist()
        runOnIdle { assertTrue(registrados.isEmpty()) }
    }

    @Test fun `sin red una forma manual por todo el saldo prepara la revisión y sólo F12 la finaliza`() = runComposeUiTest {
        val saldo = EstadoDeLaCuenta(10_000, 0, 10_000, 0, false, emptyList())
        val transferencia = ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER)
        var propuesta by mutableStateOf<UltimoPagoDeMesa?>(null)
        val elecciones = mutableListOf<Pair<ManualPaymentChoice, Int>>()
        val finalizados = mutableListOf<UltimoPagoDeMesa>()
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    PaymentMethodSelectionScreen(
                        paymentContext = PaymentContext(subtotalCents = 10_000),
                        onMethodSelected = {},
                        onCancel = {},
                        sinRed = true,
                        pagoMixto = PagoMixtoVisible(
                            saldo, "mesa", "Mesa 4 · Cuenta", null, emptyMap(), {},
                            {}, { _, _ -> },
                            { metodo, monto ->
                                elecciones += metodo to monto
                                propuesta = UltimoPagoDeMesa(monto, transferencia.method.label)
                            },
                            {}, false, null,
                            ultimoPago = propuesta,
                            onFinalizar = { finalizados += it },
                        ),
                    )
                }
            }
        }
        onNodeWithText("Otra forma de pago").assertIsEnabled().performClick()
        onNodeWithText(transferencia.method.label).performScrollTo().performClick()
        onNodeWithText("Último pago por confirmar").assertIsDisplayed()
        onNodeWithText("Al finalizar, el POS puede guardar el pago sin conexión y te mostrará el estado de la cuenta.").assertExists()
        onNodeWithText("Finalizar cobro").assertIsEnabled()
        runOnIdle {
            assertEquals(transferencia to 10_000, elecciones.single())
            assertTrue(finalizados.isEmpty())
            assertTrue(AtajosDeTeclado.atender(Key.F12))
            assertEquals(listOf(checkNotNull(propuesta)), finalizados)
        }
    }

    @Test fun `P1 al identificar una tarjeta de regalo de Mesas la confirmación en Windows sólo admite clic`() = runComposeUiTest {
        val tarjeta = TarjetaIdentificada(
            PruebaDeTarjeta.Codigo("fixture"),
            TarjetaConsultada("tarjeta", "1234", 200.0, "ACTIVE", usable = true),
        )
        val cobros = mutableListOf<Int>()
        var enWindows by mutableStateOf(true)
        var hoja by mutableStateOf(HojaDeSaldo(desdeMesa = true).alIdentificar(tarjeta))
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides enWindows) {
                MaterialTheme {
                    MontoConSaldoSheet(
                        tarjeta = checkNotNull(hoja.tarjeta),
                        oferta = MontoOfrecido(10_000, 0, null),
                        ocupado = false,
                        resultado = null,
                        puedeReintentar = false,
                        onPagar = { cobros += it },
                        onReintentar = {},
                        onCerrar = {},
                        conectado = true,
                        servidor = true,
                        soloClicEnWindows = hoja.desdeMesa,
                    )
                }
            }
        }
        val pagar = onNodeWithText(TextosDeTarjetas.PAGAR_CON_SALDO)
        pagar.performSemanticsAction(SemanticsActions.RequestFocus)
        pagar.performKeyInput {
            pressKey(Key.Enter)
            pressKey(Key.NumPadEnter)
            pressKey(Key.Spacebar)
        }
        runOnIdle { assertTrue(cobros.isEmpty()) }
        pagar.performClick()
        runOnIdle {
            assertEquals(listOf(10_000), cobros)
            enWindows = false
        }
        pagar.performSemanticsAction(SemanticsActions.RequestFocus)
        pagar.performKeyInput { pressKey(Key.Enter) }
        runOnIdle {
            assertEquals(listOf(10_000, 10_000), cobros)
            enWindows = true
            hoja = HojaDeSaldo().alIdentificar(tarjeta)
        }
        pagar.performSemanticsAction(SemanticsActions.RequestFocus)
        pagar.performKeyInput { pressKey(Key.Enter) }
        runOnIdle { assertEquals(listOf(10_000, 10_000, 10_000), cobros) }
    }
}
