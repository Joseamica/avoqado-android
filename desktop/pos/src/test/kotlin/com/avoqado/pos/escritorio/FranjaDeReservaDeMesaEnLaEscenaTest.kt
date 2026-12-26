package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.escritorio.configuracionDeAndroid
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.notifications.data.model.AppNotification
import com.avoqado.pos.notifications.presentation.FranjaDeReservaDeMesa
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** hz:9a208117:D1 · la franja de una reserva de mesa, pintada: cuándo sale y qué hacen sus botones. */
@OptIn(ExperimentalTestApi::class)
class FranjaDeReservaDeMesaEnLaEscenaTest {
    private val carpeta = Files.createTempDirectory("franja-de-reserva")
    private val contexto = ContextoDeEscritorio(carpeta)
    @AfterTest fun limpiar() { carpeta.toFile().deleteRecursively() }

    private val titulo = "Nueva reserva de mesa: 3 personas, lunes 28 de diciembre a las 14:00"
    private var aviso by mutableStateOf<AppNotification?>(AppNotification(id = "m1", title = titulo))
    private var libre by mutableStateOf(true)
    private var cobrando by mutableStateOf(false)
    private var quieta = true
    private val vistos = mutableListOf<String>()

    private fun ComposeUiTest.franja() {
        // Reloj a mano: mientras alguien toca la caja la franja vuelve a mirar cada 250 ms, y con `autoAdvance` la prueba no acaba nunca.
        mainClock.autoAdvance = false
        setContent { CompositionLocalProvider(LocalContext provides contexto, LocalView provides View(contexto), LocalConfiguration provides configuracionDeAndroid(1280.dp, 200.dp, 1f)) { AvoqadoTheme {
            FranjaDeReservaDeMesa(aviso, libre, cobrando, quieta = { quieta }, onVer = { vistos += it.id }, onEntendido = { aviso = null })
        } } }
    }

    /** Por tramos: cada cambio se compone y se acomoda antes de seguir. */
    private fun ComposeUiTest.avanza() = repeat(8) { waitForIdle(); mainClock.advanceTimeBy(250) }

    @Test fun `espera a que suelten la pantalla y Ver abre ese aviso`() = runDesktopComposeUiTest(width = 1280, height = 200) {
        quieta = false
        franja()
        avanza()
        onNodeWithText(titulo).assertDoesNotExist()
        quieta = true
        avanza()
        onNodeWithText(titulo).assertExists()
        onNodeWithText("Ver").performClick()
        assertEquals(listOf("m1"), vistos)
    }

    @Test fun `no sale a media venta, un cobro la esconde y Entendido la quita`() = runDesktopComposeUiTest(width = 1280, height = 200) {
        libre = false
        franja()
        avanza()
        onNodeWithText(titulo).assertDoesNotExist()
        libre = true
        avanza()
        onNodeWithText(titulo).assertExists()
        libre = false // ya puesta, no brinca; y «Ver» no saca de lo que está a medias
        avanza()
        onNodeWithText(titulo).assertExists()
        onNodeWithText("Ver").assertIsNotEnabled()
        cobrando = true
        avanza()
        onNodeWithText(titulo).assertDoesNotExist()
        cobrando = false
        libre = true
        avanza()
        onNodeWithText("Entendido").performClick()
        avanza()
        onNodeWithText(titulo).assertDoesNotExist()
    }
}
