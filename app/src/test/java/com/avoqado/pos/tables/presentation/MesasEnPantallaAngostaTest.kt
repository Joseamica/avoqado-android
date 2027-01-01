package com.avoqado.pos.tables.presentation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.components.PANEL_DE_DOS_MITADES
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.payment.data.model.PaymentContext
import com.avoqado.pos.payment.domain.EstadoDeLaCuenta
import com.avoqado.pos.payment.domain.PreparacionDeMesa
import com.avoqado.pos.payment.presentation.CambioConfirmadoDeMesa
import com.avoqado.pos.payment.presentation.PAUSA_SIN_TECLEAR_MS
import com.avoqado.pos.payment.presentation.PagoMixtoVisible
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.payment.presentation.PaymentMethodSelectionScreen
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant

/** hz:9a3fa1e1:D4: Mesas en un aparato de 360 dp de ancho (N86 o celular). «Mesas» salía una letra por renglón. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // medidas de texto reales: con el modo viejo nada se parte
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class MesasEnPantallaAngostaTest {

    @get:Rule
    val compose = createComposeRule()

    private fun medidaDe(texto: String): TextLayoutResult {
        val medidas = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(texto, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(medidas) }
        return medidas.single()
    }

    private fun renglonesDe(texto: String): Int = medidaDe(texto).lineCount

    /** Compara el ancho pintado con el que pide el texto. `hasVisualOverflow` no sirve: Compose rehace esta medida con todo el espacio libre. */
    private fun enUnRenglonCompleto(texto: String) = medidaDe(texto).let {
        assertEquals(texto, 1, it.lineCount)
        assertTrue("«$texto» sale cortado", it.size.width >= it.multiParagraph.maxIntrinsicWidth.toInt())
    }

    private fun encabezado(seleccionando: Boolean, letra: Float = 1f) = compose.setContent {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, letra)) {
            AvoqadoTheme {
                Box(Modifier.padding(horizontal = AvoqadoTheme.spacing.lg)) {
                    TablesHeader(selectionMode = seleccionando, selectedCount = 0, occupiedCount = 102, totalCount = 130, isLoading = false,
                        onAcciones = {}, onListo = {}, onRefresh = {}, onAbrirCuenta = {})
                }
            }
        }
    }

    private var cambiando by mutableStateOf(false)
    private var cobros = 0

    private var motivoDelGris: String? = null

    private fun pieDeLaCuenta(total: Double, letra: Float = 1f, ancho: Dp = Dp.Unspecified, estado: String = "CONFIRMED") = compose.setContent {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, letra)) {
            AvoqadoTheme {
                Box(Modifier.width(ancho)) { TableCheckPanel(
                    check = OrderDetail(id = "o1", status = estado, items = listOf(OrderDetailItem(id = "i1", productId = "a", productName = "Arrachera", unitPrice = total, total = total))),
                    isLoadingCheck = false, pendingLines = emptyList(), selectedCourse = null, availableCourses = emptyList(), hideSent = false,
                    isSending = false, onToggleHideSent = {}, onSelectCourse = {}, onAddCourse = {}, onRemovePending = {}, onSentItemTap = {},
                    pendingCount = 0, pendingTotalCents = 0, saldo = TableOrderViewModel.SaldoDeMesa.soloSaldo((total * 100).toInt()),
                    saldoDeMesaConocido = true, cuentaCompletaAqui = true, cargandoCuenta = false, onEnviar = {}, onPagar = { cobros++ }, onGuardar = {},
                    cambiandoDeCuenta = cambiando, onBlocked = { motivoDelGris = it },
                ) }
            }
        }
    }

    @Test
    fun `el titulo, el conteo y los botones caben cada uno en un renglon`() {
        encabezado(seleccionando = false)
        listOf("Mesas", "102/130 ocupadas", TEXTO_ABRIR_CUENTA, "Acciones").forEach(::enUnRenglonCompleto)
    }

    /** Auditoría r1 #6: con la letra grande del aparato, «Mesas» volvía a salir «Mesa/s»; en un renglón pero cortado, tampoco vale. */
    @Test
    fun `con la letra grande del aparato el titulo y los botones se leen completos`() {
        encabezado(seleccionando = false, letra = 1.3f)
        listOf("Mesas", TEXTO_ABRIR_CUENTA, "Acciones").forEach(::enUnRenglonCompleto)
    }

    /** Un teléfono con Android 14 llega más lejos: ahí ya no caben juntos y los botones bajan a su fila. */
    @Test
    fun `con una letra todavia mas grande los botones bajan y todo se lee completo`() {
        encabezado(seleccionando = false, letra = 1.6f)
        listOf("Mesas", "102/130 ocupadas", TEXTO_ABRIR_CUENTA, "Acciones").forEach(::enUnRenglonCompleto)
        compose.onNodeWithContentDescription("Actualizar").assertIsDisplayed()
    }

    /** 🔴 DINERO (hz:f240839f:D18, Codex r8): el dedo bajó en una cuenta, la caja pasó sola a la otra y al levantarlo se cobraba ésa. */
    @Test
    fun `un toque en Pagar que atraviesa el cambio de cuenta no cobra`() {
        pieDeLaCuenta(total = 65.0)
        val pagar = compose.onNodeWithText("Pagar $65.00")
        // Empieza antes del cambio, o ya durante el cambio.
        for (empiezaDurante in listOf(false, true)) {
            cambiando = empiezaDurante
            compose.waitForIdle()
            pagar.performTouchInput { down(center) }
            cambiando = true
            compose.waitForIdle()
            cambiando = false
            compose.waitForIdle()
            pagar.performTouchInput { up() }
            compose.waitForIdle()
            assertEquals("empieza durante: $empiezaDurante", 0, cobros)
        }
        pagar.performClick()
        assertEquals("el siguiente toque sí", 1, cobros)
    }

    /** hz:815d3a29:D2 (visto en la D3): una cuenta cancelada seguía con «Pagar $49.00» prendido. */
    @Test
    fun `una cuenta cancelada no ofrece Pagar y el toque dice por que`() {
        pieDeLaCuenta(total = 49.0, estado = "CANCELLED")
        compose.onNodeWithText("Pagar $49.00").assertDoesNotExist()
        compose.onNodeWithText("Cancelada").assertIsDisplayed()
        compose.onNodeWithText("Cancelada").performTouchInput { down(center); up() }
        compose.waitForIdle()
        assertEquals(0, cobros)
        assertEquals("Esta cuenta está cancelada, abre una nueva.", motivoDelGris)
    }

    /** N86, 23-dic: «Quitar productos nue…», «Volver a imprimir co…» e «Importe personaliza…». */
    @Test
    fun `los botones de Acciones se leen completos y miden lo mismo con uno o dos renglones`() {
        val textos = listOf("Mover", "Quitar productos nuevos", "Volver a imprimir comanda", "Importe personalizado")
        compose.setContent {
            AvoqadoTheme {
                Column(Modifier.width(164.dp)) { textos.forEach { ActionPill(it, enabled = true, onClick = {}, modifier = Modifier.fillMaxWidth()) } }
            }
        }
        textos.forEach { assertTrue("«$it» sale cortado", !medidaDe(it).multiParagraph.didExceedMaxLines) }
        val altos = textos.map { t -> compose.onNodeWithText(t).getUnclippedBoundsInRoot().let { (it.bottom - it.top).value } }
        altos.forEach { assertEquals(altos.first(), it, 0.5f) }
    }

    /** N86 con la letra grande, 23-dic: decía «Accione». */
    @Test
    fun `con la letra grande las pestanas de la cuenta se leen completas`() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                AvoqadoTheme { PanelTabsRow(PanelTab.CUENTA) {} }
            }
        }
        PanelTab.entries.forEach { enUnRenglonCompleto(it.label) }
    }

    /** N86, 23-dic: al cobrar, «Mesa M10 · Cuenta» salía en tres renglones y sin su flecha; con la letra grande, una letra por renglón. */
    private fun alCobrar(
        letra: Float = 1f,
        totalCents: Int = 94_000,
        aviso: Dp = 42.dp, // el aviso de arriba, en dos renglones: lo más apretado que se vio
        conTerminal: Boolean = false,
        terminalConectada: () -> Boolean = { conTerminal },
        cambio: () -> List<PaymentFlowViewModel.CambioDeMesa> = { emptyList() },
        onListo: () -> Unit = {},
    ) = compose.setContent {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, letra)) {
            AvoqadoTheme {
                Box(Modifier.padding(top = aviso)) {
                    PaymentMethodSelectionScreen(
                        paymentContext = PaymentContext(subtotalCents = totalCents),
                        onMethodSelected = {},
                        onCancel = {},
                        onSplitImporte = {},
                        terminalsUnavailable = !terminalConectada(),
                        avisosDeMesa = { cambio().takeIf { it.isNotEmpty() }?.let { CambioConfirmadoDeMesa(it, onEntendido = onListo) } },
                        cambioPorEntregar = cambio().isNotEmpty(),
                        pagoMixto = PagoMixtoVisible(
                            EstadoDeLaCuenta(totalCents, 0, totalCents, 0, false, emptyList()), "mesa", "Mesa M10 · Cuenta", null, emptyMap(), {},
                            {}, { _, _ -> }, { _, _ -> }, {}, false, null,
                            preparacion = PreparacionDeMesa(),
                        ),
                    )
                }
            }
        }
    }

    @Test
    fun `al cobrar, la mesa se lee en un renglon con su flecha`() {
        alCobrar(letra = 1f)
        enUnRenglonCompleto("Mesa M10 · Cuenta")
        compose.onNodeWithContentDescription("Ver cuenta", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("Volver a Mesas").assertIsDisplayed()
    }

    @Test
    fun `al cobrar con la letra grande, la mesa ocupa dos renglones a lo mas`() {
        alCobrar(letra = 1.3f)
        assertTrue(renglonesDe("Mesa M10 · Cuenta") <= 2)
        compose.onNodeWithContentDescription("Ver cuenta", useUnmergedTree = true).assertIsDisplayed()
        medidaDe("Todo lo que falta").let { assertTrue("«Todo lo que falta» sale cortado", it.size.height >= it.multiParagraph.height.toInt()) }
    }

    /** N86, 23-dic: al tocar el 5 salía «Recibí en efectivo», bajaba las teclas y el 0 de «50» caía en el 8: quedaba $0.58. */
    private fun lasTeclasNoSeMuevenAlCobrar(letra: Float = 1f) {
        // Con la letra grande, el aviso de arriba también crece (auditoría r3 #2).
        alCobrar(letra, aviso = if (letra > 1f) 51.dp else 42.dp)
        val teclas = listOf("1", "5", "9", "0")
        fun lugares() = teclas.map { compose.onNodeWithText(it).getUnclippedBoundsInRoot() }
        val antes = lugares()
        compose.onNodeWithText("5").performClick()
        enUnRenglonCompleto("Recibí en efectivo")
        assertEquals(antes, lugares())
        compose.onNodeWithText("0").performClick()
        compose.onNodeWithText("\$0.50").assertIsDisplayed()
        compose.onNodeWithContentDescription("Recibí \$20").performClick()
        compose.onNodeWithText("Devuelve", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(antes, lugares())
    }

    private fun laUltimaFilaSeVeEntera() {
        val entera = compose.onNodeWithText("0").getUnclippedBoundsInRoot()
        val visible = compose.onNodeWithText("0").getBoundsInRoot()
        val medidas = listOf("Monto de este pago", "1", "4", "7", "0").map { t -> t to compose.onNodeWithText(t).getUnclippedBoundsInRoot() }
        assertEquals("La última fila de teclas sale cortada: $visible $medidas", (entera.bottom - entera.top).value, (visible.bottom - visible.top).value, 0.5f)
    }

    @Test
    fun `al cobrar en un telefono, la primera cifra no mueve las teclas y caben las cuatro filas`() {
        lasTeclasNoSeMuevenAlCobrar()
        laUltimaFilaSeVeEntera()
    }

    @Test
    fun `al cobrar en un telefono con la letra grande, la primera cifra no mueve las teclas y caben las cuatro filas`() {
        lasTeclasNoSeMuevenAlCobrar(letra = 1.3f)
        laUltimaFilaSeVeEntera()
    }

    /**
     * Auditoría r2 #1: sin avisos arriba y con la terminal conectada sobra alto, y «Recibí en efectivo» se ponía junto al importe: le dejaba
     * 136 dp a «$1,240.00», que se partía, y al escribir lo recibido las teclas bajaban.
     */
    private fun sinAvisosElImporteCabeYLasTeclasNoSeMueven(letra: Float) {
        alCobrar(letra, totalCents = 124_000, aviso = 0.dp, conTerminal = true)
        val teclas = listOf("1", "5", "9", "0")
        fun lugares() = teclas.map { compose.onNodeWithText(it).getUnclippedBoundsInRoot() }
        fun elImporteCabe() = compose.onAllNodesWithText("\$1,240.00", useUnmergedTree = true).fetchSemanticsNodes().forEach { nodo ->
            val medidas = mutableListOf<TextLayoutResult>()
            nodo.config[SemanticsActions.GetTextLayoutResult].action!!(medidas)
            assertEquals("el importe se parte", 1, medidas.single().lineCount)
        }
        val antes = lugares()
        compose.onNodeWithText("Todo lo que falta").performClick()
        elImporteCabe()
        assertEquals(antes, lugares())
        compose.onNodeWithTag("CasillaRecibi").performClick()
        listOf("1", "5", "0", "0", "0", "0").forEach { tecla ->
            compose.onNodeWithText(tecla).performClick()
            assertEquals("las teclas se movieron", antes, lugares())
            elImporteCabe()
        }
        compose.onNodeWithText("\$260.00", useUnmergedTree = true).assertIsDisplayed()
        laUltimaFilaSeVeEntera()
    }

    @Test
    fun `al cobrar sin avisos arriba, un importe de mil o mas cabe y las teclas no se mueven`() = sinAvisosElImporteCabeYLasTeclasNoSeMueven(1f)

    @Test
    fun `al cobrar sin avisos arriba y con la letra grande, el importe cabe y las teclas no se mueven`() =
        sinAvisosElImporteCabeYLasTeclasNoSeMueven(1.3f)

    /** Auditoría r2 #3: a «Cancelar» le quedaban 23 dp y salía en cuatro renglones. */
    @Test
    fun `al seleccionar mesas con la letra grande, las cinco acciones se leen completas`() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                AvoqadoTheme {
                    Box(Modifier.padding(horizontal = AvoqadoTheme.spacing.lg)) {
                        BulkActionBar(selectedCount = 2, enabled = true, onUnir = {}, onMover = {}, onAsignar = {}, onAnular = {}, onCortesia = {})
                    }
                }
            }
        }
        listOf("Unir", "Mover", "Asignar", "Cortesía", "Cancelar").forEach(::enUnRenglonCompleto)
    }

    /** En la tableta bajaban menos y se cortaba la última fila. */
    @Test
    @Config(qualifiers = "w1007dp-h601dp-land-tvdpi")
    fun `al cobrar en la tableta, la primera cifra no mueve las teclas y caben las cuatro filas`() {
        lasTeclasNoSeMuevenAlCobrar()
        laUltimaFilaSeVeEntera()
    }

    /** hz:d5513640:D6 (1): tras un abono con cambio, el aviso salía entre el monto y las teclas y tapaba las últimas filas. */
    private fun conCambioPorEntregarNoHayTeclas() {
        var cambios by mutableStateOf(listOf(PaymentFlowViewModel.CambioDeMesa("p1", 10_000, 10_000, 20_000)))
        alCobrar(cambio = { cambios }, onListo = { cambios = emptyList() })
        compose.onNodeWithText("Entrega el cambio").assertIsDisplayed()
        compose.onNodeWithText("Listo").assertIsDisplayed()
        compose.onNodeWithText("5").assertDoesNotExist()
        compose.onNodeWithText("Todo lo que falta").assertDoesNotExist()
        compose.onNodeWithText("Listo").performClick()
        compose.onNodeWithText("Entrega el cambio").assertDoesNotExist()
        compose.onNodeWithText("Todo lo que falta").assertExists()
        compose.onNodeWithText("5").performClick()
        compose.onNodeWithText("0").performClick()
        compose.onNodeWithText("\$0.50").assertIsDisplayed()
        laUltimaFilaSeVeEntera()
    }

    @Test
    fun `con un cambio por entregar no hay teclas hasta tocar Listo, en un telefono`() = conCambioPorEntregarNoHayTeclas()

    @Test
    @Config(qualifiers = "w962dp-h601dp-land-mdpi")
    fun `con un cambio por entregar no hay teclas hasta tocar Listo, en la tableta`() = conCambioPorEntregarNoHayTeclas()

    /** hz:d5513640:D6 (2): la lista de terminales contesta tarde y «Sin terminal conectada» encogía las teclas a medio teclear. */
    @Test
    fun `el aviso de terminal que entra tarde no mueve las teclas mientras se teclea`() {
        var conectada by mutableStateOf(true)
        alCobrar(aviso = 0.dp, terminalConectada = { conectada })
        fun lugares() = listOf("1", "5", "9", "0").map { compose.onNodeWithText(it).getUnclippedBoundsInRoot() }
        compose.onNodeWithText("5").performClick()
        val antes = lugares()
        compose.mainClock.autoAdvance = false
        conectada = false
        compose.mainClock.advanceTimeBy(PAUSA_SIN_TECLEAR_MS - 500)
        assertEquals("las teclas se movieron", antes, lugares())
        compose.onNodeWithText("0").performClick()
        compose.mainClock.advanceTimeBy(PAUSA_SIN_TECLEAR_MS - 500)
        assertEquals("la segunda cifra vuelve a esperar", antes, lugares())
        compose.mainClock.autoAdvance = true
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText("Sin terminal conectada").assertIsDisplayed()
        compose.onNodeWithText("\$0.50").assertIsDisplayed()
        laUltimaFilaSeVeEntera()
    }

    /** hz:d5513640:D6 (3): en una tableta de ~1,000 dp con la letra grande, «$1,240.00» se partía junto a «Falta $…». */
    private fun enLaTabletaConLetraGrandeElImporteCabe(totalCents: Int, importe: String) {
        alCobrar(1.3f, totalCents = totalCents, aviso = 0.dp, conTerminal = true)
        compose.onNodeWithText("Todo lo que falta").performClick()
        compose.onNodeWithTag("CasillaRecibi").performClick()
        compose.onNodeWithText("1").performClick()
        compose.onAllNodesWithText(importe, useUnmergedTree = true).fetchSemanticsNodes().also { assertTrue(it.isNotEmpty()) }.forEach { nodo ->
            val medidas = mutableListOf<TextLayoutResult>()
            nodo.config[SemanticsActions.GetTextLayoutResult].action!!(medidas)
            assertEquals("el importe se parte", 1, medidas.single().lineCount)
        }
        laUltimaFilaSeVeEntera()
    }

    @Test
    @Config(qualifiers = "w1000dp-h600dp-land-mdpi")
    fun `en una tableta con la letra grande un importe de mil cabe junto a lo que falta`() =
        enLaTabletaConLetraGrandeElImporteCabe(124_000, "\$1,240.00")

    @Test
    @Config(qualifiers = "w1000dp-h600dp-land-mdpi")
    fun `en una tableta con la letra grande un importe de diez mil cabe junto a lo que falta`() =
        enLaTabletaConLetraGrandeElImporteCabe(1_240_000, "\$12,400.00")

    private fun elUltimoMotivoSeAlcanza(ventana: @Composable (onConfirm: (String) -> Unit) -> Unit) {
        var motivo: String? = null
        compose.setContent { AvoqadoTheme { ventana { motivo = it } } }
        compose.onNodeWithText("Especial del administrador").performScrollTo().performClick()
        compose.onNode(hasText("Dar de cortesía") and hasClickAction()).performClick()
        assertEquals("Especial del administrador", motivo)
    }

    /** N86, 23-dic: son seis motivos y el último salía aplastado contra el botón, sin su texto. */
    @Test
    fun `al regalar un producto el ultimo motivo se alcanza`() = elUltimoMotivoSeAlcanza { CortesiaDialog("Arrachera", onDismiss = {}, onConfirm = it) }

    /** H64: con varias mesas elegidas salen varios avisos arriba de los motivos. */
    @Test
    fun `al cancelar varias mesas se leen los avisos y el ultimo motivo se alcanza`() {
        val avisos = (1..8).map { "Mesa $it: sólo se cancela la cuenta 1 de 2 (\$60.00). Las demás siguen abiertas." }
        var motivo: String? = null
        compose.setContent { AvoqadoTheme { AnularCuentaDialog("Mesa 1", onDismiss = {}, onConfirm = { motivo = it }, avisos = avisos) } }
        compose.onNodeWithText(avisos.first()).assertIsDisplayed()
        compose.onNodeWithText("El cliente cambió de parecer").performScrollTo().performClick()
        compose.onNodeWithText("Sí, cancelar cuenta").performClick()
        assertEquals("El cliente cambió de parecer", motivo)
    }

    @Test
    fun `al regalar desde el plano se lee el aviso`() {
        compose.setContent { AvoqadoTheme { CortesiaDialog("lo de Mesa 4", onDismiss = {}, onConfirm = {}, avisos = listOf("Sólo una")) } }
        compose.onNodeWithText("Sólo una").assertIsDisplayed()
    }

    @Test
    fun `al regalar la cuenta el ultimo motivo se alcanza`() = elUltimoMotivoSeAlcanza { WholeCortesiaDialog(onDismiss = {}, onConfirm = it) }

    @Test
    fun `con la letra grande del aparato Pagar con su importe sigue en un renglon`() {
        pieDeLaCuenta(265.0, letra = 1.3f)
        listOf("Pagar \$265.00", "Guardar").forEach { assertEquals(it, 1, renglonesDe(it)) }
    }

    @Test
    fun `al seleccionar dice cuentas, no cheques, en un renglon`() {
        encabezado(seleccionando = true)
        listOf("Seleccionar cuentas", "Ninguna seleccionada", "Listo").forEach { assertEquals(it, 1, renglonesDe(it)) }
    }

    @Test
    fun `tres mesas por renglon y todas del mismo alto, sin partir el nombre ni el importe`() {
        val hace105min = Instant.ofEpochMilli(System.currentTimeMillis() - 105 * 60_000L).toString()
        fun ocupada(n: String, total: Double) = OpenCheckSummary("o$n", total = total, createdAt = hace105min)
            .let { DiningTable("t$n", n, status = "OCCUPIED", currentOrder = null, openOrders = listOf(it)) }
        compose.setContent {
            AvoqadoTheme {
                Box(Modifier.padding(horizontal = AvoqadoTheme.spacing.lg)) {
                    TableAreaList(listOf(DiningTable("tM6", "M6"), ocupada("M8", 265.0), ocupada("M10", 12540.0), DiningTable("tM12", "M12")),
                        onTap = {}, onLongPress = {}, selectedIds = emptySet())
                }
            }
        }
        val tarjetas = listOf("M6", "M8", "M10", "M12").map {
            compose.onNodeWithContentDescription("Mesa $it", substring = true).getUnclippedBoundsInRoot()
        }
        tarjetas.forEach { assertEquals(74.dp.value, (it.bottom - it.top).value, 1f) }
        assertEquals(tarjetas[0].top, tarjetas[2].top)
        assertTrue(tarjetas[3].top > tarjetas[2].bottom)
    }

    @Test
    fun `los tiempos estan abajo del menu y un toque cambia a cual entra lo que se agrega`() {
        var elegido by mutableStateOf<String?>(null)
        compose.setContent {
            AvoqadoTheme { TiemposDelMenuAngosto(ServiceCourseSnapshot.DEFAULTS, elegido, aviso = null, onElegir = { elegido = it }) }
        }
        compose.onNodeWithText("Inmediato").assertIsSelected()
        compose.onNodeWithText("Aperitivos").performClick()
        assertEquals("Aperitivos", elegido)
        compose.onNodeWithText("Aperitivos").assertIsSelected()
        compose.onNodeWithText("Inmediato").performClick()
        assertNull(elegido)
    }

    @Test
    fun `el negocio que no usa tiempos no ve esa fila`() {
        compose.setContent { AvoqadoTheme { TiemposDelMenuAngosto(ServiceCourseSnapshot.DEFAULTS.take(1), null, aviso = "Aviso", onElegir = {}) } }
        compose.onNodeWithText("Inmediato").assertDoesNotExist()
        compose.onNodeWithText("Aviso").assertDoesNotExist()
    }

    @Test
    fun `la lupa cabe junto a Productos y Combos, y no sale en Combos, donde no se busca`() {
        var combos by mutableStateOf(false)
        var buscar = 0
        compose.setContent { AvoqadoTheme { PestanasDelMenuAngosto(combos, onCombos = { combos = it }, onBuscar = { buscar++ }) } }
        listOf("Productos", "Combos y paquetes").forEach { assertEquals(it, 1, renglonesDe(it)) }
        compose.onNodeWithContentDescription("Buscar").performClick()
        assertEquals(1, buscar)
        compose.onNodeWithText("Combos y paquetes").performClick()
        compose.onNodeWithText("Combos y paquetes").assertIsSelected()
        compose.onNodeWithContentDescription("Buscar").assertDoesNotExist()
    }

    @Test
    fun `Pagar con su importe y Guardar caben en un renglon`() {
        pieDeLaCuenta(12540.0)
        listOf("Pagar \$12,540.00", "Guardar").forEach { assertEquals(it, 1, renglonesDe(it)) }
    }

    /** hz:2eb4740a:D12: con la tableta parada la cuenta mide la mitad de la pantalla (300 dp) y «Pagar $92.00» se partía, a la izquierda. */
    @Test
    @Config(qualifiers = "w600dp-h1005dp-port-tvdpi")
    fun `con la tableta parada, Pagar con su importe y Guardar caben en un renglon`() {
        pieDeLaCuenta(12540.0, ancho = 300.dp)
        listOf("Pagar \$12,540.00", "Guardar").forEach(::enUnRenglonCompleto)
        // «Guardar» sigue abajo a la derecha, y donde estaba «Pagar» también: quien toca de memoria no abre el cobro.
        val pagar = compose.onNodeWithText("Pagar \$12,540.00").getUnclippedBoundsInRoot()
        val guardar = compose.onNodeWithText("Guardar").getUnclippedBoundsInRoot()
        assertTrue("«Pagar» va arriba de «Guardar»", pagar.bottom <= guardar.top)
        assertEquals("«Guardar» ocupa todo su renglón", 300f - 32f, (guardar.right - guardar.left).value, 1f)
    }

    /** Auditoría r1 #7: con muchos tiempos, el elegido quedaba fuera de la fila y parecía que lo tocado iba a «Inmediato». */
    @Test
    fun `el tiempo elegido siempre queda a la vista`() {
        val tiempos = ServiceCourseSnapshot.DEFAULTS.take(1) +
            (1..9).map { ServiceCourseSnapshot("c$it", "Tiempo número $it", "STANDARD") }
        var elegido by mutableStateOf<String?>(null)
        compose.setContent { AvoqadoTheme { TiemposDelMenuAngosto(tiempos, elegido, aviso = null, onElegir = { elegido = it }) } }
        compose.onNodeWithText("Inmediato").assertIsDisplayed()

        elegido = "Tiempo número 9" // lo deja elegido un combo, «Repetir» o la cuenta
        compose.onNodeWithText("Tiempo número 9").assertIsDisplayed()

        elegido = null
        compose.onNodeWithText("Inmediato").assertIsDisplayed()
    }

    /** Tocar uno que ya se ve no mueve la fila debajo del dedo. */
    @Test
    fun `elegir un tiempo que ya se ve no mueve la fila`() {
        var elegido by mutableStateOf<String?>(null)
        compose.setContent { AvoqadoTheme { TiemposDelMenuAngosto(ServiceCourseSnapshot.DEFAULTS, elegido, aviso = null, onElegir = { elegido = it }) } }
        val antes = compose.onNodeWithText("Inmediato").getUnclippedBoundsInRoot()
        compose.onNodeWithText("Aperitivos").performClick()
        assertEquals(antes, compose.onNodeWithText("Inmediato").getUnclippedBoundsInRoot())
    }

    /** Auditoría r1 #2: en la tableta y en WINDOWS todo se queda donde estaba; quien toca «Guardar» de memoria no abre el cobro. */
    /** El panel más angosto que los conserva a la mitad. */
    @Test
    @Config(qualifiers = "w960dp-h600dp-land-mdpi")
    fun `en la tableta mas chica acostada, a la mitad, tambien caben en un renglon`() {
        pieDeLaCuenta(12540.0, ancho = PANEL_DE_DOS_MITADES)
        listOf("Pagar \$12,540.00", "Guardar").forEach(::enUnRenglonCompleto)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-mdpi")
    fun `en la tableta Pagar y Guardar siguen mitad y mitad`() {
        pieDeLaCuenta(265.0)
        val pagar = compose.onNodeWithText("Pagar \$265.00").getUnclippedBoundsInRoot()
        val guardar = compose.onNodeWithText("Guardar").getUnclippedBoundsInRoot()
        assertEquals((pagar.right - pagar.left).value, (guardar.right - guardar.left).value, 1f)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-mdpi")
    fun `en la tableta el conteo va en la fila del titulo`() {
        encabezado(seleccionando = false)
        val titulo = compose.onNodeWithText("Mesas").getUnclippedBoundsInRoot()
        val conteo = compose.onNodeWithText("102/130 ocupadas").getUnclippedBoundsInRoot()
        assertTrue(conteo.top > titulo.top && conteo.bottom < titulo.bottom)
        assertTrue(conteo.left > titulo.right)
    }
}
