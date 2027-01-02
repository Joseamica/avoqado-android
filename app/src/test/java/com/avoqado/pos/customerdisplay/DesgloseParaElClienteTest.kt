package com.avoqado.pos.customerdisplay

import com.avoqado.pos.loyalty.data.PremioPorAplicar
import com.avoqado.pos.payment.data.model.PaymentItem
import com.avoqado.pos.payment.domain.AjusteDeLaCuenta
import com.avoqado.pos.payment.domain.EstadoDeLaCuenta
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.data.model.ComboPrintLines
import com.avoqado.pos.printing.receiptlayout.ReceiptDiscount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Lo que el cliente lee en SU pantalla tiene que explicar cada peso: si un Latte de
 * $55 aparece en $65 sin decir «Leche de almendra», o un combo sale como dos productos
 * sueltos, el cliente desconfía del cobro aunque el total sea correcto.
 */
class DesgloseParaElClienteTest {

    private fun producto(
        nombre: String,
        precio: Int,
        cantidad: Int = 1,
        id: String = nombre,
    ) = CartItem(id = id, type = CartItemType.ProductItem("p-$id"), name = nombre, unitPrice = precio, quantity = cantidad)

    private fun modificador(nombre: String, precio: Int) =
        SelectedModifier(groupId = "g", groupName = "Grupo", modifierId = nombre, modifierName = nombre, priceInCents = precio)

    @Test
    fun `P1 los modificadores se nombran debajo del producto`() {
        val latte = producto("Latte", 5_500).copy(
            selectedModifiers = listOf(modificador("Leche de almendra", 1_000), modificador("Extra shot", 0)),
        )

        val renglon = renglonesParaElCliente(listOf(latte)).single()

        assertEquals("Latte", renglon.nombre)
        assertEquals(6_500, renglon.precioCents)
        assertEquals("Leche de almendra, Extra shot", renglon.detalle)
    }

    @Test
    fun `P1 un combo sale con su nombre y sus productos debajo sin precio, como en el ticket`() {
        val hamburguesa = producto("Hamburguesa", 8_500).copy(
            promotionInstanceId = "i1", promotionName = "Combo del día",
            selectedModifiers = listOf(modificador("Sin cebolla", 0)),
        )
        val refresco = producto("Refresco", 1_500).copy(promotionInstanceId = "i1", promotionName = "Combo del día")
        val agua = producto("Agua", 2_000)

        val renglones = renglonesParaElCliente(listOf(hamburguesa, agua, refresco))

        assertEquals(listOf("Combo del día", "Hamburguesa", "Refresco", "Agua"), renglones.map { it.nombre })
        assertEquals(listOf(10_000, null, null, 2_000), renglones.map { it.precioCents })
        assertEquals(listOf(false, true, true, false), renglones.map { it.esComponente })
        assertEquals("Sin cebolla", renglones[1].detalle)
        // El total que suman los renglones con precio es el mismo dinero del carrito.
        assertEquals(12_000, renglones.sumOf { it.precioCents ?: 0 })
    }

    @Test
    fun `P1 dos combos iguales son dos renglones, no uno`() {
        val a = producto("Hamburguesa", 8_500, id = "a").copy(promotionInstanceId = "i1", promotionName = "Combo")
        val b = producto("Hamburguesa", 8_500, id = "b").copy(promotionInstanceId = "i2", promotionName = "Combo")

        val encabezados = renglonesParaElCliente(listOf(a, b)).filter { !it.esComponente }

        assertEquals(2, encabezados.size)
    }

    @Test
    fun `P1 el descuento de un producto dice cual es y cuanto`() {
        val pan = producto("Pan dulce", 3_000).copy(
            itemDiscountId = "d1", itemDiscountType = "PERCENTAGE", itemDiscountValue = 20.0, itemDiscountName = "Happy hour",
        )

        val renglon = renglonesParaElCliente(listOf(pan)).single()

        // El precio va BRUTO: el descuento se resta abajo, en su propio renglón.
        assertEquals(3_000, renglon.precioCents)
        assertEquals("Happy hour −${money(600)}", renglon.detalle)
    }

