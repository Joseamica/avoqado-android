package com.avoqado.pos.pos.data.model

import com.avoqado.pos.pos.presentation.cart.CartState
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Descuentos que no fallan (hz:427d8cf9:D1): las MISMAS cuentas de prueba que el SERVIDOR (`descuentos.cuentasCompartidas.test.ts`).
 *
 * La tablet calcula lo que ve y paga el cliente; el SERVIDOR, lo que queda en la orden. Si no dan lo mismo, la venta queda debiendo o
 * cobra de más, y nadie lo ve en la pantalla. La autoridad es el SERVIDOR: si esto truena, el que está mal es el cálculo de aquí (o la
 * copia del archivo quedó vieja).
 */
class CuentasCompartidasDeDescuentosTest {
    @Serializable
    private data class Descuento(val tipo: String, val valor: Double, val tope: Double? = null)

    @Serializable
    private data class Calculo(val tipo: String, val valor: Double, val tope: Double? = null, val base: Int, val espera: Int)

    @Serializable
    private data class Renglon(
        val precio: Int,
        val cantidad: Int,
        val kg: Double? = null,
        val extras: List<Int> = emptyList(),
        val ajuste: Int? = null,
        val cortesia: Boolean = false,
        val descuento: Descuento? = null,
    )

    @Serializable
    private data class Espera(val renglones: List<Int>, val descuentoDeCuenta: Int, val total: Int)

    @Serializable
    private data class Venta(val nombre: String? = null, val renglones: List<Renglon>, val cuenta: Descuento? = null, val espera: Espera)

    @Serializable
    private data class Cuentas(val descuentoDeCuenta: List<Calculo>, val descuentoDeRenglon: List<Calculo>, val ventas: List<Venta>)

    private val cuentas = Json { ignoreUnknownKeys = true }.decodeFromString<Cuentas>(
        File("src/test/resources/descuentos-cuentas-compartidas.json").readText(),
    )

    private fun deCuenta(tipo: String, valor: Double, tope: Double?) =
        Discount(id = "d", name = "Descuento", value = valor, type = tipo, scope = "ORDER", maxDiscountAmount = tope)

    /** El renglón como lo arma la caja al tocar el producto. */
    private fun Renglon.enElCarrito(k: Int) = CartItem(
        id = "l$k",
        type = CartItemType.ProductItem("p$k"),
        name = "Producto $k",
        quantity = cantidad,
        unitPrice = precio,
        selectedModifiers = extras.mapIndexed { j, cents -> SelectedModifier("g$k", "Extras", "m$k-$j", "Extra", cents) },
        priceAdjustment = ajuste,
        isCortesia = cortesia,
        itemDiscountId = descuento?.let { "d$k" },
        itemDiscountType = descuento?.tipo,
        itemDiscountValue = descuento?.valor,
        itemDiscountMax = descuento?.tope,
        weightKg = kg,
    )

    @Test
    fun `el archivo trae cuentas de verdad`() {
        assertTrue(cuentas.descuentoDeCuenta.size > 100)
        assertTrue(cuentas.descuentoDeRenglon.size > 100)
        assertTrue(cuentas.ventas.size > 100)
    }

    @Test
    fun `descuento de toda la cuenta igual que el SERVIDOR`() = cuentas.descuentoDeCuenta.forEach {
        assertEquals("$it", it.espera, deCuenta(it.tipo, it.valor, it.tope).calculateDiscount(it.base))
    }

    @Test
    fun `descuento de un producto igual que el SERVIDOR`() = cuentas.descuentoDeRenglon.forEach {
        assertEquals("$it", it.espera, descuentoDeLineaCents(it.tipo, it.valor, it.base, it.tope))
    }

    @Test
    fun `ventas completas igual que el SERVIDOR`() = cuentas.ventas.forEach { venta ->
        val carrito = CartState(
            items = venta.renglones.mapIndexed { k, r -> r.enElCarrito(k) },
            orderDiscount = venta.cuenta?.let { deCuenta(it.tipo, it.valor, it.tope) },
        )
        assertEquals("$venta", venta.espera.renglones, carrito.items.map { it.totalPrice })
        assertEquals("$venta", venta.espera.descuentoDeCuenta, carrito.orderDiscountCents)
        assertEquals("$venta", venta.espera.total, carrito.totalCents)
    }
}
