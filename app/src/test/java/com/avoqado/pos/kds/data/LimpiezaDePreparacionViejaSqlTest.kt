package com.avoqado.pos.kds.data

import com.avoqado.pos.core.data.local.database.PreparationCacheSql
import com.avoqado.pos.kds.domain.PreparationAction
import com.avoqado.pos.kds.domain.PreparationCounts
import com.avoqado.pos.kds.domain.PreparationDeliveryJob
import com.avoqado.pos.kds.domain.PreparationEffect
import com.avoqado.pos.kds.domain.PreparationLine
import com.avoqado.pos.kds.domain.PreparationLocalLine
import com.avoqado.pos.kds.domain.PreparationPeerItem
import com.avoqado.pos.kds.domain.PreparationPeerProgress
import com.avoqado.pos.kds.domain.PreparationPeerProtocol
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test
import org.sqlite.Function
import java.sql.DriverManager
import java.sql.SQLException

/** hz:9a3fa1e1:D1: el DELETE que corre Room, contra SQLite de verdad y sin JSON1, como en los Android viejos. */
class LimpiezaDePreparacionViejaSqlTest {
    private val delRepositorio = Json { ignoreUnknownKeys = true }
    private val delWifi = PreparationPeerProtocol.json // también escribe líneas, con los valores por omisión: `"effects":[]`
    private val hoy = 100L * 24 * 60 * 60 * 1_000
    private val hace8Dias = hoy - 8L * 24 * 60 * 60 * 1_000
    private val hace7Dias = hoy - 7L * 24 * 60 * 60 * 1_000

    private fun linea(id: String, nota: String? = null, vararg avances: String) = PreparationLocalLine(
        PreparationLine(id, orderId = "o1", externalId = "sync:$id:0", sourceKey = "round:$id:cocina", stationId = "cocina",
            productName = "Postre", quantity = 1, preparation = PreparationCounts(HELD = 1), notes = nota),
        avances.map { PreparationEffect(it, 0, PreparationAction.RELEASE, 1) })

    @Test fun `se va lo viejo ya confirmado y se queda todo lo que sigue pendiente`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            Function.create(db, "json_extract", object : Function() { override fun xFunc() { throw SQLException("JSON1 unavailable") } })
            db.createStatement().use {
                it.execute("CREATE TABLE cached_payloads(cache_key TEXT PRIMARY KEY, venue_id TEXT, json TEXT, updated_at INTEGER)")
                it.execute("CREATE TABLE pos_sync_intents(id TEXT PRIMARY KEY, venue_id TEXT, type TEXT, status TEXT, payload_json TEXT)")
            }
            fun fila(llave: String, json: String, venue: String = "v1", cuando: Long = hace8Dias) =
                db.prepareStatement("INSERT INTO cached_payloads VALUES(?,?,?,?)").use {
                    it.setString(1, llave); it.setString(2, venue); it.setString(3, json); it.setLong(4, cuando); it.executeUpdate()
                }
            fun fila(linea: PreparationLocalLine, venue: String = "v1", cuando: Long = hace8Dias, json: Json = delRepositorio) =
                fila("preparation:$venue:${linea.base.stableKey}", json.encodeToString(PreparationLocalLine.serializer(), linea), venue, cuando)
            fun avance(id: String, estado: String, payload: String, venue: String = "v1") =
                db.prepareStatement("INSERT INTO pos_sync_intents VALUES(?,?,'KDS_ITEM_PROGRESS',?,?)").use {
                    it.setString(1, id); it.setString(2, venue); it.setString(3, estado); it.setString(4, payload); it.executeUpdate()
                }

