package com.avoqado.pos.tables.presentation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.AppliedOrderDiscount
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZonedDateTime

/** hz:3d4be3d8:D3 · «Aplicados» de la ventana «Descuentos» de una mesa: de qué producto es cada rebaja y a quién le sale «Quitar». */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class DescuentosDeLaCuentaPantallaTest {
    @get:Rule val compose = createComposeRule()

    private val quitados = mutableListOf<String>()
    private val mesas = mutableListOf<TableOrderViewModel>()
    private val dosHorasFelices = OrderDetail(
        id = "o1", orderNumber = "ORD-1", total = 170.0, version = 3,
        items = listOf(
            OrderDetailItem("i1", "limonada", "Limonada", 1, 100.0, 100.0),
            OrderDetailItem("i2", "cafe", "Café", 2, 50.0, 100.0),
        ),
        discounts = listOf(
            AppliedOrderDiscount("d1", "Hora feliz", 20.0, itemId = "i1", isAutomatic = true),
            AppliedOrderDiscount("d2", "Hora feliz", 10.0, itemId = "i2", isAutomatic = true),
            AppliedOrderDiscount("d3", "Cliente frecuente", 5.0),
        ),
    )

    private fun mesa(cuenta: OrderDetail, vararg permisos: String, pinDeGerente: Boolean = false): TableOrderViewModel {
        val repositorio = mockk<TableServiceRepository>(relaxed = true) {
            every { tables } returns MutableStateFlow(emptyList())
            every { ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
            coEvery { getOrderDetail(any(), any()) } returns Result.success(cuenta)
            coEvery { removeOrderDiscount("v1", "o1", any()) } answers { quitados += thirdArg<String>(); Result.success(Unit) }
        }
        val cola = mockk<SyncOutbox>(relaxed = true) {
            every { acks } returns MutableSharedFlow()
            every { pendingCount } returns MutableStateFlow(0)
            coEvery { trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
            coEvery { filasSinResolverDeLaOrden(any(), any()) } returns emptyList()
            coEvery { descuentosEnLaCola(any(), any()) } returns emptyMap()
        }
        return TableOrderViewModel(
            repository = repositorio,
            tableSession = TableSession().apply { start(TableSession.Active("t1", "5", "Patio", "o1", "ORD-1", 3, 17000, TableSession.Mode.ORDERING)) },
            printConfigRepository = mockk<PrintConfigRepository>(relaxed = true) { every { getCurrentConfig() } returns PrintConfig() },
            comandaPrinter = mockk(relaxed = true), printerService = mockk(relaxed = true),
            secureStorage = mockk<SecureStorage>(relaxed = true) {
                every { venueId } returns "v1"
                every { userRole } returns "WAITER"
                every { venuePermissions } returns permisos.toList()
            },
            syncOutbox = cola, productsRepository = mockk(relaxed = true),
            connectivityMonitor = mockk<ConnectivityMonitor>(relaxed = true) {
                every { isConnected } returns MutableStateFlow(true)
                every { sinRespuesta } returns MutableStateFlow(false)
            },
            timeEntryRepository = mockk(relaxed = true), comandaDispatcher = mockk(relaxed = true), comandasPendientesStore = mockk(relaxed = true),
            ajustes = mockk<TpvSettingsRepository>(relaxed = true) { every { managerPinOverrideEnabled } returns MutableStateFlow(pinDeGerente) },
            coordinador = mockk(relaxed = true),
        ).also { mesas += it; it.loadCheck() }
    }

    @After fun cerrar() = mesas.forEach { it.viewModelScope.cancel() }

    private var enPantalla by mutableStateOf<TableOrderViewModel?>(null)
    private val catalogo = mockk<CartViewModel>(relaxed = true) {
        every { discountsRepository.discounts } returns MutableStateFlow(emptyList())
        every { ahoraDelNegocio() } returns ZonedDateTime.parse("2026-12-28T18:30:00-06:00")
    }

    private fun abrir(primera: TableOrderViewModel, cuenta: OrderDetail) {
        enPantalla = primera
        compose.setContent {
            AvoqadoTheme { enPantalla?.let { mesa -> key(mesa) { DescuentosDeLaCuenta(mesa, catalogo, cuenta.discounts) {} } } }
        }
        compose.waitForIdle()
    }

    private fun leer(texto: String) = compose.onAllNodesWithText(texto, useUnmergedTree = true)

    // MARK: - De qué producto es

    @Test fun `dos rebajas con el mismo nombre dicen cada una su producto, y Quitar quita la suya`() {
        abrir(mesa(dosHorasFelices, "orders:update"), dosHorasFelices)
        val renglones = listOf(leer("Hora feliz")[0], leer("Limonada")[0], leer("Hora feliz")[1], leer("2× Café")[0], leer("Cliente frecuente")[0])
        val alturas = renglones.map { it.getUnclippedBoundsInRoot().top.value }
        assertEquals("cada producto, bajo su rebaja", alturas.sorted(), alturas)

        compose.onAllNodesWithText("Quitar")[1].performClick()
        compose.waitForIdle()
        assertEquals("el del Café", listOf("d2"), quitados)
    }

    @Test fun `sin saber de que producto es, la fila queda como hoy`() {
        val deUnServidorViejo = dosHorasFelices.copy(discounts = dosHorasFelices.discounts.map { it.copy(itemId = null, isAutomatic = false) })
        abrir(mesa(deUnServidorViejo, "orders:update"), deUnServidorViejo)
        leer("Hora feliz").assertCountEquals(2)
        leer("Limonada").assertCountEquals(0)
        leer("2× Café").assertCountEquals(0)
    }

    // MARK: - A quién le sale «Quitar»

    /** 14-dic, «Botón del POS sin permiso»: con «PIN de gerente» se ve y el SERVIDOR pide el código al tocarlo; sin él, se esconde. */
    @Test fun `Quitar sale con el permiso o con PIN de gerente, y sin ninguno se esconde`() {
        abrir(mesa(dosHorasFelices, "discounts:apply"), dosHorasFelices)
        leer("Cliente frecuente").assertCountEquals(1) // la rebaja se sigue leyendo
        leer("Quitar").assertCountEquals(0)

        enPantalla = mesa(dosHorasFelices, "discounts:apply", pinDeGerente = true)
        compose.waitForIdle()
        leer("Quitar").assertCountEquals(3)
        compose.onAllNodesWithText("Quitar")[2].performClick()
        compose.waitForIdle()
        assertEquals("sale hacia el SERVIDOR, que pide el código", listOf("d3"), quitados)

        enPantalla = mesa(dosHorasFelices, "discounts:apply", "orders:update")
        compose.waitForIdle()
        leer("Quitar").assertCountEquals(3)
    }

    /** La rebaja fija del cobro de vales no se quita con ningún permiso: su nota se sigue leyendo aunque el botón no salga. */
    @Test fun `escondido el boton, la rebaja fija conserva su nota`() {
        val fija = dosHorasFelices.copy(discounts = listOf(AppliedOrderDiscount("d9", "10 %", 10.0, congeladoPorVales = true)))
        abrir(mesa(fija, "discounts:apply"), fija)
        leer("Quitar").assertCountEquals(0)
        compose.onNodeWithText(NOTA_REBAJA_FIJA, useUnmergedTree = true).assertExists()
    }
}