    @Test
    fun `P2 cortesia, peso y nota se explican`() {
        val cortesia = producto("Galleta", 2_500).copy(isCortesia = true)
        val arrachera = CartItem(
            id = "arr", type = CartItemType.ProductItem("arr"), name = "Arrachera",
            unitPrice = 42_000, weightKg = 0.75, itemNote = "término medio",
        )

        val (galleta, carne) = renglonesParaElCliente(listOf(cortesia, arrachera))

        assertEquals("Cortesía", galleta.detalle)
        assertEquals(0, galleta.precioCents)
        assertEquals("${arrachera.weightSummary} · Nota: término medio", carne.detalle)
    }

    @Test
    fun `P2 un producto sin nada extra no lleva detalle`() {
        assertNull(renglonesParaElCliente(listOf(producto("Agua", 2_000))).single().detalle)
    }

    @Test
    fun `P1 los descuentos se separan por origen y suman lo mismo que el carrito`() {
        val pan = producto("Pan", 10_000).copy(
            itemDiscountId = "d1", itemDiscountType = "FIXED_AMOUNT", itemDiscountValue = 10.0, itemDiscountName = "Promo pan",
        )
        val cart = CartState(
            items = listOf(pan, producto("Café", 5_000)),
            orderDiscount = Discount(id = "o", name = "Cliente frecuente", value = 10.0, type = "PERCENTAGE"),
            pendingStampReward = PremioPorAplicar(id = "r", etiqueta = "Café gratis", tipo = "FIXED_AMOUNT", valor = 20.0),
        )

        val descuentos = descuentosParaElCliente(cart, premioCents = 2_000)

        assertEquals(
            listOf(
                DescuentoCliente("Descuento en productos", 1_000),
                DescuentoCliente("Descuento (Cliente frecuente)", 1_400),
                DescuentoCliente("Premio: Café gratis", 2_000),
            ),
            descuentos,
        )
        assertEquals(cart.discountCents + 2_000, descuentos.sumOf { it.cents })
    }

    /** hz:3d4be3d8:D3: el cobro de una mesa junta varios descuentos en una línea. */
    @Test
    fun `varios descuentos en una linea dicen Descuentos, sin parentesis`() {
        val cart = CartState(items = listOf(producto("Cuenta Mesa 5", 10_000)),
            orderDiscount = Discount(id = "order-discount", name = VARIOS_DESCUENTOS, value = 20.0, type = "FIXED"))
        assertEquals(listOf(DescuentoCliente("Descuentos", 2_000)), descuentosParaElCliente(cart, premioCents = 0))
    }

    @Test
    fun `P1 cuenta dividida - el cliente ve SU parte, no el total de la cuenta`() {
        val cart = CartState(items = listOf(producto("Comida", 80_000)))

        val pantalla = desgloseDelCobro(
            cart = cart, tipCents = 4_000, premioCents = 0,
            esPagoCompleto = false, montoACobrarCents = 40_000,
        )

        assertEquals(44_000, pantalla.totalCents)
        assertEquals("Tu parte", pantalla.etiqueta)
        // Sin renglones: la lista entera con «Total $440» al pie diría que se cobra todo.
        assertEquals(emptyList<RenglonCliente>(), pantalla.renglones)
    }

    @Test
    fun `P1 cuenta entera - desglose completo con el premio que confirmo el servidor`() {
        val cart = CartState(
            items = listOf(producto("Latte", 6_000), producto("Pan", 4_000)),
            pendingStampReward = PremioPorAplicar(id = "r", etiqueta = "Pan gratis", tipo = "FIXED_AMOUNT", valor = 40.0),
        )

        val pantalla = desgloseDelCobro(
            cart = cart, tipCents = 1_000, premioCents = 3_000,
            esPagoCompleto = true, montoACobrarCents = cart.totalCents,
        )

        // El carrito restó su ESTIMADO; manda lo confirmado ($30): 100 − 30 + 10 de propina.
        assertEquals(8_000, pantalla.totalCents)
        assertEquals("Total", pantalla.etiqueta)
        assertEquals(listOf(DescuentoCliente("Premio: Pan gratis", 3_000)), pantalla.descuentos)
        assertEquals(10_000, pantalla.subtotalCents)
        assertEquals(1_000, pantalla.tipCents)
        assertEquals(2, pantalla.renglones.size)
        assertEquals(
            pantalla.totalCents,
            pantalla.subtotalCents - pantalla.descuentos.sumOf { it.cents } + pantalla.taxCents + pantalla.tipCents,
        )
    }

