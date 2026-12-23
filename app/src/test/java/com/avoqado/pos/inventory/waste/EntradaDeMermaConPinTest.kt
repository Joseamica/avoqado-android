package com.avoqado.pos.inventory.waste

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.presentation.InventoryViewModel
import com.avoqado.pos.settings.MoreMenuViewModel
import com.avoqado.pos.tpvsettings.data.TerminalNavigationSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.time.Duration

/** Permisos 4e-4 (hz:1c2e2347:D7): a quién se le ofrece «Registrar merma», en Inventario y en «Más». */
class EntradaDeMermaConPinTest {

    @get:Rule
    val main = MainDispatcherRule()

    private var conPermiso = false
    private val pinPrendido = MutableStateFlow(false)
    private val roles = mockk<RoleManager>(relaxed = true) { every { canLogWaste } answers { conPermiso } }
    private val ajustes = mockk<TpvSettingsRepository>(relaxed = true) {
        every { managerPinOverrideEnabled } returns pinPrendido
        every { terminalNavigation } returns MutableStateFlow(TerminalNavigationSettings.DEFAULT)
    }

    /** Con el permiso · sin él y «PIN de gerente» prendido · sin él y apagado. */
    private fun enLosTresCasos(muestra: () -> Boolean): List<Boolean> =
        listOf(true to false, false to true, false to false).map { (permiso, pin) ->
            conPermiso = permiso
            pinPrendido.value = pin
            muestra()
        }

    @Test
    fun `muestraRegistrarMerma en Inventario`() {
        val vm = InventoryViewModel(
            repository = mockk<InventoryRepository>(relaxed = true) {
                every { stockItems } returns MutableStateFlow(emptyList())
                every { countableRawMaterials } returns MutableStateFlow(emptyList())
            },
            planManager = mockk(relaxed = true),
            scaleSettingsRepository = mockk(relaxed = true),
            stockRefresher = mockk(relaxed = true),
            refreshGateFactory = mockk {
                every { create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO }, random = { 0.5 })
            },
            borradores = mockk(relaxed = true) {
                every { leer() } returns null
                every { cancelacionesPendientes() } returns emptyList()
            },
            connectivityMonitor = mockk<ConnectivityMonitor> {
                every { isConnected } returns MutableStateFlow(true)
                every { isServerReachable } returns MutableStateFlow(true)
            },
            roleManager = roles,
            tpvSettings = ajustes,
        )

        assertEquals(listOf(true, true, false), enLosTresCasos { vm.muestraRegistrarMerma(vm.pinDeGerentePrendido.value) })
    }

    @Test
    fun `muestraRegistrarMerma en Mas`() {
        val vm = MoreMenuViewModel(
            secureStorage = mockk(relaxed = true),
            authRepository = mockk(relaxed = true),
            timeEntryRepository = mockk(relaxed = true),
            printerService = mockk(relaxed = true),
            printConfigRepository = mockk(relaxed = true),
            roleManager = roles,
            planManager = mockk(relaxed = true),
            posModeManager = mockk(relaxed = true),
            addonsManager = mockk(relaxed = true),
            activeCartState = mockk(relaxed = true),
            screenPinningManager = mockk(relaxed = true),
            customerDisplayPrefs = mockk(relaxed = true),
            customerDisplayState = mockk(relaxed = true),
            displayModePrefs = mockk(relaxed = true),
            kioskPrefs = mockk(relaxed = true),
            cashierDisplayGuard = mockk(relaxed = true),
            venueSwitchState = mockk(relaxed = true),
            paymentSyncService = mockk(relaxed = true),
            syncOutbox = mockk(relaxed = true),
            wasteSyncCoordinator = mockk(relaxed = true),
            bloqueoDeMerma = mockk(relaxed = true),
            pendingWasteDao = mockk(relaxed = true),
            tpvSettingsRepository = ajustes,
            vigilanteDePedidos = mockk(relaxed = true),
            pedidosEnLineaRepository = mockk(relaxed = true) { coEvery { porCobrarGuardado() } returns null },
        )

        assertEquals(listOf(true, true, false), enLosTresCasos { vm.muestraRegistrarMerma(vm.pinDeGerentePrendido.value) })
    }

    /**
     * Las cuatro entradas (la lista, mientras carga y la ficha en Inventario, y «Más») preguntan lo mismo al ViewModel con el interruptor
     * OBSERVADO: con su valor suelto compilaría igual, y no se volverían a pintar si lo prenden o apagan con la pantalla abierta.
     * Montarlas enteras aquí costaría más que leer su código.
     */
    @Test
    fun `las pantallas preguntan al ViewModel con el interruptor observado`() {
        listOf("inventory/presentation/InventoryScreen.kt", "settings/MoreMenuScreen.kt").forEach { ruta ->
            val pantalla = File("src/main/java/com/avoqado/pos/$ruta").readText()
            assertFalse("$ruta repite la regla", "canLogWaste" in pantalla)
            assertTrue(ruta, "viewModel.muestraRegistrarMerma(" in pantalla)
            assertTrue(ruta, "viewModel.pinDeGerentePrendido.collectAsState()" in pantalla)
            assertFalse("$ruta lo lee sin observarlo", "pinDeGerentePrendido.value" in pantalla)
        }
        // Las tres de Inventario comparten una función: buscar su nombre no notaría que a un botón se le quitó.
        val inventario = File("src/main/java/com/avoqado/pos/inventory/presentation/InventoryScreen.kt").readText()
        assertEquals("entradas de Inventario", 3, inventario.split("muestraRegistrarMerma(viewModel)").size - 1)
    }
}
