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
        assertEquals(listOf("A", "VIEJO"), almacen.valesSinPapel("v1").sorted())
        almacen.olvidarValeSinPapel("v1", "VIEJO")
        assertEquals(listOf("A"), almacen.valesSinPapel("v1"))
        assertNull(disco.valores["pendingAreaTicketPrintCode"])
    }

    @Test
    fun `P1 r2-4 el pendiente viejo sin sucursal no se queda en la equivocada`() {
        disco.valores["pendingAreaTicketPrintCode"] = "VIEJO" // en WINDOWS pudo fallar sólo el guardado de su sucursal
        almacen.valeEmitido("v2", "k", "B")
        almacen.dejarAlFinalValeSinPapel("v2", "VIEJO")

        assertEquals("Se ofrece en su sucursal", listOf("VIEJO"), almacen.valesSinPapel("v1"))
        assertEquals("Y no tapa al de la otra", listOf("B", "VIEJO"), almacen.valesSinPapel("v2"))

        almacen.commitAreaTicketPrintRecords("[1]", "v1", "VIEJO")
        assertEquals(emptyList<String>(), almacen.valesSinPapel("v1"))
        assertEquals("Al salir se va de todas", listOf("B"), almacen.valesSinPapel("v2"))
    }

    @Test
    fun `P1 r2-1 si al reabrir falla la primera escritura no se pierden la llave y lo pedido`() {
        val intento = com.avoqado.pos.areatickets.data.IntentoDeVale(
            lineas = listOf(com.avoqado.pos.areatickets.data.IssueAreaTicketLineRequest("l1", "helado", "1")),
        )
        almacen.guardarIntentoDeVale("v1", "k1", intento)
        disco.fallanLosProximos = 1

        almacen.revisarValeAMedias("v1")

        assertEquals("Con la llave o sin confirmar, pero no se pierde", "k1", almacen.llaveDeEmisionDeVales("v1") ?: almacen.valeSinConfirmar("v1")?.llave)
        almacen.revisarValeAMedias("v1") // la siguiente vez que abre
        assertEquals("k1", almacen.valeSinConfirmar("v1")?.llave)
        assertNull("Nunca en los dos lados", almacen.llaveDeEmisionDeVales("v1"))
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
    /** Los próximos N `commit()` contestan que no; después vuelve a aceptar. */
    var fallanLosProximos = 0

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
            every { editor.commit() } answers {
                val ok = acepta && fallanLosProximos == 0
                if (fallanLosProximos > 0) fallanLosProximos--
                if (ok || comoAndroid) valores.putAll(cambios)
                ok
            }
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
