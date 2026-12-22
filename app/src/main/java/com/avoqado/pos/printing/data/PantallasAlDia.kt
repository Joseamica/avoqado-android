package com.avoqado.pos.printing.data

import android.util.Log
import com.avoqado.pos.core.data.lan.ClienteDeComandas
import com.avoqado.pos.core.data.lan.KdsComanda
import com.avoqado.pos.core.data.lan.KdsLanProtocol
import com.avoqado.pos.core.data.lan.LanPeer
import com.avoqado.pos.core.data.lan.RespuestaDePantalla
import com.avoqado.pos.core.data.lan.TransporteLan
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.kds.data.KitchenPreparationRepository
import com.avoqado.pos.kds.data.PreparationDeliveryService
import com.avoqado.pos.kds.data.local.EntregaKdsPendienteEntity
import com.avoqado.pos.kds.data.local.EntregasKdsPendientesDao
import com.avoqado.pos.kds.data.local.FilaPorEntregar
import com.avoqado.pos.kds.data.local.enSuPantalla
import com.avoqado.pos.kds.domain.PreparationPeerProgress
import com.avoqado.pos.kds.domain.PreparationPeerProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "PantallasAlDia"

/**
 * hz:74e85c6b:D2 — la pantalla de cocina que se prende tarde se pone al día sola, sin internet: la caja le ofrece por el WiFi del local lo
 * que no recibió, de lo más viejo a lo más nuevo, hasta 8 h. El papel es otra obligación y la lleva [ReplayDeEntregasKds], que es también
 * quien da los tics.
 *
 * Se manda lo que HOY sabe la caja: con su hora, con lo que otros aparatos ya avanzaron y sin lo cancelado. Lo que no se manda se queda en
 * disco y se vuelve a revisar en cada pasada (una cancelación hecha sin red todavía puede acabar rechazada).
 */
