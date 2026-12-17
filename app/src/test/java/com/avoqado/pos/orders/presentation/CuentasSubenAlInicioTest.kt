package com.avoqado.pos.orders.presentation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.orders.data.model.OrderSummary
import com.avoqado.pos.payment.presentation.CobroDeCuentaViewModel
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * hz:6745134d:D1: con Cuentas cargada sólo con días anteriores, la primera cuenta del día entraba ARRIBA de lo que se veía: la
 * lista seguía en «AYER» y parecía que la cuenta no se había guardado.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w900dp-h540dp-land")
class CuentasSubenAlInicioTest {

    @get:Rule val rule = createComposeRule()

    private val deAyer = (40 downTo 1).map { cuenta("AYER-$it", "2020-01-01T18:%02d:00.000Z".format(it)) }
    private val laDeHoy = cuenta("HOY-1", "2020-01-02T18:00:00.000Z")
    private val lista = MutableStateFlow(ListaDePedidos(deAyer, aviso = null))

    private fun cuenta(folio: String, creada: String) =
        OrderSummary(id = folio, orderNumber = folio, status = "PENDING", paymentStatus = "PENDING", total = 45.0, createdAt = creada)

    private val lecturaEn = MutableStateFlow<Long?>(null)
    private val fallo = MutableStateFlow(false)
    private val hayMas = MutableStateFlow(true)
    private lateinit var cuentas: OrdersViewModel

    private fun pintar() {
        cuentas = mockk<OrdersViewModel>(relaxed = true) {
            every { lista } returns this@CuentasSubenAlInicioTest.lista
            every { isLoading } returns MutableStateFlow(false)
            every { isLoadingMore } returns MutableStateFlow(false)
            every { falloAlCargarMas } returns fallo
            every { hasMore } returns hayMas
            every { searchText } returns MutableStateFlow("")
            every { statusFilter } returns MutableStateFlow(null)
            every { selectedOrderId } returns MutableStateFlow(null)
            every { lecturaDelServidorEn } returns lecturaEn
            every { isManualRefreshing } returns MutableStateFlow(false)
            every { groupOrdersByDate(any()) } answers { callOriginal() }
        }
        val diario = mockk<CobroDeCuentaViewModel>(relaxed = true) {
            every { solicitudes } returns MutableStateFlow(emptyList())
            every { versionDelRegistro } returns MutableStateFlow(0L)
        }
        // Cada renglón pide su diario con hiltViewModel(key): aquí ya está puesto, sin Hilt.
        val dueno = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        ViewModelProvider(dueno, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = diario as T
        })["diario-cuentas-abiertas", CobroDeCuentaViewModel::class.java]

        rule.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides dueno) {
                AvoqadoTheme(darkTheme = true) { OrderListView(viewModel = cuentas, isTablet = true, onBack = {}) }
            }
        }
        rule.waitForIdle()
    }

    private fun llegaLaDeHoy() {
        lista.value = ListaDePedidos(listOf(laDeHoy) + deAyer, aviso = null)
        rule.waitForIdle()
    }

    @Test
    fun `la primera cuenta del dia se ve sin jalar la lista`() {
        pintar()
        rule.onNodeWithText("#AYER-40").assertIsDisplayed()

        llegaLaDeHoy()

        rule.onNodeWithText("2 DE ENERO").assertIsDisplayed()
        rule.onNodeWithText("#HOY-1").assertIsDisplayed()
    }

    /** hz:6745134d:D3: «Abiertas» puede acabar en el mismo renglón que «Todos»; sin volver a pedir, se quedaba en la primera página. */
    @Test
    fun `con el ultimo renglon a la vista, una lista nueva que acaba igual vuelve a pedir mas`() {
        lista.value = ListaDePedidos(deAyer.take(3), aviso = null)
        lecturaEn.value = 1L
        pintar()
        verify(exactly = 1) { cuentas.loadMore() }

        lecturaEn.value = 2L // llegó la primera página de «Abiertas», con las mismas cuentas
        rule.waitForIdle()

        verify(exactly = 2) { cuentas.loadMore() }
    }

    @Test
    fun `si no se pudieron cargar mas, lo dice al final y Reintentar las pide`() {
        lista.value = ListaDePedidos(deAyer.take(3), aviso = null)
        pintar()
        fallo.value = true
        rule.waitForIdle()

        rule.onNodeWithText("No se pudieron cargar más cuentas").assertIsDisplayed()
        rule.onNodeWithText("Reintentar").performClick()

        verify(exactly = 2) { cuentas.loadMore() } // la de llegar al final y la del botón

        hayMas.value = false // se fue la red: se ven las guardadas y no hay más que pedir
        rule.waitForIdle()
        rule.onNodeWithText("Reintentar").assertDoesNotExist()
    }

    @Test
    fun `si la cajera ya habia bajado, la cuenta nueva no la mueve`() {
        pintar()
        // Los filtros también son una lista que se desliza: se elige la de las cuentas.
        rule.onAllNodes(hasScrollToIndexAction()).onLast().performScrollToIndex(25)
        rule.waitForIdle()
        rule.onNodeWithText("#AYER-15").assertIsDisplayed()

        llegaLaDeHoy()

        rule.onNodeWithText("#AYER-15").assertIsDisplayed()
        rule.onNodeWithText("#HOY-1").assertDoesNotExist()
    }
}
