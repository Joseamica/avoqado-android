package com.avoqado.pos.escritorio.base

import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.pos.core.data.lan.EnrutadorLan
import com.avoqado.pos.core.data.lan.KdsComanda
import com.avoqado.pos.core.data.lan.KdsComandaItem
import com.avoqado.pos.core.data.lan.LanPeer
import com.avoqado.pos.core.data.lan.LineaAcotada
import com.avoqado.pos.core.data.lan.TransporteLan
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.AvoqadoDatabase
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.escritorio.Inyector
import com.avoqado.pos.kds.data.KitchenPreparationRepository
import com.avoqado.pos.kds.data.PreparationDeliveryService
import com.avoqado.pos.kds.data.PreparationPeerPersistence
import com.avoqado.pos.kds.domain.PreparationAction
import com.avoqado.pos.kds.domain.PreparationCounts
import com.avoqado.pos.kds.domain.PreparationDeliveryJob
import com.avoqado.pos.kds.domain.PreparationEffect
import com.avoqado.pos.kds.domain.PreparationLine
import com.avoqado.pos.kds.domain.PreparationLocalLine
import com.avoqado.pos.kds.domain.PreparationPeerItem
import com.avoqado.pos.kds.domain.PreparationPeerProgress
import com.avoqado.pos.kds.domain.PreparationPeerProtocol
import com.avoqado.pos.kds.domain.PreparationState
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import com.avoqado.pos.printing.routing.PrintConfig
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking

/**
 * hz:74e85c6b:D2, con dos bases REALES: la caja arma la comanda tardía con lo CONFIRMADO que sabe de cada producto
 * ([KitchenPreparationRepository.paraPantalla], sólo lee) y la pantalla lo concilia con lo suyo
 * ([KitchenPreparationRepository.recibirDeLaCaja]) antes de acusar. Lo que falta sincronizar llega aparte, antes o después.
 */
class ComandaTardiaRoomTest {
    private class Aparato(nombre: String) {
        private val carpeta = Files.createTempDirectory(nombre)
        private val inyector = Inyector.crear(ActividadDeEscritorio(carpeta))
        val base: AvoqadoDatabase = inyector.getInstance(AvoqadoDatabase::class.java)
        val preparacion: KitchenPreparationRepository = inyector.getInstance(KitchenPreparationRepository::class.java)
        val dao = base.cachedPayloadDao()
        fun <T> pieza(clase: Class<T>): T = inyector.getInstance(clase)
        private fun llave(linea: PreparationLine) = "preparation:$VENUE:${linea.stableKey}"
        suspend fun guarda(linea: PreparationLocalLine) = dao.upsert(CachedPayloadEntity(llave(linea.base), VENUE,
            PreparationPeerProtocol.json.encodeToString(PreparationLocalLine.serializer(), linea), System.currentTimeMillis()))
        suspend fun guardada(linea: PreparationLine): PreparationLocalLine? =
            dao.get(llave(linea))?.let { PreparationPeerProtocol.json.decodeFromString(PreparationLocalLine.serializer(), it.json) }
        suspend fun prende() = dao.upsert(CachedPayloadEntity("preparation_capabilities:$VENUE", VENUE, """{"version":1,"enabled":true,"urgencyVersion":1}""", 1))
        suspend fun recibe(avance: PreparationPeerProgress) { prende(); PreparationPeerPersistence(base).receive(avance) }
        suspend fun contesta(intentId: String, estado: String) = base.syncIntentDao().insert(SyncIntentEntity(intentId, VENUE, "mesero", 1,
            "KDS_ITEM_PROGRESS", "{}", status = estado))
        fun cerrar() { runCatching { base.close() }; carpeta.toFile().deleteRecursively() }
    }
    private val caja = Aparato("caja")
    private val pantalla = Aparato("pantalla")
    @AfterTest fun cerrar() { caja.cerrar(); pantalla.cerrar() }

