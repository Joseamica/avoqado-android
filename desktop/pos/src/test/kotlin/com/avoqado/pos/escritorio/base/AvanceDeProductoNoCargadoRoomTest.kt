package com.avoqado.pos.escritorio.base

import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.pos.core.data.local.database.AvoqadoDatabase
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.escritorio.Inyector
import com.avoqado.pos.kds.data.KitchenPreparationRepository
import com.avoqado.pos.kds.data.PreparationPeerPersistence
import com.avoqado.pos.kds.data.recibosPorProducto
import com.avoqado.pos.kds.domain.PreparationAction
import com.avoqado.pos.kds.domain.PreparationCounts
import com.avoqado.pos.kds.domain.PreparationLine
import com.avoqado.pos.kds.domain.PreparationLocalLine
import com.avoqado.pos.kds.domain.PreparationPeerItem
import com.avoqado.pos.kds.domain.PreparationPeerProgress
import com.avoqado.pos.kds.domain.PreparationPeerProtocol
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * hz:74e85c6b:D2, con la base REAL de WINDOWS: el avance de un producto que este aparato todavía no tiene (la pantalla estaba apagada
 * y su comanda llega después) se guarda y se aplica cuando la comanda aparece. Un avance que choca con lo cargado sigue siendo error.
 */
class AvanceDeProductoNoCargadoRoomTest {
    private val carpeta = Files.createTempDirectory("avance-no-cargado")
    private val inyector = Inyector.crear(ActividadDeEscritorio(carpeta))
    private val base = inyector.getInstance(AvoqadoDatabase::class.java)
    private val persistencia = PreparationPeerPersistence(base)
    private val repositorio = inyector.getInstance(KitchenPreparationRepository::class.java)
    private val dao = base.cachedPayloadDao()

    @AfterTest fun cerrar() {
        runCatching { base.close() }
        carpeta.toFile().deleteRecursively()
    }

    private fun linea(estado: PreparationCounts, revision: Int = 0) = PreparationLine("local:x", orderId = "order", externalId = "sync:r:0",
        sourceKey = "round:r:s", stationId = "s", orderNumber = "24", productName = "Jugo", quantity = 1, preparationRevision = revision,
        serviceCourse = ServiceCourseSnapshot("drinks", "Aperitivos", "STANDARD", preparationVersion = 1), preparation = estado)
    private fun avance(id: String, accion: PreparationAction, revision: Int, antes: PreparationCounts, fase: String = "ACTION") =
        PreparationPeerProgress(venueId = VENUE, deviceId = "caja", staffId = "mesero", deliveryId = "$id:0", intentId = id, phase = fase,
            action = accion, quantity = 1, items = listOf(PreparationPeerItem("round:r:s", "sync:r:0", "s", 1, revision, antes)))
    private val libera = avance("a", PreparationAction.RELEASE, 0, PreparationCounts(HELD = 1))
    private val empieza = avance("b", PreparationAction.START, 1, PreparationCounts(PENDING = 1))
    private suspend fun prende() = dao.upsert(CachedPayloadEntity("preparation_capabilities:$VENUE", VENUE,
        """{"version":1,"enabled":true,"urgencyVersion":1}""", 1))
    private suspend fun faseGuardada(id: String) = dao.get("preparation:$VENUE:receipt:$id:0")?.let {
        PreparationPeerProtocol.json.decodeFromString(PreparationPeerProgress.serializer(), it.json).phase }

    @Test fun `el avance de un producto que no esta aqui se guarda y se aplica cuando su comanda llega`() = runBlocking {
        prende()
        assertEquals(0, persistencia.receive(libera))
        assertEquals("ACTION", faseGuardada("a"))
        val vista = repositorio.merge(VENUE, listOf(linea(PreparationCounts(HELD = 1)))).single()
        assertEquals(PreparationCounts(PENDING = 1), vista.preparation); assertEquals(1, vista.preparationRevision)
    }

    @Test fun `un avance adelantado espera al que le falta y luego se aplican los dos`() = runBlocking {
        prende(); repositorio.merge(VENUE, listOf(linea(PreparationCounts(HELD = 1))))
        assertEquals(0, persistencia.receive(empieza), "le falta el anterior: se guarda, sin tocar el producto")
        assertEquals(1, persistencia.receive(libera))
        val vista = repositorio.merge(VENUE, listOf(linea(PreparationCounts(HELD = 1)))).single()
        assertEquals(PreparationCounts(PREPARING = 1), vista.preparation); assertEquals(2, vista.preparationRevision)
    }

    // Codex código r1 #1: con esto la pantalla contesta «lo estoy enseñando»; guardado en espera no es enseñado.
    @Test fun `P1 un avance cuenta como aplicado hasta que esta en el producto`() = runBlocking {
        prende(); persistencia.receive(empieza)
        assertFalse(persistencia.aplicado(empieza), "ese producto ni siquiera está aquí")
        repositorio.merge(VENUE, listOf(linea(PreparationCounts(HELD = 1))))
        assertFalse(persistencia.aplicado(empieza), "le falta el anterior")
        persistencia.receive(libera)
        assertTrue(persistencia.aplicado(libera)); assertTrue(persistencia.aplicado(empieza))
        // Uno urgente también sube la revisión del producto.
        val urge = avance("u", PreparationAction.URGENT, 2, PreparationCounts(PREPARING = 1)).copy(version = 2)
        assertFalse(persistencia.aplicado(urge)); persistencia.receive(urge); assertTrue(persistencia.aplicado(urge))
    }

