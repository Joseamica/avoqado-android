package com.avoqado.pos.core.data.local

import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** hz:fb957f68:D2: los vales por imprimir, por sucursal, sobre el [SecureStorage] de verdad. */
class ValesSinPapelTest {
    private val disco = DiscoDePrueba()
    private val almacen = disco.almacen()

    @Test
    fun `P1 emitir deja el papel pendiente y suelta la llave juntos`() {
        almacen.guardarLlaveDeEmisionDeVales("v1", "k1")

        assertTrue(almacen.valeEmitido("v1", "k1", "A"))

        assertEquals(listOf("A"), almacen.valesSinPapel("v1"))
        assertNull(almacen.llaveDeEmisionDeVales("v1"))
        assertEquals("El de otra sucursal no se ve", emptyList<String>(), almacen.valesSinPapel("v2"))
    }

    @Test
    fun `P1 si el disco no lo guarda la llave sigue y el reintento trae el mismo vale`() {
        for (android in listOf(false, true)) {
            almacen.guardarLlaveDeEmisionDeVales("v1", "k1")
            disco.comoAndroid = android
            disco.acepta = false

            assertFalse("android=$android", almacen.valeEmitido("v1", "k1", "A"))

            assertEquals("android=$android", "k1", almacen.llaveDeEmisionDeVales("v1"))
            assertEquals("android=$android", emptyList<String>(), almacen.valesSinPapel("v1"))
            disco.acepta = true
        }
    }

    @Test
    fun `P1 una confirmacion tardia no suelta la llave de otra emision`() {
        almacen.guardarLlaveDeEmisionDeVales("v1", "k2")

        assertTrue(almacen.valeEmitido("v1", "k1", "A"))

        assertEquals("k2", almacen.llaveDeEmisionDeVales("v1"))
        assertEquals(listOf("A"), almacen.valesSinPapel("v1"))
    }

    @Test
    fun `P1 el pendiente de la version anterior entra a la lista de su sucursal y no vuelve`() {
        disco.valores["pendingAreaTicketPrintCode"] = "VIEJO"
        disco.valores["pendingAreaTicketPrintVenueId"] = "v1"
        assertEquals(listOf("VIEJO"), almacen.valesSinPapel("v1"))
        assertEquals(emptyList<String>(), almacen.valesSinPapel("v2"))

        almacen.valeEmitido("v2", "k", "B")
        assertEquals("Emitir en otra sucursal no lo pisa", listOf("VIEJO"), almacen.valesSinPapel("v1"))

        almacen.valeEmitido("v1", "k", "A")
        assertEquals(listOf("VIEJO", "A"), almacen.valesSinPapel("v1"))
        almacen.olvidarValeSinPapel("v1", "VIEJO")
        assertEquals(listOf("A"), almacen.valesSinPapel("v1"))
        assertNull(disco.valores["pendingAreaTicketPrintCode"])
    }

    @Test
    fun `P1 el papel que salio quita solo ese vale, junto con su registro`() {
        listOf("A", "B").forEach { almacen.valeEmitido("v1", "k", it) }

        assertTrue(almacen.commitAreaTicketPrintRecords("[1]", "v1", "A"))

        assertEquals(listOf("B"), almacen.valesSinPapel("v1"))
        assertEquals("[1]", almacen.pendingAreaTicketPrintRecords)
        almacen.commitAreaTicketPrintRecords(null)
        assertEquals("Mandar un registro no toca los que esperan papel", listOf("B"), almacen.valesSinPapel("v1"))
    }

    @Test
    fun `P2 dejar al final no revive uno que ya salio de la lista`() {
        listOf("A", "B").forEach { almacen.valeEmitido("v1", "k", it) }

        almacen.dejarAlFinalValeSinPapel("v1", "A")
        assertEquals(listOf("B", "A"), almacen.valesSinPapel("v1"))

        almacen.olvidarValeSinPapel("v1", "A")
        almacen.dejarAlFinalValeSinPapel("v1", "A")
        assertEquals(listOf("B"), almacen.valesSinPapel("v1"))
    }

    @Test
    fun `P1 un papel pendiente no frena la salida y un cobro de vales abierto si`() {
        almacen.valeEmitido("v1", "k", "A")
        assertEquals(0, almacen.areaTicketRecoveryCount())
        assertEquals(0, almacen.areaTicketRecoveryCount("v1"))

        almacen.areaTicketCheckoutId = "cobro-1"
        almacen.areaTicketCheckoutVenueId = "v1"
        assertEquals(1, almacen.areaTicketRecoveryCount())
        assertEquals(1, almacen.areaTicketRecoveryCount("v1"))
        assertEquals(0, almacen.areaTicketRecoveryCount("v2"))
    }
}

/** El [SecureStorage] de verdad sobre unas preferencias en memoria. Un disco que no [acepta] deja todo como estaba
 * (WINDOWS) o, [comoAndroid], cambia la memoria aunque conteste que no. */
internal class DiscoDePrueba(val valores: MutableMap<String, Any?> = mutableMapOf()) {
    var acepta = true
    var comoAndroid = false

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
            every { editor.commit() } answers { if (acepta || comoAndroid) valores.putAll(cambios); acepta }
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