    private val postre = ServiceCourseSnapshot("dessert", "Postre", "STANDARD", preparationVersion = 1)
    private val dosRetenidos = PreparationCounts(HELD = 2)
    private fun renglon(n: Int, cantidad: Int = 2) = KdsComandaItem("oi$n", "Producto $n", cantidad, serviceCourse = postre, externalId = "sync:r:$n",
        preparation = PreparationCounts(HELD = cantidad))
    private val comanda = KdsComanda(venueId = VENUE, deviceId = "caja", sourceKey = "round:r:s", stationId = "s", orderNumber = "24",
        orderType = "Mesa 3", orderId = "orden", createdAtMillis = 1, items = listOf(renglon(0)), preparationVersion = 1, haceMillis = 60_000)
    private fun linea(n: Int = 0, revision: Int, estado: PreparationCounts, vararg avances: PreparationEffect) = PreparationLocalLine(
        PreparationLine("fila$n", orderId = "orden", externalId = "sync:r:$n", sourceKey = "round:r:s", stationId = "s", orderNumber = "24",
            productName = "Producto $n", quantity = total(estado), serviceCourse = postre, preparation = estado, preparationRevision = revision), avances.toList())
    private fun total(c: PreparationCounts) = c.HELD + c.PENDING + c.PREPARING + c.READY + c.DELIVERED + c.CANCELLED
    private fun libera(id: String, revision: Int, cuantos: Int = 1) = PreparationEffect(id, revision, PreparationAction.RELEASE, cuantos)
    private fun avisoDe(id: String, revision: Int, antes: PreparationCounts, fase: String = "ACTION", n: Int = 0) = PreparationPeerProgress(
        venueId = VENUE, deviceId = "otra", staffId = "mesero", deliveryId = "$id:0", intentId = id, phase = fase, action = PreparationAction.RELEASE,
        quantity = 1, items = listOf(PreparationPeerItem("round:r:s", "sync:r:$n", "s", total(antes), revision, antes)))
    private suspend fun viaja(c: KdsComanda = comanda) = assertNotNull(caja.preparacion.paraPantalla(c))

    /** Lo que ve la cocina: la misma fila que arma el tablero con la tarjeta [de] que guardó. [conInternet]: esa lectura trajo lo del SERVIDOR. */
    private suspend fun seVe(de: KdsComanda = comanda, conInternet: Boolean = false): PreparationLine = de.items.first().let { item ->
        pantalla.preparacion.merge(VENUE, listOf(PreparationLine("local:${item.id}", externalId = item.externalId, sourceKey = de.sourceKey,
            stationId = de.stationId, orderNumber = de.orderNumber, productName = item.productName, quantity = item.quantity, serviceCourse = postre,
            preparation = item.preparation!!, preparationRevision = item.preparationRevision)), acceptBaseline = conInternet).single()
    }

    // MARK: - Lo que arma la caja

    @Test fun `P1 va lo confirmado aunque falte el avance que lo hizo, y lo pendiente llega por su mensaje`() = runBlocking {
        caja.guarda(linea(revision = 1, estado = PreparationCounts(HELD = 1, PENDING = 1), avances = arrayOf(libera("mio", 1))))
        val tarde = viaja()
        assertEquals(1, tarde.comanda.items.single().preparationRevision)
        assertEquals(PreparationCounts(HELD = 1, PENDING = 1), tarde.comanda.items.single().preparation)
        assertTrue(tarde.avancesDeOtros.isEmpty())

        val tarjeta = assertNotNull(pantalla.preparacion.recibirDeLaCaja(tarde.comanda))
        pantalla.recibe(avisoDe("mio", 1, PreparationCounts(HELD = 1, PENDING = 1)))
        assertEquals(PreparationCounts(PENDING = 2), seVe(tarjeta).preparation); assertEquals(2, seVe(tarjeta).preparationRevision)
    }

    // Su tarea de entrega ya terminó (el SERVIDOR lo aceptó cuando no había pantalla a quién mandárselo): si no va aquí, no llega nunca.
    @Test fun `P1 un avance propio que el SERVIDOR ya acepto va como confirmado y el que sigue pendiente no`() = runBlocking {
        caja.guarda(linea(revision = 0, estado = dosRetenidos, avances = arrayOf(libera("aceptado", 0), libera("pendiente", 1))))
        caja.contesta("aceptado", SyncIntentEntity.STATUS_ACKED)
        val item = viaja().comanda.items.single()
        assertEquals(PreparationCounts(HELD = 1, PENDING = 1), item.preparation); assertEquals(1, item.preparationRevision)
    }

