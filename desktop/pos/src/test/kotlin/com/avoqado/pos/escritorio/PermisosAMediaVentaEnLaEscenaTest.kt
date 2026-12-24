package com.avoqado.pos.escritorio

import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.auth.presentation.AppState
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.navigation.AvoqadoNavGraph
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * hz:d4b40380:D1 (auditoría r1 #1), con la app entera: la cajera tiene $100 en «Cobrar» y le quitan «Ventas» desde el panel. La pestaña se va
 * y la venta se queda. Antes la navegación se rearmaba con el permiso nuevo y «Cobrar» quedaba vacío, sin copia ni aviso.
 */
@OptIn(ExperimentalTestApi::class)
class PermisosAMediaVentaEnLaEscenaTest {
    private val banco = BancoDeEscritorio("Avoqado POS permisos a media venta")
    private lateinit var app: AppState
    @AfterTest fun soltar() = banco.soltar()

    private val almacen: SecureStorage get() = Escritorio.inyector.getInstance(SecureStorage::class.java)
    private val conVentas = listOf("orders:read", "orders:create", "payments:create", "payments:read", "payments:pos-section")

    private fun ponerPermisos(lista: List<String>) =
        assertTrue(almacen.guardarPermisosDeLaSesionSi(almacen.generacion, "venue-a", lista))

    private fun ComposeUiTest.hay(texto: String) = onAllNodesWithText(texto).fetchSemanticsNodes().isNotEmpty()

    @Test fun `si le quitan Ventas a media venta la pestana se va y la venta se queda`() = runDesktopComposeUiTest(width = 1280, height = 800) {
        banco.preparar()
        assertTrue(almacen.saveLogin("ana", "ana@prueba.mx", "Ana", "López", "venue-a", "Local", "local", "CASHIER", "a", "r"))
        ponerPermisos(conVentas)
        setContent {
            AppEscritorio { ventana ->
                val estado: AppState = hiltViewModel()
                SideEffect { app = estado }
                AvoqadoNavGraph(windowSizeClass = ventana, appState = estado)
            }
        }
        waitUntil(timeoutMillis = 20_000) { hay("Ventas") && hay("\$100") }
        // El refresco del arranque ya terminó (sin backend): el siguiente es el de «volver a la app».
        waitUntil(timeoutMillis = 40_000) { app.consultaDelPapel.value.sesion > 0 }
        mainClock.advanceTimeBy(2_000)   // el splash se va
        onAllNodesWithText("\$100").onFirst().performClick()
        onNodeWithText("+").performClick()
        waitUntil(timeoutMillis = 10_000) { hay("Cobrar \$100.00") }

        ponerPermisos(conVentas - "payments:pos-section")
        waitUntil(timeoutMillis = 40_000) { app.refreshPaidAccess(); !hay("Ventas") }
        waitForIdle()
        onNodeWithText("Cobrar \$100.00").assertExists("la venta a medias se borró al cambiar los permisos")

        ponerPermisos(conVentas)
        waitUntil(timeoutMillis = 40_000) { app.refreshPaidAccess(); hay("Ventas") }
        waitForIdle()
        onNodeWithText("Cobrar \$100.00").assertExists("la venta a medias se borró al regresar el permiso")
    }
}
