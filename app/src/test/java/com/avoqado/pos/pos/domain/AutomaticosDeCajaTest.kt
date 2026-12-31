package com.avoqado.pos.pos.domain

import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.pos.data.model.ReglaAutomatica
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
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
        value: Double? = 10.0,
        montoCents: Int? = null,
        priority: Int = 0,
        scope: String = "ITEM",
        productIds: List<String> = emptyList(),
        categoryIds: List<String> = emptyList(),
        validFrom: String? = null,
        validUntil: String? = null,
        daysOfWeek: List<Int> = emptyList(),
        timeFrom: String? = null,
        timeUntil: String? = null,
        grupo: String? = null,
    ) = ReglaAutomatica(
        id = id, name = "Regla $id", value = value.takeIf { grupo == null }, porcentaje = value.takeIf { grupo != null }, customerGroupId = grupo,
        requiere = listOfNotNull("GRUPO".takeIf { grupo != null }), montoCents = montoCents, priority = priority, scope = scope,
        productIds = productIds, categoryIds = categoryIds, validFrom = validFrom, validUntil = validUntil,
        daysOfWeek = daysOfWeek, timeFrom = timeFrom, timeUntil = timeUntil, firma = "firma-$id",
    )

    private fun elegida(vararg reglas: ReglaAutomatica, producto: String = "p1", categoria: String? = "c1", precioCents: Int = 5_000, grupo: String? = null) =
        AutomaticosDeCaja.elegir(reglas.toList(), producto, categoria, precioCents.toLong(), ahora, zona, grupo)?.id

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

    /** La misma tabla que corren el SERVIDOR y la terminal (hz:2eb4740a:D14). */
    @Test
    fun `entre un porcentaje y un monto gana lo mismo que en el SERVIDOR`() {
        val casos = Json.parseToJsonElement(File("src/test/resources/rebajaDelAutomatico.json").readText()).jsonObject.getValue("gana").jsonArray
        assertTrue("La tabla llegó con ${casos.size} casos", casos.size >= 8)

        val loDemas = mapOf("name" to "Regla", "scope" to "ITEM", "firma" to "firma").mapValues { JsonPrimitive(it.value) }
        casos.forEach { caso ->
            val (precio, enLaTabla, gana) = caso.jsonArray
            val reglas = enLaTabla.jsonArray.map { Json.decodeFromJsonElement<ReglaAutomatica>(JsonObject(it.jsonObject + loDemas)) }
            listOf(reglas, reglas.reversed()).forEach { orden ->
                assertEquals("$caso", gana.jsonPrimitive.content, elegida(*orden.toTypedArray(), precioCents = precio.jsonPrimitive.int))
            }
        }
    }

    @Test
    fun `en un producto caro la comparacion no se desborda`() {
        val tresMil = regla(id = "monto", value = null, montoCents = 300_000)
        assertEquals("monto", elegida(tresMil, regla(id = "veinte", value = 20.0), precioCents = 800_000))
        assertEquals("mitad", elegida(tresMil, regla(id = "mitad", value = 50.0), precioCents = 800_000))
    }

    /** Se firman con dos decimales: 10.001 y 10.004 rebajan lo mismo. */
    @Test
    fun `dos porcentajes que se firman igual empatan y gana el id menor`() {
        assertEquals("a", elegida(regla(id = "b", value = 10.004), regla(id = "a", value = 10.001)))
        assertEquals("b", elegida(regla(id = "b", value = 10.01), regla(id = "a", value = 10.0)))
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

    /** hz:2eb4740a:D14 */
    @Test
    fun `la de un grupo solo entra con alguien de ese grupo, y compite como las demas`() {
        val general = regla(id = "general", value = 10.0)
        val delGrupo = regla(id = "grupo", value = 30.0, grupo = "a")
        assertEquals("sin cliente", "general", elegida(general, delGrupo))
        assertEquals("de otro grupo", "general", elegida(general, delGrupo, grupo = "b"))
        assertEquals("de ese grupo", "grupo", elegida(general, delGrupo, grupo = "a"))
        assertNull("sola y sin cliente", elegida(delGrupo))

        val menor = regla(id = "grupo", value = 5.0, grupo = "a")
        assertEquals("gana la que más rebaja", "general", elegida(general, menor, grupo = "a"))
        assertEquals("salvo que tenga prioridad", "grupo", elegida(general, menor.copy(priority = 1), grupo = "a"))
        assertEquals("un monto del grupo", "grupo", elegida(general, regla(id = "grupo", value = null, montoCents = 600, grupo = "a"), grupo = "a"))
    }
}
