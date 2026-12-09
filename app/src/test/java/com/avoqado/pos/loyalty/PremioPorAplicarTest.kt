package com.avoqado.pos.loyalty

import com.avoqado.pos.loyalty.data.ParteDelPremio
import com.avoqado.pos.loyalty.data.PremioPorAplicar
import com.avoqado.pos.loyalty.data.ScannedReward
import com.avoqado.pos.loyalty.data.WalletScanResponse
import com.avoqado.pos.loyalty.data.comoPremioPorAplicar
import com.avoqado.pos.loyalty.data.conMontoDelServidor
import com.avoqado.pos.loyalty.data.versionSiEsCombo
import com.avoqado.pos.loyalty.data.premioEstimadoCents
import com.avoqado.pos.loyalty.data.premioParaOfrecer
import com.avoqado.pos.loyalty.data.queFaltaAlPremio
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.presentation.cart.CartState
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 🔴 DINERO — cuánto baja la cuenta el premio de la cartilla, ANTES de cobrar.
 *
 * Estándar de Square y Toast: el premio aparece como descuento en la cuenta antes de
 * elegir cómo paga el cliente, así que efectivo, tarjeta y pago dividido ven el MISMO
 * total. El monto es un ESTIMADO con la regla del servidor (`calcularDescuento` de
 * `redeemStampReward.service.ts`): el que manda es el que el servidor confirma al crear la
 * venta.
 */
class PremioPorAplicarTest {

    private fun linea(precio: Int, cantidad: Int = 1, id: String = "l-$precio") = CartItem(
        id = id,
        type = CartItemType.ProductItem("p-$precio"),
        name = "Producto $precio",
        unitPrice = precio,
        quantity = cantidad,
    )

    private fun premio(tipo: String?, valor: Double?) = PremioPorAplicar(id = "rw1", etiqueta = "Premio", tipo = tipo, valor = valor)

    @Test
    fun `un premio de monto fijo baja ese monto`() {
        assertEquals(3000, premioEstimadoCents(premio("FIXED_AMOUNT", 30.0), listOf(linea(10000)), baseCents = 10000))
    }

    @Test
    fun `P1 un premio de monto fijo nunca baja mas que la cuenta`() {
        // El servidor lo topa contra la base: sin tope la cuenta quedaría en negativo.
        assertEquals(4000, premioEstimadoCents(premio("FIXED_AMOUNT", 50.0), listOf(linea(4000)), baseCents = 4000))
    }

    @Test
    fun `P1 un porcentaje se aplica a la cuenta ya descontada, no al precio de lista`() {
        // $100 con $20 de descuento de cuenta: el 10% es de $80, no de $100.
        assertEquals(800, premioEstimadoCents(premio("PERCENTAGE", 10.0), listOf(linea(10000)), baseCents = 8000))
    }

    @Test
    fun `un producto gratis descuenta el articulo mas caro de la cuenta`() {
        // Decisión D10 (como Square): si pide algo más caro que su café gratis, no paga la diferencia.
        val lineas = listOf(linea(2500, id = "pan"), linea(4000, id = "cafe"), linea(1500, cantidad = 3, id = "galleta"))
        assertEquals(4000, premioEstimadoCents(premio("FREE_PRODUCT", null), lineas, baseCents = 10500))
    }

    @Test
    fun `sin tipo o sin valor no se inventa un descuento - el servidor lo confirma al cobrar`() {
        assertEquals(0, premioEstimadoCents(premio(null, null), listOf(linea(10000)), baseCents = 10000))
        assertEquals(0, premioEstimadoCents(premio("FIXED_AMOUNT", null), listOf(linea(10000)), baseCents = 10000))
    }

    @Test
    fun `con el carrito vacio el premio vale cero - se escanea antes de agregar productos`() {
        assertEquals(0, premioEstimadoCents(premio("FIXED_AMOUNT", 30.0), emptyList(), baseCents = 0))
    }