    // Codex código r3 #1: el SERVIDOR sólo acepta un avance sobre el anterior. Esta caja no supo cómo acabó el de la otra, pero el suyo, que va
    // encima, ya está confirmado (y su tarea ya terminó: nadie más se lo va a mandar a esa pantalla).
    @Test fun `P1 un avance confirmado confirma los que le preceden, aunque sean de otra caja`() = runBlocking {
        caja.guarda(linea(revision = 0, estado = dosRetenidos, avances = arrayOf(libera("otra", 0), libera("mio", 1),
            PreparationEffect("sigue", 2, PreparationAction.START, 1))))
        caja.recibe(avisoDe("otra", 0, dosRetenidos))
        caja.contesta("mio", SyncIntentEntity.STATUS_ACKED); caja.contesta("sigue", SyncIntentEntity.STATUS_PENDING)
        val tarde = viaja()
        assertEquals(PreparationCounts(PENDING = 2), tarde.comanda.items.single().preparation); assertEquals(2, tarde.comanda.items.single().preparationRevision)
        assertTrue(tarde.avancesDeOtros.isEmpty())
        assertEquals(PreparationCounts(PENDING = 2), seVe(assertNotNull(pantalla.preparacion.recibirDeLaCaja(tarde.comanda))).preparation)
    }

    @Test fun `sin linea en la caja se arma con la comanda sin crear ninguna, y el avance de otro aparato se reenvia tal cual`() = runBlocking {
        val deOtra = avisoDe("otra", 0, dosRetenidos)
        caja.recibe(deOtra)
        val tarde = viaja()
        assertEquals(dosRetenidos, tarde.comanda.items.single().preparation); assertEquals(0, tarde.comanda.items.single().preparationRevision)
        assertEquals(listOf(deOtra), tarde.avancesDeOtros)
        assertNull(caja.guardada(linea(revision = 0, estado = dosRetenidos).base))

        tarde.avancesDeOtros.forEach { pantalla.recibe(it) }
        val tarjeta = assertNotNull(pantalla.preparacion.recibirDeLaCaja(tarde.comanda))
        assertEquals(PreparationCounts(HELD = 1, PENDING = 1), seVe(tarjeta).preparation)
    }

    @Test fun `el avance de otro aparato ya confirmado va en la comanda y el rechazado no, solo su aviso`() = runBlocking {
        caja.recibe(avisoDe("si", 0, dosRetenidos)); caja.recibe(avisoDe("si", 0, dosRetenidos, fase = "ACKED"))
        val rechazo = avisoDe("no", 0, dosRetenidos, fase = "REJECTED", n = 1)
        caja.recibe(avisoDe("no", 0, dosRetenidos, n = 1)); caja.recibe(rechazo)
        val tarde = viaja(comanda.copy(items = listOf(renglon(0), renglon(1))))
        assertEquals(listOf(PreparationCounts(HELD = 1, PENDING = 1), dosRetenidos), tarde.comanda.items.map { it.preparation })
        assertEquals(listOf(rechazo), tarde.avancesDeOtros)
    }

    // Codex código r2 #3: la primera vez se cortó antes de la comanda y la pantalla se quedó con el avance; la segunda ya se sabe que no.
    @Test fun `P1 la caja que le paso el avance de otra tambien le dice que lo rechazaron`() = runBlocking {
        caja.recibe(avisoDe("otra", 0, dosRetenidos))
        viaja().avancesDeOtros.forEach { pantalla.recibe(it) }
        caja.recibe(avisoDe("otra", 0, dosRetenidos, fase = "REJECTED"))
        val tarde = viaja()
        tarde.avancesDeOtros.forEach { pantalla.recibe(it) }
        val tarjeta = assertNotNull(pantalla.preparacion.recibirDeLaCaja(tarde.comanda))
        assertEquals(dosRetenidos, seVe(tarjeta).preparation)
    }

    @Test fun `lo quitado de la cuenta no va, y si todo se quito no hay nada que mandar`() = runBlocking {
        caja.guarda(linea(revision = 1, estado = dosRetenidos).let { it.copy(base = it.base.copy(removedAt = "2026-12-21T00:00:00Z")) })
        assertNull(caja.preparacion.paraPantalla(comanda))
        assertEquals(listOf("oi1"), viaja(comanda.copy(items = listOf(renglon(0), renglon(1)))).comanda.items.map { it.id })
    }

