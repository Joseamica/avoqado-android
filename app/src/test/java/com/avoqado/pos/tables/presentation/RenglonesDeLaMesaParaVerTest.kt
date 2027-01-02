package com.avoqado.pos.tables.presentation

import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.tables.data.OrderDetailItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** D39 (ensayo 11 y 12-nov): el cobro de una mesa con Coca + Agua + Café decía «Ver productos (1)». */
class RenglonesDeLaMesaParaVerTest {
    private fun renglon(nombre: String, pesos: Double, cantidad: Int = 1) =
        OrderDetailItem(id = nombre, productName = nombre, quantity = cantidad, unitPrice = pesos, total = pesos * cantidad)

    private val cuenta = listOf(renglon("Coca", 25.0), renglon("Agua", 20.0), renglon("Café", 30.0))

    @Test
    fun `D39 una mesa con 3 productos ensena sus 3 renglones y el contador dice 3`() {
        val vistos = renglonesDeLaMesaParaVer(cuenta, emptyList(), subtotalCents = 7500)

        // Lo que pinta «Ver productos (N)»: `paymentContext.items.sumOf { it.quantity }`.
        assertEquals(3, vistos.sumOf { it.quantity })
        assertEquals(listOf("Coca", "Agua", "Café"), vistos.map { it.name })
        assertEquals(listOf(2500, 2000, 3000), vistos.map { it.lineTotal })
    }

    @Test
    fun `lo vendido por kilo dice sus kilos, de la cuenta y de la cola (hz a9657299 D1)`() {
        val deLaCuenta = OrderDetailItem(id = "i", productName = "Arrachera", quantity = 1, unitPrice = 420.0, total = 357.0, weightQuantity = 0.85)
        val enCola = CartItem(id = "c", type = CartItemType.ProductItem("p"), name = "Arrachera", unitPrice = 42000, weightKg = 0.5)
        val vistos = renglonesDeLaMesaParaVer(listOf(deLaCuenta, renglon("Agua", 20.0)), listOf(enCola), subtotalCents = 35700 + 2000 + 21000)
        assertEquals(listOf("0.850 kg × $420.00/kg", null, "0.500 kg × $420.00/kg"), vistos.map { it.weightSummary })
        assertEquals(listOf(35700, 2000, 21000), vistos.map { it.lineTotal })
    }

    @Test
    fun `D39 cuenta con cantidades cuenta piezas`() {
        val vistos = renglonesDeLaMesaParaVer(listOf(renglon("Taco", 20.0, cantidad = 3), renglon("Agua", 20.0)), emptyList(), 8000)
        assertEquals(4, vistos.sumOf { it.quantity })
    }

    @Test
    fun `D39 si no cuadran con el subtotal no se ensenan`() {
        // Un abono ($25 de $75 por pagar), un cargo por servicio o una cuenta que cambió: queda el renglón «Cuenta Mesa N».
        assertTrue(renglonesDeLaMesaParaVer(cuenta, emptyList(), subtotalCents = 2500).isEmpty())
        assertTrue(renglonesDeLaMesaParaVer(cuenta, emptyList(), subtotalCents = 8250).isEmpty())
        assertTrue("sin cuenta leída ni rondas", renglonesDeLaMesaParaVer(emptyList(), emptyList(), 0).isEmpty())
    }

    @Test
    fun `D39 una mesa abierta sin red ensena las rondas de su cola`() {
        val enCola = listOf(
            CartItem(id = "c", type = CartItemType.ProductItem("p-coca"), name = "Coca", unitPrice = 2500),
            CartItem(id = "a", type = CartItemType.ProductItem("p-agua"), name = "Agua", unitPrice = 2000, quantity = 2),
        )
        val vistos = renglonesDeLaMesaParaVer(emptyList(), enCola, subtotalCents = 6500)
        assertEquals(3, vistos.sumOf { it.quantity })
    }

    @Test
    fun `D17 cada pieza dice de que combo es, de la cuenta y de la cola`() {
        val combo = com.avoqado.pos.payment.data.model.OrderPromotionData(id = "promo-1", name = "Combo del día")
        val deLaCuenta = listOf(renglon("Coca", 25.0).copy(orderPromotionId = "promo-1"), renglon("Agua", 20.0))
        val enCola = CartItem(id = "c", type = CartItemType.ProductItem("p"), name = "Café", unitPrice = 3000, promotionInstanceId = "i1", promotionName = "Desayuno")

        val vistos = renglonesDeLaMesaParaVer(deLaCuenta, listOf(enCola), subtotalCents = 7500, combos = listOf(combo))

        assertEquals(listOf("Combo del día", null, "Desayuno"), vistos.map { it.combo?.name })
    }

    private fun enCola(nombre: String, centavos: Int) =
        CartItem(id = nombre, type = CartItemType.ProductItem("p-$nombre"), name = nombre, unitPrice = centavos)

    @Test
    fun `D14 el papel de una cuenta abierta sin red lleva sus rondas solo si cuadran y solo si es de esta caja`() {
        val rondas = listOf(enCola("Agua", 2000), enCola("Cafe", 3000))
        val sinRed = com.avoqado.pos.tables.data.TableSession.Active("t", "5", null, "local-1", "86-001", 0, 0,
            com.avoqado.pos.tables.data.TableSession.Mode.PAYING, isProvisional = true)
        assertEquals(rondas, renglonesDelPapelSinRed(sinRed, rondas, subtotalCents = 5000))
        assertTrue("cuenta del SERVIDOR: «Cuenta Mesa N» (D4)", renglonesDelPapelSinRed(sinRed.copy(isProvisional = false), rondas, 5000).isEmpty())
        assertTrue("no cuadran con lo cobrado", renglonesDelPapelSinRed(sinRed, rondas, 4500).isEmpty())
        assertTrue("sin rondas", renglonesDelPapelSinRed(sinRed, emptyList(), 0).isEmpty())
        // hz:28d26371:D2: $50 de productos y $5 de servicio son los $55 que se cobran.
        assertEquals(rondas, renglonesDelPapelSinRed(sinRed.copy(serviceChargeCents = 500), rondas, 5500))
        assertTrue("sin el cobro de la sesión viva no cuadra", renglonesDelPapelSinRed(sinRed, rondas, 5500).isEmpty())
    }
}
