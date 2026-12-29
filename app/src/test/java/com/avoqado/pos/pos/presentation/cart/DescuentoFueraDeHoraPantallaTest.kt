package com.avoqado.pos.pos.presentation.cart

import android.app.Application
import android.graphics.Bitmap
import android.view.View
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.cashdrawer.data.InstanteMonotonico
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.AutomaticosGuardados
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.SavedCart
import com.avoqado.pos.pos.data.model.SavedCartItem
import com.avoqado.pos.pos.domain.PonAutomaticos
import com.avoqado.pos.pos.presentation.checkout.OrderDiscountsContent
import com.avoqado.pos.pos.presentation.product.ProductDetailPanel
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.Aplicado
import com.avoqado.pos.tables.data.AppliedOrderDiscount
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.TableRoundDraftStore
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR
import com.avoqado.pos.tables.presentation.DescuentosDeLaCuenta
import com.avoqado.pos.tables.presentation.TableOrderViewModel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.time.Duration

/** El catálogo, el reloj y la caja de una sucursal: el lunes 28 de diciembre de 2026 a las 6:30 pm, a media hora feliz. */
private class Sucursal {
    val catalogo = MutableStateFlow<List<Discount>>(emptyList())
    private var transcurrido = 0L
    private val pan = Product(id = "pan", name = "Pan", priceValue = 100.0)

    fun pasan(horas: Double) { transcurrido += (horas * Duration.ofHours(1).toMillis()).toLong() }

    private val memoria = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns "v1"
        every { venueTimezone } returns "America/Mexico_City"
        every { venuePermissions } returns listOf("discounts:apply")
    }
    private val productos = mockk<ProductsRepository>(relaxed = true) {
        every { products } returns MutableStateFlow(listOf(pan))
        every { categories } returns MutableStateFlow(emptyList())
        every { isLoading } returns MutableStateFlow(false)
        // Sin ninguna regla: la hora del SERVIDOR baja igual.
        every { automaticos } returns MutableStateFlow(AutomaticosGuardados("v1", emptyList(), "2026-12-29T00:30:00Z", "arranque-a", 0, 0))
    }
    private val vales = mockk<com.avoqado.pos.areatickets.data.AreaTicketRepository>(relaxed = true) {
        every { session.checkout } returns MutableStateFlow(null)
        every { session.ventaDuena } returns null
        every { session.current() } returns null
    }

    val caja = CartViewModel(
        productsRepository = productos,
        discountsRepository = mockk<DiscountsRepository>(relaxed = true).also { every { it.discounts } returns catalogo },
        savedCartsRepository = mockk<SavedCartsRepository>(relaxed = true).also { every { it.savedCarts } returns MutableStateFlow(emptyList()) },
        authRepository = mockk<AuthRepository>(relaxed = true).also { every { it.venueSwitched } returns MutableSharedFlow(extraBufferCapacity = 1) },
        secureStorage = memoria,
        activeCartState = mockk(relaxed = true),
        orderRepository = mockk(relaxed = true),
        staffRepository = mockk<StaffRepository>(relaxed = true).also { coEvery { it.getActiveStaff() } returns Result.success(emptyList()) },
        classCheckoutSeed = mockk<ClassCheckoutSeed>(relaxed = true).also { every { it.consume() } returns null },
        validateReferralUseCase = mockk(relaxed = true),
        captureReferralUseCase = mockk(relaxed = true),
        planManager = PlanManager(memoria),
        tableSession = TableSession(),
        customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
        areaTicketRepository = vales,
        walletScanRepository = mockk(relaxed = true),
        ponAutomaticos = PonAutomaticos(productos, memoria, vales, mockk(relaxed = true)).apply {
            instante = { InstanteMonotonico("arranque-a", transcurrido) }
            reloj = { transcurrido }
        },
    ).apply { addProductWithModifiers(pan, quantity = 1, modifiers = emptyList()) }
}

