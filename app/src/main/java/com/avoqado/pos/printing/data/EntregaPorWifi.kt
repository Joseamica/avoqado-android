package com.avoqado.pos.printing.data

import android.util.Log
import com.avoqado.pos.core.data.lan.ClienteDeComandas
import com.avoqado.pos.core.data.lan.KdsComanda
import com.avoqado.pos.core.data.lan.KdsLanProtocol
import com.avoqado.pos.core.data.lan.TransporteLan
import com.avoqado.pos.kds.data.local.EntregaKdsPendienteEntity
import com.avoqado.pos.kds.data.local.EntregasKdsPendientesDao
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
) {
    private val json = Json { ignoreUnknownKeys = true }

    val deviceId: String get() = transporte.deviceId

    suspend fun entregar(entregas: List<EntregaKds>, ahora: Long = System.currentTimeMillis()): Set<String> {
        guardar(entregas, ahora)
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
     */
    suspend fun guardar(entregas: List<EntregaKds>, ahora: Long = System.currentTimeMillis()) {
        for (e in entregas) {
            val trabajo = e.trabajoDeRespaldo ?: continue
            sinTumbar("No se pudo guardar la entrega ${e.mensaje.sourceKey}") {
                dao.guardar(
                    EntregaKdsPendienteEntity(
                        entregaId = requireNotNull(e.entregaId),
                        sourceKey = e.mensaje.sourceKey, venueId = e.mensaje.venueId, stationId = e.mensaje.stationId,
                        mensajeJson = KdsLanProtocol.encode(e.mensaje),
                        trabajoJson = json.encodeToString(TrabajoPendiente.serializer(), trabajo),
                        creadaEnMillis = ahora,
                    ),
                )
            }
        }
    }

    /**
     * Todas las pantallas de la estación en paralelo; basta UN acuse. [esperarPantallasMs] > 0 (replay al abrir la app:
     * el descubrimiento tarda unos segundos) espera a que aparezca alguna antes de rendirse.
     *
     * QA D1 (29-sep): sin pantalla para la estación se le pide al transporte re-resolver lo conocido — NSD no avisa cuando
     * una pantalla ya vista entra a su Tablero. En vivo (sin espera pedida) se espera a lo más [ESPERA_AL_REFRESCAR_MS] y
     * SÓLO si hay algo conocido; lo esperado sale del presupuesto del envío, así que el total sigue en ≤ 1.5 s.
     */
    suspend fun empujar(mensaje: KdsComanda, esperarPantallasMs: Long = 0L): Boolean {
        val inicio = System.nanoTime()
        var pantallas = transporte.pantallasDe(mensaje.stationId)
        if (pantallas.isEmpty()) {
            val hayAQuienPreguntar = transporte.refrescarPeers()
            val espera = if (esperarPantallasMs > 0) esperarPantallasMs else if (hayAQuienPreguntar) ESPERA_AL_REFRESCAR_MS else 0L
            if (espera > 0) {
                withTimeoutOrNull(espera) { transporte.peers.first { peers -> peers.any { mensaje.stationId in it.kdsStations } } }
                pantallas = transporte.pantallasDe(mensaje.stationId)
            }
        }
        if (pantallas.isEmpty()) return false
        val presupuesto = if (esperarPantallasMs > 0) {
            ClienteDeComandas.PRESUPUESTO_MS
        } else {
            // Al menos 1 ms (M4): un plazo ≤ 0 no es «ya no queda», y `soTimeout = 0` es infinito.
            (ClienteDeComandas.PRESUPUESTO_MS - (System.nanoTime() - inicio) / 1_000_000).coerceAtLeast(1)
        }
        return coroutineScope { pantallas.map { p -> async { cliente.entregar(p, mensaje, presupuesto) } }.awaitAll() }.any { it }
    }

    /**
     * Las filas de ESTE despacho ya se decidieron (el papel salió, o se decidió que no hacía falta): se borran. La de una comanda con
     * preparación por producto se queda SIN papel y soltada, como la de la libreta ([quitarPapel]): su pantalla la prepara renglón por
     * renglón y, si estaba apagada y la prenden sin internet, el replay se la entrega (hz:811aac9b:D1). Sólo [conservarPreparacion]
     * (la venta se mandó sin red): con red el SERVIDOR ya la tiene y la pantalla la toma de ahí; guardarla además podía revivirle una
     * comanda que el servidor ya cerró (Codex r1 #2).
     */
    suspend fun cerrar(entregas: List<EntregaKds>, conservarPreparacion: Boolean = false) {
        for (e in entregas) {
            val trabajo = e.trabajoDeRespaldo
            if (!conservarPreparacion || e.mensaje.preparationVersion != 1 || trabajo == null) {
                borrar(e)
                continue
            }
            val id = requireNotNull(e.entregaId)
            sinTumbar("No se pudo quitar el papel de la entrega $id") { dao.soltarConTrabajo(id, sinPapel(trabajo), System.currentTimeMillis()) }
        }
    }

    /** El trabajo de una fila que ya no lleva papel: sólo queda para la pantalla. */
    internal fun sinPapel(trabajo: TrabajoPendiente): String =
        json.encodeToString(TrabajoPendiente.serializer(), trabajo.copy(planes = emptyList()))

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
     * replay) cierra SU fila. El trabajo no lleva el folio, así que se reconoce por venue + orden + plan EXACTO: dos rondas
     * de la misma mesa comparten orden y estación pero no renglones, y no se confunden.
     */
    /**
     * @return `true` si la base TROPEZÓ (no dejó leer o borrar): nab17320, «Ya la canté» reintenta y sigue cubriendo esas filas
     *   en memoria. Al revés de lo natural a propósito: los dobles relajados de las pruebas devuelven `false` = «cerró».
     */
    suspend fun cerrarPorPapel(
        venueId: String,
        orderNumber: String,
        planes: List<TicketPlan>,
        /** `false` = algo de la comanda se canceló mientras esperaba: su tarjeta guardada lo traería; se borra (Codex r2 #2). */
        conservarPreparacion: Boolean = true,
    ): Boolean {
        if (planes.isEmpty()) return false
        var cerrado = false
        sinTumbar("No se pudieron cerrar las entregas del papel de $orderNumber") {
            for (fila in dao.delVenue(venueId)) {
                val trabajo = runCatching { json.decodeFromString(TrabajoPendiente.serializer(), fila.trabajoJson) }.getOrNull() ?: continue
                if (trabajo.orderNumber == orderNumber && trabajo.planes.isNotEmpty() && trabajo.planes.all { it in planes }) {
                    // hz:811aac9b:D1: la de preparación por producto se queda sin papel para su pantalla, como en [cerrar].
                    if (conservarPreparacion && KdsLanProtocol.decodeComanda(fila.mensajeJson)?.preparationVersion == 1) {
                        dao.soltarConTrabajo(fila.entregaId, sinPapel(trabajo), System.currentTimeMillis())
                    } else {
                        dao.borrar(fila.entregaId)
                    }
                }
            }
            cerrado = true
        }
        return !cerrado
    }

    /**
     * D28: la hoja de una estación con impresora propia ya SALIÓ (la libreta, «Volver a imprimir») o una persona la cantó
     * («Ya la canté»): sus filas pendientes se quedan SIN papel (`planes` vacíos; su hora de creación no cambia), sólo para
     * entregarle la tarjeta a la pantalla. Hasta entonces la fila conserva su papel, que rescata la hoja si la libreta no llega a
     * imprimirla. Una fila pierde su papel sólo si TODOS sus renglones están entre los que salieron en su estación.
     *
     * Se anota también en memoria ([papelYaSalio]) ANTES de escribir: cubre al replay que leyó la fila antes de este cambio y a
     * una escritura que falla. Sólo las últimas [TOPE_DE_PAPELES] (sale la más vieja); si la app muere sin que la base se
     * escribiera, al abrir sale UNA vez más (duplicado, nunca pérdida).
     *
     * @return `true` si la base tropezó, como [cerrarPorPapel].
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
                val trabajo = runCatching { json.decodeFromString(TrabajoPendiente.serializer(), fila.trabajoJson) }.getOrNull() ?: continue
                if (!papel.cubre(trabajo)) continue
                anotar(papel)
                dao.soltarConTrabajo(fila.entregaId, sinPapel(trabajo), System.currentTimeMillis())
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
                val trabajo = runCatching { json.decodeFromString(TrabajoPendiente.serializer(), fila.trabajoJson) }.getOrNull()
                trabajo?.orderNumber == orderNumber && plan in trabajo.planes
            }
        }
        return hay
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
