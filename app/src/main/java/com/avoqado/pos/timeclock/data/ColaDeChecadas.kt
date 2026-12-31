package com.avoqado.pos.timeclock.data

import android.util.Log
import com.avoqado.pos.cashdrawer.data.InstanteMonotonico
import com.avoqado.pos.cashdrawer.data.instanteMonotonicoAhora
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.ColaConReloj
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.RendirseRapido
import com.avoqado.pos.core.di.esRegistroDeRed
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.RespuestaHttp
import com.avoqado.pos.inventory.waste.data.esperaAntesDeReintentar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/** Una checada con lo que se manda de ella además de su fila. */
class PorSubir(
    val fila: ChecadaPendienteEntity,
    val foto: ByteArray?,
    val edadMs: Long?,
    /** En una Salida, las Entradas que tocó aquí antes ([ChecadasPendientesSql.ENTRADAS_SIN_CONFIRMAR]). Si eran repetidas lo sabe el SERVIDOR. */
    val sinConfirmar: List<String> = emptyList(),
)

/** Lo que la cola necesita de la red: mandar juntas las de UNA persona en UNA sucursal y traer la respuesta cruda. `code = 0`: nadie contestó. */
interface TransporteDeChecadas {
    suspend fun enviar(checadas: List<PorSubir>, conPrisa: Boolean): RespuestaHttp
}

/** Qué significa lo que contestó el SERVIDOR a una checada. */
sealed interface RespuestaDeChecada {
    /** Cómo quedó la persona después. null: nadie lo dijo (un SERVIDOR que no lo manda, o no contestó). */
    val ahora: ComoQuedo? get() = null

    /**
     * [cerradoA]: la Salida llegó a un turno que ya estaba cerrado a esa hora y no lo cambió; quedó anotada para el gerente. Sin [timeEntryId]:
     * es de un descanso, y su Entrada no ha llegado.
     */
    data class Subio(
        val timeEntryId: String?,
        val horas: Double? = null,
        val fotoGuardada: Boolean = false,
        val cerradoA: String? = null,
        override val ahora: ComoQuedo? = null,
    ) : RespuestaDeChecada

    /** La rechazó. [definitivo]: no se arregla sola. Si no, otra checada puede venir en camino y se reintenta [PLAZO_DE_UN_CHOQUE_MS]. */
    data class Rechazada(
        val codigo: String,
        val mensaje: String,
        val definitivo: Boolean,
        val status: Int,
        val clockOutTime: String? = null,
        /** A qué hora se tocó según el SERVIDOR (ms): la de la caja puede ir corrida. */
        val hora: Long? = null,
        override val ahora: ComoQuedo? = null,
    ) : RespuestaDeChecada

    /** Nadie contestó, o contestó algo que no dice qué pasó con ella (un 5xx, un portal). Se reintenta sin límite. */
    data class SinSaber(val codigo: String) : RespuestaDeChecada
}

/** Cómo quedó lo que alguien acaba de checar. [guardadaAqui]: todavía no la confirma el SERVIDOR; sube sola. */
data class ChecadaRegistrada(
    val horas: Double? = null,
    val fotoGuardada: Boolean = false,
    val guardadaAqui: Boolean = false,
    val sinConexion: Boolean = false,
    /** [RespuestaDeChecada.Subio.cerradoA]. */
    val cerradoA: String? = null,
)

/** Un turno que nadie cerró tarda hasta 36 h en cerrarse solo: pasado esto, lo que sigue chocando lo ve una persona. */
internal const val PLAZO_DE_UN_CHOQUE_MS = 48 * 3_600_000L

/** Lo más que la persona espera con el dedo en el botón antes de oír «se guardó en este aparato». */
internal const val PLAZO_ENFRENTE_MS = 12_000L

/** La espera más larga entre dos intentos. Una que apunta más lejos se anotó con el reloj adelantado, y ya lo corrigieron. */
private val ESPERA_MAXIMA_MS = esperaAntesDeReintentar(Int.MAX_VALUE)

/** Lo que cabe en una petición: el SERVIDOR lee hasta 50 checadas y 1 MB, y una foto crece un tercio al ir en texto. Lo demás va en la siguiente. */
private const val MAXIMO_JUNTAS = 50
private const val FOTOS_JUNTAS_BYTES = 600 * 1024