    /** hz:afea9bc6:D4: el combo de $100 se cobró a $120 y el cupón del 10 % lo recalculó el servidor ($12): el cliente lee los $108 que paga. */
    @Test
    fun `P1 con el total del servidor el cliente ve el cambio de precio, el cupon recalculado y lo que se cobra`() {
        val cart = CartState(
            items = listOf(producto("Combo", 10_000)),
            orderDiscount = Discount(id = "c", name = "BIENVENIDA", value = 10.0, type = "PERCENTAGE", couponCode = "BIENVENIDA"),
        )
        val pantalla = desgloseDelCobro(
            cart = cart, tipCents = 500, premioCents = 0, esPagoCompleto = true, montoACobrarCents = 10_800, cambioDePrecioCents = 2_000,
            brutoCents = 12_000,
        )
        assertEquals(11_300, pantalla.totalCents)
        assertEquals("Cambio de precio" to 2_000, pantalla.renglones.last().let { it.nombre to it.precioCents })
        assertEquals(12_000, pantalla.subtotalCents)
        assertEquals(listOf(DescuentoCliente("Descuento (BIENVENIDA)", 1_200)), pantalla.descuentos)
    }

    // MARK: - hz:2d85d6fc:D17: al cobrar una cuenta que ya existe, la clienta leía «1× Saldo pendiente»

    private fun visto(nombre: String, cents: Int, combo: ComboPrintLines.Tag? = null) =
        PaymentItem(name = nombre, quantity = 1, unitPrice = cents, lineTotal = cents, combo = combo)

    private val cita = CartState(
        items = listOf(CartItem(id = "s", type = CartItemType.CustomAmount, name = "Saldo pendiente", unitPrice = 114_000)),
        renglonesParaVer = listOf(visto("Masaje", 80_000), visto("Facial", 60_000)),
        descuentosParaVer = listOf(ReceiptDiscount("Empleados", 26_000)),
    )

    private fun alCobrar(cart: CartState, propina: Int = 0, completo: Boolean = true, monto: Int = cart.totalCents) =
        desgloseDelCobro(cart = cart, tipCents = propina, premioCents = 0, esPagoCompleto = completo, montoACobrarCents = monto)

    private fun cuadra(pantalla: CustomerContent.Total) {
        assertEquals(pantalla.subtotalCents, pantalla.renglones.sumOf { it.precioCents ?: 0 })
        assertEquals(
            pantalla.totalCents,
            pantalla.subtotalCents - pantalla.descuentos.sumOf { it.cents } + pantalla.taxCents + pantalla.tipCents,
        )
    }

    @Test
    fun `D17 la clienta lee los servicios de su cuenta y su descuento, y el total no cambia`() {
        val pantalla = alCobrar(cita, propina = 10_000)

        assertEquals(listOf("Masaje" to 80_000, "Facial" to 60_000), pantalla.renglones.map { it.nombre to it.precioCents })
        assertEquals(listOf(DescuentoCliente("Descuento (Empleados)", 26_000)), pantalla.descuentos)
        assertEquals(124_000, pantalla.totalCents)
        cuadra(pantalla)
        assertEquals("llaves únicas: la lista truena si se repiten", 2, pantalla.renglones.map { it.key }.toSet().size)
    }

    @Test
    fun `D17 si los nombres no suman la rebaja sale un solo Descuento`() {
        val pantalla = alCobrar(cita.copy(descuentosParaVer = listOf(ReceiptDiscount("Empleados", 20_000))))

        assertEquals(listOf(DescuentoCliente("Descuento", 26_000)), pantalla.descuentos)
        cuadra(pantalla)
    }

    @Test
    fun `D17 con un abono la cuenta no trae renglones y sigue Saldo pendiente`() {
        val conAbono = cita.copy(renglonesParaVer = emptyList())

        assertEquals(listOf("Saldo pendiente"), alCobrar(conAbono).renglones.map { it.nombre })
        assertEquals(emptyList<DescuentoCliente>(), alCobrar(conAbono).descuentos)
    }

    @Test
    fun `D17 una parte sigue siendo Tu parte, y si se cobra otro importe no se ensenan los productos`() {
        val parte = alCobrar(cita, completo = false, monto = 57_000)
        assertEquals("Tu parte" to 57_000, parte.etiqueta to parte.totalCents)
        assertEquals(emptyList<RenglonCliente>(), parte.renglones)

        // Pago mixto: ya entró una parte y falta menos que la cuenta entera.
        assertEquals(listOf("Saldo pendiente"), alCobrar(cita, monto = 64_000).renglones.map { it.nombre })
    }

