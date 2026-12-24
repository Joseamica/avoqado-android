package com.avoqado.pos.escritorio

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.escritorio.Bitacora
import com.avoqado.escritorio.Escritorio
import com.avoqado.escritorio.configuracionDeAndroid
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.reservations.presentation.create.CreateReservationViewModel
import com.avoqado.pos.reservations.presentation.create.components.CustomerQuickCreateSheet
import java.nio.file.Files
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * hz:94a235df:D13: en WINDOWS la ventana de «Crear cliente» de una reserva mide lo que su tarjeta, así que tocar fuera y Esc los atiende
 * la ventana y no el fondo que prueba ANDROID (`CrearClienteDeReservaGuardandoTest`).
 */
@OptIn(ExperimentalTestApi::class)
class CrearClienteDeReservaEnLaEscenaTest {
    @BeforeTest fun inyectorPropio() {
        val carpeta = Files.createTempDirectory("crear-cliente-reserva")
        Bitacora.iniciar(carpeta)
        val actividad = ActividadDeEscritorio(carpeta)
        Escritorio.instalar(actividad, Inyector.crear(actividad))
    }

    @Test fun `la ventana no se cierra mientras guarda y despues si`() = runDesktopComposeUiTest(1280, 800) {
        val vm = Escritorio.crearViewModel(CreateReservationViewModel::class.java, SavedStateHandle())
        // Aquí no hay servidor que tarde: la bandera se prende a mano.
        @Suppress("UNCHECKED_CAST")
        val guardando = CreateReservationViewModel::class.java.getDeclaredField("_isCreatingCustomer").apply { isAccessible = true }
            .get(vm) as MutableStateFlow<Boolean>
        var cierres = 0
        setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides RaizDeEscritorio,
                LocalEsEscritorio provides true,
                LocalConfiguration provides configuracionDeAndroid(1280.dp, 800.dp, 1f),
            ) { AvoqadoTheme { CustomerQuickCreateSheet(viewModel = vm, onDismiss = { cierres++ }) } }
        }
        val salidas = listOf<Pair<String, ComposeUiTest.() -> Unit>>(
            "la X" to { onNodeWithContentDescription("Cerrar").performClick() },
            "tocar fuera" to { onNodeWithText("Crear cliente").performTouchInput { click(Offset(-300f, 10f)) } },
            "Esc" to { onNodeWithText("Crear cliente").performKeyInput { pressKey(Key.Escape) } },
        )
        val cerro = listOf(true, false).associateWith { ocupado ->
            runOnIdle { guardando.value = ocupado }
            waitForIdle()
            salidas.associate { (nombre, salir) ->
                cierres = 0
                salir()
                waitForIdle()
                nombre to cierres
            }
        }
        assertEquals(mapOf("la X" to 0, "tocar fuera" to 0, "Esc" to 0), cerro[true], "mientras guarda")
        assertEquals(mapOf("la X" to 1, "tocar fuera" to 1, "Esc" to 1), cerro[false], "sin guardar")
    }
}
