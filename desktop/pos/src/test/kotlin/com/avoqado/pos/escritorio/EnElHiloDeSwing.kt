package com.avoqado.pos.escritorio

import javax.swing.SwingUtilities
import org.junit.rules.TestRule
import org.junit.runners.model.Statement

/**
 * La prueba entera corre en el hilo de Swing, como la ventana de la caja: `@get:Rule val enSwing = enElHiloDeSwing`.
 *
 * Compose avisa en ese hilo cada cambio de estado. Si la prueba corre en otro, los dos compiten: cuando Swing toma el cambio
 * primero y se tarda, el `Snapshot.sendApplyNotifications()` de la prueba vuelve sin hacer nada y el cuadro se pinta viejo.
 */
val enElHiloDeSwing = TestRule { base, _ ->
    object : Statement() {
        override fun evaluate() {
            var error: Throwable? = null
            SwingUtilities.invokeAndWait { try { base.evaluate() } catch (e: Throwable) { error = e } }
            error?.let { throw it }
        }
    }
}
