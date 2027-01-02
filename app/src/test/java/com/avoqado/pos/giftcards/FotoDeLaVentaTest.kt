package com.avoqado.pos.giftcards

import com.avoqado.pos.giftcards.domain.*
import com.avoqado.pos.loyalty.data.PremioPorAplicar
import com.avoqado.pos.pos.data.model.*
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class FotoDeLaVentaTest {
    private val linea = CartItem(
        id = "linea-peso", type = CartItemType.ProductItem("producto"), name = "Tela", subtitle = "Lino",
        unitPrice = 40000, quantity = 1, imageUrl = "imagen", colorHex = "#123456", categoryId = "telas",
        areaTicketId = "vale", areaTicketLineId = "renglon", locked = true,
        promotionInstanceId = "instancia", promotionName = "Paquete", promotionId = "promo",
        promotionGroupId = "grupo", promotionOptionId = "opcion",
        serviceCourse = ServiceCourseSnapshot("mains", "Principales", "STANDARD", 3, 2),
        selectedModifiers = listOf(SelectedModifier("g", "Acabado", "m", "Corte", 100)),
        itemNote = "Nota ñ", priceAdjustment = 36000, isCortesia = true, cortesiaReason = "Muestra",
        itemDiscountId = "d", itemDiscountType = "FIXED_AMOUNT", itemDiscountValue = 5.5,
        itemDiscountName = "Rebaja", weightKg = 0.5, catalogAt = "2026-10-25T10:00:00Z",
    )
    private fun carrito() = CartState(
        items = listOf(linea, CartItem(id = "libre", type = CartItemType.CustomAmount, name = "Arreglo", unitPrice = 1000),
            CartItem(id = "paquete", type = CartItemType.CreditPack("pack"), name = "Clases", unitPrice = 2000)),
        pendingStampReward = PremioPorAplicar("premio", "Sello", "FIXED_AMOUNT", 2.0),
        orderDiscount = Discount("descuento", "10%", 10.0, source = "MANUAL"),
        orderNote = "Entrega mañana", orderTaxPercent = 16, orderType = "PICKUP",
        selectedStaffId = "staff", selectedStaffName = "Ana", reservationId = "reserva",
        carritoGuardadoId = "guardado", vinoDeCarritoGuardado = true, creacionIncierta = "external",
        identidadDeVenta = "venta-anterior", descuentoDeCuentaCongelado = DescuentoCongelado(150, mapOf("linea-peso" to "huella")),
        referido = com.avoqado.pos.referrals.domain.model.ReferidoDeLaVenta("ANA-2026", "Ana", 15),
        valesVencidos = "La cuenta de los vales venció y salieron de la venta.",
    )

    // Omitir peso/premio/precio/descuento o restaurar con una identidad vieja debe romper esta prueba.
    @Test fun idaYVueltaConTodosLosCampos() {
        val original = carrito()
        val foto = original.aFoto(CartViewModel.SelectedCustomer("cliente", "Luz"))
        val recuperada = Json.decodeFromString<FotoDeLaVenta>(Json.encodeToString(foto))
        assertEquals("cliente", recuperada.clienteId)
        assertEquals("Luz", recuperada.clienteNombre)
        // 🔴 hz:83064746:D5: la identidad se estrena, pero la VENTA (la llave de la máquina y de la tarjeta) es la misma: si una tarjeta
        // anterior de esta venta se aprueba tarde, la que vuelve de la foto tampoco se cobra otra vez. Para la máquina da igual: con ella
        // activa el saldo no se ofrece (Codex código r1 #2).
        assertEquals(original.copy(identidadDeVenta = "comparacion", llaveDeLaMaquina = "venta-anterior"),
            recuperada.aCartState().copy(identidadDeVenta = "comparacion"))
        assertNotEquals("venta-anterior", recuperada.aCartState().identidadDeVenta)
        assertNotEquals(recuperada.aCartState().identidadDeVenta, recuperada.aCartState().identidadDeVenta)
    }

    @Test fun medioKiloVuelveComoMedioKiloYNoComoUnaPieza() {
        val original = CartState(items = listOf(CartItem(id = "peso", type = CartItemType.ProductItem("p"), name = "Granel", unitPrice = 40000, weightKg = 0.5)))
        val foto = Json.decodeFromString<FotoDeLaVenta>(Json.encodeToString(original.aFoto(null)))
        val vuelta = foto.aCartState()
        assertEquals(1, vuelta.items.size)
        assertEquals(0.5, vuelta.items.single().weightKg!!, 0.0)
        assertEquals(20000, vuelta.totalCents)
        assertNull(foto.clienteId)
    }

    @Test fun fotoNoComparteLineasMutablesConElCarrito() {
        val original = carrito()
        val foto = original.aFoto(null)
        original.items.first().quantity = 8
        original.items.first().itemNote = "cambio posterior"
        assertEquals(1, foto.items.firstOrNull()?.quantity)
        assertEquals("Nota ñ", foto.items.firstOrNull()?.itemNote)
    }

    @Test fun restauracionesNoCompartenLineasMutablesEntreSi() {
        val foto = carrito().aFoto(null)
        val primera = foto.aCartState()
        primera.items.firstOrNull()?.quantity = 9
        val segunda = foto.aCartState()
        assertEquals(1, segunda.items.firstOrNull()?.quantity)
        assertEquals(1, foto.items.firstOrNull()?.quantity)
    }

    @Test fun todoCampoDelCarritoViajaSalvoLaIdentidadQueSeEstrena() {
        val delCarrito = CartState::class.java.declaredFields.filterNot { it.isSynthetic || java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.toSet() - "identidadDeVenta" -
            // Sólo pantalla del cobro de un pedido en línea, que nunca ofrece saldo de tarjeta (decisión 5 de ROOT): no se fotografía.
            "renglonesParaVer" -
            // hz:2d85d6fc:D17: los nombres de sus descuentos, para la pantalla del cliente: igual que `renglonesParaVer`.
            "descuentosParaVer" -
            // D14: sólo el ticket del cobro de una cuenta de Mesas abierta sin red, que la mesa siembra al abrir el cobro: como
            // `renglonesParaVer`, una venta restaurada de la foto no es esa cuenta y no lo lleva.
            "renglonesDelPapel" -
            // hz:a029cb6b:D28: igual que `renglonesDelPapel`: los nombres de los descuentos de una cuenta de Mesas, que la mesa siembra al
            // abrir el cobro. En el carrito de mostrador, el único que se fotografía, siempre es `null`.
            "descuentosDelPapel" -
            // Máquina de efectivo (Codex código POS r8 #2): «nació en esta caja» NUNCA viaja: lo que vuelve de una foto es «restaurado».
            "nacioEnEstaCaja" -
            // D6 (Codex r3 #2 y #9): el PIN del gerente del descuento de cuenta sirve a la venta donde se pidió: no se fotografía y la
            // venta restaurada lo vuelve a pedir («Este descuento lo autoriza un gerente…»).
            "autorizacionDeCuenta" -
            // D21 (hz:a3cf9914:D21): la generación del PIN de cuenta es de ESA venta, como el PIN: la restaurada estrena identidad y
            // un PIN que llegue en camino se descarta por la identidad, así que la cuenta vuelve a empezar en 0.
            "generacionDelPinDeCuenta" -
            // Rumbo A (hz:ca384958:D3): la cotización del combo es de ESA venta y sus entradas: la restaurada nace sin ella y «Cobrar»
            // la vuelve a pedir (el cobro sale al carrito si llega sin cotización). La huella es su caché.
            "cotizacionDelCombo" - "huellaDeLaCotizacion\$delegate" -
            // hz:08ce1314:D1: cuántas personas faltan en «Partes iguales» sólo sirve a la hoja «Dividir» de ESA venta; la restaurada lo
            // vuelve a preguntar, como cuando la cuenta cambió. No mueve dinero: lo que se debe viaja en los renglones.
            "restoDeLaDivision"
        val deFoto = FotoDeLaVenta::class.java.declaredFields.filterNot { it.isSynthetic || java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.toSet() - setOf("clienteId", "clienteNombre", "clienteDescuento", "clienteGrupoId") -
            // D19 (Codex r8 #2): dice de qué app es la FOTO (si ya conocía la «Compra mínima»), no es un dato del carrito.
            "minimoConocido"
        assertEquals(delCarrito, deFoto)
    }
}
