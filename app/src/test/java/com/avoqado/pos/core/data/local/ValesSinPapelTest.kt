package com.avoqado.pos.core.data.local

import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** hz:fb957f68:D2: los vales que no salieron en papel, por sucursal, sobre el [SecureStorage] de verdad. */
class ValesSinPapelTest {
    private val disco = DiscoDePrueba()
    private val almacen = disco.almacen()

    @Test
    fun `P1 apartar con la X guarda el vale en su sucursal y suelta el que se estaba imprimiendo`() {
        ponerPendiente("A", "v1")

        almacen.apartarValeSinPapel()

        assertEquals(listOf("A"), almacen.valesSinPapel("v1"))
        assertNull(almacen.pendingAreaTicketPrintCode)
        assertNull(almacen.pendingAreaTicketPrintVenueId)
        assertEquals("El de otra sucursal no se ve", emptyList<String>(), almacen.valesSinPapel("v2"))
    }

    @Test
    fun `P1 emitir en otra sucursal no pisa el vale sin papel de la anterior`() {
        ponerPendiente("A", "v1")

        almacen.apartarValeSinPapel() // lo que hace la emisión antes de escribir el suyo
        ponerPendiente("B", "v2")
        almacen.apartarValeSinPapel()

        assertEquals(listOf("A"), almacen.valesSinPapel("v1"))
        assertEquals(listOf("B"), almacen.valesSinPapel("v2"))
    }

    @Test
    fun `P1 abrir uno de la lista lo pone por imprimir y no pierde el que estaba`() {
        ponerPendiente("A", "v1")
        almacen.apartarValeSinPapel()
        ponerPendiente("B", "v1")

        almacen.abrirValeSinPapel("v1", "A")

        assertEquals("A", almacen.pendingAreaTicketPrintCode)
        assertEquals("v1", almacen.pendingAreaTicketPrintVenueId)
        assertEquals(listOf("B"), almacen.valesSinPapel("v1"))
    }

    @Test
    fun `P2 si el disco no guarda, el que se estaba imprimiendo sigue pendiente`() {
        ponerPendiente("A", "v1")
        disco.acepta = false

        assertFalse(almacen.apartarValeSinPapel())

        assertEquals("A", almacen.pendingAreaTicketPrintCode)
    }

    @Test
    fun `P2 olvidar quita solo ese`() {
        listOf("A", "B").forEach { ponerPendiente(it, "v1"); almacen.apartarValeSinPapel() }

        almacen.olvidarValeSinPapel("v1", "A")

        assertEquals(listOf("B"), almacen.valesSinPapel("v1"))
    }

    @Test
    fun `P1 un papel pendiente no frena la salida y un cobro de vales abierto si`() {
        ponerPendiente("A", "v1")
        assertEquals(0, almacen.areaTicketRecoveryCount())
        assertEquals(0, almacen.areaTicketRecoveryCount("v1"))

        almacen.areaTicketCheckoutId = "cobro-1"
        almacen.areaTicketCheckoutVenueId = "v1"
        assertEquals(1, almacen.areaTicketRecoveryCount())
        assertEquals(1, almacen.areaTicketRecoveryCount("v1"))
        assertEquals(0, almacen.areaTicketRecoveryCount("v2"))
    }

    private fun ponerPendiente(codigo: String, venueId: String) {
        almacen.pendingAreaTicketPrintCode = codigo
        almacen.pendingAreaTicketPrintVenueId = venueId
    }
}

/** El [SecureStorage] de verdad sobre unas preferencias en memoria. Un disco que no [acepta] deja todo como estaba (WINDOWS). */
internal class DiscoDePrueba(val valores: MutableMap<String, Any?> = mutableMapOf()) {
    var acepta = true

    /** La app se cerró y se volvió a abrir: otro [SecureStorage] sobre el mismo disco. */
    fun almacen(): SecureStorage {
        val prefs = mockk<SharedPreferences>()
        every { prefs.getString(any(), any()) } answers { valores[firstArg()] as String? ?: secondArg() }
        every { prefs.getBoolean(any(), any()) } answers { valores[firstArg()] as Boolean? ?: secondArg() }
        every { prefs.edit() } answers {
            val cambios = mutableMapOf<String, Any?>()
            val editor = mockk<SharedPreferences.Editor>(relaxed = true)
            every { editor.putString(any(), any()) } answers { cambios[firstArg()] = secondArg<String?>(); editor }
            every { editor.putBoolean(any(), any()) } answers { cambios[firstArg()] = secondArg<Boolean>(); editor }
            every { editor.remove(any()) } answers { cambios[firstArg()] = null; editor }
            every { editor.commit() } answers { if (acepta) valores.putAll(cambios); acepta }
            every { editor.apply() } answers { valores.putAll(cambios) }
            editor
        }
        val clase = Class.forName("sun.misc.Unsafe")
        val unsafe = clase.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val s = clase.getMethod("allocateInstance", Class::class.java).invoke(unsafe, SecureStorage::class.java) as SecureStorage
        SecureStorage::class.java.getDeclaredField("prefs").apply { isAccessible = true }.set(s, prefs)
        return s
    }
}
