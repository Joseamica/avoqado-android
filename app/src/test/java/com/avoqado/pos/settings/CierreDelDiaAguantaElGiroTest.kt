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
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.pos.cashdrawer.presentation.CashDrawerViewModel
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.customers.presentation.CustomersViewModel
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.tpvsettings.data.TerminalNavigationSettings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:ddb06eb6:D5: girar la tablet dentro de «Cierre del día» lo cerraba y dejaba a la cajera en «Más». */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class CierreDelDiaAguantaElGiroTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** Sólo está en la pantalla del cierre (el renglón del menú también dice «Cierre del día»). */
    private val soloDelCierre = "No se pudo cargar el cierre del día"

    private var puedeCaja = true

    /** Cambiarla rehace la pantalla en otro lugar del árbol, como girar un teléfono (rama teléfono → rama tableta). */
    private var rama by mutableStateOf("telefono")

    private fun montar(): StateRestorationTester {
        val roles = mockk<RoleManager>(relaxed = true) { every { puedeOperarCajon } answers { puedeCaja } }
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
        val caja = mockk<CashDrawerViewModel>(relaxed = true) {
            every { endOfDay } returns MutableStateFlow(null)
            every { isLoadingEndOfDay } returns MutableStateFlow(false)
            every { cierreLocal } returns MutableStateFlow(null)
        }
        val dueno = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        val puestos = ViewModelProvider(dueno, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = listOf(clientes, caja).first(modelClass::isInstance) as T
        })
        puestos[CustomersViewModel::class.java]
        puestos[CashDrawerViewModel::class.java]

        val tablet = StateRestorationTester(rule)
        tablet.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides dueno) {
                AvoqadoTheme { key(rama) { MoreMenuScreen(onLogout = {}, viewModel = vm) } }
            }
        }
        rule.onNodeWithText("Cierre del día").performScrollTo().performClick()
        rule.onNodeWithText(soloDelCierre).assertExists()
        return tablet
    }

    @Test fun `girar la tablet sigue en Cierre del dia, y su flecha regresa a Mas para siempre`() {
        val tablet = montar()
        tablet.emulateSavedInstanceStateRestore()
        rule.onNodeWithText(soloDelCierre).assertExists()

        rule.onNodeWithContentDescription("Regresar").performClick()
        rule.onNodeWithText(soloDelCierre).assertDoesNotExist()
        tablet.emulateSavedInstanceStateRestore()
        rule.onNodeWithText(soloDelCierre).assertDoesNotExist()
    }

    @Test fun `girar un telefono, que cambia de rama, sigue en Cierre del dia`() {
        montar()
        rule.runOnIdle { rama = "tableta" }
        rule.onNodeWithText(soloDelCierre).assertExists()
    }

    @Test fun `si al puesto le quitaron la caja, girar ya no vuelve a enseñar el cierre`() {
        val tablet = montar()
        puedeCaja = false
        tablet.emulateSavedInstanceStateRestore()
        rule.onNodeWithText(soloDelCierre).assertDoesNotExist()
    }
}
