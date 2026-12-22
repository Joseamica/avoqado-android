package com.avoqado.pos.customers.presentation

import com.avoqado.pos.articles.data.model.CreditPack
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * D15 (hz:433063d4:D15): un paquete que el panel apagó no se ofrece en la cuadrícula ni en «Vender paquete» de la ficha. Antes
 * se cobraba y el SERVIDOR respondía 400 «El paquete no está activo»: dinero cobrado sin entregar.
 */
class PaquetesVendiblesTest {
    @Test
    fun `el apagado no se ofrece, el activo y el sin dato (servidor viejo) si`() {
        val activo = CreditPack(id = "a", active = true)
        val apagado = CreditPack(id = "b", active = false)
        val sinDato = CreditPack(id = "c", active = null)

        assertEquals(listOf("a", "c"), paquetesVendibles(listOf(activo, apagado, sinDato)).map { it.id })
    }

    /** hz:3a184f5b:D5: con una clase que no acepta paquetes, el SERVIDOR no lo vende; la caja no lo ofrece. */
    @Test
    fun `con una clase que no acepta paquetes no se ofrece, sin el dato o con la lista vacia si`() {
        val bloqueado = CreditPack(id = "a", active = true, clasesSinPaquetes = listOf("Yoga"))
        val vacio = CreditPack(id = "b", active = true, clasesSinPaquetes = emptyList())
        val servidorViejo = CreditPack(id = "c", active = true)

        assertEquals(listOf("b", "c"), paquetesVendibles(listOf(bloqueado, vacio, servidorViejo)).map { it.id })
    }

    @Test
    fun `el campo se lee del JSON del servidor`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val pack = json.decodeFromString(CreditPack.serializer(), """{"id":"p","active":true,"clasesSinPaquetes":["Yoga"]}""")
        assertEquals(listOf("Yoga"), pack.clasesSinPaquetes)
    }
}
