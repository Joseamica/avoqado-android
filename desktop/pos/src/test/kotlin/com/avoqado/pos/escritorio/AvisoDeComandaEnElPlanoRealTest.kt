package com.avoqado.pos.escritorio

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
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
import com.avoqado.pos.printing.data.TrabajoPendiente
import com.avoqado.pos.printing.routing.ConsolidatedLine
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.TicketPlan
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.presentation.TablesScreen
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

    private fun ComposeUiTest.plano(): ComandasPendientesStore {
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
        waitForIdle()
        return libreta
    }

    private fun ComposeUiTest.avisos(n: Int) = onAllNodesWithText("No salió la comanda de: Cocina · folio A1").assertCountEquals(n)

    @Test fun `el plano avisa, y con dos rondas iguales Ya la cante resuelve la primera`() = runComposeUiTest {
        val libreta = plano()
        avisos(0)
        runOnIdle { libreta.guardar(noSalio("Mesa 5")) }
        avisos(1)
        runOnIdle { libreta.guardar(noSalio("Mesa 5 · Postres", "Flan")) }
        avisos(1)
        onNode(hasText("2× Taco", substring = true)).assertExists()
        onNode(hasText("Hay otra comanda sin salir", substring = true)).assertExists()
        onNodeWithText("Ya la canté").performClick()
        waitForIdle()
        assertEquals(listOf("Mesa 5 · Postres"), libreta.pendientes.value.map { it.trabajo?.orderType })
        avisos(1)
        onNode(hasText("2× Flan", substring = true)).assertExists()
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
        runOnIdle { libreta.guardar(noSalio("Mesa 5")) }
        avisos(0)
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