    @Test fun `si la cantidad cambio despues de mandar la ronda va la confirmada, que cuadra con su estado`() = runBlocking {
        caja.guarda(linea(revision = 1, estado = PreparationCounts(PENDING = 1)))
        val item = viaja().comanda.items.single()
        assertEquals(1, item.quantity); assertEquals(PreparationCounts(PENDING = 1), item.preparation)
    }

    @Test fun `una comanda de un solo Listo pasa igual`() = runBlocking {
        val v0 = comanda.copy(preparationVersion = 0, items = listOf(KdsComandaItem("oi", "Taco", 1)))
        assertEquals(v0, viaja(v0).comanda)
    }

    // MARK: - Lo que hace la pantalla

    @Test fun `la pantalla que ya sabia algo mas nuevo no retrocede`() = runBlocking {
        pantalla.guarda(linea(revision = 3, estado = PreparationCounts(PENDING = 1, READY = 1)))
        caja.guarda(linea(revision = 1, estado = PreparationCounts(HELD = 1, PENDING = 1)))
        val tarjeta = assertNotNull(pantalla.preparacion.recibirDeLaCaja(viaja().comanda))
        assertEquals(PreparationCounts(PENDING = 1, READY = 1), seVe(tarjeta).preparation); assertEquals(3, seVe(tarjeta).preparationRevision)
    }

    @Test fun `la misma comanda otra vez no deshace lo que la cocina hizo entre las dos`() = runBlocking {
        val tarde = viaja()
        pantalla.preparacion.recibirDeLaCaja(tarde.comanda)
        pantalla.guarda(linea(revision = 0, estado = dosRetenidos, avances = arrayOf(libera("caja", 0, 2), PreparationEffect("cocina", 1, PreparationAction.START, 2))))
        val tarjeta = assertNotNull(pantalla.preparacion.recibirDeLaCaja(tarde.comanda))
        assertEquals(PreparationCounts(PREPARING = 2), seVe(tarjeta).preparation); assertEquals(2, seVe(tarjeta).preparationRevision)
    }

    // Codex plan r2 H5 y H6: ni la comanda ni una lectura del SERVIDOR que no trae ese folio convierten en confirmado lo que sigue pendiente.
    @Test fun `P1 un avance rechazado despues de mandarla deja el producto como estaba`() = runBlocking {
        caja.guarda(linea(revision = 0, estado = dosRetenidos, avances = arrayOf(libera("mio", 0))))
        pantalla.recibe(avisoDe("mio", 0, dosRetenidos))
        val tarjeta = assertNotNull(pantalla.preparacion.recibirDeLaCaja(viaja().comanda))
        assertEquals(dosRetenidos, tarjeta.items.single().preparation) // lo que se guarda es lo confirmado, no la suma
        assertEquals(PreparationCounts(HELD = 1, PENDING = 1), seVe(tarjeta, conInternet = true).preparation)
        pantalla.recibe(avisoDe("mio", 0, dosRetenidos, fase = "REJECTED"))
        assertEquals(dosRetenidos, seVe(tarjeta).preparation); assertEquals(0, seVe(tarjeta).preparationRevision)
    }

    @Test fun `un avance propio que el SERVIDOR ya rechazo no estorba al que manda la caja`() = runBlocking {
        pantalla.guarda(linea(revision = 0, estado = dosRetenidos, avances = arrayOf(libera("mal", 0))))
        pantalla.contesta("mal", SyncIntentEntity.STATUS_REJECTED)
        val tarjeta = assertNotNull(pantalla.preparacion.recibirDeLaCaja(viaja().comanda))
        pantalla.recibe(avisoDe("bien", 0, dosRetenidos))
        assertEquals(PreparationCounts(HELD = 1, PENDING = 1), seVe(tarjeta).preparation)
    }

    // Codex código r3 #2: nadie había vuelto a leer el producto cuando el gerente tocó «Marcar resuelta».
    @Test fun `P1 un avance rechazado que se marco resuelto deja de verse hecho en este aparato`() = runBlocking {
        pantalla.guarda(linea(revision = 0, estado = dosRetenidos, avances = arrayOf(libera("mal", 0))))
        pantalla.contesta("mal", SyncIntentEntity.STATUS_REJECTED)
        pantalla.pieza(SyncOutbox::class.java).dismissRejected(VENUE, "mal")
        assertEquals(dosRetenidos, seVe().preparation)
    }

