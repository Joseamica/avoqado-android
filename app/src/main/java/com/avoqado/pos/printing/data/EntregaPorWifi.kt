package com.avoqado.pos.printing.data

import android.util.Log
import com.avoqado.pos.core.data.lan.ClienteDeComandas
import com.avoqado.pos.core.data.lan.KdsComanda
import com.avoqado.pos.core.data.lan.KdsLanProtocol
import com.avoqado.pos.core.data.lan.TransporteLan
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.kds.data.local.EntregaKdsPendienteEntity
import com.avoqado.pos.kds.data.local.EntregasKdsPendientesDao
import com.avoqado.pos.kds.data.local.enSuPantalla
import com.avoqado.pos.printing.routing.KitchenDeliveryPolicy
import com.avoqado.pos.printing.routing.TicketPlan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "EntregaPorWifi"
private val json = Json { ignoreUnknownKeys = true }

/** El papel que guarda esta fila (`planes` vacíos: ya no lo debe), o `null` si es ilegible. */
internal fun EntregaKdsPendienteEntity.trabajo(): TrabajoPendiente? =
    runCatching { json.decodeFromString(TrabajoPendiente.serializer(), trabajoJson) }.getOrNull()

/**
 * hz:74e85c6b:D2: su pantalla ya la recibió y la hoja que debía era de RESPALDO: esa hoja sobra, y esta fila es la prueba. Dura lo mismo que la
 * hoja (8 h, o lo que la deba la libreta: [ReplayDeEntregasKds]); nadie la borra antes, porque alguien puede estar por imprimirla. `null` = no lo es.
 */
internal fun EntregaKdsPendienteEntity.respaldoQueSobra(): TrabajoPendiente? = if (!enSuPantalla) null else trabajo()?.takeIf { t ->
    t.planes.isNotEmpty() && t.config.stations.any { it.id == stationId && KitchenDeliveryPolicy.esSoloPantalla(it) }
}

/** Una entrega por WiFi: el mensaje y, si la estación es «sólo pantalla», el trabajo de papel que sale si nadie acusa. */
data class EntregaKds(val mensaje: KdsComanda, val trabajoDeRespaldo: TrabajoPendiente?) {
    /** La llave de su fila (ronda 2, N1), o `null` si no se guarda (impresora + pantalla: sin trabajo de respaldo). */
    val entregaId: String? get() = trabajoDeRespaldo?.let { if (mensaje.preparationVersion == 1)
        mensaje.sourceKey + "|" + mensaje.items.map { item -> item.id }.sorted().joinToString(",") else entregaIdDe(mensaje.sourceKey, it.planes) }
}

/**
 * Ronda 2 (N1): UNA fila por PLAN — `<folio>|<orderItemIds del plan, ordenados, separados por coma>`. Los cursos de una
 * ronda comparten folio (`round:<llave>:<estación>`); con el folio de llave, el `REPLACE` del curso 2 pisaba la fila
 * aún sin decidir del curso 1, y si los dos papeles fallaban el curso 1 no quedaba en ningún lado.
 */
internal fun entregaIdDe(sourceKey: String, planes: List<TicketPlan>): String =
    sourceKey + "|" + planes.flatMap { p -> p.lines.flatMap { it.orderItemIds } }.sorted().joinToString(",")

/**
 * hz:74e85c6b:D2: papel y pantalla son DOS obligaciones. Decidido el papel, la fila se queda sin él (`planes` vacíos, soltada) para la
 * pantalla que todavía no la recibe. Aquí terminan la que su pantalla ya tiene (menos la prueba de [respaldoQueSobra]) y la de un solo «Listo»
 * cuya hoja SALIÓ: su marca la esconde de la cocina.
 */
internal suspend fun EntregasKdsPendientesDao.papelDecidido(fila: EntregaKdsPendienteEntity, trabajo: TrabajoPendiente, salio: Boolean) {
    if (fila.respaldoQueSobra() != null) return
    if (fila.enSuPantalla || salio && KdsLanProtocol.decodeComanda(fila.mensajeJson)?.preparationVersion != 1) {
        borrar(fila.entregaId)
    } else {
        val sinPapel = Json.encodeToString(TrabajoPendiente.serializer(), trabajo.copy(planes = emptyList()))
        soltarConTrabajo(fila.entregaId, sinPapel, System.currentTimeMillis())
    }
}

