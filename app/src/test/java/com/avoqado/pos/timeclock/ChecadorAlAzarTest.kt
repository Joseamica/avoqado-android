package com.avoqado.pos.timeclock

import com.avoqado.pos.cashdrawer.data.InstanteMonotonico
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.dactilar.AlmacenEnMemoria
import com.avoqado.pos.timeclock.data.ColaDeChecadas
import com.avoqado.pos.timeclock.data.ErrorDelServidor
import com.avoqado.pos.timeclock.data.MemoriaDelChecador
import com.avoqado.pos.timeclock.data.PLAZO_ENFRENTE_MS
import com.avoqado.pos.timeclock.data.TimeEntryRepository
import com.avoqado.pos.timeclock.data.TipoDeChecada
import com.avoqado.pos.timeclock.data.TransporteHttpDeChecadas
import com.avoqado.pos.timeclock.data.model.StaffData
import com.avoqado.pos.timeclock.presentation.ofreceRegreso
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CountDownLatch
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Días al azar de una persona en dos cajas (hz:47a60776:D7): se va el internet, se pierden peticiones y respuestas, la app se cierra, alguien
 * mueve el reloj de una caja, la caja se reinicia, el sistema da el turno por olvidado y el gerente quita un descanso, cierra el turno o cambia a qué
 * hora se da por olvidado. La caja B es WINDOWS: no sabe en qué arranque va. Tras poner el PIN, la hoja dice una de dos cosas:
 *
 * 1. El SERVIDOR contestó con todo lo que esa caja tenía de ella: lo que él dice, tal cual.
 * 2. No contestó: lo último que le dijo a esa caja, más lo que se tocó en ella después, en ese orden. «Lo último» es lo que él leyó al último, aunque
 *    haya llegado antes que otra respuesta. Y el turno acaba a la hora de verdad en que él lo da por olvidado, diga lo que diga el reloj de la caja.
 */
class ChecadorAlAzarTest {
    /** [vigente]: cuándo lo dará el SERVIDOR por olvidado; null: nunca, o todavía no lo conoce. */
    private data class Estado(val id: String?, val llave: String?, val entrada: Long, val descanso: String? = null, val vigente: Long? = null) {
        fun esEl(e: Estado) = (id != null && id == e.id) || (llave != null && llave == e.llave)
    }

    /**
     * Un toque que el SERVIDOR no le ha aceptado a esa caja. [veia]: el turno que enseñaba la hoja. [hora]: la que dice la caja, hasta que él la
     * rechaza y dice la suya; con ella se sabe si es de antes o de después de que empezó un turno que el toque no nombra.
     */
    private class Toque(val llave: String, val tipo: TipoDeChecada, val veia: Estado?, var hora: Long, var choco: Boolean = false)

    private fun Estado?.tras(t: Toque): Estado? = when (t.tipo) {
        // La que él ya conoce (la respuesta se perdió, y al repetirlas contestó cómo está ahora) sigue siendo la misma.
        TipoDeChecada.ENTRADA -> if (t.choco || this?.llave == t.llave || (this != null && entrada > t.hora)) this else Estado(null, t.llave, t.hora)
        // Si salió de una Entrada que resultó repetida, o la hoja no le enseñaba ninguna, salió del turno que ya estaba abierto (hz:5930cb52:D2).
        TipoDeChecada.SALIDA -> takeUnless { this != null && (t.veia?.id == null || esEl(t.veia)) && esSuyo(t) }
        TipoDeChecada.INICIO_DESCANSO -> if (esSuyo(t)) this!!.copy(descanso = t.llave) else this
        TipoDeChecada.FIN_DESCANSO -> if (esSuyo(t) || (this?.descanso != null && descanso == t.veia?.descanso)) this!!.copy(descanso = null) else this
    }
    private fun Estado?.esSuyo(t: Toque) = this != null && ((t.veia != null && esEl(t.veia)) || entrada <= t.hora)

