package com.avoqado.pos.printing.routing

import com.avoqado.pos.core.data.lan.KdsComanda
import com.avoqado.pos.core.data.lan.KdsLanProtocol
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * «La caja decide por estación» (spec 2026-09-27 §5). Mismos casos que `KitchenDeliveryPolicyTests` de avoqado-ios.
 */
class KitchenDeliveryPolicyTest {

    private val cocina = StationInfo(id = "st_cocina", name = "Cocina", printerId = "pr_1")
    private val barraConImpresora = StationInfo(id = "st_barra", name = "Barra", printerId = "pr_2", hasKitchenDisplay = true)
    private val barraSoloPantalla = StationInfo(id = "st_barra", name = "Barra", printerId = null, hasKitchenDisplay = true)
    private val postresSinNada = StationInfo(id = "st_postres", name = "Postres", printerId = null)

    private fun plan(stationId: String?) = TicketPlan(
        stationId = stationId,
        unrouted = stationId == null,
        lines = listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_${stationId ?: "none"}"))),
    )

    private fun config(vararg stations: StationInfo) = PrintConfig(stations = stations.toList(), defaultStationId = "st_cocina")

    @Test
    fun `solo impresora - imprime como hoy con o sin acuse`() {
        val planes = listOf(plan("st_cocina"))
        for (acusadas in listOf(emptySet(), setOf("st_cocina"))) {
            val r = KitchenDeliveryPolicy.decidir(planes, config(cocina), acusadas)
            assertEquals(planes, r.aImprimir)
            assertEquals(emptyList<String>(), r.respaldo)
        }
    }

    @Test
    fun `impresora mas pantalla - imprime como hoy con o sin acuse`() {
        val planes = listOf(plan("st_barra"))
        for (acusadas in listOf(emptySet(), setOf("st_barra"))) {
            val r = KitchenDeliveryPolicy.decidir(planes, config(cocina, barraConImpresora), acusadas)
            assertEquals(planes, r.aImprimir)
            assertEquals(emptyList<String>(), r.respaldo)
        }
    }

    @Test
    fun `P1 solo pantalla con acuse de su pantalla - NO se imprime`() {
        val r = KitchenDeliveryPolicy.decidir(listOf(plan("st_cocina"), plan("st_barra")), config(cocina, barraSoloPantalla), acusadas = setOf("st_barra"))
        assertEquals(listOf("st_cocina"), r.aImprimir.map { it.stationId })
        assertEquals(emptyList<String>(), r.respaldo)
    }

    @Test
    fun `P1 solo pantalla sin acuse - sale en papel de respaldo, con o sin internet`() {
        val r = KitchenDeliveryPolicy.decidir(listOf(plan("st_cocina"), plan("st_barra")), config(cocina, barraSoloPantalla), acusadas = emptySet())
        assertEquals(listOf("st_cocina", "st_barra"), r.aImprimir.map { it.stationId })
        assertEquals(listOf("st_barra"), r.respaldo)
    }

    @Test
    fun `P1 el acuse decide POR ESTACION - Barra acusa y Postres no`() {
        val postres = StationInfo(id = "st_postres", name = "Postres", printerId = null, hasKitchenDisplay = true)
        val r = KitchenDeliveryPolicy.decidir(
            listOf(plan("st_barra"), plan("st_postres")), config(cocina, barraSoloPantalla, postres), acusadas = setOf("st_barra"),
        )
        assertEquals(listOf("st_postres"), r.aImprimir.map { it.stationId })
        assertEquals(listOf("st_postres"), r.respaldo)
    }

    @Test
    fun `planesConPantalla son los de estaciones activas con pantalla - sin estacion y sin pantalla no se empujan`() {
        val postresSinNada = StationInfo(id = "st_postres", name = "Postres", printerId = null)
        val planes = listOf(plan("st_cocina"), plan("st_barra"), plan("st_postres"), plan(null))
        val conPantalla = KitchenDeliveryPolicy.planesConPantalla(planes, config(cocina, barraConImpresora, postresSinNada))
        assertEquals(listOf("st_barra"), conPantalla.map { it.stationId })
        assertEquals(emptyList<TicketPlan>(), KitchenDeliveryPolicy.planesConPantalla(planes, config(cocina, barraSoloPantalla.copy(active = false))))
    }

