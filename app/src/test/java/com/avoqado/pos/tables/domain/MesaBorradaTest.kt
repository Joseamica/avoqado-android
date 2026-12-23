package com.avoqado.pos.tables.domain

import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.OpenCheckSummary
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** D26 (hz:0c7658c1:D26): la mesa que el GERENTE borró en el panel mientras tenía una cuenta viva. */
class MesaBorradaTest {

    private fun mesa(id: String, archived: Boolean = false, conCuenta: Boolean = false) = DiningTable(
        id = id, number = id, archived = archived,
        openOrders = if (conCuenta) listOf(OpenCheckSummary(id = "o-$id", total = 25.0)) else emptyList(),
    )

    @Test
    fun `lee archived de tables y sin el campo cuenta como no archivada`() {
        val json = Json { ignoreUnknownKeys = true }
        assertTrue(json.decodeFromString<DiningTable>("""{"id":"t1","number":"D26QA","archived":true}""").archived)
        assertFalse(json.decodeFromString<DiningTable>("""{"id":"t1","number":"D26QA"}""").archived)
    }

    /** Lo que hace el plano: marca las nuevas y arma el texto con «Sin acomodar» de ahora. */
    private fun avisoTrasLaFoto(sinAcomodar: List<DiningTable>, avisadas: MutableSet<String>, venueId: String = "v1"): String? =
        MesaBorrada.aviso(MesaBorrada.nuevas(venueId, sinAcomodar, avisadas), sinAcomodar)

    @Test
    fun `al pasar a archivada con cuenta sale el aviso una sola vez`() {
        val avisadas = mutableSetOf<String>()
        // Antes de borrarla: en el plano, sin aviso.
        assertNull(avisoTrasLaFoto(listOf(mesa("D26QA", conCuenta = true)), avisadas))
        val borrada = listOf(mesa("D26QA", archived = true, conCuenta = true))
        assertEquals("La mesa «D26QA» se borró del plano. Su cuenta sigue en «Sin acomodar».", avisoTrasLaFoto(borrada, avisadas))
        // La siguiente foto del plano (cada 10 s) ya no lo repite.
        assertNull(avisoTrasLaFoto(borrada, avisadas))
    }

    @Test
    fun `sin cuenta no sale, y si despues le cae una sale entonces`() {
        val avisadas = mutableSetOf<String>()
        assertNull(avisoTrasLaFoto(listOf(mesa("M5", archived = true)), avisadas))
        assertTrue(avisadas.isEmpty())
        assertEquals(
            "La mesa «M5» se borró del plano. Su cuenta sigue en «Sin acomodar».",
            avisoTrasLaFoto(listOf(mesa("M5", archived = true, conCuenta = true)), avisadas),
        )
    }

    @Test
    fun `una mesa sin acomodar que no esta borrada no avisa`() {
        assertNull(avisoTrasLaFoto(listOf(mesa("M9", conCuenta = true)), mutableSetOf()))
    }

    @Test
    fun `dos borradas a la vez van en un solo aviso`() {
        val aviso = avisoTrasLaFoto(listOf(mesa("M5", archived = true, conCuenta = true), mesa("M6", archived = true, conCuenta = true)), mutableSetOf())
        assertEquals("Las mesas «M5», «M6» se borraron del plano. Sus cuentas siguen en «Sin acomodar».", aviso)
    }

    @Test
    fun `una que llega con el aviso abierto se suma y la que ya se cobro sale del aviso`() {
        val m7 = mesa("M7", archived = true, conCuenta = true)
        val m8 = mesa("M8", archived = true, conCuenta = true)
        // Codex r1 #3: la M8 llega con el aviso de la M7 abierto: el aviso nombra a las dos.
        assertEquals("Las mesas «M7», «M8» se borraron del plano. Sus cuentas siguen en «Sin acomodar».", MesaBorrada.aviso(setOf("M7", "M8"), listOf(m7, m8)))
        // Codex r1 #2: otra caja cobró la M7 (ya no está en «Sin acomodar»): el aviso sólo nombra a la M8; sin ninguna, no hay aviso.
        assertEquals("La mesa «M8» se borró del plano. Su cuenta sigue en «Sin acomodar».", MesaBorrada.aviso(setOf("M7", "M8"), listOf(m8)))
        assertNull(MesaBorrada.aviso(setOf("M7"), emptyList()))
    }

    @Test
    fun `la misma mesa en otra sucursal se avisa aparte`() {
        val avisadas = mutableSetOf<String>()
        val borrada = listOf(mesa("M5", archived = true, conCuenta = true))
        avisoTrasLaFoto(borrada, avisadas, "v1")
        assertTrue(avisoTrasLaFoto(borrada, avisadas, "v2") != null)
    }

    @Test
    fun `el texto de arriba de la hoja solo sale con mesas sin acomodar que no estan borradas`() {
        assertNull(MesaBorrada.textoDeLaHoja(listOf(mesa("D26QA", archived = true, conCuenta = true))))
        assertEquals(
            MesaBorrada.TEXTO_DE_LA_HOJA,
            MesaBorrada.textoDeLaHoja(listOf(mesa("D26QA", archived = true, conCuenta = true), mesa("M9"))),
        )
        assertEquals(MesaBorrada.TEXTO_DE_LA_HOJA, MesaBorrada.textoDeLaHoja(listOf(mesa("M9"))))
    }

    @Test
    fun `la linea gris solo va en las borradas`() {
        assertEquals("Se borró del plano: cobra la cuenta o muévela a otra mesa", MesaBorrada.linea(mesa("D26QA", archived = true)))
        assertNull(MesaBorrada.linea(mesa("M9")))
    }

    @Test
    fun `una borrada con cuenta cae en sin acomodar del plano`() {
        val enPlano = DiningTable(id = "m1", number = "M1", positionX = 0.5f, positionY = 0.5f, areaId = "a1")
        val borrada = mesa("D26QA", archived = true, conCuenta = true).copy(areaId = "a1")
        val layout = FloorLayoutBuilder.build(listOf(enPlano, borrada), null)
        assertEquals(listOf("D26QA"), layout.unplaced.map { it.id })
    }
}