/**
 * Etapa 3 del KDS (3.5, D5/D7) — la caja le empuja las comandas a las pantallas del local: GUARDA primero (las que
 * tienen trabajo de respaldo), empuja todas en paralelo con el presupuesto del cliente (≤ 1.5 s en total) y devuelve
 * qué estaciones acusaron. Basta UN acuse por estación. Sin pantalla para una estación se re-resuelve lo conocido y se
 * espera ≤ 1 s dentro del mismo presupuesto (QA D1); sin nada conocido no se espera nada.
 *
 * Espejo de avoqado-ios: Printing/Services/EntregaPorWifi.swift.
 */
@Singleton
class EntregaPorWifi @Inject constructor(
    private val transporte: TransporteLan,
    private val dao: EntregasKdsPendientesDao,
    private val cliente: ClienteDeComandas,
    private val syncOutbox: SyncOutbox? = null,
) {
    val deviceId: String get() = transporte.deviceId

    suspend fun entregar(
        entregas: List<EntregaKds>,
        ahora: Long = System.currentTimeMillis(),
        /** Las que la ronda ya dejó en disco ([guardar]): escribirlas otra vez reviviría la que una cancelación acaba de borrar. */
        yaGuardadas: Set<String> = emptySet(),
    ): Set<String> {
        guardar(entregas.filterNot { it.entregaId in yaGuardadas }, ahora)
        val acusadas = coroutineScope {
            entregas.map { e -> async { if (empujar(e.mensaje)) e.mensaje.stationId else null } }.awaitAll()
        }.filterNotNull().toSet()
        // D11: por ESTACIÓN — 3 seguidas sin acuse y la banda de la caja lo dice fijo; el primer acuse lo limpia.
        transporte.racha.registrar(entregas.map { it.mensaje.stationId }.toSet(), acusadas)
        for (e in entregas) if (e.mensaje.stationId in acusadas) borrar(e)
        Log.d(TAG, "📡 Empujadas ${entregas.size} · acusaron $acusadas")
        return acusadas
    }

    /**
     * 🔴 ANTES de tocar la red (`todo-funciona-sin-red.md`, pregunta 2): si el proceso muere después, al abrir se reintenta
     * o sale en papel. Sólo las que llevan trabajo de respaldo. [entregar] lo hace solo; una ronda con cursos lo hace para
     * TODOS antes del primer empuje (revisión final, I3). Guardar la misma entrega otra vez la refresca (`REPLACE`).
     *
     * @return los `entregaId` que de verdad quedaron en disco.
     */
    suspend fun guardar(entregas: List<EntregaKds>, ahora: Long = System.currentTimeMillis()): Set<String> {
        val enDisco = mutableSetOf<String>()
        for (e in entregas) {
            val trabajo = e.trabajoDeRespaldo ?: continue
            // hz:74e85c6b:D2 (Codex código r1 #3, r2 #5): su despacho sigue vivo cuando alguien descarta la ronda que el SERVIDOR rechazó.
            if (syncOutbox?.seDioPorResuelta(e.mensaje.sourceKey) == true) continue
            val id = requireNotNull(e.entregaId)
            sinTumbar("No se pudo guardar la entrega ${e.mensaje.sourceKey}") {
                dao.guardar(
                    EntregaKdsPendienteEntity(
                        entregaId = id,
                        sourceKey = e.mensaje.sourceKey, venueId = e.mensaje.venueId, stationId = e.mensaje.stationId,
                        mensajeJson = KdsLanProtocol.encode(e.mensaje),
                        trabajoJson = json.encodeToString(TrabajoPendiente.serializer(), trabajo),
                        creadaEnMillis = ahora,
                    ),
                )
                // Y otra vez DESPUÉS de escribir: la pudieron descartar en medio. Lo que se descarte de aquí en adelante la encuentra y la borra.
                if (syncOutbox?.seDioPorResuelta(e.mensaje.sourceKey) == true) dao.borrarDeLaRonda(e.mensaje.venueId, e.mensaje.sourceKey) else enDisco += id
            }
        }
        return enDisco
    }

    /**
     * Todas las pantallas de la estación en paralelo; basta UN acuse. En vivo: la que no llega aquí la ofrece después [PantallasAlDia].
     *
     * QA D1 (29-sep): sin pantalla para la estación se le pide al transporte re-resolver lo conocido — NSD no avisa cuando
     * una pantalla ya vista entra a su Tablero. Se espera a lo más [ESPERA_AL_REFRESCAR_MS] y SÓLO si hay algo conocido; lo
     * esperado sale del presupuesto del envío, así que el total sigue en ≤ 1.5 s.
     */
    suspend fun empujar(mensaje: KdsComanda): Boolean {
        val inicio = System.nanoTime()
        var pantallas = transporte.pantallasDe(mensaje.stationId)
        if (pantallas.isEmpty() && transporte.refrescarPeers()) {
            withTimeoutOrNull(ESPERA_AL_REFRESCAR_MS) { transporte.peers.first { peers -> peers.any { mensaje.stationId in it.kdsStations } } }
            pantallas = transporte.pantallasDe(mensaje.stationId)
        }
        if (pantallas.isEmpty()) return false
        // Al menos 1 ms (M4): un plazo ≤ 0 no es «ya no queda», y `soTimeout = 0` es infinito.
        val presupuesto = (ClienteDeComandas.PRESUPUESTO_MS - (System.nanoTime() - inicio) / 1_000_000).coerceAtLeast(1)
        return coroutineScope { pantallas.map { p -> async { cliente.entregar(p, mensaje, presupuesto) } }.awaitAll() }.any { it }
    }

    /** Las filas de un solo «Listo» cuya hoja ya salió en ESTE despacho: se borran (las de por producto, [quitarPapel]). */
    suspend fun cerrar(entregas: List<EntregaKds>) {
        for (e in entregas) borrar(e)
    }

    /**
     * Ronda 2 (N2): el despacho vivo terminó y el papel de estas NO salió — se quedan, SOLTADAS con su hora. El reloj de
     * [ReplayDeEntregasKds] las toma en su siguiente tic, sin esperar a que se reabra la app.
     */
    suspend fun soltar(entregas: List<EntregaKds>, ahora: Long = System.currentTimeMillis()) {
        for (e in entregas) {
            val id = e.entregaId ?: continue
            sinTumbar("No se pudo soltar la entrega $id") { dao.soltar(id, ahora) }
        }
    }

    private suspend fun borrar(e: EntregaKds) {
        val id = e.entregaId ?: return // sin trabajo de respaldo nunca se guardó
        sinTumbar("No se pudo borrar la entrega $id") { dao.borrar(id) }
    }

    /**
     * Ronda 1 (I2): el papel de respaldo que sale DESPUÉS del despacho («Volver a imprimir», el reloj de la libreta, el
     * replay) cierra SU fila ([papelDecidido]). El trabajo no lleva el folio, así que se reconoce por venue + orden + plan EXACTO: dos
     * rondas de la misma mesa comparten orden y estación pero no renglones, y no se confunden.
     *
     * @return las filas de ese papel, como estaban. También la que la base no dejó cerrar: su hoja ya salió (hz:nube0000:na45839e).
     */
    suspend fun cerrarPorPapel(venueId: String, orderNumber: String, planes: List<TicketPlan>): List<EntregaKdsPendienteEntity> {
        val suyas = mutableListOf<EntregaKdsPendienteEntity>()
        if (planes.isEmpty()) return suyas
        sinTumbar("No se pudieron cerrar las entregas del papel de $orderNumber") {
            for (fila in dao.delVenue(venueId)) {
                val trabajo = fila.trabajo() ?: continue
                if (trabajo.orderNumber == orderNumber && trabajo.planes.isNotEmpty() && trabajo.planes.all { it in planes }) {
                    suyas += fila
                    dao.papelDecidido(fila, trabajo, salio = true)
                }
            }
        }
        return suyas
    }

    /**
     * D28: la hoja de una estación con impresora propia ya SALIÓ (la libreta, «Volver a imprimir») o una persona la cantó
     * («Ya la canté»): sus filas pendientes se quedan SIN papel (`planes` vacíos; su hora de creación no cambia), sólo para
     * entregarle la tarjeta a la pantalla. Hasta entonces la fila conserva su papel, que rescata la hoja si la libreta no llega a
     * imprimirla. Una fila pierde su papel sólo si TODOS sus renglones están entre los que salieron en su estación.
     * hz:74e85c6b:D2: lo mismo al salir en vivo una de por producto, y cuando su estación no tiene en qué imprimirla.
     *
     * Se anota también en memoria ([papelYaSalio]) ANTES de escribir: cubre al replay que leyó la fila antes de este cambio y a
     * una escritura que falla. Sólo las últimas [TOPE_DE_PAPELES] (sale la más vieja); si la app muere sin que la base se
     * escribiera, al abrir sale UNA vez más (duplicado, nunca pérdida).
     *
     * @return `true` si la base TROPEZÓ (no dejó leer o escribir): nab17320, «Ya la canté» reintenta y sigue cubriendo esas filas
     *   en memoria. Al revés de lo natural a propósito: los dobles relajados de las pruebas devuelven `false` = «cerró».
     */
    suspend fun quitarPapel(venueId: String, orderNumber: String, salieron: List<TicketPlan>): Boolean {
        val papel = PapelQueSalio(
            venueId, orderNumber,
            salieron.filter { it.stationId != null }.groupBy { it.stationId!! }
                .mapValues { (_, planes) -> planes.flatMap { p -> p.lines.flatMap { it.orderItemIds } }.toSet() },
        )
        if (papel.porEstacion.isEmpty()) return false
        var hecho = false
        sinTumbar("No se pudo quitar el papel de las entregas de $orderNumber") {
            for (fila in dao.delVenue(venueId)) {
                val trabajo = fila.trabajo() ?: continue
                if (!papel.cubre(trabajo)) continue
                anotar(papel)
                dao.papelDecidido(fila, trabajo, salio = false)
            }
            hecho = true
        }
        if (!hecho) anotar(papel) // la base no dejó leer: no se sabe qué filas, la memoria las cubre
        return !hecho
    }

    /** hz:ffa5d034:D2: ¿este papel tiene además la fila de su entrega, que su pantalla aún no recibe? Si la base no deja leer, no se sabe: `false`. */
    suspend fun tieneFila(venueId: String, orderNumber: String, plan: TicketPlan): Boolean {
        var hay = false
        sinTumbar("No se pudieron leer las entregas de $orderNumber") {
            hay = dao.delVenue(venueId).any { fila ->
                val trabajo = if (fila.enSuPantalla) null else fila.trabajo()
                trabajo?.orderNumber == orderNumber && plan in trabajo.planes
            }
        }
        return hay
    }

    /**
     * hz:74e85c6b:D2: ¿la pantalla de esta hoja de RESPALDO ya recibió TODOS sus renglones? Entonces la hoja sobra. `null` = la base no deja
     * leer: no se sabe. Quién pregunta y cuándo: [ReintentoDeComanda.insistir].
     */
    suspend fun yaEnSuPantalla(venueId: String, orderNumber: String, plan: TicketPlan): Boolean? {
        val estacion = plan.stationId ?: return false
        var recibidos: Set<String>? = null
        sinTumbar("No se pudo leer qué tiene ya la pantalla de $orderNumber") {
            recibidos = dao.enLaPantallaDe(venueId, estacion).mapNotNull { it.respaldoQueSobra() }
                .filter { it.orderNumber == orderNumber }.flatMap { it.planes }.flatMap { p -> p.lines.flatMap { it.orderItemIds } }.toSet()
        }
        val ids = plan.lines.flatMap { it.orderItemIds }
        return recibidos?.let { ids.isNotEmpty() && it.containsAll(ids) }
    }

    /**
     * hz:74e85c6b:D2: sin en qué imprimir este papel, ¿su pantalla lo recibe sola en cuanto la prendan? Si su copia está guardada y cabe por el
     * WiFi (Codex código r1 #9: una venta enorme de un solo «Listo» no se parte y no llegaría nunca). Si no se sabe, no se promete: `false`.
     */
    suspend fun leLlegaSola(venueId: String, orderNumber: String, plan: TicketPlan): Boolean {
        var llega = false
        sinTumbar("No se pudieron leer las entregas de $orderNumber") {
            llega = dao.delVenue(venueId).any { fila ->
                val trabajo = if (fila.enSuPantalla) null else fila.trabajo()
                trabajo?.orderNumber == orderNumber && plan in trabajo.planes &&
                    KdsLanProtocol.decodeComanda(fila.mensajeJson)?.let { KdsLanProtocol.partesQueCaben(it).all(KdsLanProtocol::cabe) } == true
            }
        }
        return llega
    }

    /**
     * hz:74e85c6b:D2: lo que su pantalla todavía no recibe, como lo nombra el aviso (folio y estación), deba papel o no. `null` = la base no
     * dejó leer: no se sabe.
     */
    suspend fun esperanSuPantalla(venueId: String): Set<Pair<String, String>>? {
        var esperan: Set<Pair<String, String>>? = null
        sinTumbar("No se pudo leer qué espera a su pantalla") {
            esperan = dao.delVenue(venueId).filterNot { it.enSuPantalla }.mapNotNull { fila ->
                val trabajo = fila.trabajo()
                trabajo?.config?.stations?.firstOrNull { it.id == fila.stationId }?.let { trabajo.orderNumber to it.name }
            }.toSet()
        }
        return esperan
    }

    /** D28: ¿la hoja de este trabajo ya salió (o se cantó) en este proceso? El replay lo trata como fila sin papel. */
    fun papelYaSalio(trabajo: TrabajoPendiente): Boolean = synchronized(papelesQueSalieron) { papelesQueSalieron.any { it.cubre(trabajo) } }

    /** En orden de llegada; con el tope lleno sale la más vieja (la fila de una comanda de hace horas ya se decidió). */
    private val papelesQueSalieron = LinkedHashSet<PapelQueSalio>()

    private fun anotar(papel: PapelQueSalio) {
        synchronized(papelesQueSalieron) {
            papelesQueSalieron.remove(papel)
            papelesQueSalieron.add(papel)
            while (papelesQueSalieron.size > TOPE_DE_PAPELES) papelesQueSalieron.remove(papelesQueSalieron.first())
        }
    }

    /** Lo que salió de una orden, por estación (sus `orderItemIds`). */
    private data class PapelQueSalio(val venueId: String, val orderNumber: String, val porEstacion: Map<String, Set<String>>) {
        fun cubre(t: TrabajoPendiente): Boolean = t.venueId == venueId && t.orderNumber == orderNumber && t.planes.isNotEmpty() &&
            t.planes.all { p ->
                val ids = p.stationId?.let(porEstacion::get) ?: return@all false
                p.lines.all { l -> l.orderItemIds.all { it in ids } }
            }
    }

    /** M6 de la revisión: `runCatching` se tragaba la cancelación de las llamadas suspendidas a la base. */
    private inline fun sinTumbar(que: String, bloque: () -> Unit) {
        try {
            bloque()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "$que: ${e.message}")
        }
    }

    companion object {
        /** Lo más que la venta en vivo espera a que un re-resolve traiga la pantalla: deja ≥ 0.5 s para el envío (D5). */
        const val ESPERA_AL_REFRESCAR_MS = 1_000L

        /** D28 (Codex código r2 #7): lo más que guarda la memoria de [papelYaSalio]. */
        const val TOPE_DE_PAPELES = 500
    }
}
