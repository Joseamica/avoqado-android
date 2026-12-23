package com.avoqado.pos.bloqueo

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.escritorio.configuracionDeAndroid
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bloqueo de pantalla con PIN (hz:5e806e4b), Codex bloqueo r2: «Cerrar sesión» siempre a la vista, también en una ventana chica de
 * WINDOWS (founder, «A, en reposo»). El teclado y los avisos se desplazan; el botón no.
 */
@OptIn(ExperimentalTestApi::class)
class PantallaDelCandadoChicaTest {
    private val folder = Files.createTempDirectory("pantalla-del-candado-chica")
    private val context = ContextoDeEscritorio(folder)
    @AfterTest fun cleanup() { folder.toFile().deleteRecursively() }

    @Composable private fun escena(ancho: Dp, alto: Dp, content: @Composable () -> Unit) {
        CompositionLocalProvider(
            LocalContext provides context, LocalConfiguration provides configuracionDeAndroid(ancho, alto, 1f),
            LocalView provides View(context), LocalEsEscritorio provides true,
        ) { AvoqadoTheme(darkTheme = false, content = content) }
    }

    private fun ComposeUiTest.candado(ancho: Dp, alto: Dp, avisoDeComanda: String? = null) = setContent {
        escena(ancho, alto) {
            Box(Modifier.requiredSize(ancho, alto)) {
                PantallaDelCandado(
                    estado = EstadoDelCandado(armado = Armado.ARMADO, tapada = true, nombre = "Ana López"),
                    encabezado = "Pantalla bloqueada · Local",
                    avisoDeSesion = null,
                    onEntrar = { _, _ -> },
                    onCerrarSesion = {},
                    onCerrarAviso = {},
                    avisoDeComanda = avisoDeComanda,
                )
            }
        }
    }

    /** QA D3 (D3, 1-dic): el teclado cabe entero —«Entrar» y «Ahora está a nombre de…» completos— con «Cerrar sesión» fijo abajo. */
    private fun ComposeUiTest.cabeEntero() {
        val cerrar = onNodeWithText("Cerrar sesión").assertIsDisplayed().getBoundsInRoot()
        val entrar = onNodeWithText("Entrar").assertIsDisplayed().getBoundsInRoot()
        val nombre = onNodeWithText("Ahora está a nombre de Ana López").assertIsDisplayed().getBoundsInRoot()
        assertTrue(entrar.bottom <= cerrar.top, "«Entrar» no sale cortado: ${entrar.bottom} > ${cerrar.top}")
        assertTrue(nombre.bottom <= cerrar.top, "«Ahora está a nombre de…» se ve: ${nombre.bottom} > ${cerrar.top}")
    }

    @Test fun `en una ventana chica Cerrar sesion se ve sin desplazarse`() = runComposeUiTest {
        candado(480.dp, 360.dp)
        onNodeWithText("Cerrar sesión").assertIsDisplayed()
    }

    /** La escena de la prueba, del tamaño de la pantalla (densidad 1: un px de la escena = un dp). */
    private fun enPantalla(ancho: Int, alto: Int) = runDesktopComposeUiTest(ancho, alto) { candado(ancho.dp, alto.dp); cabeEntero() }

    // La HDMI de la D3: 1280×800 px a densidad 1.5 (las teclas de 56 dp medían ~82 px en la captura del QA) = 853×533 dp.
    @Test fun `en la HDMI de la D3 de 1280x800 cabe entero`() = enPantalla(853, 533)

    @Test fun `en la HDMI de la D3 vertical 800x1280 cabe entero`() = enPantalla(533, 853)

    @Test fun `en 1280x800 cabe entero`() = enPantalla(1280, 800)

    @Test fun `en 800x1280 cabe entero`() = enPantalla(800, 1280)

    /**
     * hz:a5bfc2b4:D1: con la caja bloqueada se dice qué comanda no salió. El aviso más largo que puede salir (más de seis folios y otra franja) no
     * empuja ni tapa el teclado, tampoco en un teléfono (360×668: uno de 740 de alto con sus barras), y se lee completo.
     */
    @Test fun `con una comanda que no salio el aviso y el teclado caben enteros`() {
        val aviso = "Las comandas de los pedidos WMWM2, W8MMW, WMMW8, W4MWM, WWMM9 y 5 más no salieron en esta caja: prepáralas o avísale a quien " +
            "las prepara (1 de 2)"
        for ((ancho, alto) in listOf(360 to 668, 412 to 915, 1340 to 800, 853 to 533, 533 to 853, 1280 to 800)) runDesktopComposeUiTest(ancho, alto) {
            candado(ancho.dp, alto.dp, aviso)
            val franja = onNodeWithText(aviso).assertIsDisplayed()
            val medido = mutableListOf<TextLayoutResult>()
            franja.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(medido) }
            assertTrue(!medido.single().hasVisualOverflow, "$ancho×$alto: los folios completos")
            assertTrue(franja.getBoundsInRoot().bottom <= onNodeWithText("Escribe tu PIN").getBoundsInRoot().top, "$ancho×$alto: no tapa nada")
            assertTrue(onNodeWithText("1").getBoundsInRoot().top >= franja.getBoundsInRoot().bottom, "$ancho×$alto: no tapa el teclado")
            cabeEntero()
            for (boton in listOf("Entendido", "Reimprimir")) onNodeWithText(boton).assertDoesNotExist()
        }
        // El aviso toma el lugar del candadito y de la frase: las teclas casi no se mueven (encima de ellos bajarían media franja).
        fun ComposeUiTest.teclas() = onNodeWithText("1").getBoundsInRoot().top
        var sinAviso = 0.dp
        runDesktopComposeUiTest(360, 668) { candado(360.dp, 668.dp); sinAviso = teclas() }
        runDesktopComposeUiTest(360, 668) {
            candado(360.dp, 668.dp, aviso)
            val franja = onNodeWithText(aviso).getBoundsInRoot()
            assertTrue(teclas() - sinAviso <= (franja.bottom - franja.top) / 4, "las teclas bajaron ${teclas() - sinAviso}")
        }
    }

    @Test fun `en una ventana apaisada baja y angosta las teclas caben completas`() = runDesktopComposeUiTest(400, 300) {
        // Codex bloqueo r4: con dos columnas el teclado recibía media ventana y la tercera tecla se encogía. Sin ancho para el teclado,
        // una columna que se desplaza, como antes.
        candado(400.dp, 300.dp)
        val tres = onNodeWithText("3").getBoundsInRoot()
        assertTrue(tres.width >= 55.dp, "La tecla 3 completa: ${tres.width}")
        assertTrue(tres.right <= 400.dp, "La tecla 3 dentro de la ventana: ${tres.right}")
    }
}