/** Cada cuánto se revisa la fila aunque nada la despierte. */
private const val PULSO_MS = 60_000L

/** Cuánto pueden separarse el reloj de pared y el que nadie mueve antes de no creerle a ninguno (WINDOWS). */
private const val DESFASE_CREIBLE_MS = 2 * 60_000L

/** Los rechazos que no se arreglan solos. Los demás con código se reintentan: otra checada puede venir en camino. */
private val DEFINITIVOS = setOf(
    "HORA_FUERA_DE_RANGO", "PERSONA_DADA_DE_BAJA", "FIRMA_INVALIDA", "ATTENDANCE_DISABLED", "SALIDA_ANTES_DE_ENTRADA", "LLAVE_REUSADA",
    "YA_TIENE_SALIDA", "SALIDA_SE_ENCIMA", "DESCANSO_POR_REVISAR", "ENTRADA_REPETIDA",
)
private const val EN_PROCESO = "CHECADA_EN_PROCESO"
private const val ENTRADA_NO_ENCONTRADA = "ENTRADA_NO_ENCONTRADA"

private val json = Json { ignoreUnknownKeys = true }

private fun JsonObject.dato(llave: String): JsonPrimitive? = this[llave] as? JsonPrimitive
private fun JsonObject.texto(llave: String): String? = dato(llave)?.contentOrNull?.takeIf { it.isNotBlank() }
internal fun enMs(iso: String?): Long? = runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull()

private fun JsonObject.comoQuedo(): ComoQuedo? {
    val ahora = this["ahora"] as? JsonObject ?: return null
    val leidoEn = ahora.dato("leidoEn")?.longOrNull ?: return null
    val turno = when (val t = ahora["turno"]) {
        JsonNull -> null
        is JsonObject -> TurnoRecordado(
            t.texto("clockInTime") ?: return null, t.texto("timeEntryId"), t.texto("llaveEntrada"), enDescanso = t.texto("descanso") != null, t.texto("descanso"),
            vigenteHasta = if (t["vigenteHasta"] == JsonNull) SIN_LIMITE else enMs(t.texto("vigenteHasta")),
        )
        else -> return null
    }
    return ComoQuedo(turno, leidoEn)
}

/**
 * Lo que contestó el SERVIDOR a cada una de [filas], hasta la primera que no se sabe cómo quedó: ahí se detuvo, y de las que siguen no se dice
 * nada (no esperan por ella: si ésa ya había chocado, suben en la siguiente petición). Si no contestó él, no se sabe de ninguna.
 */
internal fun leerRespuestas(r: RespuestaHttp, filas: List<ChecadaPendienteEntity>): List<RespuestaDeChecada> {
    val dichas = if (r.code !in 200..299) null else runCatching { (json.parseToJsonElement(r.body) as? JsonObject)?.get("checadas") as? JsonArray }.getOrNull()
    // Un 2xx sin la lista no confirma nada: es el portal del WiFi o un proxy.
    val porLlave = dichas?.mapNotNull { it as? JsonObject }?.associateBy { it.texto("llave") }
        ?: return filas.map { RespuestaDeChecada.SinSaber(if (r.code in 200..299) "SIN_CONFIRMACION" else "HTTP_${r.code}") }
    return buildList {
        for (f in filas) {
            val dicha = porLlave[f.llave]
            val status = dicha?.dato("status")?.intOrNull
            add(
                if (dicha == null || status == null) RespuestaDeChecada.SinSaber("SIN_CONFIRMACION")
                else leerRespuestaDeChecada(RespuestaHttp(status, dicha["cuerpo"].toString()), TipoDeChecada.valueOf(f.tipo)),
            )
            if (last() is RespuestaDeChecada.SinSaber) break
        }
    }
}

