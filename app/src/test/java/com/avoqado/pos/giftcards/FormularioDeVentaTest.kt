package com.avoqado.pos.giftcards

import com.avoqado.pos.core.util.telefonoMx
import com.avoqado.pos.giftcards.data.*
import com.avoqado.pos.giftcards.domain.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class FormularioDeVentaTest {
    private val ajustes = AjustesDeTarjetas(true, listOf(500.0), 100.0, 10000.0, sale = VentaPermitida(true), topePorOperacion = 15000.0)
    private val sobre = SobreEnFormulario(50000, "PRINTED", "", "", "", "")
    @Test fun `Q25 no convierte una lada extranjera elegida en numero mexicano`() {
        val f = FormularioDeVenta(listOf(sobre.copy(canal = "WHATSAPP", telefonoDigitos = "5512345678", lada = "1")), "Ana")
        assertTrue(f.invalidos(ajustes).contains("telefono0"))
        assertFalse(f.copy(sobres = f.sobres.map { it.copy(lada = "52") }).invalidos(ajustes).contains("telefono0"))
    }
    @Test fun `P1 valida todos los limites y entrega`() {
        fun invalidos(s: SobreEnFormulario = sobre, de: String = "") = FormularioDeVenta(listOf(s), de).invalidos(ajustes)
        assertTrue(invalidos(sobre.copy(montoCents = 9900)).contains("monto0"))
        assertTrue(invalidos(sobre.copy(montoCents = 1000001)).contains("monto0"))
        assertTrue(invalidos(sobre.copy(canal = "WHATSAPP", telefonoDigitos = "551234567")).contains("telefono0"))
        assertTrue(invalidos(sobre.copy(canal = "EMAIL", correo = "sin-arroba")).contains("correo0"))
        assertTrue(invalidos(sobre.copy(canal = "EMAIL", correo = "a@" + "b".repeat(118) + ".c")).contains("correo0"))
        assertTrue(invalidos(sobre.copy(mensaje = "x".repeat(201))).contains("mensaje0"))
        assertTrue(invalidos(sobre.copy(nombre = "x".repeat(81))).contains("nombre0"))
        assertTrue(invalidos(sobre.copy(canal = "WHATSAPP", telefonoDigitos = "5512345678")).contains("deParteDe"))
        assertTrue(invalidos().isEmpty())
        assertTrue(FormularioDeVenta(List(21) { sobre }, "").invalidos(ajustes).contains("sobres"))
        assertTrue(FormularioDeVenta(List(3) { sobre.copy(montoCents = 500000) }, "").invalidos(ajustes).contains("total"))
    }
    @Test fun `P1 cuerpo conserva dinero y autor y solo manda destino de su canal`() {
        val f = FormularioDeVenta(listOf(sobre.copy(canal = "WHATSAPP", telefonoDigitos = "5512345678"), sobre.copy(canal = "HANDED_TO_BUYER", telefonoDigitos = "5512345678")), " Ana López ")
        val cuerpo = f.cuerpo("k", "a", "Ana López")
        val obj = Json.parseToJsonElement(cuerpo).jsonObject
        assertTrue("El cuerpo debe llevar al autor original", obj.containsKey("iniciadoPor"))
        assertEquals("a", obj["iniciadoPor"]!!.jsonPrimitive.content)
        assertEquals("Ana López", obj["purchaserName"]!!.jsonPrimitive.content)
        val rows = obj["sobres"]!!.jsonArray
        assertEquals("+525512345678", rows[0].jsonObject["recipientPhone"]!!.jsonPrimitive.content)
        assertFalse(rows[1].jsonObject.containsKey("recipientPhone"))
        assertTrue(cuerpo.contains("500.00"))
        assertEquals("+525512345678", telefonoMx("5512345678"))
        assertEquals("+525512345678", telefonoMx("55-12345678"))
        assertEquals("+525512345678", telefonoMx("５512345678"))   // ancho completo: se convierte (Codex r3)
        for (bad in listOf("551234567", "55123456789", "1512345678")) assertNull(telefonoMx(bad))
    }
    @Test fun `P1 Flautas el celular con +52 pasa y viaja con 10 digitos`() {
        val f = FormularioDeVenta(listOf(sobre.copy(canal = "WHATSAPP", telefonoDigitos = "+52 5591873922")), "Eugenio")
        assertTrue(f.invalidos(ajustes).isEmpty())
        val row = Json.parseToJsonElement(f.cuerpo("k", "a", "Ana")).jsonObject["sobres"]!!.jsonArray[0].jsonObject
        assertEquals("+525591873922", row["recipientPhone"]!!.jsonPrimitive.content)
    }
    @Test fun `P2 el motivo de Cobrar gris dice que campo falta`() {
        assertNull(motivoDeCobrarApagado(emptySet(), 1))
        assertEquals("Revisa el celular", motivoDeCobrarApagado(setOf("telefono0"), 1))
        assertEquals("Revisa el celular y «De parte de»", motivoDeCobrarApagado(setOf("telefono0", "deParteDe"), 1))
        assertEquals("Revisa el monto (tarjeta 1), el correo (tarjeta 2) y «De parte de»",
            motivoDeCobrarApagado(setOf("monto0", "correo1", "deParteDe"), 2))
        val f = FormularioDeVenta(listOf(sobre.copy(canal = "WHATSAPP", telefonoDigitos = "5591873922")), "")
        assertEquals("Revisa «De parte de»", motivoDeCobrarApagado(f.invalidos(ajustes), 1))
    }
    // Permisos 4e-3 (hz:1c2e2347:D7): el token del gerente viaja dentro del cuerpo que se guarda y se reenvía.
    @Test fun `con autorizacion el cuerpo la lleva, sin ella es igual al de hoy`() {
        val f = FormularioDeVenta(listOf(sobre), "")
        val hoy = f.cuerpo("k", "a", "Ana")
        assertEquals(hoy, f.cuerpo("k", "a", "Ana", autorizacion = null))
        assertFalse(Json.parseToJsonElement(hoy).jsonObject.containsKey("autorizacion"))
        val con = Json.parseToJsonElement(f.cuerpo("k", "a", "Ana", autorizacion = "tok")).jsonObject
        assertEquals("tok", con["autorizacion"]!!.jsonPrimitive.content)
        assertEquals(Json.parseToJsonElement(hoy).jsonObject, JsonObject(con - "autorizacion"))
    }
    @Test fun `autorizacionDelCuerpo la lee y da null sin ella`() {
        val f = FormularioDeVenta(listOf(sobre), "")
        assertEquals("tok", autorizacionDelCuerpo(f.cuerpo("k", "a", "Ana", autorizacion = "tok")))
        assertNull(autorizacionDelCuerpo(f.cuerpo("k", "a", "Ana")))
        assertNull(autorizacionDelCuerpo("no es json"))
    }
}
