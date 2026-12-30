package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.CODIGO_CAJA_YA_ABIERTA
import com.avoqado.pos.cashdrawer.data.PendingDrawerOp
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventType
import io.mockk.coEvery
import io.mockk.every
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:29f1cd57:D2: dos tabletas abren la misma caja casi a la vez. La CAJERA de A abre y el SERVIDOR no le contesta; otra tableta abre la
 * suya (B); la de A, que todavía ve su caja, retira $50, luego ve la de B y la cierra. Su cola queda «abrir A · retiro de A · cerrar B».
 * Al ligarse A con la caja de B el retiro pasa a ser de B en el disco, pero la corrida seguía con su copia vieja: se lo saltaba y mandaba
 * el cierre. El SERVIDOR firmaba un faltante falso de $50 y el retiro quedaba «Llegó después» (medido en la SAMSUNG, 30-dic).
 */
class CierreTrasLaCajaDeOtroAparatoTest {

    private val a = "1b4e28ba-2fa1-11d2-883f-0016d3cca427"
    private val b = "cmsrvcajadelaotra00000001"
    private val abrioA = haceMinutos(20)
    private val abrioB = haceMinutos(15)

    private val almacen = AlmacenDelCierre()
    private val dao = FakeCashDrawerDao()
    private val llamadas = mutableListOf<LlamadaCapturada>()

    /** El SERVIDOR liga la apertura de A a la caja que ya tenía abierta la otra tableta. */
    private val ligadaAB = "/cash-drawer/open" to
        (201 to sesionJson(b, cajaCreada = false, localId = "llave-de-la-otra", openedAt = abrioB, startingAmount = 300.0))
    private val retiroBien = "/cash-drawer/pay-out" to (200 to """{"success":true}""")
    private val entradaBien = "/cash-drawer/pay-in" to (200 to """{"success":true}""")
    private val cierreBien = "/cash-drawer/close" to (200 to """{"success":true}""")
    private var rutas = mapOf(ligadaAB, retiroBien, entradaBien, cierreBien)
    private var ventasPorSubir = listOf<String>()
    private var bCerrada = false

    /** Como el SERVIDOR: «abrir» se liga a la caja abierta mientras no ACEPTE su cierre; después, crea la siguiente. */
    private val servidor = clienteDelCierre(llamadas) {
        if (llamadas.last().path.endsWith("/close") && rutas.getValue("/cash-drawer/close").first == 200) bCerrada = true
        if (bCerrada) rutas + abreC else rutas
    }
    private val repo = elRepo()

    /** Lo que contesta alguien en medio (un filtro de red, la página del WiFi) en lugar del SERVIDOR, sin el folio de la petición. */
    private var enMedio: Pair<Int, String>? = null

    /** El mismo SERVIDOR con un cliente de red de verdad, que es el que sabe quién contestó. */
    private val conRed by lazy {
        elRepo(OkHttpClient.Builder().addInterceptor { c ->
            enMedio?.let { (code, cuerpo) ->
                llamadas += LlamadaCapturada(c.request().url.encodedPath, "")
                Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(code).message("x").body(cuerpo.toResponseBody()).build()
            } ?: servidor.newCall(c.request()).execute().conEco(c.request())
        }.build())
    }

    private fun elRepo(client: OkHttpClient = servidor) = cashDrawerRepo(
        dao = dao,
        client = client,
        pendingCashSales = sinCobrosEnCola().also { coEvery { it.cajasDeCobrosPorSubir(any()) } answers { ventasPorSubir } },
        secureStorage = almacen.st,
        conectividad = conectividadDePrueba(hayRed = true),
    )

    private val abrirA = PendingDrawerOp("OPEN", a, 50_000, null, "ev-open", abrioA)
    private fun retiro(llave: String = "ev-retiro", at: Long = haceMinutos(10)) = PendingDrawerOp("PAY_OUT", a, 5_000, "hielo", llave, at)
    private fun entrada(at: Long = haceMinutos(9)) = PendingDrawerOp("PAY_IN", a, 2_000, "cambio", "ev-entrada", at)
    private val cerrarB = PendingDrawerOp("CLOSE", b, 25_000, null, "ev-close", haceMinutos(1))

