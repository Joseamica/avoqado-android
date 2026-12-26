package com.avoqado.pos.pos

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.StoredVenue
import com.avoqado.pos.core.data.network.RefrescoExclusivo
import com.avoqado.pos.payment.PrefsEnMemoria
import com.avoqado.pos.payment.data.PayLaterQueue
import com.avoqado.pos.payment.data.PayLaterRow
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.model.SavedCart
import com.avoqado.pos.pos.presentation.cart.CartPromotionTest
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * D8 (tablero hz:fa2343a0:D8): cambiar de sucursal BORRABA todos los carritos guardados del aparato, también las ventas que
 * «Pagar después» había pasado ahí. Ahora cada carrito se queda con su sucursal y se enseña sólo en ella, como en iOS.
 */
class CarritosGuardadosPorSucursalTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val disco = PrefsEnMemoria()
    private var venue: String? = "venue-A"
    private val storage = mockk<SecureStorage>(relaxed = true) {
        every { venueId } answers { venue }
        every { refreshSiSigue(any(), any()) } returns null
        every { switchVenue(any()) } answers { venue = firstArg<StoredVenue>().id; true }
    }

    private fun carrito(id: String, venueId: String? = null) = SavedCart(id = id, name = "Ana", items = emptyList(), venueId = venueId)

    private fun auth(carritos: SavedCartsRepository) = AuthRepository(
        apiService = mockk(relaxed = true),
        secureStorage = storage,
        productsRepository = mockk(relaxed = true),
        discountsRepository = mockk(relaxed = true),
        promotionsRepository = mockk(relaxed = true),
        tpvSettingsRepository = mockk(relaxed = true),
        savedCartsRepository = carritos,
        inventoryRepository = mockk(relaxed = true),
        transactionRepository = mockk(relaxed = true),
        notificationsRepository = mockk(relaxed = true),
        refrescoExclusivo = RefrescoExclusivo(),
    )

    @Test
    fun `P1 cambiar de sucursal y regresar conserva los carritos guardados de cada una`() = runTest {
        val carritos = SavedCartsRepository(disco.context, storage)
        assertTrue(carritos.saveCart(carrito("a1", "venue-A")))

        auth(carritos).switchVenue(StoredVenue(id = "venue-B", name = "Sucursal B"))

        assertEquals("el de A no se enseña en B", emptyList<String>(), carritos.deLaSucursal.value.map { it.id })
        assertEquals("pero no se borró", listOf("a1"), carritos.savedCarts.value.map { it.id })
        assertTrue(carritos.saveCart(carrito("b1", "venue-B")))
        assertEquals(listOf("b1"), carritos.deLaSucursal.value.map { it.id })

        auth(carritos).switchVenue(StoredVenue(id = "venue-A", name = "Sucursal A"))

        assertEquals(listOf("a1"), carritos.deLaSucursal.value.map { it.id })
        assertEquals("y la app que se vuelve a abrir en A los encuentra", listOf("a1"),
            SavedCartsRepository(disco.context, storage).deLaSucursal.value.map { it.id })
    }

    @Test
    fun `P1 un carrito guardado por la version anterior, sin sucursal, se queda con la sucursal que se deja`() = runTest {
        assertTrue(SavedCartsRepository(disco.context).saveCart(carrito("viejo")))
        val carritos = SavedCartsRepository(disco.context, storage)
        assertEquals("en A, donde se guardó, se ve", listOf("viejo"), carritos.deLaSucursal.value.map { it.id })

        auth(carritos).switchVenue(StoredVenue(id = "venue-B", name = "Sucursal B"))

        assertEquals(emptyList<String>(), carritos.deLaSucursal.value.map { it.id })
        assertEquals("se anotó en el disco", listOf("venue-A"),
            SavedCartsRepository(disco.context, storage).savedCarts.value.map { it.venueId })
        venue = "venue-A"
        carritos.alCambiarLaSesion()
        assertEquals(listOf("viejo"), carritos.deLaSucursal.value.map { it.id })
    }

    @Test
    fun `P1 un carrito viejo que la app encuentra sin sesion se queda con la primera sucursal que entra`() {
        assertTrue(SavedCartsRepository(disco.context).saveCart(carrito("viejo"))) // versión anterior
        venue = null
        val carritos = SavedCartsRepository(disco.context, storage) // la versión nueva abre sin sesión: no sabe de quién es

        venue = "venue-A"
        carritos.alCambiarLaSesion() // entra A: como antes, lo guardado antes de salir se ve aquí
        assertEquals(listOf("viejo"), carritos.deLaSucursal.value.map { it.id })
        venue = null
        carritos.alCambiarLaSesion()
        venue = "venue-B"
        carritos.alCambiarLaSesion()

        assertEquals("ya no se muda", emptyList<String>(), carritos.deLaSucursal.value.map { it.id })
        assertEquals(listOf("venue-A"), SavedCartsRepository(disco.context, storage).savedCarts.value.map { it.venueId })
    }

    @Test
    fun `P2 si el disco falla al anotar la sucursal, en memoria ya queda bien y el siguiente guardado la escribe`() {
        assertTrue(SavedCartsRepository(disco.context).saveCart(carrito("viejo"))) // versión anterior
        disco.discoSano = false
        val carritos = SavedCartsRepository(disco.context, storage) // abre en A y no lo puede anotar en el disco

        venue = "venue-B"
        carritos.alCambiarLaSesion()
        assertEquals(emptyList<String>(), carritos.deLaSucursal.value.map { it.id })

        disco.discoSano = true
        assertTrue(carritos.saveCart(carrito("b1", "venue-B")))
        assertEquals(listOf("b1" to "venue-B", "viejo" to "venue-A"),
            SavedCartsRepository(disco.context, storage).savedCarts.value.map { it.id to it.venueId })
    }

    @Test
    fun `P1 el carrito que se guarda nace con la sucursal de la sesion y se ve en Carritos guardados`() = runTest {
        venue = "venue-1"
        val carritos = SavedCartsRepository(disco.context, storage)
        assertTrue(carritos.saveCart(carrito("de-otra", "venue-X")))
        val cart = CartPromotionTest().apply { setup() }.createViewModel(carritos)
        cart.addCustomAmount(name = "A", amountCents = 10000)

        assertTrue(cart.saveCurrentCart("Ana"))

        assertEquals(listOf("venue-1", "venue-X"), carritos.savedCarts.value.map { it.venueId })
        assertEquals("la lista de la pantalla sólo trae los de la sucursal", listOf("venue-1"), cart.savedCarts.value.map { it.venueId })
    }

    // ── hz:e218a244:D1: entra OTRA persona con su PIN y la pantalla se rehace; la venta a medias ya no se borra sin avisar. ──

    @Test
    fun `P2 al entrar otra persona la venta a medias queda en Carritos guardados con su aviso`() = runTest {
        venue = "venue-1"
        val carritos = SavedCartsRepository(disco.context, storage)
        val cart = CartPromotionTest().apply { setup() }.createViewModel(carritos)
        cart.addCustomAmount(name = "A", amountCents = 11500)

        val aviso = cart.guardarAlEntrarOtraPersona()

        assertEquals(com.avoqado.pos.pos.presentation.cart.ventaGuardadaAlCambiarDePersona("$115.00"), aviso)
        assertEquals(listOf(11500), carritos.savedCarts.value.map { it.items.sumOf { i -> i.unitPrice * i.quantity } })
        assertTrue("la venta salió del carrito vivo", cart.cartState.value.isEmpty)
    }

    @Test
    fun `P2 con el cobro abierto no se guarda y el aviso dice que revise si se cobro`() = runTest {
        val carritos = SavedCartsRepository(disco.context, storage)
        val cart = CartPromotionTest().apply { setup() }.createViewModel(carritos)
        cart.addCustomAmount(name = "A", amountCents = 11500)
        cart.abrirCobro()

        assertEquals(
            com.avoqado.pos.pos.presentation.cart.ventaNoGuardadaAlCambiarDePersona(
                "$115.00", "Tenía un cobro en curso: revisa en «Ventas» si se cobró antes de volver a capturarla.",
            ),
            cart.guardarAlEntrarOtraPersona(),
        )
        assertTrue(carritos.savedCarts.value.isEmpty())
    }

    @Test
    fun `P1 con un cobro parcial Cambiar usuario se frena antes del PIN y sin venta no`() = runTest {
        val carritos = SavedCartsRepository(disco.context, storage)
        val cart = CartPromotionTest().apply { setup() }.createViewModel(carritos)
        assertEquals("sin venta, se cambia", null, cart.motivoParaNoCambiarDePersona())
        cart.addCustomAmount(name = "Saldo pendiente", amountCents = 5750)
        assertEquals("una venta normal se guarda sola al entrar otra persona", null, cart.motivoParaNoCambiarDePersona())

        cart.markPendingSplitOrder("orden-con-abono")

        assertEquals(com.avoqado.pos.pos.presentation.cart.VENTA_A_MEDIAS_NO_SE_GUARDA, cart.motivoParaNoCambiarDePersona())
    }

    /** hz:427d8cf9:D4 (auditoría del código r1 #4): decía «Termina el cobro…», y «Cerrar sesión» y la sucursal soltaban la venta. */
    @Test
    fun `P1 con el cobro del resto abierto el motivo sigue siendo la venta a medio cobrar`() = runTest {
        val cart = CartPromotionTest().apply { setup() }.createViewModel(SavedCartsRepository(disco.context, storage))
        cart.addCustomAmount(name = "Shampoo", amountCents = 5750)
        cart.abrirCobro()
        assertEquals("sin abono se pide terminar el cobro", "Termina el cobro en curso antes de cambiar de usuario.", cart.motivoParaNoCambiarDePersona())

        cart.markPendingSplitOrder("orden-con-abono")

        assertEquals(com.avoqado.pos.pos.presentation.cart.VENTA_A_MEDIAS_NO_SE_GUARDA, cart.motivoParaNoCambiarDePersona())
    }

    /** hz:427d8cf9:D4 (auditoría del código r1 #3): sólo se reconocía «Saldo pendiente»; «Por producto» quedan los productos. */
    @Test
    fun `P1 una venta a medio cobrar por producto no es reposo y el bloqueo de pantalla no la tapa`() = runTest {
        val conAbono = com.avoqado.pos.bloqueo.PantallaDelPos.carritoConAbono
        val cart = CartPromotionTest().apply { setup() }.createViewModel(SavedCartsRepository(disco.context, storage))
        cart.addCustomAmount(name = "Shampoo", amountCents = 5750)
        advanceUntilIdle()
        assertFalse("una venta sin cobrar sí es reposo", conAbono.value)

        cart.markPendingSplitOrder("orden-con-abono")
        advanceUntilIdle()
        assertTrue(conAbono.value)

        cart.clearCart()
        advanceUntilIdle()
        assertFalse(conAbono.value)
    }

    @Test
    fun `P2 sin venta a medias no hay nada que guardar ni aviso`() = runTest {
        val carritos = SavedCartsRepository(disco.context, storage)
        val cart = CartPromotionTest().apply { setup() }.createViewModel(carritos)

        assertEquals(null, cart.guardarAlEntrarOtraPersona())
        assertTrue(carritos.savedCarts.value.isEmpty())
    }

    @Test
    fun `P1 la cuenta de una mesa que se esta cobrando no se copia, sigue en su mesa`() = runTest {
        val carritos = SavedCartsRepository(disco.context, storage)
        val cart = CartPromotionTest().apply { setup() }.createViewModel(carritos, tableSession = mesaCobrandose())
        cart.consumePendingTableCobrar()
        assertEquals(listOf("Cuenta Mesa 5"), cart.cartState.value.items.map { it.name })

        assertEquals(null, cart.guardarAlEntrarOtraPersona())

        assertTrue("la copia se cobraría aparte y la mesa seguiría debiendo", carritos.savedCarts.value.isEmpty())
    }

    @Test
    fun `P1 el saldo de una mesa tras un abono tampoco se copia`() = runTest {
        val carritos = SavedCartsRepository(disco.context, storage)
        val cart = CartPromotionTest().apply { setup() }.createViewModel(carritos, tableSession = mesaCobrandose())
        cart.addCustomAmount(name = "Saldo pendiente", amountCents = 25000)

        assertEquals(null, cart.guardarAlEntrarOtraPersona())

        assertTrue("la copia se cobraría aparte y la mesa seguiría debiendo", carritos.savedCarts.value.isEmpty())
    }

    @Test
    fun `P2 con la mesa cobrandose una venta de mostrador si se guarda`() = runTest {
        val carritos = SavedCartsRepository(disco.context, storage)
        val cart = CartPromotionTest().apply { setup() }.createViewModel(carritos, tableSession = mesaCobrandose())
        cart.addCustomAmount(name = "A", amountCents = 11500)

        assertEquals(com.avoqado.pos.pos.presentation.cart.ventaGuardadaAlCambiarDePersona("$115.00"), cart.guardarAlEntrarOtraPersona())
        assertEquals(1, carritos.savedCarts.value.size)
    }

    /** hz:f240839f:D14: antes la copia se llevaba también la cuenta de la mesa y se podía cobrar dos veces. */
    @Test
    fun `P1 la cuenta de una mesa con otro producto encima no se copia y el aviso dice por que`() = runTest {
        val carritos = SavedCartsRepository(disco.context, storage)
        val cart = CartPromotionTest().apply { setup() }.createViewModel(carritos, tableSession = mesaCobrandose())
        cart.consumePendingTableCobrar()
        cart.addCustomAmount(name = "A", amountCents = 5000)

        assertEquals(
            com.avoqado.pos.pos.presentation.cart.ventaNoGuardadaAlCambiarDePersona(
                "$500.00", "Traía la cuenta de una mesa, que sigue en «Mesas»: vuelve a capturar lo demás.",
            ),
            cart.guardarAlEntrarOtraPersona(),
        )
        assertTrue(carritos.savedCarts.value.isEmpty())
    }

    private fun mesaCobrandose() = com.avoqado.pos.tables.data.TableSession().apply {
        start(
            com.avoqado.pos.tables.data.TableSession.Active(
                tableId = "t5", tableNumber = "5", areaName = null, orderId = "o5", orderNumber = "ORD-5", version = 1, totalCents = 45000,
                mode = com.avoqado.pos.tables.data.TableSession.Mode.PAYING,
            ),
        )
    }

    @Test
    fun `P1 un carrito de la version anterior queda anotado al abrir la app, aunque el cambio de sucursal se corte a medias`() {
        assertTrue(SavedCartsRepository(disco.context).saveCart(carrito("viejo")))
        SavedCartsRepository(disco.context, storage) // la versión nueva abre en A

        venue = "venue-B" // cambia a B y la app muere antes de avisarles a los carritos (Codex r1 #1)
        val alVolverAAbrir = SavedCartsRepository(disco.context, storage)

        assertEquals(emptyList<String>(), alVolverAAbrir.deLaSucursal.value.map { it.id })
        assertEquals(listOf("venue-A"), alVolverAAbrir.savedCarts.value.map { it.venueId })
    }

    @Test
    fun `P1 una venta por recuperar de una version anterior pasa a guardados con la sucursal de su fila`() = runTest {
        val carritos = SavedCartsRepository(disco.context, storage)
        val cola = PayLaterQueue(PrefsEnMemoria().context, mockk(relaxed = true), storage, carritos, mockk(relaxed = true))
            .apply { io = Dispatchers.Unconfined }
        cola.guardar(PayLaterRow(
            id = "pay-later:1", venueId = "venue-A", staffId = "staff-1", customerId = "cli-1", customerName = "Ana",
            totalEsperadoCents = 10000, cuerpo = "{}", carritoGuardadoId = null, creadaEn = 1L,
            estado = PayLaterRow.Estado.RECUPERAR, venta = carrito("venta-1"),
        ))

        cola.mantenimientoLocal()

        assertEquals("Codex r1 #2", listOf("venta-1" to "venue-A"), carritos.savedCarts.value.map { it.id to it.venueId })
        assertTrue(cola.filas.value.isEmpty())
    }

    @Test
    fun `P1 si la sesion se borra mientras se guarda, el carrito se queda con la sucursal en que se armo`() {
        val carritos = SavedCartsRepository(disco.context, storage)
        assertTrue(carritos.saveCart(carrito("a1", "venue-A")))
        venue = null // una renovación rechazada borró la sesión en otro hilo; su aviso todavía no llega (Codex r2 #1)
        assertTrue(carritos.saveCart(carrito("nuevo")))
        assertTrue("re-guardar sin sucursal conserva la de su copia", carritos.saveCart(carrito("a1")))

        val alVolverAAbrir = SavedCartsRepository(disco.context, storage) // la app muere y abre sin sesión
        venue = "venue-B"
        alVolverAAbrir.alCambiarLaSesion() // entra B

        assertEquals(emptyList<String>(), alVolverAAbrir.deLaSucursal.value.map { it.id })
        assertEquals(listOf("a1" to "venue-A", "nuevo" to "venue-A"), alVolverAAbrir.savedCarts.value.map { it.id to it.venueId })
    }

    @Test
    fun `P2 sin ninguna sesion conocida no se guarda un carrito sin duena`() {
        venue = null
        val carritos = SavedCartsRepository(disco.context, storage)

        assertEquals(false, carritos.saveCart(carrito("nuevo")))
        assertTrue("con su sucursal sí", carritos.saveCart(carrito("con-duena", "venue-A")))
        assertEquals(listOf("con-duena"), carritos.savedCarts.value.map { it.id })
    }

    // ── hz:77a30fe8:D8: el SERVIDOR cerró la sesión (sucursal suspendida, llave vencida). Para cuando se guarda, la sesión ya no
    //    tiene sucursal: lo que se compara con ella usa la última conocida. ──

    /** La caja de «Centro» con una venta de $115 en «Cobrar»; [cerrar] es el cierre forzado de su sesión. */
    private inner class CajaDeCentro {
        private var venueId: String? = "venue-1"
        private val base = CartPromotionTest().apply { setup() }
        val storage = base.secureStorage.also { s ->
            every { s.venueId } answers { this@CajaDeCentro.venueId }
            every { s.venuesList } returns listOf(StoredVenue(id = "venue-1", name = "Centro"), StoredVenue(id = "venue-2", name = "Norte"))
            every { s.giftCardRequestsJson } returns null
        }
        val carritos = SavedCartsRepository(disco.context, storage)
        val cart = base.createViewModel(carritos).apply { addCustomAmount(name = "A", amountCents = 11500) }

        fun cerrar(): String? { venueId = null; return cart.guardarAlEntrarOtraPersona() }
    }

    @Test
    fun `P1 D8 al cerrarse la sesion la venta queda guardada en SU sucursal y el aviso la nombra`() = runTest {
        val caja = CajaDeCentro()

        val aviso = caja.cerrar()

        assertEquals(
            "La venta de $115.00 que estaba en «Cobrar» quedó en «Carritos guardados» de Centro. La verás cuando entres a esa sucursal y pueda vender.",
            aviso,
        )
        assertEquals(listOf("venue-1"), caja.carritos.savedCarts.value.map { it.venueId })
    }

    @Test
    fun `P1 D8 al cerrarse la sesion con un cobro abierto no se guarda y dice en las Ventas de que sucursal revisar`() = runTest {
        val caja = CajaDeCentro()
        caja.cart.abrirCobro()

        assertEquals(
            "La venta de $115.00 que estaba en «Cobrar» no se pudo guardar. " +
                "Tenía un cobro en curso: revisa en «Ventas» de Centro si se cobró antes de volver a capturarla.",
            caja.cerrar(),
        )
        assertTrue("cobrarla otra vez desde «Carritos guardados» sería doble cobro", caja.carritos.savedCarts.value.isEmpty())
    }

    @Test
    fun `P1 D8 al cerrarse la sesion una venta con abono no se guarda`() = runTest {
        val caja = CajaDeCentro()
        caja.cart.markPendingSplitOrder("orden-con-abono")

        assertTrue(caja.cerrar().orEmpty().endsWith(com.avoqado.pos.pos.presentation.cart.VENTA_A_MEDIAS_NO_SE_GUARDA))
        assertTrue(caja.carritos.savedCarts.value.isEmpty())
    }

    @Test
    fun `P1 D8 al cerrarse la sesion una venta ya cobrada no deja copia ni aviso`() = runTest {
        val caja = CajaDeCentro()
        caja.cart.finalizarVenta() // lo que hace el cobro confirmado

        assertEquals(null, caja.cerrar())
        assertTrue(caja.carritos.savedCarts.value.isEmpty())
    }

    @Test
    fun `P1 D8 al cerrarse la sesion una venta con su pago con saldo por recuperar no se guarda`() = runTest {
        val caja = CajaDeCentro()
        every { caja.storage.giftCardRequestsJson } returns pagoConSaldoPorRecuperar("venue-1")

        assertTrue(caja.cerrar().orEmpty().endsWith(com.avoqado.pos.giftcards.domain.TextosDeTarjetas.NO_SE_PUDO_RECUPERAR))
        assertTrue(caja.carritos.savedCarts.value.isEmpty())
    }

    @Test
    fun `P1 D8 el pago con saldo por recuperar de OTRA sucursal no impide guardar esta venta`() = runTest {
        val caja = CajaDeCentro()
        every { caja.storage.giftCardRequestsJson } returns pagoConSaldoPorRecuperar("venue-2")

        caja.cerrar()

        assertEquals(1, caja.carritos.savedCarts.value.size)
    }

    private fun pagoConSaldoPorRecuperar(venueId: String): String {
        val solicitud = com.avoqado.pos.giftcards.domain.SolicitudDeTarjeta(
            tipo = "GIFT_CARD_REDEEM", llave = "k", venueId = venueId, creadaEn = 1, cuerpo = "{}", mandado = true, nuevaCuenta = true,
            foto = "{}",
        )
        val crudo = com.avoqado.pos.giftcards.domain.SolicitudesDeTarjeta.run { reservarEntrega(agregar(null, solicitud), "k") }
        assertEquals("la fila de la prueba debe ser una entrega por recuperar", 1,
            com.avoqado.pos.giftcards.domain.SolicitudesDeTarjeta.reservas(crudo).size)
        return crudo!!
    }
}