private val EMPLEADOS = Discount(id = "empleados", name = "Empleados", value = 10.0)
private val FELIZ = Discount(id = "feliz", name = "Hora feliz", value = 20.0, daysOfWeek = listOf(1, 2, 3, 4, 5), timeFrom = "17:00", timeUntil = "19:00")
private val ENERO = Discount(id = "enero", name = "Año nuevo", value = 15.0, validFrom = "2027-01-01T06:00:00.000Z")
private val VIEJO = Discount(id = "viejo", name = "Navidad", value = 25.0, validUntil = "2026-12-26T05:59:59.999Z")
private val NOCHE = FELIZ.copy(id = "noche", name = "Noche", timeFrom = "19:00", timeUntil = "21:00")
private val HOY = Discount(id = "hoy", name = "Sólo hoy", value = 5.0, validUntil = "2026-12-29T05:59:59.999Z")
private const val FUERA = "Fuera de horario · lun a vie, de 5:00 pm a 7:00 pm"

/**
 * hz:2eb4740a:D2: un descuento con días u horas no se da fuera de su horario, en las tres listas que ve la cajera o el mesero: la cuenta en
 * Cobrar, un producto en Cobrar y la cuenta de una mesa. En un teléfono de 360 dp.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // medidas de texto y colores reales
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class DescuentoFueraDeHoraPantallaTest(private val lista: Lista) {
    enum class Lista(val alcance: String) { COBRAR("ORDER"), PRODUCTO("ITEM"), MESA("ORDER") }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun listas() = Lista.entries.map { arrayOf<Any>(it) }

        private val SIN_NINGUNO = mapOf(
            Lista.COBRAR to "No hay descuentos predefinidos",
            Lista.PRODUCTO to "Este producto no tiene descuentos propios",
            Lista.MESA to "No hay descuentos de orden configurados.",
        )
    }

    @get:Rule val compose = createComposeRule()

    private lateinit var sucursal: Sucursal
    private var abierta by mutableStateOf(true)
    private lateinit var raiz: View

    @Before fun preparar() {
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofSeconds(1)) // la ficha toma el primer toque como doble
        sucursal = Sucursal()
    }

    // MARK: - La cuenta de la mesa

    /** Los descuentos que salieron hacia la cuenta de la mesa. */
    private val mandados = mutableListOf<String>()
    private var enLaCola = emptyMap<String, String>()
    private var enLaCuenta by mutableStateOf(emptyList<AppliedOrderDiscount>())
    private var conRed = true
    private val repositorio = mockk<TableServiceRepository>(relaxed = true)

    private val mesa by lazy {
        every { repositorio.tables } returns MutableStateFlow(emptyList())
        every { repositorio.ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
        coEvery { repositorio.getOrderDetail(any(), any()) } returns Result.success(OrderDetail(id = "o1", orderNumber = "ORD-1", total = 100.0, version = 3))
        coEvery { repositorio.applyOrderDiscount(any(), any(), any(), any(), any(), any()) } answers {
            mandados += thirdArg<String>()
            Result.success(if (conRed) Aplicado.AHORA else Aplicado.AL_SINCRONIZAR)
        }
        val cola = mockk<SyncOutbox>(relaxed = true)
        every { cola.acks } returns MutableSharedFlow()
        every { cola.pendingCount } returns MutableStateFlow(0)
        coEvery { cola.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
        coEvery { cola.filasSinResolverDeLaOrden(any(), any()) } returns emptyList()
        coEvery { cola.descuentosEnLaCola("v1", any()) } answers { enLaCola }
        val red = mockk<ConnectivityMonitor>(relaxed = true)
        every { red.isConnected } returns MutableStateFlow(conRed)
        every { red.sinRespuesta } returns MutableStateFlow(false)
        val impresion = mockk<PrintConfigRepository>(relaxed = true).also { every { it.getCurrentConfig() } returns PrintConfig() }
        val sesion = TableSession().apply { start(TableSession.Active("t1", "5", "Patio", "o1", "ORD-1", 3, 10000, TableSession.Mode.ORDERING)) }
        val memoria = mockk<SecureStorage>(relaxed = true) {
            every { venueId } returns "v1"
            every { venuePermissions } returns listOf("discounts:apply", "orders:update") // con el segundo se ve «Quitar»
        }
        TableOrderViewModel(
            repositorio, sesion, impresion, mockk(relaxed = true), mockk(relaxed = true), memoria, cola, mockk(relaxed = true), red,
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            draftStore = TableRoundDraftStore(java.nio.file.Files.createTempDirectory("fuera-de-hora").toFile()),
        ).also { it.loadCheck() }
    }

    @After fun cerrar() { if (lista == Lista.MESA) mesa.viewModelScope.cancel() }

    // MARK: - La lista, abierta como en la app

    private fun abrir(vararg descuentos: Discount, oscuro: Boolean = false) {
        sucursal.catalogo.value = descuentos.map { it.copy(scope = lista.alcance) }
        val caja = sucursal.caja
        compose.setContent {
            raiz = LocalView.current.rootView
            AvoqadoTheme(darkTheme = oscuro) {
                if (!abierta) return@AvoqadoTheme
                when (lista) {
                    Lista.COBRAR -> OrderDiscountsContent(caja, caja.discountsRepository)
                    Lista.PRODUCTO -> {
                        val catalogo by sucursal.catalogo.collectAsState()
                        ProductDetailPanel(
                            product = Product(id = "cafe", name = "Café", priceValue = 50.0), isTablet = false, discounts = catalogo,
                            ahora = caja::ahoraDelNegocio, onAddToCart = { _, _, _, _, _, _, id, _ -> mandados += id ?: "ninguno" }, onDismiss = {},
                        )
                    }
                    Lista.MESA -> DescuentosDeLaCuenta(mesa, caja, enLaCuenta) { abierta = false }
                }
            }
        }
        if (lista == Lista.PRODUCTO) aLosDescuentosDelProducto()
        compose.waitForIdle()
    }

    private fun aLosDescuentosDelProducto() {
        compose.onNodeWithText("Descuentos").performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun reabrir() {
        abierta = false
        compose.waitForIdle()
        abierta = true
        compose.waitForIdle()
    }

    /** Lo que tarda la lista abierta en volver a mirar la hora. */
    private fun esperar() { compose.mainClock.advanceTimeBy(16_000); compose.waitForIdle() }

    private fun fila(nombre: String) = compose.onNode(hasText(nombre) and hasClickAction())
    private fun tocar(nombre: String) { fila(nombre).performScrollTo().performClick(); compose.waitForIdle() }
    private fun leer(texto: String) = compose.onNodeWithText(texto, useUnmergedTree = true)
    private fun noSeLee(texto: String) = compose.onAllNodesWithText(texto, substring = true, useUnmergedTree = true).assertCountEquals(0)
    private fun orden(vararg nombres: String) =
        assertEquals(nombres.toList(), nombres.sortedBy { fila(it).getUnclippedBoundsInRoot().top.value })

    /** Los descuentos que quedaron dados: en la venta, elegidos en la ficha del producto o mandados a la cuenta. */
    private fun dados(): List<String> = when (lista) {
        Lista.COBRAR -> listOfNotNull(sucursal.caja.cartState.value.orderDiscount?.id)
        Lista.MESA -> mandados.toList()
        Lista.PRODUCTO -> {
            compose.runOnUiThread { ShadowDialog.getLatestDialog().onBackPressed() } // «Atrás» regresa a la ficha
            compose.onNodeWithText("Agregar al carrito").performClick()
            compose.waitForIdle()
            mandados.toList()
        }
    }

    private fun SemanticsNodeInteraction.medida(): TextLayoutResult =
        mutableListOf<TextLayoutResult>().also { performSemanticsAction(SemanticsActions.GetTextLayoutResult) { f -> f(it) } }.single()

    /** Entero: ni recortado, ni con una palabra partida, ni fuera del ancho de la pantalla. */
    private fun completo(texto: String) {
        val nodo = leer(texto).performScrollTo()
        val c = nodo.getUnclippedBoundsInRoot()
        assertTrue("«$texto» se sale: $c", c.left >= 0.dp && c.right <= 360.dp)
        nodo.medida().run {
            assertTrue("«$texto» sale cortado: $size", !multiParagraph.didExceedMaxLines && size.height >= multiParagraph.height - 1)
            assertTrue("«$texto» sale partido: $size", size.width >= multiParagraph.minIntrinsicWidth.toInt())
        }
    }

    /** El contraste de lo que de verdad quedó pintado, con su transparencia, contra su fondo (WCAG). */
    private fun contraste(texto: String): Float {
        val r = leer(texto).performScrollTo().fetchSemanticsNode().boundsInWindow
        compose.waitForIdle()
        return compose.runOnIdle {
            val vista = ShadowDialog.getLatestDialog()?.window?.decorView ?: raiz
            val foto = Bitmap.createBitmap(vista.width, vista.height, Bitmap.Config.ARGB_8888)
            vista.draw(android.graphics.Canvas(foto))
            fun luz(x: Int, y: Int) = Color(foto.getPixel(x, y)).luminance() + 0.05f
            val fondo = luz(r.left.toInt(), r.top.toInt())
            (r.top.toInt() until r.bottom.toInt()).maxOf { y ->
                (r.left.toInt() until r.right.toInt()).maxOf { x -> luz(x, y).let { maxOf(it, fondo) / minOf(it, fondo) } }
            }
        }
    }

    // MARK: - Lo que promete

    @Test fun `fuera de su hora va al final, en gris, con su razon y sin poder tocarse, y lo terminado no sale`() {
        sucursal.pasan(horas = 2.5)
        abrir(FELIZ, VIEJO, ENERO, EMPLEADOS)

        orden("Empleados", "Hora feliz", "Año nuevo")
        noSeLee("Navidad")
        // En un solo nodo: TalkBack dice el nombre, el valor, la razón y que está deshabilitado.
        compose.onNode(hasText("Hora feliz") and hasText(FUERA) and hasClickAction()).assertIsNotEnabled()
        compose.onNode(hasText("Año nuevo") and hasText("Empieza el vie 1 de enero") and hasClickAction()).assertIsNotEnabled()
        fila("Empleados").assertIsEnabled()

        tocar("Hora feliz")
        tocar("Año nuevo")
        assertEquals(if (lista == Lista.PRODUCTO) listOf("ninguno") else emptyList<String>(), dados())
    }

    @Test fun `en su hora se toca como hoy`() {
        abrir(FELIZ, EMPLEADOS)
        orden("Hora feliz", "Empleados")
        noSeLee("Fuera de horario")
        tocar("Hora feliz")
        assertEquals(listOf("feliz"), dados())
    }

    @Test fun `si la hora termina con la lista abierta, el toque no lo pone y la fila lo dice`() {
        abrir(FELIZ, EMPLEADOS)
        sucursal.pasan(horas = 2.5)
        fila("Hora feliz").assertIsEnabled()

        tocar("Hora feliz")

        orden("Hora feliz", "Empleados") // en gris, sin moverse
        leer(FUERA).assertExists()
        fila("Hora feliz").assertIsNotEnabled()
        assertEquals(if (lista == Lista.PRODUCTO) listOf("ninguno") else emptyList<String>(), dados())
    }

    @Test fun `si llega su hora con la lista abierta, la fila se prende sola y se puede tocar`() {
        abrir(NOCHE, EMPLEADOS)
        orden("Empleados", "Noche")
        fila("Noche").assertIsNotEnabled()

        sucursal.pasan(horas = 0.6)
        esperar()

        noSeLee("Fuera de horario")
        orden("Empleados", "Noche") // no se mueve debajo del dedo
        tocar("Noche")
        assertEquals(listOf("noche"), dados())
    }

    @Test fun `si su hora termina con la lista abierta, la fila se apaga sola y no se mueve`() {
        abrir(FELIZ, EMPLEADOS)
        sucursal.pasan(horas = 2.5)
        esperar()
        fila("Hora feliz").assertIsNotEnabled()
        leer(FUERA).assertExists()
        orden("Hora feliz", "Empleados")
    }

    @Test fun `el que termina con la lista abierta se queda en gris, y al volver a abrirla ya no sale`() {
        abrir(HOY, EMPLEADOS)
        sucursal.pasan(horas = 6.0)
        esperar()
        compose.onNode(hasText("Sólo hoy") and hasText("Ya terminó") and hasClickAction()).assertIsNotEnabled()
        orden("Sólo hoy", "Empleados")

        reabrir()
        if (lista == Lista.PRODUCTO) aLosDescuentosDelProducto()
        noSeLee("Sólo hoy")
        fila("Empleados").assertIsEnabled()
    }

    @Test fun `con todos terminados no dice que no existen`() {
        abrir(VIEJO)
        leer("No hay descuentos disponibles ahora.").assertExists()
        noSeLee(SIN_NINGUNO.getValue(lista))
    }

    @Test fun `sin ninguno dice lo de siempre`() {
        abrir()
        leer(SIN_NINGUNO.getValue(lista)).assertExists()
        noSeLee("No hay descuentos disponibles ahora.")
    }

    @Test fun `con uno puesto y otro terminado no dice que todos estan en la cuenta`() {
        assumeTrue(lista == Lista.MESA)
        enLaCuenta = listOf(AppliedOrderDiscount(id = "e1", name = "Empleados", amount = 10.0, discountId = "empleados"))
        abrir(EMPLEADOS, VIEJO)
        leer("No hay descuentos disponibles ahora.").assertExists()
        noSeLee("Todos los descuentos ya están en la cuenta.")
    }

    @Test fun `el que ya se puso se queda, y se puede quitar fuera de su hora`() {
        if (lista == Lista.MESA) enLaCuenta = listOf(AppliedOrderDiscount(id = "f1", name = "Hora feliz", amount = 20.0, discountId = "feliz"))
        abrir(FELIZ, EMPLEADOS)
        if (lista != Lista.MESA) tocar("Hora feliz")
        val total = sucursal.caja.cartState.value.totalCents
        sucursal.pasan(horas = 2.5)
        if (lista != Lista.PRODUCTO) reabrir() // la elección de la ficha vive en la ficha

        noSeLee("Fuera de horario")
        when (lista) {
            Lista.COBRAR -> {
                assertEquals(listOf(8_000, 8_000), listOf(total, sucursal.caja.cartState.value.totalCents))
                orden("Hora feliz", "Empleados")
                tocar("Hora feliz")
                assertEquals(10_000, sucursal.caja.cartState.value.totalCents)
            }
            Lista.PRODUCTO -> {
                orden("Hora feliz", "Empleados")
                tocar("Hora feliz")
            }
            Lista.MESA -> {
                compose.onNode(hasText("Quitar") and hasClickAction()).assertIsEnabled()
                enLaCuenta = emptyList()
                compose.waitForIdle()
            }
        }
        // Ya sin él, sale fuera de su hora. En la mesa es una fila que no estaba: va al final. En Cobrar es la misma: no se mueve.
        if (lista == Lista.MESA) orden("Empleados", "Hora feliz") else orden("Hora feliz", "Empleados")
        fila("Hora feliz").assertIsNotEnabled()
        leer(FUERA).assertExists()
    }

    @Test fun `elegido en su hora, se agrega aunque la hora termine con la ficha abierta`() {
        assumeTrue(lista == Lista.PRODUCTO)
        abrir(FELIZ)
        tocar("Hora feliz")
        sucursal.pasan(horas = 2.5)
        assertEquals(listOf("feliz"), dados())
    }

    @Test fun `la razon del horario gana a la compra minima y a la aprobacion`() {
        val exigente = FELIZ.copy(minPurchaseAmount = 500.0, requiresApproval = true)
        sucursal.pasan(horas = 2.5)
        abrir(exigente)
        leer(FUERA).assertExists()
        noSeLee("Compra mínima")
        noSeLee("Pide la aprobación")
    }

    @Test fun `el que ya espera en la cola lo sigue diciendo, no su horario`() {
        assumeTrue(lista == Lista.MESA)
        enLaCola = mapOf("i1" to "feliz")
        sucursal.pasan(horas = 2.5)
        abrir(FELIZ, EMPLEADOS)
        orden("Hora feliz", "Empleados")
        leer(SE_APLICARA_AL_SINCRONIZAR).assertExists()
        noSeLee("Fuera de horario")
    }

    @Test fun `sin internet la mesa se comporta igual`() {
        assumeTrue(lista == Lista.MESA)
        conRed = false
        abrir(FELIZ, EMPLEADOS)
        tocar("Hora feliz")
        assertEquals(listOf("feliz"), dados())
        sucursal.pasan(horas = 2.5)
        tocar("Hora feliz")
        assertEquals("el segundo toque ya no salió", listOf("feliz"), dados())
        leer(FUERA).assertExists()
    }

    @Test fun `sin fechas ni horario nada cambia`() {
        sucursal.pasan(horas = 2.5)
        val minimo = EMPLEADOS.copy(id = "minimo", name = "Arriba de 500", minPurchaseAmount = 500.0)
        val gerente = EMPLEADOS.copy(id = "gerente", name = "De gerente", requiresApproval = true)
        abrir(minimo, gerente, EMPLEADOS)
        orden("Arriba de 500", "De gerente", "Empleados")
        listOf("Fuera de horario", "Empieza el").forEach(::noSeLee)
        if (lista == Lista.COBRAR) fila("Arriba de 500").assertIsNotEnabled() else fila("Arriba de 500").assertIsEnabled()
        when (lista) {
            Lista.COBRAR -> leer("Compra mínima $500.00 · faltan $400.00").assertExists()
            Lista.MESA -> leer("Pide la aprobación de un gerente").assertExists()
            Lista.PRODUCTO -> Unit
        }
        tocar("Empleados")
        assertEquals(listOf("empleados"), dados())
    }

    private fun seLee(oscuro: Boolean) {
        RuntimeEnvironment.setFontScale(2f)
        sucursal.pasan(horas = 2.5)
        abrir(FELIZ.copy(name = "Descuento de la tarde para clientes de siempre"), ENERO, EMPLEADOS, oscuro = oscuro)
        listOf(FUERA, "Empieza el vie 1 de enero").forEach {
            completo(it)
            contraste(it).let { c -> assertTrue("«$it» casi no se lee: $c", c >= 4.5f) }
        }
        val (apagado, prendido) = contraste("Año nuevo") to contraste("Empleados")
        assertTrue("el nombre sale en gris: $apagado contra $prendido", apagado < prendido / 2)
    }

    @Test fun `con la letra al doble la razon sale entera y se lee, en claro`() = seLee(oscuro = false)
    @Test fun `con la letra al doble la razon sale entera y se lee, en oscuro`() = seLee(oscuro = true)

    @Test fun `cada fila mide al menos 48 dp de alto`() {
        sucursal.pasan(horas = 2.5)
        abrir(FELIZ, EMPLEADOS)
        listOf("Empleados", "Hora feliz").forEach {
            val alto = fila(it).performScrollTo().fetchSemanticsNode().touchBoundsInRoot.height / 2f // xhdpi
            assertTrue("«$it» mide $alto dp", alto >= 48f)
        }
    }
}

/** hz:2eb4740a:D2: la venta que ya lo tenía no se entera de que terminó su hora. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DescuentoPuestoFueraDeHoraTest {

    /** Con un id como los del SERVIDOR: con otro no viaja como del catálogo. */
    private val feliz = FELIZ.copy(id = "cmxd2eb000001wa5k0e16crf0")

    private fun guardada(descuento: Discount) = SavedCart(
        id = "s1", name = "Venta guardada", orderDiscount = descuento,
        items = listOf(SavedCartItem(productId = "pan", name = "Pan", unitPrice = 10_000, quantity = 1, lineId = "x")),
    )

    @Test fun `una venta guardada lo conserva y cobra igual, fuera de su hora, ya terminado o sin el catalogo`() {
        val sucursal = Sucursal()
        sucursal.pasan(horas = 2.5)
        for (descuento in listOf(feliz, feliz.copy(validUntil = VIEJO.validUntil))) for (catalogo in listOf(listOf(descuento), emptyList())) {
            sucursal.catalogo.value = catalogo
            sucursal.caja.clearCart()
            sucursal.caja.restoreSavedCart(guardada(descuento))
            assertEquals(8_000, sucursal.caja.cartState.value.totalCents)
            assertEquals(feliz.id, sucursal.caja.cartState.value.descuentoDeCatalogoQueViaja)
        }
    }

    @Test fun `una venta guardada por una version anterior toma el horario del catalogo y lo conserva`() {
        val sucursal = Sucursal()
        sucursal.pasan(horas = 2.5)
        sucursal.catalogo.value = listOf(feliz)
        sucursal.caja.clearCart()
        sucursal.caja.restoreSavedCart(guardada(feliz.copy(daysOfWeek = null, timeFrom = null, timeUntil = null)))
        assertEquals(8_000, sucursal.caja.cartState.value.totalCents)
    }
}