    @Test
    fun `P1 el carrito resta el premio de su total y el boton de cobrar ya lo trae`() {
        val carrito = CartState(items = listOf(linea(10000)), pendingStampReward = premio("FIXED_AMOUNT", 30.0))

        assertEquals(3000, carrito.stampRewardCents)
        assertEquals(7000, carrito.totalCents)
        assertEquals("rw1", carrito.pendingStampRewardId)
    }

    @Test
    fun `P1 el premio se calcula sobre la cuenta despues del descuento de cuenta`() {
        val carrito = CartState(
            items = listOf(linea(10000)),
            orderDiscount = Discount(id = "d1", name = "20 pesos", value = 20.0, type = "FIXED"),
            pendingStampReward = premio("PERCENTAGE", 10.0),
        )

        assertEquals(2000, carrito.discountCents)
        assertEquals(800, carrito.stampRewardCents)
        assertEquals(7200, carrito.totalCents)
    }

    @Test
    fun `sin premio el carrito queda exactamente como antes`() {
        val carrito = CartState(items = listOf(linea(10000)))

        assertEquals(0, carrito.stampRewardCents)
        assertEquals(10000, carrito.totalCents)
        assertNull(carrito.pendingStampRewardId)
    }

    @Test
    fun `el escaneo trae tipo y valor del premio y se lee en pesos`() {
        val json = """{"found":true,"customer":{"id":"c1","firstName":"Ana","lastName":null},
            "stampsEarned":7,"stampsRequired":7,
            "rewardsToClaim":[{"id":"rw1","rewardLabel":"${'$'}30 de premio","rewardType":"FIXED_AMOUNT","rewardValue":30}]}"""
        val r = Json { ignoreUnknownKeys = true }.decodeFromString(WalletScanResponse.serializer(), json)

        assertEquals(
            PremioPorAplicar(id = "rw1", etiqueta = "\$30 de premio", tipo = "FIXED_AMOUNT", valor = 30.0),
            r.rewardsToClaim.single().comoPremioPorAplicar(),
        )
    }

    @Test
    fun `P1 efectivo corto por el premio - dice que paso, el total real y cuanto falta`() {
        val rechazado = com.avoqado.pos.payment.data.model.avisoDeEfectivoCortoPorPremio(
            com.avoqado.pos.payment.data.model.StampRewardOnOrder(applied = false, reason = "Este premio ya venció."),
            totalRealCents = 10000,
            recibidoCents = 7000,
        )
        val porMenos = com.avoqado.pos.payment.data.model.avisoDeEfectivoCortoPorPremio(
            com.avoqado.pos.payment.data.model.StampRewardOnOrder(applied = true, discountAmount = 25.0),
            totalRealCents = 7500,
            recibidoCents = 7000,
        )

        assertEquals("No se aplicó el premio: Este premio ya venció. El total es \$100.00: faltan \$30.00.", rechazado)
        assertEquals("El premio se aplicó por \$25.00. El total es \$75.00: faltan \$5.00.", porMenos)
    }

    @Test
    fun `P1 producto gratis con promociones en la cuenta no se estima - lo calcula el servidor`() {
        // Una línea de promoción guarda su precio YA repartido, y el servidor usa el de lista:
        // 2 cafés de $50 en 2×1 estimarían $25 contra los $50 del servidor (hallazgo P1 de Codex).
        val lineaDePromo = linea(2500, id = "cafe-promo").copy(promotionInstanceId = "inst-1", promotionId = "p-2x1")
        assertEquals(0, premioEstimadoCents(premio("FREE_PRODUCT", null), listOf(lineaDePromo, linea(2000)), baseCents = 4500))
        // Los otros tipos no dependen del precio unitario: se siguen estimando.
        assertEquals(3000, premioEstimadoCents(premio("FIXED_AMOUNT", 30.0), listOf(lineaDePromo), baseCents = 4500))
    }

    @Test
    fun `un servidor viejo que no manda tipo ni valor no rompe el escaneo`() {
        val premioViejo = ScannedReward(id = "rw1", rewardLabel = "Un café gratis")

        assertEquals(PremioPorAplicar("rw1", "Un café gratis", null, null), premioViejo.comoPremioPorAplicar())
    }