    /**
     * El SERVIDOR, con su regla de verdad en chico: `checadaDeCampo.service.ts` y `toquesDeDescanso.ts`. [dura]: cuándo da un turno por olvidado.
     * [termina]: su horario de hoy, si tiene.
     */
    private class Servidor(var ahora: Long, var dura: Long?, var termina: Long?) {
        /** [auto]: lo cerró el sistema, con la salida de su horario o en 0 horas, y su [limite] ya no cambia. */
        class Turno(val id: String, val llave: String?, val entrada: Long) {
            var limite: Long? = null
            var salida: Long? = null
            var llaveSalida: String? = null
            var salioEn: String? = null
            var auto = false
        }
        class Marca(val llave: String, val inicio: Boolean, val hora: Long, val nombra: String?, var cuenta: Boolean = true)

        val turnos = mutableListOf<Turno>()
        private val marcas = LinkedHashMap<String, Marca>()
        /** Con qué turno salió quien había tocado esa Entrada repetida. */
        private val repetidas = HashMap<String, Turno>()
        /** Los descansos que quitó el gerente: a qué hora empezaban y cuándo los quitó. */
        private val quitados = mutableListOf<Pair<Long, Long>>()
        private var lecturas = 0L
        /** Cómo quedó ella en lo último que contestó, y qué número de lectura fue. */
        var dicho: Pair<Long, Estado?> = 0L to null
            private set

        fun abierto() = turnos.singleOrNull { it.salida == null }
        private fun enOrden(t: Turno): List<Pair<Marca, Long>> = marcas.values.map { m ->
            val suyo = m.nombra?.let { marcas[it] }?.takeIf { !m.inicio && it.inicio }?.hora
            Triple(m, maxOf(m.hora, suyo ?: 0), if (m.inicio) 1 else if (suyo != null && suyo >= m.hora) 2 else 0)
        }.filter { it.second >= t.entrada && it.second < (if (t.auto) t.limite!! else t.salida ?: Long.MAX_VALUE) }
            .sortedWith(compareBy({ it.second }, { it.third }, { it.first.llave })).map { it.first to it.second }
        fun descanso(t: Turno): Marca? = enOrden(t).lastOrNull()?.first?.takeIf { it.inicio && it.cuenta }
        /** El que ya pasó su hora no está abierto, aunque el sistema todavía no lo cierre: leer no cierra nada. */
        private fun vigente() = abierto()?.takeIf { ahora < (limiteDe(it) ?: Long.MAX_VALUE) }
        fun estado(): Estado? = vigente()?.let { Estado(it.id, it.llave, it.entrada, descanso(it)?.llave, limiteDe(it)) }
        private fun finDeSuHorario(t: Turno) = termina?.takeIf { it > t.entrada }
        private fun limiteDe(t: Turno): Long? {
            if (t.auto) return t.limite
            val base = t.entrada + (dura ?: return null)
            return finDeSuHorario(t)?.takeIf { it > base }?.plus(60 * 60_000) ?: base
        }
        private fun leidoEn() = ahora * 1_000 + (++lecturas).also { dicho = it to estado() }

        /** Lo que ya estaba sin regreso se queda así: nada lo estira después. */
        fun quitaElDescanso() {
            val t = abierto() ?: return
            val suyo = descanso(t) ?: return
            enOrden(t).zipWithNext().filter { (a, b) -> a.first.inicio && b.first.inicio }.forEach { it.first.first.cuenta = false }
            suyo.cuenta = false
            quitados += suyo.hora to ahora
        }
        /** Un inicio que sube después y es de antes de que el gerente corrigiera ese tramo (`correccionQueLoTapa`). */
        private fun loTapa(hora: Long): Boolean {
            val bordes = turnos.flatMap { listOfNotNull(it.entrada, it.salida?.takeUnless { _ -> it.auto }) }
            val de = (bordes.filter { it <= hora }.maxOrNull() ?: 0) / 60_000 * 60_000
            val a = bordes.filter { it > hora }.minOrNull() ?: Long.MAX_VALUE
            return quitados.any { (empezaba, quitado) -> quitado > hora && empezaba in de until a }
        }
        fun cierraElTurno() { abierto()?.salida = ahora }
        private fun cierraElOlvidado(): Turno? = abierto()?.takeIf { it != vigente() }?.apply {
            limite = limiteDe(this)
            salida = finDeSuHorario(this) ?: entrada
            auto = true
        }

