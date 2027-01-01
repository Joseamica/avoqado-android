package com.avoqado.pos.escritorio

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.InternalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.escritorio.ConfiguracionDeAndroid
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.AutomaticosGuardados
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ReglaAutomatica
import com.avoqado.pos.pos.data.model.VariantOption
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.pos.presentation.product.variantes.TextosVariantes
import com.avoqado.pos.tables.data.GrupoDecidido
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.TableRoundDraftStore
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.presentation.TableOrderScreen
import com.avoqado.pos.tables.presentation.TableOrderViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 🔴 DINERO (hz:2eb4740a:D14). Lo que se toca en la cuadrícula, el buscador o la hoja de tallas de una mesa entra con el descuento del cliente
 * de ESA mesa. El catálogo es el `CartViewModel` de la pantalla, que no sabe de la mesa: decidía él, y todo entraba sin el del grupo. Con la
 * pantalla de verdad, en ventana ancha y angosta: son dos llamados distintos de cada pieza.
 */
@OptIn(ExperimentalTestApi::class)
class GrupoAlTocarEnLaMesaTest {
    private val banco = BancoDeEscritorio("Avoqado POS grupo en la mesa")
    private lateinit var catalogo: CartViewModel
    private lateinit var cuenta: TableOrderViewModel

    @AfterTest fun soltar() {
        runCatching { Escritorio.inyector.getInstance(TableSession::class.java).clear() }
        banco.soltar()
    }

    private fun talla(id: String, nombre: String, lugar: Int) = Product(id = id, name = "Playera · $nombre", priceValue = 100.0,
        productGroupId = "g1", productGroupName = "Playera", variantOptions = listOf(VariantOption("Talla", nombre, 0, lugar)))

    private val productos = listOf(Product(id = "cafe", name = "Café", priceValue = 100.0), Product(id = "jugo", name = "Jugo", priceValue = 100.0),
        talla("pl-s", "S", 0), talla("pl-m", "M", 1))

    private val reglas = listOf(
        ReglaAutomatica(id = "todos", name = "Hora feliz", value = 20.0, scope = "ITEM", firma = "firma-todos"),
        ReglaAutomatica(id = "socias", name = "Socias", porcentaje = 30.0, customerGroupId = "grupo-a", requiere = listOf("GRUPO"), scope = "ITEM", firma = "firma-socias"),
    )

    /** El reloj va a mano, como en `EscCierraBuscarEnMesasTest`: la mesa trae uno de 30 s y con `autoAdvance` la prueba no acaba nunca. */
    private fun ComposeUiTest.cuadros() { mainClock.advanceTimeBy(500); waitForIdle() }

    /** El catálogo se agrupa y se busca fuera del hilo de la pantalla. */
    private fun ComposeUiTest.esperar(que: String, listo: () -> Boolean) {
        val hasta = System.nanoTime() + 20_000_000_000
        while (!listo()) {
            check(System.nanoTime() < hasta) { "No pasó: $que" }
            cuadros()
            Thread.sleep(20)
        }
    }