    // Codex código r1 #6: en 12 horas se juntan miles de avances. Para armar o guardar UNA comanda sólo se leen los de su folio.
    @Test fun `de los avances recibidos se leen solo los del folio que se pide`() = runBlocking {
        prende(); persistencia.receive(libera)
        persistencia.receive(libera.copy(deliveryId = "z:0", intentId = "z",
            items = listOf(PreparationPeerItem("round:r2:s", "sync:r2:0", "s", 1, 0, PreparationCounts(HELD = 1)))))
        assertEquals(2, dao.recibosPorProducto(VENUE).size)
        assertEquals(listOf(libera), dao.recibosPorProducto(VENUE, folio = "round:r:s").values.single())
        assertTrue(dao.recibosPorProducto(VENUE, folio = "round:r").isEmpty(), "el folio entero, no su principio")
    }

    @Test fun `ACTION despues de su ACKED se da por recibido y no lo regresa`() = runBlocking {
        prende(); repositorio.merge(VENUE, listOf(linea(PreparationCounts(HELD = 1))))
        assertEquals(1, persistencia.receive(libera.copy(phase = "ACKED")))
        assertEquals(0, persistencia.receive(libera))
        assertEquals("ACKED", faseGuardada("a"))
    }

    @Test fun `un avance rechazado antes de que llegara la comanda no se aplica`() = runBlocking {
        prende()
        persistencia.receive(libera); assertEquals(0, persistencia.receive(libera.copy(phase = "REJECTED")))
        assertEquals(PreparationCounts(HELD = 1), repositorio.merge(VENUE, listOf(linea(PreparationCounts(HELD = 1)))).single().preparation)
    }

    /** Codex plan r2, D: el rechazo del primero deja al segundo colgando ([PreparationLocalLine.projected] truena); su propio rechazo tiene que entrar. */
    @Test fun `con la cadena rota por un rechazo se sigue recibiendo lo que la corrige`() = runBlocking {
        prende(); repositorio.merge(VENUE, listOf(linea(PreparationCounts(HELD = 1))))
        assertEquals(1, persistencia.receive(libera)); assertEquals(1, persistencia.receive(empieza))
        assertEquals(1, persistencia.receive(libera.copy(phase = "REJECTED")))
        assertEquals(1, persistencia.receive(empieza.copy(phase = "REJECTED")))
        val vista = repositorio.merge(VENUE, listOf(linea(PreparationCounts(HELD = 1)))).single()
        assertEquals(PreparationCounts(HELD = 1), vista.preparation); assertEquals(0, vista.preparationRevision)
    }

    @Test fun `la pagina del SERVIDOR que ya trae el avance no lo aplica dos veces`() = runBlocking {
        prende(); persistencia.receive(libera)
        val vista = repositorio.merge(VENUE, listOf(linea(PreparationCounts(PENDING = 1), revision = 1))).single()
        assertEquals(PreparationCounts(PENDING = 1), vista.preparation); assertEquals(1, vista.preparationRevision)
    }

    @Test fun `un avance que choca con lo cargado sigue siendo un error y no deja recibo`() = runBlocking {
        prende()
        // Aquí el producto sigue RETENIDO y quien avisa lo creía pendiente en esa misma revisión: eso sí es un desacuerdo.
        dao.upsert(CachedPayloadEntity("preparation:$VENUE:${linea(PreparationCounts(HELD = 1)).stableKey}", VENUE,
            PreparationPeerProtocol.json.encodeToString(PreparationLocalLine.serializer(),
                PreparationLocalLine(linea(PreparationCounts(HELD = 1)))), 1))
        assertNotNull(runCatching { persistencia.receive(avance("c", PreparationAction.START, 0, PreparationCounts(PENDING = 1))) }.exceptionOrNull())
        assertNull(faseGuardada("c"))
    }

    @Test fun `se purgan los recibos de mas de 7 dias y ninguno mas reciente ni de otra sucursal`() = runBlocking<Unit> {
        val ahora = 30L * 24 * 60 * 60 * 1000; val dia = 24L * 60 * 60 * 1000
        for ((llave, venue, edad) in listOf(Triple("preparation:$VENUE:receipt:viejo", VENUE, 8 * dia), Triple("preparation:$VENUE:receipt:nuevo", VENUE, 6 * dia),
            Triple("preparation:$VENUE:linea", VENUE, 20 * dia), Triple("preparation:otra:receipt:viejo", "otra", 8 * dia)))
            dao.upsert(CachedPayloadEntity(llave, venue, "{}", ahora - edad))
        assertEquals(1, dao.purgarRecibos(VENUE, "preparation:$VENUE:receipt:", ahora - 7 * dia))
        assertNull(dao.get("preparation:$VENUE:receipt:viejo")); assertNotNull(dao.get("preparation:$VENUE:receipt:nuevo"))
        assertNotNull(dao.get("preparation:$VENUE:linea")); assertNotNull(dao.get("preparation:otra:receipt:viejo"))
    }

    private companion object { const val VENUE = "v-no-cargado" }
}
