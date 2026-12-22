package android.view

import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.escritorio.bitacoraDe
import java.awt.EventQueue
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * hz:a5bfc2b4:D1 · En WINDOWS, con `keepScreenOn` la PC y su pantalla no se duermen (SetThreadExecutionState).
 * En el paquete de Android a propósito: usa el constructor de paquete (si es Windows, y un Windows falso).
 */
class ViewTest {
    private val contexto = ContextoDeEscritorio(Files.createTempDirectory("vista"))

    /** Lo que se le pidió a Windows, y si fue desde el hilo de la ventana. */
    private val pedido = CopyOnWriteArrayList<Pair<Int, Boolean>>()

    private fun vista(enWindows: Boolean = true, contesta: () -> Int = { ES_CONTINUOUS }) =
        View(contexto, enWindows) { estado -> pedido += estado to EventQueue.isDispatchThread(); contesta() }

    /** Espera a que el hilo de la ventana termine lo que ya se le encargó. */
    private fun esperar() = EventQueue.invokeAndWait { }

    @Test fun `en Windows pide al prender y suelta al apagar, una vez cada una y siempre desde el hilo de la ventana`() {
        val vista = vista()
        vista.keepScreenOn = false
        vista.keepScreenOn = true
        vista.keepScreenOn = true
        assertTrue(vista.keepScreenOn)
        vista.keepScreenOn = false
        vista.keepScreenOn = false
        assertFalse(vista.keepScreenOn)
        esperar()
        assertEquals(listOf(ES_CONTINUOUS or ES_SYSTEM_REQUIRED or ES_DISPLAY_REQUIRED to true, ES_CONTINUOUS to true), pedido.toList())
    }

    @Test fun `un Error de JNA no sale, queda en el log y la caja sigue`() {
        val vista = vista { throw UnsatisfiedLinkError("jnidispatch") }
        val (_, log) = bitacoraDe { vista.keepScreenOn = true; esperar() }
        assertTrue("W/Pantalla: " in log && "UnsatisfiedLinkError: jnidispatch" in log, log)
        assertTrue(vista.keepScreenOn)
        vista.keepScreenOn = false
        esperar()
        assertEquals(2, pedido.size, "al apagar también se intenta soltar")
    }

    @Test fun `si Windows contesta que no, queda en el log`() {
        val (_, log) = bitacoraDe { vista { 0 }.keepScreenOn = true; esperar() }
        assertTrue("W/Pantalla: " in log, log)
        val (_, sinFalla) = bitacoraDe { vista().keepScreenOn = true; esperar() }
        assertFalse("Pantalla" in sinFalla, sinFalla)
    }

    @Test fun `fuera de Windows no pide nada, y la vista de produccion no toca la biblioteca de Windows`() {
        val vista = vista(enWindows = false)
        vista.keepScreenOn = true
        esperar()
        assertTrue(vista.keepScreenOn)
        assertEquals(emptyList(), pedido.toList())
        // La de `LocalView`: si se saltara la pregunta, aquí tronaría al cargar kernel32 y quedaría en el log.
        val (_, log) = bitacoraDe { View(contexto).keepScreenOn = true; esperar() }
        assertFalse("Pantalla" in log, log)
    }

    /** Los valores de winbase.h, escritos aquí a propósito: los de JNA son los que se prueban. */
    private companion object {
        const val ES_CONTINUOUS = Int.MIN_VALUE // 0x80000000
        const val ES_SYSTEM_REQUIRED = 1
        const val ES_DISPLAY_REQUIRED = 2
    }
}