    // MARK: - Tarjeta de sellos fase 1 (hz:ca384958:D2): el premio regala SU producto, no «lo más caro»

    private fun producto(id: String, precio: Int, categoria: String? = null, cantidad: Int = 1) = CartItem(
        id = "l-$id",
        type = CartItemType.ProductItem(id),
        name = id,
        unitPrice = precio,
        quantity = cantidad,
        categoryId = categoria,
    )

    private val parteCafe = ParteDelPremio(tipo = "PRODUCTO", productId = "p-cafe", nombre = "Café")
    private val parteCafes = ParteDelPremio(tipo = "CATEGORIA", categoryId = "c-cafes", nombre = "Cafés", productIds = listOf("p-latte-viejo"))
    private fun premioConParte(parte: ParteDelPremio) =
        PremioPorAplicar(id = "rw1", etiqueta = "Café gratis", tipo = "FREE_PRODUCT", valor = null, partes = listOf(parte))

    @Test
    fun `con parte el estimado es esa pieza y no lo mas caro`() {
        val cuenta = listOf(producto("p-chilaquiles", 16500), producto("p-cafe", 4500))
        assertEquals(4500, premioEstimadoCents(premioConParte(parteCafe), cuenta, baseCents = 21000))

        val carrito = CartState(items = cuenta, pendingStampReward = premioConParte(parteCafe))
        assertEquals(4500, carrito.stampRewardCents)
        assertEquals(16500, carrito.totalCents)
        assertNull(carrito.faltanteDelPremio)
        assertTrue(carrito.premioAplica)
    }

    @Test
    fun `si falta la pieza el premio no aplica y dice que agregar`() {
        val cuenta = listOf(producto("p-chilaquiles", 16500))
        val carrito = CartState(items = cuenta, pendingStampReward = premioConParte(parteCafe))

        assertEquals("Agrega Café para usar el premio", carrito.faltanteDelPremio)
        assertFalse("el premio no viaja ni se resta", carrito.premioAplica)
        assertEquals(0, carrito.stampRewardCents)
        assertEquals("se cobra completo, como si no hubiera premio", 16500, carrito.totalCents)
        assertEquals(0, premioEstimadoCents(premioConParte(parteCafe), cuenta, baseCents = 16500))

        // Al agregar la pieza, el premio entra solo.
        val conCafe = carrito.copy(items = cuenta + producto("p-cafe", 4500))
        assertNull(conCafe.faltanteDelPremio)
        assertTrue(conCafe.premioAplica)
        assertEquals(4500, conCafe.stampRewardCents)
    }

    @Test
    fun `sin partes sigue lo mas caro`() {
        // Regresión: un premio de antes de la fase 1 (o de un servidor viejo) se estima como siempre.
        val cuenta = listOf(producto("p-chilaquiles", 16500), producto("p-cafe", 4500))
        val sinPartes = PremioPorAplicar(id = "rw1", etiqueta = "Gratis", tipo = "FREE_PRODUCT", valor = null)
        assertEquals(16500, premioEstimadoCents(sinPartes, cuenta, baseCents = 21000))
        assertNull(queFaltaAlPremio(sinPartes, cuenta, baseCents = 0))

        val carrito = CartState(items = cuenta, pendingStampReward = sinPartes)
        assertNull(carrito.faltanteDelPremio)
        assertTrue(carrito.premioAplica)
        assertEquals(16500, carrito.stampRewardCents)
    }

    @Test
    fun `un servidor sin partes no rompe el escaneo`() {
        val json = """{"found":true,"stampsEarned":7,"stampsRequired":7,
            "rewardsToClaim":[{"id":"rw1","rewardLabel":"Café gratis","rewardType":"FREE_PRODUCT","rewardValue":null}]}"""
        val r = Json { ignoreUnknownKeys = true }.decodeFromString(WalletScanResponse.serializer(), json)

        val premio = r.rewardsToClaim.single().comoPremioPorAplicar()
        assertNull(premio.partes)
        assertEquals(16500, premioEstimadoCents(premio, listOf(producto("p-chilaquiles", 16500)), baseCents = 16500))
        assertEquals(r.rewardsToClaim.single(), premioParaOfrecer(r.rewardsToClaim, listOf(producto("p-chilaquiles", 16500))))
    }