    // El turno siguiente, abierto sin red después de cerrar.
    private val c = "7c9e6679-7425-40de-944b-e07fc1f90ae7"
    private val cEnElServidor = "cmsrvcajasiguiente0000001"
    private val abrirC = PendingDrawerOp("OPEN", c, 40_000, null, "ev-open-c", haceMinutos(0))
    private val entradaDeC = PendingDrawerOp("PAY_IN", c, 2_000, "cambio", "ev-entrada-c", haceMinutos(0))
    private val abreC = "/cash-drawer/open" to (201 to sesionJson(cEnElServidor, localId = "ev-open-c", startingAmount = 400.0))
    private val sinPermiso = "/cash-drawer/pay-out" to (403 to """{"message":"Sin permiso"}""")

    /** Lo que quedó en el aparato: las dos cajas abiertas en Caja, los movimientos colgados de A y la cola en el orden en que se hizo. */
    private fun enElAparato(vararg ops: PendingDrawerOp) = runBlocking {
        dao.insertSession(sesionLocal(a, openedAt = abrioA, startingAmountCents = 50_000))
        dao.insertSession(sesionLocal(b, openedAt = abrioB, startingAmountCents = 30_000))
        ops.filter { it.kind == "PAY_OUT" || it.kind == "PAY_IN" }
            .forEach { dao.insertEvent(eventoLocal(it.localId!!, it.sessionId, it.kind, it.amountCents, it.note, createdAt = it.at)) }
        almacen.cola = Json.encodeToString(ListSerializer(PendingDrawerOp.serializer()), ops.toList())
    }

    /** Lo que recibió el SERVIDOR, en orden, sin las lecturas. */
    private fun recibio() = llamadas.map { it.path.substringAfterLast('/') }.filter { it in setOf("open", "pay-in", "pay-out", "close") }
    private fun cuerpos(ruta: String) = llamadas.filter { it.path.endsWith("/$ruta") }.map { it.body }

    @Test fun `P1 el retiro sube antes que el cierre de la caja de la otra tableta`() = runBlocking {
        enElAparato(abrirA, retiro())

        repo.closeSession(b, 25_000, null) // la CAJERA cuenta $250: el fondo de $300 menos su retiro

        assertEquals("el cierre se adelantó al retiro: faltante falso de \$50", listOf("open", "pay-out", "close"), recibio())
        assertTrue("el retiro va a la caja que se cierra", cuerpos("pay-out").single().contains("\"$b\""))
        assertTrue("no queda nada por subir: ${almacen.laCola()}", almacen.laCola().isEmpty())
    }

    @Test fun `P1 tambien si el servidor contesta 409 y la caja de la otra sale de current`() = runBlocking {
        rutas = rutas + mapOf(
            "/cash-drawer/open" to (409 to """{"success":false,"code":"$CODIGO_CAJA_YA_ABIERTA","message":"x"}"""),
            "/cash-drawer/current" to (200 to sesionJson(
                b, eventoJson("srv-open", "OPEN", "300.00", localId = "llave-de-la-otra", createdAt = abrioB), openedAt = abrioB, startingAmount = 300.0,
            )),
        )
        enElAparato(abrirA, retiro(), cerrarB)

        repo.reproducirPendientes()

        assertEquals(listOf("open", "pay-out", "close"), recibio())
    }

    /** Con una entrada el corte falso era un sobrante. Todos los movimientos, en el orden en que se hicieron. */
    @Test fun `P1 suben todos sus movimientos en orden y al final el cierre`() = runBlocking {
        enElAparato(abrirA, retiro(), entrada(), retiro("ev-retiro-2", haceMinutos(8)), cerrarB)

        repo.reproducirPendientes()

        assertEquals(listOf("open", "pay-out", "pay-in", "pay-out", "close"), recibio())
        assertEquals(
            listOf("ev-retiro", "ev-entrada", "ev-retiro-2"),
            llamadas.filter { "/pay-" in it.path }.map { it.body.substringAfter("\"localId\":\"").substringBefore('"') },
        )
        assertEquals("la apertura se manda una sola vez", 1, cuerpos("open").size)
    }

    @Test fun `P1 si el retiro no llega el cierre espera y sale detras de el`() = runBlocking {
        enElAparato(abrirA, retiro(), cerrarB)
        rutas = rutas + ("/cash-drawer/pay-out" to (500 to "{}"))

        repo.reproducirPendientes()
        assertEquals("el cierre no pasa a un retiro sin confirmar", listOf("open", "pay-out"), recibio())

        llamadas.clear()
        rutas = rutas + retiroBien
        repo.reproducirPendientes()
        assertEquals(listOf("pay-out", "close"), recibio())
    }

