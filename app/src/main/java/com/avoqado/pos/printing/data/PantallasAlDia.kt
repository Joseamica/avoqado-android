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
import com.avoqado.pos.core.domain.printing.notaParaCocina
import com.avoqado.pos.kds.data.ComandaTardia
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
    /** hz:15ec4b14:D25: la nota de ahora. Hilt SIEMPRE lo inyecta; sin él (pruebas), la comanda llega con la que traía. */
    private val cuentas: com.avoqado.pos.tables.data.TableServiceRepository? = null,
) {
    /** Reloj monotónico de [TOPE_MS]; las pruebas lo adelantan. */
    internal var nanoTime: () -> Long = System::nanoTime

    /** Por estación, la última que se ofreció: la siguiente pasada empieza en la que sigue y ninguna estorba a las demás. */
    private val ultima = ConcurrentHashMap<String, String>()

    /**
     * UNA pasada. La fila de este proceso ([arranqueDelProceso]) que nadie ha soltado se la está mandando su despacho; pasados [EN_VIVO_MS] ya
     * no: sólo insiste con el papel, hasta un minuto, y la pantalla no tiene por qué esperarlo (Codex código r1 #6).
     */
    suspend fun pasada(venueId: String, arranqueDelProceso: Long, ahora: Long = System.currentTimeMillis()) {
        val porEstacion = dao.porEntregar(venueId).filter {
            val edad = ahora - it.creadaEnMillis
            edad <= ReplayDeEntregasKds.VIGENCIA_MS && (it.creadaEnMillis < arranqueDelProceso || it.soltadaEnMillis != null || edad !in 0 until EN_VIVO_MS)
        }.groupBy { it.stationId }
        if (porEstacion.isEmpty()) return
        buscarPantallas(porEstacion.keys)
        val conPantalla = porEstacion.filterKeys { transporte.pantallasDe(it).isNotEmpty() }
        if (conPantalla.isEmpty()) return
        avances.wake(venueId) // lo que ESTA caja liberó mientras la pantalla no estaba, sin esperar su reloj de 30 s
        val fin = nanoTime() + TOPE_MS * 1_000_000
        coroutineScope { conPantalla.forEach { (estacion, filas) -> launch { ofrecerLasDe(estacion, filas, venueId, ahora, fin) } } }
    }

    /**
     * QA D1: NSD no avisa que una pantalla ya conocida abrió su Tablero. Si a una estación le falta la suya se vuelve a preguntar, una vez,
     * y se espera a que conteste: lo suyo sale en esta pasada y no en la que sigue (medido: 22 s con la cocina viendo su Tablero vacío).
     */
    private suspend fun buscarPantallas(estaciones: Set<String>) {
        fun falta() = estaciones.any { transporte.pantallasDe(it).isEmpty() }
        if (!falta()) return
        transporte.refrescarPeers()
        withTimeoutOrNull(ESPERA_MS) { transporte.peers.first { !falta() } }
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
        val tardia = preparacion.paraPantalla(guardada)?.conLaNotaDeHoy(entregaId, venueId) ?: return null
        // Armarla tarda: en ese rato pudieron descartar su ronda (se borran sus copias) o cambiar de sucursal.
        val fila = porEntregar(entregaId, venueId) ?: return null
        val partes = KdsLanProtocol.partesQueCaben(tardia.comanda.copy(haceMillis = (ahora - fila.creadaEnMillis).coerceAtLeast(0)))
        if (!partes.all(KdsLanProtocol::cabe)) { // nunca va a llegar, y su silencio detendría a las que siguen
            Log.w(TAG, "$entregaId no cabe por el WiFi: no se le ofrece a su pantalla")
            return null
        }
        val respuestas = coroutineScope {
            transporte.pantallasDe(fila.stationId).map { peer -> async { entregar(peer, tardia.avancesDeOtros, partes) } }.awaitAll()
        }
        return when {
            RespuestaDePantalla.ACUSE in respuestas -> RespuestaDePantalla.ACUSE.also { recibida(fila) }
            RespuestaDePantalla.RECHAZO in respuestas -> RespuestaDePantalla.RECHAZO
            else -> RespuestaDePantalla.SILENCIO
        }
    }

    /**
     * hz:15ec4b14:D25 (Codex, código r1): la guardada trae la nota de cuando se mandó. La de una estación con impresora propia y un solo «Listo» no
     * guarda su cuenta y llega con aquélla: su impresora ya sacó «CAMBIÓ LA NOTA».
     */
    private suspend fun ComandaTardia.conLaNotaDeHoy(entregaId: String, venueId: String): ComandaTardia {
        val cuenta = porEntregar(entregaId, venueId)?.trabajo()?.cuenta ?: return this
        val hoy = cuentas?.notaDeHoy(venueId, cuenta) ?: return this
        return copy(comanda = comanda.copy(notaDeLaCuenta = notaParaCocina(hoy.texto)))
    }

    private suspend fun porEntregar(entregaId: String, venueId: String): EntregaKdsPendienteEntity? =
        if (secureStorage.venueId != venueId) null else dao.porId(entregaId)?.takeUnless { it.enSuPantalla }

    /** Primero los avances de otros aparatos y después su comanda, por partes si no cabe: la siguiente sólo con el sí de la anterior. */
    private suspend fun entregar(peer: LanPeer, avancesDeOtros: List<PreparationPeerProgress>, partes: List<KdsComanda>): RespuestaDePantalla {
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
     * Si todavía debía su hoja, la fila se queda como prueba de que la de respaldo ya no hace falta ([EntregaPorWifi.yaEnSuPantalla]). Si mientras
     * contestaba descartaron su ronda, la copia ya no está: vuelve sólo la prueba (Codex código r4 #1). Si la app muere antes de anotarlo, se
     * vuelve a ofrecer y la pantalla la une por folio: inofensivo.
     */
    private suspend fun recibida(fila: EntregaKdsPendienteEntity) {
        val prueba = fila.copy(mensajeJson = "")
        when {
            fila.trabajo()?.planes.isNullOrEmpty() -> dao.borrar(fila.entregaId)
            dao.yaEnSuPantalla(fila.entregaId) > 0 -> Unit
            prueba.respaldoQueSobra() != null -> dao.guardar(prueba)
        }
        Log.i(TAG, "📡 ${fila.entregaId} llegó tarde a su pantalla")
        transporte.racha.registrar(setOf(fila.stationId), setOf(fila.stationId)) // sólo el acuse: un silencio de aquí no cuenta como falla
    }

    private companion object {
        /** Pasado esto no se empieza otra: siguen en el próximo tic. */
        const val TOPE_MS = 8_000L
        /** Más que el empuje en vivo (1.5 s) y el primer intento de papel: antes de esto saldría «Llegó tarde» en una que va llegando. */
        const val EN_VIVO_MS = 15_000L
        /** El descubrimiento mDNS contesta en un par de segundos. */
        const val ESPERA_MS = 3_000L
    }
}
