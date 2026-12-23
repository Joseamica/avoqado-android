package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.kiosk.domain.KioskContent
import com.avoqado.pos.kiosk.domain.KioskPack
import com.avoqado.pos.kiosk.presentation.LocalKioskApretado
import com.avoqado.pos.kiosk.presentation.Offer
import com.avoqado.pos.kiosk.presentation.PAQUETES_DEL_KIOSCO
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * La tienda del kiosco (founder, 1-dic): «se ve enorme en pantalla grande o chica… tienen que scrollear para ver los paquetes»
 * y «los botones de elige paquete y cancelar mejor posicionados». En las caras de la D3 (962×601 y 1280×720 dp) y en una de
 * 1920×1080, con 4 y con 6 paquetes de descripción larga, se ven todos sin desplazarse, y «Cancelar» y «Comprar …» quedan
 * en UN renglón centrado que no ocupa todo el ancho. Se arma como `KioskScreen`: el corte de apretado y el pie de 20 dp.
 */
@OptIn(ExperimentalTestApi::class)
class PaquetesDelKioscoEnLaEscenaTest {
    private val folder = Files.createTempDirectory("paquetes-del-kiosco")
    private val context = ContextoDeEscritorio(folder)
    @AfterTest fun cleanup() { folder.toFile().deleteRecursively() }

    private val nombres = listOf("5 clases de yoga", "Mensual ilimitado", "Combo 10 (yoga y lagree)", "Premium 20", "Pase de 3 días", "Anual sin límite")
    private val precios = listOf(180_000, 209_950, 330_000, 590_000, 45_000, 4_500_000)
    private val vigencias = listOf(60, 30, 90, 120, 3, 365)
    private val detalle = "Clases en grupo de cualquier disciplina, de lunes a domingo, con tapete incluido y regaderas"

    /** Codex código r7 #40: nombres largos que sólo se distinguen al final (el recorte escondía justo eso). */
    private val largos = listOf("Norte", "Sur", "Centro", "Poniente", "Oriente", "Aeropuerto").map {
        "Paquete mensual ilimitado de yoga, lagree y pesas en la sede $it"
    }

    private fun paquetes(n: Int, nombresDe: List<String> = nombres) = List(n) { i -> KioskPack("p$i", nombresDe[i], precios[i], detalle, vigencias[i]) }

    private fun sinDesplazar(ancho: Int, alto: Int, n: Int, nombresDe: List<String> = nombres) = runDesktopComposeUiTest(ancho, alto) {
        // El elegido enseña su detalle completo (Codex r3 #39): el caso más alto.
        escena(ancho, alto, KioskContent.Offer(customerName = "", packs = paquetes(n, nombresDe), selectedId = "p1"))
        val lista = onNodeWithTag(PAQUETES_DEL_KIOSCO).fetchSemanticsNode()
        val desplazable = lista.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.maxValue?.invoke() ?: 0f
        assertEquals(0f, desplazable, "en ${ancho}×$alto con $n paquetes hay que desplazarse")
        // Cada nombre se lee ENTERO (Codex r7 #40): a la vista y sin «…» ni renglones de más escondidos.
        paquetes(n, nombresDe).forEach { completo(it.name) }
        botones(ancho, alto, "Comprar ${nombresDe[1]}")
    }

    /**
     * Codex r8 (#40): el SERVIDOR no limita el largo del nombre. Con ~200 letras, «Comprar …» conserva su alto (2 renglones
     * con «…»), el nombre entero se lee en su tarjeta y la lista sigue a la vista; si no cabe, se desliza.
     */
    private fun nombreLarguisimo(ancho: Int, alto: Int) = runDesktopComposeUiTest(ancho, alto) {
        val nombre = "Paquete mensual ilimitado de yoga, lagree, pesas, spinning y barre en todas las sedes, con regaderas, " +
            "toallas, casillero propio, invitada gratis el primer sábado del mes y clase privada de bienvenida"
        val conLargo = nombres.toMutableList().also { it[1] = nombre }
        escena(ancho, alto, KioskContent.Offer(customerName = "", packs = paquetes(4, conLargo), selectedId = "p1"))
        completo(nombre)
        val comprar = botones(ancho, alto, "Comprar $nombre")
        assertEquals(60f, comprar.bottom.value - comprar.top.value, 0.5f, "«Comprar …» creció en ${ancho}×$alto")
        val lista = onNodeWithTag(PAQUETES_DEL_KIOSCO).getUnclippedBoundsInRoot()
        assertTrue(lista.bottom.value - lista.top.value >= alto / 2f, "la lista se quedó sin espacio en ${ancho}×$alto")
    }

