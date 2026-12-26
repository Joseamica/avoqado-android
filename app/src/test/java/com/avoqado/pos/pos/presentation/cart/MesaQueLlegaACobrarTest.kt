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

    @Test
    fun `cobrado el saldo, la mesa se cobra normal`() = runTest {
        vm.addCustomAmount("Saldo pendiente", 5000)
        vm.markPendingSplitOrder("order-1")
        llega(mesa("5", "order-mesa", 25000))
        vm.aplicarCobroConfirmado(splitType = "FULLPAYMENT", paidItemIds = emptySet(), remainingBalanceCents = 0)
        vm.markPendingSplitOrder(null)

        llega(mesa("5", "order-mesa", 25000))

        assertEquals(listOf("Cuenta Mesa 5" to 25000), renglones())
        assertEquals(Mode.PAYING, mesas.current()?.mode)
    }

    // ── Una mesa a medio dividir ──────────────────────────────────────────────

    /** Se cobró una parte de la mesa: su sesión y el carrito quedan con lo que falta, como en `CheckoutScreen`. */
    private fun cobrarParteDeLaMesa(falta: Int) {
        vm.aplicarCobroConfirmado(splitType = "CUSTOMAMOUNT", paidItemIds = emptySet(), remainingBalanceCents = falta)
        mesas.updateRemaining(falta)
        vm.markPendingSplitOrder(null)
    }

    @Test
    fun `la misma mesa a medio dividir sigue con su saldo`() = runTest {
        llega(mesa("5", "order-a", 10000))
        cobrarParteDeLaMesa(falta = 6000)

        vm.consumePendingTableCobrar()

        assertEquals(listOf("Saldo pendiente" to 6000), renglones())
        assertEquals(Mode.PAYING, mesas.current()?.mode)
        assertNull(vm.avisoDeVales.value)
    }

    @Test
    fun `la misma mesa abierta sin red sigue con su saldo cuando Avoqado le da su id`() = runTest {
        llega(mesa("5", "local-1", 10000).copy(isProvisional = true))
        cobrarParteDeLaMesa(falta = 6000)
        mesas.promoteProvisional("local-1", "order-a", "ORD-1", 4)

        vm.consumePendingTableCobrar()

        assertEquals(listOf("Saldo pendiente" to 6000), renglones())
    }

    @Test
    fun `P1 el saldo de una mesa no se le cobra a otra mesa`() = runTest {
        llega(mesa("5", "order-a", 10000))
        cobrarParteDeLaMesa(falta = 6000)

        llega(mesa("7", "order-b", 25000))

        assertEquals(listOf("Cuenta Mesa 7" to 25000), renglones())
        assertEquals("order-b", mesas.current()?.orderId)
    }

    @Test
    fun `P1 otra cuenta de la misma mesa no hereda el importe de la anterior`() = runTest {
        llega(mesa("5", "order-a", 10000))

        llega(mesa("5", "order-b", 25000))

        assertEquals(listOf("Cuenta Mesa 5" to 25000), renglones())
    }
}
