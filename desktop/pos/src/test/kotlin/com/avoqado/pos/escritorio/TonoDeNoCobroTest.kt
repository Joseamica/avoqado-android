package com.avoqado.pos.escritorio

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import com.avoqado.pos.payment.presentation.LocalTonoDeNoCobro
import com.avoqado.pos.payment.presentation.TonoDeNoCobro
import com.avoqado.pos.payment.presentation.rememberTonoSonado
import kotlin.test.Test
import kotlin.test.assertEquals

/** Ajustes › Sonidos: el tono suena cuando el aviso rojo APARECE, una vez; uno nuevo vuelve a sonar (founder, 13-dic, dirección A). */
@OptIn(ExperimentalTestApi::class)
class TonoDeNoCobroTest {
    @Test fun `suena al aparecer, no al redibujar ni al acomodar, y otra vez tras quitarse`() = runComposeUiTest {
        var tonos = 0
        var aviso by mutableStateOf<String?>(null)
        var ancho by mutableStateOf(true)
        setContent {
            CompositionLocalProvider(LocalTonoDeNoCobro provides { tonos++ }) {
                TonoDeNoCobro(aviso)
                // El aviso cambia de lugar con el ancho (como PagosDelCobro): el tono vive arriba y no se entera.
                if (ancho) Column { Text(aviso.orEmpty()) } else Text(aviso.orEmpty())
            }
        }
        waitForIdle()
        assertEquals(0, tonos, "sin aviso no suena")
        aviso = "Tarjeta rechazada"; waitForIdle()
        assertEquals(1, tonos, "al aparecer")
        ancho = false; waitForIdle()
        assertEquals(1, tonos, "acomodar la pantalla no suena")
        aviso = null; waitForIdle()
        aviso = "Tarjeta rechazada"; waitForIdle()
        assertEquals(2, tonos, "tras «Reintentar» el mismo texto vuelve a sonar")
        aviso = "Fondos insuficientes"; waitForIdle()
        assertEquals(3, tonos, "otro aviso suena")
    }

    @Test fun `una hoja que tapa el aviso y se cierra no lo repite, y lo que aparece tapado suena al destaparse`() = runComposeUiTest {
        var tonos = 0
        var aviso by mutableStateOf<String?>("Tarjeta rechazada")
        var hoja by mutableStateOf(false)
        setContent {
            CompositionLocalProvider(LocalTonoDeNoCobro provides { tonos++ }) {
                // Como PaymentFlowScreen: la memoria arriba; la hoja de saldo reemplaza la pantalla con el tono adentro.
                val sonada = rememberTonoSonado(aviso)
                if (!hoja) TonoDeNoCobro(aviso, sonada)
            }
        }
        waitForIdle()
        assertEquals(1, tonos)
        hoja = true; waitForIdle()
        hoja = false; waitForIdle()
        assertEquals(1, tonos, "cerrar la hoja no repite el tono")
        hoja = true; waitForIdle()
        aviso = null; waitForIdle()
        aviso = "Fondos insuficientes"; waitForIdle()
        assertEquals(1, tonos, "tapado no suena")
        hoja = false; waitForIdle()
        assertEquals(2, tonos, "suena cuando se ve")
    }
}
