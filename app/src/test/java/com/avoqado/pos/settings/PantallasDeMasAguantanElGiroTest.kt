package com.avoqado.pos.settings

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.customers.presentation.CustomersViewModel
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.tpvsettings.data.TerminalNavigationSettings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:ddb06eb6:D6: lo mismo que «Cierre del día», para las otras pantallas de «Más»: girar las cerraba. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class PantallasDeMasAguantanElGiroTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** Sólo está en «Atención al cliente»: un renglón de su barra. */
    private val soloDeSoporte = "Pedir hardware"

    /** Cambiarla rehace la pantalla en otro lugar del árbol, como girar un teléfono (rama teléfono → rama tableta). */
    private var rama by mutableStateOf("telefono")

    private var puede = true

    private fun montar(antes: (MoreMenuViewModel) -> Unit = {}): Pair<StateRestorationTester, MoreMenuViewModel> {
        val roles = mockk<RoleManager>(relaxed = true) {
            every { canAccessArticles } answers { puede }
            every { canAccessReports } answers { puede }
            every { canAccessKDS } answers { puede }
        }
        val vm = MoreMenuViewModel(
            secureStorage = mockk(relaxed = true),
            authRepository = mockk(relaxed = true),
            timeEntryRepository = mockk(relaxed = true),
            printerService = mockk(relaxed = true),
            printConfigRepository = mockk(relaxed = true),
            roleManager = roles,
            planManager = mockk(relaxed = true) { every { requiredTier(any()) } returns null },
            posModeManager = mockk(relaxed = true) {
                every { currentMode } returns MutableStateFlow(com.avoqado.pos.settings.domain.PosMode.entries.first())
            },
            addonsManager = mockk(relaxed = true),
            activeCartState = mockk(relaxed = true),
            screenPinningManager = mockk(relaxed = true) { every { enabled } returns MutableStateFlow(false) },
            customerDisplayPrefs = mockk(relaxed = true),
            customerDisplayState = mockk(relaxed = true) { every { isPresenting } returns MutableStateFlow(false) },
            displayModePrefs = mockk(relaxed = true),
            kioskPrefs = mockk(relaxed = true),
            cashierDisplayGuard = mockk(relaxed = true),
            venueSwitchState = mockk(relaxed = true),
            paymentSyncService = mockk(relaxed = true),
            syncOutbox = mockk(relaxed = true),
            wasteSyncCoordinator = mockk(relaxed = true),
            bloqueoDeMerma = mockk(relaxed = true) { every { venues } returns MutableStateFlow(emptySet<String>()) },
            pendingWasteDao = mockk(relaxed = true),
            tpvSettingsRepository = mockk(relaxed = true) {
                every { terminalNavigation } returns MutableStateFlow(TerminalNavigationSettings.DEFAULT)
                every { generacionDelFiltro } returns MutableStateFlow(0L)
                every { managerPinOverrideEnabled } returns MutableStateFlow(false)
            },
            vigilanteDePedidos = mockk(relaxed = true) {
                every { pendientes } returns MutableStateFlow(emptyList())
                every { foliosPorPagar } returns MutableStateFlow(0)
                every { tarjetasPorAbrir } returns MutableStateFlow(emptyList())
                every { alLlegar } returns MutableStateFlow(0)
                every { hayPedidosAbiertos } returns MutableStateFlow(false)
                every { hayAlLlegar } returns MutableStateFlow(false)
                every { bandejaSolicitada } returns MutableStateFlow(false)
            },
            pedidosEnLineaRepository = mockk(relaxed = true) { coEvery { porCobrarGuardado() } returns null },
        )
        val clientes = mockk<CustomersViewModel>(relaxed = true)
        val dueno = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        val puestos = ViewModelProvider(dueno, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = listOf(clientes).first(modelClass::isInstance) as T
        })
        puestos[CustomersViewModel::class.java]

        antes(vm)
        val tablet = StateRestorationTester(rule)
        tablet.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides dueno) {
                AvoqadoTheme { key(rama) { MoreMenuScreen(onLogout = {}, viewModel = vm) } }
            }
        }
        return tablet to vm
    }

    private fun abrirSoporte(): StateRestorationTester {
        val (tablet, _) = montar()
        rule.onNodeWithText("Atención al cliente").performScrollTo().performClick()
        rule.onNodeWithText(soloDeSoporte).assertExists()
        return tablet
    }

    @Test fun `girar la tablet no cierra la pantalla que estaba abierta`() {
        abrirSoporte().emulateSavedInstanceStateRestore()
        rule.onNodeWithText(soloDeSoporte).assertExists()
    }

    @Test fun `girar un telefono, que cambia de rama, tampoco`() {
        abrirSoporte()
        rule.runOnIdle { rama = "tableta" }
        rule.onNodeWithText(soloDeSoporte).assertExists()
    }

    /** Sin toque que lo revise: la que pide permiso y ya no lo tiene se apaga antes de pintarse. */
    @Test fun `al rehacerse sin permiso no se pintan Catalogo, Informes ni Pantalla de cocina`() {
        puede = false
        val (_, vm) = montar {
            it.articulosAbiertos = true
            it.informesAbiertos = true
            it.cocinaAbierta = true
        }
        rule.runOnIdle {
            assertFalse(vm.articulosAbiertos)
            assertFalse(vm.informesAbiertos)
            assertFalse(vm.cocinaAbierta)
        }
    }

    /** Una pantalla nueva de «Más» con su bandera en `remember` se cerraría al girar. */
    @Test fun `ninguna pantalla de Mas guarda su bandera en remember`() {
        val s = File("src/main/java/com/avoqado/pos/settings/MoreMenuScreen.kt").readText()
        val encima = s.substringAfter("val hayPantallaEncima = {").substringBefore("}")
        // «Cuentas» (showOrders) la trae hz:f240839f:D17; la hoja de cambiar de modo es modal y no está en la lista.
        val banderas = Regex("show[A-Za-z]+").findAll(encima).map { it.value }.toList() - "showOrders" + "showChangeMode"
        assertTrue("No se leyó la lista", banderas.size > 10)
        assertEquals(emptyList<String>(), banderas.filter { Regex("var $it by remember ").containsMatchIn(s) })
    }
}