            // Se va.
            fila(linea("vieja"))
            fila(linea("vieja-del-wifi"), json = delWifi)
            fila(linea("nota-enganosa", nota = "\"effects\":[{\"intentId\":\"x\"}] \"id\":\"local:\""))
            fila(linea("vieja-de-otra"), venue = "v2")
            fila(linea("avance-ya-aceptado")); avance("a1", "ACKED", """{"orderId":"o1","items":[{"id":"avance-ya-aceptado"}]}""")
            fila("preparation_page:v1:o1:", """{"data":{"items":[]}}"""); fila("preparation_page:v2:o9::history", "{}", "v2")
            // Se queda.
            val quedan = mutableListOf<String>()
            fun queda(linea: PreparationLocalLine, venue: String = "v1", cuando: Long = hace8Dias, json: Json = delRepositorio) {
                fila(linea, venue, cuando, json); quedan += "preparation:$venue:${linea.base.stableKey}"
            }
            fun queda(llave: String, json: String, venue: String = "v1", cuando: Long = hace8Dias) { fila(llave, json, venue, cuando); quedan += llave }
            queda(linea("por-sincronizar", null, "i1"))
            queda(linea("por-sincronizar-del-wifi", null, "i2"), json = delWifi)
            queda(linea("por-sincronizar-de-otra", null, "i3"), venue = "v2")
            queda(linea("rechazada")) // al releerla se le quita el avance rechazado: sólo la cola lo sabe
            avance("r1", "REJECTED", """{"orderId":"o1","items":[{"id":"rechazada","expectedRevision":0}]}""")
            queda(linea("rechazada-sin-red")) // el avance se hizo antes de conocer el id del SERVIDOR
            avance("r2", "REJECTED", """{"localOrderId":"l1","items":[{"externalId":"sync:rechazada-sin-red:0","sourceKey":"round:x"}]}""")
            queda(linea("retenida-de-otra"), venue = "v2")
            avance("r3", "HELD", """{"items":[{"id":"retenida-de-otra"}]}""", venue = "v2")
            queda(linea("local:ronda").let { it.copy(base = it.base.copy(draftRoundKey = "ronda")) })
            queda(linea("de-ayer"), cuando = hoy - 24L * 60 * 60 * 1_000)
            queda(linea("justo-7-dias"), cuando = hace7Dias)
            queda("preparation_page:v1:o2:", "{}", cuando = hoy)
            // v3 no tiene nada sin resolver en la cola: estas filas se quedan por lo que son.
            val orden = PreparationPeerProgress(venueId = "v3", deviceId = "d1", staffId = "s1", deliveryId = "i1:0", intentId = "i1",
                action = PreparationAction.RELEASE, quantity = 1, reason = "{\"base\":{\"id\":\"",
                items = listOf(PreparationPeerItem("round:r:cocina", "sync:r:0", "cocina", 1, 0, PreparationCounts(HELD = 1))))
            queda("preparation:v3:receipt:i1:0", delWifi.encodeToString(PreparationPeerProgress.serializer(), orden), "v3")
            for (listo in listOf(false, true)) queda("preparation:v3:delivery:$listo", delWifi.encodeToString(PreparationDeliveryJob.serializer(),
                PreparationDeliveryJob(intentId = "$listo", venueId = "v3", staffId = "s1", deviceId = "d1", commands = listOf(orden),
                    paperState = if (listo) "DONE" else "REVIEW", done = listo)), "v3")
            queda("preparation_capabilities:v3", """{"version":1,"enabled":true}""", "v3")
            queda("products:v3", """{"base":{"id":"x"}}""", "v3")
            queda("preparation:v3:ilegible", "{\"base\":", "v3")

            val sinResolver = productosDe(db.createStatement().use { st -> st.executeQuery(PreparationCacheSql.UNRESOLVED).use { r ->
                buildList { while (r.next()) add(r.getString(1)) } } })
            db.createStatement().use { it.executeUpdate(PreparationCacheSql.PURGE_OLD.replace(":antesDe", "$hace7Dias")
                .replace(":sinResolver", sinResolver.joinToString { id -> "'$id'" })) }

            val hay = db.createStatement().use { st -> st.executeQuery("SELECT cache_key FROM cached_payloads").use { r ->
                buildList { while (r.next()) add(r.getString(1)) } } }
            assertEquals(quedan.sorted(), hay.sorted())
        }
    }
}
