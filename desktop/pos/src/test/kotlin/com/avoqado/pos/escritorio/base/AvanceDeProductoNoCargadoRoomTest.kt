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
import com.avoqado.pos.kds.domain.PreparationUrgency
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

    // Codex código r2 #1: dos cajas aisladas avisaron desde el mismo estado. De la que contradice a la que quedó no se dice «ya lo enseño».
    @Test fun `P1 de dos avances del mismo estado solo cuenta como aplicado el que quedo, o los dos si dejan lo mismo`() = runBlocking {
        prende()
        fun libera(id: String, cuantos: Int, renglon: Int) = avance(id, PreparationAction.RELEASE, 0, PreparationCounts(HELD = 2)).copy(quantity = cuantos,
            items = listOf(PreparationPeerItem("round:r:s", "sync:r:$renglon", "s", 2, 0, PreparationCounts(HELD = 2))))
        suspend fun llega(renglon: Int) = repositorio.merge(VENUE, listOf(linea(PreparationCounts(HELD = 2)).copy(externalId = "sync:r:$renglon", quantity = 2))).single()
        val uno = libera("a", 1, renglon = 0); val dos = libera("b", 2, renglon = 0)
        persistencia.receive(uno); persistencia.receive(dos)
        assertEquals(PreparationCounts(HELD = 1, PENDING = 1), llega(0).preparation)
        assertTrue(persistencia.aplicado(uno)); assertFalse(persistencia.aplicado(dos), "la cocina ve sólo uno liberado")

        val todo = libera("c", 2, renglon = 1); val tambien = libera("d", 2, renglon = 1)
        persistencia.receive(todo); persistencia.receive(tambien)
        assertEquals(PreparationCounts(PENDING = 2), llega(1).preparation)
        assertTrue(persistencia.aplicado(todo)); assertTrue(persistencia.aplicado(tambien))
        // Confirmado y ya sumado a lo del SERVIDOR: su avance ya no está aparte.
        repositorio.merge(VENUE, listOf(linea(PreparationCounts(PENDING = 2), revision = 1).copy(externalId = "sync:r:1", quantity = 2)), acceptBaseline = true)
        assertTrue(persistencia.aplicado(todo.copy(phase = "ACKED")))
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

    // Codex código r3 #4: rechazaron el primero y el segundo sigue guardado, pero ya no se puede pintar: la cocina no lo ve.
    @Test fun `P1 un avance al que le rechazaron el anterior ya no cuenta como aplicado`() = runBlocking {
        prende(); repositorio.merge(VENUE, listOf(linea(PreparationCounts(HELD = 2)).copy(quantity = 2)))
        fun libera(id: String, revision: Int, antes: PreparationCounts) = avance(id, PreparationAction.RELEASE, revision, antes)
            .copy(items = listOf(PreparationPeerItem("round:r:s", "sync:r:0", "s", 2, revision, antes)))
        val primera = libera("a", 0, PreparationCounts(HELD = 2)); val segunda = libera("b", 1, PreparationCounts(HELD = 1, PENDING = 1))
        persistencia.receive(primera); persistencia.receive(segunda)
        assertTrue(persistencia.aplicado(primera)); assertTrue(persistencia.aplicado(segunda))
        persistencia.receive(primera.copy(phase = "REJECTED"))
        assertTrue(persistencia.aplicado(primera.copy(phase = "REJECTED")), "el rechazo sí se ve")
        assertFalse(persistencia.aplicado(segunda), "siguen las dos retenidas")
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

    // hz:fb02e3e1:D8 (auditoría r2 #1): MESERO libera en la caja y la cocina lee el SERVIDOR antes de que le llegue el aviso por el WiFi. Ya
    // tiene lo más nuevo: lo da por recibido, sin «Un avance de otro aparato no coincide», y contesta «ya lo enseño» si es justo lo que ese
    // avance deja (r3: si no, la caja sacaba una hoja «LIBERAR» de algo que ya está en la pantalla). Si no lo es, no: la hoja sale como siempre.
    @Test fun `P1 un avance sin confirmar que el SERVIDOR ya paso se da por recibido y no cambia nada`() = runBlocking {
        prende()
        repositorio.merge(VENUE, listOf(linea(PreparationCounts(PENDING = 1), revision = 1)), acceptBaseline = true)
        assertEquals(0, persistencia.receive(libera))
        assertEquals("ACTION", faseGuardada("a")); assertTrue(persistencia.aplicado(libera), "la cocina ve justo lo que dejó «Liberar»")
        // Al final se confirma, o el SERVIDOR lo rechaza porque otro ganó: en los dos casos se queda lo del SERVIDOR.
        assertEquals(0, persistencia.receive(libera.copy(phase = "ACKED"))); assertTrue(persistencia.aplicado(libera.copy(phase = "ACKED")))
        val otra = avance("c", PreparationAction.RELEASE, 0, PreparationCounts(HELD = 1))
        assertEquals(0, persistencia.receive(otra)); assertEquals(0, persistencia.receive(otra.copy(phase = "REJECTED")))
        val vista = repositorio.merge(VENUE, listOf(linea(PreparationCounts(PENDING = 1), revision = 1))).single()
        assertEquals(PreparationCounts(PENDING = 1), vista.preparation); assertEquals(1, vista.preparationRevision)
    }

    @Test fun `P1 si el SERVIDOR trae otra cosa que lo que deja el avance no se contesta que ya se ensena`() = runBlocking {
        prende(); val dosRetenidas = PreparationCounts(HELD = 2)
        fun libera(cuantos: Int) = avance("l$cuantos", PreparationAction.RELEASE, 0, dosRetenidas).copy(quantity = cuantos,
            items = listOf(PreparationPeerItem("round:r:s", "sync:r:0", "s", 2, 0, dosRetenidas)))
        suspend fun trae(estado: PreparationCounts, revision: Int) =
            repositorio.merge(VENUE, listOf(linea(estado, revision).copy(quantity = 2)), acceptBaseline = true)
        trae(PreparationCounts(HELD = 1, PENDING = 1), revision = 1)
        assertEquals(0, persistencia.receive(libera(2))); assertEquals(0, persistencia.receive(libera(1)))
        assertFalse(persistencia.aplicado(libera(2)), "otra caja liberó sólo una")
        assertFalse(persistencia.aplicado(libera(1)), "dos «Liberar 1» son un choque: ésa puede ser la de otra caja (r4 H1)")
        // La cocina ya siguió: tampoco se sabe. Sólo confirmado.
        trae(PreparationCounts(HELD = 1, PREPARING = 1), revision = 2)
        assertFalse(persistencia.aplicado(libera(1))); assertTrue(persistencia.aplicado(libera(1).copy(phase = "ACKED")))
    }

    @Test fun `un urgente que la pantalla ya leyo del SERVIDOR cuenta como ensenado, y el de otra caja no`() = runBlocking {
        prende(); val antes = PreparationCounts(PREPARING = 1)
        repositorio.merge(VENUE, listOf(linea(antes.copy(urgency = PreparationUrgency("u")), revision = 1)), acceptBaseline = true)
        fun urge(id: String) = avance(id, PreparationAction.URGENT, 0, antes).copy(version = 2)
        assertEquals(0, persistencia.receive(urge("u"))); assertTrue(persistencia.aplicado(urge("u")))
        assertEquals(0, persistencia.receive(urge("w"))); assertFalse(persistencia.aplicado(urge("w")))
    }

    // Un aviso con dos productos: uno ya venía del SERVIDOR y el otro no. Antes se rechazaba entero.
    @Test fun `de un avance con varios productos se aplica el que falta y se respeta el que ya venia del SERVIDOR`() = runBlocking {
        prende()
        fun otro(estado: PreparationCounts, revision: Int = 0) = linea(estado, revision).copy(externalId = "sync:r:1")
        repositorio.merge(VENUE, listOf(linea(PreparationCounts(PENDING = 1), revision = 1), otro(PreparationCounts(HELD = 1))), acceptBaseline = true)
        val juntos = libera.copy(items = libera.items + PreparationPeerItem("round:r:s", "sync:r:1", "s", 1, 0, PreparationCounts(HELD = 1)))
        assertEquals(1, persistencia.receive(juntos)); assertTrue(persistencia.aplicado(juntos))
        val vistas = repositorio.merge(VENUE, listOf(linea(PreparationCounts(PENDING = 1), revision = 1), otro(PreparationCounts(HELD = 1))))
        assertEquals(listOf(PreparationCounts(PENDING = 1), PreparationCounts(PENDING = 1)), vistas.map { it.preparation })
        assertEquals(listOf(1, 1), vistas.map { it.preparationRevision })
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
