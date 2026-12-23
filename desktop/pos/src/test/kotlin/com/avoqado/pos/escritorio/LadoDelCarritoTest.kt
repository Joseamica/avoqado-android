package com.avoqado.pos.escritorio

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.LayoutDirection
import com.avoqado.pos.pos.presentation.FilaConElCarrito
import com.avoqado.pos.settings.domain.AjustesDelAparato
import com.avoqado.pos.settings.domain.LocalAjustesDelAparato
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Ajustes › Lado del carrito: la fila de Cobrar y de la mesa pone el carrito donde se eligió, sin voltear lo de adentro. */
@OptIn(ExperimentalTestApi::class)
class LadoDelCarritoTest {
    private var direccionAdentro: LayoutDirection? = null

    @Composable
    private fun Fila(izquierda: Boolean, pantalla: LayoutDirection) {
        CompositionLocalProvider(
            LocalLayoutDirection provides pantalla,
            LocalAjustesDelAparato provides AjustesDelAparato(carritoALaIzquierda = izquierda),
        ) {
            FilaConElCarrito(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxSize().testTag("entrada")) { direccionAdentro = LocalLayoutDirection.current }
                Box(Modifier.weight(1f).fillMaxSize().testTag("carrito"))
            }
        }
    }

    private fun ComposeUiTest.izquierdaDe(tag: String) = onNodeWithTag(tag).getBoundsInRoot().left

    @Test fun `derecha (default) es como hoy`() = runComposeUiTest {
        setContent { Fila(izquierda = false, pantalla = LayoutDirection.Ltr) }
        assertTrue(izquierdaDe("carrito") > izquierdaDe("entrada"))
        assertEquals(LayoutDirection.Ltr, direccionAdentro)
    }

    @Test fun `izquierda pone el carrito a la izquierda y lo de adentro no se voltea`() = runComposeUiTest {
        setContent { Fila(izquierda = true, pantalla = LayoutDirection.Ltr) }
        assertTrue(izquierdaDe("carrito") < izquierdaDe("entrada"))
        assertEquals(LayoutDirection.Ltr, direccionAdentro)
    }

    @Test fun `en un aparato de derecha a izquierda, izquierda sigue siendo izquierda`() = runComposeUiTest {
        setContent { Fila(izquierda = true, pantalla = LayoutDirection.Rtl) }
        assertTrue(izquierdaDe("carrito") < izquierdaDe("entrada"))
        assertEquals(LayoutDirection.Rtl, direccionAdentro)
    }

    @Test fun `en un aparato de derecha a izquierda, derecha es derecha`() = runComposeUiTest {
        setContent { Fila(izquierda = false, pantalla = LayoutDirection.Rtl) }
        assertTrue(izquierdaDe("carrito") > izquierdaDe("entrada"), "el lado es físico, como dice el ajuste")
        assertEquals(LayoutDirection.Rtl, direccionAdentro)
    }
}