    private fun androidx.compose.ui.test.ComposeUiTest.escena(ancho: Int, alto: Int, oferta: KioskContent.Offer) {
        setContent {
            // Como las superficies reales (PantallaDelClienteEnLaEscenaTest): el tema lee el contexto de Android.
            CompositionLocalProvider(
                LocalContext provides context,
                LocalConfiguration provides context.resources.configuration,
                LocalView provides View(context),
                LocalDensity provides Density(1f),
            ) {
                AvoqadoTheme(darkTheme = false) {
                    Column(Modifier.size(ancho.dp, alto.dp)) {
                        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                            CompositionLocalProvider(LocalKioskApretado provides (maxHeight < 640.dp)) {
                                Offer(oferta, onToggle = {}, onBuy = {}, onBack = {})
                            }
                        }
                        Spacer(Modifier.height(20.dp)) // el pie «Powered by»
                    }
                }
            }
        }
    }

    /** «Cancelar» y «Comprar …» a la vista, en un renglón centrado de no más de 900 dp. Devuelve el de comprar. */
    private fun androidx.compose.ui.test.ComposeUiTest.botones(ancho: Int, alto: Int, elegido: String): androidx.compose.ui.unit.DpRect {
        val cancelar = onNodeWithText("Cancelar").assertIsDisplayed().getUnclippedBoundsInRoot()
        val comprar = onNodeWithText(elegido).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(cancelar.bottom.value <= alto - 20 && comprar.bottom.value <= alto - 20, "los botones quedan fuera en ${ancho}×$alto")
        // En el mismo renglón que «Cancelar», centrado.
        val mitad = { r: androidx.compose.ui.unit.DpRect -> (r.top.value + r.bottom.value) / 2 }
        assertTrue(abs(mitad(cancelar) - mitad(comprar)) <= 1f, "«Cancelar» y «Comprar» no van en el mismo renglón en ${ancho}×$alto")
        assertTrue(cancelar.right <= comprar.left, "«Cancelar» no va a la izquierda en ${ancho}×$alto")
        assertTrue(comprar.right - comprar.left > cancelar.right - cancelar.left, "«Comprar» no es el principal en ${ancho}×$alto")
        val renglon = comprar.right.value - cancelar.left.value
        assertTrue(renglon <= 900f, "el renglón mide $renglon dp en ${ancho}×$alto")
        val centro = (cancelar.left.value + comprar.right.value) / 2
        assertTrue(abs(centro - ancho / 2f) <= 2f, "el renglón no va centrado en ${ancho}×$alto")
        return comprar
    }

    /**
     * El texto de [texto] (el nodo de texto, no su tarjeta) está a la vista, no termina en «…» y cabe a lo alto (con un punto de
     * tolerancia). El ancho no se revisa: con anchos fraccionarios (2/3 de un renglón) Compose lo marca desbordado sin estarlo.
     */
    private fun androidx.compose.ui.test.ComposeUiTest.completo(texto: String) {
        val nodo = onNodeWithText(texto, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
        val dibujos = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        nodo.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action?.invoke(dibujos)
        val dibujo = dibujos.single()
        assertTrue(!dibujo.isLineEllipsized(dibujo.lineCount - 1), "«$texto» termina en «…»")
        assertTrue(dibujo.multiParagraph.height - dibujo.size.height <= 1f, "«$texto» se corta a lo alto")
    }

    @Test fun `cara chica de la D3 962x601 - 4 paquetes sin desplazar`() = sinDesplazar(962, 601, 4)
    @Test fun `cara chica de la D3 962x601 - 6 paquetes sin desplazar`() = sinDesplazar(962, 601, 6)
    @Test fun `cara grande de la D3 1280x720 - 4 paquetes sin desplazar`() = sinDesplazar(1280, 720, 4)
    @Test fun `cara grande de la D3 1280x720 - 6 paquetes sin desplazar`() = sinDesplazar(1280, 720, 6)
    @Test fun `pantalla de 1920x1080 - 4 paquetes sin desplazar`() = sinDesplazar(1920, 1080, 4)
    @Test fun `pantalla de 1920x1080 - 6 paquetes sin desplazar`() = sinDesplazar(1920, 1080, 6)

    // Codex código r7 #40: nombres largos que sólo se distinguen al final, enteros en las dos caras y en «Comprar …».
    @Test fun `cara chica de la D3 - 4 nombres largos enteros sin desplazar`() = sinDesplazar(962, 601, 4, largos)
    @Test fun `cara chica de la D3 - 6 nombres largos enteros sin desplazar`() = sinDesplazar(962, 601, 6, largos)
    @Test fun `cara grande de la D3 - 4 nombres largos enteros sin desplazar`() = sinDesplazar(1280, 720, 4, largos)
    @Test fun `cara grande de la D3 - 6 nombres largos enteros sin desplazar`() = sinDesplazar(1280, 720, 6, largos)
    @Test fun `pantalla de 1920x1080 - 6 nombres largos enteros sin desplazar`() = sinDesplazar(1920, 1080, 6, largos)

    // Codex r8 (#40): un nombre de ~200 letras no se come la lista ni los botones.
    @Test fun `cara chica de la D3 - nombre de 200 letras`() = nombreLarguisimo(962, 601)
    @Test fun `cara grande de la D3 - nombre de 200 letras`() = nombreLarguisimo(1280, 720)
}
