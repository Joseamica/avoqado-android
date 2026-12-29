package com.avoqado.pos.pos.domain

import com.avoqado.pos.cashdrawer.data.InstanteMonotonico
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.AutomaticosGuardados
import com.avoqado.pos.pos.data.model.Discount
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** hz:2eb4740a:D2: cuándo se ofrece en la caja un descuento con fechas, días u horas, y qué dice cuando no toca. */
class VigenciaDelDescuentoTest {

    private val zona = "America/Mexico_City"

    /** Lunes 28 de diciembre de 2026, a esa hora del negocio. */
    private fun lunes(hora: String): ZonedDateTime = ZonedDateTime.parse("2026-12-28T$hora:00-06:00[$zona]")

    private val casa = Discount(id = "casa", name = "Empleados", value = 10.0)
    private val feliz = Discount(id = "feliz", name = "Hora feliz", value = 20.0, daysOfWeek = listOf(1, 2, 3, 4, 5), timeFrom = "17:00", timeUntil = "19:00")

    /** «se da», «terminado» o lo que lee la cajera. */
    private fun Discount.dice(ahora: ZonedDateTime): String = when (val v = vigencia(ahora)) {
        VigenciaDelDescuento.Disponible -> "se da"
        VigenciaDelDescuento.Terminado -> "terminado"
        else -> v.razon!!
    }

    @Test
    fun `la tabla que comparte con el SERVIDOR contesta igual en un descuento puesto a mano`() {
        val casos = Json.parseToJsonElement(File("src/test/resources/ventanaDeDescuento.json").readText()).jsonArray.map { it.jsonObject }
        assertTrue("La tabla llegó con ${casos.size} casos", casos.size >= 32)

        val distintos = casos.filter { caso ->
            val r = caso.getValue("regla").jsonObject
            val descuento = casa.copy(
                daysOfWeek = r.getValue("daysOfWeek").jsonArray.map { it.jsonPrimitive.int },
                timeFrom = r.getValue("timeFrom").jsonPrimitive.contentOrNull,
                timeUntil = r.getValue("timeUntil").jsonPrimitive.contentOrNull,
            )
            val ahora = Instant.parse(caso.getValue("instanteUtc").jsonPrimitive.content)
                .atZone(VenueTimeZone.zoneIdFor(caso.getValue("zona").jsonPrimitive.content))
            (descuento.vigencia(ahora) == VigenciaDelDescuento.Disponible) != caso.getValue("vigente").jsonPrimitive.boolean
        }.map { it.getValue("caso").jsonPrimitive.content }

        assertEquals(emptyList<String>(), distintos)
    }

    @Test
    fun `dice cuando se da, con la hora como la escribe la caja`() {
        fun fuera(dias: List<Int>? = null, desde: String? = null, hasta: String? = null) =
            casa.copy(daysOfWeek = dias, timeFrom = desde, timeUntil = hasta).dice(lunes("20:00"))

        assertEquals("Fuera de horario · lun a vie, de 5:00 pm a 7:00 pm", feliz.dice(lunes("20:00")))
        assertEquals("Fuera de horario · de 5:00 pm a 7:00 pm", fuera(desde = "17:00", hasta = "19:00"))
        assertEquals("todos los días es lo mismo que ninguno marcado", "Fuera de horario · de 9:30 am a 12:00 pm", fuera((0..6).toList(), "09:30", "12:00"))
        assertEquals("Fuera de horario · mar", fuera(listOf(2)))
        assertEquals("Fuera de horario · sáb y dom", fuera(listOf(0, 6)))
        assertEquals("Fuera de horario · mar, jue y vie", fuera(listOf(5, 2, 4)))
        assertEquals("Fuera de horario · mar a dom", fuera(listOf(0, 2, 3, 4, 5, 6)))
        assertEquals("Fuera de horario · mar y jue a dom", fuera(listOf(0, 2, 4, 5, 6)))
        assertEquals("Fuera de horario · vie y sáb, de 10:00 pm a 2:00 am", fuera(listOf(5, 6), "22:00", "02:00"))
        assertEquals("con una sola hora manda el día", "Fuera de horario · mié", fuera(listOf(3), desde = "17:00"))
    }