    /** «Ya lo vi» sólo cierra el aviso: el corte sale igual antes o después, así que nadie tiene que tocarlo para que suba. */
    @Test fun `P1 si el servidor rechaza el retiro el cierre sale solo y el aviso se queda`() = runBlocking {
        enElAparato(abrirA, retiro(), cerrarB)
        rutas = rutas + sinPermiso

        repo.reproducirPendientes()

        assertEquals(listOf("open", "pay-out", "close"), recibio())
        assertEquals("ev-retiro", repo.operacionesRechazadas().single().localKey.substringAfterLast('|'))
        assertEquals("su renglón ya no cuenta", CashDrawerEventType.PAY_OUT_NO_REGISTRADO.name, dao.getEvent("ev-retiro")?.type)

        // El toque llega cuando sea: quita el aviso y no manda nada otra vez.
        llamadas.clear()
        repo.descartarRechazada(repo.operacionesRechazadas().single().localKey)
        repo.reproducirPendientes()
        assertEquals(emptyList<String>(), recibio())
        assertTrue(repo.operacionesRechazadas().isEmpty())
    }

    /** El disco no guardó la marca del rechazo: nadie vería el aviso. El cierre espera a que quede y sale solo en la siguiente pasada. */
    @Test fun `P1 si el rechazo no se guarda en el disco el cierre espera`() = runBlocking {
        enElAparato(abrirA, retiro(), cerrarB)
        rutas = rutas + sinPermiso
        var falla = true
        discoQueNoGuarda { cola -> falla && cola.any { it.rechazadaEn != null } }

        repo.reproducirPendientes()
        assertEquals("saldría un faltante que nadie sabe explicar", listOf("open", "pay-out"), recibio())

        falla = false
        llamadas.clear()
        repo.reproducirPendientes()
        assertEquals(listOf("pay-out", "close"), recibio())
        assertEquals(1, repo.operacionesRechazadas().size)
    }

    /** A propósito (hallazgo de 5-sep): lo que se hizo antes de que existiera la caja de la otra no es de ella. Se avisa y no la frena. */
    @Test fun `el retiro anterior a la caja de la otra no viaja a ella ni frena su cierre`() = runBlocking {
        enElAparato(abrirA, retiro(at = haceMinutos(18)), cerrarB)

        repo.reproducirPendientes()

        assertEquals(listOf("open", "close"), recibio())
        assertEquals("ev-retiro", repo.operacionesRechazadas().single().localKey.substringAfterLast('|'))
    }

    /** C1: la caja que se abrió después espera su turno detrás del cierre, también cuando la cola se vuelve a leer. */
    @Test fun `P1 la apertura siguiente no se adelanta al cierre`() = runBlocking {
        enElAparato(abrirA, retiro(), cerrarB, abrirC)
        rutas = rutas + ("/cash-drawer/pay-out" to (500 to "{}"))

        repo.reproducirPendientes()

        assertEquals("con el retiro sin confirmar no sale nada posterior", listOf("open", "pay-out"), recibio())
        assertTrue(cuerpos("open").single().contains("\"ev-open\""))
        assertTrue("la siguiente sigue por subir", almacen.laCola().any { it.localId == "ev-open-c" && it.rechazadaEn == null })

        llamadas.clear()
        rutas = rutas + retiroBien
        repo.reproducirPendientes()
        assertEquals(listOf("pay-out", "close", "open"), recibio())
    }

    /** Con el cierre detenido, el turno siguiente se ligaba a la caja que seguía abierta y su dinero entraba al corte ya contado. */
    @Test fun `P1 con el retiro rechazado el turno siguiente sube a su propia caja sin esperar a nadie`() = runBlocking {
        enElAparato(abrirA, retiro(), cerrarB, abrirC, entradaDeC)
        rutas = rutas + sinPermiso

        repo.reproducirPendientes()

        assertEquals(listOf("open", "pay-out", "close", "open", "pay-in"), recibio())
        assertTrue("la entrada es de su caja: ${cuerpos("pay-in")}", cuerpos("pay-in").single().contains(cEnElServidor))
        assertEquals("el aviso sigue a la vista", 1, repo.operacionesRechazadas().size)
    }