    @Test
    fun `el escaneo lleva las partes al premio de la venta`() {
        val ofrecido = ScannedReward(id = "rw1", rewardLabel = "Café gratis", rewardType = "FREE_PRODUCT", parts = listOf(parteCafe))
        assertEquals(listOf(parteCafe), ofrecido.comoPremioPorAplicar().partes)
    }

    @Test
    fun `con la foto omitida no declara faltante y deja que el servidor decida`() {
        val sinFoto = parteCafes.copy(productIds = null)
        val premio = premioConParte(sinFoto)
        val cuenta = listOf(producto("p-pan", 9000, categoria = "c-panes"))

        assertNull("no se afirma lo que no se puede ver", queFaltaAlPremio(premio, cuenta, baseCents = 0))
        val carrito = CartState(items = cuenta, pendingStampReward = premio)
        assertTrue("el premio viaja y el servidor decide", carrito.premioAplica)
        assertEquals("sin estimado: «Se calcula al cobrar»", 0, carrito.stampRewardCents)

        // Un renglón sin categoría en la caja también: podría ser de la categoría del premio.
        val sinCategoria = listOf(producto("p-latte", 6000, categoria = null))
        assertNull(queFaltaAlPremio(premioConParte(parteCafes), sinCategoria, baseCents = 0))
        assertEquals(0, premioEstimadoCents(premioConParte(parteCafes), sinCategoria, baseCents = 6000))
    }

    @Test
    fun `con promociones en la cuenta el premio con parte no se estima ni declara faltante`() {
        val promo = producto("p-cafe", 2500).copy(promotionInstanceId = "inst-1", promotionId = "p-2x1")
        val cuenta = listOf(promo, producto("p-pan", 2000))
        assertEquals(0, premioEstimadoCents(premioConParte(parteCafe), cuenta, baseCents = 4500))
        assertNull(queFaltaAlPremio(premioConParte(parteCafe), cuenta, baseCents = 0))
    }

    @Test
    fun `solo un premio de producto gratis declara faltante`() {
        val monto = PremioPorAplicar(id = "rw1", etiqueta = "\$30", tipo = "FIXED_AMOUNT", valor = 30.0, partes = listOf(parteCafe))
        assertNull(queFaltaAlPremio(monto, listOf(producto("p-pan", 9000)), baseCents = 0))
        assertEquals(3000, premioEstimadoCents(monto, listOf(producto("p-pan", 9000)), baseCents = 9000))
    }

    @Test
    fun `el escaneo ofrece el primero que aplica a la venta, no el primero de la lista`() {
        val pan = ScannedReward(id = "rw-pan", rewardLabel = "Pan gratis", rewardType = "FREE_PRODUCT",
            parts = listOf(ParteDelPremio("PRODUCTO", productId = "p-pan", nombre = "Pan")))
        val cafe = ScannedReward(id = "rw-cafe", rewardLabel = "Café gratis", rewardType = "FREE_PRODUCT", parts = listOf(parteCafe))

        assertEquals(cafe, premioParaOfrecer(listOf(pan, cafe), listOf(producto("p-cafe", 4500))))
        // Si ninguno aplica (cuenta vacía, se escanea antes de agregar), el más viejo: la caja le dice qué agregar.
        assertEquals(pan, premioParaOfrecer(listOf(pan, cafe), emptyList()))
        assertNull(premioParaOfrecer(emptyList(), emptyList()))
    }