    // Codex plan r2 H7: acusarla sin guardar tarjeta dejaba un producto reabierto sin dónde aparecer.
    @Test fun `P1 lo que la cocina ya termino guarda su tarjeta, y si la caja lo reabre queda por preparar`() = runBlocking {
        pantalla.guarda(linea(revision = 3, estado = PreparationCounts(READY = 2)))
        val tarjeta = assertNotNull(pantalla.preparacion.recibirDeLaCaja(viaja().comanda))
        assertEquals(0, tarjeta.items.single().preparation?.unfinished) // el tablero la esconde
        pantalla.recibe(avisoDe("reabre", 3, PreparationCounts(READY = 2)).copy(action = PreparationAction.REOPEN, from = PreparationState.READY, reason = "Se cayó"))
        assertEquals(PreparationCounts(PENDING = 1, READY = 1), seVe(tarjeta).preparation)
    }

    @Test fun `la tarjeta omite lo que aqui ya se sabe quitado, y sin nada mas no hay tarjeta`() = runBlocking {
        pantalla.guarda(linea(0, 2, PreparationCounts(HELD = 1, READY = 1)))
        pantalla.guarda(linea(1, 1, PreparationCounts(PENDING = 2)).let { it.copy(base = it.base.copy(removedAt = "2026-12-21T00:00:00Z")) })
        val tarjeta = assertNotNull(pantalla.preparacion.recibirDeLaCaja(viaja(comanda.copy(items = listOf(renglon(0), renglon(1)))).comanda))
        assertEquals(listOf("oi0"), tarjeta.items.map { it.id }); assertEquals(PreparationCounts(HELD = 1, READY = 1), tarjeta.items.single().preparation)
        assertNull(pantalla.preparacion.recibirDeLaCaja(viaja(comanda.copy(items = listOf(renglon(1)))).comanda))
    }

    @Test fun `ni recibirla ni pintarla le borra a la linea la cuenta que ya le dio el SERVIDOR`() = runBlocking {
        pantalla.guarda(linea(revision = 1, estado = PreparationCounts(HELD = 1, PENDING = 1)))
        caja.guarda(linea(revision = 2, estado = PreparationCounts(PENDING = 2)))
        val tarjeta = assertNotNull(pantalla.preparacion.recibirDeLaCaja(viaja().comanda))
        assertEquals(PreparationCounts(PENDING = 2), seVe(tarjeta, conInternet = true).preparation)
        val guardada = assertNotNull(pantalla.guardada(linea(revision = 0, estado = dosRetenidos).base)).base
        assertEquals("fila0", guardada.id); assertEquals("orden", guardada.orderId); assertEquals(2, guardada.preparationRevision)
    }

    @Test fun `recibir una tardia no encola nada para el SERVIDOR ni crea otra hoja de liberar`() = runBlocking {
        caja.guarda(linea(revision = 0, estado = dosRetenidos, avances = arrayOf(libera("mio", 0))))
        pantalla.preparacion.recibirDeLaCaja(viaja().comanda)
        assertTrue(pantalla.base.syncIntentDao().pendingFifo(VENUE).isEmpty())
        assertTrue(pantalla.dao.preparationDeliveries(VENUE, "preparation:$VENUE:delivery:").isEmpty())
    }

    // MARK: - Codex código r1 #2: la caja le habla a la pantalla por un socket de verdad y la respuesta se pierde

    /** Guarda lo que llega y contesta por el ruteo real; con [contesta] apagado, la respuesta se pierde en el camino. */
    private class PorElWifi(private val aparato: Aparato) : AutoCloseable {
        @Volatile var contesta = true
        /** Lo que pasa mientras la caja espera su respuesta. */
        @Volatile var alRecibir: suspend () -> Unit = {}
        private val servidor = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val peer = LanPeer("pantalla", "127.0.0.1", servidor.localPort, kdsStations = setOf("s"), preparationVersion = 1)
        init {
            thread(isDaemon = true) {
                while (!servidor.isClosed) runCatching {
                    servidor.accept().use { socket ->
                        val linea = assertNotNull(LineaAcotada.leer(socket.getInputStream().buffered()))
                        val respuesta = runBlocking { EnrutadorLan.responder(linea, VENUE, setOf("s"), hub = null, receptor = { true },
                            preparation = { aparato.recibe(it); alRecibir(); true }) }
                        if (contesta) socket.getOutputStream().write((respuesta + "\n").toByteArray())
                    }
                }
            }
        }
        override fun close() = servidor.close()
    }

