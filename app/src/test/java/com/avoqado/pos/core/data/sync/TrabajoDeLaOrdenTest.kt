package com.avoqado.pos.core.data.sync

import android.content.Context
import com.avoqado.pos.core.data.local.database.INTENTS_SIN_RESOLVER_SQL
import com.avoqado.pos.core.data.local.database.FilaSinResolver
import com.avoqado.pos.core.data.local.database.IntentSinResolver
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.sql.DriverManager

class TrabajoDeLaOrdenTest {
    private val ids = setOf("o1", "L-1")
    private fun fila(tipo: String, estado: String, payload: String) = IntentSinResolver(tipo, estado, payload)

    // D75: «Liberar mesa» nombra su cuenta para el SERVIDOR, pero sigue sin ser trabajo de la cuenta (como cuando sólo llevaba la mesa).
    @Test fun `D75 liberar la mesa con su cuenta no es trabajo de la cuenta`() {
        val t = SyncOutbox.resumirTrabajo(listOf(
            fila("CLEAR_TABLE", "PENDING", """{"tableId":"t1","localOrderId":"L-1"}"""),
            fila("CLEAR_TABLE", "REJECTED", """{"tableId":"t1","orderId":"o1"}"""),
        ), ids)
        assertEquals(0, t.intents); assertEquals(0, t.rechazados); assertEquals(emptySet<String>(), t.tipos)
    }

    // hz:fa553db3:D1: «Liberar» un tiempo no cambia lo que se debe. Contaba como «cambios sin sincronizar» y dejaba la mesa sin poder cobrarse.
    @Test fun `hz fa553db3 D1 liberar un tiempo por subir o rechazado no es trabajo de la cuenta`() = runTest {
        val liberar = """{"orderId":"o1","action":"RELEASE","items":[{"id":"k1","expectedRevision":0,"quantity":1}]}"""
        val t = SyncOutbox.resumirTrabajo(listOf(
            fila("KDS_ITEM_PROGRESS", "PENDING", liberar), fila("KDS_ITEM_PROGRESS", "REJECTED", liberar),
            fila("KDS_TICKET_MARK", "HELD", """{"orderId":"o1"}"""), fila("PAY_CASH", "PENDING", """{"orderId":"o1","amountCents":5000}"""),
        ), ids)
        assertEquals(1, t.intents); assertEquals(0, t.rechazados); assertEquals(setOf("PAY_CASH"), t.tipos); assertEquals(5000, t.cobradoEnColaCents)

        // El saldo de una mesa sin internet (borrador ↔ cola) tampoco las ve.
        val dao = mockk<SyncIntentDao>(relaxed = true)
        coEvery { dao.filasSinResolver("v1") } returns listOf(
            FilaSinResolver("k", "KDS_ITEM_PROGRESS", "REJECTED", liberar), FilaSinResolver("a", "ADD_ITEMS", "PENDING", """{"orderId":"o1"}"""))
        assertEquals(listOf("a"), outbox(dao).filasSinResolverDeLaOrden("v1", ids).map { it.id })
        // Anular y Unir sí siguen saliendo detrás de lo que cocina tiene por subir, como hoy.
        coEvery { dao.sinResolver("v1") } returns listOf(fila("KDS_ITEM_PROGRESS", "PENDING", liberar))
        assertTrue(outbox(dao).trabajoEnCamino("v1", ids))
    }

