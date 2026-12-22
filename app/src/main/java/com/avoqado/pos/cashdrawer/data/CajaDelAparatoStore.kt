package com.avoqado.pos.cashdrawer.data

import com.avoqado.pos.core.data.local.PreferencesDataStore
import com.avoqado.pos.core.data.local.SecureStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** La gaveta abierta de la caja del aparato, como la cuenta el sondeo. */
@Serializable
data class SesionAbierta(val sesionId: String, val abiertaPor: String? = null, val abiertaA: String? = null)

/**
 * Varias cajas (hz:de3ca3e4:D1): la caja en la que está este aparato. `id` null = la «Caja principal» (igual que en el SERVIDOR);
 * [ninguna] = el aparato no lleva caja (no abre gaveta ni suma efectivo a ninguna).
 */
@Serializable
data class CajaDelAparato(
    val id: String? = null,
    val nombre: String,
    val ninguna: Boolean = false,
    val abierta: SesionAbierta? = null,
    /** Salida A (S2): el n.º de la foto del SERVIDOR, en texto decimal; se compara como número. null = SERVIDOR viejo. */
    val version: String? = null,
) {
    /** Cómo viaja en el cuerpo de un cobro (`cajaDelCobro`): la principal va EXPLÍCITA, nunca como `""` ni omitida. */
    val paraElCobro: String get() = when {
        ninguna -> CAJA_NINGUNA
        id.isNullOrBlank() -> CAJA_PRINCIPAL
        else -> id
    }
}

internal const val CAJA_NINGUNA = "NINGUNA"

/**
 * Salida A (hz:de3ca3e4:D1): lo que el aparato guarda de su caja en el disco, por sucursal. La última foto aplicada ([sondeo]; el
 * nombre se queda para leer lo de antes), las aperturas confirmadas SIN foto con su n.º ([abiertasSinFoto]) y las gavetas confirmadas
 * como cerradas ([cerradas]). Lo de las versiones anteriores (`pedidoEn`, `aperturas`, `cierres`) se ignora al leer.
 */
@Serializable
internal data class MarcasDeLaCaja(
    val sondeo: CajaDelAparato? = null,
    /** gaveta → `versionDeLaOperacion` de su apertura confirmada sin foto. Gana hasta que se aplique una foto con n.º ≥ ése. */
    val abiertasSinFoto: Map<String, Long> = emptyMap(),
    /** Gavetas (id local y del SERVIDOR) cuyo cierre se confirmó: ninguna foto las vuelve a dar por abiertas. */
    val cerradas: List<String> = emptyList(),
)

/** De dónde viene una foto de la caja: el sondeo trae además la caja asignada; las demás sólo valen para la caja del aparato. */
enum class OrigenDeLaFoto { SONDEO, ACUSE, ACTUAL }

/** Qué pasó con una foto. Sólo [SIN_GUARDAR] frena (la operación sigue en la cola); [VIEJA] y [NO_ES_DE_ESTA_CAJA] se ignoran. */
enum class ResultadoDeLaFoto { GUARDADA, VIEJA, NO_ES_DE_ESTA_CAJA, SIN_GUARDAR }

/** ponytail: tope de gavetas cerradas que se recuerdan; una foto que diga abierta a la 51.ª más vieja ya no llega. */
private const val TOPE_DE_CERRADAS = 50

/**
 * Lo que este aparato sabe de su caja, por sucursal. Fuentes, en orden de llegada: `deviceTerminal.caja` de los ajustes y luego la
 * `cajaDelAparato` del sondeo (sólo cuando cambia su huella). Se guarda en el aparato: sobrevive a reiniciar la app sin red.
 * Sin nada guardado (SERVIDOR viejo, o la versión mínima del aparato en null) [de] da null y todo sigue en la principal, como hoy.
 */
