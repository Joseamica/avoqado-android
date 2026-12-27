package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.TrabajoPendiente
import com.avoqado.pos.printing.presentation.AvisoDeComandaQueNoSalio
import com.avoqado.pos.printing.routing.ConsolidatedLine
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.TicketPlan
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** hz:ffa5d034:D1 (Codex r1 #1): el aviso sale solo y puede quedarse horas: no detiene el bloqueo y con la caja tapada no se ve. */
@OptIn(ExperimentalTestApi::class)
class AvisoDeComandaEnLaEscenaTest {
    private val carpeta = Files.createTempDirectory("aviso-de-comanda")
    private val contexto = ContextoDeEscritorio(carpeta)
    private val texto = "No salió la comanda de: Cocina · folio A1"
    private val aviso = EstadoDeComanda.NoSalio(
        listOf("Cocina"), null, "A1",
        TrabajoPendiente(
            planes = emptyList(), copiasPendientes = emptyMap(), saltadas = emptyList(), config = PrintConfig(), orderNumber = "A1",
            orderType = "Mesa 5", serverName = null, comboNames = emptyMap(), venueId = "v1", orderId = "o1",
        ),
    )

    /** Como la publica la libreta: con su llave (sólo ella la pone). */
    private fun enLaLibreta(a: EstadoDeComanda.NoSalio, llave: String = "a") = a.copy().also {
        EstadoDeComanda.NoSalio::class.java.getDeclaredField("llaveEnLaLibreta").apply { isAccessible = true }.set(it, llave)
    }

    @BeforeTest fun arrancar() { PantallaDelPos.soltarTapada(); PantallaDelPos.marcarArranqueDecidido() }
    @AfterTest fun limpiar() {
        PantallaDelPos.soltarTapada()
        PantallaDelPos.marcarArranqueDecidido(false)
        carpeta.toFile().deleteRecursively()
    }

    @Test fun `se ve, deja bloquear, espera con la caja tapada y sus botones hacen lo suyo`() = runDesktopComposeUiTest(1280, 800) {
        val toques = mutableListOf<String>()
        val ventanasAntes = PantallaDelPos.ventanasAbiertas.value
        setContent {
            CompositionLocalProvider(LocalContext provides contexto, LocalConfiguration provides contexto.resources.configuration,
                LocalView provides View(contexto), LocalLifecycleOwner provides RaizDeEscritorio) {
                AvoqadoTheme {
                    AvisoDeComandaQueNoSalio(enLaLibreta(aviso), reintentando = false, onVolverAImprimir = { toques += "imprimir" },
                        onYaLaCante = { toques += "cantada" }, onOcultar = { toques += "oculta" })
                }
            }
        }
        onNodeWithText(texto).assertExists()
        assertEquals(ventanasAntes, PantallaDelPos.ventanasAbiertas.value, "el aviso detendría el reloj del bloqueo")

        PantallaDelPos.marcarTapada(true)
        waitForIdle()
        onAllNodesWithText(texto).assertCountEquals(0)
        PantallaDelPos.soltarTapada()
        waitForIdle()

        onNodeWithText("Volver a imprimir").performClick()
        onNodeWithText("Ya la canté").performClick()
        assertEquals(listOf("imprimir", "cantada"), toques)
    }

    @Test fun `con notas largas en una pantalla baja los botones siguen a la vista`() = runDesktopComposeUiTest(800, 480) {
        val nota = "sin cebolla, sin cilantro, con la salsa aparte y bien dorado por los dos lados ".repeat(3)
        val lineas = (1..8).map { ConsolidatedLine("Platillo $it", 1, emptyList(), nota, listOf("i$it")) }
        val larga = aviso.copy(trabajo = aviso.trabajo!!.copy(planes = listOf(TicketPlan("cocina", false, lineas))))
        val toques = mutableListOf<String>()
        setContent {
            CompositionLocalProvider(LocalContext provides contexto, LocalConfiguration provides contexto.resources.configuration,
                LocalView provides View(contexto), LocalLifecycleOwner provides RaizDeEscritorio) {
                AvoqadoTheme {
                    AvisoDeComandaQueNoSalio(larga, reintentando = false, onVolverAImprimir = { toques += "imprimir" },
                        onYaLaCante = { toques += "cantada" }, onOcultar = { toques += "oculta" })
                }
            }
        }
        onNodeWithText("Volver a imprimir").assertIsDisplayed().performClick()
        onNodeWithText("Ya la canté").assertIsDisplayed().performClick()
        assertEquals(listOf("imprimir", "cantada"), toques)
    }

    /** Codex r5 #3: sin llave de la libreta, la pantalla es su único rastro: detiene el bloqueo, como siempre, o el relevo la borraría. */
    @Test fun `la que no esta en la libreta detiene el bloqueo`() = runDesktopComposeUiTest(1280, 800) {
        val antes = PantallaDelPos.ventanasAbiertas.value
        setContent {
            CompositionLocalProvider(LocalContext provides contexto, LocalConfiguration provides contexto.resources.configuration,
                LocalView provides View(contexto), LocalLifecycleOwner provides RaizDeEscritorio) {
                AvoqadoTheme { AvisoDeComandaQueNoSalio(aviso, reintentando = false, onVolverAImprimir = {}, onYaLaCante = {}, onOcultar = {}) }
            }
        }
        onNodeWithText(texto).assertExists()
        assertEquals(antes + 1, PantallaDelPos.ventanasAbiertas.value)
    }

    /** Codex r5 #2 (Cobrar también lo usa): el dedo baja sobre una y al soltar ya es otra: no se canta la otra. */
    @Test fun `un toque que empezo en una comanda no resuelve la siguiente`() = runDesktopComposeUiTest(1280, 800) {
        val una = enLaLibreta(aviso)
        val pintada = mutableStateOf(una, referentialEqualityPolicy())
        var cantadas = 0
        setContent {
            CompositionLocalProvider(LocalContext provides contexto, LocalConfiguration provides contexto.resources.configuration,
                LocalView provides View(contexto), LocalLifecycleOwner provides RaizDeEscritorio) {
                AvoqadoTheme { AvisoDeComandaQueNoSalio(pintada.value, reintentando = false, onVolverAImprimir = {}, onYaLaCante = { cantadas++ }, onOcultar = {}) }
            }
        }
        onNodeWithText("Ya la canté").performTouchInput { down(center) }
        pintada.value = enLaLibreta(aviso, llave = "b")
        waitForIdle()
        // Con el aviso nuevo el toque ya no tiene a quién soltarse y la herramienta lo dice con un error.
        runCatching { onNodeWithText("Ya la canté").performTouchInput { up() } }
        waitForIdle()
        assertEquals(0, cantadas)
        onNodeWithText("Ya la canté").performClick()
        assertEquals(1, cantadas)
    }
}