    // hz:0dc01bdd:D1: elegir «Recoger» es un cambio de la cuenta como los demás (lo que cobra, separa o imprime la precuenta lo espera; rechazado,
    // hace dudar de ella: puede ser que otra caja ya la cobró). Sólo no aparece entre lo que cambia lo que se debe, para poder cobrarla sin internet.
    @Test fun `hz 0dc01bdd D1 cambiar el tipo cuenta como trabajo pero no como cambio de lo que se debe`() = runTest {
        val recoger = """{"orderId":"o1","orderType":"PICKUP"}"""
        fun trabajo(estado: String, payload: String = recoger) = SyncOutbox.resumirTrabajo(listOf(
            IntentSinResolver("UPDATE_DETAILS", estado, payload, 1_000L), IntentSinResolver("PAY_CASH", "PENDING", """{"orderId":"o1","amountCents":5000}""", 2_000L)), ids)
        for (estado in listOf("PENDING", "HELD")) trabajo(estado).let {
            assertEquals(2, it.intents); assertEquals(setOf("PAY_CASH"), it.tipos); assertEquals(2, it.enCamino); assertEquals(1_000L, it.primeroEnCamino)
        }
        trabajo("REJECTED").let { assertEquals(2, it.intents); assertEquals(1, it.rechazados); assertEquals(1, it.enCamino); assertEquals(2_000L, it.primeroEnCamino) }
        assertEquals("los comensales sí pueden cambiar lo que se debe", setOf("UPDATE_DETAILS", "PAY_CASH"),
            trabajo("PENDING", """{"orderId":"o1","orderType":"PICKUP","covers":8}""").tipos)
        // Con internet, ningún cobro se le adelanta (Codex r4 #2: «Monto personalizado» sí podía).
        val soloElTipo = SyncOutbox.resumirTrabajo(listOf(IntentSinResolver("UPDATE_DETAILS", "PENDING", recoger)), ids)
        assertEquals(com.avoqado.pos.tables.presentation.CAMBIOS_SIN_SINCRONIZAR, com.avoqado.pos.tables.presentation.motivoParaNoCobrarLaMesa(
            false, com.avoqado.pos.tables.data.OrderDetail("o1"), "o1", chequeAlDia = true, enVuelo = false, vioCambios = false, trabajo = soloElTipo))

        val dao = mockk<SyncIntentDao>(relaxed = true)
        coEvery { dao.filasSinResolver("v1") } returns listOf(FilaSinResolver("t", "UPDATE_DETAILS", "REJECTED", recoger), FilaSinResolver("a", "ADD_ITEMS", "PENDING", """{"orderId":"o1"}"""))
        assertEquals(listOf("t" to true, "a" to false), outbox(dao).filasSinResolverDeLaOrden("v1", ids).map { it.id to it.soloTipo })
        // Cancelar, juntar y separar salen detrás de él.
        coEvery { dao.sinResolver("v1") } returns listOf(IntentSinResolver("UPDATE_DETAILS", "PENDING", recoger))
        assertTrue(outbox(dao).trabajoEnCamino("v1", ids))
        assertTrue(outbox(dao.also { coEvery { it.sinResolver("v1") } returns
            listOf(IntentSinResolver("UPDATE_DETAILS", "REJECTED", recoger)) }).hayCambiosDeCuentaRechazados("v1"))
    }

    @Test fun `incluye retenidos y rechazados por el id real y local`() {
        val t = SyncOutbox.resumirTrabajo(listOf(
            fila("ADD_ITEMS", "PENDING", """{"orderId":"o1"}"""),
            fila("ADD_ITEMS", "HELD", """{"orderId":"o1"}"""),
            fila("APPLY_SERVICE_CHARGE", "REJECTED", """{"orderId":"o1"}"""),
            fila("ADD_ITEMS", "PENDING", """{"localOrderId":"L-1"}"""),
            fila("ADD_ITEMS", "PENDING", """{"orderId":"otra"}"""),
        ), ids)
        assertEquals(4, t.intents); assertEquals(1, t.rechazados); assertEquals(3, t.enCamino)
        assertEquals(setOf("ADD_ITEMS", "APPLY_SERVICE_CHARGE"), t.tipos)
    }