@Singleton
class CajaDelAparatoStore internal constructor(
    private val leer: suspend (String) -> String?,
    private val escribir: suspend (String, String) -> Unit,
    /**
     * La sucursal de la sesión (M6 de la revisión de la Task 15): [cajaDelAparato] sólo publica la caja de ÉSTA. null = no se sabe
     * (pruebas): publica la de cualquiera, como antes.
     */
    private val sucursalActual: () -> String? = { null },
) {
    @Inject
    constructor(prefs: PreferencesDataStore, secureStorage: SecureStorage) : this(
        leer = { prefs.getString(it).firstOrNull() },
        escribir = { k, v -> prefs.setString(k, v) },
        sucursalActual = { secureStorage.venueId },
    )

    private val json = Json { ignoreUnknownKeys = true }
    /**
     * Por sucursal; la caja va envuelta porque ConcurrentHashMap no guarda null («nada guardado» también se recuerda).
     * [confirmada] (vc-r3-final #3): el SERVIDOR ya trata a este aparato con varias cajas. Sólo así actúan la puerta del cobro, la
     * caja extra y «Ninguna»; si no, todo sigue en la principal, como hoy (con la versión mínima en null el sondeo nunca la manda).
     */
    private class Leida(val caja: CajaDelAparato?, val confirmada: Boolean = false)
    private val porSucursal = ConcurrentHashMap<String, Leida>()
    /** Lo último que de verdad quedó en el disco (I1: el sondeo repite la caja y el disco sólo se escribe si cambia). */
    private val cajaEscrita = ConcurrentHashMap<String, CajaDelAparato>()
    private val confirmadaEscrita = ConcurrentHashMap<String, Boolean>()
    private val _cajaDelAparato = MutableStateFlow<CajaDelAparato?>(null)

    /** La caja de la sucursal de la sesión, la última que se cargó o actualizó. Sólo datos: hoy ninguna pantalla la pinta. */
    val cajaDelAparato: StateFlow<CajaDelAparato?> = _cajaDelAparato.asStateFlow()

    /**
     * Salida A (hz:de3ca3e4:D1): el n.º más alto de foto aplicado en ESTE proceso, por sucursal. Una foto con n.º menor es vieja y se
     * ignora. Vive sólo en memoria: tras reiniciar no hay respuestas viejas en camino.
     */
    private val versionConocida = ConcurrentHashMap<String, Long>()

    /** I2: cuántas fotos se aplicaron por sucursal; unos ajustes que salieron antes de la última no la pisan (también sin n.º). */
    private val fotosAplicadas = ConcurrentHashMap<String, Long>()
    fun generacion(venueId: String): Long = fotosAplicadas[venueId] ?: 0L

    /** La última foto aplicada por sucursal, sin su n.º; tras reiniciar, la del disco ([MarcasDeLaCaja.sondeo]). */
    private val ultimaFoto = ConcurrentHashMap<String, CajaDelAparato>()
    private val abiertasSinFoto = ConcurrentHashMap<String, Map<String, Long>>()
    private val cerradas = ConcurrentHashMap<String, List<String>>()

    /** Las sucursales cuyas marcas ya volvieron del disco en este proceso, y lo último que se escribió de cada una. */
    private val hidratadas = ConcurrentHashMap.newKeySet<String>()
    private val enDisco = ConcurrentHashMap<String, MarcasDeLaCaja>()
    private val candado = Mutex()

    /**
     * La última foto aplicada; null = nunca llegó una (entonces manda Room). Sobrevive a reiniciar sin red. Una gaveta confirmada
     * como cerrada ([anotarCerrada]) sale como no abierta: en el SERVIDOR una gaveta cerrada nunca se reabre.
     */
    suspend fun fotoContestada(venueId: String): CajaDelAparato? {
        hidratar(venueId)
        val foto = ultimaFoto[venueId] ?: return null
        val abierta = foto.abierta?.sesionId
        return if (abierta != null && abierta in cerradas[venueId].orEmpty()) foto.copy(abierta = null) else foto
    }

    /**
     * Aplica una foto de la caja con UNA regla: con n.º menor que el conocido de esa sucursal se ignora ([ResultadoDeLaFoto.VIEJA]);
     * si no, se aplica, se guarda en el disco y el conocido sube. La de un acuse, un 409 o `/current` sólo vale si es de la caja del
     * aparato (ya confirmada con varias cajas); la del sondeo trae además la caja asignada. Sin n.º (SERVIDOR viejo) se aplica, como
     * hoy. [ResultadoDeLaFoto.SIN_GUARDAR] = el disco no la guardó: quien la trajo no saca su operación de la cola.
     */
    suspend fun aplicarFoto(venueId: String, foto: CajaDelAparato, origen: OrigenDeLaFoto = OrigenDeLaFoto.SONDEO): ResultadoDeLaFoto {
        if (venueId.isBlank()) return ResultadoDeLaFoto.NO_ES_DE_ESTA_CAJA
        hidratar(venueId)
        if (origen != OrigenDeLaFoto.SONDEO) {
            // Codex a-código r2 #3: la PRINCIPAL no necesita la confirmación del sondeo (es la misma con y sin varias cajas); sin esto
            // la foto de `/current` o de un acuse se tiraba hasta el primer sondeo y la puerta seguía con Room.
            val asignada = cargar(venueId)?.takeIf { porSucursal[venueId]?.confirmada == true || (!it.ninguna && normal(it.id) == null) }
            if (asignada == null || asignada.ninguna != foto.ninguna || normal(asignada.id) != normal(foto.id)) {
                return ResultadoDeLaFoto.NO_ES_DE_ESTA_CAJA
            }
        }
        // Sólo el sondeo confirma «varias cajas»; una foto de otro origen conserva lo que había.
        val confirma = origen == OrigenDeLaFoto.SONDEO || porSucursal[venueId]?.confirmada == true
        val caja = foto.copy(version = null)
        return candado.withLock {
            val n = foto.version?.toLongOrNull()
            if (n != null) {
                if (n < (versionConocida[venueId] ?: Long.MIN_VALUE)) return@withLock ResultadoDeLaFoto.VIEJA
                versionConocida[venueId] = n
                abiertasSinFoto.computeIfPresent(venueId) { _, m -> m.filterValues { it > n } }
            }
            ultimaFoto[venueId] = caja
            fotosAplicadas.merge(venueId, 1L, Long::plus)
            val laCaja = guardar(venueId, caja, confirmada = confirma)
            if (escribirMarcas(venueId) && laCaja) ResultadoDeLaFoto.GUARDADA else ResultadoDeLaFoto.SIN_GUARDAR
        }
    }

    /**
     * Un acuse (o 409) de apertura SIN foto: la gaveta [gaveta] queda «confirmada, n.º [n]» en el disco y gana a la foto hasta que se
     * aplique una con n.º ≥ [n]. Sin [n] (SERVIDOR viejo, o falló su lectura), o si ya se aplicó una foto ≥ [n], no nace. `false` =
     * el disco no la guardó: la apertura no sale de la cola.
     */
    suspend fun anotarAperturaSinFoto(venueId: String, gaveta: String, n: Long?): Boolean {
        if (n == null || venueId.isBlank() || gaveta.isBlank()) return true
        hidratar(venueId)
        return candado.withLock {
            if ((versionConocida[venueId] ?: Long.MIN_VALUE) >= n) return@withLock true
            abiertasSinFoto.merge(venueId, mapOf(gaveta to n)) { a, b -> a + b }
            escribirMarcas(venueId)
        }
    }

    /** ¿Alguna de las gavetas [ids] tiene su apertura confirmada sin foto, todavía sin una foto más nueva? */
    suspend fun aperturaSinFotoGana(venueId: String, ids: Collection<String>): Boolean {
        hidratar(venueId)
        val vivas = abiertasSinFoto[venueId] ?: return false
        return ids.any { it in vivas }
    }

    /**
     * El cierre de la gaveta [ids] (su id local y el del SERVIDOR) se confirmó: ninguna foto la vuelve a dar por abierta. Se escribe
     * ANTES de sacar el cierre de la cola; `false` = el disco no la guardó y el cierre se queda.
     */
    suspend fun anotarCerrada(venueId: String, ids: Collection<String>): Boolean {
        val nuevas = ids.filter { it.isNotBlank() }.distinct()
        if (venueId.isBlank() || nuevas.isEmpty()) return true
        hidratar(venueId)
        return candado.withLock {
            cerradas[venueId] = (cerradas[venueId].orEmpty() - nuevas.toSet() + nuevas).takeLast(TOPE_DE_CERRADAS)
            escribirMarcas(venueId)
        }
    }

    private fun publicar(venueId: String, caja: CajaDelAparato?) {
        val actual = sucursalActual()
        if (actual == null || actual == venueId) _cajaDelAparato.value = caja
    }

    /** Lectura síncrona para el cajón y el cobro. La primera vez por sucursal lee el disco. */
    fun de(venueId: String): CajaDelAparato? {
        if (venueId.isBlank()) return null
        if (!porSucursal.containsKey(venueId)) {
            // ponytail: una lectura bloqueante de DataStore la primera vez por sucursal; cargar() la adelanta al hidratar ajustes.
            runBlocking(Dispatchers.IO) { cargar(venueId) }
        }
        return porSucursal[venueId]?.caja
    }

    /**
     * vc-r3-final #3: ¿el SERVIDOR ya confirmó que este aparato está en «varias cajas»? Lo confirma la `cajaDelAparato` del sondeo
     * (sólo se la manda a una app que su versión mínima ya habilitó) o unos ajustes que dicen una caja extra o «Ninguna» como la
     * efectiva. «Caja principal» en los ajustes NO confirma: es lo mismo que recibe un aparato fuera de varias cajas.
     */
    fun confirmada(venueId: String): Boolean {
        if (venueId.isBlank()) return false
        de(venueId)
        return porSucursal[venueId]?.confirmada == true
    }

    /** La caja del aparato sólo si el SERVIDOR ya confirmó «varias cajas» ([confirmada]); si no, null = la principal, como hoy. */
    fun confirmadaDe(venueId: String): CajaDelAparato? = de(venueId)?.takeIf { confirmada(venueId) }

    suspend fun cargar(venueId: String): CajaDelAparato? {
        if (venueId.isBlank()) return null
        porSucursal[venueId]?.let { publicar(venueId, it.caja); return it.caja }
        val guardada = runCatching { leer(llave(venueId))?.let { json.decodeFromString(CajaDelAparato.serializer(), it) } }.getOrNull()
        // Lo guardado antes de esta marca (o sin ella) no está confirmado: la siguiente respuesta del sondeo lo confirma.
        val confirmada = guardada != null && runCatching { leer(llaveConfirmada(venueId)) == "1" }.getOrDefault(false)
        if (porSucursal.putIfAbsent(venueId, Leida(guardada, confirmada)) == null) {
            guardada?.let { cajaEscrita.putIfAbsent(venueId, it) }
            if (guardada != null) confirmadaEscrita.putIfAbsent(venueId, confirmada)
        }
        return porSucursal[venueId]?.caja.also { publicar(venueId, it) }
    }

    /**
     * `deviceTerminal.caja` de los ajustes: no trae la gaveta, así que se conserva la que había si es la MISMA caja. Salida A: una vez
     * que en este proceso se aplicó una foto con n.º de esa sucursal, los ajustes ya no cambian la caja asignada (su respuesta pudo
     * salir antes); antes de eso siembran, como hoy.
     */
    suspend fun deAjustes(
        venueId: String,
        id: String?,
        nombre: String,
        ninguna: Boolean,
        /** [generacion] cuando salió la petición de ajustes (I2): si mientras viajaba se aplicó una foto, ésta ya es vieja. */
        generacionAlPedir: Long? = null,
        /** `deviceTerminal.caja.efectiva`; null = no se sabe (no cambia lo confirmado). */
        efectiva: Boolean? = null,
    ) {
        if (venueId.isBlank()) return
        val antes = if (porSucursal.containsKey(venueId)) porSucursal[venueId]?.caja else cargar(venueId)
        candado.withLock {
            if (versionConocida.containsKey(venueId)) return@withLock
            if (generacionAlPedir != null && generacionAlPedir != generacion(venueId)) return@withLock
            val misma = antes != null && antes.ninguna == ninguna && antes.id == id
            val estabaConfirmada = porSucursal[venueId]?.confirmada == true
            val confirmada = when {
                efectiva == false -> false // la ficha dice otra caja que el SERVIDOR no le aplica: fuera de varias cajas
                efectiva == true && (ninguna || !id.isNullOrBlank()) -> true // una extra o «Ninguna» sólo llega con varias cajas
                else -> estabaConfirmada // la principal: lo mismo dentro y fuera de varias cajas, no decide
            }
            guardar(venueId, CajaDelAparato(id = id, nombre = nombre, ninguna = ninguna, abierta = if (misma) antes?.abierta else null), confirmada)
        }
    }

    /** La primera vez por sucursal en este proceso, la última foto y las marcas vuelven del disco (lo de memoria, más nuevo, gana). */
    private suspend fun hidratar(venueId: String) {
        if (venueId.isBlank() || venueId in hidratadas) return
        val d = runCatching { leer(llaveDeLasMarcas(venueId))?.let { json.decodeFromString(MarcasDeLaCaja.serializer(), it) } }.getOrNull()
        if (d != null) {
            d.sondeo?.let { ultimaFoto.putIfAbsent(venueId, it.copy(version = null)) }
            if (d.abiertasSinFoto.isNotEmpty()) abiertasSinFoto.merge(venueId, d.abiertasSinFoto) { enMemoria, delDisco -> delDisco + enMemoria }
            if (d.cerradas.isNotEmpty()) cerradas.merge(venueId, d.cerradas) { enMemoria, delDisco -> (delDisco + enMemoria).distinct() }
            enDisco.putIfAbsent(venueId, d)
        }
        hidratadas.add(venueId)
    }

    /** Escribe la última foto y las marcas si cambiaron (el sondeo repite la misma cada ~15–20 s). `false` = el disco no la guardó. */
    private suspend fun escribirMarcas(venueId: String): Boolean {
        val d = MarcasDeLaCaja(ultimaFoto[venueId], abiertasSinFoto[venueId].orEmpty(), cerradas[venueId].orEmpty())
        if (enDisco[venueId] == d) return true
        return runCatching { escribir(llaveDeLasMarcas(venueId), json.encodeToString(MarcasDeLaCaja.serializer(), d)) }
            .onSuccess { enDisco[venueId] = d }
            .isSuccess
    }

    /**
     * I1: el disco se escribe sólo cuando la caja CAMBIA (el sondeo la repite en cada vuelta y el archivo se reescribe entero).
     * `false` = algo que cambió no se guardó.
     */
    private suspend fun guardar(venueId: String, caja: CajaDelAparato, confirmada: Boolean): Boolean {
        if (venueId.isBlank()) return true
        porSucursal[venueId] = Leida(caja, confirmada)
        publicar(venueId, caja)
        // Se compara con lo que de verdad quedó en el disco, no con la memoria: tras una escritura fallida, la siguiente reintenta.
        val laCaja = cajaEscrita[venueId] == caja ||
            runCatching { escribir(llave(venueId), json.encodeToString(CajaDelAparato.serializer(), caja)) }
                .onSuccess { cajaEscrita[venueId] = caja }.isSuccess
        val laMarca = confirmadaEscrita[venueId] == confirmada ||
            runCatching { escribir(llaveConfirmada(venueId), if (confirmada) "1" else "0") }
                .onSuccess { confirmadaEscrita[venueId] = confirmada }.isSuccess
        return laCaja && laMarca
    }

    private fun normal(id: String?) = id?.takeIf { it.isNotBlank() }

    private fun llave(venueId: String) = "caja_del_aparato_$venueId"

    private fun llaveConfirmada(venueId: String) = "caja_del_aparato_confirmada_$venueId"

    private fun llaveDeLasMarcas(venueId: String) = "caja_del_aparato_sondeo_$venueId"
}