        private fun iso(ms: Long) = Instant.ofEpochMilli(ms).toString()
        private fun JsonObjectBuilder.comoQuedo() = putJsonObject("ahora") {
            val t = vigente()
            if (t == null) put("turno", JsonNull) else putJsonObject("turno") {
                put("timeEntryId", t.id); put("clockInTime", iso(t.entrada)); put("llaveEntrada", t.llave)
                put("descanso", descanso(t)?.llave); put("vigenteHasta", limiteDe(t)?.let(::iso))
            }
            put("leidoEn", leidoEn())
        }

        /** [caja]: la que la manda, y lo que dice su reloj (`x-device-time`). */
        fun registrar(c: JsonObject, caja: Pair<String, Long>): Pair<Int, JsonObject> {
            fun texto(k: String) = c[k]?.jsonPrimitive?.contentOrNull
            val llave = texto("llave")!!
            val espera = c["edadMs"]?.jsonPrimitive?.longOrNull ?: (caja.second - Instant.parse(texto("ocurrioAt")!!).toEpochMilli())
            val hora = ahora - espera
            // Lo cierra en la misma transacción en que guarda el toque: si lo rechaza, el turno olvidado sigue abierto.
            var cerrado: Turno? = null
            fun rechaza(status: Int, codigo: String): Pair<Int, JsonObject> {
                cerrado?.apply { salida = null; auto = false; limite = null }
                return status to buildJsonObject {
                    put("message", "No se pudo."); put("code", codigo); putJsonObject("details") { if (espera >= 0) put("hora", iso(hora)); comoQuedo() }
                }
            }
            fun queda(status: Int, t: Turno?, noUsada: Boolean = false) = status to buildJsonObject {
                if (t != null) put("timeEntryId", t.id) else put("guardado", true)
                if (noUsada) put("salidaNoUsada", true)
                put("hora", iso(if (noUsada) t!!.salida!! else hora))
                comoQuedo()
            }
            if (espera < 0) return rechaza(422, "HORA_FUERA_DE_RANGO")
            when (texto("tipo")) {
                "ENTRADA" -> {
                    turnos.find { it.llave == llave }?.let { return queda(200, it) }
                    if (repetidas[llave]?.let { it.entrada <= hora } == true) return rechaza(409, "ENTRADA_REPETIDA")
                    cerrado = cierraElOlvidado()
                    if (abierto() != null) return rechaza(409, "YA_TIENE_ENTRADA")
                    val encimada = turnos.filter { it.salida!! > hora }.maxByOrNull { it.salida!! }
                    val suTurno = encimada ?: turnos.filter { it.entrada <= hora }.maxByOrNull { it.entrada }?.takeIf { it.salida == it.entrada }
                    if (suTurno?.auto == true && hora in suTurno.entrada until suTurno.limite!!) return rechaza(409, "YA_TIENE_ENTRADA")
                    // Una Salida por error y su Entrada segundos después, en la misma caja: la petición de la Salida pudo tardar más.
                    val pegada = encimada != null && encimada.entrada <= hora && encimada.salioEn == caja.first && hora >= encimada.salida!! - 60_000
                    if (encimada != null && !pegada) return rechaza(409, "ENTRADA_SE_ENCIMA")
                    val empieza = if (pegada) encimada!!.salida!! else hora
                    return queda(201, Turno("te-${turnos.size + 1}", llave, empieza).also { turnos += it })
                }
                "SALIDA" -> {
                    turnos.find { it.llaveSalida == llave }?.let { return queda(200, it, noUsada = it.auto) }
                    cerrado = cierraElOlvidado()
                    val deAntes = texto("entradaDeAntes")
                    val sinConfirmar = listOfNotNull(deAntes) + (c["entradasSinConfirmar"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
                    val nombrados = turnos.filter { it.id == texto("timeEntryId") || (it.llave != null && it.llave in listOf(texto("llaveEntrada"), deAntes)) }
                    val sinNombre = texto("timeEntryId") == null && texto("llaveEntrada") == null
                    fun delTurno() = turnos.filter { it.entrada <= hora }.maxByOrNull { it.entrada }?.takeIf { it.salida == null || (it.auto && hora <= it.limite!!) }
                    val t = (if (sinNombre) delTurno() else nombrados.maxByOrNull { it.entrada }) ?: return rechaza(404, "ENTRADA_NO_ENCONTRADA")
                    // Un toque apenas antes de la entrada (la red la atrasó) queda en ella.
                    val sale = if (hora >= t.entrada - 60_000) maxOf(hora, t.entrada) else return rechaza(422, "SALIDA_ANTES_DE_ENTRADA")
                    val falta = deAntes != null && turnos.none { it.llave == deAntes }
                    if (t.salida != null && !t.auto) return if (falta) rechaza(404, "ENTRADA_NO_ENCONTRADA") else rechaza(409, "YA_TIENE_SALIDA")
                    if (t.auto && sale > t.limite!!) {   // llegó después de su día: se anota para el gerente y no lo estira
                        if (falta) return rechaza(404, "ENTRADA_NO_ENCONTRADA")
                        if (t.llaveSalida != null) return rechaza(409, "YA_TIENE_SALIDA")
                        t.llaveSalida = llave
                        return queda(201, t, noUsada = true)
                    }
                    if (turnos.any { it.entrada > t.entrada && it.entrada < sale }) return rechaza(409, "SALIDA_SE_ENCIMA")
                    t.salida = sale; t.auto = false; t.salioEn = caja.first
                    t.llaveSalida = llave
                    sinConfirmar.filter { k -> turnos.none { it.llave == k } }.forEach { repetidas[it] = t }
                    return queda(201, t)
                }
                else -> {
                    cerrado = cierraElOlvidado()
                    val nombra = texto("descanso")
                    if (texto("tipo") == "FIN_DESCANSO" && llave !in marcas) {   // regresó después de que el sistema cerró ese turno
                        val cuando = maxOf(hora, marcas[nombra]?.takeIf { it.inicio }?.hora ?: 0)
                        val t = turnos.filter { it.entrada <= cuando }.maxByOrNull { it.entrada }
                        if (t?.auto == true && cuando >= t.limite!! && nombra != null && descanso(t)?.llave == nombra) return rechaza(409, "YA_TIENE_SALIDA")
                    }
                    val esInicio = texto("tipo") == "INICIO_DESCANSO"
                    val marca = marcas.getOrPut(llave) { Marca(llave, esInicio, hora, nombra, cuenta = !esInicio || !loTapa(hora)) }
                    return queda(201, turnos.lastOrNull { it.entrada <= marca.hora && marca.hora < (it.salida ?: Long.MAX_VALUE) })
                }
            }
        }

        /** [cuantas]: truena en la que sigue, y ahí se detiene. [sinDecir]: en la última truena después de guardarla, al leer cómo quedó. */
        fun registrarJuntas(c: JsonObject, caja: Pair<String, Long>, cuantas: Int, sinDecir: Boolean) = buildJsonObject {
            putJsonArray("checadas") {
                for ((i, checada) in c["checadas"]!!.jsonArray.map { it.jsonObject }.take(cuantas).withIndex()) {
                    val loDeAntes = dicho
                    val (status, cuerpo) = registrar(checada, caja)
                    if (sinDecir && i == cuantas - 1) { dicho = loDeAntes; break }
                    add(buildJsonObject { put("llave", checada["llave"]!!); put("status", status); put("cuerpo", cuerpo) })
                }
            }
        }

        fun identificar(): JsonObject {
            cierraElOlvidado()
            val t = abierto()
            return buildJsonObject {
                put("success", true)
                putJsonObject("staff") { put("id", "ana"); put("firstName", "Ana"); put("lastName", "Ruiz") }
                put("firma", "firma-ana")
                if (t != null) putJsonObject("currentEntry") {
                    val d = descanso(t)
                    put("id", t.id); put("status", if (d != null) "ON_BREAK" else "CLOCKED_IN"); put("isOnBreak", d != null); put("clockInTime", iso(t.entrada))
                    put("llaveEntrada", t.llave); put("vigenteHasta", limiteDe(t)?.let(::iso))
                    if (d != null) putJsonObject("activeBreak") { put("id", "b-${d.llave}"); put("llaveInicio", d.llave) }
                } else turnos.maxByOrNull { it.salida!! }?.let { u ->
                    putJsonObject("lastEntry") { put("id", u.id); put("clockInTime", iso(u.entrada)); put("clockOutTime", iso(u.salida!!)); put("llaveEntrada", u.llave) }
                }
                put("leidoEn", leidoEn())
            }
        }
    }

    private enum class Red { BIEN, NO_HAY, MALA }

    private inner class Caja(val nombre: String, val servidor: Servidor, val azar: Random, val esWindows: Boolean = false) {
        var red = Red.BIEN
        var desfase = 0L
        private var arranque = 1
        private val almacen = AlmacenEnMemoria()
        private val dao = ChecadasSobreSqlite()
        private lateinit var cola: ColaDeChecadas
        private lateinit var repo: TimeEntryRepository
        val historia = StringBuilder()

        /** Lo que leyó el SERVIDOR en su lectura [n]. [corte]: cuándo acaba ese turno, en el reloj de esta caja cuando llegó; null: nunca. */
        private inner class Dicho(val n: Long, val estado: Estado?, val corte: Long?)

        // Lo que esta caja sabe: lo último que le dijo el SERVIDOR y lo que se tocó aquí y él no le ha contestado.
        private var base = Dicho(0, null, null)
        /** Lo más nuevo que él leyó y ya le llegó, aunque todavía no cuente todo lo de aquí. */
        private var masNuevo = base
        private val sinContestar = LinkedHashMap<String, Toque>()
        /** El SERVIDOR contestó la última pregunta con todo lo de esta caja. */
        private var contesto = false
        /** Ya puso su PIN aquí con internet: desde entonces la caja la reconoce siempre. */
        private var laConoce = false

        private val cliente = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val peticion = chain.request()
            val cuerpo = Json.parseToJsonElement(Buffer().also { peticion.body!!.writeTo(it) }.readUtf8()).jsonObject
            val esPin = peticion.url.encodedPath.endsWith("identify")
            if (esPin) contesto = false
            val suerte = if (red == Red.MALA) azar.nextInt(8) else 7
            val deLaCaja = nombre to servidor.ahora + desfase
            servidor.ahora += demora()
            if (red == Red.NO_HAY || suerte == 0) throw IOException("no llegó")
            if (suerte == 1) return@Interceptor respuesta(chain, 503, """{"message":"Mantenimiento"}""")
            val dicho = if (esPin) servidor.identificar() else {
                servidor.registrarJuntas(cuerpo, deLaCaja, if (suerte in 3..4) azar.nextInt(3) else Int.MAX_VALUE, sinDecir = suerte == 4)
            }
            if (esPin && suerte == 4) return@Interceptor respuesta(chain, 500, """{"message":"Error interno"}""")   // no pudo leer cómo quedó
            val (leida, quedo) = servidor.dicho
            if (!esPin) enCamino?.let { it.salio.complete(Unit); it.vuelve.await() }
            servidor.ahora += demora()
            if (suerte == 2) throw IOException("no regresó")
            val contestadas = dicho["checadas"]?.jsonArray.orEmpty().map { it.jsonObject }
            contestadas.forEach {
                contestada(it["llave"]!!.jsonPrimitive.content, it["status"]!!.jsonPrimitive.content.toInt(), it["cuerpo"]!!.jsonObject)
            }
            // Lo que contesta el PIN sólo vale si ya cuenta todo lo de esta caja; lo que contesta a sus checadas cuenta hasta la última.
            if (esPin) laConoce = true
            if (esPin || contestadas.isNotEmpty()) {
                contesto = sinContestar.values.none { !it.choco }
                if (leida > masNuevo.n) masNuevo = Dicho(leida, quedo, quedo?.vigente?.plus(desfase))
                if (!esPin || contesto) base = masNuevo
            }
            respuesta(chain, 200, dicho.toString())
        }).build()

