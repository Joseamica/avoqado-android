package com.avoqado.pos.printing.routing

import android.util.Log
import com.avoqado.pos.core.data.network.ApiService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * PRINT_STATIONS — in-memory cache of the venue's [PrintConfig], mirrors
 * [com.avoqado.pos.tpvsettings.data.TpvSettingsRepository]'s shape.
 *
 * Fail-safe by construction: a venue with no stations configured, or a fetch
 * that fails (offline, 404, server error), both resolve to [PrintConfig]'s
 * all-defaults constructor — `stations = []` — which makes every call site
 * fall back to today's "single kitchen ticket to all KITCHEN printers"
 * behavior. Never throws.
 */
@Singleton
class PrintConfigRepository @Inject constructor(
    private val apiService: ApiService,
    private val payloadCache: com.avoqado.pos.core.data.local.PayloadCache,
) {
    private val _config = MutableStateFlow(PrintConfig())
    val config: StateFlow<PrintConfig> = _config.asStateFlow()

    private val cacheJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    /** Donde sigue la descarga que [refreshConTope] dejó de esperar. */
    private val fondo = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun getCurrentConfig(): PrintConfig = _config.value

    /**
     * D661 · Rulings 49 y 80: ¿la configuración EN USO de esta sucursal la DESCARGÓ del SERVIDOR este proceso? La copia del aparato no cuenta
     * (pudo guardarse antes de que el dueño agregara su impresora de cocina en el panel), aunque sea de la misma sucursal. Sólo con `true` se
     * le cree, la primera vez, a un «no hay impresora de cocina» (después se vuelve a preguntar como cualquier «no»); un «sí» de la copia
     * sirve igual (imprimir sin red no espera).
     */
    fun descargadaDelServidor(venueId: String): Boolean = synchronized(candado) { venueDescargada == venueId && venueDeLaConfig == venueId }

    /** A round freezes this venue's known route before its first write/network attempt. */
    suspend fun savedConfig(venueId: String): PrintConfig {
        synchronized(candado) {
            if (venueDeLaConfig == venueId) return _config.value
        }
        val saved = payloadCache.load(com.avoqado.pos.core.data.local.PayloadCache.TYPE_PRINT_CONFIG, venueId)
            ?: return PrintConfig()
        return cacheJson.decodeFromString(PrintConfig.serializer(), saved.json)
    }

    /**
     * La sucursal del ÚLTIMO refresh pedido. Etapa 3 del KDS (3.5, paridad con la ronda 1 de la Task 7 de iOS): el refresh
     * no se cancela al vencer el tope ([refreshConTope]), así que el de la sucursal ANTERIOR puede contestar después del de
     * la vigente; esa respuesta tardía no pisa la config. Bajo [candado]: los refresh corren en hilos de IO.
     */
    private var ultimoVenuePedido: String? = null
    private val candado = Any()

    /**
     * De qué sucursal es la config en memoria (Codex 3.6 #3). `switchVenue` NO se aborta sin red, así que la memoria puede
     * traer las estaciones de la sucursal anterior: nunca se usan como si fueran de la nueva. Bajo [candado].
     */
    private var venueDeLaConfig: String? = null

    /**
     * Rulings 49 y 80: la sucursal cuya configuración EN USO se DESCARGÓ bien del SERVIDOR en este proceso. La marca sigue al contenido:
     * en cuanto lo que se usa es la copia del aparato (también la de la MISMA sucursal) o la nada, se borra hasta la siguiente descarga
     * buena. Bajo [candado].
     */
    private var venueDescargada: String? = null
        set(value) {
            field = value
            _descargada.value = value
        }

    /**
     * hz:06263b22:D1: [venueDescargada] como flujo, para que Pedidos vuelva a decidir si ofrece «Reimprimir comanda» en cuanto la
     * config EN USO pasa a ser la descargada (o deja de serlo), aunque su contenido no cambie y [config] no emita.
     */
    private val _descargada = MutableStateFlow<String?>(null)
    val descargada: StateFlow<String?> = _descargada.asStateFlow()

    /**
     * 🔴 OFFLINE-FIRST (bug encontrado en el smoke de impresión, 2026-07-25):
     * antes, un refresh fallido PISABA la config buena con `PrintConfig()` vacío
     * → cero estaciones → la comanda NO se imprimía. Dos consecuencias reales:
     *   1. Sin internet nunca salía comanda, aunque las impresoras estén en la
     *      MISMA LAN y sean perfectamente alcanzables.
     *   2. Peor: un bache de WiFi a media comida borraba la config y el local
     *      dejaba de imprimir hasta reiniciar la app.
     *
     * Ahora: se espeja a disco al cargar bien, y un fallo NUNCA destruye lo que
     * ya se tenía — se conserva lo vigente, y si no hay nada se hidrata del
     * cache. Sólo se queda vacío si este dispositivo jamás vio la config.
     * Mismo patrón cache-first del Corte A (mesas/productos/menús).
     */
    suspend fun refresh(venueId: String) = descargar(venueId, reclamar = true)

    /**
     * @param reclamar `true` = quien llama pide ESTA sucursal ahora (se vuelve la última pedida). `false` = la descarga de fondo
     *   de [refreshConTope]: sólo sigue si su sucursal SIGUE siendo la última pedida, y nunca se vuelve a poner como tal
     *   (na27865a, Codex r2 #1: en A → B → A, la descarga tardía de B se ponía como «la última» y, sin red, hidrataba B encima de A).
     */
    private suspend fun descargar(venueId: String, reclamar: Boolean) {
        val vigente = synchronized(candado) {
            if (reclamar) ultimoVenuePedido = venueId
            ultimoVenuePedido == venueId
        }
        if (!vigente) {
            Log.i(TAG, "⏭️ Descarga de fondo de $venueId: ya se pidió otra sucursal — no se descarga")
            return
        }
        try {
            val response = apiService.getPrintConfig(venueId)
            // La copia en disco es POR SUCURSAL: se guarda aunque la respuesta llegue tarde.
            runCatching {
                payloadCache.save(
                    com.avoqado.pos.core.data.local.PayloadCache.TYPE_PRINT_CONFIG,
                    venueId,
                    cacheJson.encodeToString(PrintConfig.serializer(), response.data),
                )
            }
            val aplicada = synchronized(candado) {
                (ultimoVenuePedido == venueId).also {
                    if (it) {
                        _config.value = response.data
                        venueDeLaConfig = venueId
                        venueDescargada = venueId
                    }
                }
            }
            if (!aplicada) {
                Log.i(TAG, "⏭️ Print config de $venueId llegó tarde: ya se pidió la de otra sucursal — no se aplica")
                return
            }
            Log.d(TAG, "✅ Print config loaded: ${response.data.stations.size} station(s)")
        } catch (e: Exception) {
            Log.w(TAG, "⚠️ Print config sin red (${e.message}) — conservo la vigente / hidrato del cache")
            // Ya tengo una buena DE ESTA sucursal: NO la piso. La de otra sucursal no cuenta (Codex 3.6 #3).
            if (_config.value.stations.isNotEmpty() && synchronized(candado) { venueDeLaConfig == venueId }) return
            if (synchronized(candado) { ultimoVenuePedido != venueId }) return // otra sucursal ya pidió la suya
            hydrateFromCache(venueId)
        }
    }

    /**
     * Etapa 3 del KDS (3.4, H2 de la spec): espera la config fresca a lo más [topeMs]. Si la red tarda más —API muerta
     * con el WiFi vivo, el caso del ICP— regresa y quien llama decide e imprime con la guardada. La descarga NO se
     * cancela: sigue en segundo plano y actualiza [config] cuando llegue (cancelarla dejaría a una red lenta sin config
     * fresca nunca, porque este es el único refresco del mostrador).
     *
     * 🔴 «La guardada» tiene que EXISTIR en memoria: en un arranque en frío [config] está vacía y [refresh] sólo hidrata
     * del disco cuando la red FALLA (con la API colgada, ~30 s). Por eso se hidrata PRIMERO; si no, se decidiría con una
     * config vacía (ticket legado / «SIN ESTACIÓN»). `topeMs = 0` = no espera a la red (precarga de `AppState`).
     */
    suspend fun refreshConTope(venueId: String, topeMs: Long = TOPE_REFRESCO_MS) {
        // Codex 3.6 (#3): al cambiar de sucursal la memoria trae la config de la anterior — también se hidrata la de ésta.
        // Se pide ANTES de hidratar: una respuesta tardía de la anterior ya no pisa lo hidratado.
        val deOtra = synchronized(candado) {
            ultimoVenuePedido = venueId
            venueDeLaConfig != venueId
        }
        if (_config.value.stations.isEmpty() || deOtra) hydrateFromCache(venueId)
        // na27865a (Codex r1 #3): si mientras se leía el disco ya se pidió otra sucursal, éste ya no es el último pedido: no se
        // descarga. `refresh` volvería a ponerse como el último pedido y, sin red, hidrataría la anterior encima de la vigente.
        if (synchronized(candado) { ultimoVenuePedido != venueId }) return
        val enCurso = fondo.launch { descargar(venueId, reclamar = false) }
        withTimeoutOrNull(topeMs) { enCurso.join() }
    }

    private suspend fun hydrateFromCache(venueId: String) {
        val cached = payloadCache.load(
            com.avoqado.pos.core.data.local.PayloadCache.TYPE_PRINT_CONFIG,
            venueId,
        )
        val blob = cached?.let {
            runCatching { cacheJson.decodeFromString(PrintConfig.serializer(), it.json) }
                .onFailure { e -> Log.e(TAG, "❌ Cache de print config corrupto: ${e.message}") }
                .getOrNull()
        }
        val publicada = synchronized(candado) {
            // na27865a (nube, 17-nov): la lectura del disco suspende (Room en IO). Si mientras tanto se pidió OTRA sucursal
            // (A → B → A rápido), la copia de la anterior ya no se publica: pisaría la config de la vigente y sus comandas
            // saldrían por las estaciones e impresoras de la otra. Mismo CAS que la respuesta tardía de [refresh].
            if (ultimoVenuePedido != venueId) return@synchronized false
            // Rulings 49 y 80: la marca de «descargada» sigue a lo que se usa. Lo que se publica aquí —la copia del aparato, también la de
            // la MISMA sucursal, o la nada— no es una descarga de este proceso; si no se publica nada, lo que había se queda con su marca.
            if (blob != null) {
                _config.value = blob
                venueDeLaConfig = venueId
                venueDescargada = null
            } else if (venueDeLaConfig != venueId) {
                // Codex 3.6 (#3): la memoria es de otra sucursal y de ésta no hay copia: sin ruteo (ticket legado), nunca con
                // las estaciones e impresoras de la anterior.
                _config.value = PrintConfig()
                venueDeLaConfig = venueId
                venueDescargada = null
            }
            true
        }
        if (!publicada) {
            Log.i(TAG, "⏭️ Copia en disco de $venueId llegó tarde: ya se pidió la de otra sucursal — no se aplica")
            return
        }
        if (blob != null) {
            Log.d(TAG, "🗂️ Print config hidratada del cache: ${blob.stations.size} estación(es) (hace ${cached?.ageMinutes} min)")
        } else {
            Log.w(TAG, "Sin cache de print config: este dispositivo nunca la ha visto (no habrá ruteo)")
        }
    }

    companion object {
        private const val TAG = "PrintConfigRepository"
        const val TOPE_REFRESCO_MS = 1_500L
    }
}
