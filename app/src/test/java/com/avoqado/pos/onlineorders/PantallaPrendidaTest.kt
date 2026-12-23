package com.avoqado.pos.onlineorders

import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import com.avoqado.pos.bloqueo.VentanaDelCandado
import com.avoqado.pos.designsystem.components.PantallaPrendida
import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.onlineorders.domain.ConteosPorPagar
import com.avoqado.pos.onlineorders.domain.CursoresPorPagar
import com.avoqado.pos.onlineorders.domain.Inbox
import com.avoqado.pos.onlineorders.domain.ListaPorPagar
import com.avoqado.pos.onlineorders.presentation.OnlineOrdersScreen
import com.avoqado.pos.onlineorders.presentation.OnlineOrdersViewModel
import io.mockk.coEvery
import io.mockk.mockk
import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/**
 * hz:a5bfc2b4:D1 · La raíz, «Pedidos en línea» y la pantalla de cocina prenden la MISMA vista: al salir de una, la pantalla sigue prendida mientras
 * otra la pida.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PantallaPrendidaTest {

    @get:Rule val rule = createComposeRule()

    private fun bandeja(): OnlineOrdersViewModel {
        val repo = mockk<OnlineOrdersRepository>()
        coEvery { repo.inbox(any(), any(), any()) } returns Result.success(
            Inbox(Instant.parse("2026-12-05T18:00:00Z"), 0, 0, 0, emptyList(), storeOff = false, truncated = false, nextCursor = null),
        )
        val lista = ListaPorPagar(true, true, 30, ConteosPorPagar(0, 0), emptyList(), emptyList(), CursoresPorPagar(null, null))
        return OnlineOrdersViewModel(
            repositorio = repo, permisoActualizar = { true }, permisoCancelar = { true }, tienePlan = { true }, hayPedidosAbiertos = { true },
            permisoCobrar = { true }, leerPorPagar = { _, _, _ -> Result.success(lista) }, foliosGuardados = { lista },
        )
    }

    @Test
    fun `P1 al salir de Pedidos en linea con algo esperando sigue prendida, y se apaga cuando ya nadie la pide`() {
        lateinit var vista: View
        var algoEspera by mutableStateOf(true) // lo que hace la raíz con `noSeDuerme`
        var enPedidos by mutableStateOf(true)
        val vm = bandeja()
        rule.setContent {
            vista = LocalView.current
            if (algoEspera) PantallaPrendida()
            if (enPedidos) OnlineOrdersScreen(onDismiss = {}, viewModel = vm)
        }
        fun prendida() = rule.runOnIdle { vista.keepScreenOn }
        assertTrue(prendida())

        enPedidos = false
        assertTrue("salió de «Pedidos en línea» con algo esperando", prendida())
        algoEspera = false
        assertFalse("se preparó y ya nada espera", prendida())

        enPedidos = true
        assertTrue("«Pedidos en línea» la prende, como siempre", prendida())
        algoEspera = true; assertTrue(prendida())
        algoEspera = false
        assertTrue("lo que esperaba se preparó con «Pedidos en línea» abierta", prendida())
        enPedidos = false
        assertFalse("al salir se apaga, como siempre", prendida())
    }

    /**
     * Android sólo obedece a la ventana que se ve, y la del candado es opaca y tapa a la de la caja: también la pide. Son dos vistas: al soltar se
     * apagan las dos.
     */
    @Test
    fun `P1 con la caja bloqueada la pide tambien la ventana del candado`() {
        lateinit var caja: View
        lateinit var candado: View
        var algoEspera by mutableStateOf(true)
        rule.setContent {
            caja = LocalView.current
            if (algoEspera) PantallaPrendida()
            VentanaDelCandado {
                candado = LocalView.current
                if (algoEspera) PantallaPrendida()
            }
        }
        rule.runOnIdle {
            assertNotSame(caja, candado)
            assertTrue(caja.keepScreenOn && candado.keepScreenOn)
            assertTrue("la ventana del candado, sin que nadie la toque", ventanaPrendida(candado))
        }
        algoEspera = false
        rule.runOnIdle {
            assertFalse(caja.keepScreenOn || candado.keepScreenOn)
            assertFalse(ventanaPrendida(candado))
        }
    }

    /**
     * ANDROID junta las banderas al empezar cada pasada de dibujo: lo que se pide a la mitad (la ventana del candado se compone mientras se abre)
     * espera a la siguiente, y en una pantalla quieta no la hay. Así se durmió la SAMSUNG bloqueada, con comandas por salir (23-dic). Aquí siempre
     * hay otra pasada, así que se cuida la causa: nunca se pide al componerse, sino un cuadro después.
     */
    @Test
    fun `P1 se pide un cuadro despues y nunca al componerse`() {
        lateinit var vista: View
        rule.mainClock.autoAdvance = false
        rule.setContent {
            vista = LocalView.current
            PantallaPrendida()
        }
        assertFalse("al componerse, con la ventana a medio abrir", vista.keepScreenOn)
        repeat(2) { rule.mainClock.advanceTimeByFrame() }
        rule.runOnIdle { assertTrue(vista.keepScreenOn && ventanaPrendida(vista)) }
    }

    /** Lo que ANDROID obedece es la bandera de la VENTANA. La de la vista ya estaba puesta cuando la SAMSUNG bloqueada se durmió (23-dic). */
    private fun ventanaPrendida(vista: View): Boolean {
        val atributos = ReflectionHelpers.getField<WindowManager.LayoutParams>(vista.rootView.parent, "mWindowAttributes")
        return atributos.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
    }

    /** Quien la prenda a mano se la apagaría a las demás al salir. La cocina y la raíz no se pueden montar enteras aquí. */
    @Test
    fun `P1 las tres la piden por la misma pieza y nadie la prende a mano`() {
        val fuentes = listOf(File("src/main/java"), File("app/src/main/java")).first { it.exists() }
        val aMano = fuentes.walk().filter { it.extension == "kt" && Regex("""keepScreenOn\s*=""") in it.readText() }.map { it.name }.toList()
        assertEquals(listOf("PantallaPrendida.kt"), aMano)
        fun fuente(ruta: String) = File(fuentes, "com/avoqado/pos/$ruta").readText()
        assertTrue("PantallaPrendida()" in fuente("onlineorders/presentation/OnlineOrdersScreen.kt"))
        assertTrue("PantallaPrendida()" in fuente("kds/presentation/KDSScreen.kt"))
        val raiz = fuente("navigation/AvoqadoNavGraph.kt")
        assertTrue("val noSeDuerme by vigilanteDePedidos.noSeDuerme.collectAsState()" in raiz)
        assertTrue("con sesión, en cualquier pantalla", Regex("""if \(isLoggedIn\) \{\s+if \(noSeDuerme\) PantallaPrendida\(\)""") in raiz)
        assertTrue("y con la caja bloqueada", Regex("""VentanaDelCandado \{\s+if \(noSeDuerme\) PantallaPrendida\(\)""") in raiz)
    }
}