@Singleton
class PantallasAlDia @Inject constructor(
    private val dao: EntregasKdsPendientesDao,
    private val transporte: TransporteLan,
    private val cliente: ClienteDeComandas,
    private val preparacion: KitchenPreparationRepository,
    private val avances: PreparationDeliveryService,
    private val syncOutbox: SyncOutbox,
    private val secureStorage: SecureStorage,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** Reloj monotónico de [TOPE_MS]; las pruebas lo adelantan. */
    internal var nanoTime: () -> Long = System::nanoTime

    /** Por estación, la última que se ofreció: la siguiente pasada empieza en la que sigue y ninguna estorba a las demás. */
    private val ultima = ConcurrentHashMap<String, String>()

    /**
     * UNA pasada. [arranqueDelProceso]: la fila de este proceso que nadie ha soltado es de un despacho en curso y la manda él.
     * [esperarMs]: lo que se espera a que aparezca la pantalla de una estación que no la tiene (el papel va después).
     */
    suspend fun pasada(venueId: String, arranqueDelProceso: Long, esperarMs: Long = 0L, ahora: Long = System.currentTimeMillis()) {
        val porEstacion = dao.porEntregar(venueId)
            .filter { ahora - it.creadaEnMillis <= ReplayDeEntregasKds.VIGENCIA_MS && (it.creadaEnMillis < arranqueDelProceso || it.soltadaEnMillis != null) }
            .groupBy { it.stationId }
        if (porEstacion.isEmpty()) return
        buscarPantallas(porEstacion.keys, esperarMs)
        val conPantalla = porEstacion.filterKeys { transporte.pantallasDe(it).isNotEmpty() }
        if (conPantalla.isEmpty()) return
        avances.wake(venueId) // lo que ESTA caja liberó mientras la pantalla no estaba, sin esperar su reloj de 30 s
        val fin = nanoTime() + TOPE_MS * 1_000_000
        coroutineScope { conPantalla.forEach { (estacion, filas) -> launch { ofrecerLasDe(estacion, filas, venueId, ahora, fin) } } }
    }

    /** QA D1: NSD no avisa que una pantalla ya conocida abrió su Tablero. Si a una estación le falta la suya se vuelve a preguntar, una vez. */
    private suspend fun buscarPantallas(estaciones: Set<String>, esperarMs: Long) {
        fun falta() = estaciones.any { transporte.pantallasDe(it).isEmpty() }
        if (!falta()) return
        transporte.refrescarPeers()
        if (esperarMs > 0) withTimeoutOrNull(esperarMs) { transporte.peers.first { !falta() } }
    }

    /** Un silencio termina con la estación (apagada, o se cayó el WiFi): las demás esperarían lo mismo una por una. Un «no» es sólo de ésa. */
    private suspend fun ofrecerLasDe(estacion: String, filas: List<FilaPorEntregar>, venueId: String, ahora: Long, fin: Long) {
        val sigue = filas.indexOfFirst { it.entregaId == ultima[estacion] } + 1
        for (fila in filas.drop(sigue) + filas.take(sigue)) {
            if (nanoTime() > fin) return
            ultima[estacion] = fila.entregaId
            val respuesta = try {
                ofrecer(fila.entregaId, venueId, ahora)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "La entrega ${fila.entregaId} tropezó: ${e.message} — la siguiente pasada la vuelve a intentar")
                null
            }
            if (respuesta == RespuestaDePantalla.SILENCIO) return
        }
    }

    /** @return lo que contestó su pantalla (basta UN acuse), o `null` si no hay nada que mandarle. */
    private suspend fun ofrecer(entregaId: String, venueId: String, ahora: Long): RespuestaDePantalla? {
        val guardada = porEntregar(entregaId, venueId)?.let { KdsLanProtocol.decodeComanda(it.mensajeJson) } ?: return null // ilegible: la borra el papel
        if (!syncOutbox.sigueEnPie(venueId, guardada)) return null
        val tardia = preparacion.paraPantalla(guardada) ?: return null
        // Armarla tarda: en ese rato pudieron descartar su ronda (se borran sus copias) o cambiar de sucursal.
        val fila = porEntregar(entregaId, venueId) ?: return null
        val partes = KdsLanProtocol.partesQueCaben(tardia.comanda.copy(haceMillis = (ahora - fila.creadaEnMillis).coerceAtLeast(0)))
        val respuestas = coroutineScope {
            transporte.pantallasDe(fila.stationId).map { peer -> async { mandar(peer, tardia.avancesDeOtros, partes) } }.awaitAll()
        }
        return when {
            RespuestaDePantalla.ACUSE in respuestas -> RespuestaDePantalla.ACUSE.also { recibida(fila) }
            RespuestaDePantalla.RECHAZO in respuestas -> RespuestaDePantalla.RECHAZO
            else -> RespuestaDePantalla.SILENCIO
        }
    }

    private suspend fun porEntregar(entregaId: String, venueId: String): EntregaKdsPendienteEntity? =
        if (secureStorage.venueId != venueId) null else dao.porId(entregaId)?.takeUnless { it.enSuPantalla }

    /** Primero los avances de otros aparatos y después su comanda, por partes si no cabe: la siguiente sólo con el sí de la anterior. */
    private suspend fun mandar(peer: LanPeer, avancesDeOtros: List<PreparationPeerProgress>, partes: List<KdsComanda>): RespuestaDePantalla {
        for (avance in avancesDeOtros) {
            // Un «no» a un avance no la detiene (el SERVIDOR lo concilia al volver la red); el silencio sí.
            cliente.enviar(peer, PreparationPeerProtocol.json.encodeToString(PreparationPeerProgress.serializer(), avance)) ?: return RespuestaDePantalla.SILENCIO
        }
        for (parte in partes) {
            val respuesta = cliente.ofrecer(peer, parte)
            if (respuesta != RespuestaDePantalla.ACUSE) return respuesta
        }
        return RespuestaDePantalla.ACUSE
    }

    /**
     * UNA escritura. Si todavía debía su hoja, la fila se queda como prueba de que la de respaldo ya no hace falta
     * ([EntregaPorWifi.planesEnSuPantalla]). Si la app muere antes, se vuelve a ofrecer y la pantalla la une por folio: inofensivo.
     */
    private suspend fun recibida(fila: EntregaKdsPendienteEntity) {
        val debeHoja = runCatching { json.decodeFromString(TrabajoPendiente.serializer(), fila.trabajoJson) }.getOrNull()?.planes?.isNotEmpty() == true
        if (debeHoja) dao.yaEnSuPantalla(fila.entregaId) else dao.borrar(fila.entregaId)
        Log.i(TAG, "📡 ${fila.entregaId} llegó tarde a su pantalla")
        transporte.racha.registrar(setOf(fila.stationId), setOf(fila.stationId)) // sólo el acuse: un silencio de aquí no cuenta como falla
    }

    private companion object {
        /** El papel va después, en el mismo tic: pasado esto no se empieza otra. */
        const val TOPE_MS = 8_000L
    }
}