    @Test
    fun `mensajeParaPantalla lleva el folio del servidor, el id del renglon o uno sintetico`() {
        val plan = TicketPlan(
            stationId = "st_barra", unrouted = false,
            lines = listOf(
                ConsolidatedLine("Café", 2, listOf("Sin azúcar"), "caliente", listOf("oi_2", "oi_3")),
                ConsolidatedLine("Té", 1, emptyList(), null, emptyList()),
            ),
        )
        val m = KitchenDeliveryPolicy.mensajeParaPantalla(plan, "venue-1", "tablet-1", "sale:ext-1", "1234", "En tienda", "ord-1", 5L)
        assertEquals("sale:ext-1:st_barra", m.sourceKey)
        assertEquals("st_barra", m.stationId)
        assertEquals("tablet-1", m.deviceId)
        assertEquals("ord-1", m.orderId)
        assertEquals(5L, m.createdAtMillis)
        assertEquals(listOf("oi_2", "sale:ext-1:st_barra#1"), m.items.map { it.id })
        assertEquals(listOf("Sin azúcar"), m.items[0].modifiers)
        assertEquals("caliente", m.items[0].notes)
        assertEquals(1, m.version)
        assertEquals("comanda", m.op)
        // Sin tiempo (mostrador): ningún renglón lo trae.
        assertEquals(listOf(null, null), m.items.map { it.course })
    }

    @Test
    fun `KDS 3_6 el mensaje de un curso lleva su tiempo en cada renglon`() {
        val plan = TicketPlan(
            stationId = "st_barra", unrouted = false,
            lines = listOf(ConsolidatedLine("Guacamole", 2, emptyList(), null, listOf("oi_1"))),
        )
        val m = KitchenDeliveryPolicy.mensajeParaPantalla(plan, "venue-1", "tablet-1", "round:rk-1", "1234", "Mesa 8", "ord-1", 5L, "Aperitivos")
        assertEquals("Mesa 8", m.orderType)
        assertEquals(listOf("Aperitivos"), m.items.map { it.course })
    }

    @Test
    fun `P1 D40 la nota de cada parte viaja por WiFi y una comanda enorme viaja sin ellas antes que no llegar`() {
        val chica = TicketPlan(
            stationId = "st_barra", unrouted = false,
            lines = listOf(ConsolidatedLine("Paquete Completo", 1, listOf("Consomé\nNota: sin cebolla", "Agua"), null, listOf("oi_1"))),
        )
        val m = KitchenDeliveryPolicy.mensajeParaPantalla(chica, "venue-1", "tablet-1", "sale:ext-1", "1234", "En tienda", "ord-1", 5L)
        assertEquals(listOf("Consomé\nNota: sin cebolla", "Agua"), m.items[0].modifiers)

        // Codex r1 #6, r2 #1, r3 #1: 100 paquetes IGUALES con 100 notas distintas ya no se juntan en un renglón y el mensaje pasa el
        // tope de 64 KB del receptor (corta sin acuse). Sin notas debe quedar BYTE A BYTE igual al de antes de D40: un renglón ×100.
        val config = PrintConfig(stations = listOf(barraSoloPantalla.copy(active = true)), defaultStationId = "st_barra")
        val partes = List(8) { "Parte $it" }
        fun renglones(conNotas: Boolean) = List(100) { i ->
            RoutableItem("oi_$i", "paquete", null, "Paquete Completo", 1,
                partes.map { p -> if (conNotas) com.avoqado.pos.pos.domain.etiquetaEnCocina(p, "nota $i " + "x".repeat(150)) else p }, "sin sal")
        }
        fun mensaje(items: List<RoutableItem>) = KitchenDeliveryPolicy.mensajeParaPantalla(
            PrintRoutingMapper.rutear(items, config, omitirSinComanda = false).plans.single(), "venue-1", "tablet-1", "sale:ext-2",
            "1235", "En tienda", "ord-2", 5L, productoDe = items.associate { it.orderItemId to it.productId },
        )
        val conNotas = renglones(true)
        assertEquals(100, PrintRoutingMapper.rutear(conNotas, config, omitirSinComanda = false).plans.single().lines.size)
        val enviado = KdsLanProtocol.encode(mensaje(conNotas))
        assertEquals(KdsLanProtocol.encode(mensaje(renglones(false))), enviado)
        assertEquals(1, mensaje(conNotas).items.size)
        assertTrue(enviado.toByteArray().size <= com.avoqado.pos.core.data.lan.LineaAcotada.MAX_BYTES)

        // Si cabe con notas, se manda con notas (sin margen de más: el receptor acepta hasta el tope exacto).
        val pocas = renglones(true).take(3)
        assertTrue(mensaje(pocas).items.all { it.modifiers.first().contains("\nNota: ") })
    }

    @Test
    fun `P1 D40 juntar sin notas usa el producto por id como el ruteo (dos productos con el mismo nombre no se juntan)`() {
        val lineas = listOf(
            ConsolidatedLine("Taco", 1, listOf("Salsa\nNota: verde"), null, listOf("a")),
            ConsolidatedLine("Taco", 1, listOf("Salsa\nNota: roja"), null, listOf("b")),
            ConsolidatedLine("Taco", 1, listOf("Salsa\nNota: roja"), null, listOf("c")),
        )
        val juntas = KitchenDeliveryPolicy.juntarSinNotas(lineas, mapOf("a" to "taco-1", "b" to "taco-1", "c" to "taco-2"))
        assertEquals(listOf(2, 1), juntas.map { it.quantity })
        assertEquals(listOf(listOf("a", "b"), listOf("c")), juntas.map { it.orderItemIds })
        assertEquals(listOf("Salsa"), juntas.first().modifiers)
    }

