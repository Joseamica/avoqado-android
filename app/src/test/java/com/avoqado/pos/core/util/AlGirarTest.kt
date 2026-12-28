package com.avoqado.pos.core.util

import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

private var contenido: @Composable () -> Unit = {}

class PantallaQueGira : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { contenido() }
    }
}

/** hz:254955fc:D1: lo tecleado aguanta el giro, y no pasa a otro cobro ni sobrevive a la app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AlGirarTest {
    private var abierta by mutableStateOf(true)
    private var cobro by mutableStateOf("A")
    private lateinit var tecleado: MutableState<String>

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun abrir() = Robolectric.buildActivity(PantallaQueGira::class.java).also {
        contenido = { if (abierta) tecleado = rememberAlGirar(cobro) { mutableStateOf("") } }
        it.setup(); idle()
    }

    @Test fun `aguanta el giro`() {
        val pantalla = abrir()
        tecleado.value = "500"
        pantalla.recreate(); idle()
        assertEquals("500", tecleado.value)
    }

    @Test fun `al cerrar la hoja o cambiar de cobro empieza vacio`() {
        abrir()
        tecleado.value = "500"
        abierta = false; idle(); abierta = true; idle()
        assertEquals("", tecleado.value)
        tecleado.value = "20"
        cobro = "B"; idle()
        assertEquals("", tecleado.value)
    }

    @Test fun `si Android mata la app no se restaura en otro cobro`() {
        val antes = abrir()
        tecleado.value = "500"
        val guardado = Bundle().also { antes.saveInstanceState(it) }
        Robolectric.buildActivity(PantallaQueGira::class.java).setup(guardado); idle()
        assertEquals("", tecleado.value)
    }
}