        /** «Ese turno ya se cerró a las…»: lo que él dijo de lo último que se subió. */
        private var cerradoA: String? = null
        private fun contestada(llave: String, status: Int, dicho: JsonObject) {
            cerradoA = dicho["hora"]?.jsonPrimitive?.content?.takeIf { "salidaNoUsada" in dicho }
            val t = sinContestar[llave] ?: return
            val sigueEnLaFila = status in setOf(404, 409) && dicho["code"]!!.jsonPrimitive.content !in setOf("YA_TIENE_SALIDA", "ENTRADA_REPETIDA", "SALIDA_SE_ENCIMA")
            if (!sigueEnLaFila) { sinContestar -= llave; return }
            t.choco = true
            t.hora = Instant.parse(dicho["details"]!!.jsonObject["hora"]!!.jsonPrimitive.content).toEpochMilli()
        }

        /** Casi siempre poco; a veces, más de lo que separa a dos marcas. */
        private fun demora() = azar.nextLong(if (azar.nextInt(6) == 0) 20_000L else 3_000L)

        private fun respuesta(chain: Interceptor.Chain, status: Int, cuerpo: String) = Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
            .code(status).message("-").body(cuerpo.toResponseBody("application/json".toMediaType())).build()

        init { abrirLaApp() }

        fun abrirLaApp() {
            val reloj = { servidor.ahora + desfase }
            if (esWindows) arranque++
            masNuevo = base   // lo demás vivía en el proceso
            val memoria = MemoriaDelChecador(almacen).apply { ahora = reloj }
            cola = ColaDeChecadas(
                dao, TransporteHttpDeChecadas(cliente), memoria,
                mockk<ConnectivityMonitor> {
                    every { isConnected } returns MutableStateFlow(true)
                    every { isServerReachable } returns MutableStateFlow(true)
                },
            ).apply { this.reloj = reloj; instante = { InstanteMonotonico(if (esWindows) "p:$arranque" else "$nombre-$arranque", servidor.ahora) } }
            repo = TimeEntryRepository(mockk<SecureStorage> { every { venueId } returns "venue-1" }, cliente, memoria, cola).apply { this.reloj = reloj }
        }

