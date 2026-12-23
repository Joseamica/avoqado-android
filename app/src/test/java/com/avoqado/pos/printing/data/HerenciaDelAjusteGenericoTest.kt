package com.avoqado.pos.printing.data

import android.content.Context
import android.content.SharedPreferences
import com.avoqado.pos.printing.data.model.SavedPrinter
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:b0c28cec:D4/D5, Codex r3 y r4: la comanda de una estación del panel hereda «Impresora genérica: corregir acentos y QR»
 * sólo de la impresora guardada que es el MISMO aparato: mismo tipo, misma dirección (también si se movió) y mismo puerto.
 */
class HerenciaDelAjusteGenericoTest {

    private fun servicio(vararg guardadas: SavedPrinter): PrinterService {
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getString(any(), any()) } returns null
        val context = mockk<Context>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        return PrinterService(context, mockk(relaxed = true), mockk(relaxed = true)).also { s -> guardadas.forEach { s.savePrinter(it) } }
    }

    private fun red(id: String, ip: String, puerto: Int? = 9100, ajuste: Boolean = false, nombre: String = "Caja") =
        SavedPrinter(id = id, name = nombre, connectionType = "wifi", address = ip, port = puerto, corregirAcentosYQr = ajuste)

    @Test
    fun `P1 hereda de la guardada con la misma direccion y puerto, y de nadie con el ajuste apagado`() {
        val s = servicio(red("caja", "192.168.1.50", ajuste = true))
        assertTrue(s.heredaCorregirAcentosYQr(red("st", "192.168.1.50")))
        assertTrue("puerto vacío = 9100", s.heredaCorregirAcentosYQr(red("st", "192.168.1.50", puerto = null)))
        assertFalse("otro puerto, otra impresora", s.heredaCorregirAcentosYQr(red("st", "192.168.1.50", puerto = 9101)))
        assertFalse("otra IP", s.heredaCorregirAcentosYQr(red("st", "192.168.1.51")))
        assertFalse(servicio(red("caja", "192.168.1.50")).heredaCorregirAcentosYQr(red("st", "192.168.1.50")))
    }

    @Test
    fun `P1 hereda aunque la estacion siga con la IP vieja y la impresora ya se haya movido`() {
        val s = servicio(red("caja", "192.168.1.67", ajuste = true))
        @Suppress("UNCHECKED_CAST")
        val mudanzas = PrinterService::class.java.getDeclaredField("mudanzas").apply { isAccessible = true }.get(s) as RegistroEnPrefs<Mudanza>
        mudanzas.poner("st", Mudanza(original = "192.168.1.64", nueva = "192.168.1.67"))
        assertTrue(s.heredaCorregirAcentosYQr(red("st", "192.168.1.64")))
    }

    @Test
    fun `P1 la IP vieja de una impresora movida no presta el ajuste de otra que hoy la tiene - Codex r5`() {
        // Cocina se movió de .64 a .67 y el módem le dio .64 a Caja, que tiene el ajuste: la comanda va a .67, no hereda.
        val s = servicio(red("caja", "192.168.1.64", ajuste = true))
        @Suppress("UNCHECKED_CAST")
        val mudanzas = PrinterService::class.java.getDeclaredField("mudanzas").apply { isAccessible = true }.get(s) as RegistroEnPrefs<Mudanza>
        mudanzas.poner("st", Mudanza(original = "192.168.1.64", nueva = "192.168.1.67"))
        assertFalse(s.heredaCorregirAcentosYQr(red("st", "192.168.1.64")))
    }

    @Test
    fun `P1 la integrada guardada por Bluetooth no presta su ajuste aunque lo traiga guardado`() {
        val inner = SavedPrinter(id = "inner", name = "InnerPrinter", connectionType = "bluetooth", address = "00:11:22:33:44:55", corregirAcentosYQr = true)
        val s = servicio(inner)
        assertFalse(s.heredaCorregirAcentosYQr(inner.copy(id = "st", name = "Cocina", corregirAcentosYQr = false)))
    }
}