    @Test fun `merge y split buscan valores anidados completos y no nombres de campos`() {
        assertTrue(SyncOutbox.tocaLaOrden("""{"sourceOrderIds":["o1"]}""", ids))
        assertTrue(SyncOutbox.tocaLaOrden("""{"split":{"groups":[{"localOrderId":"L-1"}]}}""", ids))
        assertFalse(SyncOutbox.tocaLaOrden("""{"o1":"otra","orderId":"prefix-o1"}""", ids))
        assertFalse(SyncOutbox.tocaLaOrden("""{"orderId":1}""", setOf("1")))
    }

    @Test fun `payload ilegible bloquea porque no sabemos a que orden pertenece`() {
        assertTrue(SyncOutbox.tocaLaOrden("{roto", ids))
        assertEquals(1, SyncOutbox.resumirTrabajo(listOf(fila("ADD_ITEMS", "HELD", "{roto")), ids).enCamino)
    }

    @Test fun `suma el efectivo capturado incluso rechazado sin sumar propinas ni otra orden`() {
        val t = SyncOutbox.resumirTrabajo(listOf(
            fila("PAY_CASH", "PENDING", """{"localOrderId":"L-1","amountCents":5000,"tipCents":500}"""),
            fila("PAY_CASH", "REJECTED", """{"orderId":"o1","amountCents":1250.0}"""),
            fila("PAY_CASH", "PENDING", """{"orderId":"otra","amountCents":9900}"""),
        ), ids)
        assertEquals(6250, t.cobradoEnColaCents); assertEquals(1, t.rechazados)
    }

    @Test fun `importe corrupto no se convierte en cero ni en dinero inventado`() {
        for (importe in listOf("-1", "1.5", "true", "\"5000\"", "null")) {
            assertThrows(Exception::class.java) {
                SyncOutbox.resumirTrabajo(listOf(fila("PAY_CASH", "PENDING", """{"orderId":"o1","amountCents":$importe}""")), ids)
            }
        }
        assertThrows(Exception::class.java) { SyncOutbox.resumirTrabajo(listOf(fila("PAY_CASH", "PENDING", "{roto")), ids) }
    }

    @Test fun `suma fuera del rango de centavos falla en vez de envolver el saldo`() {
        assertThrows(Exception::class.java) {
            SyncOutbox.resumirTrabajo(listOf(
                fila("PAY_CASH", "PENDING", """{"orderId":"o1","amountCents":2147483647}"""),
                fila("PAY_CASH", "PENDING", """{"orderId":"o1","amountCents":1}"""),
            ), ids)
        }
    }

    /** Ola 8 (Codex r12 #2): la fusión encolada con su origen en `sourceLocalOrderId` es trabajo de esa cuenta también por su id real. */
    @Test fun `ola8 una fusion encolada con sourceLocalOrderId cuenta como trabajo de la cuenta elegida por su id real`() {
        val merge = """{"orderId":"o-m2","sourceLocalOrderId":"l-juan","porCuenta":true}"""
        val anidado = """{"split":{"groups":[{"localOrderId":"l-ana"}]}}"""
        val ligadas = mapOf("l-juan" to "o-juan", "l-ana" to "o-ana")
        val ids = SyncOutbox.expandirAlias(setOf("o-juan"), listOf(merge, anidado)) { ligadas[it] ?: it }
        assertEquals(setOf("o-juan", "l-juan"), ids)
        assertEquals(1, SyncOutbox.resumirTrabajo(listOf(fila("MERGE_ORDERS", "PENDING", merge)), ids).enCamino)
        // Sin la liga (antes): el id real no la reconocía.
        assertEquals(0, SyncOutbox.resumirTrabajo(listOf(fila("MERGE_ORDERS", "PENDING", merge)), setOf("o-juan")).enCamino)
        assertEquals(setOf("o-ana", "l-ana"), SyncOutbox.expandirAlias(setOf("o-ana"), listOf(anidado)) { ligadas[it] ?: it })
    }