    /** Una mesa ya trae su subtotal bruto y su descuento en el carrito: no se resta dos veces. */
    @Test
    fun `D17 una mesa ensena sus productos y su descuento una sola vez`() {
        val mesa = CartState(
            items = listOf(CartItem(id = "m", type = CartItemType.CustomAmount, name = "Cuenta Mesa 5", unitPrice = 14_000)),
            orderDiscount = Discount(id = "order-discount", name = "Hora feliz", value = 20.0, type = "FIXED"),
            renglonesParaVer = listOf(visto("Café", 10_000), visto("Té", 4_000)),
        )

        val pantalla = alCobrar(mesa)

        assertEquals(listOf("Café", "Té"), pantalla.renglones.map { it.nombre })
        assertEquals(listOf(DescuentoCliente("Descuento (Hora feliz)", 2_000)), pantalla.descuentos)
        assertEquals(12_000, pantalla.totalCents)
        cuadra(pantalla)
    }

    @Test
    fun `D17 el combo de una cuenta sale con su nombre y sus piezas sin precio, y el detalle se explica`() {
        val combo = ComboPrintLines.Tag("i1", "Combo del día")
        val cuenta = CartState(
            items = listOf(CartItem(id = "s", type = CartItemType.CustomAmount, name = "Saldo pendiente", unitPrice = 31_500)),
            renglonesParaVer = listOf(
                visto("Hamburguesa", 8_500, combo), visto("Refresco", 1_500, combo),
                visto("Arrachera", 21_500).copy(weightSummary = "0.512 kg × $420.00/kg", modifiers = listOf("Guacamole", "Salsa"), note = "término medio"),
                visto("Galleta", 0).copy(isCortesia = true),
            ),
        )

        val pantalla = alCobrar(cuenta)

        assertEquals(listOf("Combo del día", "Hamburguesa", "Refresco", "Arrachera", "Galleta"), pantalla.renglones.map { it.nombre })
        assertEquals(listOf(10_000, null, null, 21_500, 0), pantalla.renglones.map { it.precioCents })
        assertEquals("0.512 kg × $420.00/kg · Guacamole, Salsa · Nota: término medio", pantalla.renglones[3].detalle)
        assertEquals("Cortesía", pantalla.renglones[4].detalle)
        cuadra(pantalla)
    }

    // MARK: - hz:2d85d6fc:D20: a la mesa ya le entró dinero y la clienta seguía leyendo el total completo

    /** Mesa de $140 con $20 de Hora feliz: se deben $120. */
    private val mesaDe120 = CartState(
        items = listOf(CartItem(id = "m", type = CartItemType.CustomAmount, name = "Cuenta Mesa 5", unitPrice = 14_000)),
        orderDiscount = Discount(id = "order-discount", name = "Hora feliz", value = 20.0, type = "FIXED"),
        renglonesParaVer = listOf(visto("Café", 10_000), visto("Té", 4_000)),
    )

    private fun leida(falta: Int, total: Int = 12_000, propina: Int = 0, ajustes: List<AjusteDeLaCuenta> = listOf(AjusteDeLaCuenta("Descuentos", -2_000)),
        renglones: List<PaymentItem> = mesaDe120.renglonesParaVer) = EstadoDeLaCuenta(
        totalCents = total, pagadoCents = total - falta, faltaCents = falta, propinaPagadaCents = propina, pagada = false, pagos = emptyList(),
        renglones = renglones, ajustes = ajustes,
    )

    private fun alCobrarLaMesa(mesa: EstadoDeLaCuenta, propina: Int = 0, cart: CartState = mesaDe120) = desgloseDelCobro(
        cart = cart, tipCents = propina, premioCents = 0, esPagoCompleto = true, montoACobrarCents = mesa.faltaCents, mesa = mesa,
    )

    @Test
    fun `D20 con una parte pagada lee sus productos, lo ya pagado y lo que falta`() {
        val pantalla = alCobrarLaMesa(leida(falta = 7_000), propina = 1_000)

        assertEquals(listOf("Café", "Té"), pantalla.renglones.map { it.nombre })
        assertEquals(listOf(DescuentoCliente("Descuento (Hora feliz)", 2_000), DescuentoCliente("Ya pagado", 5_000)), pantalla.descuentos)
        assertEquals("Falta por pagar" to 8_000, pantalla.etiqueta to pantalla.totalCents)
        cuadra(pantalla)
    }