    @Test fun `P1 la pantalla que recibio un avance y se apago se entera de que lo rechazaron`() = seEnteraDelRechazo(marcanResuelta = false)

    // Codex código r2 #2: ni siquiera tenía la comanda, y el gerente descarta el rechazo antes de que vuelva.
    @Test fun `P1 se entera aunque el gerente ya haya marcado resuelto el rechazo`() = seEnteraDelRechazo(marcanResuelta = true)

    // Codex código r3 #2: la caja todavía espera la respuesta de la pantalla cuando llega el rechazo y el gerente lo descarta.
    @Test fun `P1 se entera aunque lo rechacen y lo marquen resuelto a media entrega`() = seEnteraDelRechazo(marcanResuelta = true, aMediaEntrega = true)

    private fun seEnteraDelRechazo(marcanResuelta: Boolean, aMediaEntrega: Boolean = false) = runBlocking {
        val servicio = caja.pieza(PreparationDeliveryService::class.java); val transporte = caja.pieza(TransporteLan::class.java)
        @Suppress("UNCHECKED_CAST")
        val alcanzables = TransporteLan::class.java.getDeclaredField("_peers").apply { isAccessible = true }.get(transporte) as MutableStateFlow<List<LanPeer>>
        caja.pieza(SecureStorage::class.java).apply { venueId = VENUE; userId = "mesero" }
        caja.prende(); if (!marcanResuelta) pantalla.guarda(linea(revision = 0, estado = dosRetenidos))
        caja.dao.upsert(servicio.makeJob(VENUE, "mesero", "mio", listOf(linea(revision = 0, estado = dosRetenidos).base), PreparationAction.RELEASE, 1,
            null, null, frozen = PrintConfig(), withPaper = false))
        caja.contesta("mio", SyncIntentEntity.STATUS_PENDING)
        suspend fun termino() = PreparationPeerProtocol.json.decodeFromString(PreparationDeliveryJob.serializer(),
            assertNotNull(caja.dao.get("preparation:$VENUE:delivery:mio")).json).done
        // Sin su reloj: aquí las vueltas se dan a mano.
        servicio.useScopeForTest(CoroutineScope(Job().apply { cancel() })); servicio.start(VENUE)
        PorElWifi(pantalla).use { wifi ->
            wifi.contesta = false; alcanzables.value = listOf(wifi.peer)
            suspend fun loRechazan() = caja.base.syncIntentDao().resolve("mio", SyncIntentEntity.STATUS_REJECTED, null, "Otro aparato cambió el producto", null)
            suspend fun loDescartan() = caja.pieza(SyncOutbox::class.java).dismissRejected(VENUE, "mio")
            if (aMediaEntrega) wifi.alRecibir = { loRechazan(); loDescartan() }
            servicio.pass(VENUE)
            wifi.alRecibir = {}
            if (!marcanResuelta) assertEquals(PreparationCounts(HELD = 1, PENDING = 1), seVe().preparation, "la cocina ya lo ve liberado")
            // Se apaga (o se queda sin WiFi) y, al volver internet, el SERVIDOR lo rechaza.
            alcanzables.value = emptyList()
            if (!aMediaEntrega) loRechazan()
            servicio.pass(VENUE)
            if (marcanResuelta && !aMediaEntrega) { loDescartan(); servicio.pass(VENUE) }
            assertFalse(termino(), "falta decírselo a esa pantalla")
            wifi.contesta = true; alcanzables.value = listOf(wifi.peer)
            servicio.pass(VENUE)
            if (marcanResuelta) pantalla.preparacion.recibirDeLaCaja(viaja().comanda)
            assertEquals(dosRetenidos, seVe().preparation, "la cocina ya no lo prepara")
            assertTrue(termino())
        }
    }

    private companion object { const val VENUE = "v-tardia" }
}