    @Test
    fun `P1 juntar sin notas no junta dos pesadas distintas del mismo producto (hz a9657299 D1)`() {
        val lineas = listOf("0.850", "0.500", "0.850").mapIndexed { i, kg -> ConsolidatedLine("Arrachera ($kg kg)", 1, listOf("Salsa\nNota: $i"), null, listOf("r$i")) }
        val juntas = KitchenDeliveryPolicy.juntarSinNotas(lineas, mapOf("r0" to "arrachera", "r1" to "arrachera", "r2" to "arrachera"))
        assertEquals(listOf(2 to "Arrachera (0.850 kg)", 1 to "Arrachera (0.500 kg)"), juntas.map { it.quantity to it.productName })
        // Sin peso, como siempre: el producto manda, no su nombre (cambiaron «Taco» por «Taco al pastor» a media cuenta).
        val renombrado = listOf("Taco", "Taco al pastor").mapIndexed { i, n -> ConsolidatedLine(n, 1, emptyList(), null, listOf("t$i")) }
        assertEquals(listOf(2 to "Taco"), KitchenDeliveryPolicy.juntarSinNotas(renombrado, mapOf("t0" to "taco", "t1" to "taco")).map { it.quantity to it.productName })
    }

    @Test
    fun `P1 H4 - estacion sin impresora y SIN pantalla imprime como hoy`() {
        val r = KitchenDeliveryPolicy.decidir(listOf(plan("st_postres")), config(cocina, postresSinNada), acusadas = emptySet())
        assertEquals(listOf("st_postres"), r.aImprimir.map { it.stationId })
        assertFalse(KitchenDeliveryPolicy.esSoloPantalla(postresSinNada))
    }

    @Test
    fun `sin estacion, estacion borrada o config vacia - como hoy`() {
        val planes = listOf(plan(null), plan("st_borrada"))
        assertEquals(planes, KitchenDeliveryPolicy.decidir(planes, config(cocina, barraSoloPantalla), acusadas = emptySet()).aImprimir)
        assertEquals(planes, KitchenDeliveryPolicy.decidir(planes, PrintConfig(), acusadas = emptySet()).aImprimir)
    }

    @Test
    fun `una estacion inactiva no es solo pantalla`() {
        assertFalse(KitchenDeliveryPolicy.esSoloPantalla(barraSoloPantalla.copy(active = false)))
    }

    @Test
    fun `conRespaldo marca solo esas estaciones y heredarRespaldo lo pasa a la config vigente`() {
        val congelada = KitchenDeliveryPolicy.conRespaldo(config(cocina, barraSoloPantalla), listOf("st_barra"))
        assertEquals(listOf(false, true), congelada.stations.map { it.respaldoLocal })

        val vigente = config(cocina, barraSoloPantalla.copy(name = "Barra nueva"))
        val heredada = KitchenDeliveryPolicy.heredarRespaldo(de = congelada, en = vigente)
        assertEquals(listOf(false, true), heredada.stations.map { it.respaldoLocal })
        assertEquals("Barra nueva", heredada.stations[1].name)
    }

    /** hz:fb02e3e1:D5: iba de respaldo porque no tenía impresora; ya se la pusieron, y con la marca salía en la de la default. */
    @Test
    fun `la estacion que ya tiene impresora deja de ir de respaldo`() {
        val congelada = KitchenDeliveryPolicy.conRespaldo(config(cocina, barraSoloPantalla), listOf("st_barra"))
        val heredada = KitchenDeliveryPolicy.heredarRespaldo(de = congelada, en = config(cocina, barraSoloPantalla.copy(printerId = "p_barra")))
        assertEquals(listOf(false, false), heredada.stations.map { it.respaldoLocal })
    }

    @Test
    fun `sin respaldo la config es la misma`() {
        val c = config(cocina)
        assertTrue(KitchenDeliveryPolicy.conRespaldo(c, emptyList()) === c)
    }

    @Test
    fun `P1 el folio es el del servidor - sale y round, con estacion o none`() {
        assertEquals("sale:ext-1:st_barra", KitchenDeliveryPolicy.folio("sale:ext-1", "st_barra"))
        assertEquals("round:rk-9:st_barra", KitchenDeliveryPolicy.folio("round:rk-9", "st_barra"))
        assertEquals("sale:ext-1:none", KitchenDeliveryPolicy.folio("sale:ext-1", null))
    }

