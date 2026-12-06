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
import java.util.concurrent.atomic.AtomicLong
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
    /**
     * Por sucursal; la caja va envuelta porque ConcurrentHashMap no guarda null («nada guardado» también se recuerda).
     * [confirmada] (vc-r3-final #3): el SERVIDOR ya trata a este aparato con varias cajas. Sólo así actúan la puerta del cobro, la
     * caja extra y «Ninguna»; si no, todo sigue en la principal, como hoy (con la versión mínima en null el sondeo nunca la manda).
     */
    private class Leida(val caja: CajaDelAparato?, val confirmada: Boolean = false)
    private val porSucursal = ConcurrentHashMap<String, Leida>()
    private val _cajaDelAparato = MutableStateFlow<CajaDelAparato?>(null)

    /** La caja de la sucursal de la sesión, la última que se cargó o actualizó. Sólo datos: hoy ninguna pantalla la pinta. */
    val cajaDelAparato: StateFlow<CajaDelAparato?> = _cajaDelAparato.asStateFlow()

    /**
     * Cuántas respuestas del sondeo llegaron en ESTE proceso, por sucursal (0 = ninguna todavía). Sube en cada [delSondeo], cambie o
     * no la caja. Lo usan los ajustes, para no pisar con una respuesta vieja lo que el sondeo dijo mientras viajaba (I2).
     */
    private val respuestasDelSondeo = ConcurrentHashMap<String, Long>()

    /**
     * vc-r4 #6: el reloj de las marcas, en memoria como ellas. Cada pedido del sondeo ([marcaDelSondeo]) y cada apertura o cierre
     * de ESTE aparato toman el siguiente número. Una respuesta vale por cuándo se PIDIÓ, no por cuándo llegó: la que salió antes de
     * la última apertura o cierre propio no le gana aunque llegue después.
     */
    private val reloj = AtomicLong()

    /** El pedido del sondeo más nuevo que ya contestó, por sucursal (0 = ninguno todavía). */
    private val ultimoPedidoContestado = ConcurrentHashMap<String, Long>()

    /** La última `cajaDelAparato` que contestó el sondeo en ESTE proceso, por sucursal (la del disco puede ser de ayer). */
    private val ultimaDelSondeo = ConcurrentHashMap<String, CajaDelAparato>()

    /** «sucursal|caja» → la marca del [reloj] de cuando se guardó (o subió) una apertura de ESTE aparato. */
    private val aperturasLocales = ConcurrentHashMap<String, Long>()

    fun generacion(venueId: String): Long = respuestasDelSondeo[venueId] ?: 0L

    /** Lo que contestó el sondeo en este proceso; null = todavía no contesta (entonces manda Room). */
    fun sondeoContestado(venueId: String): CajaDelAparato? = ultimaDelSondeo[venueId]

    /**
     * Este aparato guardó (o acaba de subir) una apertura de [cajaId] (null = la principal): gana a lo que dijo el sondeo hasta que
     * conteste un pedido hecho DESPUÉS (vc-r3 #6, vc-r4 #6). Vive en memoria: tras reiniciar, manda la cola (apertura sin subir) o el
     * sondeo.
     */
    fun anotarAperturaLocal(venueId: String, cajaId: String?) {
        if (venueId.isBlank()) return
        aperturasLocales[llaveDeApertura(venueId, cajaId)] = reloj.incrementAndGet()
    }

    /** ¿Ningún pedido del sondeo hecho después de que este aparato guardó o subió su apertura de [cajaId] ha contestado? */
    fun aperturaLocalGana(venueId: String, cajaId: String?): Boolean =
        aperturasLocales[llaveDeApertura(venueId, cajaId)]?.let { it > ultimoContestado(venueId) } == true

    /** «sucursal|sesión» → la marca del [reloj] de cuando este aparato cerró (o subió el cierre de) esa gaveta. */
    private val cierresLocales = ConcurrentHashMap<String, Long>()

    /**
     * vc-r3-final #1, simétrico a [anotarAperturaLocal]: este aparato cerró (o acaba de subir el cierre de) la gaveta [sesionId]. Un
     * «abierta [sesionId]» del sondeo pedido ANTES ya no vale, aunque llegue después (vc-r4 #6), hasta que conteste un pedido hecho
     * después. Vive en memoria.
     */
    fun anotarCierreLocal(venueId: String, sesionId: String?) {
        val id = sesionId?.takeIf { it.isNotBlank() } ?: return
        if (venueId.isBlank()) return
        cierresLocales["$venueId|$id"] = reloj.incrementAndGet()
    }

    /** ¿Ningún pedido del sondeo hecho después de que este aparato cerró o subió el cierre de [sesionId] ha contestado? */
    fun cierreLocalGana(venueId: String, sesionId: String): Boolean =
        cierresLocales["$venueId|$sesionId"]?.let { it > ultimoContestado(venueId) } == true

    private fun ultimoContestado(venueId: String): Long = ultimoPedidoContestado[venueId] ?: 0L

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
        porSucursal.putIfAbsent(venueId, Leida(guardada, confirmada))
        return porSucursal[venueId]?.caja.also { publicar(venueId, it) }
    }

    /**
     * `deviceTerminal.caja` de los ajustes: no trae la gaveta, así que se conserva la que había si es la MISMA caja.
     *
     * [generacionAlPedir] = [generacion] cuando salió la petición de ajustes (I2): si mientras viajaba llegó una respuesta del
     * sondeo, ésa es más nueva y la de los ajustes no se aplica. null = no se sabe (se aplica, como antes).
     */
    suspend fun deAjustes(
        venueId: String,
        id: String?,
        nombre: String,
        ninguna: Boolean,
        generacionAlPedir: Long? = null,
        /** `deviceTerminal.caja.efectiva`; null = no se sabe (no cambia lo confirmado). */
        efectiva: Boolean? = null,
    ) {
        if (generacionAlPedir != null && generacionAlPedir != generacion(venueId)) return
        val antes = if (porSucursal.containsKey(venueId)) porSucursal[venueId]?.caja else cargar(venueId)
        val misma = antes != null && antes.ninguna == ninguna && antes.id == id
        val estabaConfirmada = porSucursal[venueId]?.confirmada == true
        val confirmada = when {
            efectiva == false -> false // la ficha dice otra caja que el SERVIDOR no le aplica: fuera de varias cajas
            efectiva == true && (ninguna || !id.isNullOrBlank()) -> true // una extra o «Ninguna» sólo llega con varias cajas
            else -> estabaConfirmada // la principal: lo mismo dentro y fuera de varias cajas, no decide
        }
        guardar(venueId, CajaDelAparato(id = id, nombre = nombre, ninguna = ninguna, abierta = if (misma) antes?.abierta else null), confirmada)
    }

    /** vc-r4 #6: la marca del pedido del sondeo que está por salir. Se toma ANTES de pedir y vuelve en [delSondeo]. */
    fun marcaDelSondeo(): Long = reloj.incrementAndGet()

    /**
     * La `cajaDelAparato` del sondeo: la verdad más nueva, gaveta incluida. Llega en cada vuelta (~15–20 s). [pedidoEn] es la
     * [marcaDelSondeo] de cuando se pidió (vc-r4 #6); null = pedido ahora.
     */
    suspend fun delSondeo(venueId: String, caja: CajaDelAparato, pedidoEn: Long? = null) {
        if (venueId.isBlank()) return
        respuestasDelSondeo.merge(venueId, 1L, Long::plus)
        ultimoPedidoContestado.merge(venueId, pedidoEn ?: reloj.incrementAndGet()) { a, b -> maxOf(a, b) }
        ultimaDelSondeo[venueId] = caja
        guardar(venueId, caja, confirmada = true)
    }

    /** I1: el disco se escribe sólo cuando la caja CAMBIA (el sondeo la repite en cada vuelta y el archivo se reescribe entero). */
    private suspend fun guardar(venueId: String, caja: CajaDelAparato, confirmada: Boolean) {
        if (venueId.isBlank()) return
        val antes = porSucursal[venueId]
        val igual = antes?.caja == caja
        val mismaMarca = antes?.confirmada == confirmada
        porSucursal[venueId] = Leida(caja, confirmada)
        publicar(venueId, caja)
        if (!igual) runCatching { escribir(llave(venueId), json.encodeToString(CajaDelAparato.serializer(), caja)) }
        if (!mismaMarca) runCatching { escribir(llaveConfirmada(venueId), if (confirmada) "1" else "0") }
    }

    private fun llave(venueId: String) = "caja_del_aparato_$venueId"

    private fun llaveConfirmada(venueId: String) = "caja_del_aparato_confirmada_$venueId"
}
