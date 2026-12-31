package com.avoqado.pos.tables.presentation

import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.tables.data.AppliedOrderDiscount
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:39c8d06e:D2: en Mesas › «Descuentos», lo que ya está en la cuenta no se vuelve a ofrecer en «Disponibles». La regla es la del
 * SERVIDOR («Ese descuento ya está aplicado a la cuenta»): una fila con ese `discountId`; la rebaja fija de vales no cuenta.
 */
class DescuentoYaAplicadoTest {

    private val mitad = Discount(id = "d-mitad", name = "50 % de la cuenta", value = 50.0)
    private val diez = Discount(id = "d-diez", name = "10 %", value = 10.0)
    private val catalogo = listOf(mitad, diez)

    private fun ids(vararg aplicados: AppliedOrderDiscount) = descuentosSinAplicar(catalogo, aplicados.toList()).map { it.id }

    @Test
    fun `lo ya aplicado sale de Disponibles, tambien en cero`() {
        assertEquals(listOf("d-diez"), ids(AppliedOrderDiscount("od1", mitad.name, 33.9, discountId = "d-mitad")))
        assertEquals(listOf("d-diez"), ids(AppliedOrderDiscount("od1", mitad.name, 0.0, discountId = "d-mitad")))
    }

    @Test
    fun `la rebaja fija de vales no lo esconde porque el SERVIDOR acepta otro`() {
        assertEquals(
            listOf("d-mitad", "d-diez"),
            ids(AppliedOrderDiscount("od1", mitad.name, 33.9, congeladoPorVales = true, discountId = "d-mitad")),
        )
    }

    @Test
    fun `lo ya quitado vuelve aunque la relectura haya fallado y la fila vieja siga en pantalla`() {
        val filaVieja = AppliedOrderDiscount("od1", mitad.name, 33.9, discountId = "d-mitad")
        assertEquals(listOf("d-mitad", "d-diez"), descuentosSinAplicar(catalogo, listOf(filaVieja), setOf("od1")).map { it.id })
    }

    @Test
    fun `un manual o un SERVIDOR viejo no esconden nada, aunque el nombre sea igual`() {
        assertEquals(listOf("d-mitad", "d-diez"), ids(AppliedOrderDiscount("od1", mitad.name, 33.9)))
    }

    @Test
    fun `el id del catalogo llega del SERVIDOR y uno viejo sin el lo deja nulo`() {
        val json = Json { ignoreUnknownKeys = true }
        assertEquals("d-mitad", json.decodeFromString<AppliedOrderDiscount>("""{"id":"od1","discountId":"d-mitad"}""").discountId)
        assertNull(json.decodeFromString<AppliedOrderDiscount>("""{"id":"od1","discountId":null}""").discountId)
        assertNull(json.decodeFromString<AppliedOrderDiscount>("""{"id":"od1"}""").discountId)
    }

    @Test
    fun `el dialogo usa la regla, dice cuando ya estan todos y ensena Aplicando`() {
        val pantalla = java.io.File("src/main/java/com/avoqado/pos/tables/presentation/TableOrderScreen.kt").readText()
        val desde = pantalla.indexOf("internal fun OrderDiscountsDialog(")
        val dialogo = pantalla.substring(desde, pantalla.indexOf("// MARK: - Fusionar cuentas", desde))
        assertTrue(dialogo.contains("descuentosSinAplicar(available, applied, quitados)"))
        assertTrue(dialogo.contains("Todos los descuentos ya están en la cuenta."))
        assertTrue(dialogo.contains("botonDelDescuento(d.id, enLaCola, enCurso, aplicandoCupon)"))
        assertEquals("Aplicando…", com.avoqado.pos.tables.domain.botonDelDescuento("d-diez", emptySet(), enCurso = "d-diez", aplicandoCupon = false).first)
    }
}