    @Test
    fun `un premio con partes ilegibles no se ofrece ni se estima como lo mas caro`() {
        val roto = ScannedReward(id = "rw-roto", rewardLabel = "Roto", rewardType = "FREE_PRODUCT", partsUnreadable = true)
        val cafe = ScannedReward(id = "rw-cafe", rewardLabel = "Café gratis", rewardType = "FREE_PRODUCT", parts = listOf(parteCafe))
        val cuenta = listOf(producto("p-cafe", 4500))

        assertEquals(cafe, premioParaOfrecer(listOf(roto, cafe), cuenta))
        assertNull("sólo hay uno y no se puede leer", premioParaOfrecer(listOf(roto), cuenta))
    }

    // MARK: - Ronda 1 (hz:ca384958:D2)

    @Test
    fun `C5 con la foto omitida y un cafe de 45 en la cuenta no se estima - decide el servidor`() {
        val sinFoto = parteCafes.copy(productIds = null)
        val cuenta = listOf(producto("p-latte", 4500, categoria = "c-cafes"))
        assertEquals(0, premioEstimadoCents(premioConParte(sinFoto), cuenta, baseCents = 4500))
        assertNull(queFaltaAlPremio(premioConParte(sinFoto), cuenta, baseCents = 0))
    }

    @Test
    fun `C6 con una promocion en la cuenta el escaneo ofrece el cafe y no el pan que no esta`() {
        val promo = producto("p-cafe", 2500).copy(promotionInstanceId = "inst-1", promotionId = "p-2x1")
        val cuenta = listOf(promo, producto("p-cafe", 4500, cantidad = 1).copy(id = "l-cafe-2"))
        val pan = ScannedReward(id = "rw-pan", rewardLabel = "Pan gratis", rewardType = "FREE_PRODUCT",
            parts = listOf(ParteDelPremio("PRODUCTO", productId = "p-pan", nombre = "Pan")))
        val cafe = ScannedReward(id = "rw-cafe", rewardLabel = "Café gratis", rewardType = "FREE_PRODUCT", parts = listOf(parteCafe))

        assertEquals(cafe, premioParaOfrecer(listOf(pan, cafe), cuenta))
        // El pan que no está sigue diciendo que falta, aunque haya una promoción (ella sólo impide calcular el importe).
        assertEquals("Agrega Pan para usar el premio", queFaltaAlPremio(pan.comoPremioPorAplicar(), cuenta, baseCents = 0))
        // Y con sólo premios que faltan, el más viejo: la caja le dice qué agregar.
        assertEquals(pan, premioParaOfrecer(listOf(pan), cuenta))
    }

    @Test
    fun `C6 aplica gana a por confirmar y este a falta`() {
        val pan = ScannedReward(id = "rw-pan", rewardLabel = "Pan", rewardType = "FREE_PRODUCT",
            parts = listOf(ParteDelPremio("PRODUCTO", productId = "p-pan", nombre = "Pan")))
        val porConfirmar = ScannedReward(id = "rw-cat", rewardLabel = "Un café", rewardType = "FREE_PRODUCT",
            parts = listOf(parteCafes.copy(productIds = null)))
        val aplica = ScannedReward(id = "rw-cafe", rewardLabel = "Café", rewardType = "FREE_PRODUCT", parts = listOf(parteCafe))
        val cuenta = listOf(producto("p-cafe", 4500, categoria = "c-cafes"))

        assertEquals(aplica, premioParaOfrecer(listOf(pan, porConfirmar, aplica), cuenta))
        assertEquals(porConfirmar, premioParaOfrecer(listOf(pan, porConfirmar), cuenta))
    }

    // MARK: - Ronda 2 (hz:ca384958:D2)