internal fun leerRespuestaDeChecada(r: RespuestaHttp, tipo: TipoDeChecada): RespuestaDeChecada {
    val cuerpo = runCatching { json.parseToJsonElement(r.body) as? JsonObject }.getOrNull()
    if (r.code in 200..299) {
        val turno = cuerpo?.texto("timeEntryId")
        val guardado = tipo.esDeDescanso && cuerpo?.dato("guardado")?.booleanOrNull == true
        if (cuerpo == null || (turno == null && !guardado)) return RespuestaDeChecada.SinSaber("SIN_CONFIRMACION")
        return RespuestaDeChecada.Subio(
            turno, cuerpo.dato("totalHours")?.doubleOrNull, cuerpo.dato("fotoGuardada")?.booleanOrNull == true,
            cerradoA = cuerpo.texto("hora").takeIf { cuerpo.dato("salidaNoUsada")?.booleanOrNull == true },
            ahora = cuerpo.comoQuedo(),
        )
    }
    val codigo = cuerpo?.texto("code")
    val esDeForma = codigo == null && r.code == 400 && cuerpo?.texto("message") != null
    if (r.code !in 400..499 || r.code == 429 || codigo == EN_PROCESO || (codigo == null && !esDeForma)) {
        return RespuestaDeChecada.SinSaber(codigo ?: "HTTP_${r.code}")
    }
    val detalles = cuerpo?.get("details") as? JsonObject
    return RespuestaDeChecada.Rechazada(
        codigo = codigo ?: "HTTP_${r.code}",
        mensaje = cuerpo?.texto("message") ?: "No se pudo registrar esta checada.",
        definitivo = esDeForma || codigo in DEFINITIVOS,
        status = r.code,
        clockOutTime = detalles?.texto("clockOutTime"),
        hora = enMs(detalles?.texto("hora")),
        ahora = detalles?.comoQuedo(),
    )
}

/** Las que el SERVIDOR ya rechazó y las que hablan de una de ésas: no detienen a las demás. */
private fun atoradas(filas: List<ChecadaPendienteEntity>): Set<String> = buildSet {
    for (f in filas) if (f.primerChoqueEn != null || f.soloNombraA(this)) add(f.llave)
}

private val ChecadaPendienteEntity.entraOSale get() = !TipoDeChecada.valueOf(tipo).esDeDescanso

/** No sabe de otro turno que del de una de esas entradas: sin ella no hay a quién cerrar. Un descanso no la necesita: el SERVIDOR lo guarda. */
private fun ChecadaPendienteEntity.soloNombraA(entradas: Set<String>) = entraOSale && timeEntryId == null && llaveEntrada in entradas

/**
 * Cuáles suben juntas de UNA persona, en el orden en que tocó; vacío si hay que esperar. Una sin respuesta detiene a las suyas (el orden es la
 * historia de su turno); una que ya chocó, sólo a las que no nombran otro turno. Si checó en dos sucursales, las de cada una van aparte.
 */
internal fun lasQueSuben(filas: List<ChecadaPendienteEntity>, ahora: Long): List<ChecadaPendienteEntity> {
    val atoradas = atoradas(filas)
    val juntas = mutableListOf<ChecadaPendienteEntity>()
    for (f in filas) {
        if (f.soloNombraA(atoradas)) continue
        if (f.proximoIntentoEn in ahora + 1..ahora + ESPERA_MAXIMA_MS) {
            if (f.llave in atoradas) continue else break
        }
        if (juntas.size == MAXIMO_JUNTAS || (juntas.isNotEmpty() && f.venueId != juntas[0].venueId)) break
        juntas += f
    }
    return juntas
}

/** Empezó después de que se tocó [f]. Sólo decide si [f] no nombra el turno que se ve. */
private fun TurnoRecordado.empezoDespuesDe(f: ChecadaPendienteEntity) = (enMs(clockInTime) ?: 0) > f.ocurrioAt

/** El descanso [f] es del turno que enseñaba la hoja, o termina el que está abierto, o, como lo acomoda el SERVIDOR, es del que ya había empezado. */
private fun TurnoRecordado.esDe(f: ChecadaPendienteEntity) =
    (f.descanso != null && f.descanso == descanso) || (f.timeEntryId != null && f.timeEntryId == timeEntryId) ||
        (f.llaveEntrada != null && f.llaveEntrada == llaveEntrada) || !empezoDespuesDe(f)

