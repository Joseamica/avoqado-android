package com.avoqado.pos.timeclock

import com.avoqado.pos.cashdrawer.data.InstanteMonotonico
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.dactilar.AlmacenEnMemoria
import com.avoqado.pos.inventory.data.RespuestaHttp
import com.avoqado.pos.timeclock.data.ChecadaPendienteEntity
import com.avoqado.pos.timeclock.data.ChecadaRegistrada
import com.avoqado.pos.timeclock.data.ColaDeChecadas
import com.avoqado.pos.timeclock.data.ComoQuedo
import com.avoqado.pos.timeclock.data.ErrorDelServidor
import com.avoqado.pos.timeclock.data.EstadoDeChecada
import com.avoqado.pos.timeclock.data.MemoriaDelChecador
import com.avoqado.pos.timeclock.data.PLAZO_DE_UN_CHOQUE_MS
import com.avoqado.pos.timeclock.data.PLAZO_ENFRENTE_MS
import com.avoqado.pos.timeclock.data.PersonaRecordada
import com.avoqado.pos.timeclock.data.PorSubir
import com.avoqado.pos.timeclock.data.Reconocido
import com.avoqado.pos.timeclock.data.RespuestaDeChecada
import com.avoqado.pos.timeclock.data.SIN_LIMITE
import com.avoqado.pos.timeclock.data.TipoDeChecada
import com.avoqado.pos.timeclock.data.TipoDeChecada.ENTRADA
import com.avoqado.pos.timeclock.data.TipoDeChecada.FIN_DESCANSO
import com.avoqado.pos.timeclock.data.TipoDeChecada.INICIO_DESCANSO
import com.avoqado.pos.timeclock.data.TipoDeChecada.SALIDA
import com.avoqado.pos.timeclock.data.TransporteDeChecadas
import com.avoqado.pos.timeclock.data.TurnoRecordado
import com.avoqado.pos.timeclock.data.edadDeLaChecada
import com.avoqado.pos.timeclock.data.lasQueSuben
import com.avoqado.pos.timeclock.data.leerRespuestaDeChecada
import com.avoqado.pos.timeclock.data.leerRespuestas
import com.avoqado.pos.timeclock.data.motivoDeChecada
import com.avoqado.pos.timeclock.data.tituloDeChecada
import com.avoqado.pos.timeclock.data.tras
import com.avoqado.pos.timeclock.data.turnoConLoGuardado
import io.mockk.every
import io.mockk.mockk
import java.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Las checadas guardadas en la caja (hz:45c542ef:D4): primero al disco, luego a la red, y nunca se pierden en silencio. La cola corre su SQL
 * real ([ChecadasSobreSqlite]); la red es un transporte que apunta lo que le mandan.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ColaDeChecadasTest {
    private val dao = ChecadasSobreSqlite()
    private val almacen = AlmacenEnMemoria()
    private val memoria = MemoriaDelChecador(almacen).apply { ahora = { 0L } }
    private val conectado = MutableStateFlow(true)
    private val contestan = MutableStateFlow(true)

    /** Lo que contesta el «SERVIDOR» a cada fila, y lo que se le mandó. */
    private inner class Red(var contesta: suspend (ChecadaPendienteEntity) -> RespuestaHttp = { subio() }) : TransporteDeChecadas {
        val mandadas = mutableListOf<ChecadaPendienteEntity>()
        val fotos = mutableListOf<ByteArray?>()
        val edades = mutableListOf<Long?>()
        val enDiscoAlMandar = mutableListOf<Boolean>()
        val sinConfirmar = mutableListOf<List<String>>()
        /** El turno de cada quien, para las respuestas que no dicen cómo quedó. */
        val abierto = mutableMapOf<String, TurnoRecordado?>()
        override suspend fun enviar(checadas: List<PorSubir>, conPrisa: Boolean) = contestaJuntas(checadas.map { it.fila }) { fila ->
            val p = checadas.single { it.fila === fila }
            mandadas += fila
            sinConfirmar += p.sinConfirmar
            fotos += p.foto
            edades += p.edadMs
            enDiscoAlMandar += dao.todas().any { it.llave == fila.llave }
            conSuAhora(fila, contesta(fila))
        }
        private fun conSuAhora(f: ChecadaPendienteEntity, r: RespuestaHttp): RespuestaHttp {
            val cuerpo = runCatching { Json.parseToJsonElement(r.body).jsonObject }.getOrNull()?.takeIf { "leidoEn" !in r.body } ?: return r
            val subio = r.code in 200..299
            if (subio) {
                val id = cuerpo["timeEntryId"]?.jsonPrimitive?.content ?: f.timeEntryId
                val es = f.tipo == ENTRADA.name
                abierto[f.staffId] = abierto[f.staffId].tras(if (es) f else f.copy(timeEntryId = id))?.let { if (es && it.llaveEntrada == f.llave) it.copy(timeEntryId = id) else it }
            }
            val ahora = "ahora" to Json.parseToJsonElement("""{"turno":${enJson(abierto[f.staffId])},"leidoEn":${leidas.incrementAndGet()}}""")
            return RespuestaHttp(r.code, JsonObject(cuerpo + if (subio) ahora else "details" to JsonObject((cuerpo["details"] as? JsonObject).orEmpty() + ahora)).toString())
        }
        fun llaves() = mandadas.map { it.llave }
    }

    private val servidor = Red()

    private fun TestScope.cola(arrancada: Boolean = false) = ColaDeChecadas(
        dao, servidor, memoria,
        mockk<ConnectivityMonitor> {
            every { isConnected } returns conectado
            every { isServerReachable } returns contestan
        },
    ).apply {
        alcance = backgroundScope
        reloj = { HOY + currentTime }
        instante = { InstanteMonotonico("arranque-1", currentTime) }
        sucursal.value = VENUE
        if (arrancada) start()
    }

    private fun checada(llave: String, tipo: TipoDeChecada = ENTRADA, de: String = "ana", llaveEntrada: String? = null, turno: String? = null) =
        ChecadaPendienteEntity(
            llave = llave, venueId = VENUE, staffId = de, nombre = "Persona $de", tipo = tipo.name, ocurrioAt = 0, firma = "firma-$de",
            timeEntryId = turno, llaveEntrada = llaveEntrada,
        )

    private fun recordar(turno: TurnoRecordado? = null) {
        servidor.abierto["ana"] = turno
        memoria.recordar(VENUE, PIN, PersonaRecordada("ana", "Ana", firma = "f", turno = turno, vistoEn = 0), memoria.epoca())
    }

    /** Lo que ve en la hoja si [turno] es lo último que se supo de ella. */
    private suspend fun ColaDeChecadas.enLaHoja(turno: TurnoRecordado?, venue: String = VENUE) =
        turnoAhora(venue, PersonaRecordada("ana", "Ana", firma = "f", turno = turno, vistoEn = 0, hasta = memoria.hasta(venue, "ana"), salidas = memoria.salidas(venue, "ana")))

    private fun turnoRecordado() = (memoria.buscar(VENUE, PIN) as? Reconocido.Es)?.quien?.turno

    // MARK: - La persona enfrente

    @Test fun `con internet queda en el disco antes de salir, sube y no deja nada`() = runTest {
        recordar()
        servidor.contesta = { subio("te-9", horas = null) }

        val r = cola().checar(checada("e1"))

        assertEquals(ChecadaRegistrada(), r.getOrThrow())
        assertEquals(listOf(true), servidor.enDiscoAlMandar)
        assertEquals(emptyList<ChecadaPendienteEntity>(), dao.todas())
        assertEquals("La caja ya sabe que Ana está adentro", "te-9", turnoRecordado()?.timeEntryId)
    }

    @Test fun `la salida trae las horas del SERVIDOR y cierra el turno que recordaba la caja`() = runTest {
        recordar(TurnoRecordado("2026-12-25T15:00:00Z", timeEntryId = "te-9"))
        servidor.contesta = { subio("te-9", horas = 7.5) }

        assertEquals(ChecadaRegistrada(horas = 7.5), cola().checar(checada("s1", SALIDA, turno = "te-9")).getOrThrow())
        assertNull(turnoRecordado())
    }

    @Test fun `la foto viaja con su checada y dice si quedo guardada`() = runTest {
        servidor.contesta = { RespuestaHttp(201, """{"success":true,"timeEntryId":"te-1","repetida":false,"fotoGuardada":true}""") }

        val r = cola().checar(checada("e1").copy(foto = byteArrayOf(1, 2, 3)))

        assertEquals(true, r.getOrThrow().fotoGuardada)
        assertEquals(listOf<Byte>(1, 2, 3), servidor.fotos.single()!!.toList())
    }

    @Test fun `sin internet se queda guardada y sube sola al volver, con su misma llave`() = runTest {
        contestan.value = false
        servidor.contesta = { RespuestaHttp(0, "") }
        val cola = cola(arrancada = true)

        assertEquals(ChecadaRegistrada(guardadaAqui = true, sinConexion = true), cola.checar(checada("e1")).getOrThrow())
        assertEquals(listOf("e1"), dao.todas().map { it.llave })

        servidor.contesta = { subio() }
        contestan.value = true
        runCurrent()

        assertEquals(listOf("e1", "e1"), servidor.llaves())
        assertEquals(emptyList<ChecadaPendienteEntity>(), dao.todas())
    }

    @Test fun `con el SERVIDOR colgado la persona no espera mas que su plazo`() = runTest {
        servidor.contesta = { delay(60_000); subio() }

        val r = cola().checar(checada("e1"))

        assertEquals(PLAZO_ENFRENTE_MS, currentTime)
        assertEquals(true, r.getOrThrow().guardadaAqui)
        assertEquals(1, dao.todas().size)
    }

    @Test fun `un rechazo con la persona enfrente se le dice, y la fila se queda hasta que la hoja la quite`() = runTest {
        recordar()
        servidor.contesta = { rechazo(409, "YA_TIENE_ENTRADA", "Ya tienes entrada registrada.") }
        val cola = cola()

        val error = cola.checar(checada("e1")).exceptionOrNull() as ErrorDelServidor

        assertEquals("Ya tienes entrada registrada.", error.message)
        assertEquals("YA_TIENE_ENTRADA", error.code)
        assertEquals("e1", error.llave)
        assertEquals(EstadoDeChecada.PENDIENTE, dao.todas().single().estado)
        assertNull("Lo rechazado no cambia lo que recuerda la caja", turnoRecordado())

        cola.quitar("e1")
        assertEquals(emptyList<ChecadaPendienteEntity>(), dao.todas())
    }

    @Test fun `una salida cuya entrada viene en camino desde otra tablet no es un error, se queda guardada`() = runTest {
        servidor.contesta = { rechazo(404, "ENTRADA_NO_ENCONTRADA", "No tienes entrada registrada.") }

        val r = cola().checar(checada("s1", SALIDA))
        assertEquals(ChecadaRegistrada(guardadaAqui = true), r.getOrThrow())
        assertEquals(1, dao.todas().size)

        val conNombre = cola().checar(checada("s2", SALIDA, de = "beto", turno = "te-1"))
        assertEquals("ENTRADA_NO_ENCONTRADA", (conNombre.exceptionOrNull() as ErrorDelServidor).code)
    }

    @Test fun `el SERVIDOR guarda un descanso sin su entrada, y con eso ya subio (hz 47a60776 D7)`() = runTest {
        recordar(TurnoRecordado("2026-12-25T14:00:00Z", llaveEntrada = "e1"))
        servidor.contesta = { RespuestaHttp(201, """{"success":true,"guardado":true,"repetida":false,"hora":"2026-12-25T15:00:00.000Z"}""") }
        val cola = cola()

        assertEquals(ChecadaRegistrada(), cola.checar(checada("i1", INICIO_DESCANSO).copy(ocurrioAt = NUEVE)).getOrThrow())
        assertEquals(emptyList<ChecadaPendienteEntity>(), dao.todas())
        assertEquals(true to "i1", turnoRecordado()?.run { enDescanso to descanso })

        cola.checar(checada("f1", FIN_DESCANSO).copy(ocurrioAt = NUEVE + 1, descanso = "i1")).getOrThrow()
        assertEquals(false to null, turnoRecordado()?.run { enDescanso to descanso })
    }

    @Test fun `si el disco se niega lanza, y no manda nada`() = runTest {
        dao.guarda = false
        assertTrue(runCatching { cola().checar(checada("e1")) }.isFailure)
        assertEquals(0, servidor.mandadas.size)
    }

    // MARK: - La fila

    @Test fun `las de una persona suben en orden, y una que espera no detiene a las demas personas`() = runTest {
        contestan.value = false
        servidor.contesta = { RespuestaHttp(0, "") }
        val cola = cola(arrancada = true)
        cola.checar(checada("a1", de = "ana"))
        cola.checar(checada("a2", SALIDA, de = "ana", llaveEntrada = "a1"))
        cola.checar(checada("b1", de = "beto"))
        servidor.mandadas.clear()

        servidor.contesta = { if (it.llave == "a1") RespuestaHttp(500, "") else subio() }
        contestan.value = true
        runCurrent()

        assertEquals("La salida de Ana espera a su entrada; Beto no espera a Ana", listOf("a1", "b1"), servidor.llaves())
        assertEquals(listOf("a1", "a2"), dao.todas().map { it.llave })
    }

    @Test fun `un 500 se reintenta con esperas y sin limite`() = runTest {
        servidor.contesta = { RespuestaHttp(500, "") }
        val cola = cola(arrancada = true)
        cola.checar(checada("e1"))

        advanceTimeBy(PLAZO_DE_UN_CHOQUE_MS * 3)

        assertEquals(EstadoDeChecada.PENDIENTE, dao.todas().single().estado)
        assertTrue("Esperas de hasta 15 min, no una ráfaga: ${servidor.mandadas.size}", servidor.mandadas.size in 100..700)
    }

    @Test fun `un choque se reintenta 48 horas y luego va a revision`() = runTest {
        servidor.contesta = { rechazo(409, "YA_TIENE_ENTRADA", "Ya tienes entrada registrada.") }
        val cola = cola(arrancada = true)
        cola.checar(checada("e1"))

        advanceTimeBy(PLAZO_DE_UN_CHOQUE_MS - 60_000)
        assertEquals(EstadoDeChecada.PENDIENTE, dao.todas().single().estado)
        advanceTimeBy(30 * 60_000)

        val fila = cola.porRevisar.first().single()
        assertEquals("YA_TIENE_ENTRADA", fila.ultimoCodigo)
        assertEquals("Ya tienes entrada registrada.", fila.ultimoMensaje)
        cola.sucursal.value = "venue-2"
        assertEquals("La bandeja de otra sucursal no la enseña", 0, cola.porRevisar.first().size)
    }

    @Test fun `con el reloj adelantado y luego corregido, ni se queda esperando un año ni pierde sus 48 horas`() = runTest {
        servidor.contesta = { rechazo(409, "YA_TIENE_ENTRADA", "Ya tienes entrada registrada.") }
        val cola = cola(arrancada = true)
        cola.reloj = { HOY + 365 * 24 * 3_600_000L + currentTime }
        cola.checar(checada("e1"))
        cola.reloj = { HOY + currentTime }

        advanceTimeBy(5 * 60_000)
        assertTrue("Se reintenta con el reloj corregido: ${servidor.mandadas.size}", servidor.mandadas.size > 1)
        assertEquals("Todavía le tocan sus 48 h", EstadoDeChecada.PENDIENTE, dao.todas().single().estado)
        advanceTimeBy(PLAZO_DE_UN_CHOQUE_MS + 30 * 60_000)
        assertEquals("Y luego la ve una persona", "e1", cola.porRevisar.first().single().llave)
    }

    @Test fun `lo que checa hoy no espera a una entrada vieja que choco`() = runTest {
        servidor.contesta = { if (it.llave == "vieja") rechazo(409, "YA_TIENE_ENTRADA", "Ya tienes entrada.") else subio("te-9") }
        val cola = cola()
        cola.checar(checada("vieja"))   // nadie la quitó: la hoja ya era de otra persona

        assertEquals(ChecadaRegistrada(), cola.checar(checada("hoy", SALIDA, turno = "te-9")).getOrThrow())
        assertEquals(listOf("vieja"), dao.todas().map { it.llave })
    }

    @Test fun `una vieja que entra tarde no cambia lo que la caja ya sabe de hoy`() = runTest {
        recordar(TurnoRecordado("2026-12-26T15:00:00Z", timeEntryId = "te-hoy"))
        servidor.contesta = { rechazo(409, "YA_TIENE_ENTRADA", "Ya tienes entrada.") }
        val cola = cola(arrancada = true)
        cola.checar(checada("vieja"))

        servidor.contesta = { subio("te-ayer") }
        advanceTimeBy(5 * 60_000)

        assertEquals(emptyList<ChecadaPendienteEntity>(), dao.todas())
        assertEquals("te-hoy", turnoRecordado()?.timeEntryId)
    }

    @Test fun `una que choco y al fin se acepta es el turno de ahora, no el que la caja recordaba antes (Direccion r1)`() = runTest {
        recordar(TurnoRecordado("2026-12-24T15:00:00Z", timeEntryId = "te-ayer"))
        servidor.contesta = { rechazo(409, "YA_TIENE_ENTRADA", "Ya tienes entrada.") }
        val cola = cola(arrancada = true)
        cola.checar(checada("hoy").copy(ocurrioAt = NUEVE))

        servidor.contesta = { subio("te-hoy") }   // ya cerraron el de ayer
        advanceTimeBy(5 * 60_000)

        assertEquals("te-hoy", turnoRecordado()?.timeEntryId)
    }

    /** Sin internet marcó su entrada (`e1`) y, al subir, chocó con el turno de la mañana: es el que la hoja sigue enseñando. */
    private suspend fun TestScope.conLaEntradaChocada(): ColaDeChecadas {
        recordar(TurnoRecordado("2026-12-25T14:00:00Z", timeEntryId = "te-manana"))
        servidor.contesta = { rechazo(409, "YA_TIENE_ENTRADA", "Ya tienes entrada.") }
        return cola(arrancada = true).also { it.checar(checada("e1").copy(ocurrioAt = NUEVE)) }
    }

    private fun losDatos() = servidor.mandadas.map { Triple(it.llave, it.timeEntryId, it.llaveEntrada) }

    private fun yaTieneSalida() =
        RespuestaHttp(409, """{"message":"Ya tiene salida.","code":"YA_TIENE_SALIDA","details":{"timeEntryId":"te-manana"}}""")
    private fun noEsta() = rechazo(404, "ENTRADA_NO_ENCONTRADA", "No encontramos esa entrada.")
    private fun yaTieneEntrada() = rechazo(409, "YA_TIENE_ENTRADA", "Ya tienes entrada.")

    /** El SERVIDOR cuando el turno de la mañana ya terminó en la otra caja: acepta la entrada, y la salida es de ella en cuanto la conoce. */
    private val aceptadas = mutableSetOf<String>()
    private fun comoElServidor(f: ChecadaPendienteEntity): RespuestaHttp = when {
        f.tipo == ENTRADA.name -> subio("te-1").also { aceptadas += f.llave }
        f.llaveEntrada == null -> subio(f.timeEntryId!!)
        f.llaveEntrada in aceptadas -> subio("te-1")
        else -> noEsta()
    }

    /** Lleva los dos datos desde que se toca, y el SERVIDOR elige (dirección r4 de la terminal). */
    @Test fun `la salida lleva el turno que enseñaba la hoja y la entrada que toco aqui justo antes (Codex r10 #2 de la terminal)`() = runTest {
        val cola = conLaEntradaChocada()
        servidor.contesta = { RespuestaHttp(0, "") }
        cola.checar(checada("s1", SALIDA, turno = "te-manana").copy(ocurrioAt = NUEVE + 1))
        servidor.contesta = { comoElServidor(it) }   // la otra caja por fin mandó la salida de la mañana
        advanceTimeBy(5 * 60_000)

        assertEquals(listOf(Triple("e1", null, null), Triple("s1", "te-manana", "e1")), losDatos().takeLast(2))
        assertEquals(emptyList<ChecadaPendienteEntity>(), dao.todas())
        assertNull(turnoRecordado())
    }

    /** La entrada que choca no la detiene, así que la salida llega antes que ella. Y un 503 de la entrada no borra su choque (Codex r13 #1 de la terminal). */
    @Test fun `una salida que se adelanto a su entrada se reintenta igual, no se da por rechazada (Codex r11 #3 de la terminal)`() = runTest {
        val cola = conLaEntradaChocada()
        servidor.contesta = { if (it.llave == "e1") RespuestaHttp(503, "") else comoElServidor(it) }
        advanceTimeBy(5 * 60_000)
        assertEquals(true, cola.checar(checada("s1", SALIDA, turno = "te-manana").copy(ocurrioAt = NUEVE + 1)).getOrThrow().guardadaAqui)
        assertEquals("Salió, no se quedó detrás de la entrada", "s1", servidor.llaves().last())
        assertNull(cola.enLaHoja(turnoRecordado()))

        servidor.contesta = { comoElServidor(it) }
        advanceTimeBy(20 * 60_000)
        assertEquals(setOf(Triple("s1", "te-manana", "e1")), losDatos().filter { it.first == "s1" }.toSet())
        assertEquals(emptyList<ChecadaPendienteEntity>(), dao.todas())
    }

    /** hz:47a60776:D7: sus descansos van entre la entrada y la salida, y no son «lo que tocó justo antes». */
    @Test fun `un descanso en medio no le quita la entrada a su salida, tampoco si la caja se reinicio`() = runTest {
        for (reiniciada in listOf(false, true)) {
            dao.todas().forEach { dao.borrar(it.llave) }
            val cola = conLaEntradaChocada()
            servidor.contesta = { RespuestaHttp(0, "") }
            cola.checar(checada("i1", INICIO_DESCANSO, turno = "te-manana").copy(ocurrioAt = NUEVE + 1))
            cola.checar(checada("f1", FIN_DESCANSO, turno = "te-manana").copy(ocurrioAt = NUEVE + 2, descanso = "i1"))
            (if (reiniciada) cola() else cola).checar(checada("s1", SALIDA, turno = "te-manana").copy(ocurrioAt = NUEVE + 3))
            assertEquals("Reiniciada: $reiniciada", "te-manana" to "e1", dao.todas().last().let { it.timeEntryId to it.llaveEntrada })
        }
    }

    @Test fun `un inicio de descanso que el SERVIDOR puso en otro turno no deja en descanso el que la caja recuerda`() = runTest {
        recordar(TurnoRecordado("2026-12-25T14:00:00Z", timeEntryId = "te-2"))
        servidor.contesta = { quedo("te-2") }
        cola().checar(checada("i1", INICIO_DESCANSO, turno = "te-1").copy(ocurrioAt = NUEVE))
        assertEquals(false, turnoRecordado()?.enDescanso)
    }

    /** La Entrada se quedó sin respuesta, terminó ese turno y abrió otro en otra caja, y aquí marcó la salida de ése: el que nombra empezó después. */
    @Test fun `la salida de un turno que abrio despues en otra caja tambien lo nombra (Codex r2 #1)`() = runTest {
        servidor.contesta = { RespuestaHttp(0, "") }
        val cola = cola(arrancada = true)
        cola.checar(checada("e1").copy(ocurrioAt = NUEVE))
        recordar(TurnoRecordado("2026-12-25T19:00:00Z", timeEntryId = "te-segundo"))
        cola.checar(checada("s2", SALIDA, turno = "te-segundo").copy(ocurrioAt = NUEVE + 5 * 3_600_000))
        servidor.contesta = { if (it.llave == "e1") quedo("te-segundo", "2026-12-25T19:00:00Z") else quedo(null) }
        advanceTimeBy(5 * 60_000)

        assertEquals(Triple("s2", "te-segundo", "e1"), losDatos().last())
        assertNull(turnoRecordado())
    }

    /** Después de esa salida entró en otra tablet, y aquí marcó también la salida de ese turno. */
    @Test fun `de una entrada solo es la salida que le sigue, no la de un turno que abrio despues en otro aparato (direccion r3 de la terminal)`() = runTest {
        val cola = conLaEntradaChocada()
        servidor.contesta = { RespuestaHttp(0, "") }
        cola.checar(checada("s1", SALIDA, turno = "te-manana").copy(ocurrioAt = NUEVE + 1))
        cola.checar(checada("s2", SALIDA, turno = "te-tercero").copy(ocurrioAt = NUEVE + 2))
        servidor.contesta = { comoElServidor(it) }
        advanceTimeBy(5 * 60_000)

        assertEquals(listOf(Triple("e1", null, null), Triple("s1", "te-manana", "e1"), Triple("s2", "te-tercero", null)), losDatos().takeLast(3))
    }

    @Test fun `si su entrada al final no se acepta, la salida se queda con el turno que nombraba (Codex r12 #2 de la terminal)`() = runTest {
        val cola = conLaEntradaChocada()
        servidor.contesta = { if (it.llave == "e1") yaTieneEntrada() else if (it.llaveEntrada != null) noEsta() else yaTieneSalida() }
        cola.checar(checada("s1", SALIDA, turno = "te-manana").copy(ocurrioAt = NUEVE + 1))
        advanceTimeBy(PLAZO_DE_UN_CHOQUE_MS + 24 * 3_600_000L)

        assertEquals("Nunca sube sin decir de cuál es: cerraría otro", Triple("s1", "te-manana", null), losDatos().last { it.first == "s1" })
        assertEquals(listOf("e1", "s1"), dao.todas().filter { it.estado == EstadoDeChecada.REVISION }.map { it.llave })
    }

    @Test fun `a la salida no se le acaba el plazo mientras su entrada siga por subir (Codex r13 #4 de la terminal)`() = runTest {
        val cola = conLaEntradaChocada()
        servidor.contesta = { if (it.llave == "e1") RespuestaHttp(503, "") else noEsta() }
        cola.checar(checada("s1", SALIDA, turno = "te-manana").copy(ocurrioAt = NUEVE + 1))
        advanceTimeBy(PLAZO_DE_UN_CHOQUE_MS + 3 * 3_600_000L)
        assertEquals(listOf(EstadoDeChecada.PENDIENTE), dao.todas().map { it.estado }.distinct())

        servidor.contesta = { comoElServidor(it) }
        advanceTimeBy(20 * 60_000)
        assertEquals(emptyList<ChecadaPendienteEntity>(), dao.todas())
    }

    /** Con la hoja abierta sobre el turno de la mañana, el SERVIDOR aceptó la entrada que chocaba. */
    @Test fun `la salida nombra su entrada aunque esa ya haya subido con la hoja abierta (Codex r13 #3 de la terminal)`() = runTest {
        val cola = conLaEntradaChocada()
        servidor.contesta = { comoElServidor(it) }
        advanceTimeBy(5 * 60_000)
        assertEquals(emptyList<ChecadaPendienteEntity>(), dao.todas())

        assertEquals(false, cola.checar(checada("s1", SALIDA, turno = "te-manana").copy(ocurrioAt = NUEVE + 1)).getOrThrow().guardadaAqui)
        assertEquals(Triple("s1", "te-manana", "e1"), losDatos().last())
        assertNull(turnoRecordado())
    }

    @Test fun `tambien la nombra si la caja se reinicio entre las dos, y aunque en medio regresara de su descanso`() = runTest {
        conLaEntradaChocada().checar(checada("f1", FIN_DESCANSO, turno = "te-manana").copy(ocurrioAt = NUEVE + 1))
        servidor.contesta = { RespuestaHttp(0, "") }
        cola().checar(checada("s1", SALIDA, turno = "te-manana").copy(ocurrioAt = NUEVE + 2))
        assertEquals("te-manana" to "e1", dao.todas().last().let { it.timeEntryId to it.llaveEntrada })
    }

    @Test fun `tambien si se reinicio y esa entrada subio con la hoja abierta (Codex r4 #7)`() = runTest {
        recordar(TurnoRecordado("2026-12-25T14:00:00Z", timeEntryId = "te-manana"))
        dao.guardar(checada("e1").copy(ocurrioAt = NUEVE, primerChoqueEn = NUEVE))   // lo que dejó la app antes de cerrarse
        servidor.contesta = { comoElServidor(it) }
        val cola = cola()
        cola.alDia("ana")
        assertEquals(emptyList<ChecadaPendienteEntity>(), dao.todas())

        cola.checar(checada("s1", SALIDA, turno = "te-manana").copy(ocurrioAt = NUEVE + 1))
        assertEquals(Triple("s1", "te-manana", "e1"), losDatos().last())
    }

    /** Salió y volvió a entrar en otra tablet. La caja sólo supo lo primero, y sin internet toca «¿No es así?» y marca su salida. */
    @Test fun `una salida sin turno en la hoja no nombra una entrada que ya termino, y si la que sigue por subir (Codex r4 #6)`() = runTest {
        val cola = cola()
        cola.checar(checada("e1").copy(ocurrioAt = NUEVE))
        cola.checar(checada("s1", SALIDA).copy(ocurrioAt = NUEVE + 1))
        assertEquals(Triple("s1", null, null), losDatos().last())

        servidor.contesta = { RespuestaHttp(0, "") }
        cola.checar(checada("e2").copy(ocurrioAt = NUEVE + 2))
        cola.checar(checada("s2", SALIDA).copy(ocurrioAt = NUEVE + 3))
        assertEquals("e2", dao.todas().last().llaveEntrada)
    }

    /** Tocó «e1», que sigue chocando, y luego «e2», que le rechazaron. */
    @Test fun `una entrada rechazada es como si no la hubiera tocado, se quite o no y aunque la caja se reinicie (Codex r4 #8 y r5 #3)`() = runTest {
        val cola = conLaEntradaChocada()
        servidor.contesta = { if (it.llave == "e2") rechazo(400, "HORA_FUERA_DE_RANGO", "Fuera de rango.") else RespuestaHttp(503, "") }
        cola.checar(checada("e2").copy(ocurrioAt = NUEVE + 1))
        assertEquals(listOf(EstadoDeChecada.PENDIENTE, EstadoDeChecada.REVISION), dao.todas().map { it.estado })

        suspend fun queNombra(cola: ColaDeChecadas): String? {
            cola.checar(checada("s", SALIDA, turno = "te-manana").copy(ocurrioAt = NUEVE + 2))
            return dao.todas().last().llaveEntrada.also { dao.borrar("s") }
        }
        assertEquals("e1" to "e1", queNombra(cola) to queNombra(cola()))
        cola.quitar("e2")
        assertEquals("Ya sin ella", "e1" to "e1", queNombra(cola) to queNombra(cola()))
    }

    @Test fun `tras una salida confirmada, la siguiente no nombra la entrada de antes, ni con la caja reiniciada (Codex r5 #3)`() = runTest {
        val cola = conLaEntradaChocada()
        servidor.contesta = { if (it.llave == "e1") yaTieneEntrada() else subio("te-manana") }
        cola.checar(checada("s1", SALIDA, turno = "te-manana").copy(ocurrioAt = NUEVE + 1))
        assertEquals(listOf("e1"), dao.todas().map { it.llave })

        for ((llave, laCola) in listOf("s2" to cola, "s3" to cola())) {   // entró en otra tablet
            laCola.checar(checada(llave, SALIDA, turno = "te-tarde").copy(ocurrioAt = NUEVE + 2))
            assertEquals(Triple(llave, "te-tarde", null), losDatos().last { it.first == llave })
        }
    }

    @Test fun `la salida que se adelanto ya cuenta aunque el SERVIDOR enseñe abierta su entrada (Codex r3 #3)`() = runTest {
        val cola = conLaEntradaChocada()
        servidor.contesta = { if (it.llave == "e1") RespuestaHttp(503, "") else noEsta() }
        cola.checar(checada("s1", SALIDA, turno = "te-manana").copy(ocurrioAt = NUEVE + 1))
        assertNull(cola.enLaHoja(TurnoRecordado("2026-12-25T15:00:00Z", timeEntryId = "te-1", llaveEntrada = "e1")))
    }

    @Test fun `la salida que un gerente saca de revision tambien espera a su entrada, y no dice que sube sola si no es cierto (Codex r3 #8)`() = runTest {
        val cola = conLaEntradaChocada()
        dao.guardar(checada("s1", SALIDA, turno = "te-manana", llaveEntrada = "e1").copy(ocurrioAt = NUEVE + 1, estado = EstadoDeChecada.REVISION))
        servidor.contesta = { if (it.llave == "e1") RespuestaHttp(503, "") else noEsta() }
        assertNull(cola.reintentar("s1"))
        assertEquals(EstadoDeChecada.PENDIENTE, dao.todas().last().estado)

        servidor.contesta = { comoElServidor(it) }
        advanceTimeBy(20 * 60_000)
        assertEquals(emptyList<ChecadaPendienteEntity>(), dao.todas())
    }

    /** Tocó «Entrada» otra vez, se la rechazaron enfrente (la hoja la quita), y luego marcó su salida. */
    @Test fun `una salida no nombra la entrada que le rechazaron enfrente, sino la que toco antes (Codex r2 #6 y r5 #3)`() = runTest {
        val cola = conLaEntradaChocada()
        servidor.contesta = { if (it.tipo == ENTRADA.name) yaTieneEntrada() else yaTieneSalida() }
        assertEquals("YA_TIENE_ENTRADA", (cola.checar(checada("e2").copy(ocurrioAt = NUEVE + 1)).exceptionOrNull() as ErrorDelServidor).code)
        cola.quitar("e2")
        assertEquals("YA_TIENE_SALIDA", (cola.checar(checada("s1", SALIDA, turno = "te-manana").copy(ocurrioAt = NUEVE + 2)).exceptionOrNull() as ErrorDelServidor).code)
        assertEquals(Triple("s1", "te-manana", "e1"), losDatos().last())
        assertEquals(EstadoDeChecada.REVISION to "te-manana", dao.todas().last().let { it.estado to it.timeEntryId })
    }

    // MARK: - Todas juntas, y hasta qué toque cuenta lo que contestó (hz:47a60776:D7)

    @Test fun `lo que tenia por subir va en una sola peticion, y al poner el PIN no se espera mas de 12 segundos`() = runTest {
        servidor.contesta = { RespuestaHttp(0, "") }
        val cola = cola()
        cola.checar(checada("e1"))
        cola.checar(checada("i1", INICIO_DESCANSO))
        cola.checar(checada("f1", FIN_DESCANSO))
        servidor.mandadas.clear()
        servidor.contesta = { delay(5_000); subio() }

        val antes = currentTime
        cola.alDia("ana")
        assertEquals(PLAZO_ENFRENTE_MS, currentTime - antes)
        assertEquals("Lo que tarda en contestar no se da por hecho", true, cola.leFalta(VENUE, "ana"))
        advanceTimeBy(5_000)
        assertEquals("Una petición, en orden", listOf("e1", "i1", "f1"), servidor.llaves())
        assertEquals(false to 0, cola.leFalta(VENUE, "ana") to dao.todas().size)
    }

    /** El SERVIDOR se detuvo en la segunda: la primera ya quedó, y de la segunda en adelante nadie sabe. */
    @Test fun `si no contesta a todas, la hoja es lo que dijo mas lo que falta`() = runTest {
        recordar()
        servidor.contesta = { RespuestaHttp(0, "") }
        val cola = cola()
        cola.checar(checada("e1").copy(ocurrioAt = NUEVE))
        cola.checar(checada("i1", INICIO_DESCANSO).copy(ocurrioAt = NUEVE + 1))
        servidor.contesta = { if (it.llave == "e1") quedo("te-1") else RespuestaHttp(503, "") }
        cola.alDia("ana")

        assertEquals(listOf("i1"), dao.todas().map { it.llave })
        assertEquals(true, cola.leFalta(VENUE, "ana"))
        val recuerda = memoria.de(VENUE, "ana")!!
        assertEquals("te-1" to 1L, recuerda.turno?.timeEntryId to recuerda.hasta)
        assertEquals("te-1" to "i1", cola.turnoAhora(VENUE, recuerda)?.run { timeEntryId to descanso })
    }

    @Test fun `las fotos que no caben van en la siguiente peticion`() = runTest {
        servidor.contesta = { RespuestaHttp(0, "") }
        val cola = cola()
        for (i in 1..3) cola.checar(checada("e$i").copy(foto = ByteArray(350 * 1024)))
        val salieron = mutableListOf<Int>()
        servidor.contesta = { salieron += servidor.mandadas.size; if (salieron.size == 2) RespuestaHttp(0, "") else subio() }
        servidor.mandadas.clear()
        cola.alDia("ana")
        assertEquals("Una por petición: la segunda no contesta, y la tercera ni sale", listOf("e1", "e2"), servidor.llaves())
    }

    /** Su Entrada y su Salida subieron juntas, y a la Entrada la rechazaron: la Salida la nombraba. */
    @Test fun `la salida de una entrada que se rechaza en la misma peticion sube otra vez sin nombrarla`() = runTest {
        servidor.contesta = { RespuestaHttp(0, "") }
        val cola = cola()
        cola.checar(checada("e1"))
        cola.checar(checada("s1", SALIDA))
        servidor.mandadas.clear()
        servidor.contesta = { if (it.llave == "e1") rechazo(422, "HORA_FUERA_DE_RANGO", "Fuera de rango.") else if (it.llaveEntrada != null) noEsta() else subio() }
        cola.alDia("ana")
        assertEquals(listOf("e1" to null, "s1" to "e1", "s1" to null), servidor.mandadas.map { it.llave to it.llaveEntrada })
        assertEquals(listOf("e1" to EstadoDeChecada.REVISION), dao.todas().map { it.llave to it.estado })
    }

    // MARK: - Con el reloj de la caja movido (Codex r7 y r8): son las 9:00 y lo que lleve la prueba, y la caja dice otra cosa

    private suspend fun TestScope.toca(cola: ColaDeChecadas, llave: String, tipo: TipoDeChecada, desfase: Long, entrada: String? = null, descanso: String? = null) =
        cola.checar(checada(llave, tipo, llaveEntrada = entrada).copy(ocurrioAt = NUEVE + currentTime + desfase, descanso = descanso))

    /** Lo que contesta el SERVIDOR, con su reloj: está en ese turno. Con [codigo], rechaza la checada, que para él se tocó a las [hora]. */
    private fun TestScope.estaEn(turno: String, desde: String, llave: String, descanso: String? = null, codigo: String? = null, hora: Long = NUEVE): RespuestaHttp {
        val ahora = """"ahora":{"turno":${enJson(TurnoRecordado(desde, turno, llave, descanso != null, descanso))},"leidoEn":${(NUEVE + currentTime) * 1_000}}"""
        return if (codigo == null) RespuestaHttp(201, """{"timeEntryId":"$turno",$ahora}""")
        else RespuestaHttp(409, """{"message":"No.","code":"$codigo","details":{"hora":"${Instant.ofEpochMilli(hora)}",$ahora}}""")
    }

    /**
     * Entró en otra caja a las 9:00. En ésta, sin internet y con una hora de atraso, marcó otra vez su Entrada y luego su Salida: las dos siguen por
     * subir. La caja se reinició (o es WINDOWS), y la respuesta tarda más que lo que separa a las dos marcas.
     */
    @Test fun `quien ya marco su salida ya salio aunque la caja vaya atrasada, tambien al reabrir la app (Codex r7 #1, r8 #1 y #2)`() = runTest {
        recordar()
        servidor.contesta = { RespuestaHttp(0, "") }
        val cola = cola()
        advanceTimeBy(2 * MINUTO)
        toca(cola, "e1", ENTRADA, -HORA)
        advanceTimeBy(28 * MINUTO)
        toca(cola, "s1", SALIDA, -HORA, entrada = "e1")
        cola.instante = { InstanteMonotonico("p:dos", currentTime) }
        servidor.contesta = {
            val dice = estaEn("te-b", "2026-12-25T15:00:00Z", "eb", codigo = if (it.llave == "e1") "YA_TIENE_ENTRADA" else "ENTRADA_NO_ENCONTRADA", hora = it.ocurrioAt + HORA)
            dice.also { delay(40 * MINUTO) }
        }
        cola.alDia("ana")
        advanceTimeBy(90 * MINUTO)   // nadie la espera ya, pero la respuesta llega

        assertEquals("te-b", memoria.de(VENUE, "ana")!!.turno?.timeEntryId)
        assertEquals("Las dos siguen por subir", listOf("e1", "s1"), dao.todas().map { it.llave })
        assertNull(cola.turnoAhora(VENUE, memoria.de(VENUE, "ana")!!))
        assertNull(cola().turnoAhora(VENUE, MemoriaDelChecador(almacen).de(VENUE, "ana")!!))
    }

    /** La misma Salida sin aceptar, y mientras seguía por subir entró otra vez en la otra caja. El reloj de ésta va adelantado. */
    @Test fun `una salida sin aceptar no la saca del turno que empezo despues, ni aunque suban otras (Codex r8)`() = runTest {
        recordar()
        servidor.contesta = { RespuestaHttp(0, "") }
        val cola = cola()
        toca(cola, "e1", ENTRADA, 2 * HORA)
        advanceTimeBy(30 * MINUTO)
        toca(cola, "s1", SALIDA, 2 * HORA, entrada = "e1")
        fun contestaCon(turno: String, desde: String) {
            servidor.contesta = {
                if (it.llave == "i1") estaEn(turno, desde, "eb", descanso = "i1")
                else estaEn(turno, desde, "eb", codigo = if (it.llave == "e1") "YA_TIENE_ENTRADA" else "ENTRADA_NO_ENCONTRADA", hora = it.ocurrioAt - 2 * HORA)
            }
        }
        contestaCon("te-b", "2026-12-25T15:00:00Z")
        cola.alDia("ana")
        assertNull("Del que estaba abierto sí", cola.turnoAhora(VENUE, memoria.de(VENUE, "ana")!!))

        contestaCon("te-c", "2026-12-25T16:00:00Z")   // las 10:00: después de su salida de las 9:30
        advanceTimeBy(60 * MINUTO)
        toca(cola, "i1", INICIO_DESCANSO, 2 * HORA, entrada = "eb")
        assertEquals(listOf("e1", "s1"), dao.todas().map { it.llave })
        for (c in listOf(cola, cola())) assertEquals("te-c" to "i1", c.turnoAhora(VENUE, MemoriaDelChecador(almacen).de(VENUE, "ana")!!)?.run { timeEntryId to descanso })
    }

    /** Le aceptaron la salida y la app murió antes de borrarla. Su entrada chocó, así que ya no vuelve a subir con las demás. */
    @Test fun `una salida aceptada tampoco cuenta cuando suben otras despues`() = runTest {
        recordar()
        servidor.contesta = { RespuestaHttp(0, "") }
        val cola = cola()
        toca(cola, "e1", ENTRADA, 2 * HORA)
        advanceTimeBy(MINUTO)
        toca(cola, "s1", SALIDA, 2 * HORA, entrada = "e1")
        servidor.contesta = { if (it.llave == "e1") estaEn("te-b", "2026-12-25T15:00:00Z", "eb", codigo = "YA_TIENE_ENTRADA") else subio("te-b") }
        dao.borra = false
        cola.alDia("ana")
        dao.borra = true
        advanceTimeBy(60 * MINUTO)
        servidor.contesta = { estaEn("te-c", "2026-12-25T16:00:00Z", "ec", descanso = "i1".takeIf { _ -> it.llave == "i1" }, codigo = "YA_TIENE_ENTRADA".takeIf { _ -> it.llave == "e1" }) }
        val reabierta = cola()
        toca(reabierta, "i1", INICIO_DESCANSO, 2 * HORA, entrada = "ec")
        assertEquals("Su entrada sigue chocando y ella espera detrás", listOf("e1", "s1"), dao.todas().map { it.llave })

        assertEquals("te-c" to "i1", reabierta.turnoAhora(VENUE, MemoriaDelChecador(almacen).de(VENUE, "ana")!!)?.run { timeEntryId to descanso })
    }

    @Test fun `el regreso termina su descanso aunque la caja vaya atrasada (Codex r7 #2)`() = runTest {
        recordar()
        servidor.contesta = { RespuestaHttp(0, "") }
        val cola = cola()
        toca(cola, "e1", ENTRADA, -HORA)
        advanceTimeBy(10 * MINUTO)
        toca(cola, "i1", INICIO_DESCANSO, -HORA, entrada = "e1")
        advanceTimeBy(20 * MINUTO)
        toca(cola, "f1", FIN_DESCANSO, -HORA, descanso = "i1")
        servidor.contesta = { if (it.llave == "e1") estaEn("te-1", "2026-12-25T15:00:00Z", "e1") else RespuestaHttp(503, "") }
        cola.alDia("ana")

        assertEquals(listOf("i1", "f1"), dao.todas().map { it.llave })
        assertEquals("te-1" to false, cola.turnoAhora(VENUE, memoria.de(VENUE, "ana")!!)?.run { timeEntryId to enDescanso })
    }

    /** Salió, volvió a entrar y salió a descanso, todo sin internet. Sube junto, y la app muere antes de borrar lo que ya le aceptaron. */
    @Test fun `una salida que ya le aceptaron no la saca del turno siguiente al reabrir la app (Codex r7 #4, r8 #4)`() = runTest {
        recordar()
        servidor.contesta = { RespuestaHttp(0, "") }
        val cola = cola()
        toca(cola, "e1", ENTRADA, HORA)
        advanceTimeBy(60 * MINUTO)
        toca(cola, "s1", SALIDA, HORA, entrada = "e1")
        advanceTimeBy(30 * MINUTO)
        toca(cola, "e2", ENTRADA, HORA)
        advanceTimeBy(20 * MINUTO)
        toca(cola, "i2", INICIO_DESCANSO, HORA, entrada = "e2")
        cola.instante = { InstanteMonotonico("p:dos", currentTime) }   // WINDOWS, o la caja se reinició
        servidor.contesta = { estaEn("te-2", "2026-12-25T16:30:00Z", "e2", descanso = "i2") }
        dao.borra = false
        cola.alDia("ana")

        assertEquals(4, dao.todas().size)
        assertEquals("te-2" to "i2", cola().turnoAhora(VENUE, MemoriaDelChecador(almacen).de(VENUE, "ana")!!)?.run { timeEntryId to descanso })
    }

    @Test fun `con el reloj de la caja adelantado, lo que confirma el SERVIDOR no borra el turno que empezo despues (Codex r11 #4 de la terminal)`() = runTest {
        val abierto = TurnoRecordado("2026-12-25T16:00:00Z", timeEntryId = "te-2")   // las 10:00; el reloj de esta caja va por las 12:00
        recordar(abierto)
        val cola = cola()
        cola.checar(checada("s1", SALIDA).copy(ocurrioAt = NUEVE + 3 * 3_600_000))   // no nombraba ninguno: el SERVIDOR cerró el de antes
        assertEquals(abierto, turnoRecordado())

        servidor.contesta = { quedo("te-2", abierto.clockInTime) }
        cola.checar(checada("e1").copy(ocurrioAt = NUEVE + 3 * 3_600_000))
        assertEquals(abierto, turnoRecordado())
    }

    @Test fun `el turno que se recuerda empieza a la hora que dice el SERVIDOR`() = runTest {
        recordar()
        servidor.contesta = { quedo("te-1", "2026-12-25T15:02:00.000Z") }
        cola().checar(checada("e1").copy(ocurrioAt = NUEVE + 3 * 3_600_000))
        assertEquals(Instant.parse("2026-12-25T15:02:00Z"), Instant.parse(turnoRecordado()!!.clockInTime))
    }

    @Test fun `una entrada que el SERVIDOR ya tenia y cuyo turno ya acabo no se recuerda abierta (Codex r2 #3)`() = runTest {
        recordar(TurnoRecordado("2026-12-24T15:00:00Z", timeEntryId = "te-ayer"))
        servidor.contesta = { quedo(null) }

        cola().checar(checada("hoy").copy(ocurrioAt = NUEVE))

        assertNull("Ni ése, ni el de ayer", turnoRecordado())
    }

    @Test fun `si el SERVIDOR dice que ese turno ya tiene salida, la caja deja de recordarlo abierto, y sólo ése (Codex r2 #5)`() = runTest {
        val deHoy = TurnoRecordado("2026-12-25T15:00:00Z", timeEntryId = "te-hoy")
        recordar(deHoy)
        val cola = cola()
        fun yaTieneSalida(abierto: String?) =
            RespuestaHttp(409, """{"message":"Esta entrada ya tiene salida.","code":"YA_TIENE_SALIDA","details":${quedo(abierto, deHoy.clockInTime).body}}""")

        servidor.contesta = { yaTieneSalida("te-hoy") }
        cola.checar(checada("s1", SALIDA).copy(ocurrioAt = NUEVE))
        assertEquals("El de ayer no es el de hoy", deHoy, turnoRecordado())

        servidor.contesta = { yaTieneSalida(null) }
        cola.checar(checada("s2", SALIDA).copy(ocurrioAt = NUEVE))
        assertNull(turnoRecordado())
    }

    @Test fun `la confirmacion tardia de una entrada no termina el descanso que empezo despues (Codex r5 #1)`() = runTest {
        servidor.contesta = { RespuestaHttp(0, "") }   // la registró, y se perdió la respuesta
        val cola = cola(arrancada = true)
        cola.checar(checada("e1").copy(ocurrioAt = NUEVE))
        val enDescanso = TurnoRecordado("2026-12-25T14:59:59Z", "te-1", llaveEntrada = "e1", enDescanso = true, descanso = "d1")
        recordar(enDescanso)   // lo empezó en otra tablet y aquí se identificó

        servidor.contesta = { subio("te-1") }
        advanceTimeBy(5 * 60_000)

        assertEquals(emptyList<ChecadaPendienteEntity>(), dao.todas())
        assertEquals(enDescanso, turnoRecordado())
    }

    @Test fun `el regreso confirmado tarde no termina el descanso que la caja ya sabe que sigue`() = runTest {
        servidor.contesta = { RespuestaHttp(0, "") }
        val cola = cola(arrancada = true)
        cola.checar(checada("f1", FIN_DESCANSO, turno = "te-1").copy(descanso = "d1"))
        val enElSegundo = TurnoRecordado("2026-12-26T15:00:00Z", timeEntryId = "te-1", enDescanso = true, descanso = "d2")
        recordar(enElSegundo)   // lo empezó en otra tablet y aquí se identificó

        servidor.contesta = { quedo("te-1", "2026-12-26T15:00:00Z", descanso = "d2") }
        advanceTimeBy(5 * 60_000)

        assertEquals(emptyList<ChecadaPendienteEntity>(), dao.todas())
        assertEquals(enElSegundo, turnoRecordado())
    }

    @Test fun `al identificarse se sueltan las esperas de esa persona`() = runTest {
        servidor.contesta = { RespuestaHttp(500, "") }
        val cola = cola()
        cola.checar(checada("e1"))
        servidor.contesta = { subio() }

        assertEquals(true, cola.tieneAlgo(VENUE, "ana"))
        cola.alDia("ana")
        assertEquals(false, cola.tieneAlgo(VENUE, "ana"))
    }

    @Test fun `lo guardado cambia el turno que ve la persona, menos lo que el SERVIDOR ya rechazo`() = runTest {
        servidor.contesta = { RespuestaHttp(0, "") }
        val cola = cola()
        cola.checar(checada("e1"))
        assertEquals("e1", cola.enLaHoja(null)?.llaveEntrada)
        assertNull("En otra sucursal no", cola.enLaHoja(null, "venue-2"))

        servidor.contesta = { rechazo(409, "YA_TIENE_ENTRADA", "Ya tienes entrada.") }
        cola.alDia("ana")
        val deOtraCaja = TurnoRecordado("2026-12-25T14:00:00Z", timeEntryId = "te-pax")
        assertEquals(deOtraCaja, cola.enLaHoja(deOtraCaja))
    }

    @Test fun `en revision, Reintentar la vuelve a mandar y Descartar la quita`() = runTest {
        servidor.contesta = { rechazo(403, "ATTENDANCE_DISABLED", "La asistencia está apagada.") }
        val cola = cola()
        cola.checar(checada("e1"))
        assertEquals(EstadoDeChecada.REVISION, dao.todas().single().estado)

        assertEquals("ATTENDANCE_DISABLED", (cola.reintentar("e1") as RespuestaDeChecada.Rechazada).codigo)
        assertEquals(EstadoDeChecada.REVISION, dao.todas().single().estado)

        servidor.contesta = { subio("te-1") }
        assertEquals("te-1", (cola.reintentar("e1") as RespuestaDeChecada.Subio).timeEntryId)
        assertEquals(0, dao.todas().size)

        servidor.contesta = { rechazo(403, "ATTENDANCE_DISABLED", "La asistencia está apagada.") }
        cola.checar(checada("e2"))
        cola.quitar("e2")
        assertEquals(0, dao.todas().size)
    }

    @Test fun `en revision, un choque que sigue igual regresa a revision en ese momento`() = runTest {
        servidor.contesta = { rechazo(409, "YA_TIENE_ENTRADA", "Ya tienes entrada registrada.") }
        val cola = cola(arrancada = true)
        cola.checar(checada("e1"))
        advanceTimeBy(PLAZO_DE_UN_CHOQUE_MS + 30 * 60_000)
        assertEquals(EstadoDeChecada.REVISION, dao.todas().single().estado)

        assertEquals("YA_TIENE_ENTRADA", (cola.reintentar("e1") as RespuestaDeChecada.Rechazada).codigo)

        assertEquals("No se esconde otras 48 h de quien la está viendo", EstadoDeChecada.REVISION, dao.todas().single().estado)
    }

    /** Entró, salió y volvió a entrar sin internet, con la hora de la tablet adelantada; el gerente las reintenta después, en cualquier orden. */
    @Test fun `la ultima entrada es la que toco al ultimo, no la que se reintento al ultimo (Codex r6 #1)`() = runTest {
        for (primero in listOf("e1", "e2")) {
            val despues = if (primero == "e1") "e2" else "e1"
            servidor.contesta = { rechazo(400, "HORA_FUERA_DE_RANGO", "Fuera de rango.") }
            val cola = cola()
            for (c in listOf(checada("e1"), checada("s1", SALIDA), checada("e2"))) cola.checar(c)
            servidor.contesta = { subio("te-1") }
            cola.reintentar(primero)
            servidor.contesta = { RespuestaHttp(0, "") }
            cola.reintentar(despues)

            for ((caso, laCola) in listOf("viva" to cola, "reiniciada" to cola())) {
                laCola.checar(checada("s2", SALIDA, turno = "te-1"))
                val nombra = dao.todas().single { it.llave == "s2" }.llaveEntrada
                // Si «e2» ya subió, reiniciada sólo sabe de su turno, que es el mismo.
                if (primero == "e1" || caso == "viva") assertEquals("$primero primero, $caso", "e2", nombra) else assertNull(nombra)
                dao.borrar("s2")
            }
            dao.todas().forEach { dao.borrar(it.llave) }
        }
    }

    /** La hoja decía «Trabajando» por «e2», que el SERVIDOR rechazó; «e1» ya había subido y su turno terminó en la terminal. */
    @Test fun `la salida no nombra una entrada que no es la que enseñaba la hoja (Codex r7 #1)`() = runTest {
        val cola = cola()
        cola.checar(checada("e1"))
        servidor.contesta = { rechazo(400, "HORA_FUERA_DE_RANGO", "Fuera de rango.") }
        cola.checar(checada("e2"))
        servidor.contesta = { RespuestaHttp(0, "") }
        cola.checar(checada("s2", SALIDA, llaveEntrada = "e2"))
        assertNull("El SERVIDOR busca la del turno", dao.todas().last().llaveEntrada)
    }

    // MARK: - La entrada repetida, después de su salida

    /** El turno de la mañana sigue abierto en otra tablet: choca toda Entrada, y la Salida que no nombra una que falte lo cierra. */
    private fun conElTurnoAbierto(yaExisten: Set<String> = emptySet()): suspend (ChecadaPendienteEntity) -> RespuestaHttp {
        var cerrado = false
        val repetidas = mutableSetOf<String>()
        return { f ->
            when {
                f.tipo == ENTRADA.name && f.llave in repetidas -> rechazo(409, "ENTRADA_REPETIDA", "Ya tenías una entrada abierta.")
                f.tipo == ENTRADA.name && cerrado && f.llave in yaExisten ->
                    RespuestaHttp(200, """{"timeEntryId":"te-1","repetida":true,"yaTerminada":true}""")
                f.tipo == ENTRADA.name -> if (cerrado) subio("te-de-mas") else yaTieneEntrada()
                cerrado || (f.timeEntryId == null && f.llaveEntrada != null) -> noEsta()
                else -> subio("te-manana").also { cerrado = true; repetidas += servidor.sinConfirmar.last() - yaExisten }
            }
        }
    }

    /** Reintentarla después de la Salida abría otro turno (Codex r7 #3): sale en ese momento y el SERVIDOR dice que era repetida. */
    @Test fun `tras su salida, la entrada que chocaba queda para el gerente`() = runTest {
        val cola = conLaEntradaChocada()
        servidor.contesta = conElTurnoAbierto()
        cola.checar(checada("s1", SALIDA, turno = "te-manana").copy(ocurrioAt = NUEVE + 1))
        runCurrent()

        assertEquals(listOf("s1", "e1"), servidor.llaves().takeLast(2))
        assertEquals(listOf(Triple("e1", EstadoDeChecada.REVISION, "ENTRADA_REPETIDA")), comoQuedaron())
        assertNull(turnoRecordado())
    }

    @Test fun `con dos entradas y dos salidas sin internet, la que cierra el turno nombra las dos y ninguna abre otro (Codex r8 #2)`() = runTest {
        contestan.value = false
        servidor.contesta = { RespuestaHttp(0, "") }
        val cola = cola(arrancada = true)
        listOf(checada("e1"), checada("e2"), checada("s1", SALIDA), checada("s2", SALIDA)).forEachIndexed { i, c -> cola.checar(c.copy(ocurrioAt = NUEVE + i)) }
        servidor.contesta = conElTurnoAbierto()
        contestan.value = true
        runCurrent()

        val revisadas = listOf("e1", "e2").map { Triple(it, EstadoDeChecada.REVISION, "ENTRADA_REPETIDA") }
        assertEquals(revisadas + Triple("s1", EstadoDeChecada.PENDIENTE, "ENTRADA_NO_ENCONTRADA"), comoQuedaron())
        cola.reintentar("e1") // el gerente, en «Operaciones por revisar»
        assertEquals(revisadas, comoQuedaron().dropLast(1))
    }

    @Test fun `la que si entro, porque su primera peticion llego tarde, se confirma sola (Codex r8 #1)`() = runTest {
        val cola = conLaEntradaChocada()
        servidor.contesta = conElTurnoAbierto(yaExisten = setOf("e1"))
        cola.checar(checada("s1", SALIDA, turno = "te-manana").copy(ocurrioAt = NUEVE + 1))
        runCurrent()
        assertEquals(emptyList<ChecadaPendienteEntity>(), dao.todas())
    }

    /** «s1» sólo la nombra a ella, así que la espera hasta que pasa a revisión: el SERVIDOR lo sabe aunque ya no salga sola. */
    @Test fun `la que se quedo en revision tambien va en la primera salida que sube, y solo en esa`() = runTest {
        val cola = conLaEntradaChocada()
        servidor.contesta = { if (it.tipo == ENTRADA.name) yaTieneEntrada() else subio("te-manana") }
        cola.checar(checada("s1", SALIDA).copy(ocurrioAt = NUEVE + 1))
        advanceTimeBy(PLAZO_DE_UN_CHOQUE_MS + 16 * 60_000)
        assertEquals(listOf(Triple("e1", EstadoDeChecada.REVISION, "YA_TIENE_ENTRADA")), comoQuedaron())
        cola.checar(checada("s2", SALIDA, turno = "te-hoy"))
        assertEquals(listOf(listOf("e1"), emptyList()), servidor.sinConfirmar.takeLast(2))
    }

    private fun comoQuedaron() = dao.todas().map { Triple(it.llave, it.estado, it.ultimoCodigo) }

    @Test fun `lo que lee quien revisa`() {
        assertEquals("Entrada de Persona ana", tituloDeChecada(checada("e1")))
        assertEquals("Inicio de descanso de Persona ana", tituloDeChecada(checada("d1", INICIO_DESCANSO)))
        assertEquals("Fin de descanso de Persona ana", tituloDeChecada(checada("d2", FIN_DESCANSO)))
        assertEquals("Ya tenía una entrada abierta.", motivoDeChecada("YA_TIENE_ENTRADA", "Ya tienes entrada registrada."))
        assertEquals("Ya tenía una entrada abierta.", motivoDeChecada("ENTRADA_REPETIDA", "Ya tenías una entrada abierta."))
        assertEquals("Ya tiene otro turno a esa hora o después: revisa sus checadas en Asistencia.", motivoDeChecada("ENTRADA_SE_ENCIMA", "No"))
        assertEquals("No pudimos saber a qué hora se hizo esta checada.",
            motivoDeChecada("HORA_FUERA_DE_RANGO", "No pudimos saber a qué hora se hizo esta checada."))
        assertEquals("El servidor no la aceptó.", motivoDeChecada(null, null))
    }

    @Test fun `viaja lo que espero, medido con el reloj que nadie mueve`() = runTest {
        contestan.value = false
        servidor.contesta = { RespuestaHttp(0, "") }
        val cola = cola(arrancada = true)
        cola.checar(checada("e1"))
        advanceTimeBy(3 * 3_600_000)
        servidor.contesta = { subio() }
        contestan.value = true
        runCurrent()

        assertEquals(3 * 3_600_000L, servidor.edades.last())
    }

    // MARK: - Piezas puras

    private fun lee(r: RespuestaHttp, tipo: TipoDeChecada) = leerRespuestaDeChecada(r, tipo)

    @Test fun `que significa cada respuesta`() {
        val definitivos = listOf(
            "HORA_FUERA_DE_RANGO" to 422, "PERSONA_DADA_DE_BAJA" to 409, "FIRMA_INVALIDA" to 422, "ATTENDANCE_DISABLED" to 403,
            "SALIDA_ANTES_DE_ENTRADA" to 422, "LLAVE_REUSADA" to 409, "YA_TIENE_SALIDA" to 409, "SALIDA_SE_ENCIMA" to 409,
            "DESCANSO_POR_REVISAR" to 409, "ENTRADA_REPETIDA" to 409,
        )
        for ((codigo, status) in definitivos) {
            assertEquals(codigo, RespuestaDeChecada.Rechazada(codigo, "No", true, status), lee(rechazo(status, codigo, "No"), ENTRADA))
        }
        for (codigo in listOf("YA_TIENE_ENTRADA", "ENTRADA_NO_ENCONTRADA", "ENTRADA_SE_ENCIMA", "DESCANSO_NO_ENCONTRADO", "UNO_QUE_NO_CONOCE")) {
            assertEquals(codigo, RespuestaDeChecada.Rechazada(codigo, "No", false, 409), lee(rechazo(409, codigo, "No"), ENTRADA))
        }
        assertEquals(
            "Un 400 del SERVIDOR sin código es de forma: no se arregla solo",
            RespuestaDeChecada.Rechazada("HTTP_400", "Falta la firma", true, 400), lee(RespuestaHttp(400, """{"message":"Falta la firma"}"""), ENTRADA),
        )
        assertEquals("2026-12-25T20:00:00.000Z", (lee(RespuestaHttp(409,
            """{"message":"Ya","code":"YA_TIENE_SALIDA","details":{"clockOutTime":"2026-12-25T20:00:00.000Z"}}"""), SALIDA) as RespuestaDeChecada.Rechazada).clockOutTime)

        // Llegó a un turno que ya estaba cerrado y no lo cambió: 201, con la hora que sí quedó.
        val noUsada = """{"timeEntryId":"te-1","repetida":false,"hora":"2026-12-25T20:00:00.000Z","totalHours":0,"salidaNoUsada":true}"""
        assertEquals(RespuestaDeChecada.Subio("te-1", 0.0, cerradoA = "2026-12-25T20:00:00.000Z"), lee(RespuestaHttp(201, noUsada), SALIDA))
        assertNull((lee(subio(), SALIDA) as RespuestaDeChecada.Subio).cerradoA)

        // Cómo quedó la persona: igual en un 2xx y en un rechazo; sin turno no es lo mismo que no decirlo.
        fun ahoraEn(json: String) = listOf(
            lee(RespuestaHttp(200, """{"timeEntryId":"te-1",$json}"""), ENTRADA).ahora,
            lee(RespuestaHttp(409, """{"message":"Ya","code":"YA_TIENE_SALIDA","details":{$json}}"""), SALIDA).ahora,
        ).also { assertEquals(it[0], it[1]) }.first()
        assertEquals(
            ComoQuedo(TurnoRecordado("2026-12-25T15:00:00.000Z", "te-1", "e1", enDescanso = true, descanso = "k-9"), 1_798_636_157_167_250),
            ahoraEn(""""ahora":{"turno":{"timeEntryId":"te-1","clockInTime":"2026-12-25T15:00:00.000Z","llaveEntrada":"e1","descanso":"k-9"},"leidoEn":1798636157167250}"""),
        )
        assertEquals(TurnoRecordado("2026-12-25T15:00:00.000Z", "te-1"),
            ahoraEn(""""ahora":{"turno":{"timeEntryId":"te-1","clockInTime":"2026-12-25T15:00:00.000Z","llaveEntrada":null,"descanso":null},"leidoEn":1}""")?.turno)
        assertEquals(ComoQuedo(null, 1), ahoraEn(""""ahora":{"turno":null,"leidoEn":1}"""))
        fun vigente(dice: String) = ahoraEn(""""ahora":{"turno":{"timeEntryId":"te-1","clockInTime":"2026-12-25T15:00:00.000Z"$dice},"leidoEn":1}""")!!.turno!!.vigenteHasta
        assertEquals(NUEVE + HORA, vigente(""","vigenteHasta":"2026-12-25T16:00:00.000Z""""))
        assertEquals("El negocio apagó la salida olvidada", SIN_LIMITE, vigente(""","vigenteHasta":null"""))
        assertNull("Uno que no lo manda", vigente(""))
        for (sinDecirlo in listOf(""""x":1""", """"ahora":null""", """"ahora":{"leidoEn":1}""", """"ahora":{"turno":null}""")) assertNull(sinDecirlo, ahoraEn(sinDecirlo))

        val sinSaber = listOf(
            RespuestaHttp(0, ""), RespuestaHttp(500, """{"message":"x","code":"YA_TIENE_ENTRADA"}"""), RespuestaHttp(502, "<html>"),
            rechazo(409, "CHECADA_EN_PROCESO", "Espera"), rechazo(429, "TOO_MANY", "Espera"), RespuestaHttp(403, "<html>"),
            RespuestaHttp(404, """{"message":"Not found"}"""), RespuestaHttp(401, """{"message":"Unauthorized"}"""),
            RespuestaHttp(200, "<html>portal del WiFi</html>"), RespuestaHttp(400, "<html>proxy</html>"),
        )
        for (r in sinSaber) for (tipo in TipoDeChecada.entries) assertTrue("$tipo $r", lee(r, tipo) is RespuestaDeChecada.SinSaber)

        val sinSuTurno = RespuestaHttp(201, """{"success":true,"guardado":true,"repetida":false}""")
        for (tipo in listOf(INICIO_DESCANSO, FIN_DESCANSO)) assertEquals(RespuestaDeChecada.Subio(null), lee(sinSuTurno, tipo))
        for (tipo in listOf(ENTRADA, SALIDA)) assertTrue("Ésas siempre traen su turno", lee(sinSuTurno, tipo) is RespuestaDeChecada.SinSaber)
    }

    @Test fun `la lista de lo que contesto, una por una`() {
        val filas = listOf(checada("e1"), checada("s1", SALIDA), checada("e2"))
        val parcial = RespuestaHttp(200, """{"success":true,"checadas":[{"llave":"e1","status":201,"cuerpo":{"timeEntryId":"te-1"}},
            {"llave":"s1","status":409,"cuerpo":{"message":"Ya","code":"YA_TIENE_SALIDA"}}]}""")
        val (e1, s1, e2) = leerRespuestas(parcial, filas + checada("s2", SALIDA)).also { assertEquals("De la que sigue no se dice nada", 3, it.size) }
        assertEquals(RespuestaDeChecada.Subio("te-1") to RespuestaDeChecada.Rechazada("YA_TIENE_SALIDA", "Ya", true, 409), e1 to s1)
        assertEquals("Se detuvo antes de ella", RespuestaDeChecada.SinSaber("SIN_CONFIRMACION"), e2)
        for (r in listOf(RespuestaHttp(0, ""), RespuestaHttp(503, ""), RespuestaHttp(200, "<html>portal"), RespuestaHttp(200, "{}"), RespuestaHttp(404, """{"message":"No existe"}"""))) {
            assertTrue("$r", leerRespuestas(r, filas).all { it is RespuestaDeChecada.SinSaber })
        }
    }

    @Test fun `las que suben juntas`() {
        val e1 = checada("e1")
        val s1 = checada("s1", SALIDA, llaveEntrada = "e1")
        val e2 = checada("e2")
        fun suben(vararg filas: ChecadaPendienteEntity, ahora: Long = 10) = lasQueSuben(filas.toList(), ahora).map { it.llave }
        assertEquals("Todas, en orden", listOf("e1", "s1", "e2"), suben(e1, s1, e2))
        assertEquals("La que espera respuesta detiene a las suyas", emptyList<String>(), suben(e1.copy(proximoIntentoEn = 50), s1, e2))
        assertEquals("y a las que van detrás", listOf("e1"), suben(e1, s1.copy(proximoIntentoEn = 50), e2))
        val chocada = e1.copy(proximoIntentoEn = 50, primerChoqueEn = 5)
        assertEquals("La que ya chocó sólo detiene a las que no saben de otro turno", listOf("e2"), suben(chocada, s1, e2))
        assertEquals("Ni a la salida que además nombra otro turno", listOf("s1", "e2"), suben(chocada, s1.copy(timeEntryId = "te-0"), e2))
        assertEquals("ni a un descanso, que no la espera", listOf("i1"), suben(chocada, checada("i1", INICIO_DESCANSO, llaveEntrada = "e1")))
        assertEquals("Y a su hora se reintenta", listOf("e1", "e2"), suben(chocada, s1, e2, ahora = 50))
        assertEquals("Las de otra sucursal van aparte", listOf("e1"), suben(e1, checada("x").copy(venueId = "venue-2"), e2))
        assertEquals("De a 50", 50, suben(*Array(60) { checada("k$it") }).size)
        assertEquals(emptyList<String>(), suben())
    }

    @Test fun `el turno con lo guardado encima, en el orden en que lo toco`() {
        /** Nada de esto lo ha contestado el SERVIDOR. */
        fun con(turno: TurnoRecordado?, vararg filas: ChecadaPendienteEntity) = turnoConLoGuardado(turno, hasta = 0, emptyMap(), filas.mapIndexed { i, f -> f.copy(orden = i + 1L) })
        val deAyer = TurnoRecordado("2026-12-24T15:00:00Z", timeEntryId = "te-1")
        val e1 = checada("e1").copy(ocurrioAt = 1_798_200_000_000)
        val s1 = checada("s1", SALIDA).copy(ocurrioAt = 1_798_232_400_000)   // el 25, a las 21:00Z
        assertEquals(TurnoRecordado("2026-12-25T12:00:00Z", llaveEntrada = "e1"), con(deAyer, e1))
        assertNull("Sin nombrar ninguno, el que ya había empezado", con(deAyer, s1))
        val deManana = TurnoRecordado("2026-12-26T15:00:00Z", timeEntryId = "te-3")
        assertEquals("La salida de ayer que sigue por subir no saca a quien hoy ya entró en otro aparato", deManana, con(deManana, e1, s1))
        assertEquals("Ni la que nombra otro turno", deManana, con(deManana, s1.copy(timeEntryId = "te-1", ocurrioAt = 1_798_300_000_000)))

        fun inicio(llave: String, ms: Long = NUEVE) = checada(llave, INICIO_DESCANSO).copy(ocurrioAt = ms)
        fun regreso(ms: Long = NUEVE) = checada("f$ms", FIN_DESCANSO).copy(ocurrioAt = ms)
        fun enDescanso(cual: String) = deAyer.copy(enDescanso = true, descanso = cual)
        assertEquals(enDescanso("i1"), con(deAyer, inicio("i1")))
        assertEquals(deAyer, con(deAyer, inicio("i1"), regreso()))
        assertEquals("Lo nombre o no", deAyer, con(enDescanso("d2"), regreso().copy(descanso = "d1")))
        assertEquals("Regresó del primero y salió al segundo", enDescanso("i2"), con(enDescanso("i1"), regreso(), inicio("i2")))
        assertEquals("Dos seguidos sin regreso: está en el último", enDescanso("i2"), con(deAyer, inicio("i1"), inicio("i2")))
        assertEquals("Van como los tocó, aunque le hayan atrasado el reloj entre uno y otro", enDescanso("i2"), con(deAyer, inicio("i1"), regreso(NUEVE + 1), inicio("i2", NUEVE - 1)))
        assertEquals("Si lo nombra es ése, aunque el reloj vaya atrás", deManana, con(deManana.copy(enDescanso = true, descanso = "i1"), regreso().copy(descanso = "i1")))
        assertNull("Sin turno no hay descanso que enseñar", con(null, inicio("i1")))
        assertNull("ni un regreso inventa uno", con(null, regreso()))
        assertEquals("El de ayer, que sigue por subir, no la saca a descanso hoy", deManana, con(deManana, inicio("i1")))
        assertEquals("Aunque el reloj vaya atrás, si nombra su turno es de ése", "i1", con(deManana, inicio("i1").copy(timeEntryId = "te-3"))?.descanso)
        assertEquals("o su entrada", "i1", con(deManana.copy(llaveEntrada = "e3"), inicio("i1").copy(llaveEntrada = "e3"))?.descanso)
        assertNull("Entró, salió a descanso y se fue", con(null, e1, inicio("i1"), s1))
    }

    @Test fun `lo que el SERVIDOR ya conto no se cuenta otra vez, menos una salida que no acepto (hz 5930cb52 D2)`() {
        val dice = TurnoRecordado("2026-12-25T15:00:00Z", timeEntryId = "te-1")
        val chocada = checada("e1").copy(orden = 1, ocurrioAt = NUEVE, primerChoqueEn = 5)
        val inicio = checada("i1", INICIO_DESCANSO).copy(orden = 2, ocurrioAt = NUEVE)
        fun con(hasta: Long, vararg filas: ChecadaPendienteEntity, salidas: Map<String, Long> = emptyMap()) = turnoConLoGuardado(dice, hasta, salidas, filas.toList())
        assertEquals(dice, con(2, chocada, inicio))
        assertEquals("i1", con(1, chocada, inicio)?.descanso)
        val salida = checada("s1", SALIDA, llaveEntrada = "e1").copy(orden = 2, ocurrioAt = NUEVE - HORA)
        assertEquals("Ya la aceptó, y la app murió antes de borrarla", dice, con(2, chocada, salida))
        assertNull("Quien ya marcó su salida ya salió, aunque su entrada repetida haya chocado (Codex r2 #1)", con(2, chocada, salida, salidas = mapOf("s1" to NUEVE + 1)))
        assertEquals("La tocó antes de este turno, diga lo que diga la caja", dice, con(2, salida.copy(ocurrioAt = NUEVE + HORA), salidas = mapOf("s1" to NUEVE - 1)))
    }

    @Test fun `cuanto espero una checada`() {
        val tocada = InstanteMonotonico("boot-1", 1_000)
        assertEquals(9_000L, edadDeLaChecada(0, tocada, InstanteMonotonico("boot-1", 10_000), 999_999_999))
        assertNull("Otro arranque: no se sabe", edadDeLaChecada(0, tocada, InstanteMonotonico("boot-2", 10_000), 9_000))
        assertNull(edadDeLaChecada(0, null, InstanteMonotonico("boot-1", 10_000), 9_000))

        // WINDOWS no sabe decir en qué arranque va, y su reloj puede no contar lo que la PC estuvo suspendida.
        val enWindows = InstanteMonotonico("p:uno", 1_000)
        assertEquals(9_000L, edadDeLaChecada(0, enWindows, InstanteMonotonico("p:uno", 10_000), 9_500))
        assertNull("Suspendida 8 horas: los dos relojes ya no cuentan lo mismo",
            edadDeLaChecada(0, enWindows, InstanteMonotonico("p:uno", 10_000), 8 * 3_600_000))
    }

    private companion object {
        const val HOY = 1_766_700_000_000L
        const val NUEVE = 1_798_210_800_000L   // 2026-12-25T15:00:00Z, las 9:00 en México
        const val VENUE = "venue-1"
        const val PIN = "2468"
        const val MINUTO = 60_000L
        const val HORA = 60 * MINUTO

        fun subio(turno: String = "te-1", horas: Double? = null) = RespuestaHttp(
            201, """{"success":true,"timeEntryId":"$turno","repetida":false,"hora":"2026-12-25T15:02:00.000Z"${horas?.let { ""","totalHours":$it""" }.orEmpty()}}""",
        )
        /** Cuándo contesta el SERVIDOR: a las 9:00, y cada respuesta después de la anterior. */
        private val leidas = java.util.concurrent.atomic.AtomicLong(NUEVE * 1_000)
        /** Subió, y el SERVIDOR dice cómo quedó: en ese turno, o fuera. Con [subio], lo que se sigue de lo que ya había ([Red.abierto]). */
        fun quedo(turno: String?, desde: String = "2026-12-25T14:00:00Z", descanso: String? = null): RespuestaHttp {
            val suyo = enJson(turno?.let { TurnoRecordado(desde, it, enDescanso = descanso != null, descanso = descanso) })
            return RespuestaHttp(200, """{"timeEntryId":"te-1","ahora":{"turno":$suyo,"leidoEn":${leidas.incrementAndGet()}}}""")
        }
        private fun enJson(t: TurnoRecordado?): String {
            fun texto(x: String?) = x?.let { "\"$it\"" }
            return t?.run { """{"timeEntryId":${texto(timeEntryId)},"clockInTime":"$clockInTime","llaveEntrada":${texto(llaveEntrada)},"descanso":${texto(descanso)}}""" }.toString()
        }
        fun rechazo(status: Int, codigo: String, mensaje: String) =
            RespuestaHttp(status, """{"success":false,"message":"$mensaje","code":"$codigo"}""")
    }
}