    @Test
    fun `D4 un cafe suelto fuera del combo cuenta como aplica y gana a un premio por confirmar`() {
        val combo = listOf(
            producto("p-hamburguesa", 8000).copy(id = "l-ham", promotionInstanceId = "inst-1", promotionId = "combo"),
            producto("p-papas", 3000).copy(id = "l-papas", promotionInstanceId = "inst-1", promotionId = "combo"),
        )
        val cuenta = combo + producto("p-cafe", 4500)
        val categoriaSinFoto = ScannedReward(id = "rw-cat", rewardLabel = "Un café de la carta", rewardType = "FREE_PRODUCT",
            parts = listOf(parteCafes.copy(productIds = null)))
        val cafe = ScannedReward(id = "rw-cafe", rewardLabel = "Café gratis", rewardType = "FREE_PRODUCT", parts = listOf(parteCafe))

        assertEquals(cafe, premioParaOfrecer(listOf(categoriaSinFoto, cafe), cuenta))
        // El café que sólo viene DENTRO del combo no se afirma: queda por confirmar (el combo reparte su precio).
        val cafeEnElCombo = combo + producto("p-cafe", 2500).copy(id = "l-cafe-combo", promotionInstanceId = "inst-1", promotionId = "combo")
        assertEquals(categoriaSinFoto, premioParaOfrecer(listOf(categoriaSinFoto, cafe), cafeEnElCombo))
        // El importe sigue sin calcularse con promociones: «Se calcula al cobrar».
        assertEquals(0, premioEstimadoCents(premioConParte(parteCafe), cuenta, baseCents = 15500))
    }

    // MARK: - Fase 2 (hz:ca384958:D3): el combo

    @Test
    fun `un cafe suelto y una promocion de otro producto - «2 de Cafes» dice «Agrega Cafe» aunque el monto quede por confirmar`() {
        val dosDeCafe = PremioPorAplicar(id = "rw1", etiqueta = "2 cafés", tipo = "FREE_PRODUCT", valor = null, partes = listOf(parteCafe, parteCafe))
        val promo = producto("p-pan", 2500).copy(id = "l-promo", promotionInstanceId = "inst-1", promotionId = "p-2x1")
        val cuenta = listOf(promo, producto("p-cafe", 4500))

        assertEquals("un café cubre una parte, no dos", "Agrega Café para usar el premio", queFaltaAlPremio(dosDeCafe, cuenta, baseCents = 0))
        assertEquals(com.avoqado.pos.loyalty.data.EstadoDelPremio.FALTA, com.avoqado.pos.loyalty.data.estadoDelPremio(dosDeCafe, cuenta, 0))
        assertEquals("con promociones el monto queda «Se calcula al cobrar»", 0, premioEstimadoCents(dosDeCafe, cuenta, baseCents = 7000))
        // Con el segundo café fuera de la promoción ya caben las dos partes.
        val conDos = cuenta + producto("p-cafe", 4500).copy(id = "l-cafe-2")
        assertNull(queFaltaAlPremio(dosDeCafe, conDos, baseCents = 0))
    }

    @Test
    fun `con montoDelServidor vigente las faltantes se siguen calculando`() {
        val gel = ParteDelPremio("PRODUCTO", productId = "p-gel", nombre = "Gel")
        val limonada = ParteDelPremio("PRODUCTO", productId = "p-limonada", nombre = "Limonada")
        val cuenta = listOf(producto("p-gel", 8000))
        val combo = PremioPorAplicar(id = "rw1", etiqueta = "Gel y limonada", tipo = "FREE_PRODUCT", valor = null, partes = listOf(gel, limonada))
            .conMontoDelServidor(80.0, cuenta, baseCents = 8000)

        assertEquals("Agrega Limonada para usar el premio", queFaltaAlPremio(combo, cuenta, baseCents = 8000))
    }

    @Test
    fun `los rechazos nuevos del combo se dicen con su texto`() {
        fun aviso(code: String) = com.avoqado.pos.payment.data.model.cobroConPremio(
            10000, 0, com.avoqado.pos.payment.data.model.StampRewardOnOrder(applied = false, code = code, reason = "x"),
        ).aviso
        assertEquals("Actualiza la app para canjear este premio. Se cobra el precio completo.", aviso("STAMP_REWARD_UPDATE_APP"))
        assertEquals("El premio cambió: vuelve a leer la tarjeta. Se cobra el precio completo.", aviso("STAMP_REWARD_CHANGED"))
        assertEquals("Este premio no se puede usar sin una parte. Se cobra el precio completo.", aviso("STAMP_REWARD_SKIP_INVALID"))
        assertEquals("El premio necesita internet: quítalo o cóbralo con red. Se cobra el precio completo.", aviso("STAMP_REWARD_NEEDS_NETWORK"))
        assertEquals(
            "El premio combo se usa al cobrar: cóbralo ahora o guárdalo para otra visita. Se cobra el precio completo.",
            aviso("STAMP_REWARD_ONLY_AT_CHECKOUT"),
        )
    }

