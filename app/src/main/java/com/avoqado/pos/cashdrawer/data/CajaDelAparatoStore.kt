package com.avoqado.pos.cashdrawer.data

import com.avoqado.pos.core.data.local.PreferencesDataStore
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
) {
    @Inject
    constructor(prefs: PreferencesDataStore) : this(
        leer = { prefs.getString(it).firstOrNull() },
        escribir = { k, v -> prefs.setString(k, v) },
    )

    private val json = Json { ignoreUnknownKeys = true }
    /** Por sucursal; la caja va envuelta porque ConcurrentHashMap no guarda null («nada guardado» también se recuerda). */
    private class Leida(val caja: CajaDelAparato?)
    private val porSucursal = ConcurrentHashMap<String, Leida>()
    private val _cajaDelAparato = MutableStateFlow<CajaDelAparato?>(null)

    /** La caja de la última sucursal que se cargó o actualizó. Sólo datos: hoy ninguna pantalla la pinta. */
    val cajaDelAparato: StateFlow<CajaDelAparato?> = _cajaDelAparato.asStateFlow()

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
        porSucursal[venueId]?.let { _cajaDelAparato.value = it.caja; return it.caja }
        val guardada = runCatching { leer(llave(venueId))?.let { json.decodeFromString(CajaDelAparato.serializer(), it) } }.getOrNull()
        porSucursal.putIfAbsent(venueId, Leida(guardada))
        return porSucursal[venueId]?.caja.also { _cajaDelAparato.value = it }
    }

    /** `deviceTerminal.caja` de los ajustes: no trae la gaveta, así que se conserva la que había si es la MISMA caja. */
    suspend fun deAjustes(venueId: String, id: String?, nombre: String, ninguna: Boolean) {
        val antes = if (porSucursal.containsKey(venueId)) porSucursal[venueId]?.caja else cargar(venueId)
        val misma = antes != null && antes.ninguna == ninguna && antes.id == id
        guardar(venueId, CajaDelAparato(id = id, nombre = nombre, ninguna = ninguna, abierta = if (misma) antes?.abierta else null))
    }

    /** La `cajaDelAparato` del sondeo: la verdad más nueva, gaveta incluida. */
    suspend fun delSondeo(venueId: String, caja: CajaDelAparato) = guardar(venueId, caja)

    private suspend fun guardar(venueId: String, caja: CajaDelAparato) {
        if (venueId.isBlank()) return
        porSucursal[venueId] = Leida(caja)
        _cajaDelAparato.value = caja
        runCatching { escribir(llave(venueId), json.encodeToString(CajaDelAparato.serializer(), caja)) }
    }

    private fun llave(venueId: String) = "caja_del_aparato_$venueId"
}