    @Test
    fun `P1 se marca el respaldo de estaciones que existen, y sin folio no se marca nada`() {
        val c = config(cocina, barraSoloPantalla)
        val marcas = KitchenDeliveryPolicy.marcasDeRespaldo(listOf("st_barra", "st_borrada"), c, origen = "sale:ext-1", label = "1234")
        assertEquals(listOf(KitchenDeliveryPolicy.MarcaDePapel("sale:ext-1:st_barra", "st_barra", "1234")), marcas)
        assertEquals(
            emptyList<KitchenDeliveryPolicy.MarcaDePapel>(),
            KitchenDeliveryPolicy.marcasDeRespaldo(listOf("st_barra"), c, origen = null, label = "1234"),
        )
    }

    @Test
    fun `el encabezado de respaldo dice la estacion`() {
        assertEquals("RESPALDO · Barra · pantalla sin conexión", KitchenDeliveryPolicy.encabezadoDeRespaldo("Barra"))
    }

    @Test
    fun `el aviso sin red nombra las estaciones solo pantalla en el orden de la config - y dice que es si la pantalla no contesta`() {
        assertNull(KitchenDeliveryPolicy.avisoSinRed(config(cocina, barraConImpresora)))
        assertEquals("Las comandas de Barra salen en papel si la pantalla no contesta", KitchenDeliveryPolicy.avisoSinRed(config(cocina, barraSoloPantalla)))
        val tres = config(
            barraSoloPantalla,
            StationInfo(id = "st_p", name = "Postres", hasKitchenDisplay = true),
            StationInfo(id = "st_c", name = "Café", hasKitchenDisplay = true),
        )
        assertEquals("Las comandas de Barra, Postres y Café salen en papel si la pantalla no contesta", KitchenDeliveryPolicy.avisoSinRed(tres))
    }

    @Test
    fun `el aviso de racha nombra las pantallas que no se alcanzan, y nada si ninguna`() {
        val c = config(cocina, barraSoloPantalla, StationInfo(id = "st_p", name = "Postres", hasKitchenDisplay = true))
        assertNull(KitchenDeliveryPolicy.avisoDeRacha(emptySet(), c))
        assertEquals("La pantalla de Barra no se alcanza por el WiFi", KitchenDeliveryPolicy.avisoDeRacha(setOf("st_barra"), c))
        assertEquals("Las pantallas de Barra y Postres no se alcanzan por el WiFi", KitchenDeliveryPolicy.avisoDeRacha(setOf("st_p", "st_barra"), c))
        assertNull("una estación que ya no existe en la config no se nombra", KitchenDeliveryPolicy.avisoDeRacha(setOf("st_borrada"), c))
    }

    /** D6 de Flautas (opción B): los nombres vienen del servidor; el texto no promete entrega ni habla del WiFi. */
    @Test
    fun `D6 el aviso de pantallas sin internet nombra las que el servidor no ve, y nada si ninguna`() {
        assertNull(KitchenDeliveryPolicy.avisoDePantallasSinInternet(emptyList()))
        assertEquals(
            "La pantalla de cocina de COCINA 1 no está conectada a internet",
            KitchenDeliveryPolicy.avisoDePantallasSinInternet(listOf("COCINA 1")),
        )
        assertEquals(
            "Las pantallas de cocina de Barra, Postres y Café no están conectadas a internet",
            KitchenDeliveryPolicy.avisoDePantallasSinInternet(listOf("Barra", "Postres", "Café")),
        )
    }

    @Test
    fun `P1 el aviso de racha ignora una estacion cuya pantalla se apago`() {
        val c = config(cocina, barraSoloPantalla.copy(hasKitchenDisplay = false))
        assertNull(KitchenDeliveryPolicy.avisoDeRacha(setOf("st_barra"), c))
    }

    @Test
    fun `P1 el aviso de racha ignora una estacion desactivada`() {
        val c = config(cocina, barraSoloPantalla.copy(active = false))
        assertNull(KitchenDeliveryPolicy.avisoDeRacha(setOf("st_barra"), c))
    }

    @Test
    fun `el aviso de racha sigue avisando cuando la estacion esta activa y con pantalla`() {
        val c = config(cocina, barraSoloPantalla)
        assertEquals("La pantalla de Barra no se alcanza por el WiFi", KitchenDeliveryPolicy.avisoDeRacha(setOf("st_barra"), c))
    }

    @Test
    fun `respaldoLocal no viene del servidor - una config sin el campo lo deja apagado`() {
        val json = Json { ignoreUnknownKeys = true }
        val estacion = json.decodeFromString(StationInfo.serializer(), """{"id":"st_barra","name":"Barra","hasKitchenDisplay":true}""")
        assertFalse(estacion.respaldoLocal)
    }
}