    /** Lo mismo con una sola tableta y su propia caja (ya pasaba antes de D2). */
    @Test fun `P1 con una sola tableta el turno siguiente tampoco se mezcla`() = runBlocking {
        enElAparato(retiro().copy(sessionId = b), cerrarB, abrirC, entradaDeC)
        rutas = rutas + sinPermiso

        repo.reproducirPendientes()

        assertEquals(listOf("pay-out", "close", "open", "pay-in"), recibio())
        assertTrue("la entrada es de su caja: ${cuerpos("pay-in")}", cuerpos("pay-in").single().contains(cEnElServidor))
    }

    /**
     * Codex r6 #1 y r7: alguien en medio contesta a todo por un rato. No es un «no» ni un «sí» del SERVIDOR. Si se tomara por rechazo (403), el cierre no
     * volvería a salir y el turno siguiente se ligaría a la caja que sigue abierta; si se tomara por hecho (200), el corte firmaría sin el retiro.
     */
    @Test fun `P1 lo que contesta alguien en medio no decide nada y al volver los turnos salen separados`() = runBlocking {
        enElAparato(retiro().copy(sessionId = b), cerrarB, abrirC, entradaDeC)
        for (ajena in ajenas) {
            enMedio = ajena
            conRed.reproducirPendientes()
            assertEquals("$ajena: lo de atrás espera", listOf("pay-out"), recibio())
            assertEquals("$ajena: nada se marca ni se quita", listOf(null, null, null, null), almacen.laCola().map { it.rechazadaEn })
            llamadas.clear()
        }

        enMedio = null
        conRed.reproducirPendientes()

        assertEquals(listOf("pay-out", "close", "open", "pay-in"), recibio())
        assertTrue("la entrada es de su caja: ${cuerpos("pay-in")}", cuerpos("pay-in").single().contains(cEnElServidor))
        assertTrue("no queda nada por subir: ${almacen.laCola()}", almacen.laCola().isEmpty())
    }

    /** Lo mismo si lo primero de la cola es el cierre: ni se rechaza ni se da por hecho. */
    @Test fun `P1 el cierre no toma por respuesta la de alguien en medio`() = runBlocking {
        enElAparato(cerrarB)
        for (ajena in ajenas) {
            enMedio = ajena
            conRed.reproducirPendientes()
            assertEquals("$ajena", listOf<Pair<String, Long?>>("CLOSE" to null), almacen.laCola().map { it.kind to it.rechazadaEn })
        }
        enMedio = null
        conRed.reproducirPendientes()
        assertEquals("salió cada vez, hasta que contestó Avoqado", List(ajenas.size + 1) { "close" }, recibio())
        assertTrue(almacen.laCola().isEmpty())
    }

    /** Y la apertura, que además se quedaba bloqueada pidiendo «Reintentar». */
    @Test fun `P1 la apertura no toma por respuesta la de alguien en medio`() = runBlocking {
        bCerrada = true
        enElAparato(abrirC, entradaDeC)
        for (ajena in ajenas) {
            enMedio = ajena
            llamadas.clear()
            conRed.reproducirPendientes()
            assertEquals("$ajena: sí salió", listOf("open"), recibio())
            assertEquals("$ajena", listOf<Pair<String, Long?>>("OPEN" to null, "PAY_IN" to null), almacen.laCola().map { it.kind to it.rechazadaEn })
            // Entre un intento y otro la apertura espera de 30 s a 2 min: aquí ya pasaron.
            almacen.cola = Json.encodeToString(ListSerializer(PendingDrawerOp.serializer()), almacen.laCola().map { it.copy(ultimoReintentoEn = null) })
        }
        enMedio = null
        llamadas.clear()
        conRed.reproducirPendientes()
        assertEquals(listOf("open", "pay-in"), recibio())
        assertTrue(almacen.laCola().isEmpty())
    }

    /** Codex r7 #3: preguntar «¿sigue abierta?» y que conteste alguien en medio no la cierra en el aparato. */
    @Test fun `P1 la respuesta de alguien en medio no cierra la caja en el aparato`() = runBlocking {
        enElAparato()
        enMedio = 200 to """{"message":"Service unavailable"}"""
        conRed.syncFromApi()
        assertTrue("sí preguntó: $llamadas", llamadas.any { it.path.endsWith("/current") })
        assertEquals("OPEN", dao.getSession(b)?.status)
    }