/** [this] después de lo que se tocó en [f]. */
internal fun TurnoRecordado?.tras(f: ChecadaPendienteEntity): TurnoRecordado? = when (TipoDeChecada.valueOf(f.tipo)) {
    // La confirmación de una que ya se conoce no termina el descanso que empezó mientras tanto.
    TipoDeChecada.ENTRADA ->
        this?.takeIf { it.llaveEntrada == f.llave || it.empezoDespuesDe(f) } ?: TurnoRecordado(Instant.ofEpochMilli(f.ocurrioAt).toString(), llaveEntrada = f.llave)
    // Sale de los que nombra; si no nombra ninguno que se sepa, del que ya había empezado.
    TipoDeChecada.SALIDA -> this?.takeUnless {
        (f.llaveEntrada != null && it.llaveEntrada == f.llaveEntrada) ||
            if (f.timeEntryId != null && it.timeEntryId != null) it.timeEntryId == f.timeEntryId else !it.empezoDespuesDe(f)
    }
    TipoDeChecada.INICIO_DESCANSO -> if (this?.esDe(f) == true) copy(enDescanso = true, descanso = f.llave) else this
    // Termina el que haya, lo nombre o no.
    TipoDeChecada.FIN_DESCANSO -> if (this?.esDe(f) == true) copy(enDescanso = false, descanso = null) else this
}

/**
 * Cómo está alguien según esta caja: lo último que le dijo el SERVIDOR ([turno], que ya cuenta hasta el toque [hasta]) y encima lo que tocó aquí
 * después, en el orden en que lo tocó. Nunca se acomoda un toque dentro de una respuesta que no se sabe si lo contaba (hz:47a60776:D7).
 *
 * Una Salida que él no ha aceptado ([salidas]) también cuenta: quien ya la marcó no la marca otra vez, más tarde (hz:5930cb52:D2). Con la hora que
 * él le calculó: la de la caja puede ir corrida, y el turno trae la del SERVIDOR (Codex r8).
 */
internal fun turnoConLoGuardado(turno: TurnoRecordado?, hasta: Long, salidas: Map<String, Long>, filas: List<ChecadaPendienteEntity>): TurnoRecordado? =
    filas.fold(turno) { t, f ->
        val hora = salidas[f.llave]
        if (f.orden > hasta) t.tras(f) else if (hora != null) t.tras(f.copy(ocurrioAt = hora)) else t
    }

/**
 * Cuánto lleva esperando una checada, medido con el reloj que nadie mueve a mano; null si no se puede saber (el aparato se reinició) y
 * entonces manda la hora del toque. WINDOWS no dice en qué arranque va: ahí vale sólo dentro del mismo proceso (`p:`) y si los dos relojes
 * cuentan lo mismo (el suyo puede no contar lo que la PC estuvo suspendida).
 */
internal fun edadDeLaChecada(ocurrioAt: Long, entonces: InstanteMonotonico?, ahora: InstanteMonotonico, ahoraMs: Long): Long? {
    if (entonces == null || entonces.arranque != ahora.arranque) return null
    val espera = (ahora.ms - entonces.ms).takeIf { it >= 0 } ?: return null
    val creible = !entonces.arranque.startsWith("p:") || abs(ahoraMs - ocurrioAt - espera) < DESFASE_CREIBLE_MS
    return espera.takeIf { creible }
}

/** El arranque del aparato (`boot_id`); si no se puede leer (WINDOWS), el de este proceso. */
private val PROCESO = "p:${UUID.randomUUID()}"
private fun instanteDeLaChecada(): InstanteMonotonico =
    instanteMonotonicoAhora().let { if (it.arranque.startsWith("t")) it.copy(arranque = PROCESO) else it }

/**
 * La fila de checadas del aparato (hz:45c542ef:D4): guarda cada una ANTES de tocar la red y la sube, en orden por persona.
 *
 * - Vive con el PROCESO, no con la sesión: la firma de cada fila dice de quién es, así que sube con cualquiera adentro o con nadie, y no
 *   detiene «Cambiar usuario» ni cerrar sesión.
 * - Una persona no espera a otra. No es un `SyncIntentType`: ahí sólo sube lo de quien tiene la sesión.
 * - Nada se borra solo: lo que el SERVIDOR no acepta va a «Checadas» en «Operaciones por revisar».
 */