    @Test
    fun `el escaneo lleva la version del premio a la venta`() {
        val ofrecido = ScannedReward(id = "rw1", rewardLabel = "Combo", rewardType = "FREE_PRODUCT", parts = listOf(parteCafe, parteCafes),
            version = "2026-12-01T10:00:00.000Z")
        assertEquals("2026-12-01T10:00:00.000Z", ofrecido.comoPremioPorAplicar().version)
        assertEquals("2026-12-01T10:00:00.000Z", ofrecido.comoPremioPorAplicar().versionSiEsCombo())
        assertNull("un premio de una parte no la manda", ofrecido.copy(parts = listOf(parteCafe)).comoPremioPorAplicar().versionSiEsCombo())
    }

    // MARK: - Fase 2 (hz:ca384958:D3): «Usar sin …»

    /** Codex r4 #3, en el carrito: con el único Café dentro de una promoción, la fila dice «Agrega Café…», no «Se calcula al cobrar». */
    @Test
    fun `Codex r4 3 - dos Cafes y un Pan con el unico Cafe en una promocion - el carrito dice que falta el Cafe`() {
        val panaderia = ParteDelPremio("CATEGORIA", categoryId = "c-panes", nombre = "Panadería", productIds = listOf("p-pan"))
        val premio = PremioPorAplicar(id = "rw1", etiqueta = "Dos cafés y un pan", tipo = "FREE_PRODUCT", valor = null,
            partes = listOf(parteCafe, parteCafe, panaderia))
        val cuenta = listOf(
            producto("p-cafe", 4500).copy(promotionInstanceId = "inst-1", promotionId = "p-2x1"),
            producto("p-pan", 3000, "c-panes"),
        )
        assertEquals(com.avoqado.pos.loyalty.data.EstadoDelPremio.FALTA, com.avoqado.pos.loyalty.data.estadoDelPremio(premio, cuenta, 7500))
        assertTrue(queFaltaAlPremio(premio, cuenta, 7500).orEmpty().contains("Café"))
        assertFalse(CartState(items = cuenta, pendingStampReward = premio).premioAplica)
    }

    private val gel = ParteDelPremio("PRODUCTO", productId = "p-gel", nombre = "Gel")
    private val limonada = ParteDelPremio("PRODUCTO", productId = "p-limonada", nombre = "Limonada")
    private val gelYLimonada = PremioPorAplicar(id = "rw1", etiqueta = "Gel y limonada", tipo = "FREE_PRODUCT", valor = null,
        partes = listOf(gel, limonada), version = "v1")
    private val soloGel = listOf(producto("p-gel", 8000), producto("p-pan", 10000))

