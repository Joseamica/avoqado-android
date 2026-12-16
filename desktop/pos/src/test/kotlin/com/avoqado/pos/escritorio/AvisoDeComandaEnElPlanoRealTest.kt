package com.avoqado.pos.escritorio

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.escritorio.ConfiguracionDeAndroid
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.payment.domain.PaymentOverlayState
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.ReplayDeComandasPendientes
import com.avoqado.pos.printing.data.TrabajoPendiente
import com.avoqado.pos.printing.presentation.AvisoDeComandaPendiente
import com.avoqado.pos.printing.presentation.AvisosDeComanda
import com.avoqado.pos.printing.routing.ConsolidatedLine
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.TicketPlan
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.presentation.TablesScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** hz:ffa5d034:D1 con el plano de mesas DE VERDAD (Codex r2 #5: buscar el texto en la fuente pasaba con el aviso desconectado). */
@OptIn(ExperimentalTestApi::class)
class AvisoDeComandaEnElPlanoRealTest {
    private val banco = BancoDeEscritorio("Avoqado POS comanda en el plano")
    private val dialogo = mutableStateOf(false)

    private class Pantalla : LifecycleOwner {
        val registro = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registro
    }
    private val pantalla = Pantalla()

    @AfterTest fun soltar() {
        PantallaDelPos.marcarArranqueDecidido(false)
        banco.soltar()
    }

    private fun noSalio(tipo: String, producto: String = "Taco") = EstadoDeComanda.NoSalio(
        listOf("Cocina"), null, "A1",
        TrabajoPendiente(
            planes = listOf(TicketPlan("cocina", false, listOf(ConsolidatedLine(producto, 2, emptyList(), null, listOf(producto))))), copiasPendientes = emptyMap(), saltadas = emptyList(), config = PrintConfig(), orderNumber = "A1",
            orderType = tipo, serverName = null, comboNames = emptyMap(), venueId = "v1", orderId = "o1",
        ),
    )

    /**
     * El reloj va a mano: el plano trae uno de 30 s para los minutos de cada mesa, y con `autoAdvance` la prueba espera a que ya no
     * quede ninguna espera programada, o sea nunca (se colgaba 25 min sin decir nada).
     */
    private fun ComposeUiTest.cuadros() { mainClock.advanceTimeBy(500); waitForIdle() }

    private fun ComposeUiTest.plano(): ComandasPendientesStore {
        mainClock.autoAdvance = false
        banco.preparar()
        PantallaDelPos.marcarArranqueDecidido()
        val libreta = Escritorio.inyector.getInstance(ComandasPendientesStore::class.java)
        libreta.cargar("v1")
        // El plano DIBUJADO (una mesa con lugar), no la lista.
        val mesas = TableServiceRepository::class.java.getDeclaredField("_tables").apply { isAccessible = true }
            .get(Escritorio.inyector.getInstance(TableServiceRepository::class.java))
        @Suppress("UNCHECKED_CAST")
        (mesas as MutableStateFlow<List<DiningTable>>).value = listOf(DiningTable("t5", "5", positionX = 0.3f, positionY = 0.3f))
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides RaizDeEscritorio, LocalLifecycleOwner provides pantalla) {
                ConfiguracionDeAndroid(1280.dp, 800.dp) {
                    AvoqadoTheme(darkTheme = false) {
                        TablesScreen(isTablet = true)
                        if (dialogo.value) AvoqadoDialog(title = "Reloj checador", onDismiss = {}) {}
                    }
                }
            }
        }
        // Las mesas se acomodan fuera del hilo principal: se espera a verlas, con tope.
        val mesa = hasContentDescription("Mesa 5", substring = true)
        for (i in 1..100) { cuadros(); if (onAllNodes(mesa).fetchSemanticsNodes().isNotEmpty()) break; Thread.sleep(20) }
        onNode(mesa).assertExists()
        return libreta
    }

    /** Espera la entrada del aviso (crece: antes el toque no le atina al botón) y el medio segundo REAL en que un doble toque no cuenta. */
    private fun ComposeUiTest.cantarla() { cuadros(); Thread.sleep(600); onNodeWithText("Ya la canté").performClick() }

    private fun ComposeUiTest.avisos(n: Int) { cuadros(); onAllNodesWithText("No salió la comanda de: Cocina · folio A1").assertCountEquals(n) }

    @Test fun `el plano avisa, y con dos rondas iguales Ya la cante resuelve la primera`() = runComposeUiTest {
        val libreta = plano()
        avisos(0)
        runOnIdle { libreta.guardar(noSalio("Mesa 5")) }
        avisos(1)
        runOnIdle { libreta.guardar(noSalio("Mesa 5 · Postres", "Flan")) }
        avisos(1)
        onNode(hasText("Mesa 5\n2× Taco", substring = true)).assertExists()
        onNode(hasText("Hay otra comanda sin salir", substring = true)).assertExists()
        cantarla()
        cuadros()
        assertEquals(listOf("Mesa 5 · Postres"), libreta.pendientes.value.map { it.trabajo?.orderType })
        avisos(1)
        onNode(hasText("Mesa 5 · Postres\n2× Flan", substring = true)).assertExists()
        onNode(hasText("Hay otra comanda sin salir", substring = true)).assertDoesNotExist()
    }

    @Test fun `espera a que se cierre lo que este abierto en cualquier parte de la app`() = runComposeUiTest {
        val libreta = plano()
        runOnIdle { dialogo.value = true }
        runOnIdle { libreta.guardar(noSalio("Mesa 5")) }
        avisos(0)
        runOnIdle { dialogo.value = false }
        avisos(1)
    }

    @Test fun `espera a que termine el cobro que se abrio encima`() = runComposeUiTest {
        val libreta = plano()
        runOnIdle { PaymentOverlayState.setPaying(true) }
        runOnIdle { libreta.guardar(noSalio("Mesa 5")) }
        avisos(0)
        runOnIdle { PaymentOverlayState.setPaying(false) }
        avisos(1)
    }

    @Test fun `espera a que el mesero termine de seleccionar cheques`() = runComposeUiTest {
        val libreta = plano()
        onNodeWithText("Acciones").performClick()
        cuadros()
        onNodeWithText("Listo").assertExists()
        runOnIdle { libreta.guardar(noSalio("Mesa 5")) }
        avisos(0)
    }

    /** Founder «a», 15-dic: la que el mesero leyó sale sola; la siguiente no hereda «Ya la canté» hasta que él pida verla. */
    @Test fun `si la que leyo sale sola la siguiente pide un toque antes de ensenar sus botones`() = runComposeUiTest {
        val libreta = plano()
        runOnIdle { libreta.guardar(noSalio("Mesa 5")); libreta.guardar(noSalio("Mesa 8", "Flan")) }
        avisos(1)
        runOnIdle { libreta.soltarSi(libreta.pendientes.value.first().trabajo!!) }
        avisos(0)
        onNodeWithText("Ya no está pendiente la comanda de: Mesa 5 · folio A1").assertExists()
        onNodeWithText("Hay otra comanda sin salir.").assertExists()
        onAllNodesWithText("Ya la canté").assertCountEquals(0)
        onNodeWithText("Ver la que falta").performClick()
        avisos(1)
        onNode(hasText("Mesa 8\n2× Flan", substring = true)).assertExists()
        cantarla()
        avisos(0)
        assertEquals(emptyList(), libreta.pendientes.value)
    }

    /**
     * hz:4268d38a:D2. En Cobrar, la que no está en la libreta puede esperar turno detrás de otra: aunque no se vea, sigue deteniendo el
     * bloqueo, porque el relevo tras él borraría su único rastro.
     */
    @Test fun `la que espera turno fuera de la libreta tambien detiene el bloqueo`() = runComposeUiTest {
        banco.preparar()
        PantallaDelPos.marcarArranqueDecidido()
        val libreta = Escritorio.inyector.getInstance(ComandasPendientesStore::class.java)
        libreta.cargar("v1")
        val replay = Escritorio.inyector.getInstance(ReplayDeComandasPendientes::class.java)
        val deComanda = AvisosDeComanda(libreta, replay, CoroutineScope(Dispatchers.Unconfined))
        val antes = PantallaDelPos.ventanasAbiertas.value
        setContent {
            ConfiguracionDeAndroid(1280.dp, 800.dp) { AvoqadoTheme(darkTheme = false) { AvisoDeComandaPendiente(deComanda) } }
        }
        runOnIdle { libreta.guardar(noSalio("En tienda")) }
        avisos(1)
        assertEquals(antes, PantallaDelPos.ventanasAbiertas.value)

        runOnIdle { deComanda.avisarSinTrabajo(EstadoDeComanda.NoSalio(listOf("Postres"), "sin impresora", "B2")) }
        avisos(1) // la que se lee no cambió
        assertEquals(antes + 1, PantallaDelPos.ventanasAbiertas.value)
        cantarla()
        onNodeWithText("No salió la comanda de: Postres · folio B2").assertExists()
    }

    @Test fun `espera mientras el plano entra o sale de la pantalla`() = runComposeUiTest {
        val libreta = plano()
        runOnIdle { pantalla.registro.currentState = Lifecycle.State.STARTED }
        runOnIdle { libreta.guardar(noSalio("Mesa 5")) }
        avisos(0)
        runOnIdle { pantalla.registro.currentState = Lifecycle.State.RESUMED }
        avisos(1)
    }
}