        /** Lo que quedó subiendo acaba antes de que pase el tiempo: si no, una app ya cerrada seguiría subiendo junto a la que se abrió. */
        private suspend fun acabaLoQueSube() { cola.alcance.coroutineContext[Job]!!.children.forEach { it.join() } }

        fun reinicia() { arranque++; abrirLaApp() }

        /** Lo que contestó el SERVIDOR ya se guardó, y la app muere antes de borrar lo que subió. */
        suspend fun muereSubiendo() { dao.borra = false; subeSola(); dao.borra = true; abrirLaApp() }

        suspend fun subeSola() { cola.alDia("ana"); acabaLoQueSube() }

        /** Una subida que él ya procesó y cuya respuesta no ha llegado. */
        private inner class EnCamino { val salio = CompletableDeferred<Unit>(); val vuelve = CountDownLatch(1) }
        private var enCamino: EnCamino? = null
        val esperaRespuesta get() = enCamino != null

        /** Sube lo guardado y la respuesta se queda en camino. No hay nada que esperar si no había qué subir o no llegó. */
        suspend fun subeYNoVuelve() {
            val e = EnCamino().also { enCamino = it }
            val subida = cola.alcance.launch { cola.alDia("ana") }
            select { e.salio.onAwait {}; subida.onJoin {} }
            if (!e.salio.isCompleted) { enCamino = null; acabaLoQueSube() }
        }