    @Test
    fun `antes de su fecha dice cuando empieza, y al pasar la ultima ya termino`() {
        // Como los guarda el DASHBOARD: el primer día desde las 0:00 y el último hasta las 23:59:59.999 del negocio.
        val promo = casa.copy(validFrom = "2026-12-29T06:00:00.000Z", validUntil = "2027-01-03T05:59:59.999Z")
        assertEquals("Empieza el mar 29 de diciembre", promo.dice(lunes("23:59")))
        assertEquals("se da", promo.dice(lunes("00:00").plusDays(1)))
        assertEquals("se da", promo.dice(ZonedDateTime.parse("2027-01-02T23:59:59.999-06:00[$zona]")))
        assertEquals("terminado", promo.dice(ZonedDateTime.parse("2027-01-03T00:00:00-06:00[$zona]")))
        assertEquals("Ya terminó", VigenciaDelDescuento.Terminado.razon)
        assertEquals("Empieza el sáb 2 de enero", casa.copy(validFrom = "2027-01-02T06:00:00.000Z").dice(lunes("12:00")))
    }

    @Test
    fun `la fecha manda sobre el horario`() {
        assertEquals("Empieza el mar 29 de diciembre", feliz.copy(validFrom = "2026-12-29T06:00:00.000Z").dice(lunes("20:00")))
        assertEquals("terminado", feliz.copy(validUntil = "2026-12-28T05:59:59.999Z").dice(lunes("18:00")))
    }

    /** En la frontera hay horario de verano: la fecha se lee con el horario de ese día, no con el de hoy. */
    @Test
    fun `el dia en que empieza se lee en la zona del negocio`() {
        val tijuana = ZonedDateTime.parse("2027-01-10T12:00:00-08:00[America/Tijuana]")
        assertEquals("Empieza el jue 1 de julio", casa.copy(validFrom = "2027-07-01T07:00:00.000Z").dice(tijuana))
    }

    @Test
    fun `un dato que falta o no se entiende nunca estorba`() {
        listOf(
            casa,
            casa.copy(daysOfWeek = emptyList(), timeFrom = "", timeUntil = ""),
            casa.copy(validFrom = "mañana", validUntil = "??"),
            casa.copy(timeFrom = "25:99", timeUntil = "26:00"),
            casa.copy(timeFrom = "9:5", timeUntil = "10:0"),
            casa.copy(timeFrom = "09:00"),
            casa.copy(daysOfWeek = listOf(7, -1)),
        ).forEach { assertEquals("$it", "se da", it.dice(lunes("20:00"))) }
        assertEquals("con la hora ilegible, el día sí cuenta", "Fuera de horario · mar", casa.copy(daysOfWeek = listOf(2, 9), timeFrom = "x", timeUntil = "19:00").dice(lunes("20:00")))
    }

    // MARK: - La lista

    private fun List<Discount>.ids() = map { it.id }

    @Test
    fun `sin fechas ni horario la lista es exactamente la de hoy`() {
        val hoy = listOf(casa, casa.copy(id = "minimo", minPurchaseAmount = 500.0), casa.copy(id = "gerente", requiresApproval = true), casa.copy(id = "a"))
        assertEquals(hoy, hoy.paraOfrecer(lunes("20:00")))
        assertEquals(hoy, hoy.paraOfrecer(lunes("20:00"), setOf("minimo")))
    }

    @Test
    fun `lo que no toca va al final en su mismo orden, y lo terminado no sale`() {
        val lista = listOf(
            feliz, casa, casa.copy(id = "viejo", validUntil = "2026-12-01T05:59:59.999Z"),
            casa.copy(id = "enero", validFrom = "2027-01-01T06:00:00.000Z"), casa.copy(id = "a"),
        )
        assertEquals(listOf("casa", "a", "feliz", "enero"), lista.paraOfrecer(lunes("20:00")).ids())
        assertEquals("en su hora, en su lugar", listOf("feliz", "casa", "a", "enero"), lista.paraOfrecer(lunes("18:00")).ids())
    }

