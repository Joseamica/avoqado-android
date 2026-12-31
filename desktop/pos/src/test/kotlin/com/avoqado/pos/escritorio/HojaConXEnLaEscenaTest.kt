package com.avoqado.pos.escritorio

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import com.avoqado.pos.cashdrawer.presentation.ContarEfectivo
import com.avoqado.pos.designsystem.components.AvoqadoFullscreenHeader
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.escritorio.Bitacora
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.escritorio.Inyector
import java.nio.file.Files
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * En Windows cada hoja modal trae una X que la cierra: con mouse no hay gesto de bajarla ni botón de atrás, y
 * arrastrarla hasta abajo dejaba la app bloqueada detrás (La Galeterie, 8-oct).
 */
@OptIn(ExperimentalTestApi::class, ExperimentalMaterial3Api::class)
class HojaConXEnLaEscenaTest {
    /** La rama de Android llama `ImmersiveWindow`, que pide el contexto de escritorio, como en Main. Sin esto dependía del orden de las clases. */
    @BeforeTest fun contextoDeEscritorio() {
        if (runCatching { Escritorio.contexto }.isSuccess) return
        val carpeta = Files.createTempDirectory("Avoqado POS hoja")
        Bitacora.iniciar(carpeta)
        val actividad = ActividadDeEscritorio(carpeta)
        Escritorio.instalar(actividad, Inyector.crear(actividad))
    }

