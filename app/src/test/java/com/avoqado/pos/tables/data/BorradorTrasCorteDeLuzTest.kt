package com.avoqado.pos.tables.data

import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:f04f51bf:D3 (auditoría r1): la cola queda firme en el disco al instante. Lo que el borrador guarda ANTES de escribir en ella también
 * tiene que quedar firme: si tras un corte de luz regresa el archivo anterior, la ronda ya mandada vuelve a «Sin mandar» y sale doble.
 */
class BorradorTrasCorteDeLuzTest {
    private val root = Files.createTempDirectory("corte").toFile()
    private val carpeta = File(root, "carpeta").apply { mkdirs() }
    /** Lo que de verdad llegó al disco: la carpeta como estaba la última vez que se mandó. */
    private val disco = File(root, "disco").apply { mkdirs() }
    private var veces = 0
    private val borradores = TableRoundDraftStore(carpeta) { veces++; llegaAlDisco() }

    @After fun limpiar() { root.deleteRecursively() }

    private fun linea(id: String) = PendingLine(CartItem(id = id, type = CartItemType.ProductItem("p-$id"), name = "Café", unitPrice = 3000), null)
    private fun llegaAlDisco() { disco.deleteRecursively(); carpeta.copyRecursively(disco) }
    private fun trasElCorte() = TableRoundDraftStore(disco)

    @Test fun `la ronda mandada sigue mandada`() {
        borradores.save("v", "o", listOf(linea("a")), emptyMap()); llegaAlDisco()
        borradores.save("v", "o", listOf(linea("a")), mapOf("ronda" to listOf(linea("a"))), tomadaAqui = true)
        val frio = trasElCorte().load("v", "o")
        assertEquals(setOf("ronda"), frio.rounds.keys)
        assertTrue("vuelve a «Sin mandar»: ${frio.pending}", frio.pending.isEmpty())
    }

    /** El SERVIDOR la rechazó y sus productos volvieron a «Sin mandar»: si eso no queda firme, al reabrir la mesa se reenvía sola. */
    @Test fun `la ronda que se deshizo sigue por enviar`() {
        borradores.save("v", "o", emptyList(), mapOf("ronda" to listOf(linea("a"))))
        borradores.save("v", "o", listOf(linea("a")), emptyMap())
        val frio = trasElCorte().load("v", "o")
        assertTrue(frio.rounds.isEmpty())
        assertEquals(listOf("a"), frio.pending.map { it.item.id })
    }

    @Test fun `la mesa abierta sin internet sigue ligada a su cuenta del servidor`() {
        borradores.save("v", "local", emptyList(), mapOf("ronda" to listOf(linea("a")))); llegaAlDisco()
        borradores.promote("v", "local", "real")
        assertEquals("real", trasElCorte().loadResolved("v", "local").first)
        assertEquals(setOf("ronda"), trasElCorte().load("v", "local").rounds.keys)
    }

    @Test fun `la ronda que el gerente descarto no revive`() {
        borradores.save("v", "o", emptyList(), mapOf("ronda" to listOf(linea("a")))); llegaAlDisco()
        borradores.descartarRonda("v", "o", "ronda")
        assertTrue(trasElCorte().load("v", "o").rounds.isEmpty())
    }

    @Test fun `la cuenta separada sigue separada en las dos`() {
        borradores.save("v", "nueva", emptyList(), emptyMap(), separadaDe = "o")
        assertEquals("o", trasElCorte().load("v", "nueva").separadaDe)
        borradores.cambiarSeparados("v", "o") { it + ("nueva" to setOf("renglon")) }
        assertEquals(mapOf("nueva" to setOf("renglon")), trasElCorte().load("v", "o").separados)
    }

    @Test fun `agregar un producto no paga esa espera`() {
        borradores.save("v", "o", emptyList(), mapOf("ronda" to listOf(linea("a"))))
        veces = 0
        borradores.save("v", "o", listOf(linea("b")), mapOf("ronda" to listOf(linea("a"))))
        assertEquals(0, veces)
    }

    @Test fun `en este sistema la carpeta de verdad se manda sin tronar`() {
        TableRoundDraftStore(carpeta).save("v", "o", emptyList(), mapOf("ronda" to listOf(linea("a"))))
        assertEquals(setOf("ronda"), TableRoundDraftStore(carpeta).load("v", "o").rounds.keys)
    }
}
