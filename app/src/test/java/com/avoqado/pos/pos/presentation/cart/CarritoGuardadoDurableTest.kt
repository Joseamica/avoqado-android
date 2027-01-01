package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.model.SavedCart
import com.avoqado.pos.pos.data.model.SavedCartItem
import com.avoqado.pos.payment.domain.PendientesDeTarjeta
import com.avoqado.pos.payment.domain.VentasCobradasConTarjeta
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.test.advanceUntilIdle

/** Plan 7b (respuestas 9 y 12; r1 #7, r2 R2-1/R2-2, r3 R3-2/R3-4): la copia guardada nunca se pierde ni se cobra dos veces en silencio. */
class CarritoGuardadoDurableTest {
    @get:org.junit.Rule
    val mainDispatcherRule = com.avoqado.pos.MainDispatcherRule()

    private fun createViewModel(repo: SavedCartsRepository): CartViewModel =
        CartPromotionTest().apply { setup() }.createViewModel(repo)

    private fun raizDelRepo(): java.io.File = generateSequence(java.io.File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .first { java.io.File(it, "app/src/main/java").isDirectory }

    private fun carrito(id: String = "s1", cantidad: Int = 1) = SavedCart(id = id, name = "Mesa 5",
        items = listOf(SavedCartItem(productId = "p-cafe", name = "Café", unitPrice = 5000, quantity = cantidad)))

    @Test
    fun `P1 restaurar y matar la app - la copia sigue en disco`() {
        val prefs = PrefsDeDosCapas()
        val repo = SavedCartsRepository(prefs.context)
        assertTrue(repo.saveCart(carrito()))
        createViewModel(repo).restoreSavedCart(repo.savedCarts.value.single())
        assertEquals(listOf("s1"), SavedCartsRepository(prefs.reiniciarProceso().context).savedCarts.value.map { it.id })
    }

    /** hz:0dc01bdd:D3: «Guardar carrito» perdía el tipo y la venta volvía «En el local». */
    @Test
    fun `D3 un carrito guardado como Recoger vuelve como Recoger, tambien si la app se cerro`() {
        val prefs = PrefsDeDosCapas()
        val vm = createViewModel(SavedCartsRepository(prefs.context))
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        vm.setOrderType("PICKUP")
        assertTrue(vm.saveCurrentCart("Ana"))
        assertEquals("la venta siguiente no lo hereda", "DINE_IN", vm.cartState.value.orderType)

        val guardados = SavedCartsRepository(prefs.reiniciarProceso().context)
        val otra = createViewModel(guardados)
        otra.setOrderType("TAKEOUT") // lo que se estaba armando no manda sobre el guardado
        otra.restoreSavedCart(guardados.savedCarts.value.single())
        assertEquals("PICKUP", otra.cartState.value.orderType)
    }

    @Test
    fun `D3 un carrito guardado con una version vieja se lee y vuelve En el local`() {
        val viejo = kotlinx.serialization.json.Json.decodeFromString<SavedCart>(
            """{"id":"s1","name":"Mesa 5","items":[{"productId":null,"name":"Agua","unitPrice":2500,"quantity":1}]}""")
        val vm = createViewModel(SavedCartsRepository(PrefsDeDosCapas().context))
        vm.setOrderType("TAKEOUT")
        vm.restoreSavedCart(viejo)
        assertEquals("DINE_IN", vm.cartState.value.orderType)
    }

    @Test
    fun `P1 re-guardar reemplaza bajo el mismo id - una sola copia, la nueva`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        repo.saveCart(carrito())
        val vm = createViewModel(repo)
        vm.restoreSavedCart(repo.savedCarts.value.single())
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        assertTrue(vm.saveCurrentCart())
        val trasReiniciar = SavedCartsRepository(prefs.reiniciarProceso().context).savedCarts.value
        assertEquals(listOf("s1"), trasReiniciar.map { it.id })
        assertEquals(2, trasReiniciar.single().items.size)
    }

