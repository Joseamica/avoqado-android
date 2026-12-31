package com.avoqado.pos

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.ComposeTestRule

/**
 * Lleva el nodo a la vista en 5 intentos, y quien la usa revisa que se vea. `performScrollTo` (Compose 1.7.8) repite mientras falte distancia sin
 * mirar si avanzó: si lo que se desplaza mide 0 dp no termina nunca y llena la memoria (hz:2eb4740a:D14).
 */
internal fun ComposeTestRule.llegaA(nodo: SemanticsNodeInteraction): SemanticsNodeInteraction {
    repeat(5) {
        val este = nodo.fetchSemanticsNode()
        val zona = generateSequence(este.parent) { it.parent }.firstOrNull { SemanticsActions.ScrollBy in it.config } ?: return nodo
        val arriba = este.positionInRoot.y - zona.boundsInRoot.top
        val abajo = este.positionInRoot.y + este.size.height - zona.boundsInRoot.bottom
        val falta = if (arriba < 0) arriba else if (abajo > 0) abajo else return nodo
        runOnIdle { zona.config[SemanticsActions.ScrollBy].action?.invoke(0f, falta) }
        waitForIdle()
    }
    return nodo
}