        /** Llega por fin, cuando la hoja ya no la esperaba. */
        suspend fun vuelve() {
            val e = enCamino ?: return
            enCamino = null
            e.vuelve.countDown()
            acabaLoQueSube()
        }

        /** Pone su PIN y mira la hoja. null: esta caja no la conoce y no hay internet. */
        suspend fun ponSuPin(): StaffData? {
            cola.plazoEnfrente = if (esperaRespuesta) 20 else PLAZO_ENFRENTE_MS   // sólo aquí se acaba: lo demás contesta en el momento
            val hoja = repo.identifyStaff(PIN).getOrNull()
            cola.plazoEnfrente = PLAZO_ENFRENTE_MS
            if (!esperaRespuesta) acabaLoQueSube()
            if (hoja == null) assertTrue("No la reconoce\n$historia", !laConoce)
            if (hoja == null) return null
            // Una Salida que choca se reintenta 48 h, y mientras cuenta: quien ya la marcó no la marca otra vez, más tarde (hz:5930cb52:D2).
            val falta = sinContestar.values.filter { !contesto || it.tipo == TipoDeChecada.SALIDA }
            val sabe = falta.fold(base.estado) { e, t -> e.tras(t) }
            // Sin respuesta, su turno acaba cuando él lo da por olvidado. Si le mueven el reloj a la caja sin internet, se corre lo mismo que se movió.
            val seAcabaEn = if (contesto || sabe == null || sabe.id != base.estado?.id) null else base.corte?.minus(desfase)
            // Lo que tarda en regresar una respuesta se le suma al turno: en ese rato puede decir las dos.
            if (seAcabaEn != null && servidor.ahora in seAcabaEn - 40_000..seAcabaEn + 60_000) return hoja
            val debe = sabe?.takeUnless { seAcabaEn != null && servidor.ahora >= seAcabaEn }
            anota("$nombre PIN ${if (contesto) "contestó" else "sin respuesta"} → ${enPalabras(hoja.clockedIn, hoja.onBreak)}")
            assertEquals(
                "${if (contesto) "CON RESPUESTA" else "SIN RESPUESTA"}\n$historia",
                enPalabras(debe != null, debe?.descanso != null), enPalabras(hoja.clockedIn, hoja.onBreak),
            )
            assertEquals("El turno\n$historia", debe?.run { id ?: llave }, hoja.entryId ?: hoja.llaveEntrada)
            assertEquals("El descanso\n$historia", debe?.descanso, hoja.descanso)
            assertEquals("Si contesta ella o el SERVIDOR (de ahí salen los enlaces)\n$historia", !contesto, hoja.sinInternet)
            return hoja
        }