    @Test
    fun `P1 si el disco no confirma el guardado, el carrito sigue en pantalla y la lista no cambia`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        repo.saveCart(carrito())
        prefs.commitFalla = true
        val vm = createViewModel(repo)
        vm.restoreSavedCart(repo.savedCarts.value.single())
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        assertFalse(vm.saveCurrentCart())
        assertEquals(7500, vm.cartState.value.totalCents)
        assertEquals(1, repo.savedCarts.value.single().items.size)
    }

    @Test
    fun `P1 antes de cobrar se marca en disco - si muere entre el cobro y el retiro, reaparece MARCADA y pide confirmacion`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        repo.saveCart(carrito())
        val vm = createViewModel(repo)
        vm.restoreSavedCart(repo.savedCarts.value.single())
        assertTrue(vm.prepararCobroDelCarritoGuardado())
        // el cobro se registró… y el proceso muere antes de aplicarCobroConfirmado
        val tras = SavedCartsRepository(prefs.reiniciarProceso().context)
        val copia = tras.savedCarts.value.single()
        assertNotNull(copia.cobroIniciadoEn)
        assertTrue(createViewModel(tras).restoreSavedCart(copia) is Restauracion.PideConfirmacion)
    }

    @Test
    fun `P1 si el disco no confirma la marca, el cobro no arranca`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        repo.saveCart(carrito())
        val vm = createViewModel(repo)
        vm.restoreSavedCart(repo.savedCarts.value.single())
        prefs.commitFalla = true
        assertFalse(vm.prepararCobroDelCarritoGuardado())
    }

    @Test
    fun `P1 el primer cobro confirmado la retira aunque sea parcial y un segundo parcial no hace nada (R2-2)`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        repo.saveCart(carrito())
        val vm = createViewModel(repo)
        vm.restoreSavedCart(repo.savedCarts.value.single())
        vm.prepararCobroDelCarritoGuardado()
        vm.aplicarCobroConfirmado(splitType = "CUSTOMAMOUNT", paidItemIds = emptySet(), remainingBalanceCents = 2500)
        assertTrue(SavedCartsRepository(prefs.reiniciarProceso().context).savedCarts.value.isEmpty())
        vm.aplicarCobroConfirmado(splitType = "CUSTOMAMOUNT", paidItemIds = emptySet(), remainingBalanceCents = 0)
    }

    @Test
    fun `P1 por producto con saldo 0 y pago completo tambien la retiran`() {
        for (rama in listOf("BYPRODUCT", "FULLPAYMENT")) {
            val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
            repo.saveCart(carrito())
            val vm = createViewModel(repo)
            vm.restoreSavedCart(repo.savedCarts.value.single())
            vm.prepararCobroDelCarritoGuardado()
            val pagados = if (rama == "BYPRODUCT") setOf(vm.cartState.value.items.single().id) else emptySet()
            vm.aplicarCobroConfirmado(splitType = rama, paidItemIds = pagados, remainingBalanceCents = 0)
            assertTrue(rama, SavedCartsRepository(prefs.reiniciarProceso().context).savedCarts.value.isEmpty())
        }
    }

    @Test
    fun `P1 si el disco no confirma el retiro, la copia queda MARCADA en disco - nunca limpia`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        repo.saveCart(carrito())
        val vm = createViewModel(repo)
        vm.restoreSavedCart(repo.savedCarts.value.single())
        vm.prepararCobroDelCarritoGuardado()
        prefs.commitFalla = true
        vm.aplicarCobroConfirmado(splitType = "FULLPAYMENT", paidItemIds = emptySet(), remainingBalanceCents = 0)
        assertNotNull(SavedCartsRepository(prefs.reiniciarProceso().context).savedCarts.value.single().cobroIniciadoEn)
    }

    @Test
    fun `P1 el retiro usa commit - con apply se perderia al morir el proceso`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        repo.saveCart(carrito())
        assertTrue(repo.deleteCart("s1"))
        // sin escribirPendientes(): lo de apply() no llegó a disco
        assertTrue(SavedCartsRepository(prefs.reiniciarProceso().context).savedCarts.value.isEmpty())
    }

    @Test
    fun `restaurar una copia marcada con confirmacion quita la marca en disco`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        repo.saveCart(carrito())
        repo.marcarCobroIniciado("s1", ahora = 1_000L)
        assertTrue(createViewModel(repo).restoreSavedCart(repo.savedCarts.value.single(), confirmado = true) is Restauracion.Hecha)
        assertNull(SavedCartsRepository(prefs.reiniciarProceso().context).savedCarts.value.single().cobroIniciadoEn)
    }

    /** Estática a propósito (`runPrimaryAction` vive en un composable): la marca se escribe ANTES de armar el cobro. */
    @Test
    fun `el cobro marca la copia antes de armarse`() {
        val fuente = java.io.File(raizDelRepo(), "app/src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt").readText()
        val cuerpo = fuente.substringAfter("fun proceedToPayment(")
        val marca = cuerpo.indexOf("prepararCobroDelCarritoGuardado()")
        assertTrue("falta la marca en la puerta común proceedToPayment", marca >= 0)
        assertTrue(marca < cuerpo.indexOf("paymentCartSnapshot = cart.paymentSnapshot()"))
    }

    @Test
    fun `vaciar a mano no la borra`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        repo.saveCart(carrito())
        val vm = createViewModel(repo)
        vm.restoreSavedCart(repo.savedCarts.value.single())
        vm.clearCart()
        assertEquals(1, SavedCartsRepository(prefs.reiniciarProceso().context).savedCarts.value.size)
    }

    @Test
    fun `confirmar no restaura ni limpia la marca si el disco falla`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        assertTrue(repo.saveCart(carrito()))
        assertTrue(repo.marcarCobroIniciado("s1", ahora = 1_000L))
        val vm = createViewModel(repo)
        vm.addCustomAmount(name = "Venta actual", amountCents = 1200)
        prefs.commitFalla = true
        assertTrue(vm.restoreSavedCart(repo.savedCarts.value.single(), confirmado = true) is Restauracion.PideConfirmacion)
        assertEquals(1200, vm.cartState.value.totalCents)
        assertEquals(1_000L, SavedCartsRepository(prefs.reiniciarProceso().context).savedCarts.value.single().cobroIniciadoEn)
    }

    @Test
    fun `commit fallido cambia memoria del proceso pero no publica ni borra la copia en disco`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        assertTrue(repo.saveCart(carrito()))
        prefs.commitFalla = true
        assertFalse(repo.saveCart(carrito(cantidad = 2)))
        assertEquals(1, repo.savedCarts.value.single().items.single().quantity)
        assertEquals(1, SavedCartsRepository(prefs.reiniciarProceso().context).savedCarts.value.single().items.single().quantity)
        val memoria = prefs.context.getSharedPreferences("saved_carts", android.content.Context.MODE_PRIVATE).getString("carts", null)
        assertTrue(memoria!!.contains("\"quantity\":2"))
    }

    @Test
    fun `JSON viejo sin marca conserva cliente y precio`() {
        val prefs = PrefsDeDosCapas()
        assertTrue(prefs.context.getSharedPreferences("saved_carts", android.content.Context.MODE_PRIVATE).edit()
            .putString("carts", """[{"id":"viejo","name":"Venta","attachedCustomerId":"cliente","items":[{"productId":"p","name":"Artículo","unitPrice":5000,"quantity":1}]}]""").commit())
        val repo = SavedCartsRepository(prefs.reiniciarProceso().context)
        val copia = repo.savedCarts.value.single()
        assertNull(copia.cobroIniciadoEn)
        val vm = createViewModel(repo)
        assertEquals(Restauracion.Hecha, vm.restoreSavedCart(copia))
        assertEquals(5000, vm.cartState.value.totalCents)
        assertEquals("cliente", vm.selectedCustomer.value?.id)
        assertEquals("viejo", repo.savedCarts.value.single().id)
    }

    @Test
    fun `la respuesta de A retira solo A y no toca la venta B`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        assertTrue(repo.saveCart(carrito("A")))
        assertTrue(repo.saveCart(carrito("B", cantidad = 2)))
        val vm = createViewModel(repo)
        vm.restoreSavedCart(repo.savedCarts.value.first { it.id == "A" })
        assertTrue(vm.prepararCobroDelCarritoGuardado())
        val cobrado = vm.cartState.value
        assertEquals("A", cobrado.carritoGuardadoId)
        vm.restoreSavedCart(repo.savedCarts.value.first { it.id == "B" })
        val b = vm.cartState.value
        val resultado = vm.aplicarCobroConfirmado("CUSTOMAMOUNT", emptySet(), 2500,
            carritoGuardadoDelCobro = cobrado.carritoGuardadoId)
        assertFalse(resultado.aplicadoAlCarritoActual)
        assertEquals(b, vm.cartState.value)
        assertEquals(listOf("B"), SavedCartsRepository(prefs.reiniciarProceso().context).savedCarts.value.map { it.id })
        vm.aplicarCobroConfirmado("FULLPAYMENT", emptySet(), 0, carritoGuardadoDelCobro = cobrado.carritoGuardadoId)
        assertEquals(b, vm.cartState.value)
        assertEquals(listOf("B"), SavedCartsRepository(prefs.reiniciarProceso().context).savedCarts.value.map { it.id })
    }

    @Test
    fun `la baja del vendedor deja la venta en su copia guardada, y la siguiente nace aparte`() = kotlinx.coroutines.test.runTest {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        assertTrue(repo.saveCart(carrito("A")))
        val staff = io.mockk.mockk<com.avoqado.pos.pos.data.StaffRepository>()
        io.mockk.coEvery { staff.getActiveStaff() } returns Result.success(listOf(
            com.avoqado.pos.pos.data.StaffMember(id = "staff-99", firstName = "Jose", lastName = "Tester")))
        val vm = CartPromotionTest().apply { setup() }.createViewModel(repo, staff)
        advanceUntilIdle()
        vm.restoreSavedCart(repo.savedCarts.value.single())
        io.mockk.coEvery { staff.getActiveStaff() } returns Result.success(listOf(
            com.avoqado.pos.pos.data.StaffMember(id = "user-1", firstName = "Ana", lastName = "Q")))
        vm.fetchStaff()
        advanceUntilIdle()
        // hz:7f6c365e:D5: la venta ya no se vacía; pasa a quien entró y sigue siendo la de su copia.
        assertEquals("user-1", vm.cartState.value.selectedStaffId)
        assertEquals("A", vm.cartState.value.carritoGuardadoId)
        assertTrue(vm.saveCurrentCart())
        vm.addCustomAmount(name = "Venta nueva", amountCents = 700)
        assertTrue(vm.saveCurrentCart())
        val despues = SavedCartsRepository(prefs.reiniciarProceso().context).savedCarts.value
        assertEquals(2, despues.size)
        assertEquals(5000, despues.single { it.id == "A" }.items.single().unitPrice)
        assertEquals(700, despues.single { it.id != "A" }.items.single().unitPrice)
    }

    @Test
    fun `dividir entra por la misma puerta durable y el callback usa el snapshot`() {
        val fuente = java.io.File(raizDelRepo(), "app/src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt").readText()
        val split = fuente.substringAfter("// Split payment sheet").substringBefore("// Save cart success toast")
        assertTrue(split.contains("proceedToPayment()"))
        assertFalse(split.contains("showPaymentFlow = true"))
        assertTrue(fuente.contains("carritoGuardadoDelCobro = completion.carritoGuardadoDelCobro"))
        assertTrue(fuente.contains("if (!cobro.aplicadoAlCarritoActual) return@PaymentFlowScreen"))
    }
    @Test fun `venta sin guardar A no puede cerrar ni tocar B aunque ambas copias sean null`() {
        val repo = SavedCartsRepository(PrefsDeDosCapas().context)
        val vm = createViewModel(repo)
        vm.addCustomAmount(name = "A", amountCents = 10000)
        val a = vm.cartState.value
        vm.clearCart()
        vm.addCustomAmount(name = "B", amountCents = 2500)
        val b = vm.cartState.value
        assertNotEquals(a.identidadDeVenta, b.identidadDeVenta)
        val result = vm.aplicarCobroConfirmado("FULLPAYMENT", emptySet(), 0,
            carritoGuardadoDelCobro = a.carritoGuardadoId, identidadDeVentaDelCobro = a.identidadDeVenta)
        assertFalse(result.aplicadoAlCarritoActual)
        assertEquals(b, vm.cartState.value)
    }

    @Test fun `retirar copia A no cambia identidad del saldo ni impide la segunda parte real de A`() {
        val repo = SavedCartsRepository(PrefsDeDosCapas().context)
        assertTrue(repo.saveCart(carrito("A", cantidad = 2)))
        val vm = createViewModel(repo)
        vm.restoreSavedCart(repo.savedCarts.value.single())
        val a = vm.cartState.value
        assertTrue(vm.prepararCobroDelCarritoGuardado())
        val primera = vm.aplicarCobroConfirmado("CUSTOMAMOUNT", emptySet(), 6000,
            carritoGuardadoDelCobro = "A", identidadDeVentaDelCobro = a.identidadDeVenta)
        assertTrue(primera.aplicadoAlCarritoActual)
        assertEquals(6000, vm.cartState.value.totalCents)
        assertEquals(a.identidadDeVenta, vm.cartState.value.identidadDeVenta)
        assertNull(vm.cartState.value.carritoGuardadoId)
        assertTrue(repo.savedCarts.value.isEmpty())
        val segunda = vm.aplicarCobroConfirmado("FULLPAYMENT", emptySet(), 0,
            carritoGuardadoDelCobro = null, identidadDeVentaDelCobro = a.identidadDeVenta)
        assertTrue(segunda.ventaTerminada)
        assertNotEquals(a.identidadDeVenta, vm.cartState.value.identidadDeVenta)
        vm.addCustomAmount(name = "B", amountCents = 3000)
        val b = vm.cartState.value
        assertFalse(vm.aplicarCobroConfirmado("FULLPAYMENT", emptySet(), 0,
            carritoGuardadoDelCobro = null, identidadDeVentaDelCobro = a.identidadDeVenta).aplicadoAlCarritoActual)
        assertEquals(b, vm.cartState.value)
    }

    @Test fun `restaurar otra copia renueva identidad incluso si se restaura el mismo id`() {
        val repo = SavedCartsRepository(PrefsDeDosCapas().context)
        assertTrue(repo.saveCart(carrito("A")))
        val vm = createViewModel(repo)
        vm.restoreSavedCart(repo.savedCarts.value.single())
        val a = vm.cartState.value.identidadDeVenta
        vm.restoreSavedCart(repo.savedCarts.value.single())
        assertNotEquals(a, vm.cartState.value.identidadDeVenta)
    }


    // D1 (vales-ciclo, 26-oct): emitir el vale de un carrito guardado retira su copia, como el cobro confirmado. Antes la copia
    // seguía en «Carritos guardados» y restaurarla (aun tras reiniciar) dejaba emitir OTRO vale por la misma mercancía.
    @Test
    fun `D1 emitir el vale de un carrito guardado retira su copia y no reaparece tras reiniciar`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        repo.saveCart(carrito())
        val vm = createViewModel(repo)
        vm.restoreSavedCart(repo.savedCarts.value.single())
        assertTrue(vm.prepararCobroDelCarritoGuardado())
        val copia = vm.cartState.value.carritoGuardadoId

        vm.retirarCopiaDelVale(copia)

        assertEquals(emptyList<String>(), SavedCartsRepository(prefs.reiniciarProceso().context).savedCarts.value.map { it.id })
        assertNull(vm.cartState.value.carritoGuardadoId)
    }

    // D2 (vales-ciclo, Codex r6 #3): guardar y restaurar conserva el id de cada renglón. El servidor reconoce un vale por su
    // llave y sus renglones (`clientLineId`): con ids nuevos, el carrito restaurado «como estaba» chocaba con 409 y la única
    // salida era vaciarlo, dejando huérfano el vale cuya respuesta se perdió.
    @Test
    fun `D2 guardar y restaurar conserva el id de cada renglon - tambien tras reiniciar`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        val vm = createViewModel(repo)
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        vm.addCustomAmount(name = "Pan", amountCents = 1500)
        val ids = vm.cartState.value.items.map { it.id }
        assertTrue(vm.saveCurrentCart())

        val tras = SavedCartsRepository(prefs.reiniciarProceso().context)
        val otra = createViewModel(tras)
        otra.restoreSavedCart(tras.savedCarts.value.single())

        assertEquals(ids, otra.cartState.value.items.map { it.id })
    }

    // D2 (vales-ciclo, Codex r7 #3) y tablero D3: el renglón pesado se guarda CON su peso. Sin él volvía a precio de 1 kg (se
    // cobraba de más) y el SERVIDOR no reconocía el vale del carrito restaurado.
    @Test
    fun `D2 guardar y restaurar conserva el peso - el total no cambia`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        val vm = createViewModel(repo)
        val jamon = com.avoqado.pos.pos.data.model.Product(
            id = "jamon", name = "Jamón serrano", priceValue = 420.0, soldByWeight = true, unit = "KILOGRAM",
        )
        vm.addProductByWeight(jamon, 0.435)
        val total = vm.cartState.value.totalCents
        assertTrue(vm.saveCurrentCart())

        val tras = SavedCartsRepository(prefs.reiniciarProceso().context)
        val otra = createViewModel(tras)
        otra.restoreSavedCart(tras.savedCarts.value.single())

        assertEquals(0.435, otra.cartState.value.items.single().weightKg!!, 0.0)
        assertEquals(total, otra.cartState.value.totalCents)
    }

    // ── hz:83064746:D5: la tarjeta se aprobó TARDE, con la cajera ya fuera del cobro. Esa VENTA no se cobra dos veces. ──

    /** El disco de los cobros con tarjeta (la lógica pura de producción) y el servicio REAL encima, como en la tableta. */
    private class Tarjetas(ss: com.avoqado.pos.core.data.local.SecureStorage) {
        var pendientes: String? = null
        var ventas: String? = null
        val servicio: com.avoqado.pos.payment.data.TerminalPaymentService
        init {
            io.mockk.every { ss.pendingCardChargesJson } answers { pendientes }
            io.mockk.every { ss.ventasCobradasConTarjetaJson } answers { ventas }
            io.mockk.every { ss.persistCobroQueSiPaso(any(), any(), any(), any()) } answers {
                pendientes = PendientesDeTarjeta.agregar(pendientes, firstArg(), secondArg(), thirdArg(), cobrado = true, cobradoEn = arg(3))
                PendientesDeTarjeta.ventaDe(thirdArg())?.let {
                    ventas = VentasCobradasConTarjeta.anotar(ventas, firstArg(), it, PendientesDeTarjeta.creadoEn(thirdArg()) ?: arg(3))
                }
                true
            }
            io.mockk.every { ss.removePendingCardCharge(any()) } answers { pendientes = PendientesDeTarjeta.quitar(pendientes, firstArg()) }
            io.mockk.every { ss.olvidarVentaCobrada(any()) } answers { ventas = VentasCobradasConTarjeta.quitar(ventas, firstArg()); true }
            servicio = com.avoqado.pos.payment.data.TerminalPaymentService(ss, okhttp3.OkHttpClient())
        }

        /** La cajera mandó la tarjeta de esa [venta] y salió con «queda pendiente». */
        fun mandada(id: String, venta: String, en: Long = 1_000L) {
            pendientes = PendientesDeTarjeta.agregar(pendientes, id, null,
                org.json.JSONObject().put("requestId", id).put("ventaLocal", venta).put("creadoEn", en).toString())
        }

        fun aprobadaTarde(id: String) =
            assertTrue(servicio.aplicarDesenlaceTardio(id, com.avoqado.pos.payment.domain.CardChargeOutcome.Charged("pay-$id")))
    }

    private fun arnes() = CartPromotionTest().apply { setup() }
    private fun CartPromotionTest.conTarjetas(repo: SavedCartsRepository, t: Tarjetas = Tarjetas(secureStorage)) =
        t to createViewModel(repo, terminal = t.servicio)
    private fun CartViewModel.venta() = cartState.value.llaveParaLaMaquina

    @Test
    fun `D5 la venta que la tarjeta pago tarde no se restaura ni confirmando, guardada antes o despues y tras reiniciar`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        val arnes = arnes()
        val (t, vm) = arnes.conTarjetas(repo)
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        t.mandada("r1", vm.venta())
        assertTrue(vm.saveCurrentCart()) // guardada ANTES de que se apruebe
        vm.addCustomAmount(name = "Pan", amountCents = 900)
        t.mandada("r2", vm.venta())
        t.aprobadaTarde("r2")
        assertTrue(vm.saveCurrentCart()) // guardada DESPUÉS
        vm.addCustomAmount(name = "Otra venta", amountCents = 700)
        assertTrue(vm.saveCurrentCart())
        t.aprobadaTarde("r1")

        val tras = SavedCartsRepository(prefs.reiniciarProceso().context)
        val otra = arnes.createViewModel(tras, terminal = t.servicio)
        val (ajena, despues, antes) = tras.savedCarts.value
        for (copia in listOf(antes, despues)) for (confirmado in listOf(false, true)) {
            assertEquals(Restauracion.YaCobrado(1_000L), otra.restoreSavedCart(copia, confirmado = confirmado))
            assertTrue(otra.cartState.value.isEmpty)
        }
        assertEquals("la otra venta no se cobró", Restauracion.Hecha, otra.restoreSavedCart(ajena))
    }

    @Test
    fun `D5 la venta en pantalla no vuelve a abrir el cobro ni se deja para despues, y otra venta con lo mismo si`() =
        kotlinx.coroutines.test.runTest {
            val (t, vm) = arnes().conTarjetas(SavedCartsRepository(PrefsDeDosCapas().context))
            vm.addCustomAmount(name = "Agua", amountCents = 2500)
            t.mandada("rechazada", vm.venta())
            assertTrue(t.servicio.aplicarDesenlaceTardio("rechazada", com.avoqado.pos.payment.domain.CardChargeOutcome.NotCharged("Rechazada por el banco")))
            assertNull("un rechazo no frena", vm.avisoDeYaCobrado())
            t.mandada("r1", vm.venta())
            t.aprobadaTarde("r1")
            assertTrue(vm.avisoDeYaCobrado()!!.contains("ya se cobró con tarjeta"))
            assertEquals(ResultadoPagarDespues.Error(vm.avisoDeYaCobrado()!!), vm.createPayLaterOrder("cliente-1"))
            vm.clearCart()
            vm.addCustomAmount(name = "Agua", amountCents = 2500)
            assertNull("la misma mercancía en otra venta sí se cobra", vm.avisoDeYaCobrado())
        }

    @Test
    fun `D5 Entendido y los 10 minutos solo quitan el aviso, la venta sigue pagada`() {
        val (t, vm) = arnes().conTarjetas(SavedCartsRepository(PrefsDeDosCapas().context))
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        t.mandada("r1", vm.venta(), en = System.currentTimeMillis() - 11 * 60_000) // salió hace 11 min
        t.aprobadaTarde("r1")
        t.servicio.reconocerCobro("r1") // «Entendido»
        assertTrue(t.servicio.cobrosConTarjetaDelNegocio(null).isEmpty())
        assertNotNull(vm.yaCobradoConTarjeta())
    }

    @Test
    fun `D5 el saldo de una venta partida es la misma venta, y al terminarla la siguiente es otra`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        val (t, vm) = arnes().conTarjetas(repo)
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        vm.addCustomAmount(name = "Pan", amountCents = 1000)
        val venta = vm.venta()
        assertTrue(vm.saveCurrentCart())
        vm.restoreSavedCart(repo.savedCarts.value.single())
        assertEquals("restaurar no abre otra venta", venta, vm.venta())
        vm.aplicarCobroConfirmado(null, emptySet(), remainingBalanceCents = 1500) // abono A, aplicado por su cobro
        assertEquals("el saldo sigue siendo esa venta", venta, vm.venta())
        assertNull(vm.yaCobradoConTarjeta())
        t.mandada("rB", venta)
        t.aprobadaTarde("rB") // abono B: la cajera ya se había ido
        assertNotNull("C no se cobra encima de B", vm.avisoDeYaCobrado())

        vm.aplicarCobroConfirmado(null, emptySet(), remainingBalanceCents = 0)
        assertNotEquals("la venta siguiente es otra", venta, vm.venta())
        vm.addCustomAmount(name = "Café", amountCents = 3000)
        assertNull(vm.avisoDeYaCobrado())
    }

    @Test
    fun `D5 la venta que vuelve de la tarjeta de regalo es la misma`() {
        val (t, vm) = arnes().conTarjetas(SavedCartsRepository(PrefsDeDosCapas().context))
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        val venta = vm.venta()
        val foto = vm.fotoDeLaVenta()
        vm.clearCart()
        assertTrue(vm.restaurarFoto(foto))
        assertEquals(venta, vm.venta())
        t.mandada("r1", venta)
        t.aprobadaTarde("r1")
        assertNotNull(vm.avisoDeYaCobrado())
    }

    @Test
    fun `D5 guardado con la tarjeta todavia en duda avisa al restaurarlo`() {
        val repo = SavedCartsRepository(PrefsDeDosCapas().context)
        val (t, vm) = arnes().conTarjetas(repo)
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        t.mandada("r1", vm.venta())
        assertTrue(vm.saveCurrentCart())
        assertEquals(Restauracion.PideConfirmacion(1_000L), vm.restoreSavedCart(repo.savedCarts.value.single()))
    }

    @Test
    fun `D5 cobrar una venta en duda pregunta primero y encuentra lo aprobado tarde`() = kotlinx.coroutines.test.runTest {
        val terminal = io.mockk.mockk<com.avoqado.pos.payment.data.TerminalPaymentService>(relaxed = true)
        val vm = arnes().createViewModel(SavedCartsRepository(PrefsDeDosCapas().context), terminal = terminal)
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        val venta = vm.venta()
        assertFalse("sin duda no hay espera", vm.tieneCobroEnDuda())
        io.mockk.every { terminal.hayDudaDe(venta) } returns true
        io.mockk.every { terminal.ventaCobradaEn(venta) } returns 1_000L
        io.mockk.coEvery { terminal.revisarDudasDe(setOf(venta)) } answers {
            io.mockk.every { terminal.ventaYaCobrada(venta) } returns true; Unit
        }
        assertTrue(vm.tieneCobroEnDuda())
        vm.revisarCobroEnDuda()
        assertEquals(1_000L, vm.yaCobradoConTarjeta())
    }

    @Test
    fun `D5 r3-1 Pagar despues de una venta en duda pregunta primero y la frena si la tarjeta si paso`() = kotlinx.coroutines.test.runTest {
        val terminal = io.mockk.mockk<com.avoqado.pos.payment.data.TerminalPaymentService>(relaxed = true)
        val vm = arnes().createViewModel(SavedCartsRepository(PrefsDeDosCapas().context), terminal = terminal)
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        val venta = vm.venta()
        io.mockk.every { terminal.hayDudaDe(venta) } returns true
        io.mockk.every { terminal.ventaCobradaEn(venta) } returns 1_000L
        io.mockk.coEvery { terminal.revisarDudasDe(setOf(venta)) } answers {
            io.mockk.every { terminal.ventaYaCobrada(venta) } returns true; Unit
        }
        assertEquals(ResultadoPagarDespues.Error(textoVentaYaCobrada(1_000L)), vm.createPayLaterOrder("cliente-1"))
        io.mockk.coVerify(exactly = 1) { terminal.revisarDudasDe(setOf(venta)) }
        assertEquals("la venta sigue en pantalla", venta, vm.venta())
        assertFalse(vm.cartState.value.isEmpty)
    }

    @Test
    fun `D5 r4-4 la venta pagada con tarjeta se suelta solo con su copia guardada ya retirada`() = kotlinx.coroutines.test.runTest {
        val terminal = io.mockk.mockk<com.avoqado.pos.payment.data.TerminalPaymentService>(relaxed = true)
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        repo.saveCart(carrito())
        val vm = arnes().createViewModel(repo, terminal = terminal)
        vm.restoreSavedCart(repo.savedCarts.value.single())
        prefs.commitFalla = true
        vm.aplicarCobroConfirmado(splitType = "FULLPAYMENT", paidItemIds = emptySet(), remainingBalanceCents = 0, cobrosConTarjeta = listOf("req-1"))
        io.mockk.verify(exactly = 0) { terminal.adoptarCobro(any()) }

        prefs.commitFalla = false
        vm.aplicarCobroConfirmado(splitType = "FULLPAYMENT", paidItemIds = emptySet(), remainingBalanceCents = 0, carritoGuardadoDelCobro = "s1", cobrosConTarjeta = listOf("req-1"))
        io.mockk.verify(exactly = 1) { terminal.adoptarCobro("req-1") }
    }

    @Test
    fun `D5 con el SERVIDOR mudo la caja espera 5 segundos y no mas`() = kotlinx.coroutines.test.runTest {
        val terminal = io.mockk.mockk<com.avoqado.pos.payment.data.TerminalPaymentService>(relaxed = true)
        io.mockk.coEvery { terminal.revisarDudasDe(any()) } coAnswers { kotlinx.coroutines.awaitCancellation() }
        val vm = arnes().createViewModel(SavedCartsRepository(PrefsDeDosCapas().context), terminal = terminal)
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        vm.revisarCobroEnDuda()
        assertEquals(5_000L, testScheduler.currentTime)
        assertNull(vm.yaCobradoConTarjeta())
    }

    /** Visto en la tableta el 30-dic: la terminal registró su cobro 10 s después de salir el aviso y la caja no se enteró. */
    @Test
    fun `D11 con el aviso a la vista la caja sigue preguntando hasta saber que la tarjeta si paso`() = kotlinx.coroutines.test.runTest {
        val terminal = io.mockk.mockk<com.avoqado.pos.payment.data.TerminalPaymentService>(relaxed = true)
        val vm = arnes().createViewModel(SavedCartsRepository(PrefsDeDosCapas().context), terminal = terminal)
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        val venta = vm.venta()
        var preguntas = 0
        io.mockk.every { terminal.hayDudaDe(venta) } answers { preguntas < 3 }
        io.mockk.coEvery { terminal.revisarDudasDe(setOf(venta)) } answers { preguntas++; Unit }

        vm.seguirPreguntandoPorLaTarjeta()

        assertEquals("se detiene al saberlo", 3, preguntas)
        assertEquals("una cada 3 s, nunca dos a la vez", 9_000L, testScheduler.currentTime)
    }

    @Test
    fun `D5 al abrir Carritos guardados se pregunta por sus ventas`() {
        val repo = SavedCartsRepository(PrefsDeDosCapas().context)
        val terminal = io.mockk.mockk<com.avoqado.pos.payment.data.TerminalPaymentService>(relaxed = true)
        val vm = arnes().createViewModel(repo, terminal = terminal)
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        val venta = vm.venta()
        assertTrue(vm.saveCurrentCart())
        vm.revisarCarritosEnDuda()
        io.mockk.coVerify(exactly = 1) { terminal.revisarDudasDe(setOf(venta)) }
    }

    /** Codex caja r3 #2: la lista y los avisos se repintan con lo que sabe la caja, no sólo con la consulta que hizo el carrito. */
    @Test
    fun `D11 el carrito vuelve a leer cuando la caja se entera por otro lado`() {
        val (t, vm) = arnes().conTarjetas(SavedCartsRepository(PrefsDeDosCapas().context))
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        t.mandada("r1", vm.venta())
        val antes = vm.revisionDeTarjetas.value
        t.aprobadaTarde("r1")
        assertTrue(vm.revisionDeTarjetas.value > antes)
        assertNotNull(vm.yaCobradoConTarjeta())
    }

    @Test
    fun `D6 r1-10 con tu propio PIN la venta a medias y su saldo conservan a su vendedor, y la siguiente ya es tuya`() {
        val arnes = CartPromotionTest().apply { setup() }
        var elegido: Pair<String, String>? = null // «Vendiendo» de la sesión, como en `SecureStorage`
        io.mockk.every { arnes.secureStorage.selectedStaffIdForCurrentVenue } answers { elegido?.first }
        io.mockk.every { arnes.secureStorage.selectedStaffNameForCurrentVenue } answers { elegido?.second }
        io.mockk.every { arnes.secureStorage.saveSelectedStaffForCurrentVenue(any(), any()) } answers {
            elegido = firstArg<String>() to secondArg<String>()
        }
        io.mockk.every { arnes.secureStorage.userFirstName } returns "Ana"
        io.mockk.every { arnes.secureStorage.userLastName } returns null
        val vm = arnes.createViewModel(SavedCartsRepository(PrefsDeDosCapas().context))
        vm.selectStaff("maria", "María")
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        elegido = null // ANA vuelve a entrar con SU PIN: entrar suelta lo elegido (D66)
        vm.venderComoLaSesion()
        assertEquals("la venta a medias sigue como estaba", "maria", vm.cartState.value.selectedStaffId)
        assertNull("r3-6: y no vuelve a quedar elegida", elegido)
        vm.aplicarCobroConfirmado(splitType = "EQUALPARTS", paidItemIds = emptySet(), remainingBalanceCents = 1_000)
        assertEquals("r2-10: el saldo sigue a su nombre", "maria", vm.cartState.value.selectedStaffId)
        vm.aplicarCobroConfirmado(splitType = "EQUALPARTS", paidItemIds = emptySet(), remainingBalanceCents = 0)
        assertEquals("la siguiente venta es de quien entró", "user-1", vm.cartState.value.selectedStaffId)
        assertEquals("Ana", vm.cartState.value.selectedStaffName)
        vm.selectStaff("maria", "María")
        elegido = null
        vm.venderComoLaSesion()
        assertEquals("sin venta, vuelves a vender tú", "user-1", vm.cartState.value.selectedStaffId)

        // r4-6: también si la venta de María se termina pagando por producto.
        vm.selectStaff("maria", "María")
        vm.addCustomAmount(name = "Pan", amountCents = 1500)
        elegido = null
        vm.venderComoLaSesion()
        val pan = vm.cartState.value.items.single().id
        vm.aplicarCobroConfirmado(splitType = "BYPRODUCT", paidItemIds = setOf(pan), remainingBalanceCents = 0)
        assertTrue(vm.cartState.value.isEmpty)
        assertEquals("la siguiente venta es de quien entró", "user-1", vm.cartState.value.selectedStaffId)
    }

    /** Estática a propósito: mientras se revisa el cobro anterior, la pistola no agrega nada a la venta que se va a cobrar. */
    @Test
    fun `D5 r1-6 el lector no entra mientras se revisa el cobro anterior`() {
        val fuente = java.io.File(raizDelRepo(), "app/src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt").readText()
        val lectura = fuente.substringAfter("val manejarLectura:").substringBefore("val manejarCodigo:")
        val usos = Regex("codigoEntraALaVenta\\(([^\n]*)").findAll(lectura).map { it.groupValues[1] }.toList()
        assertEquals(2, usos.size)
        usos.forEach { assertTrue(it, it.contains("revisionDelCobroAnterior != null")) }
        // hz:f61f7158:D1: ni con el cobro de otra cuenta encima; las dos veces, porque esa ventana puede abrirse mientras se consulta el código.
        usos.forEach { assertTrue(it, it.contains("cobrandoOtraCuenta()")) }
    }

    /** Estática a propósito, como la de arriba: la puerta común revisa lo ya cobrado ANTES de armar el cobro. */
    @Test
    fun `D5 la puerta comun del cobro revisa lo ya pagado con tarjeta`() {
        val fuente = java.io.File(raizDelRepo(), "app/src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt").readText()
        val cuerpo = fuente.substringAfter("fun proceedToPayment(")
        val guarda = cuerpo.indexOf("avisoDeYaCobrado()")
        assertTrue("falta la guarda en proceedToPayment", guarda >= 0)
        assertTrue(guarda < cuerpo.indexOf("prepararCobroDelCarritoGuardado()"))
        val pregunta = cuerpo.indexOf("tieneCobroEnDuda()")
        assertTrue("primero se pregunta por la duda", pregunta in 0 until guarda)
        // D11: lo que consta se dice antes que «no sabemos», y las dos antes de armar el cobro.
        val avisa = cuerpo.indexOf("tarjetaSinConfirmar = it")
        assertTrue("falta avisar que nadie sabe si pasó", avisa in guarda until cuerpo.indexOf("prepararCobroDelCarritoGuardado()"))
    }

    @Test
    fun `D11 una tarjeta que nadie sabe si paso se le dice a la cajera con su importe, y sin ella no hay aviso`() {
        val terminal = io.mockk.mockk<com.avoqado.pos.payment.data.TerminalPaymentService>(relaxed = true)
        val vm = arnes().createViewModel(SavedCartsRepository(PrefsDeDosCapas().context), terminal = terminal)
        vm.addCustomAmount(name = "Agua", amountCents = 3000)
        assertNull(vm.avisoDeTarjetaSinConfirmar())
        io.mockk.every { terminal.porConfirmarDe(vm.venta()) } returns listOf(
            com.avoqado.pos.payment.data.ContextoDeCobro("r1", venueId = "v1", terminalId = "t1", orderId = null, amountCents = 3000, tipCents = 600),
        )
        assertEquals(
            "La tarjeta de $36.00 de esta venta quedó sin confirmar. Si la terminal dice que se aprobó, no la cobres otra vez.",
            vm.avisoDeTarjetaSinConfirmar(),
        )
    }

    /** Codex caja r1 #4 y r2 #5: ni la tarjeta en duda ni la copia guardada del cliente anterior se le pegan al siguiente. */
    @Test
    fun `D11 quitar a mano lo ultimo de una venta con la tarjeta en duda es Vaciar, y sin tarjeta o quedando algo es la misma`() {
        val repo = SavedCartsRepository(PrefsDeDosCapas().context)
        val (t, vm) = arnes().conTarjetas(repo)
        vm.addCustomAmount(name = "Agua", amountCents = 3000)
        vm.addCustomAmount(name = "Pan", amountCents = 2000)
        assertTrue(vm.saveCurrentCart())
        val copia = repo.savedCarts.value.single()
        assertEquals(Restauracion.Hecha, vm.restoreSavedCart(copia))
        vm.setSelectedCustomer("ana", "Ana")
        val venta = vm.venta()
        t.mandada("r1", venta)

        assertTrue(vm.quitarPorElCajero(vm.cartState.value.items.first().id))
        assertEquals("todavía queda algo: la misma venta", venta, vm.venta())
        assertTrue(vm.quitarPorElCajero(vm.cartState.value.items.single().id))
        assertTrue(vm.cartState.value.isEmpty)
        assertTrue("la siguiente venta estrena llave", venta != vm.venta())
        assertNull(vm.selectedCustomer.value)
        vm.addCustomAmount(name = "Otra venta", amountCents = 700)
        assertTrue(vm.saveCurrentCart())
        assertEquals("la copia de la otra venta sigue", setOf(5000, 700), repo.savedCarts.value.map { c -> c.items.sumOf { it.unitPrice * it.quantity } }.toSet())

        vm.addCustomAmount(name = "Sin tarjeta", amountCents = 100)
        val sinTarjeta = vm.venta()
        assertTrue(vm.quitarPorElCajero(vm.cartState.value.items.single().id))
        assertEquals("sin tarjeta de por medio, como siempre", sinTarjeta, vm.venta())
    }

    /** Codex caja r2 #3 y #4, estática: la respuesta que llega con el aviso abierto lo cambia, y «Usar puntos» también avisa. */
    @Test
    fun `D11 el aviso de la tarjeta se vuelve a leer cuando se sabe algo nuevo, en las tres ventanas`() {
        val checkout = java.io.File(raizDelRepo(), "app/src/main/java/com/avoqado/pos/pos/presentation/checkout")
        val cobrar = java.io.File(checkout, "CheckoutScreen.kt").readText()
        val alTerminar = cobrar.substringAfter("LaunchedEffect(revisionDeTarjetas) {").substringBefore("var ")
        assertTrue(alTerminar, alTerminar.contains("avisoDeTarjetaSinConfirmar()") && alTerminar.contains("avisoDeYaCobrado()"))
        for (ventana in listOf("ShortcutsGridView.kt", "UsarPuntosModal.kt")) {
            val fuente = java.io.File(checkout, ventana).readText()
            assertTrue(ventana, Regex("remember\\(cartState, .*\\) \\{ cartViewModel.avisoDeTarjetaSinConfirmar\\(\\) \\}").containsMatchIn(fuente) && fuente.contains("revisionDeTarjetas"))
        }
    }

    /** Codex caja r1 #3, estática como las de arriba: aceptar vale para ESE toque; quien cancela antes de cobrar lo vuelve a leer. */
    @Test
    fun `D11 Cobrar de todas formas vale para ese toque y no espera otra vez al servidor`() {
        val fuente = java.io.File(raizDelRepo(), "app/src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt").readText()
        assertTrue(fuente.contains("if (!aunSinConfirmar) cartViewModel.avisoDeTarjetaSinConfirmar()"))
        val boton = fuente.substringAfter("text = \"Cobrar de todas formas\"").substringBefore("fullWidth")
        assertTrue(boton, boton.contains("proceedToPayment(dudaRevisada = true, aunSinConfirmar = true)"))
        assertEquals("nadie más lo salta", 1, Regex("aunSinConfirmar = true").findAll(fuente).count())
    }
}
