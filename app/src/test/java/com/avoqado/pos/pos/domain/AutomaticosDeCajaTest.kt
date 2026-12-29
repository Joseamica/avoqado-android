package com.avoqado.pos.pos.domain

import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.pos.data.model.ReglaAutomatica
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.ZoneId

/** Qué descuento automático toca (hz:3d4be3d8:D3). La ventana sale de la tabla que también corre el SERVIDOR: manda él. */
class AutomaticosDeCajaTest {

    private val zona = ZoneId.of("America/Mexico_City")
    private val ahora = Instant.parse("2026-10-02T23:00:00Z") // viernes, 17:00 en la Ciudad de México

    private fun regla(
        id: String = "r1",
        value: Double = 10.0,
        priority: Int = 0,
        scope: String = "ITEM",
        productIds: List<String> = emptyList(),
        categoryIds: List<String> = emptyList(),
        validFrom: String? = null,
        validUntil: String? = null,
        daysOfWeek: List<Int> = emptyList(),
        timeFrom: String? = null,
        timeUntil: String? = null,
    ) = ReglaAutomatica(
        id = id, name = "Regla $id", value = value, priority = priority, scope = scope,
        productIds = productIds, categoryIds = categoryIds, validFrom = validFrom, validUntil = validUntil,
        daysOfWeek = daysOfWeek, timeFrom = timeFrom, timeUntil = timeUntil, firma = "firma-$id",
    )

    private fun elegida(vararg reglas: ReglaAutomatica, producto: String = "p1", categoria: String? = "c1") =
        AutomaticosDeCaja.elegir(reglas.toList(), producto, categoria, ahora, zona)?.id

    @Test
    fun `la ventana de dias y horas contesta igual que el SERVIDOR`() {
        val casos = Json.parseToJsonElement(File("src/test/resources/ventanaDeDescuento.json").readText()).jsonArray
        assertTrue("La tabla llegó con ${casos.size} casos", casos.size >= 30)

        val distintos = casos.map { it.jsonObject }.filter { caso ->
            val r = caso.getValue("regla").jsonObject
            val vigente = AutomaticosDeCaja.vigente(
                regla(
                    daysOfWeek = r.getValue("daysOfWeek").jsonArray.map { it.jsonPrimitive.int },
                    timeFrom = r.getValue("timeFrom").jsonPrimitive.contentOrNull,
                    timeUntil = r.getValue("timeUntil").jsonPrimitive.contentOrNull,
                ),
                Instant.parse(caso.getValue("instanteUtc").jsonPrimitive.content),
                VenueTimeZone.zoneIdFor(caso.getValue("zona").jsonPrimitive.content),
            )
            vigente != caso.getValue("vigente").jsonPrimitive.boolean
        }.map { it.getValue("caso").jsonPrimitive.content }

        assertEquals(emptyList<String>(), distintos)
    }

    @Test
    fun `la vigencia incluye sus dos extremos`() {
        fun vigente(validFrom: String? = null, validUntil: String? = null) =
            AutomaticosDeCaja.vigente(regla(validFrom = validFrom, validUntil = validUntil), ahora, zona)

        assertTrue(vigente())
        assertTrue(vigente(validFrom = "2026-10-02T23:00:00.000Z", validUntil = "2026-10-02T23:00:00.000Z"))
        assertEquals(false, vigente(validFrom = "2026-10-02T23:00:00.001Z"))
        assertEquals(false, vigente(validUntil = "2026-10-02T22:59:59.999Z"))
    }

    @Test
    fun `una fecha de vigencia ilegible deja precio completo`() {
        assertNull(elegida(regla(validFrom = "ayer")))
        assertNull(elegida(regla(validUntil = "31/12/2026")))
        assertNull(elegida(regla(validUntil = "")))
    }

    @Test
    fun `por producto cubre los de su lista, y vacia cubre todos`() {
        assertEquals("r1", elegida(regla(productIds = listOf("p1"))))
        assertNull(elegida(regla(productIds = listOf("p2"))))
        assertEquals("r1", elegida(regla(), categoria = null))
    }

    @Test
    fun `por categoria cubre las de su lista, y un producto sin categoria solo entra con lista vacia`() {
        val deC1 = regla(scope = "CATEGORY", categoryIds = listOf("c1"))
        assertEquals("r1", elegida(deC1))
        assertNull(elegida(deC1, categoria = "c2"))
        assertNull(elegida(deC1, categoria = null))
        assertEquals("r1", elegida(regla(scope = "CATEGORY"), categoria = null))
    }

    @Test
    fun `un alcance que la caja no conoce no se pone solo`() {
        assertNull(elegida(regla(scope = "ORDER")))
    }

    @Test
    fun `gana la prioridad mayor aunque descuente menos`() {
        val menor = regla(id = "a", value = 50.0, priority = 1)
        val mayor = regla(id = "b", value = 5.0, priority = 2)
        assertEquals("b", elegida(menor, mayor))
        assertEquals("b", elegida(mayor, menor))
    }

    @Test
    fun `a igual prioridad gana el porcentaje mayor`() {
        val diez = regla(id = "a", value = 10.0)
        val veinte = regla(id = "b", value = 20.0)
        assertEquals("b", elegida(diez, veinte))
        assertEquals("b", elegida(veinte, diez))
    }

    @Test
    fun `a igual prioridad y porcentaje gana el id menor`() {
        val a = regla(id = "a")
        val b = regla(id = "b")
        assertEquals("a", elegida(a, b))
        assertEquals("a", elegida(b, a))
    }

    @Test
    fun `la que no toca ahora o no cubre el producto no le gana a la que si`() {
        val si = regla(id = "si", value = 5.0)
        val fueraDeHora = regla(id = "hora", value = 90.0, priority = 9, timeFrom = "09:00", timeUntil = "10:00")
        val deOtroProducto = regla(id = "otro", value = 90.0, priority = 9, productIds = listOf("p2"))
        assertEquals("si", elegida(fueraDeHora, si, deOtroProducto))
        assertNull(elegida(fueraDeHora, deOtroProducto))
        assertNull(elegida())
    }
}