@Singleton
class ColaDeChecadas @Inject constructor(
    private val dao: ChecadasPendientesDao,
    private val transporte: TransporteDeChecadas,
    private val memoria: MemoriaDelChecador,
    private val red: ConnectivityMonitor,
) {
    internal var reloj: () -> Long = System::currentTimeMillis
    internal var instante: () -> InstanteMonotonico = ::instanteDeLaChecada
    internal var plazoEnfrente = PLAZO_ENFRENTE_MS

    /** Más larga que la hoja del checador: cerrarla no detiene lo que va en camino. */
    internal var alcance = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val arrancada = AtomicBoolean()

    /** La sucursal de la sesión: de ella se cuentan y se enseñan las rechazadas. La pone al día `AppState`. */
    val sucursal = MutableStateFlow<String?>(null)

    private val candados = ConcurrentHashMap<String, Mutex>()
    private val esperando = ConcurrentHashMap<String, CompletableDeferred<RespuestaDeChecada?>>()
    private val juntos = Mutex()

    /** La última Entrada o Salida de cada quien que ya subió, por el orden en que las tocó. De las que siguen por subir, lo dice su fila. */
    private val ultimaSubida = HashMap<Pair<String, String>, ChecadaPendienteEntity>()

    /** Lo que recuerda la caja y lo que sigue por subir: [anotar] los cambia juntos y la hoja los lee juntos. */
    internal suspend inline fun <T> deUnaVez(leer: () -> T): T = juntos.withLock(action = leer)

    private fun hayInternet() = red.isConnected.value && red.isServerReachable.value

    /** Desde el arranque del proceso: sube al volver la red y cada minuto. */
    fun start() {
        if (!arrancada.compareAndSet(false, true)) return
        alcance.launch {
            combine(red.isConnected, red.isServerReachable) { conectado, contesta -> conectado && contesta }.distinctUntilChanged().collect {
                if (it) seguro { dao.soltarEsperas(); subirTodo() }
            }
        }
        alcance.launch {
            while (isActive) {
                delay(PULSO_MS)
                seguro { subirTodo() }
            }
        }
    }

    /**
     * Lo que alguien acaba de tocar. Primero al disco (si no se puede, lanza y no manda nada) y luego a la red, con la persona esperando a lo más
     * [PLAZO_ENFRENTE_MS]. Un rechazo sale como [ErrorDelServidor] con su `llave`: la fila sigue su curso salvo que la hoja, si todavía es
     * de esa persona, se lo diga y la quite ([quitar]).
     */
    suspend fun checar(nueva: ChecadaPendienteEntity): Result<ChecadaRegistrada> {
        val tocada = instante()
        val fila = deUnaVez {
            val suya = if (nueva.tipo == TipoDeChecada.SALIDA.name) entradaDeAntes(nueva) else nueva.llaveEntrada
            nueva.copy(arranque = tocada.arranque, instanteMs = tocada.ms, llaveEntrada = suya).also { dao.guardar(it) }
        }
        return when (val r = mandarYEsperar(fila.llave, fila.staffId)) {
            is RespuestaDeChecada.Subio -> Result.success(ChecadaRegistrada(r.horas, r.fotoGuardada, cerradoA = r.cerradoA))
            is RespuestaDeChecada.Rechazada ->
                // Su Entrada puede venir en camino: no es un error de quien está enfrente.
                if (r.codigo == ENTRADA_NO_ENCONTRADA && (fila.timeEntryId == null || fila.llaveEntrada != null)) {
                    Result.success(ChecadaRegistrada(guardadaAqui = true))
                } else {
                    Result.failure(ErrorDelServidor(r.mensaje, r.codigo, r.status, r.clockOutTime, fila.llave))
                }
            is RespuestaDeChecada.SinSaber, null -> Result.success(ChecadaRegistrada(guardadaAqui = true, sinConexion = !hayInternet()))
        }
    }

    /** La última Entrada o Salida que tocó aquí la persona de [f] y sigue por subir. Lo que le rechazaron no cuenta: es como si no lo hubiera tocado. */
    private suspend fun ultimaPorSubir(f: ChecadaPendienteEntity) = dao.pendientesDe(f.staffId).lastOrNull { it.venueId == f.venueId && it.entraOSale }

    /** La Entrada que tocó aquí justo antes de esa Salida. Si ya subió y la hoja no enseñaba ningún turno, el suyo ya terminó. */
    private suspend fun entradaDeAntes(salida: ChecadaPendienteEntity): String? {
        val subida = ultimaSubida[salida.venueId to salida.staffId]
        val ultima = listOfNotNull(subida, ultimaPorSubir(salida)).maxByOrNull { it.orden }?.takeIf { it.tipo == TipoDeChecada.ENTRADA.name }
        val vale = if (ultima === subida) salida.timeEntryId != null || salida.llaveEntrada == subida?.llave else ultima?.timeEntryId == null
        return ultima?.llave?.takeIf { vale } ?: salida.llaveEntrada?.takeIf { dao.porLlave(it)?.estado != EstadoDeChecada.REVISION }
    }

    /** Sube ya lo que esa persona tocó aquí, también lo que chocó, y la espera a lo más [PLAZO_ENFRENTE_MS]. */
    suspend fun alDia(staffId: String) {
        dao.soltarEsperasDe(staffId)
        val subida = alcance.launch { seguro { subirLoDe(staffId, conPrisa = true) } }
        withTimeoutOrNull(plazoEnfrente) { subida.join() }
    }

    suspend fun tieneAlgo(venueId: String, staffId: String): Boolean = suyas(venueId, staffId).isNotEmpty()

    /** Tocó algo aquí y el SERVIDOR no le ha contestado: lo que él diga de ella puede no contarlo. */
    suspend fun leFalta(venueId: String, staffId: String): Boolean {
        val hasta = memoria.hasta(venueId, staffId)
        return suyas(venueId, staffId).any { it.orden > hasta }
    }

    /** El turno de [persona] como lo sabe esta caja ([turnoConLoGuardado]). */
    suspend fun turnoAhora(venueId: String, persona: PersonaRecordada): TurnoRecordado? =
        turnoConLoGuardado(persona.turno, persona.hasta, persona.salidas, suyas(venueId, persona.staffId))

    private suspend fun suyas(venueId: String, staffId: String) = dao.pendientesDe(staffId).filter { it.venueId == venueId }

    /** Tocó su Entrada aquí y el SERVIDOR todavía no la acepta: puede andar en un descanso que ni él ni la hoja ven. */
    suspend fun entradaEnEspera(venueId: String, staffId: String): Boolean =
        suyas(venueId, staffId).any { it.tipo == TipoDeChecada.ENTRADA.name && it.timeEntryId == null }

    // -- «Checadas», en «Operaciones por revisar» --

    /** El aviso y la lista salen de aquí: si cada uno leía su sucursal, tras cambiarla la lista seguía en la anterior. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val porRevisar: Flow<List<ChecadaPendienteEntity>> = sucursal.flatMapLatest { it?.let(dao::enRevision) ?: flowOf(emptyList()) }

    /** Lo que contestó el SERVIDOR; null si no alcanzó a contestar (sigue en la fila). */
    suspend fun reintentar(llave: String): RespuestaDeChecada? {
        val fila = dao.porLlave(llave) ?: return null
        dao.reintentar(llave)
        return mandarYEsperar(llave, fila.staffId)
    }

    /** Fuera de la caja: la descartó quien revisa, o la hoja ya le dijo a la persona por qué no se registró. */
    suspend fun quitar(llave: String) {
        val fila = dao.porLlave(llave) ?: return
        candado(fila.staffId).withLock { deUnaVez { dao.quitar(llave) } }
    }

    // -- Subir --

    private fun candado(staffId: String) = candados.getOrPut(staffId) { Mutex() }

    private suspend fun mandarYEsperar(llave: String, staffId: String): RespuestaDeChecada? {
        val espera = CompletableDeferred<RespuestaDeChecada?>()
        esperando[llave] = espera
        try {
            alcance.launch {
                try {
                    seguro { subirLoDe(staffId, conPrisa = true) }
                } finally {
                    espera.complete(null)   // no le tocó: espera detrás de otra suya
                }
            }
            return withTimeoutOrNull(plazoEnfrente) { espera.await() }
        } finally {
            esperando.remove(llave)
        }
    }

    private suspend fun subirTodo() {
        for (staffId in dao.personasConPendientes()) {
            if (!hayInternet()) return
            seguro { subirLoDe(staffId, conPrisa = false) }
        }
    }

    /** El único camino por el que sube algo: al tocarlo, al poner el PIN y sola. */
    private suspend fun subirLoDe(staffId: String, conPrisa: Boolean) = candado(staffId).withLock {
        while (true) {
            val pendientes = dao.pendientesDe(staffId)
            val juntas = conSuFoto(lasQueSuben(pendientes, reloj())).ifEmpty { return@withLock }
            val filas = juntas.map { it.fila }
            val dichas = filas.zip(leerRespuestas(transporte.enviar(juntas, conPrisa), filas))
            deUnaVez {
                // Primero cómo quedó y hasta qué toque lo cuenta, en una sola escritura; luego las filas. Si la app muere en medio, ninguno se cuenta dos veces.
                val contestadas = dichas.takeWhile { it.second !is RespuestaDeChecada.SinSaber }
                contestadas.lastOrNull { it.second.ahora != null }?.second?.ahora
                    ?.let {
                        val turno = it.turno?.enElRelojDeLaCaja(it.leidoEn, reloj())
                        memoria.quedo(filas[0].venueId, staffId, ComoQuedo(turno, it.leidoEn, contestadas.last().first.orden, salidasSinAceptar(pendientes, contestadas)))
                    }
                for ((f, r) in dichas) anotar(f, r)?.let { esperando[f.llave]?.complete(it) }   // siempre, aunque ya nadie espere
            }
        }
    }

    /**
     * Las Salidas que el SERVIDOR no ha aceptado, de los toques que su respuesta ya cuenta ([ComoQuedo.hasta]), con la hora que él les calculó. A la que
     * no le tocó subir (habla de una Entrada que chocó) no se la ha dicho: la de la caja. Una ya aceptada no está, aunque su fila siga en el disco.
     */
    private fun salidasSinAceptar(pendientes: List<ChecadaPendienteEntity>, contestadas: List<Pair<ChecadaPendienteEntity, RespuestaDeChecada>>): Map<String, Long> {
        val ultima = contestadas.last().first
        val yaContaba = memoria.hasta(ultima.venueId, ultima.staffId)
        val deAntes = memoria.salidas(ultima.venueId, ultima.staffId)
        val dichas = contestadas.associate { (f, r) -> f.llave to r }
        return pendientes.filter { it.tipo == TipoDeChecada.SALIDA.name && it.orden <= maxOf(ultima.orden, yaContaba) }.mapNotNull { f ->
            when (val r = dichas[f.llave]) {
                null -> (deAntes[f.llave] ?: f.ocurrioAt.takeIf { f.orden > yaContaba })?.let { f.llave to it }
                is RespuestaDeChecada.Rechazada -> if (r.definitivo) null else f.llave to (r.hora ?: f.ocurrioAt)
                else -> null
            }
        }.toMap()
    }

    /** Las primeras de [filas] que caben juntas con su foto: una, por lo menos. */
    private suspend fun conSuFoto(filas: List<ChecadaPendienteEntity>): List<PorSubir> {
        var bytes = 0
        return buildList {
            for (f in filas) {
                val foto = dao.foto(f.llave)
                bytes += foto?.size ?: 0
                if (isNotEmpty() && bytes > FOTOS_JUNTAS_BYTES) break
                val deAntes = if (f.tipo == TipoDeChecada.SALIDA.name) dao.entradasSinConfirmar(f.llave, f.venueId, f.staffId) else emptyList()
                add(PorSubir(f, foto, edad(f), deAntes))
            }
        }
    }

    private fun edad(f: ChecadaPendienteEntity): Long? {
        val tocada = f.arranque?.let { a -> f.instanteMs?.let { InstanteMonotonico(a, it) } }
        return edadDeLaChecada(f.ocurrioAt, tocada, instante(), reloj())
    }

    /** Lo que se le dice a quien espera. `null`: sigue por subir. */
    private suspend fun anotar(f: ChecadaPendienteEntity, r: RespuestaDeChecada): RespuestaDeChecada? {
        val ahora = reloj()
        val reintento = ahora + esperaAntesDeReintentar(f.intentos + 1)
        when (r) {
            is RespuestaDeChecada.Subio -> {
                if (f.tipo == TipoDeChecada.ENTRADA.name) dao.yaEstaSuEntrada(f.llave)
                if (f.entraOSale && r.timeEntryId != null) {
                    ultimaSubida.merge(f.venueId to f.staffId, f) { antes, esta -> maxOf(antes, esta, compareBy { it.orden }) }
                    dao.lasDeAntesYaAcabaron(f.llave, f.venueId, f.staffId, r.timeEntryId)
                }
                dao.borrar(f.llave)
            }
            is RespuestaDeChecada.Rechazada -> {
                // Nombraba una Entrada que se rechazó en esta misma respuesta: ya no la nombra, y sube otra vez.
                if (r.codigo == ENTRADA_NO_ENCONTRADA && dao.porLlave(f.llave)?.llaveEntrada != f.llaveEntrada) return null
                val desde = f.primerChoqueEn?.takeIf { it <= ahora } ?: ahora   // en el futuro: la anotó un reloj adelantado
                // Su Entrada sigue por subir aquí: mientras, no se le acaba el plazo.
                val vieneEnCamino = r.codigo == ENTRADA_NO_ENCONTRADA && f.llaveEntrada?.let { dao.porLlave(it) }?.estado == EstadoDeChecada.PENDIENTE
                if (r.definitivo || (ahora - desde >= PLAZO_DE_UN_CHOQUE_MS && !vieneEnCamino)) {
                    dao.aRevision(f.llave, r.codigo, r.mensaje)
                } else {
                    dao.aplazar(f.llave, reintento, desde, r.codigo, r.mensaje)
                    if (vieneEnCamino) return null
                }
            }
            is RespuestaDeChecada.SinSaber -> dao.aplazar(f.llave, reintento, null, r.codigo, null)
        }
        return r
    }

    /** Un disco que falla a media subida no tira la app: la fila sigue ahí y se intenta en el siguiente pulso. */
    private suspend fun seguro(bloque: suspend () -> Unit) {
        try {
            bloque()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "La fila de checadas falló: ${e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val TAG = "ColaDeChecadas"
    }
}

/** `POST /mobile/venues/:venueId/time-clock/registrar-juntas`. No pide sesión: la persona sale de la firma. */
@Singleton
class TransporteHttpDeChecadas @Inject constructor(client: OkHttpClient) : TransporteDeChecadas {
    // El cuerpo lleva la firma y la foto: no se registra.
    private val client = client.newBuilder().apply { interceptors().removeAll { esRegistroDeRed(it) } }.build()

    private fun cuerpoDe(p: PorSubir) = buildJsonObject {
        val fila = p.fila
        put("tipo", fila.tipo)
        put("llave", fila.llave)
        put("firma", fila.firma)
        put("ocurrioAt", Instant.ofEpochMilli(fila.ocurrioAt).toString())
        p.edadMs?.let { put("edadMs", it) }
        // La llave de su Entrada va con otro nombre si además lleva el turno: el SERVIDOR rechaza `timeEntryId` y `llaveEntrada` juntos.
        val conTurno = fila.tipo != TipoDeChecada.ENTRADA.name && fila.timeEntryId != null
        if (conTurno) put("timeEntryId", fila.timeEntryId)
        fila.llaveEntrada?.let { put(if (conTurno) "entradaDeAntes" else "llaveEntrada", it) }
        if (p.sinConfirmar.isNotEmpty()) putJsonArray("entradasSinConfirmar") { p.sinConfirmar.forEach { add(it) } }
        fila.descanso?.let { put("descanso", it) }
        // Esta app sabe que un descanso puede quedar guardado sin su Entrada: el SERVIDOR no le pide reintentarlo.
        if (TipoDeChecada.valueOf(fila.tipo).esDeDescanso) put("sinEsperar", true)
        fila.nota?.let { put("nota", it) }
        p.foto?.let { put("checkInPhoto", Base64.getEncoder().encodeToString(it)) }
    }

    override suspend fun enviar(checadas: List<PorSubir>, conPrisa: Boolean): RespuestaHttp {
        val cuerpo = buildJsonObject { putJsonArray("checadas") { checadas.forEach { add(cuerpoDe(it)) } } }.toString()
        val request = Request.Builder()
            .url("${ApiConstants.BASE_URL}/mobile/venues/${checadas[0].fila.venueId}/time-clock/registrar-juntas")
            // Un 500 de una checada no deja a toda la caja «Sin conexión», y su 403 lo dice la hoja, no una ventana.
            .tag(ColaConReloj::class.java, ColaConReloj)
            .header(ForbiddenInterceptor.BACKGROUND_HEADER, "1")
            .apply { if (conPrisa) header(RendirseRapido.HEADER, "1") }
            .post(cuerpo.toRequestBody("application/json".toMediaType()))
            .build()
        return withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { RespuestaHttp(it.code, it.body?.string().orEmpty()) }
            } catch (e: IOException) {
                Log.w("⏰", "Checada sin respuesta: ${e.javaClass.simpleName}")
                RespuestaHttp(0, "")
            }
        }
    }
}