    private fun outbox(dao: SyncIntentDao) = SyncOutbox(
        dao, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        mockk(relaxed = true), mockk<Context>(relaxed = true), mockk(relaxed = true),
    )

    @Test fun `lee la cola persistida de esta sucursal`() = runTest {
        val dao = mockk<SyncIntentDao>(relaxed = true)
        coEvery { dao.sinResolver("v1") } returns listOf(fila("ADD_ITEMS", "HELD", """{"orderId":"o1"}"""))
        assertEquals(1, outbox(dao).trabajoSinResolverDeLaOrden("v1", ids).enCamino)
        coVerify(exactly = 1) { dao.sinResolver("v1") }
    }

    /** hz:b7db38c8:D2 (Codex r5 #3): «Liberar mesa» rechazado no pesa en un saldo; una ronda rechazada, de cualquier cuenta, sí. */
    @Test fun `hay cambios de cuenta rechazados no cuenta liberar mesa ni lo pendiente`() = runTest {
        val dao = mockk<SyncIntentDao>(relaxed = true)
        coEvery { dao.sinResolver("v1") } returns listOf(
            fila("CLEAR_TABLE", "REJECTED", """{"orderId":"o9"}"""), fila("KDS_ITEM_PROGRESS", "REJECTED", """{"orderId":"o9"}"""),
            fila("ADD_ITEMS", "PENDING", """{"orderId":"o1"}"""))
        assertEquals(false, outbox(dao).hayCambiosDeCuentaRechazados("v1"))
        coEvery { dao.sinResolver("v1") } returns listOf(fila("ADD_ITEMS", "REJECTED", """{"orderId":"o9"}"""))
        assertEquals(true, outbox(dao).hayCambiosDeCuentaRechazados("v1"))
    }

    @Test fun `un fallo de disco se propaga y no dice que la cuenta esta limpia`() = runTest {
        val dao = mockk<SyncIntentDao>(relaxed = true)
        coEvery { dao.sinResolver(any()) } throws IllegalStateException("disco")
        assertTrue(runCatching { outbox(dao).trabajoSinResolverDeLaOrden("v1", ids) }.exceptionOrNull() is IllegalStateException)
    }

    @Test fun `SQL real incluye toda la cola pendiente sin mezclar sucursales ni ACKED`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { it.execute("CREATE TABLE pos_sync_intents (venue_id TEXT, type TEXT, status TEXT, payload_json TEXT, created_at INTEGER, seq INTEGER)") }
            db.prepareStatement("INSERT INTO pos_sync_intents VALUES (?, 'ADD_ITEMS', ?, ?, ?, ?)").use { insert ->
                for (index in 0..1002) {
                    insert.setString(1, if (index == 1002) "otra" else "v1")
                    insert.setString(2, if (index == 1001) "ACKED" else listOf("PENDING", "HELD", "REJECTED")[index % 3])
                    insert.setString(3, """{"orderId":"o1"}""")
                    insert.setLong(4, index.toLong()); insert.setInt(5, 2000 - index)
                    insert.addBatch()
                }
                insert.executeBatch()
            }
            db.prepareStatement(INTENTS_SIN_RESOLVER_SQL.replace(":venueId", "?")).use { query ->
                query.setString(1, "v1")
                query.executeQuery().use { rows ->
                    val horas = mutableListOf<Long>()
                    val projected = buildList {
                        while (rows.next()) { horas += rows.getLong("created_at"); add(fila(rows.getString("type"), rows.getString("status"), rows.getString("payload_json"))) }
                    }
                    // hz:d4a69b04:D1: en el orden de la FILA, no el del reloj ni el de llegada a la tabla: de ahí sale la hora que no retrocede.
                    assertEquals(horas.sortedDescending(), horas)
                    val t = SyncOutbox.resumirTrabajo(projected, ids)
                    assertEquals(1001, t.intents); assertEquals(333, t.rechazados); assertEquals(668, t.enCamino)
                }
            }
        }
    }
}
