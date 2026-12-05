package com.avoqado.pos.cashdrawer.data

import com.avoqado.pos.core.data.local.PreferencesDataStore
import com.avoqado.pos.core.data.local.SecureStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking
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
    /** Por sucursal; la caja va envuelta porque ConcurrentHashMap no guarda null («nada guardado» también se recuerda). */
    private class Leida(val caja: CajaDelAparato?)
    private val porSucursal = ConcurrentHashMap<String, Leida>()
    private val _cajaDelAparato = MutableStateFlow<CajaDelAparato?>(null)

    /** La caja de la sucursal de la sesión, la última que se cargó o actualizó. Sólo datos: hoy ninguna pantalla la pinta. */
    val cajaDelAparato: StateFlow<CajaDelAparato?> = _cajaDelAparato.asStateFlow()

    /**
     * Cuántas respuestas del sondeo llegaron en ESTE proceso, por sucursal (0 = ninguna todavía). Sube en cada [delSondeo], cambie o
     * no la caja. Lo usan: los ajustes, para no pisar con una respuesta vieja lo que el sondeo dijo mientras viajaba (I2), y la
     * puerta del cobro, para saber si una apertura local es más nueva que la última respuesta (Task 16, vc-r3 #6).
     */
    private val respuestasDelSondeo = ConcurrentHashMap<String, Long>()

    /** La última `cajaDelAparato` que contestó el sondeo en ESTE proceso, por sucursal (la del disco puede ser de ayer). */
    private val ultimaDelSondeo = ConcurrentHashMap<String, CajaDelAparato>()

    /** «sucursal|caja» → la respuesta del sondeo que había cuando se guardó (o subió) una apertura de ESTE aparato. */
    private val aperturasLocales = ConcurrentHashMap<String, Long>()

    fun generacion(venueId: String): Long = respuestasDelSondeo[venueId] ?: 0L

    /** Lo que contestó el sondeo en este proceso; null = todavía no contesta (entonces manda Room). */
    fun sondeoContestado(venueId: String): CajaDelAparato? = ultimaDelSondeo[venueId]

    /**
     * Este aparato guardó (o acaba de subir) una apertura de [cajaId] (null = la principal): gana a lo que dijo el sondeo hasta la
     * SIGUIENTE respuesta que llegue (vc-r3 #6). Vive en memoria: tras reiniciar, manda la cola (apertura sin subir) o el sondeo.
     */
    fun anotarAperturaLocal(venueId: String, cajaId: String?) {
        if (venueId.isBlank()) return
        aperturasLocales[llaveDeApertura(venueId, cajaId)] = generacion(venueId)
    }

    /** ¿Ninguna respuesta del sondeo llegó desde que este aparato guardó o subió su apertura de [cajaId]? */
    fun aperturaLocalGana(venueId: String, cajaId: String?): Boolean =
        aperturasLocales[llaveDeApertura(venueId, cajaId)]?.let { it == generacion(venueId) } == true

    private fun llaveDeApertura(venueId: String, cajaId: String?) = "$venueId|" + (cajaId?.takeIf { it.isNotBlank() } ?: CAJA_PRINCIPAL)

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

    suspend fun cargar(venueId: String): CajaDelAparato? {
        if (venueId.isBlank()) return null
        porSucursal[venueId]?.let { publicar(venueId, it.caja); return it.caja }
        val guardada = runCatching { leer(llave(venueId))?.let { json.decodeFromString(CajaDelAparato.serializer(), it) } }.getOrNull()
        porSucursal.putIfAbsent(venueId, Leida(guardada))
        return porSucursal[venueId]?.caja.also { publicar(venueId, it) }
    }

    /**
     * `deviceTerminal.caja` de los ajustes: no trae la gaveta, así que se conserva la que había si es la MISMA caja.
     *
     * [generacionAlPedir] = [generacion] cuando salió la petición de ajustes (I2): si mientras viajaba llegó una respuesta del
     * sondeo, ésa es más nueva y la de los ajustes no se aplica. null = no se sabe (se aplica, como antes).
     */
    suspend fun deAjustes(venueId: String, id: String?, nombre: String, ninguna: Boolean, generacionAlPedir: Long? = null) {
        if (generacionAlPedir != null && generacionAlPedir != generacion(venueId)) return
        val antes = if (porSucursal.containsKey(venueId)) porSucursal[venueId]?.caja else cargar(venueId)
        val misma = antes != null && antes.ninguna == ninguna && antes.id == id
        guardar(venueId, CajaDelAparato(id = id, nombre = nombre, ninguna = ninguna, abierta = if (misma) antes?.abierta else null))
    }

    /** La `cajaDelAparato` del sondeo: la verdad más nueva, gaveta incluida. Llega en cada vuelta (~15–20 s). */
    suspend fun delSondeo(venueId: String, caja: CajaDelAparato) {
        if (venueId.isBlank()) return
        respuestasDelSondeo.merge(venueId, 1L, Long::plus)
        ultimaDelSondeo[venueId] = caja
        guardar(venueId, caja)
    }

    /** I1: el disco se escribe sólo cuando la caja CAMBIA (el sondeo la repite en cada vuelta y el archivo se reescribe entero). */
    private suspend fun guardar(venueId: String, caja: CajaDelAparato) {
        if (venueId.isBlank()) return
        val igual = porSucursal[venueId]?.caja == caja
        porSucursal[venueId] = Leida(caja)
        publicar(venueId, caja)
        if (igual) return
        runCatching { escribir(llave(venueId), json.encodeToString(CajaDelAparato.serializer(), caja)) }
    }

    private fun llave(venueId: String) = "caja_del_aparato_$venueId"
}