    private val ajenas = listOf(
        403 to """{"message":"Blocked by corporate proxy"}""", 403 to "<html>Access denied</html>",
        404 to """{"error":"not_found","status":404}""", 409 to """{"message":"Conflict"}""",
        200 to "<html>Inicia sesión en el WiFi</html>", 502 to "<html>Bad gateway</html>",
    )

    private fun leer(cola: String?) = cola?.let { Json.decodeFromString(ListSerializer(PendingDrawerOp.serializer()), it) }.orEmpty()

    /** El disco no guarda la cola que cumpla [falla]; las demás sí. */
    private fun discoQueNoGuarda(falla: (List<PendingDrawerOp>) -> Boolean) =
        every { almacen.st.setPendingDrawerOpsJson(any(), any()) } answers {
            val nueva = secondArg<String?>()
            if (falla(leer(nueva))) throw IllegalStateException("disco lleno")
            almacen.cola = nueva
        }

    /** El disco no deja sacar la apertura de la cola: la corrida se detiene. Ni da vueltas ni manda el cierre sin el retiro. */
    @Test fun `P1 si la apertura no sale de la cola la corrida se detiene`() = runBlocking {
        enElAparato(abrirA, retiro(), cerrarB)
        discoQueNoGuarda { cola -> cola.none { it.kind == "OPEN" } }

        repo.reproducirPendientes()

        assertEquals(listOf("open"), recibio())
        assertEquals("el retiro ya quedó con la caja de la otra", b, almacen.laCola().single { it.kind == "PAY_OUT" }.sessionId)
    }

    /** Codex r1 #2: el disco no guardó que el retiro ya es de B. La apertura no sale de la cola: si saliera, el retiro daría 404 para siempre. */
    @Test fun `P1 si el disco no guarda el cambio de caja del retiro no se pierde su destino`() = runBlocking {
        enElAparato(abrirA, retiro(), cerrarB)
        var falla = true
        discoQueNoGuarda { cola -> falla && cola.any { it.kind == "PAY_OUT" && it.sessionId == b } }

        repo.reproducirPendientes()
        assertEquals(listOf("open"), recibio())
        assertTrue("la apertura sigue por subir: ${almacen.laCola()}", almacen.laCola().any { it.kind == "OPEN" && it.rechazadaEn == null })

        // El disco vuelve y la app se abre otra vez.
        falla = false
        llamadas.clear()
        elRepo().reproducirPendientes()
        assertEquals(listOf("open", "pay-out", "close"), recibio())
        assertTrue("el retiro va a la caja que se cierra", cuerpos("pay-out").single().contains("\"$b\""))
    }

    /** Codex r2 #1 y #2: una falla que dura una sola escritura se recupera en la misma corrida, sin volver a preguntar por la caja. */
    @Test fun `P1 una falla pasajera del disco no detiene nada`() = runBlocking {
        enElAparato(abrirA, retiro(), cerrarB)
        var fallas = 0
        discoQueNoGuarda { cola -> cola.any { it.kind == "PAY_OUT" && it.sessionId == b } && fallas++ == 0 }

        repo.reproducirPendientes()

        assertEquals(listOf("open", "pay-out", "close"), recibio())
    }

    /** Codex r1 #4: con un cierre anterior en la misma cola, su «espera a que suba 1 venta» se quita aunque la corrida vuelva a empezar. */
    @Test fun `P1 la banda deja de esperar la venta del cierre anterior`() = runBlocking {
        val x = "cmsrvcajaanterior00000001"
        enElAparato(PendingDrawerOp("CLOSE", x, 10_000, null, "ev-close-x", haceMinutos(30)), abrirA, retiro(), cerrarB)
        ventasPorSubir = listOf(x)
        repo.reproducirPendientes()
        assertEquals(1, repo.cierreEsperaVentas.value)

        ventasPorSubir = emptyList()
        rutas = rutas + ("/cash-drawer/pay-out" to (500 to "{}"))
        repo.reproducirPendientes()

        assertEquals(listOf("close", "open", "pay-out"), recibio())
        assertEquals("esa venta ya subió: lo que falta es el retiro", 0, repo.cierreEsperaVentas.value)
    }
}