    /** El primer pago llevó $5 de propina: «Ya pagado» dice los $55 que entregó, no $50. */
    @Test
    fun `D20 la propina que ya se pago cuenta en lo ya pagado`() {
        val pantalla = alCobrarLaMesa(leida(falta = 7_000, total = 12_500, propina = 500))

        assertEquals(5_500, pantalla.descuentos.last().cents)
        assertEquals(500, pantalla.tipCents)
        assertEquals(7_000, pantalla.totalCents)
        cuadra(pantalla)
    }

    /** Se reabre el cobro de una mesa con un abono: el carrito ya sólo trae el saldo, sin productos ni descuento. */
    @Test
    fun `D20 al reabrir una mesa con abono tambien se explica`() {
        val reabierta = CartState(items = listOf(CartItem(id = "m", type = CartItemType.CustomAmount, name = "Cuenta Mesa 5", unitPrice = 7_000)))

        val pantalla = alCobrarLaMesa(leida(falta = 7_000), cart = reabierta)

        assertEquals(listOf("Café", "Té"), pantalla.renglones.map { it.nombre })
        assertEquals(listOf(DescuentoCliente("Descuentos", 2_000), DescuentoCliente("Ya pagado", 5_000)), pantalla.descuentos)
        cuadra(pantalla)
    }

    /** Otro mesero cancela el té con el cobro abierto: nadie ha pagado, así que no se inventa un «Ya pagado». */
    @Test
    fun `D20 si la cuenta cambio sin pagos lee el total nuevo`() {
        val pantalla = alCobrarLaMesa(leida(falta = 10_000, total = 10_000, ajustes = emptyList(), renglones = listOf(visto("Café", 10_000))))

        assertEquals("Total" to 10_000, pantalla.etiqueta to pantalla.totalCents)
        assertEquals(listOf("Café"), pantalla.renglones.map { it.nombre })
        assertEquals(emptyList<DescuentoCliente>(), pantalla.descuentos)
        cuadra(pantalla)
    }

    /** Con un cobro por servicio, o si los productos no suman la cuenta, sólo lo que falta: nunca un importe que no se sabe de dónde viene. */
    @Test
    fun `D20 si la cuenta no se puede explicar lee solo lo que falta`() {
        for (mesa in listOf(
            leida(falta = 7_000, total = 15_000, ajustes = listOf(AjusteDeLaCuenta("Cobros por servicio", 1_000))),
            leida(falta = 7_000, ajustes = emptyList()),
            leida(falta = 7_000, renglones = emptyList(), ajustes = emptyList()),
        )) {
            val pantalla = alCobrarLaMesa(mesa)
            assertEquals(emptyList<RenglonCliente>(), pantalla.renglones)
            assertEquals("Falta por pagar" to 7_000, pantalla.etiqueta to pantalla.totalCents)
        }
    }

    @Test
    fun `D20 sin pagos ni cambios la mesa se lee como siempre`() {
        assertEquals(alCobrar(mesaDe120), alCobrarLaMesa(leida(falta = 12_000)))
    }

    @Test
    fun `D20 el Gracias de una cuenta pagada en partes dice la cuenta y el ultimo pago`() {
        assertEquals("Último pago: \$70.00", CustomerContent.Done(totalCents = 12_000, receiptUrl = null, ultimoPagoCents = 7_000).lineaBajoElTotal)
        assertNull(CustomerContent.Done(totalCents = 12_000, receiptUrl = null).lineaBajoElTotal)
        assertEquals("Venta \$39.92 · Redondeo +\$0.08", CustomerContent.Done(totalCents = 4_000, receiptUrl = null, roundingCents = 8).lineaBajoElTotal)
    }

    @Test
    fun `P2 monto sin productos - total en grande`() {
        val pantalla = desgloseDelCobro(
            cart = null, tipCents = 0, premioCents = 0,
            esPagoCompleto = true, montoACobrarCents = 12_300,
        )

        assertEquals(12_300, pantalla.totalCents)
        assertEquals("Total", pantalla.etiqueta)
    }

    @Test
    fun `P2 sin descuentos no hay renglones de descuento`() {
        assertEquals(emptyList<DescuentoCliente>(), descuentosParaElCliente(CartState(items = listOf(producto("Agua", 2_000))), 0))
    }
}
