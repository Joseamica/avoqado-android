package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.TableSession.Mode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * 🔴 DINERO (hz:427d8cf9:D4). La mesa que llega a «Cobrar» en PAYING con otra venta a medias en el carrito. Hoy las mesas se cobran en su
 * pantalla; a «Cobrar» llega la sesión que se quedó en PAYING (se tocó «Venta nueva» antes de que contestara «liberar mesa», o se rechazó).
 * El cobro completo, hasta la orden que recibe el dinero: `OrderRequestPromotionTest`, «D4».
 */
class MesaQueLlegaACobrarTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val mesas = TableSession()
    private lateinit var vm: CartViewModel

    @Before
    fun setup() {
        mesas.sincronizarContexto("user-1", "venue-1")
        vm = CartPromotionTest().apply { setup() }.createViewModel(tableSession = mesas)
    }

    private fun mesa(numero: String, orden: String, cents: Int) =
        TableSession.Active("mesa-$numero", numero, null, orden, "ORD-$orden", version = 3, totalCents = cents, mode = Mode.PAYING)

    private fun llega(mesa: TableSession.Active) {
        mesas.start(mesa)
        vm.consumePendingTableCobrar()
    }

    private fun renglones() = vm.cartState.value.items.map { it.name to it.totalPrice }

    private fun assertSigueLaVentaDeMostrador(esperados: List<Pair<String, Int>>) {
        assertEquals(esperados, renglones())
        assertEquals("el siguiente cobro sigue su orden", "order-1", vm.resolvePendingSplitOrderForCharge())
        assertNull("con la mesa en PAYING, el siguiente cobro se lo llevaría ella", mesas.current())
        assertEquals(MESA_CON_VENTA_A_MEDIAS, vm.avisoDeVales.value)
        assertEquals("Venta a medio cobrar", tituloDelAviso(MESA_CON_VENTA_A_MEDIAS))
    }

    // ── Venta de mostrador a medio cobrar ─────────────────────────────────────

    @Test
    fun `P1 con la venta cobrada por producto, la mesa no la suelta`() = runTest {
        vm.addProduct(Product(id = "prod-refresco", name = "Refresco", priceValue = 30.0))
        vm.markPendingSplitOrder("order-1")

        llega(mesa("5", "order-mesa", 25000))

        assertSigueLaVentaDeMostrador(listOf("Refresco" to 3000))
    }

    @Test
    fun `P1 con «Saldo pendiente», la mesa deja de estar cobrandose`() = runTest {
        vm.addCustomAmount("Saldo pendiente", 5000)
        vm.markPendingSplitOrder("order-1")

        llega(mesa("5", "order-mesa", 25000))

        assertSigueLaVentaDeMostrador(listOf("Saldo pendiente" to 5000))
    }

    @Test
    fun `el aviso sale una vez aunque la pantalla se vuelva a pintar`() = runTest {
        vm.addCustomAmount("Saldo pendiente", 5000)
        vm.markPendingSplitOrder("order-1")
        llega(mesa("5", "order-mesa", 25000))
        vm.consumeAvisoDeVales()

        vm.consumePendingTableCobrar()

        assertNull(vm.avisoDeVales.value)
        assertEquals(listOf("Saldo pendiente" to 5000), renglones())
    }

    @Test
    fun `la cuenta de la mesa no pierde nada, se vuelve a abrir como estaba`() = runTest {
        vm.addCustomAmount("Saldo pendiente", 5000)
        vm.markPendingSplitOrder("order-1")
        // Abierta sin internet: lo que valen sus rondas sólo lo sabe este aparato.
        val sinRed = mesa("5", "local-1", 12000).copy(isProvisional = true, valorRondasSinRedCents = 12000, meseroNombre = "Ana")
        llega(sinRed)

        val alAbrirla = mesas.abrirDesdePiso("venue-1", sinRed.copy(totalCents = 0, valorRondasSinRedCents = 0, meseroNombre = null))

        assertEquals(sinRed.copy(mode = Mode.ORDERING), alAbrirla)
    }

    // ── Sin venta a medias (hz:f240839f:D14): la cuenta de la mesa tampoco entra a «Cobrar» ─────

    @Test
    fun `P1 la mesa que se quedo cobrando regresa al piso y no pone su importe aqui`() = runTest {
        llega(mesa("5", "order-mesa", 25000))

        assertEquals(emptyList<Pair<String, Int>>(), renglones())
        assertNull("con la mesa en PAYING, el siguiente cobro se lo llevaría ella", mesas.current())
        assertNull("no hay nada que decir", vm.avisoDeVales.value)
    }

    @Test
    fun `P1 la venta de mostrador que ya estaba no se pierde`() = runTest {
        vm.addProduct(Product(id = "prod-refresco", name = "Refresco", priceValue = 30.0))

        llega(mesa("5", "order-mesa", 25000))

        assertEquals(listOf("Refresco" to 3000), renglones())
        assertNull(mesas.current())
        assertNull(vm.avisoDeVales.value)
    }

    // hz:f240839f:D15 (Codex r4): «Cobrar» se quedó abierto, se cobró una mesa y se volvió. Con el cobro abierto no se toca nada; al cerrarlo, sí.
    @Test
    fun `P1 con un cobro abierto la mesa regresa al piso al cerrarlo`() = runTest {
        vm.addProduct(Product(id = "prod-refresco", name = "Refresco", priceValue = 30.0))
        vm.abrirCobro()
        llega(mesa("5", "order-mesa", 25000))
        assertEquals("el cobro abierto no se toca", "order-mesa", mesas.current()?.orderId)

        vm.cerrarCobro(null, null)

        assertNull("con la mesa en PAYING, el siguiente cobro se lo llevaría ella", mesas.current())
        assertEquals(listOf("Refresco" to 3000), renglones())
    }

    @Test
    fun `al reabrirla en Mesas se vuelve a leer su saldo de Avoqado`() = runTest {
        val cuenta = mesa("5", "order-mesa", 25000)
        llega(cuenta)

        val alAbrirla = mesas.abrirDesdePiso("venue-1", cuenta)

        assertEquals(Mode.ORDERING, alAbrirla?.mode)
        assertEquals("puede estar ya pagada", true, alAbrirla?.requiereLecturaServidor)
    }

    @Test
    fun `una mesa pidiendo no se toca`() = runTest {
        llega(mesa("5", "order-mesa", 25000).copy(mode = Mode.ORDERING))

        assertEquals("order-mesa", mesas.current()?.orderId)
    }
}
