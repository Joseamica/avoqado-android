package com.avoqado.pos.payment.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/** Paridad con el SERVIDOR (`redondeoDeEfectivo.ts`): el archivo de vectores es el MISMO en los dos repos. */
class RedondeoDeEfectivoTest {

    @Test
    fun `los vectores compartidos dan lo mismo que el servidor`() {
        val casos = Json.parseToJsonElement(File("src/test/resources/redondeo-de-efectivo-casos.json").readText()).jsonArray
        assert(casos.size >= 16) { "Se esperaban los vectores compartidos, llegaron ${casos.size}" }
        casos.forEach { c ->
            val (due, modo, r) = c.jsonArray
            assertEquals("$c", r.jsonPrimitive.int, redondearEfectivo(due.jsonPrimitive.int, ModoDeRedondeo.valueOf(modo.jsonPrimitive.content)))
        }
    }

    @Test
    fun `el texto gris dice el ajuste y el modo`() {
        assertEquals("Redondeo +\$0.08 · al \$0.50 más cercano", textoDeRedondeo(8, ModoDeRedondeo.NEAREST))
        assertEquals("Redondeo −\$0.42 · hacia abajo", textoDeRedondeo(-42, ModoDeRedondeo.DOWN))
        assertEquals("Redondeo +\$0.08 · hacia arriba", textoDeRedondeo(8, ModoDeRedondeo.UP))
    }

    @Test
    fun `el modo del servidor se lee y uno desconocido o ausente no redondea`() {
        assertEquals(ModoDeRedondeo.UP, modoDeRedondeoDe("UP"))
        assertNull(modoDeRedondeoDe(null))
        assertNull(modoDeRedondeoDe("HALF_EVEN"))
    }
}

class DecidirTrasCorreccionTest {

    private fun c(e: Int, t: Int, recibido: Int, modo: ModoDeRedondeo?) = decidirTrasCorreccion(e, t, recibido, modo)

    @Test
    fun `mismo escalon se manda el precio nuevo con su redondeo y la cajera no nota nada`() {
        assertEquals(Correccion(3982, -32, 1050, 0, 0), c(3992, 3982, 5000, ModoDeRedondeo.DOWN))
        assertEquals(Correccion(3982, -32, 0, 0, 0), c(3992, 3982, 3950, ModoDeRedondeo.DOWN))
    }

    @Test
    fun `si cambia el escalon y alcanza se cobra exacto y el aviso va en los dos sentidos`() {
        assertEquals(Correccion(3999, 0, 1001, 1, 0), c(4001, 3999, 5000, ModoDeRedondeo.DOWN))
        assertEquals(Correccion(4001, 0, 999, -51, 0), c(3999, 4001, 5000, ModoDeRedondeo.DOWN))
    }

    @Test
    fun `no se pide dinero que el siguiente intento aceptaria`() {
        assertEquals(Correccion(4001, -1, 0, -50, 0), c(3999, 4001, 4000, ModoDeRedondeo.DOWN))
    }

    @Test
    fun `si no alcanza ni redondeado se cobra lo que vio la cajera y dice cuanto falta`() {
        assertEquals(Correccion(9898, -48, 0, 0, 50), c(9898, 9900, 9850, ModoDeRedondeo.DOWN))
        assertEquals(100, c(3999, 4001, 3900, ModoDeRedondeo.DOWN).faltanCents)
    }

    @Test
    fun `con hacia arriba la regla 2 alcanza aunque el precio nuevo redondeado pase de lo recibido y no pide nada`() {
        assertEquals(Correccion(4001, 0, 9, -1, 0), c(3999, 4001, 4010, ModoDeRedondeo.UP))
    }

    @Test
    fun `sin modo es el comportamiento de hoy`() {
        assertEquals(Correccion(3982, 0, 1018, 10, 0), c(3992, 3982, 5000, null))
        assertEquals(Correccion(3992, 0, 0, 0, 8), c(3992, 4000, 3992, null))
        assertEquals(Correccion(3992, 0, 8, 0, 0), c(3992, 3992, 4000, null))
    }
}

class AjusteDeRedondeoDecodeTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `el ajuste viaja como hermano del PIN de gerente y uno viejo sin el campo no redondea`() {
        val nuevo = json.decodeFromString<com.avoqado.pos.tpvsettings.data.VenueSettingsData>("""{"managerPinOverrideEnabled":true,"cashRoundingMode":"UP"}""")
        assertEquals(ModoDeRedondeo.UP, modoDeRedondeoDe(nuevo.cashRoundingMode))
        val viejo = json.decodeFromString<com.avoqado.pos.tpvsettings.data.VenueSettingsData>("""{"managerPinOverrideEnabled":true}""")
        assertNull(modoDeRedondeoDe(viejo.cashRoundingMode))
    }
}