    @Test
    fun `el que ya esta puesto se queda en su lugar aunque su hora o su fecha haya pasado`() {
        val viejo = casa.copy(id = "viejo", validUntil = "2026-12-01T05:59:59.999Z")
        assertEquals(listOf("feliz", "viejo", "casa"), listOf(feliz, viejo, casa).paraOfrecer(lunes("20:00"), setOf("feliz", "viejo")).ids())
    }

    // MARK: - Lo que baja del SERVIDOR y lo guardado

    /** La copia la guardó una versión que no leía estos campos: es el cuerpo del SERVIDOR tal cual, así que ya los trae. */
    @Test
    fun `la lista guardada por una version anterior trae el horario, y una sin esos campos se ofrece siempre`() = runBlocking {
        val cuerpo = """{"success":true,"data":[
            {"id":"feliz","name":"Hora feliz","value":20,"type":"PERCENTAGE","scope":"ORDER","active":true,"validFrom":"2026-01-01T06:00:00.000Z",
             "validUntil":null,"daysOfWeek":[1,2,3,4,5],"timeFrom":"17:00","timeUntil":"19:00","maxTotalUses":null},
            {"id":"nulos","name":"Empleados","value":10,"active":true,"validFrom":null,"validUntil":null,"daysOfWeek":[],"timeFrom":null,"timeUntil":null},
            {"id":"sin","name":"De antes","value":5,"active":true}]}"""
        val dao = mockk<CachedPayloadDao>(relaxed = true)
        coEvery { dao.get("discounts:v1") } returns CachedPayloadEntity(cacheKey = "discounts:v1", venueId = "v1", json = cuerpo, updatedAt = 0)
        val memoria = mockk<SecureStorage>(relaxed = true) { every { venueId } returns "v1"; every { accessToken } returns "t" }
        val sinRed = OkHttpClient.Builder().addInterceptor { throw IOException("sin red") }.build()
        val repo = DiscountsRepository(memoria, sinRed, PayloadCache(dao))

        repo.fetchDiscounts()

        assertEquals(
            listOf("feliz: Fuera de horario · lun a vie, de 5:00 pm a 7:00 pm", "nulos: se da", "sin: se da"),
            repo.discounts.value.map { "${it.id}: ${it.dice(lunes("20:00"))}" },
        )
    }

    // MARK: - Con qué hora

    private val automaticos = MutableStateFlow<AutomaticosGuardados?>(null)
    private var transcurrido = 0L
    private val pon = PonAutomaticos(
        mockk<ProductsRepository>(relaxed = true) { every { automaticos } returns this@VigenciaDelDescuentoTest.automaticos },
        mockk<SecureStorage>(relaxed = true) { every { venueId } returns "v1"; every { venueTimezone } returns "America/Tijuana" },
        mockk(relaxed = true), mockk(relaxed = true),
    ).apply {
        instante = { InstanteMonotonico("arranque-a", transcurrido) }
        reloj = { Instant.parse("2020-01-01T00:00:00Z").toEpochMilli() } // el del aparato está mal
    }

    @Test
    fun `la hora es la del SERVIDOR en la zona del negocio, aunque no tenga ningun descuento automatico`() {
        automaticos.value = AutomaticosGuardados("v1", emptyList(), "2026-12-29T00:30:00Z", "arranque-a", 0, 0)
        transcurrido = Duration.ofMinutes(10).toMillis()
        assertEquals("2026-12-28T16:40-08:00[America/Tijuana]", pon.ahora().toString())
    }

    @Test
    fun `sin la referencia de esta sucursal es la del aparato`() {
        val delAparato = "2019-12-31T16:00-08:00[America/Tijuana]"
        assertEquals(delAparato, pon.ahora().toString())
        automaticos.value = AutomaticosGuardados("otra", emptyList(), "2026-12-29T00:30:00Z", "arranque-a", 0, 0)
        assertEquals(delAparato, pon.ahora().toString())
    }
}