        suspend fun toca(hoja: StaffData, tipo: TipoDeChecada) {
            val llave = java.util.UUID.nameUUIDFromBytes("$nombre-${azar.nextLong()}".toByteArray()).toString()
            val veia = if (hoja.clockedIn) Estado(hoja.entryId, hoja.llaveEntrada, 0, hoja.descanso) else null
            sinContestar[llave] = Toque(llave, tipo, veia, servidor.ahora + desfase)
            anota("$nombre toca $tipo ${llave.take(4)}")
            cerradoA = null
            val r = repo.checar(hoja, tipo, PIN, llave = llave)
            if (r.isSuccess) assertEquals("Si su salida no se usó, se le dice\n$historia", cerradoA, r.getOrThrow().cerradoA)
            val rechazo = r.exceptionOrNull() as? ErrorDelServidor
            acabaLoQueSube()
            // La hoja se lo dice y la saca de la fila (`EstadoDelChecador.checar`).
            rechazo?.llave?.let { repo.olvidarChecada(it); sinContestar -= it }
            anota("   ${rechazo?.code ?: "ok"} · el SERVIDOR: ${servidor.estado()}")
        }

        fun anota(que: String) { historia.append(Instant.ofEpochMilli(servidor.ahora).toString().substring(11, 19)).append(' ').append(que).append('\n') }
    }

