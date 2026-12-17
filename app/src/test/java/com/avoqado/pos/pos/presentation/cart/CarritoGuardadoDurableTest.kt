package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.model.SavedCart
import com.avoqado.pos.pos.data.model.SavedCartItem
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
    fun `la baja del vendedor no vincula la venta siguiente a la copia anterior`() = kotlinx.coroutines.test.runTest {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        assertTrue(repo.saveCart(carrito("A")))
        val staff = io.mockk.mockk<com.avoqado.pos.pos.data.StaffRepository>()
        io.mockk.coEvery { staff.getActiveStaff() } returns Result.success(listOf(
            com.avoqado.pos.pos.data.StaffMember(id = "staff-99", firstName = "Jose", lastName = "Tester")))
        val vm = CartPromotionTest().apply { setup() }.createViewModel(repo, staff)
        advanceUntilIdle()
        vm.restoreSavedCart(repo.savedCarts.value.single())
        io.mockk.coEvery { staff.getActiveStaff() } returns Result.success(emptyList())
        vm.fetchStaff()
        advanceUntilIdle()
        assertTrue(vm.cartState.value.isEmpty)
        assertNull(vm.cartState.value.carritoGuardadoId)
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
        assertNull(result.referralPendiente)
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

    // ── hz:83064746:D5: la tarjeta se aprobó TARDE, con la cajera ya fuera del cobro. Ese carrito no se cobra dos veces. ──

    private fun CartViewModel.renglones() = cartState.value.items.map { it.id }.toSet()

    @Test
    fun `D5 el carrito que la tarjeta ya pago no se restaura ni confirmando, tampoco tras reiniciar`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        val vm = createViewModel(repo)
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        val pagados = vm.renglones()
        assertTrue(vm.saveCurrentCart())
        vm.addCustomAmount(name = "Otra venta", amountCents = 900)
        assertTrue(vm.saveCurrentCart())

        assertTrue(repo.marcarCobrados(pagados, enMs = 1_000L))

        val tras = SavedCartsRepository(prefs.reiniciarProceso().context)
        val (ajeno, pagado) = tras.savedCarts.value
        assertEquals(1_000L, pagado.cobradoConTarjetaEn)
        assertNull("la otra venta no está cobrada", ajeno.cobradoConTarjetaEn)
        val otra = createViewModel(tras)
        for (confirmado in listOf(false, true)) {
            assertEquals(Restauracion.YaCobrado(1_000L), otra.restoreSavedCart(pagado, confirmado = confirmado))
            assertTrue(otra.cartState.value.isEmpty)
        }
        assertEquals(Restauracion.Hecha, otra.restoreSavedCart(ajeno))
    }

    @Test
    fun `D5 guardar el carrito DESPUES de que la tarjeta paso tambien nace cobrado`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        val vm = createViewModel(repo)
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        assertTrue(repo.marcarCobrados(vm.renglones(), enMs = 1_000L))
        assertTrue(vm.saveCurrentCart())
        assertEquals(1_000L, SavedCartsRepository(prefs.reiniciarProceso().context).savedCarts.value.single().cobradoConTarjetaEn)
    }

    @Test
    fun `D5 el carrito en pantalla que la tarjeta ya pago no vuelve a abrir el cobro`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        val vm = createViewModel(repo)
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        assertNull(vm.yaCobradoConTarjeta())
        repo.marcarCobrados(vm.renglones(), enMs = 1_000L)
        assertEquals(1_000L, vm.yaCobradoConTarjeta())
        vm.clearCart()
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        assertNull("la misma mercancía en otra venta sí se cobra", vm.yaCobradoConTarjeta())
    }

    @Test
    fun `D5 el saldo de una venta partida se sigue cobrando`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        val vm = createViewModel(repo)
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        vm.addCustomAmount(name = "Pan", amountCents = 1000)
        val agua = vm.cartState.value.items.first { it.name == "Agua" }.id
        repo.marcarCobrados(setOf(agua), enMs = 1_000L) // «Por producto»: la tarjeta pagó el agua, a tiempo
        vm.aplicarCobroConfirmado("BYPRODUCT", setOf(agua), remainingBalanceCents = 1000)
        assertNull(vm.yaCobradoConTarjeta())
        assertEquals(1000, vm.cartState.value.totalCents)
    }

    @Test
    fun `D5 guardado con la tarjeta todavia en duda avisa al restaurarlo`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        val arnes = CartPromotionTest().apply { setup() }
        val vm = arnes.createViewModel(repo)
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        val contexto = org.json.JSONObject().put("requestId", "r1").put("creadoEn", 1_000L)
            .put("renglones", org.json.JSONArray(vm.renglones()))
        io.mockk.every { arnes.secureStorage.pendingCardChargesJson } returns
            com.avoqado.pos.payment.domain.PendientesDeTarjeta.agregar(null, "r1", null, contexto.toString())
        assertTrue(vm.saveCurrentCart())
        assertEquals(Restauracion.PideConfirmacion(1_000L), vm.restoreSavedCart(repo.savedCarts.value.single()))
    }

    @Test
    fun `D5 cobrar un carrito en duda pregunta primero y encuentra lo aprobado tarde`() = kotlinx.coroutines.test.runTest {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        val terminal = io.mockk.mockk<com.avoqado.pos.payment.data.TerminalPaymentService>(relaxed = true)
        val vm = CartPromotionTest().apply { setup() }.createViewModel(repo, terminal = terminal)
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        assertFalse("sin duda no hay espera", vm.tieneCobroEnDuda())
        io.mockk.every { terminal.hayDudaDe(vm.renglones()) } returns true
        io.mockk.coEvery { terminal.revisarDudasDe(vm.renglones()) } answers { repo.marcarCobrados(vm.renglones(), enMs = 1_000L); Unit }
        assertTrue(vm.tieneCobroEnDuda())
        vm.revisarCobroEnDuda()
        assertEquals(1_000L, vm.yaCobradoConTarjeta())
    }

    @Test
    fun `D5 con el SERVIDOR mudo la caja espera 5 segundos y no mas`() = kotlinx.coroutines.test.runTest {
        val terminal = io.mockk.mockk<com.avoqado.pos.payment.data.TerminalPaymentService>(relaxed = true)
        io.mockk.coEvery { terminal.revisarDudasDe(any()) } coAnswers { kotlinx.coroutines.awaitCancellation() }
        val vm = CartPromotionTest().apply { setup() }.createViewModel(SavedCartsRepository(PrefsDeDosCapas().context), terminal = terminal)
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        vm.revisarCobroEnDuda()
        assertEquals(5_000L, testScheduler.currentTime)
        assertNull(vm.yaCobradoConTarjeta())
    }

    @Test
    fun `D5 al abrir Carritos guardados se pregunta por los que siguen en duda`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        val terminal = io.mockk.mockk<com.avoqado.pos.payment.data.TerminalPaymentService>(relaxed = true)
        val vm = CartPromotionTest().apply { setup() }.createViewModel(repo, terminal = terminal)
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        val renglones = vm.renglones()
        assertTrue(vm.saveCurrentCart())
        vm.revisarCarritosEnDuda()
        io.mockk.coVerify(exactly = 1) { terminal.revisarDudasDe(renglones) }
    }

    // ── Codex r1 ──

    @Test
    fun `D5 r1-8 la mercancia nueva no se queda atrapada con la ya cobrada`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        val vm = createViewModel(repo)
        vm.addCustomAmount(name = "Café", amountCents = 2500)
        val cafe = vm.renglones().single()
        vm.addCustomAmount(name = "Pan", amountCents = 1000) // después de salir con el cobro del café en duda
        assertTrue(vm.saveCurrentCart())
        repo.marcarCobrados(setOf(cafe), enMs = 1_000L)

        assertNull("el pan nunca se cobró", repo.savedCarts.value.single().cobradoConTarjetaEn)
        assertEquals(Restauracion.Hecha, vm.restoreSavedCart(repo.savedCarts.value.single()))
        assertTrue("dice qué quitar", vm.avisoDeYaCobrado()!!.contains("«Café»"))
        assertTrue(vm.avisoDeYaCobrado()!!.contains("Quítalo"))
        vm.removeItem(cafe)
        assertNull("ya sólo queda el pan", vm.avisoDeYaCobrado())

        repo.marcarCobrados(vm.renglones(), enMs = 2_000L)
        assertFalse("todo cobrado: no hay nada que rescatar", vm.avisoDeYaCobrado()!!.contains("Quítalo"))
    }

    @Test
    fun `D5 r1-7 Restaurar de todos modos lee la copia de hoy, no la del aviso abierto`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        val vm = createViewModel(repo)
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        val renglones = vm.renglones()
        assertTrue(vm.saveCurrentCart())
        repo.marcarCobroIniciado(repo.savedCarts.value.single().id, 500L)
        val laDelAviso = repo.savedCarts.value.single()
        repo.marcarCobrados(renglones, enMs = 500L) // se aprueba con el aviso abierto
        assertEquals(Restauracion.YaCobrado(500L), vm.restoreSavedCart(laDelAviso, confirmado = true))
        assertTrue(vm.cartState.value.isEmpty)
    }

    @Test
    fun `D5 r1-9 el tope nunca descarta lo recien aprobado ni lo que sigue guardado`() {
        val prefs = PrefsDeDosCapas(); val repo = SavedCartsRepository(prefs.context)
        val vm = createViewModel(repo)
        vm.addCustomAmount(name = "Café", amountCents = 2500)
        val cafe = vm.renglones().single()
        vm.addCustomAmount(name = "Pan", amountCents = 1000)
        val pan = (vm.renglones() - cafe).single()
        assertTrue(vm.saveCurrentCart())
        repo.marcarCobrados(setOf(cafe), enMs = 1L) // pagado a medias: sigue guardado
        repo.marcarCobrados((1..600).map { "venta-$it" }.toSet(), enMs = 9_000L)
        repo.marcarCobrados(setOf("tardio"), enMs = 2L) // una tarjeta de hace horas se confirma hasta ahora
        val tras = SavedCartsRepository(prefs.reiniciarProceso().context)
        assertEquals(1L, tras.cobradoEn(listOf(cafe)))
        assertEquals(2L, tras.cobradoEn(listOf("tardio")))
        assertNull("lo viejo sí se olvida", tras.cobradoEn(listOf("venta-1")))
        tras.marcarCobrados(setOf(pan), enMs = 3L)
        assertEquals(1L, tras.savedCarts.value.single().cobradoConTarjetaEn)
    }

    @Test
    fun `D5 r1-4 un carrito de una version anterior recibe su renglon al abrir y lo conserva`() {
        val prefs = PrefsDeDosCapas()
        val vm = createViewModel(SavedCartsRepository(prefs.context))
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        assertTrue(vm.saveCurrentCart())
        val viejo = prefs.context.getSharedPreferences("saved_carts", 0)
        viejo.edit().putString("carts", viejo.getString("carts", null)!!.replace(Regex("\"lineId\":\"[^\"]+\""), "\"lineId\":null")).commit()

        fun PrefsDeDosCapas.renglon() = SavedCartsRepository(context).savedCarts.value.single().items.single().lineId
        val actualizada = prefs.reiniciarProceso()
        val primero = actualizada.renglon()
        org.junit.Assert.assertNotNull(primero)
        assertEquals("el mismo en cada apertura", primero, actualizada.reiniciarProceso().renglon())
    }

    @Test
    fun `D6 r1-10 con tu propio PIN y sin venta vuelves a vender tu, y la venta a medias conserva a su vendedor`() {
        val arnes = CartPromotionTest().apply { setup() }
        val vm = arnes.createViewModel(SavedCartsRepository(PrefsDeDosCapas().context))
        vm.selectStaff("maria", "María")
        io.mockk.every { arnes.secureStorage.selectedStaffIdForCurrentVenue } returns "yo"
        io.mockk.every { arnes.secureStorage.selectedStaffNameForCurrentVenue } returns "Ana"
        vm.addCustomAmount(name = "Agua", amountCents = 2500)
        vm.venderComoLaSesion()
        assertEquals("la venta a medias sigue como estaba", "maria", vm.cartState.value.selectedStaffId)
        // r2-10: y sigue elegida; si no, al cobrar una parte el saldo pasaba a nombre de Ana.
        io.mockk.verify(exactly = 2) { arnes.secureStorage.saveSelectedStaffForCurrentVenue("maria", "María") } // al elegirla y al entrar
        vm.clearCart()
        vm.selectStaff("maria", "María")
        vm.venderComoLaSesion()
        assertEquals("yo", vm.cartState.value.selectedStaffId)
        assertEquals("Ana", vm.cartState.value.selectedStaffName)
    }

    /** Estática a propósito: mientras se revisa el cobro anterior, la pistola no agrega nada a la venta que se va a cobrar. */
    @Test
    fun `D5 r1-6 el lector no entra mientras se revisa el cobro anterior`() {
        val fuente = java.io.File(raizDelRepo(), "app/src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt").readText()
        val lectura = fuente.substringAfter("val manejarLectura:").substringBefore("val manejarCodigo:")
        val usos = Regex("codigoEntraALaVenta\\(([^\n]*)").findAll(lectura).map { it.groupValues[1] }.toList()
        assertEquals(2, usos.size)
        usos.forEach { assertTrue(it, it.contains("revisionDelCobroAnterior != null")) }
    }

    /** Estática a propósito, como la de arriba: la puerta común revisa lo ya cobrado ANTES de armar el cobro. */
    @Test
    fun `D5 la puerta comun del cobro revisa lo ya pagado con tarjeta`() {
        val fuente = java.io.File(raizDelRepo(), "app/src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt").readText()
        val cuerpo = fuente.substringAfter("fun proceedToPayment(")
        val guarda = cuerpo.indexOf("avisoDeYaCobrado()")
        assertTrue("falta la guarda en proceedToPayment", guarda >= 0)
        assertTrue(guarda < cuerpo.indexOf("prepararCobroDelCarritoGuardado()"))
        assertTrue("primero se pregunta por la duda", cuerpo.indexOf("tieneCobroEnDuda()") in 0 until guarda)
    }
}
