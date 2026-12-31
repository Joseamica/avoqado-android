package com.avoqado.pos.core.data.sync

import android.content.Context
import com.avoqado.pos.core.data.local.database.CAMBIOS_DE_TIPO_SQL
import com.avoqado.pos.core.data.local.database.FilaConSecuencia
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.tables.data.TableRoundDraftStore
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.nio.file.Files
import java.sql.DriverManager
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** hz:0dc01bdd:D1: «el último que se eligió aquí y que la última lectura todavía no trae; si no hay, el de la lectura». */
class TipoDelPedidoTest {
    private fun porSubir(seq: Long, tipo: String) = TipoElegido(seq, tipo, confirmado = false)
    private fun confirmado(seq: Long, tipo: String) = TipoElegido(seq, tipo, confirmado = true)

    @Test fun `el tipo de una cuenta, caso por caso`() {
        fun caso(que: String, espera: String?, leidaHasta: Long, leido: String?, vararg elegidos: TipoElegido) =
            assertEquals(que, espera, tipoDelPedido(elegidos.toList(), leidaHasta, leido))
        caso("nada elegido aquí: lo leído", "PICKUP", 9, "PICKUP")
        caso("nunca leída y nada elegido: no se sabe", null, 0, null)
        caso("por subir gana a lo leído", "TAKEOUT", 9, "DINE_IN", porSubir(5, "TAKEOUT"))
        caso("de dos por subir, el último", "DELIVERY", 9, "DINE_IN", porSubir(5, "PICKUP"), porSubir(6, "DELIVERY"))
        caso("confirmado después de la lectura", "PICKUP", 4, "DINE_IN", confirmado(5, "PICKUP"))
        caso("confirmado y ya leído: otra caja pudo cambiarlo", "DINE_IN", 5, "DINE_IN", confirmado(5, "PICKUP"))
        caso("el primero ya se leyó y el segundo sigue por subir", "DELIVERY", 5, "PICKUP", confirmado(5, "PICKUP"), porSubir(6, "DELIVERY"))
        caso("el último se rechazó (ya no está): vale el que sí entró", "PICKUP", 4, "DINE_IN", confirmado(5, "PICKUP"))
        caso("regresarla a En el local también es elegir", "DINE_IN", 4, "TAKEOUT", porSubir(5, "DINE_IN"))
        caso("nunca leída, confirmado aquí", "DELIVERY", 0, null, confirmado(5, "DELIVERY"))
        caso("guardada por la versión anterior: lo ya confirmado no revive", "DINE_IN", Long.MAX_VALUE, "DINE_IN", confirmado(5, "PICKUP"))
        caso("guardada por la versión anterior: lo que sigue por subir sí vale", "PICKUP", Long.MAX_VALUE, "DINE_IN", porSubir(5, "PICKUP"))
    }

    @Test fun `una lectura trae lo confirmado al pedirla, no lo que seguia por subir`() {
        assertEquals("nada por subir", 9, AlPedirLaCuenta(9, emptySet()).leidaHasta(listOf(confirmado(5, "PICKUP"))))
        assertEquals("confirmado con la lectura en camino", 6, AlPedirLaCuenta(9, setOf(7)).leidaHasta(listOf(confirmado(5, "PICKUP"), confirmado(7, "DELIVERY"))))
        assertEquals("el primero de los que faltaban", 4, AlPedirLaCuenta(9, setOf(5, 7)).leidaHasta(listOf(porSubir(5, "PICKUP"), porSubir(7, "DELIVERY"))))
        assertEquals("lo de otra cuenta no cuenta", 9, AlPedirLaCuenta(9, setOf(8)).leidaHasta(listOf(confirmado(5, "PICKUP"))))
        assertEquals("el rechazado mientras llegaba no estorba", 5, AlPedirLaCuenta(9, setOf(5, 6)).leidaHasta(listOf(confirmado(6, "DELIVERY"))))
    }

    // MARK: - La cola