    @Test fun `P1 en escritorio la X cierra la hoja y avisa una vez`() = runComposeUiTest {
        var cierres = 0
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    var abierta by remember { mutableStateOf(true) }
                    if (abierta) {
                        AvoqadoModalBottomSheet(onDismissRequest = { cierres++; abierta = false }) { Text("Configurar impresora") }
                    }
                }
            }
        }
        onNodeWithText("Configurar impresora").assertExists()
        onNodeWithContentDescription("Cerrar").performClick()
        waitForIdle()
        assertEquals(1, cierres)
        onNodeWithText("Configurar impresora").assertDoesNotExist()
    }

    /** hz:2d85d6fc:D8: la X se pintaba de 48 y al ratón sólo le respondía el centro de 28. */
    @Test fun `la X de Dividir cuenta responde al raton tambien en su orilla`() = runDesktopComposeUiTest(1280, 800) {
        var cierres = 0
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    com.avoqado.pos.payment.presentation.SplitPaymentSheet(totalCents = 13000, items = emptyList(), onDismiss = { cierres++ }, onConfirm = {})
                }
            }
        }
        waitForIdle()
        onNodeWithContentDescription("Cerrar").performMouseInput { click(center + Offset(17.dp.toPx(), 0f)) }
        waitForIdle()
        assertEquals(1, cierres)
    }

    @Test fun `fuera de escritorio la hoja es la de Material sin X`() = runComposeUiTest {
        setContent { MaterialTheme { AvoqadoModalBottomSheet(onDismissRequest = {}) { Text("Configurar impresora") } } }
        onNodeWithText("Configurar impresora").assertExists()
        onNodeWithContentDescription("Cerrar").assertDoesNotExist()
    }

    // MARK: - A pantalla completa («Emitir reembolso»). Cada prueba corre en las dos ramas de la hoja: Windows y Android.

    private var cierres = 0

    /** Escena más ancha que los 640 dp de una hoja común, como la D3 o una PC. */
    private fun hoja(enWindows: Boolean, aPantallaCompleta: Boolean, contenido: @Composable ColumnScope.() -> Unit, prueba: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(1280, 800) {
            setContent {
                CompositionLocalProvider(LocalEsEscritorio provides enWindows) {
                    MaterialTheme {
                        var abierta by remember { mutableStateOf(true) }
                        if (abierta) {
                            AvoqadoModalBottomSheet(
                                onDismissRequest = { cierres++; abierta = false },
                                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                                dragHandle = null,
                                conXPropia = true,
                                aPantallaCompleta = aPantallaCompleta,
                                content = contenido,
                            )
                        }
                    }
                }
            }
            waitForIdle()
            prueba()
        }

    private fun ComposeUiTest.bordes(tag: String) = onNodeWithTag(tag).getBoundsInRoot()

    /** Con poco contenido: si la hoja no ocupara todo el alto, lo corto quedaría pegado abajo y no arriba. */
    private fun ocupaTodo(enWindows: Boolean) = hoja(enWindows, aPantallaCompleta = true, contenido = {
        Box(Modifier.fillMaxWidth().height(40.dp).testTag("corto"))
    }) {
        val corto = bordes("corto")
        assertEquals(0.dp, corto.left)
        assertEquals(1280.dp, corto.right)
        assertEquals(0.dp, corto.top)
    }
    @Test fun `a pantalla completa el contenido corto va arriba y a todo el ancho en Windows`() = ocupaTodo(enWindows = true)
    @Test fun `a pantalla completa el contenido corto va arriba y a todo el ancho en Android`() = ocupaTodo(enWindows = false)

    private fun sinArrastre(enWindows: Boolean) = hoja(enWindows, aPantallaCompleta = true, contenido = {
        Box(Modifier.fillMaxSize().testTag("cuerpo"))
    }) {
        onNodeWithTag("cuerpo").performTouchInput { swipeDown() }
        waitForIdle()
        assertEquals(0, cierres, "arrastrar hacia abajo cerró la pantalla")
        assertEquals(0.dp, bordes("cuerpo").top, "la pantalla se movió con el arrastre")
    }
    @Test fun `a pantalla completa arrastrar hacia abajo no cierra en Windows`() = sinArrastre(enWindows = true)
    @Test fun `a pantalla completa arrastrar hacia abajo no cierra en Android`() = sinArrastre(enWindows = false)

    /** Seguir bajando una lista que ya llegó arriba no debe tirar la pantalla con lo capturado. */
    private fun listaArriba(enWindows: Boolean) = hoja(enWindows, aPantallaCompleta = true, contenido = {
        Column(Modifier.fillMaxSize().testTag("lista").verticalScroll(rememberScrollState())) {
            repeat(80) { Text("Renglón $it") }
        }
    }) {
        onNodeWithTag("lista").performTouchInput { swipeDown() }
        waitForIdle()
        assertEquals(0, cierres, "seguir bajando la lista cerró la pantalla")
        assertEquals(0.dp, bordes("lista").top, "la pantalla se movió con la lista")
    }
    @Test fun `a pantalla completa una lista que ya llego arriba no tira la pantalla en Windows`() = listaArriba(enWindows = true)
    @Test fun `a pantalla completa una lista que ya llego arriba no tira la pantalla en Android`() = listaArriba(enWindows = false)

    /** Quitarle el arrastre a la hoja no debe quitárselo a lo de adentro. */
    private fun listaAvanza(enWindows: Boolean) = hoja(enWindows, aPantallaCompleta = true, contenido = {
        Column(Modifier.fillMaxSize().testTag("lista").verticalScroll(rememberScrollState())) {
            repeat(80) { Text("Renglón $it") }
        }
    }) {
        // Sin recortar: `getBoundsInRoot` lo recorta contra la lista, y fuera de la vista seguiría diciendo 0.
        assertEquals(0.dp, onNodeWithText("Renglón 0").getUnclippedBoundsInRoot().top, "montaje: la lista empieza arriba")
        onNodeWithTag("lista").performTouchInput { swipeUp() }
        waitForIdle()
        assertTrue(onNodeWithText("Renglón 0").getUnclippedBoundsInRoot().top < 0.dp, "la lista no avanzó con el dedo")
        assertEquals(0.dp, bordes("lista").top, "la pantalla se movió con la lista")
        assertEquals(0, cierres)
    }
    @Test fun `a pantalla completa una lista larga avanza con el dedo en Windows`() = listaAvanza(enWindows = true)
    @Test fun `a pantalla completa una lista larga avanza con el dedo en Android`() = listaAvanza(enWindows = false)

    private fun tocar(enWindows: Boolean) {
        var toques = 0
        hoja(enWindows, aPantallaCompleta = true, contenido = {
            Box(Modifier.fillMaxWidth().height(100.dp).testTag("boton").clickable { toques++ })
        }) {
            onNodeWithTag("boton").performTouchInput { click() }
            waitForIdle()
            assertEquals(1, toques, "el botón no recibió el toque")
            assertEquals(0, cierres)
        }
    }
    @Test fun `a pantalla completa un boton recibe el toque en Windows`() = tocar(enWindows = true)
    @Test fun `a pantalla completa un boton recibe el toque en Android`() = tocar(enWindows = false)

    @Test fun `a pantalla completa con su encabezado no sale una segunda X`() = hoja(enWindows = true, aPantallaCompleta = true, contenido = {
        AvoqadoFullscreenHeader(title = "Emitir reembolso", onNav = {})
    }) {
        onAllNodesWithContentDescription("Cerrar").assertCountEquals(1)
    }

    // Sin pedirla, la hoja sigue igual: con su tope de ancho, pegada abajo y se cierra arrastrando.
    private fun hojaComun(enWindows: Boolean) = hoja(enWindows, aPantallaCompleta = false, contenido = {
        Box(Modifier.fillMaxWidth().height(300.dp).testTag("comun"))
    }) {
        val comun = bordes("comun")
        assertEquals(640.dp, comun.right - comun.left)
        assertEquals(800.dp, comun.bottom)
        onNodeWithTag("comun").performTouchInput { swipeDown() }
        waitForIdle()
        assertEquals(1, cierres, "la hoja común dejó de cerrarse al arrastrarla")
    }
    @Test fun `sin pantalla completa la hoja sigue igual en Windows`() = hojaComun(enWindows = true)
    @Test fun `sin pantalla completa la hoja sigue igual en Android`() = hojaComun(enWindows = false)

    /** hz:2d85d6fc:D4: al quitar la barrita se iba también su espacio, y la X de la hoja quedaba pegada al borde o cortada. */
    private fun laXPropiaSeVeEntera(hoja: @Composable () -> Unit) = runDesktopComposeUiTest(1280, 800) {
        setContent { CompositionLocalProvider(LocalEsEscritorio provides true) { MaterialTheme { hoja() } } }
        waitForIdle()
        onAllNodesWithContentDescription("Cerrar").assertCountEquals(1)
        val hastaArriba = onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.PaneTitle)).getUnclippedBoundsInRoot().top
        val aire = onNodeWithContentDescription("Cerrar").getUnclippedBoundsInRoot().top - hastaArriba
        assertTrue(aire >= 8.dp, "la X quedó a $aire del borde de arriba de la hoja")
    }
    @Test fun `en Windows la X de Dividir cuenta se ve entera`() = laXPropiaSeVeEntera {
        com.avoqado.pos.payment.presentation.SplitPaymentSheet(totalCents = 13000, items = emptyList(), onDismiss = {}, onConfirm = {})
    }
    @Test fun `en Windows la X de Monto recibido se ve entera`() = laXPropiaSeVeEntera {
        com.avoqado.pos.payment.presentation.CustomCashSheet(totalCents = 13000, onConfirm = {}, onDismiss = {})
    }
    /** La que pide `dragHandle = null` trae su propio margen: no se le agrega otro. */
    @Test fun `en Windows la hoja sin barrita empieza en su borde`() = hoja(enWindows = true, aPantallaCompleta = false, contenido = {
        Box(Modifier.fillMaxWidth().height(300.dp).testTag("comun"))
    }) {
        assertEquals(500.dp, bordes("comun").top)
        assertEquals(500.dp, onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.PaneTitle)).getUnclippedBoundsInRoot().top)
    }

    /** hz:7bbc2870:D1 (Codex r3): mientras se abre la caja la X la bajaba sin preguntar y un error quedaba en una hoja invisible. */
    @Test fun `en Windows Abrir caja no lleva X mientras abre y si fallo la recupera`() = runDesktopComposeUiTest(1280, 800) {
        var abriendo by mutableStateOf(true)
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    com.avoqado.pos.cashdrawer.presentation.OpenDrawerSheet(
                        onConfirm = { _, _ -> }, imprimir = false, onDismiss = {}, antes = null, revisando = false, abriendo = abriendo,
                    )
                }
            }
        }
        waitForIdle()
        onAllNodesWithContentDescription("Cerrar").assertCountEquals(0)
        abriendo = false
        waitForIdle()
        onAllNodesWithContentDescription("Cerrar").assertCountEquals(1)
    }

    /**
     * hz:d07a9dd4:D2: con «Guardando el cierre…», arrastrar, tocar fuera, Esc y la X escondían «Cerrar caja»; si fallaba, se perdía lo
     * contado. Cada prueba corre en las dos ramas de la hoja.
     */
    private fun cerrarCajaMientrasGuarda(enWindows: Boolean) = runDesktopComposeUiTest(1280, 800) {
        var cerrando by mutableStateOf(true)
        var salidas = 0
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides enWindows) {
                MaterialTheme {
                    com.avoqado.pos.cashdrawer.presentation.CloseDrawerSheet(
                        expectedAmountCents = 0, onConfirm = { _, _, _ -> }, onDismiss = { salidas++ }, cerrando = cerrando,
                    )
                }
            }
        }
        waitForIdle()
        val titulo = onNodeWithText("Conteo real ($)")
        val arriba = titulo.getUnclippedBoundsInRoot().top
        onAllNodesWithContentDescription("Cerrar").assertCountEquals(0)
        titulo.performTouchInput { swipeDown(startY = 0f, endY = 700f) }
        waitForIdle()
        titulo.performTouchInput { click(androidx.compose.ui.geometry.Offset(-250f, 10f)) } // fuera de la hoja (640 dp al centro)
        waitForIdle()
        titulo.performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertEquals(0, salidas, "la hoja se escondió mientras guardaba")
        assertEquals(arriba, titulo.getUnclippedBoundsInRoot().top, "la hoja quedó corrida")

        cerrando = false
        waitForIdle()
        onAllNodesWithContentDescription("Cerrar").assertCountEquals(if (enWindows) 1 else 0)
        titulo.performTouchInput { click(androidx.compose.ui.geometry.Offset(-250f, 10f)) }
        waitForIdle()
        assertEquals(1, salidas, "sin guardar, tocar fuera la cierra")
    }

    /**
     * hz:94a235df:D11: mientras «Crear cliente» guarda, la hoja del detalle, el reembolso y el cambio no se descarta: ni
     * arrastrando, ni con la rueda, ni tocando fuera, ni con Esc.
     */
    private fun clientesMientrasGuarda(enWindows: Boolean) = runDesktopComposeUiTest(1280, 800) {
        var salidas = 0
        val guardando = com.avoqado.pos.bloqueo.PantallaDelPos.guardandoAlta
        guardando.value = true
        try {
            setContent {
                CompositionLocalProvider(LocalEsEscritorio provides enWindows) {
                    MaterialTheme {
                        com.avoqado.pos.customers.presentation.HojaDeClientes(onCerrar = { salidas++ }) {
                            Column(Modifier.verticalScroll(rememberScrollState())) { Text("Crear cliente") }
                        }
                    }
                }
            }
            waitForIdle()
            val titulo = onNodeWithText("Crear cliente")
            val arriba = titulo.getUnclippedBoundsInRoot().top
            titulo.performMouseInput { moveTo(center); scroll(-30f) }
            waitForIdle()
            assertEquals(arriba, titulo.getUnclippedBoundsInRoot().top, "la rueda corrió la hoja")
            titulo.performTouchInput { swipeDown(startY = 0f, endY = 700f) }
            waitForIdle()
            titulo.performTouchInput { click(androidx.compose.ui.geometry.Offset(-250f, 10f)) } // fuera de la hoja
            waitForIdle()
            titulo.performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            assertEquals(0, salidas, "la hoja se descartó mientras guardaba")
            assertEquals(arriba, titulo.getUnclippedBoundsInRoot().top, "la hoja quedó corrida")

            guardando.value = false
            waitForIdle()
            // En la escena de escritorio el Esc sólo existe con `enWindows`; el «atrás» de Android lo prueba la app (Robolectric).
            if (enWindows) titulo.performKeyInput { pressKey(Key.Escape) }
            else titulo.performTouchInput { click(androidx.compose.ui.geometry.Offset(-250f, 10f)) }
            waitForIdle()
            assertEquals(1, salidas, "sin guardar se cierra")
        } finally {
            guardando.value = false
        }
    }
    @Test fun `la hoja de clientes no se descarta mientras guarda en Windows`() = clientesMientrasGuarda(enWindows = true)
    @Test fun `la hoja de clientes no se descarta mientras guarda en Android`() = clientesMientrasGuarda(enWindows = false)

    /** En una ventana baja, lo que la rueda del mouse ya no puede subir del formulario no baja la hoja (Codex r3 #2). */
    private fun laRuedaNoCorreLaHoja(enWindows: Boolean, texto: String, hoja: @Composable () -> Unit) = runDesktopComposeUiTest(1280, 300) {
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides enWindows) {
                MaterialTheme { hoja() }
            }
        }
        waitForIdle()
        val renglon = onNodeWithText(texto, substring = true)
        val arriba = renglon.getUnclippedBoundsInRoot().top
        renglon.performMouseInput { moveTo(center); scroll(1f) }
        waitForIdle()
        assertTrue(renglon.getUnclippedBoundsInRoot().top < arriba, "la prueba necesita algo que desplazar")
        renglon.performMouseInput { scroll(-30f) }
        waitForIdle()
        assertEquals(arriba, renglon.getUnclippedBoundsInRoot().top, "la rueda corrió la hoja")
    }
    private fun ruedaEnCerrarCaja(enWindows: Boolean) = laRuedaNoCorreLaHoja(enWindows, "Cuenta los billetes") {
        com.avoqado.pos.cashdrawer.presentation.CloseDrawerSheet(
            expectedAmountCents = 0, onConfirm = { _, _, _ -> }, onDismiss = {}, cerrando = true,
        )
    }
    @Test fun `la rueda no corre Cerrar caja mientras guarda en Windows`() = ruedaEnCerrarCaja(enWindows = true)
    @Test fun `la rueda no corre Cerrar caja mientras guarda en Android`() = ruedaEnCerrarCaja(enWindows = false)

    private fun ruedaEnElRetiro(enWindows: Boolean) = laRuedaNoCorreLaHoja(enWindows, "Ingresa el monto") {
        com.avoqado.pos.cashdrawer.presentation.PayInOutSheet(isPayIn = false, onConfirm = { _, _ -> }, onDismiss = {}, ocupado = true)
    }
    @Test fun `la rueda no corre el retiro mientras se registra en Windows`() = ruedaEnElRetiro(enWindows = true)
    @Test fun `la rueda no corre el retiro mientras se registra en Android`() = ruedaEnElRetiro(enWindows = false)

    private fun ruedaEnAbrirCaja(enWindows: Boolean) = laRuedaNoCorreLaHoja(enWindows, "Ingresa el monto inicial") {
        com.avoqado.pos.cashdrawer.presentation.OpenDrawerSheet(
            onConfirm = { _, _ -> }, imprimir = false, onDismiss = {}, revisando = false, abriendo = true,
            // Con lo ya cobrado a la vista la hoja no cabe en la ventana baja: sin esto no hay nada que desplazar.
            antes = com.avoqado.pos.cashdrawer.domain.EfectivoAntesDeAbrir(cents = 100, desdeMillis = 0, hastaMillis = 0),
        )
    }
    @Test fun `la rueda no corre Abrir caja mientras abre en Windows`() = ruedaEnAbrirCaja(enWindows = true)
    @Test fun `la rueda no corre Abrir caja mientras abre en Android`() = ruedaEnAbrirCaja(enWindows = false)

    /** hz:ae1ef5f1:D4: un toque DE VERDAD en «Confirmar», con la hoja deslizada, es UN retiro y no borra lo escrito. */
    private fun unToqueEsUnRetiro(enWindows: Boolean) = runDesktopComposeUiTest(1005, 290) {
        var ocupado by mutableStateOf(false)
        var retiros = 0
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides enWindows) {
                MaterialTheme {
                    com.avoqado.pos.cashdrawer.presentation.PayInOutSheet(
                        isPayIn = false, onConfirm = { _, _ -> retiros++; ocupado = true }, onDismiss = {}, ocupado = ocupado,
                    )
                }
            }
        }
        onNodeWithText("Monto ($)").performTextInput("21")
        onNodeWithText("Concepto").performTextInput("Hielo")
        onNodeWithText("Confirmar").performScrollTo().performTouchInput { click() }
        waitForIdle()
        assertEquals(1, retiros)
        ocupado = false
        waitForIdle()
        onNodeWithText("Concepto").assertTextContains("Hielo")
    }
    @Test fun `un toque en Confirmar es un retiro en Windows`() = unToqueEsUnRetiro(enWindows = true)
    @Test fun `un toque en Confirmar es un retiro en Android`() = unToqueEsUnRetiro(enWindows = false)

    /** La X ya venía bajando la hoja cuando empezó a guardar: regresa sola, no se queda escondida (Codex r1 #2). */
    @Test
    fun `Cerrar caja regresa si la X la bajaba cuando empezo a guardar`() = runDesktopComposeUiTest(1280, 800) {
        var cerrando by mutableStateOf(false)
        var salidas = 0
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    com.avoqado.pos.cashdrawer.presentation.CloseDrawerSheet(
                        expectedAmountCents = 0, onConfirm = { _, _, _ -> }, onDismiss = { salidas++ }, cerrando = cerrando,
                    )
                }
            }
        }
        waitForIdle()
        val titulo = onNodeWithText("Conteo real ($)")
        val arriba = titulo.getUnclippedBoundsInRoot().top
        mainClock.autoAdvance = false
        onNodeWithContentDescription("Cerrar").performClick()
        mainClock.advanceTimeBy(80)
        // En el hilo de la pantalla y avisando del cambio: con el reloj detenido, nadie lo repinta hasta el siguiente cuadro.
        runOnUiThread { cerrando = true; androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications() }
        repeat(40) { mainClock.advanceTimeByFrame() }
        mainClock.autoAdvance = true
        waitForIdle()
        assertEquals(0, salidas, "se escondió mientras guardaba")
        // Sin la X la hoja mide menos: lo que importa es que está entera dentro de la ventana.
        assertTrue(titulo.getUnclippedBoundsInRoot().bottom.value < 800f, "la hoja quedó abajo: estaba en $arriba")
    }

    /** Con el dedo abajo la hoja sigue el arrastre; si en eso cambia de alto, al soltar regresa y no se queda escondida (Codex r2 #9). */
    @Test
    fun `Cerrar caja regresa si cambia de alto a medio arrastre mientras guarda`() = runDesktopComposeUiTest(1280, 800) {
        var actividad by mutableStateOf(emptyList<String>())
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides false) {
                MaterialTheme {
                    com.avoqado.pos.cashdrawer.presentation.CloseDrawerSheet(
                        expectedAmountCents = 0, onConfirm = { _, _, _ -> }, onDismiss = {}, cerrando = true, actividadDeOtrosAparatos = actividad,
                    )
                }
            }
        }
        waitForIdle()
        val titulo = onNodeWithText("Nota (opcional)")
        titulo.performTouchInput { down(center); repeat(10) { moveBy(androidx.compose.ui.geometry.Offset(0f, 60f)) } }
        actividad = listOf("Última actividad de Barra: 20:45")
        waitForIdle()
        titulo.performTouchInput { up() }
        waitForIdle()
        assertTrue(titulo.getUnclippedBoundsInRoot().bottom.value < 800f, "la hoja se quedó escondida")
    }

    @Test fun `Cerrar caja no se esconde mientras guarda en Windows`() = cerrarCajaMientrasGuarda(enWindows = true)
    @Test fun `Cerrar caja no se esconde mientras guarda en Android`() = cerrarCajaMientrasGuarda(enWindows = false)

    /** hz:1d0a1223:D1: contando billetes, ni Esc ni tocar fuera ni la rueda tiran la cuenta; Enter pasa al siguiente. */
    @Test
    fun `contando billetes nada cierra la hoja y Enter pasa al siguiente`() = runDesktopComposeUiTest(1280, 800) {
        var salidas = 0
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    com.avoqado.pos.cashdrawer.presentation.CloseDrawerSheet(
                        expectedAmountCents = 0, onConfirm = { _, _, _ -> }, onDismiss = { salidas++ },
                    )
                }
            }
        }
        waitForIdle()
        onNodeWithText("Contar billetes y monedas").performClick()
        waitForIdle()
        mainClock.advanceTimeBy(700) // al entrar, medio segundo sin oír toques (doble clic)
        onAllNodesWithContentDescription("Cerrar").assertCountEquals(0)
        onNodeWithContentDescription("Billetes de $1,000").assertIsSelected() // se empieza a teclear sin usar el mouse
        onNodeWithContentDescription("Billetes de $500").performClick()
        teclas(Key.Four, Key.Enter)
        onNodeWithContentDescription("Billetes de $200").assertIsSelected()
        teclas(Key.Tab)
        onNodeWithContentDescription("Billetes de $100").assertIsSelected()
        teclas(Key.DirectionUp)
        onNodeWithContentDescription("Billetes de $200").assertIsSelected()

        // Codex r1 #5: de «Otro importe», Tab regresaba a las monedas y nunca llegaba al botón. Enter ahí no usa el total.
        onNodeWithContentDescription("Otro importe").performClick()
        teclas(Key.Enter)
        onNodeWithText("Usar este total").assertIsNotFocused()
        teclas(Key.Tab)
        onNodeWithText("Usar este total").assertIsFocused()
        teclas(Key.Tab)
        onNodeWithText("Usar este total").assertIsNotFocused()
        onNodeWithContentDescription("Billetes de $1,000").assertIsSelected()

        val total = onNodeWithText("Total contado")
        val arriba = total.getUnclippedBoundsInRoot().top
        total.performMouseInput { moveTo(center); scroll(-30f) }
        enElPunto(Offset(60f, 400f)) { click() } // fuera de la hoja, que al contar es más ancha
        waitForIdle()
        assertEquals(arriba, total.getUnclippedBoundsInRoot().top, "la hoja quedó corrida")
        onNodeWithText("$2,000.00").assertExists()

        teclas(Key.Escape)
        waitForIdle()
        assertEquals(0, salidas, "Esc regresa a «Cerrar caja»")
        mainClock.advanceTimeBy(700)
        val titulo = onNodeWithText("Conteo real ($)")
        val alto = titulo.getUnclippedBoundsInRoot().top

        // Con algo contado, tocar fuera o la rueda tampoco la tiran (Codex r1 #3); Esc sí, que es a propósito.
        titulo.performMouseInput { moveTo(center); scroll(-30f) }
        titulo.performTouchInput { click(androidx.compose.ui.geometry.Offset(-300f, 0f)) }
        waitForIdle()
        assertEquals(0, salidas, "tocar fuera tiró lo contado")
        assertEquals(alto, titulo.getUnclippedBoundsInRoot().top, "la hoja quedó corrida")
        onNodeWithText("Cancelar").assertDoesNotExist() // en WINDOWS está la X
        onAllNodesWithContentDescription("Cerrar").assertCountEquals(1)
        titulo.performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertEquals(1, salidas)
    }

    /** hz:1d0a1223:D1, Codex r1 #6: en un teléfono de 320 dp con la letra al 130 % el total perdía los centavos. */
    @Test
    fun `el total contado se lee completo en un telefono angosto con letra grande`() = runDesktopComposeUiTest(320, 640) {
        val conteo = com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo(otro = "113456.78").con(com.avoqado.pos.cashdrawer.data.PiezaDeEfectivo.BILLETE_500, 20)
        setContent {
            CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f, 1.3f)) {
                com.avoqado.pos.designsystem.theme.AvoqadoTheme {
                    androidx.compose.foundation.layout.Column {
                        ContarEfectivo(conteo, "", onCambiar = {}, onVolver = {}, onUsar = {})
                    }
                }
            }
        }
        waitForIdle()
        for (importe in listOf("$123,456.78", "$10,000")) { // el total y el de los 20 billetes de $500 (Codex r2 #6)
            val medidas = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            onNodeWithText(importe).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(medidas) }
            // No `hasVisualOverflow`: compara con todo el ancho que le ofrecieron y dice «cortado» aunque quepa.
            val medida = medidas.single()
            assertTrue(medida.lineCount == 1 && medida.multiParagraph.maxIntrinsicWidth <= medida.layoutInput.constraints.maxWidth, "$importe sale cortado")
        }
        assertTrue(onNodeWithText("Usar este total").getUnclippedBoundsInRoot().bottom.value <= 640f, "el botón quedó fuera")
    }

    private fun ComposeUiTest.contador(conteo: androidx.compose.runtime.MutableState<com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo>, letra: Float = 1f, onUsar: () -> Unit = {}) = setContent {
        CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f, letra), LocalEsEscritorio provides true) {
            com.avoqado.pos.designsystem.theme.AvoqadoTheme {
                androidx.compose.foundation.layout.Column {
                    ContarEfectivo(conteo.value, "", onCambiar = { conteo.value = it(conteo.value) }, onVolver = {}, onUsar = onUsar)
                }
            }
        }
    }

    /** El teclado físico, como llega de verdad: a quien tenga el foco, sin apuntarle a un renglón. */
    private fun ComposeUiTest.teclas(vararg cuales: Any) { // Kotlin no deja `vararg Key`
        cuales.forEach { loDeEncima().performKeyInput { pressKey(it as Key) } }
        waitForIdle()
    }
    private fun ComposeUiTest.enPantalla(cifras: String) = cifras.forEach { onNodeWithContentDescription("Tecla $it").performClick() }

    /** Codex r1 a r4: la cantidad guardada es la que se teclea, con el teclado de la pantalla, con el físico y revueltos con «+» y «−», de prisa. */
    @Test
    fun `la cantidad queda como se teclea`() = runDesktopComposeUiTest(1280, 800) {
        val cien = com.avoqado.pos.cashdrawer.data.PiezaDeEfectivo.BILLETE_100
        val conteo = mutableStateOf(com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo())
        contador(conteo)
        fun hay(n: Int, paso: String) { waitForIdle(); assertEquals(n, conteo.value.cantidad(cien), paso) }
        waitForIdle()
        onNodeWithContentDescription("Billetes de $100").performClick()
        mainClock.autoAdvance = false
        enPantalla("16")
        loDeEncima().performKeyInput { pressKey(Key.NumPad2); pressKey(Key.Backspace) }
        onNodeWithContentDescription("Agregar uno: Billetes de $100").performClick()
        enPantalla("5")
        mainClock.autoAdvance = true
        hay(175, "16, un 2 borrado, «+» y 5")
        teclas(Key.Delete, Key.Six)
        hay(176, "176")
        teclas(Key.One, Key.One)
        hay(1_761, "la quinta cifra no cabe")
        teclas(Key.Period, Key.A, Key.Spacebar)
        hay(1_761, "lo que no es un número no hace nada")
        assertEquals(17_610_000, conteo.value.totalCents, "nada cayó en otra pieza")
        onNodeWithContentDescription("Otro importe").performClick()
        teclas(Key.One, Key.Two, Key.NumPadDot, Key.Three, Key.Five, Key.Nine)
        assertEquals("12.35", conteo.value.otro)
    }

    /**
     * Founder, 27-dic («A, teclado fijo»; Codex r11 #1 y #2): el teclado salía a media cuenta, la lista subía y el segundo toque caía en otro
     * billete ($100 en vez de $2,000) o en una tecla. Dos toques en CUALQUIER casilla la eligen a ella, y nada cambia de lugar.
     */
    @Test
    fun `dos toques en una casilla y teclear nunca cae en otra`() {
        for ((ancho, alto) in listOf(1280 to 800, 1024 to 768, 1280 to 720, 1024 to 600, 800 to 1024, 740 to 360, 411 to 860, 360 to 640)) runDesktopComposeUiTest(ancho, alto) {
            hojaDeCaja(abrir = false, enWindows = ancho >= 1024) {}
            waitForIdle()
            onNodeWithText("Contar billetes y monedas").performScrollTo().performTouchInput { click() }
            waitForIdle()
            mainClock.advanceTimeBy(700)
            for (pieza in com.avoqado.pos.cashdrawer.data.PiezaDeEfectivo.entries) {
                val nombre = (if (pieza.esBillete) "Billetes de " else "Monedas de ") + pieza.etiqueta
                val aqui = "$nombre en $ancho x $alto"
                val casilla = { onNodeWithContentDescription(nombre) }
                casilla().performScrollTo()
                waitForIdle()
                val lugares = { listOf(casilla(), onNodeWithContentDescription("Agregar uno: $nombre"), onNodeWithContentDescription("Tecla 2"), onNodeWithText("Usar este total")).map { it.getUnclippedBoundsInRoot() } }
                val antes = lugares()
                val p = antes[0].let { Offset((it.left.value + it.right.value) / 2, (it.top.value + it.bottom.value) / 2) }
                loDeEncima().performTouchInput { down(p); up(); advanceEventTime(200); down(p); up() }
                waitForIdle()
                casilla().assertIsSelected()
                onNodeWithContentDescription("Tecla 2").performTouchInput { click() }
                waitForIdle()
                casilla().assertTextContains("2")
                assertEquals(antes, lugares(), aqui)
            }
            onNodeWithText("$3,817.60").assertExists("dos de cada pieza en $ancho x $alto")
        }
    }

    private fun ComposeUiTest.cuenta() = mutableStateOf(com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo()).also { contador(it) }
    private fun com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo.de(pesos: Int) =
        cantidad(com.avoqado.pos.cashdrawer.data.PiezaDeEfectivo.entries.first { it.cents == pesos * 100 && it.esBillete })

    /** Codex r12 #1: el hueco del «−» no contestaba y lo tecleado caía en el billete anterior ($12,000 en vez de $2,000). */
    @Test
    fun `cualquier parte del renglon lo elige`() = runDesktopComposeUiTest(1280, 800) {
        val conteo = cuenta()
        waitForIdle()
        val casilla = onNodeWithContentDescription("Billetes de $500").getUnclippedBoundsInRoot()
        val y = (casilla.top.value + casilla.bottom.value) / 2
        for ((donde, x) in listOf("hueco del menos" to casilla.left.value - 20, "billete" to casilla.left.value - 80, "importe" to casilla.right.value + 90)) {
            conteo.value = com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo()
            onNodeWithContentDescription("Billetes de $1,000").performClick()
            enPantalla("1")
            waitForIdle()
            loDeEncima().performTouchInput { down(Offset(x, y)); up() }
            waitForIdle()
            onNodeWithContentDescription("Billetes de $500").assertIsSelected()
            enPantalla("2")
            waitForIdle()
            assertEquals(1 to 2, conteo.value.de(1_000) to conteo.value.de(500), "$donde: ${conteo.value}")
        }
    }

    /** Codex r12 #2: después de llegar con Tab a «Usar este total», tocar un billete dejaba el teclado físico en el botón. */
    @Test
    fun `tocar un billete le quita el teclado fisico al boton`() = runDesktopComposeUiTest(1280, 800) {
        var usos = 0
        val conteo = mutableStateOf(com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo())
        contador(conteo) { usos++ }
        waitForIdle()
        for (siguiente in listOf(Key.Tab, Key.Enter)) {
            conteo.value = com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo()
            onNodeWithContentDescription("Otro importe").performClick()
            teclas(Key.Tab)
            onNodeWithText("Usar este total").assertIsFocused()
            onNodeWithContentDescription("Billetes de $100").performClick()
            waitForIdle()
            teclas(Key.Three, siguiente, Key.Two)
            assertEquals(3 to 2, conteo.value.de(100) to conteo.value.de(50))
            assertEquals(40_000, conteo.value.totalCents)
        }
        assertEquals(0, usos, "Enter usó el total")
    }

    /** Codex r12 #3: abriendo con el mouse, el primer Enter se perdía aunque ya se hubiera tecleado: 12 de $1,000. */
    @Test
    fun `recien abierta con el mouse el primer Enter ya pasa al siguiente`() = runDesktopComposeUiTest(1280, 800) {
        hojaDeCaja(abrir = false, enWindows = true) {}
        waitForIdle()
        mainClock.autoAdvance = false
        onNodeWithText("Contar billetes y monedas").performScrollTo().performClick()
        mainClock.advanceTimeBy(150)
        for (tecla in listOf<Any>(Key.One, Key.Enter, Key.Two)) {
            loDeEncima().performKeyInput { pressKey(tecla as Key) }
            mainClock.advanceTimeBy(60)
        }
        mainClock.autoAdvance = true
        waitForIdle()
        onNodeWithText("$2,000.00").assertExists("1 de $1,000 y 2 de $500")
    }

    /** Codex r12 #5 y #6: la coma es de miles y «$» (Mayús+4) no es un 4. */
    @Test
    fun `la coma y el signo de pesos no cambian el importe`() = runDesktopComposeUiTest(1280, 800) {
        val conteo = cuenta()
        waitForIdle()
        onNodeWithContentDescription("Otro importe").performClick()
        loDeEncima().performKeyInput { keyDown(Key.ShiftLeft); pressKey(Key.Four); keyUp(Key.ShiftLeft) }
        teclas(Key.One, Key.Comma, Key.Two, Key.Five, Key.Zero, Key.Period, Key.Five, Key.Zero)
        assertEquals("1250.50", conteo.value.otro)
    }

    /** Codex r13 #1: con las flechas el marco se movía, pero Tab, Mayús+Tab y Enter seguían obedeciendo al botón: $12,000.60 en vez de $1,000.80. */
    @Test
    fun `subir con las flechas desde el boton regresa a la cuenta`() = runDesktopComposeUiTest(1280, 800) {
        var usos = 0
        val conteo = mutableStateOf(com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo())
        contador(conteo) { usos++ }
        waitForIdle()
        for (paso in listOf(Key.Tab, Key.Enter)) {
            conteo.value = com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo()
            onNodeWithContentDescription("Billetes de $1,000").performClick()
            teclas(Key.One)
            onNodeWithContentDescription("Otro importe").performClick()
            teclas(Key.Tab)
            onNodeWithText("Usar este total").assertIsFocused()
            teclas(Key.DirectionUp, Key.DirectionUp, Key.Three, paso, Key.Two)
            assertEquals(100_080, conteo.value.totalCents, "$paso")
        }
        // Las flechas de lado también regresan (Codex r14 #2): con «←» o «→», Tab brincaba a $1,000 y quedaban 12.
        for (lado in listOf(Key.DirectionLeft, Key.DirectionRight)) {
            conteo.value = com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo()
            onNodeWithContentDescription("Billetes de $1,000").performClick()
            teclas(Key.One)
            onNodeWithContentDescription("Otro importe").performClick()
            teclas(Key.Tab, lado, Key.Two)
            assertEquals(1, conteo.value.de(1_000), "$lado")
        }
        // Una cifra sin elegir nada también: después de escribirla, Enter avanza y no usa el total.
        onNodeWithContentDescription("Otro importe").performClick()
        teclas(Key.Tab, Key.Five, Key.Enter)
        assertEquals(0, usos, "Enter usó el total")
    }

    /** Codex r14 #1: tocar el título «Otro importe» no lo elegía y el 2 caía en los billetes de $1,000: $12,000 en vez de $1,002. */
    @Test
    fun `el titulo de Otro importe tambien lo elige`() = runDesktopComposeUiTest(1280, 800) {
        val conteo = mutableStateOf(com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo())
        contador(conteo)
        waitForIdle()
        for (conMouse in listOf(true, false)) {
            conteo.value = com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo()
            onNodeWithContentDescription("Billetes de $1,000").performClick()
            enPantalla("1")
            val titulo = onNodeWithText("Otro importe")
            if (conMouse) titulo.performMouseInput { click() } else titulo.performTouchInput { click() }
            waitForIdle()
            enPantalla("2")
            waitForIdle()
            assertEquals(100_200, conteo.value.totalCents, "con mouse: $conMouse")
        }
    }

    /** Codex r14 #3: con letra grande el letrero cortaba «$20» y 200 monedas de $10 se leían igual que 200 de $20. */
    @Test
    fun `el letrero nunca corta el valor de la moneda`() = runDesktopComposeUiTest(300, 570) {
        hojaContando(enWindows = false, letra = 2f)
        val fotos = listOf("$10", "$20").map { moneda ->
            onNodeWithContentDescription("Monedas de $moneda").performScrollTo().performTouchInput { click() }
            for (cifra in "9999") onNodeWithContentDescription("Tecla $cifra").performScrollTo().performTouchInput { click() }
            waitForIdle()
            onNodeWithText("Monedas de $moneda: 9999").captureToImage().toPixelMap().buffer.toList()
        }
        assertTrue(fotos[0] != fotos[1], "se ven iguales")
    }

    /** Codex r14 #4: con letra grande o una ventana baja no se veía «Cerrar con este conteo» y un conteo correcto no se podía cerrar. */
    @Test
    fun `el aviso siempre deja ver sus dos salidas`() {
        for ((ancho, alto, letra) in listOf(Triple(1280, 800, 1f), Triple(1280, 360, 1f), Triple(1280, 240, 1f), Triple(1280, 180, 1f), Triple(360, 640, 1f), Triple(320, 570, 1.5f), Triple(360, 730, 2f), Triple(640, 360, 1.3f)))
            for (enWindows in listOf(false, true)) runDesktopComposeUiTest(ancho, alto) {
                var cerro: Int? = null
                setContent {
                    CompositionLocalProvider(
                        androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f, letra), LocalEsEscritorio provides enWindows,
                        // El aviso topa su alto con el de la pantalla, que en estas pruebas vale 0.
                        androidx.compose.ui.platform.LocalConfiguration provides com.avoqado.escritorio.configuracionDeAndroid(androidx.compose.ui.unit.Dp(ancho.toFloat()), androidx.compose.ui.unit.Dp(alto.toFloat()), 1f),
                    ) {
                        com.avoqado.pos.designsystem.theme.AvoqadoTheme {
                            com.avoqado.pos.cashdrawer.presentation.CloseDrawerSheet(
                                expectedAmountCents = 0, onConfirm = { contado, _, _ -> cerro = contado }, onDismiss = {}, efectivoCobradoCents = 50_000,
                            )
                        }
                    }
                }
                waitForIdle()
                onAllNodes(androidx.compose.ui.test.hasSetTextAction())[0].performScrollTo().performTextInput("500")
                onNode(androidx.compose.ui.test.hasText("Cerrar caja") and androidx.compose.ui.test.hasClickAction()).performScrollTo().performClick()
                waitForIdle()
                mainClock.advanceTimeBy(700)
                waitForIdle()
                val aqui = "en $ancho x $alto, letra $letra, WINDOWS $enWindows"
                for (salida in listOf("Cerrar con este conteo", "Volver a contar")) {
                    val alta = onNodeWithText(salida).fetchSemanticsNode().boundsInRoot.height
                    assertTrue(alta >= 36f, "«$salida» se ve $alta dp $aqui")
                }
                fun alto(n: androidx.compose.ui.test.SemanticsNodeInteraction) = n.fetchSemanticsNode().boundsInRoot.height
                assertTrue(alto(onNodeWithText("¿Contaste lo que quedó dentro del cajón?")) >= 20f, "no se ve la pregunta $aqui")
                val equis = onAllNodes(androidx.compose.ui.test.hasContentDescription("Cerrar")).fetchSemanticsNodes().last().boundsInRoot.height
                assertTrue(equis >= 32f, "la X mide $equis dp $aqui")
                if (alto >= 240) assertTrue(alto(onNodeWithText("Escribiste ${'$'}500.00", substring = true)) >= 20f, "no se ve la explicación $aqui")
                onNodeWithText("Cerrar con este conteo").performClick()
                waitForIdle()
                assertEquals(50_000, cerro, aqui)
            }
    }

    private fun ComposeUiTest.hojaContando(enWindows: Boolean, letra: Float, abrir: Boolean = false) {
        setContent {
            CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f, letra), LocalEsEscritorio provides enWindows) {
                com.avoqado.pos.designsystem.theme.AvoqadoTheme {
                    if (abrir) com.avoqado.pos.cashdrawer.presentation.OpenDrawerSheet(onConfirm = { _, _ -> }, imprimir = false, onDismiss = {}, antes = null, revisando = false)
                    else com.avoqado.pos.cashdrawer.presentation.CloseDrawerSheet(expectedAmountCents = 0, onConfirm = { _, _, _ -> }, onDismiss = {})
                }
            }
        }
        waitForIdle()
        onNodeWithText("Contar billetes y monedas").performScrollTo().performTouchInput { click() }
        waitForIdle()
        mainClock.advanceTimeBy(1_500)
        waitForIdle()
    }

    /** Se ve el renglón con su marco o, donde todo se desliza junto, el letrero fijo. */
    private fun ComposeUiTest.seVeDonde(nombre: String, lleva: String, cuando: String) {
        fun alto(n: androidx.compose.ui.test.SemanticsNodeInteractionCollection) = n.fetchSemanticsNodes().maxOfOrNull { it.boundsInRoot.height } ?: 0f
        val renglon = alto(onAllNodes(androidx.compose.ui.test.hasContentDescription(nombre) and androidx.compose.ui.test.isSelected()))
        val letrero = alto(onAllNodes(androidx.compose.ui.test.hasText("$nombre: $lleva")))
        assertTrue(renglon >= 30f || letrero >= 14f, "$cuando no se ve «$nombre»: renglón $renglon dp, letrero $letrero dp")
    }

    /** Codex r12 #7, r13 #3: en la hoja completa, al entrar con letra grande y al deslizar hasta el botón en una ventana muy baja. */
    @Test
    fun `siempre se ve donde cae lo que se teclea`() {
        for ((ancho, alto, letra) in listOf(Triple(320, 640, 1.8f), Triple(360, 650, 1.8f), Triple(360, 730, 2f), Triple(411, 860, 2f), Triple(320, 570, 2f), Triple(360, 640, 1f), Triple(740, 360, 1f), Triple(1280, 800, 1f)))
            for (abrir in listOf(true, false)) runDesktopComposeUiTest(ancho, alto) {
                hojaContando(enWindows = false, letra = letra, abrir = abrir)
                seVeDonde("Billetes de $1,000", "0", "al entrar en $ancho x $alto, letra $letra, abrir $abrir,")
            }
        for (alto in listOf(240, 180)) runDesktopComposeUiTest(1280, alto) {
            hojaContando(enWindows = true, letra = 1f)
            onNodeWithContentDescription("Billetes de $100").performScrollTo().performClick()
            onNodeWithText("Usar este total").performScrollTo()
            onNodeWithContentDescription("Tecla 5").performScrollTo().performClick() // en 180 de alto no caben los dos
            waitForIdle()
            seVeDonde("Billetes de $100", "5", "abajo del todo en 1280 x $alto")
        }
    }

    /** Codex r13 #5: con el teclado físico en el botón, cambiar el alto de la ventana lo dejaba sin dueño y lo tecleado se perdía. */
    @Test
    fun `cambiar el tamano de la ventana no pierde el teclado fisico`() = runDesktopComposeUiTest(1280, 800) {
        val alto = mutableStateOf(200)
        val conteo = mutableStateOf(com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo())
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                com.avoqado.pos.designsystem.theme.AvoqadoTheme {
                    androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.height(androidx.compose.ui.unit.Dp(alto.value.toFloat()))) {
                        ContarEfectivo(conteo.value, "", onCambiar = { conteo.value = it(conteo.value) }, onVolver = {}, onUsar = {})
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithContentDescription("Otro importe").performScrollTo().performClick()
        teclas(Key.Tab)
        onNodeWithText("Usar este total").assertIsFocused()
        alto.value = 700
        waitForIdle()
        onNodeWithContentDescription("Billetes de $100").performClick()
        teclas(Key.Two)
        assertEquals(20_000, conteo.value.totalCents)
    }

    /** Codex r13 #2 y #4: el letrero o el total crecían con la cifra, el teclado bajaba y el segundo toque en el 0 escribía 8. */
    @Test
    fun `escribir no mueve el teclado`() {
        for ((ancho, alto, letra) in listOf(Triple(320, 570, 2f), Triple(360, 730, 2f), Triple(360, 640, 1f), Triple(1280, 240, 1f), Triple(1280, 800, 1f))) runDesktopComposeUiTest(ancho, alto) {
            hojaContando(enWindows = false, letra = letra)
            val cero = { onNodeWithContentDescription("Tecla 0") }
            for (nombre in listOf("Billetes de $1,000", "Monedas de $20", "Otro importe")) {
                onNodeWithContentDescription(nombre).performScrollTo().performTouchInput { click() }
                runCatching { cero().performScrollTo() } // sólo se desliza donde todo va junto
                waitForIdle()
                val antes = cero().getUnclippedBoundsInRoot()
                for (cifra in "9999") {
                    onNodeWithContentDescription("Tecla $cifra").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
                    waitForIdle()
                    assertEquals(antes, cero().getUnclippedBoundsInRoot(), "el 0 se movió escribiendo en «$nombre», $ancho x $alto, letra $letra")
                }
            }
        }
    }

    /** Codex r12 #8: con letra grande en una pantalla baja la última fila quedaba recortada: no se podía escribir un cero. */
    @Test
    fun `el teclado siempre cabe completo`() {
        for ((ancho, alto, letra) in listOf(Triple(560, 450, 2f), Triple(600, 400, 2f), Triple(560, 400, 2f), Triple(740, 360, 1f), Triple(740, 360, 1.3f), Triple(1280, 420, 1.8f), Triple(1280, 800, 2f), Triple(360, 640, 1f), Triple(360, 640, 2f))) {
            for (enWindows in listOf(false, true)) runDesktopComposeUiTest(ancho, alto) {
                setContent {
                    CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f, letra), LocalEsEscritorio provides enWindows) {
                        com.avoqado.pos.designsystem.theme.AvoqadoTheme {
                            com.avoqado.pos.cashdrawer.presentation.CloseDrawerSheet(expectedAmountCents = 0, onConfirm = { _, _, _ -> }, onDismiss = {})
                        }
                    }
                }
                waitForIdle()
                onNodeWithText("Contar billetes y monedas").performScrollTo().performTouchInput { click() }
                waitForIdle()
                val aqui = "en $ancho x $alto, letra $letra, WINDOWS $enWindows"
                val seDesliza = androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasScrollAction())
                for (tecla in listOf("Tecla 1", "Tecla 8", "Tecla 0", "Borrar")) {
                    val nodo = onNodeWithContentDescription(tecla)
                    if (seDesliza.matches(nodo.fetchSemanticsNode())) nodo.performScrollTo()
                    val alta = nodo.getBoundsInRoot().let { it.bottom.value - it.top.value }
                    assertTrue(alta >= 30f, "«$tecla» se ve $alta dp $aqui")
                }
            }
        }
    }

    /** Si se deslizó la lista, el renglón en el que se está escribiendo regresa a la vista; también en una ventana muy baja. */
    @Test
    fun `lo que se teclea siempre queda a la vista`() {
        for ((ancho, alto) in listOf(1280 to 140, 1280 to 200, 1280 to 400, 400 to 700)) runDesktopComposeUiTest(ancho, alto) {
            contador(mutableStateOf(com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo()))
            waitForIdle()
            onNodeWithContentDescription("Otro importe").performScrollTo()
            teclas(Key.Seven)
            onNodeWithContentDescription("Billetes de $1,000").assertIsDisplayed().assertTextContains("7")
            repeat(14) { teclas(Key.Enter) }
            onNodeWithContentDescription("Otro importe").assertIsDisplayed().assertIsSelected()
            val usar = onNodeWithText("Usar este total")
            if (alto < 250) usar.performScrollTo() // sólo ahí se desliza con la lista
            usar.assertIsDisplayed()
        }
    }

    private fun ComposeUiTest.hojaDeCaja(abrir: Boolean, enWindows: Boolean, salio: () -> Unit) = setContent {
        CompositionLocalProvider(LocalEsEscritorio provides enWindows) {
            com.avoqado.pos.designsystem.theme.AvoqadoTheme {
                if (abrir) com.avoqado.pos.cashdrawer.presentation.OpenDrawerSheet(onConfirm = { _, _ -> }, imprimir = false, onDismiss = salio, antes = null, revisando = false)
                else com.avoqado.pos.cashdrawer.presentation.CloseDrawerSheet(
                    expectedAmountCents = 0, onConfirm = { _, _, _ -> }, onDismiss = salio, efectivoCobradoCents = 50_000,
                )
            }
        }
    }

    /** En ese punto de la ventana, esté lo que esté ahí. */
    private fun ComposeUiTest.enElPunto(p: Offset, gesto: androidx.compose.ui.test.MouseInjectionScope.() -> Unit) =
        loDeEncima().performMouseInput { moveTo(p); gesto() }
    private fun ComposeUiTest.loDeEncima() = onAllNodes(androidx.compose.ui.test.isRoot()).let { it[it.fetchSemanticsNodes().lastIndex] }

    /** Codex r5 #4, r7 #1 y #2: el segundo clic de «Contar billetes y monedas» sumaba una pieza, o elegía otra y ahí caía lo tecleado. */
    private fun segundoClicAlEntrar(abrir: Boolean) = runDesktopComposeUiTest(1280, 800) {
        hojaDeCaja(abrir, enWindows = true) {}
        for (x in 345..935 step 59) for ((espera, dura) in listOf(160L to 60L, 384L to 240L)) {
            waitForIdle()
            mainClock.advanceTimeBy(700)
            val boton = onNodeWithText("Contar billetes y monedas").performScrollTo().getUnclippedBoundsInRoot()
            val p = Offset(x.toFloat(), (boton.top.value + boton.bottom.value) / 2)
            // Los dos clics van en un solo gesto: entre uno y otro la lista todavía se acomoda, y la prueba esperaría a que acabe.
            enElPunto(p) { press(); release(); advanceEventTime(espera); press(); advanceEventTime(dura); release() }
            waitForIdle()
            mainClock.advanceTimeBy(700)
            teclas(Key.Four)
            onNodeWithText("$4,000.00").assertExists("en x=$x, a los $espera ms y soltando $dura ms después")
            teclas(Key.Backspace, Key.Escape)
        }
    }
    @Test fun `el segundo clic al entrar a contar no cambia nada en Abrir caja`() = segundoClicAlEntrar(abrir = true)
    @Test fun `el segundo clic al entrar a contar no cambia nada en Cerrar caja`() = segundoClicAlEntrar(abrir = false)

    /**
     * Codex r6 #2 y r8 #1: recién entrando, un clic que no es el segundo del que abrió la cuenta sí cuenta. Se perdía, y lo tecleado caía en
     * $1,000: al elegir otro lugar, al entrar con Enter (no hubo clic antes) y al volver a entrar (recordaba el de la vez pasada).
     */
    @Test
    fun `recien entrando a contar solo se ignora el segundo clic del que abrio la cuenta`() = runDesktopComposeUiTest(1280, 800) {
        val conteo = mutableStateOf(com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo())
        val contando = mutableStateOf(false)
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                com.avoqado.pos.designsystem.theme.AvoqadoTheme {
                    // `ya = false`: el medio segundo no se acaba, y todo lo que sigue pasa «recién entrando».
                    val filtro = com.avoqado.pos.designsystem.components.sinElSegundoToque(ya = false, soloAhiMismo = contando.value)
                    Column {
                        if (contando.value) ContarEfectivo(
                            conteo.value, "", onCambiar = { conteo.value = it(conteo.value) }, onVolver = {}, onUsar = {}, modifier = filtro,
                        )
                        else Box(filtro.fillMaxWidth().height(400.dp))
                    }
                }
            }
        }
        fun entrarConElTeclado() {
            contando.value = false
            waitForIdle()
            conteo.value = com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo()
            mainClock.advanceTimeBy(1_000)
            contando.value = true
            waitForIdle()
        }
        repeat(2) { vez ->
            entrarConElTeclado()
            onNodeWithContentDescription("Billetes de $100").performClick()
            waitForIdle()
            teclas(Key.Four)
            assertEquals(40_000, conteo.value.totalCents, "entrada ${vez + 1}")
        }
        entrarConElTeclado()
        repeat(3) { onNodeWithContentDescription("Agregar uno: Billetes de $500").performClick() }
        waitForIdle()
        assertEquals(150_000, conteo.value.totalCents, "tres «+» seguidos son tres")
    }

    /** Codex r9 #1: de prisa, el «+» que cae donde estaba el botón se perdía aunque ya se hubiera contado otro billete: $50 en vez de $70. */
    @Test
    fun `de prisa el segundo billete cuenta aunque caiga donde estaba el boton`() = runDesktopComposeUiTest(1280, 800) {
        hojaDeCaja(abrir = false, enWindows = true) {}
        waitForIdle()
        fun centro(b: androidx.compose.ui.unit.DpRect) = Offset((b.left.value + b.right.value) / 2, (b.top.value + b.bottom.value) / 2)
        val piezas = listOf(1_000, 500, 200, 100, 50, 20)
        onNodeWithText("Contar billetes y monedas").performScrollTo().performClick()
        waitForIdle()
        val mases = piezas.map { centro(onNodeWithContentDescription("Agregar uno: Billetes de $%,d".format(java.util.Locale.US, it)).getUnclippedBoundsInRoot()) }
        teclas(Key.Escape)
        mainClock.advanceTimeBy(700)
        val entrada = Offset(mases[0].x, centro(onNodeWithText("Contar billetes y monedas").performScrollTo().getUnclippedBoundsInRoot()).y)
        val cerca = mases.indexOfFirst { (it - entrada).getDistance() < 48 }
        val otro = mases.indexOfFirst { (it - entrada).getDistance() > 48 }
        assertTrue(cerca >= 0 && otro >= 0, "ningún «+» cae donde estaba el botón: la prueba ya no sirve ($entrada, $mases)")
        enElPunto(entrada) {
            press(); release(); advanceEventTime(224)
            moveTo(mases[otro]); press(); release(); advanceEventTime(200)
            moveTo(mases[cerca]); press(); release()
        }
        waitForIdle()
        onNodeWithText("$%,d.00".format(java.util.Locale.US, piezas[otro] + piezas[cerca])).assertExists("${piezas[otro]} y ${piezas[cerca]}")
    }

    /** Codex r10 #2: al llegar lo ya cobrado crecía el renglón de arriba y el segundo «+» de $50 caía en el de $100. */
    @Test
    fun `lo ya cobrado llega a media cuenta y ningun renglon se mueve`() = runDesktopComposeUiTest(360, 740) {
        val antes = mutableStateOf<com.avoqado.pos.cashdrawer.domain.EfectivoAntesDeAbrir?>(null)
        setContent {
            com.avoqado.pos.designsystem.theme.AvoqadoTheme {
                com.avoqado.pos.cashdrawer.presentation.OpenDrawerSheet(onConfirm = { _, _ -> }, imprimir = false, onDismiss = {}, antes = antes.value, revisando = antes.value == null)
            }
        }
        waitForIdle()
        onNodeWithText("Contar billetes y monedas").performScrollTo().performTouchInput { click() }
        waitForIdle()
        val mas = { onNodeWithContentDescription("Agregar uno: Billetes de $50").getUnclippedBoundsInRoot() }
        val primero = mas()
        antes.value = com.avoqado.pos.cashdrawer.domain.EfectivoAntesDeAbrir(146_100, 1_798_300_000_000, 1_798_330_000_000)
        waitForIdle()
        assertEquals(primero, mas())
    }

    /**
     * Codex r11 #3 y #4: el importe no mueve nada. La barra cambiaba de alto al pasar de $990 a $1,000, y con letra grande el subtotal bajaba de
     * renglón y la hoja crecía: el segundo toque caía en otra pieza.
     */
    @Test
    fun `sumar piezas no mueve ningun boton con ningun ancho ni letra`() {
        for ((ancho, alto, letra) in listOf(Triple(340, 740, 1f), Triple(360, 740, 1f), Triple(380, 740, 1.2f), Triple(1280, 800, 1.4f), Triple(1280, 800, 1.8f), Triple(960, 1000, 1.8f))) {
            runDesktopComposeUiTest(ancho, alto) {
                setContent {
                    CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f, letra)) {
                        com.avoqado.pos.designsystem.theme.AvoqadoTheme {
                            com.avoqado.pos.cashdrawer.presentation.CloseDrawerSheet(expectedAmountCents = 0, onConfirm = { _, _, _ -> }, onDismiss = {})
                        }
                    }
                }
                waitForIdle()
                onNodeWithText("Contar billetes y monedas").performScrollTo().performTouchInput { click() }
                waitForIdle()
                mainClock.advanceTimeBy(700)
                val mas = { onNodeWithContentDescription("Agregar uno: Monedas de $10") }
                mas().performScrollTo()
                val lista = mas().getUnclippedBoundsInRoot()
                val barra = onNodeWithText("Usar este total").getUnclippedBoundsInRoot()
                fun igual(cuando: String) {
                    waitForIdle()
                    assertEquals(lista, mas().getUnclippedBoundsInRoot(), "«+» $cuando en $ancho x $alto, letra $letra")
                    assertEquals(barra.top, onNodeWithText("Usar este total").getUnclippedBoundsInRoot().top, "la barra $cuando en $ancho x $alto, letra $letra")
                }
                mas().performTouchInput { click() }
                igual("con la primera moneda")
                teclas(Key.Backspace, Key.Nine, Key.Nine)
                igual("con $990")
                mas().performTouchInput { click() }
                igual("con $1,000")
                teclas(Key.Backspace, Key.Backspace, Key.Backspace, Key.One, Key.Nine, Key.Nine, Key.Nine)
                igual("con $19,990")
                // El importe más largo se lee completo, nunca cortado.
                onNodeWithContentDescription("Billetes de $1,000").performScrollTo().performTouchInput { click() }
                teclas(Key.Nine, Key.Nine, Key.Nine, Key.Nine)
                assertEquals(barra, onNodeWithText("Usar este total").getUnclippedBoundsInRoot(), "la barra con diez millones en $ancho x $alto, letra $letra")
                val hojas = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                onNodeWithText("$10,018,990.00").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(hojas) }
                // No `hasVisualOverflow`: compara con todo el ancho que le ofrecieron y dice «cortado» aunque quepa.
                hojas.single().let { assertTrue(it.lineCount == 1 && it.multiParagraph.maxIntrinsicWidth <= it.layoutInput.constraints.maxWidth, "el total se corta en $ancho x $alto, letra $letra") }
            }
        }
    }

    /** Codex r7 #3: quitar el aviso con dos toques fuera caía en «Cancelar» y tiraba lo contado; en WINDOWS, con dos Esc. */
    private fun quitarElAviso(enWindows: Boolean) = runDesktopComposeUiTest(1280, 800) {
        var salidas = 0
        hojaDeCaja(abrir = false, enWindows) { salidas++ }
        waitForIdle()
        onNodeWithText("Contar billetes y monedas").performScrollTo().performClick()
        waitForIdle()
        mainClock.advanceTimeBy(700)
        onNodeWithContentDescription("Agregar uno: Billetes de $500").performClick()
        onNodeWithText("Usar este total").performClick()
        waitForIdle()
        mainClock.advanceTimeBy(700)
        val cerrar = hasText("Cerrar caja") and androidx.compose.ui.test.hasClickAction()
        val abajo = (if (enWindows) onNode(cerrar) else onNodeWithText("Cancelar")).performScrollTo().getUnclippedBoundsInRoot()
        onNode(cerrar).performClick()
        waitForIdle()
        mainClock.advanceTimeBy(700)
        val aviso = com.avoqado.pos.cashdrawer.data.ConteoSospechoso.CERRAR_ASI
        onNodeWithText(aviso).assertExists()
        val p = Offset(640f, (abajo.top.value + abajo.bottom.value) / 2)
        mainClock.autoAdvance = false
        repeat(2) {
            if (enWindows) loDeEncima().performKeyInput { pressKey(Key.Escape) } else enElPunto(p) { press(); release() }
            mainClock.advanceTimeBy(160)
        }
        mainClock.advanceTimeBy(700)
        mainClock.autoAdvance = true
        waitForIdle()
        onNodeWithText(aviso).assertDoesNotExist()
        assertEquals(0, salidas, "el segundo tiró lo contado")
        onNodeWithText("Editar").assertExists()
    }
    @Test fun `quitar el aviso con dos toques fuera no tira lo contado en Android`() = quitarElAviso(enWindows = false)
    @Test fun `quitar el aviso con dos Esc no tira lo contado en Windows`() = quitarElAviso(enWindows = true)

    /** Codex r6 #1: el segundo clic de «Usar este total» apagaba el fondo para mañana, y con él el aviso de conteo sospechoso. */
    @Test
    fun `el segundo clic de Usar este total o de Esc no cambia nada de la hoja`() = runDesktopComposeUiTest(1280, 800) {
        var salidas = 0
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    com.avoqado.pos.cashdrawer.presentation.CloseDrawerSheet(
                        expectedAmountCents = 0, onConfirm = { _, _, _ -> }, onDismiss = { salidas++ },
                        preferencias = com.avoqado.pos.cashdrawer.data.PreferenciasDelCierre(prendido = true, fondoCents = 50_000),
                    )
                }
            }
        }
        waitForIdle()
        onNodeWithText("Contar billetes y monedas").performScrollTo().performClick()
        waitForIdle()
        mainClock.advanceTimeBy(700)
        onNodeWithContentDescription("Agregar uno: Billetes de $500").performClick()
        waitForIdle()
        mainClock.autoAdvance = false
        onNodeWithText("Usar este total").performClick()
        mainClock.advanceTimeBy(150)
        onNode(androidx.compose.ui.test.isToggleable()).assertIsOn().performClick()
        mainClock.advanceTimeBy(700)
        onNode(androidx.compose.ui.test.isToggleable()).assertIsOn()
        onNodeWithText("Editar").performClick()
        mainClock.advanceTimeBy(1_000)
        loDeEncima().performKeyInput { pressKey(Key.Escape) }
        mainClock.advanceTimeBy(150)
        onNodeWithText("Conteo real ($)").performKeyInput { pressKey(Key.Escape) }
        mainClock.advanceTimeBy(700)
        assertEquals(0, salidas, "el segundo Esc tiró lo contado")
        onNodeWithText("Conteo real ($)").assertExists()
    }

    /** Codex r5 #5: en una ventana baja el segundo clic de «Usar este total» caía en la X y tiraba lo contado. */
    @Test
    fun `el segundo clic de Usar este total no cierra con la X`() = runDesktopComposeUiTest(1280, 800) {
        var salidas = 0
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    com.avoqado.pos.cashdrawer.presentation.OpenDrawerSheet(onConfirm = { _, _ -> }, imprimir = false, onDismiss = { salidas++ }, antes = null, revisando = false)
                }
            }
        }
        waitForIdle()
        onNodeWithText("Contar billetes y monedas").performClick()
        waitForIdle()
        mainClock.advanceTimeBy(700)
        onNodeWithContentDescription("Agregar uno: Billetes de $500").performClick()
        waitForIdle()
        mainClock.autoAdvance = false
        onNodeWithText("Usar este total").performClick()
        mainClock.advanceTimeBy(150)
        onNodeWithContentDescription("Cerrar").performClick()
        mainClock.advanceTimeBy(700)
        mainClock.autoAdvance = true
        waitForIdle()
        assertEquals(0, salidas, "la X tiró lo contado")
        onNodeWithContentDescription("Cerrar").performClick()
        waitForIdle()
        assertEquals(1, salidas)
    }

    /** Codex r3 #6: cuatro cifras con la letra al 130 %. */
    @Test
    fun `cuatro cifras caben en la cantidad con letra grande`() = runDesktopComposeUiTest(320, 640) {
        val moneda = com.avoqado.pos.cashdrawer.data.PiezaDeEfectivo.BILLETE_1000
        contador(mutableStateOf(com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo().con(moneda, 1234)), letra = 1.3f)
        waitForIdle()
        val medidas = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        val campo = onNodeWithContentDescription("Billetes de $1,000")
        campo.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(medidas) }
        val ancho = campo.getUnclippedBoundsInRoot().let { it.right.value - it.left.value } - 8f // el aire de los lados
        assertTrue(medidas.single().multiParagraph.maxIntrinsicWidth <= ancho, "1234 mide ${medidas.single().multiParagraph.maxIntrinsicWidth} y caben $ancho")
    }
}