    @Test
    fun `la eleccion viaja con el premio`() {
        assertEquals("se ofrece dejar la Limonada", listOf(1), com.avoqado.pos.loyalty.data.partesQueSePuedenDejar(gelYLimonada, soloGel))
        val elegido = gelYLimonada.copy(sinPartes = listOf(1))
        assertTrue(com.avoqado.pos.loyalty.data.eleccionVigente(elegido, soloGel))
        assertNull("sin la Limonada ya no falta nada", queFaltaAlPremio(elegido, soloGel, baseCents = 18000))
        assertEquals("sólo el Gel", 8000, premioEstimadoCents(elegido, soloGel, baseCents = 18000))
        assertEquals(listOf(com.avoqado.pos.loyalty.data.ParteQueSeSalta(productId = "p-limonada")),
            com.avoqado.pos.loyalty.data.partesQueSeSaltan(elegido, soloGel))
        // Viaja guardada (el carrito la serializa con la venta).
        val json = Json { ignoreUnknownKeys = true }
        assertEquals(elegido, json.decodeFromString(PremioPorAplicar.serializer(), json.encodeToString(PremioPorAplicar.serializer(), elegido)))
        // Con la Limonada en la cuenta la elección ya no vale: se regalan las dos.
        val conLimonada = soloGel + producto("p-limonada", 3500)
        assertFalse(com.avoqado.pos.loyalty.data.eleccionVigente(elegido, conLimonada))
        assertEquals(11500, premioEstimadoCents(elegido, conLimonada, baseCents = 21500))
        assertNull(com.avoqado.pos.loyalty.data.partesQueSeSaltan(elegido, conLimonada))
        // Un premio de una parte nunca ofrece «Usar sin».
        assertNull(com.avoqado.pos.loyalty.data.partesQueSePuedenDejar(gelYLimonada.copy(partes = listOf(limonada)), soloGel))
        // Con una promoción en la cuenta, tampoco: la caja no sabe el importe.
        assertNull(com.avoqado.pos.loyalty.data.partesQueSePuedenDejar(gelYLimonada,
            soloGel + producto("p-x", 100).copy(id = "l-promo", promotionInstanceId = "promo-1")))
        // Sin nada cubierto no hay qué regalar.
        assertNull(com.avoqado.pos.loyalty.data.partesQueSePuedenDejar(gelYLimonada, listOf(producto("p-pan", 10000))))
    }

    // MARK: - Codex r1 del código ANDROID (fase 2)

    @Test
    fun `Codex r1 4 - premio de una parte con un renglon de promocion que redondea a cero por pieza viaja como en la fase 1`() {
        // Tres cafés de una promoción por $0.01: la caja reparte 0 por pieza; el SERVIDOR conserva el centavo y decide.
        val cuenta = listOf(producto("p-cafe", 0, cantidad = 3).copy(promotionInstanceId = "inst-1", promotionId = "p-tres"), producto("p-pan", 5000))
        val premio = premioConParte(parteCafe)
        assertNull(queFaltaAlPremio(premio, cuenta, baseCents = 5000))
        assertEquals(com.avoqado.pos.loyalty.data.EstadoDelPremio.POR_CONFIRMAR,
            com.avoqado.pos.loyalty.data.estadoDelPremio(premio, cuenta, baseCents = 5000))
        assertTrue(CartState(items = cuenta, pendingStampReward = premio).premioAplica)
    }

    @Test
    fun `Codex r1 3 - una promocion ajena sin categoria no esconde la Limonada que falta`() {
        val geles = ParteDelPremio("CATEGORIA", categoryId = "c-geles", nombre = "Geles", productIds = listOf("p-gel"))
        val premio = gelYLimonada.copy(partes = listOf(geles, limonada))
        val cuenta = listOf(producto("p-gel", 8000, "c-geles"), producto("p-x", 100).copy(id = "l-promo", promotionInstanceId = "promo-1"))
        assertEquals("Agrega Limonada para usar el premio", queFaltaAlPremio(premio, cuenta, baseCents = 8100))
        assertEquals(com.avoqado.pos.loyalty.data.EstadoDelPremio.FALTA,
            com.avoqado.pos.loyalty.data.estadoDelPremio(premio, cuenta, baseCents = 8100))
    }

    @Test
    fun `huellaDeLaCuenta no cambia con la eleccion`() {
        val antes = com.avoqado.pos.loyalty.data.huellaDeLaCuenta(soloGel, 18000)
        val conMonto = gelYLimonada.copy(sinPartes = listOf(1)).conMontoDelServidor(80.0, soloGel, baseCents = 18000)
        assertEquals(antes, conMonto.montoDelServidor!!.huella)
        assertEquals(gelYLimonada.conMontoDelServidor(80.0, soloGel, 18000).montoDelServidor, conMonto.montoDelServidor)
    }
}