    private val dao = mockk<SyncIntentDao>(relaxed = true)
    private val carpeta = Files.createTempDirectory("tipo").toFile().also { it.deleteOnExit() }
    private val context = mockk<Context>(relaxed = true).also { every { it.filesDir } returns carpeta }
    private fun outbox() = SyncOutbox(dao, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), context, mockk(relaxed = true))
    private fun fila(seq: Long, payload: String, estado: String = "PENDING") = FilaConSecuencia("i$seq", "UPDATE_DETAILS", estado, seq, payload)

    @Test fun `lo elegido para la cuenta, en orden y con su estado`() = runTest {
        coEvery { dao.cambiosDeTipo("v1") } returns listOf(
            fila(1, """{"orderId":"o1","orderType":"TAKEOUT"}""", "ACKED"), fila(2, """{"orderId":"o2","orderType":"DINE_IN"}"""),
            fila(3, """{"orderId":"o1","orderType":"PICKUP"}""", "HELD"), fila(4, "{roto"))
        assertEquals(listOf(TipoElegido(1, "TAKEOUT", true), TipoElegido(3, "PICKUP", false)), outbox().tiposElegidos("v1", setOf("o1")))
        assertEquals(emptyList<TipoElegido>(), outbox().tiposElegidos("v1", setOf("o-otra")))
    }

    @Test fun `hz15ec4b14 D25 las notas y los tipos se leen de las mismas filas sin mezclarse, y la nota borrada tambien cuenta`() = runTest {
        coEvery { dao.cambiosDeTipo("v1") } returns listOf(
            fila(1, """{"orderId":"o1","notes":"sin nuez"}""", "ACKED"), fila(2, """{"orderId":"o1","orderType":"PICKUP"}"""),
            fila(3, """{"orderId":"o1","name":"Ana","notes":""}"""), fila(4, """{"orderId":"o2","notes":"otra"}"""))
        assertEquals(listOf(TipoElegido(1, "sin nuez", true), TipoElegido(3, "", false)), outbox().notasEscritas("v1", setOf("o1")))
        assertEquals(listOf(TipoElegido(2, "PICKUP", false)), outbox().tiposElegidos("v1", setOf("o1")))
    }

    /** hz:2eb4740a:D14 · «» = se quitó al cliente, o el suyo no tiene grupo: también cuenta. */
    @Test fun `los grupos de los clientes elegidos salen de las mismas filas`() = runTest {
        coEvery { dao.cambiosDeTipo("v1") } returns listOf(
            fila(1, """{"orderId":"o1","customerId":"c1","customerGroupId":"g1"}""", "ACKED"), fila(2, """{"orderId":"o1","orderType":"PICKUP"}"""),
            fila(3, """{"orderId":"o1","customerId":"","customerGroupId":""}"""), fila(4, """{"orderId":"o2","customerId":"c2","customerGroupId":"g2"}"""))
        assertEquals(listOf(TipoElegido(1, "g1", true), TipoElegido(3, "", false)), outbox().gruposElegidos("v1", setOf("o1")))
    }

    @Test fun `el de una mesa abierta sin internet se reconoce por su id local y, ya sincronizada, por el real`() = runTest {
        coEvery { dao.cambiosDeTipo("v1") } returns listOf(fila(1, """{"localOrderId":"L-1","orderType":"PICKUP"}"""))
        assertEquals(1, outbox().tiposElegidos("v1", setOf("L-1")).size)
        assertEquals(0, outbox().tiposElegidos("v1", setOf("o-real")).size)
        TableRoundDraftStore(context).promote("v1", "L-1", "o-real")
        assertEquals(1, outbox().tiposElegidos("v1", setOf("o-real")).size)
    }

    @Test fun `la consulta trae sólo los cambios de tipo de la sucursal que no se rechazaron, en orden`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { it.execute("CREATE TABLE pos_sync_intents (id TEXT, venue_id TEXT, type TEXT, status TEXT, seq INTEGER, payload_json TEXT)") }
            fun mete(id: String, seq: Int, estado: String = "ACKED", tipo: String = "UPDATE_DETAILS", payload: String = """{"orderId":"o1","orderType":"PICKUP"}""", venue: String = "v1") =
                db.prepareStatement("INSERT INTO pos_sync_intents VALUES (?,?,?,?,?,?)").use { p ->
                    listOf(id, venue, tipo, estado, seq, payload).forEachIndexed { i, v -> p.setObject(i + 1, v) }; p.execute() }
            mete("c", 3, "HELD"); mete("a", 1); mete("b", 2, "PENDING"); mete("rechazado", 4, "REJECTED"); mete("otra sucursal", 5, venue = "v2")
            mete("nombre", 6, payload = """{"orderId":"o1","name":"Ana"}"""); mete("ronda", 7, tipo = "ADD_ITEMS")
            mete("nota", 8, payload = """{"orderId":"o1","notes":"sin nuez"}""") // hz:15ec4b14:D25
            mete("cliente", 9, payload = """{"orderId":"o1","customerId":"","customerGroupId":""}""") // hz:2eb4740a:D14
            val ids = db.prepareStatement(CAMBIOS_DE_TIPO_SQL.replace(":venueId", "?")).use { p ->
                p.setString(1, "v1"); p.executeQuery().use { r -> generateSequence { if (r.next()) r.getString("id") else null }.toList() } }
            assertEquals(listOf("a", "b", "c", "nota", "cliente"), ids)
        }
    }

    @Test fun `sólo lo que nada más cambia el tipo deja de pesar en el saldo`() {
        fun solo(payload: String, tipo: String = "UPDATE_DETAILS") = SyncOutbox.soloCambiaElTipo(tipo, payload)
        assertTrue(solo("""{"orderId":"o1","orderType":"PICKUP"}""")); assertTrue(solo("""{"localOrderId":"L-1","orderType":"DINE_IN"}"""))
        assertTrue("los null son «sin cambio»", solo("""{"name":null,"covers":null,"orderType":"PICKUP"}"""))
        assertFalse(solo("""{"orderId":"o1","orderType":"PICKUP","covers":8}""")); assertFalse(solo("""{"orderId":"o1","orderType":"PICKUP","customerId":"c1"}"""))
        assertFalse(solo("""{"orderId":"o1","name":"Ana"}""")); assertFalse(solo("{roto")); assertFalse(solo("""{"orderId":"o1","orderType":"PICKUP"}""", "ADD_ITEMS"))
    }
}