    private fun ComposeUiTest.toca(que: String, m: SemanticsMatcher = hasText(que)) {
        val boton = hasClickAction() and m
        esperar("ver «$que»") { onAllNodes(boton).fetchSemanticsNodes().isNotEmpty() }
        onAllNodes(boton).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        cuadros()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> poner(campo: String, valor: T) = (ProductsRepository::class.java.getDeclaredField(campo).apply { isAccessible = true }
        .get(catalogo.productsRepository) as MutableStateFlow<T>).run { value = valor }

    /** La mesa 5 con [grupo] = el del cliente de su cuenta, como la dejó guardada esta caja; [leida] = la última lectura del SERVIDOR. */
    @OptIn(InternalTestApi::class, InternalComposeUiApi::class)
    private fun mesaDe(grupo: String?, ancho: Int, leida: OrderDetail? = null, prueba: ComposeUiTest.() -> Unit) =
        SkikoComposeUiTest(ancho, 800, density = Density(1f), semanticsOwnerListener = null, coroutineDispatcher = StandardTestDispatcher()).runTest {
            mainClock.autoAdvance = false
            banco.preparar()
            Escritorio.inyector.getInstance(SecureStorage::class.java)
                .saveLogin("ana", "ana@prueba.mx", "Ana", "López", "venue-a", "Local", "local", "OWNER", "a", "r")
            TableRoundDraftStore(Escritorio.contexto).save("venue-a", "o1", emptyList(), emptyMap(), leida, grupo = GrupoDecidido(grupoId = grupo))
            Escritorio.inyector.getInstance(TableSession::class.java).start(
                TableSession.Active(tableId = "t1", tableNumber = "5", areaName = null, orderId = "o1", orderNumber = "ORD-1", version = 1,
                    totalCents = 0, mode = TableSession.Mode.ORDERING), "venue-a")
            setContent {
                CompositionLocalProvider(
                    LocalViewModelStoreOwner provides RaizDeEscritorio, LocalLifecycleOwner provides RaizDeEscritorio, LocalEsEscritorio provides true,
                ) {
                    ConfiguracionDeAndroid(ancho.dp, 800.dp) {
                        AvoqadoTheme(darkTheme = false) {
                            val vm: CartViewModel = hiltViewModel()
                            val mesa: TableOrderViewModel = hiltViewModel()
                            SideEffect { catalogo = vm; cuenta = mesa }
                            TableOrderScreen(isTablet = ancho > 600, onExit = {}, onPagar = {}, onRevisarCobro = {}, viewModel = mesa, catalogViewModel = vm)
                        }
                    }
                }
            }
            cuadros()
            runOnIdle {
                poner("_automaticos", AutomaticosGuardados("venue-a", reglas, Instant.now().toString(), "arranque-a", 0, 0))
                poner("_products", productos)
            }
            esperar("abrir la cuenta") { cuenta.grupoDeLaCuenta == grupo }
            prueba()
        }

    private fun entraron() = cuenta.pending.value.map { (it.item.type as CartItemType.ProductItem).productId to it.item.automatico?.id }

    private fun ComposeUiTest.entra(producto: String) = esperar("que entre $producto") { entraron().any { it.first == producto } }

    private fun ComposeUiTest.porLosTresLados(descuento: String) {
        // La cuadrícula
        toca("Café")
        entra("cafe")
        // El buscador
        toca("Buscar", hasText("Buscar") or hasContentDescription("Buscar"))
        onNode(hasSetTextAction() and isFocused()).performTextInput("jug")
        toca("Jugo")
        entra("jugo")
        // La hoja de tallas
        toca("Playera")
        toca("M")
        toca(TextosVariantes.AGREGAR)
        entra("pl-m")
        assertEquals(listOf("cafe" to descuento, "jugo" to descuento, "pl-m" to descuento), entraron())
    }

    /** «Atrás» con «Enviando…», espere a un cambio de cliente o ya vaya en camino: ofrecía descartar lo que el MESERO ya mandó. */
    private fun ComposeUiTest.atrasNoOfreceDescartar() {
        fun dice(texto: String) = onAllNodes(hasText(texto)).fetchSemanticsNodes().isNotEmpty()
        toca("Café")
        entra("cafe")
        @Suppress("UNCHECKED_CAST") val enviando = TableOrderViewModel::class.java.getDeclaredField("_isSending").apply { isAccessible = true }.get(cuenta) as MutableStateFlow<Boolean>
        runOnIdle { enviando.value = true }
        cuadros()
        toca("Volver", hasContentDescription("Volver"))
        assertEquals(false, dice("Productos sin enviar"))
        assertEquals("La cuenta se está actualizando. Intenta en un momento.", cuenta.blockedNotice.value)
        runOnIdle { enviando.value = false }
        cuadros()
        toca("Volver", hasContentDescription("Volver"))
        esperar("avisar de lo que sí falta por enviar") { dice("Productos sin enviar") }
    }

    @Test fun `atras con Enviando no ofrece descartar lo que ya se mando, en ventana ancha`() = mesaDe(null, 1280) { atrasNoOfreceDescartar() }
    @Test fun `atras con Enviando no ofrece descartar lo que ya se mando, en ventana angosta`() = mesaDe(null, 500) { atrasNoOfreceDescartar() }

    /** Sin internet: la pestaña decía lo de [antes] con el cliente recién elegido, y luego no dejaba quitarlo: lo que falta por enviar seguía rebajado. */
    private fun ComposeUiTest.loElegidoSinInternetSeDiceYSeQuita(antes: String) {
        toca("Café")
        entra("cafe")
        if (onAllNodes(hasClickAction() and hasText("Cliente")).fetchSemanticsNodes().isEmpty()) toca("Ver cuenta", hasText("Ver cuenta", substring = true))
        toca("Cliente")
        fun dice(texto: String) = onAllNodes(hasText(texto)).fetchSemanticsNodes().isNotEmpty()
        fun centro(texto: String) = onAllNodes(hasText(texto)).onFirst().fetchSemanticsNode().boundsInRoot.center.y
        esperar("ver la pestaña") { dice(antes) }
        runOnIdle { cuenta.updateDetails(customerId = "ana", customerGroupId = "grupo-a") }
        esperar("decir que está por subir") { dice("Cambio de cliente por sincronizar") }
        assertEquals(false, dice(antes))
        esperar("rebajar el café") { entraron() == listOf("cafe" to "socias") }
        repeat(2) { // sigue ahí mientras no suba: repetirlo no hace daño
            toca("Quitar")
            esperar("quitarla") { entraron() == listOf("cafe" to "todos") && !cuenta.hayMutacionEnVuelo }
            assertEquals(centro("Cambio de cliente por sincronizar"), centro("Quitar"), 2f, "en la misma fila")
        }
    }

    private val sinCliente = "Sin cliente asignado a la cuenta."
    private val conLupita = OrderDetail(id = "o1", status = "CONFIRMED", paymentStatus = "PENDING", version = 1, customerId = "lupita", customerDisplayName = "Lupita", customerGroup = null)

    @Test fun `el cliente elegido sin internet se dice y se puede quitar, en ventana ancha`() = mesaDe(null, 1280) { loElegidoSinInternetSeDiceYSeQuita(sinCliente) }
    @Test fun `el cliente elegido sin internet se dice y se puede quitar, en ventana angosta`() = mesaDe(null, 500) { loElegidoSinInternetSeDiceYSeQuita(sinCliente) }
    @Test fun `el que se cambio por otro sin internet se puede quitar, en ventana ancha`() = mesaDe(null, 1280, conLupita) { loElegidoSinInternetSeDiceYSeQuita("Lupita") }
    @Test fun `el que se cambio por otro sin internet se puede quitar, en ventana angosta`() = mesaDe(null, 500, conLupita) { loElegidoSinInternetSeDiceYSeQuita("Lupita") }

    @Test fun `con el cliente de un grupo entra con el de su grupo, en ventana ancha`() = mesaDe("grupo-a", 1280) { porLosTresLados("socias") }
    @Test fun `con el cliente de un grupo entra con el de su grupo, en ventana angosta`() = mesaDe("grupo-a", 500) { porLosTresLados("socias") }
    @Test fun `sin cliente entra con el de todos, en ventana ancha`() = mesaDe(null, 1280) { porLosTresLados("todos") }
    @Test fun `sin cliente entra con el de todos, en ventana angosta`() = mesaDe(null, 500) { porLosTresLados("todos") }
}