    private suspend fun unDia(semilla: Int) {
        val azar = Random(semilla)
        fun dura() = if (azar.nextInt(3) == 0) azar.nextLong(60, 480) * 60_000 else null
        val empieza = Instant.parse("2026-12-25T14:00:00Z").toEpochMilli()
        fun termina() = if (azar.nextInt(2) == 0) empieza + azar.nextLong(60, 480) * 60_000 else null
        val servidor = Servidor(empieza, dura(), termina())
        val cajas = listOf(Caja("A", servidor, azar), Caja("B", servidor, azar, esWindows = true))
        fun todas(que: String) = cajas.forEach { it.anota(que) }
        try {
            repeat(14) {
                // Una respuesta no viene en camino más de 30 s: mientras, sólo pasan segundos.
                servidor.ahora += if (cajas.any { it.esperaRespuesta }) azar.nextLong(500, 4_000) else if (azar.nextInt(3) == 0) azar.nextLong(1_000, 15_000) else azar.nextLong(30_000, 45 * 60_000)
                if (azar.nextInt(12) == 0) { servidor.quitaElDescanso(); todas("GERENTE quita el descanso abierto") }
                if (azar.nextInt(25) == 0) { servidor.cierraElTurno(); todas("GERENTE cierra el turno") }
                if (azar.nextInt(25) == 0) { servidor.dura = dura(); todas("GERENTE cambia el corte: ${servidor.dura?.div(60_000)} min") }
                if (azar.nextInt(25) == 0) { servidor.termina = termina(); todas("GERENTE cambia su horario: ${servidor.termina?.let(Instant::ofEpochMilli)}") }
                // La respuesta que venía en camino llega después de que puso su PIN en esa caja, y lo que ella recuerda se mira sin internet.
                cajas.firstOrNull { it.esperaRespuesta && azar.nextInt(2) == 0 }?.let {
                    it.red = Red.BIEN
                    it.ponSuPin()
                    it.vuelve(); it.anota("${it.nombre} recibe la respuesta que venía en camino")
                    it.red = Red.NO_HAY
                    it.ponSuPin()
                }
                val caja = cajas[if (azar.nextInt(5) < 3) 0 else 1]
                if (caja.esperaRespuesta) { caja.vuelve(); caja.anota("${caja.nombre} recibe la respuesta que venía en camino") }
                if (azar.nextInt(15) == 0) { caja.desfase = listOf(0L, 40_000, -40_000, 600_000, -600_000, 3_600_000, -3_600_000).random(azar); caja.anota("${caja.nombre} con el reloj corrido ${caja.desfase / 1000} s") }
                if (azar.nextInt(10) == 0) { caja.abrirLaApp(); caja.anota("${caja.nombre} se cierra y se abre la app") }
                if (azar.nextInt(20) == 0) { caja.reinicia(); caja.anota("${caja.nombre} se reinicia") }
                caja.red = Red.entries[azar.nextInt(3)]
                caja.anota("${caja.nombre} con la red ${caja.red}")
                if (azar.nextInt(12) == 0) { caja.muereSubiendo(); caja.anota("${caja.nombre} se cierra a media subida") }
                if (azar.nextInt(4) == 0) { caja.subeSola(); caja.anota("${caja.nombre} sube sola lo guardado") }
                if (azar.nextInt(4) == 0) {
                    caja.subeYNoVuelve(); caja.anota("${caja.nombre} sube sola lo guardado${if (caja.esperaRespuesta) " y la respuesta viene en camino" else ""}")
                    if (caja.esperaRespuesta) return@repeat
                }
                val hoja = caja.ponSuPin() ?: return@repeat
                if (azar.nextInt(4) == 0) return@repeat   // sólo miró
                servidor.ahora += azar.nextLong(2_000, 40_000)
                if (azar.nextInt(4) == 0) caja.red = Red.entries[azar.nextInt(3)]
                val puede = when {
                    hoja.onBreak -> listOf(TipoDeChecada.FIN_DESCANSO, TipoDeChecada.FIN_DESCANSO, TipoDeChecada.SALIDA)
                    hoja.clockedIn -> listOf(TipoDeChecada.INICIO_DESCANSO, TipoDeChecada.INICIO_DESCANSO, TipoDeChecada.SALIDA)
                    else -> listOf(TipoDeChecada.ENTRADA)
                } + if (azar.nextInt(4) != 0) emptyList() else buildList {   // los enlaces de abajo
                    if (hoja.sinInternet) add(if (hoja.clockedIn) TipoDeChecada.ENTRADA else TipoDeChecada.SALIDA)
                    if (ofreceRegreso(hoja)) add(TipoDeChecada.FIN_DESCANSO)
                }
                caja.toca(hoja, puede.random(azar))
            }
        } finally {
            cajas.forEach { it.vuelve() }   // que ninguna subida se quede esperando
        }
    }

    @Test fun `la hoja dice lo que contesto el SERVIDOR o lo que sabe esta caja, nunca una mezcla`() = runBlocking {
        val dias = (System.getenv("DIAS_AL_AZAR") ?: "250").toInt()
        val malos = (1..dias).mapNotNull { semilla -> runCatching { unDia(semilla) }.exceptionOrNull()?.let { semilla to it } }
        val cuentas = malos.groupingBy { it.second.message.orEmpty().lineSequence().first().take(40) }.eachCount()
        assertTrue(
            "${malos.size} de $dias días mal: $cuentas\n\n" + malos.sortedBy { it.second.message.orEmpty().length }.take(8).joinToString("\n----\n") { "día ${it.first}: ${it.second}" },
            malos.isEmpty(),
        )
    }

    private fun enPalabras(adentro: Boolean, enDescanso: Boolean) = if (!adentro) "afuera" else if (enDescanso) "en descanso" else "trabajando"

    private companion object {
        const val PIN = "2468"
    }
}
