package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.CierreDeLaCaja
import com.avoqado.pos.cashdrawer.data.PuertaDelCobro
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.SesionCambiada
import com.avoqado.pos.core.data.network.sello
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch

/**
 * hz:ae1ef5f1:D3: con WiFi pero con el SERVIDOR mudo, la CAJERA veía «Guardando el cierre…» ~30 s (y los del retiro pendiente, si había).
 * El cierre ya está en el aparato antes de tocar la red: la hoja espera [CashDrawerRepository.topeDelCierreMs] como mucho, contando el
 * turno de la cola, y sale el corte «Diferencia por confirmar» de siempre. La corrida NO se corta: sigue sola y su respuesta se ve después.
 *
 * En cada prueba [colgado] es el SERVIDOR que no contesta hasta [soltar]; esperar la cola otra vez (`reproducirPendientes`) espera
 * también a la corrida que se quedó sola, porque van por el mismo candado.
 */
class CierreDeCajaSinEsperaTest {

    private val caja = "cmsrvcajabarra000000000001"
    private val contado = 480_000
    private val dao = daoConLaCaja(FakeCashDrawerDao())
    private val almacen = AlmacenDelCierre()
    private val enElCable: MutableList<Request> = Collections.synchronizedList(mutableListOf())
    private val colgado = CountDownLatch(1)

    @After fun soltar() = colgado.countDown()

    // MARK: - Andamio

    private fun daoConLaCaja(dao: FakeCashDrawerDao) = dao.apply { runBlocking { insertSession(sesionLocal(caja, openedAt = haceMinutos(120))) } }

    /** `null` = sin red. Lo que sale queda en [enElCable] antes de contestar. */
    private fun servidor(responder: (Request) -> Pair<Int, String>?): OkHttpClient = mockk {
        every { newCall(any()) } answers {
            val request = firstArg<Request>()
            enElCable += request
            llamadaFalsa().also { call ->
                every { call.execute() } answers {
                    val (code, body) = responder(request) ?: throw IOException("sin red: ${request.url.encodedPath}")
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("x")
                        .body(body.toResponseBody("application/json".toMediaType())).build()
                }
            }
        }
    }

    private fun repo(client: OkHttpClient, dao: FakeCashDrawerDao = this.dao, tope: Long = 300) =
        cashDrawerRepo(dao = dao, client = client, secureStorage = almacen.st).apply { topeDelCierreMs = tope }

    private fun va(r: Request, ruta: String) = r.url.encodedPath.endsWith("/cash-drawer/$ruta")
    private fun salieron(vararg rutas: String) = synchronized(enElCable) { enElCable.map { it.url.pathSegments.last() }.filter { it in rutas } }
    private fun llavesDelCierre() = synchronized(enElCable) { enElCable.filter { va(it, "close") } }
        .map { Regex("\"localId\":\"([^\"]+)\"").find(okio.Buffer().also { b -> it.body!!.writeTo(b) }.readUtf8())!!.groupValues[1] }

    /** El corte OFICIAL: la caja con nuestro conteo y la diferencia que firmó el SERVIDOR (−$150, no los −$200 de la copia local). */
    private fun cajaOficial() = """
        {"id":"$caja","venueId":"$VENUE_ID","deviceName":"Barra","status":"CLOSED",
         "openedByStaffId":"staff-1","openedByName":"Ana Ruiz","openedAt":"${isoDe(haceMinutos(120))}","startingAmount":5000.00,
         "closedByStaffId":"staff-1","closedByName":"Ana Ruiz","closedAt":"${isoDe(haceMinutos(0))}",
         "actualAmount":4800.00,"overShort":-150.00,"closingNote":null,"events":[]}
    """.trimIndent()

    private fun aceptado() = 200 to """{"success":true,"data":${cajaOficial()}}"""
    private fun historial() = 200 to """{"success":true,"sessions":[${cajaOficial()}]}"""
    private fun reintentoCorto() =
        200 to """{"success":true,"data":{"sessionId":"$caja","status":"CLOSED","closedAt":"${isoDe(haceMinutos(1))}","reintento":true}}"""
    private fun yaCerrada() = 409 to """
        {"success":false,"code":"CAJA_YA_CERRADA","message":"Esta caja ya se cerró en otro aparato o desde el panel",
         "corte":{"sessionId":"$caja","closedAt":"${isoDe(haceMinutos(3))}","cierreAutomatico":false}}
    """.trimIndent()

    /** Corre [accion] y exige que termine sola, con el SERVIDOR todavía mudo. */
    private suspend fun <T> sinEsperarAlServidor(accion: suspend () -> T): T {
        val corriendo = CoroutineScope(Dispatchers.IO).async { runCatching { accion() } }
        val fin = withTimeoutOrNull(5_000) { corriendo.await() }
        if (fin == null) { soltar(); corriendo.await() }
        assertNotNull("se quedó esperando al SERVIDOR", fin)
        return fin!!.getOrThrow()
    }

    /** Lo que ve la CAJERA al irse la hoja: su caja cerrada con su conteo, «por confirmar», y el cierre en la cola. */
    private suspend fun quedoPorConfirmar(r: CashDrawerRepository, cierre: CierreDeLaCaja?) {
        assertEquals("CLOSED" to contado, cierre!!.caja.status to cierre.caja.actualAmountCents)
        assertFalse(cierre.laCerroOtroAparato)
        assertTrue("el corte no dice «por confirmar»", r.corteDe(caja)!!.estado.porConfirmar)
        assertEquals("el cierre no quedó en la cola", listOf(caja), almacen.laCola().filter { it.kind == "CLOSE" }.map { it.sessionId })
    }

    // MARK: - El tope

    @Test fun `con el SERVIDOR colgado el cierre contesta en el tope y al contestar tarde se confirma con un solo envio`() = runBlocking {
        val r = repo(servidor { if (va(it, "close")) { colgado.await(); aceptado() } else null })

        val cierre = sinEsperarAlServidor { r.closeSession(caja, contado, null) }
        quedoPorConfirmar(r, cierre)
        assertEquals("«Cerrar sesión» y «Cambiar usuario» lo cuentan como pendiente", 1, r.movimientosSinSubir(VENUE_ID))

        soltar(); r.reproducirPendientes()

        assertFalse("la diferencia no se confirmó", r.corteDe(caja)!!.estado.porConfirmar)
        assertEquals("no es la diferencia del SERVIDOR", -15_000, dao.getSession(caja)!!.overShortCents)
        assertTrue(almacen.laCola().isEmpty())
        assertEquals("un solo cierre", 1, salieron("close").size)
    }

    @Test fun `con la cola colgada por otra corrida el cierre no espera su turno ni se adelanta`() = runBlocking {
        repo(servidor { null }).addPayIn(PAY_IN_CENTS, "Cambio")
        enElCable.clear()
        val laColaEspera = CountDownLatch(1)
        val r = repo(servidor {
            when {
                va(it, "pay-in") -> { laColaEspera.countDown(); colgado.await(); 201 to """{"success":true,"data":${eventoJson("srv-in", "PAY_IN", "100.00")}}""" }
                va(it, "close") -> aceptado()
                else -> null
            }
        })
        val laOtra = async(Dispatchers.IO) { r.reproducirPendientes() }
        laColaEspera.await()

        quedoPorConfirmar(r, sinEsperarAlServidor { r.closeSession(caja, contado, null) })
        assertTrue("el cierre se adelantó a la entrada", salieron("close").isEmpty())

        soltar(); laOtra.await(); r.reproducirPendientes()
        assertEquals(listOf("pay-in", "close"), salieron("pay-in", "close"))
        assertFalse(r.corteDe(caja)!!.estado.porConfirmar)
    }

    @Test fun `con un retiro pendiente delante que no contesta el cierre no suma su espera ni se adelanta`() = runBlocking {
        repo(servidor { null }).addPayOut(5_000, "Proveedor", localId = "loc-1")
        enElCable.clear()
        val r = repo(servidor {
            when {
                va(it, "pay-out") -> { colgado.await(); 201 to """{"success":true,"data":${eventoJson("srv-out", "PAY_OUT", "50.00", localId = "loc-1")}}""" }
                va(it, "close") -> aceptado()
                else -> null
            }
        })

        quedoPorConfirmar(r, sinEsperarAlServidor { r.closeSession(caja, contado, null) })
        assertEquals("el cierre se adelantó al retiro", listOf("pay-out"), salieron("pay-out", "close"))

        soltar(); r.reproducirPendientes()
        assertEquals(listOf("pay-out", "close"), salieron("pay-out", "close"))
        assertTrue(almacen.laCola().isEmpty())
    }

    @Test fun `con la red lenta dentro del tope la diferencia sale ya confirmada`() = runBlocking {
        val r = repo(servidor { if (va(it, "close")) { Thread.sleep(400); aceptado() } else null }, tope = 4_000)

        val cierre = r.closeSession(caja, contado, null)

        assertEquals(-15_000, cierre!!.caja.overShortCents)
        assertFalse(r.corteDe(caja)!!.estado.porConfirmar)
    }

    /** El 200 corto pide `/history` en la misma corrida: también es red y también cuenta en el tope. */
    @Test fun `con el historial colgado despues del 200 el cierre contesta en el tope y luego se confirma`() = runBlocking {
        val r = repo(servidor {
            when {
                va(it, "close") -> reintentoCorto()
                va(it, "history") -> { colgado.await(); historial() }
                else -> null
            }
        })

        val cierre = sinEsperarAlServidor { r.closeSession(caja, contado, null) }

        assertEquals(contado, cierre!!.caja.actualAmountCents)
        assertTrue(r.corteDe(caja)!!.estado.porConfirmar)
        assertFalse("el SERVIDOR ya lo aceptó", r.tieneCierrePendiente(caja))

        soltar(); r.reproducirPendientes()
        assertFalse(r.corteDe(caja)!!.estado.porConfirmar)
        assertEquals(-15_000, dao.getSession(caja)!!.overShortCents)
    }

    @Test fun `la caja que aqui ya se ve cerrada tampoco espera de mas`() = runBlocking {
        dao.marcarCerradaEnOtroAparato(caja, haceMinutos(1), "Cerrada en otro aparato")
        val r = repo(servidor { if (va(it, "close")) { colgado.await(); yaCerrada() } else null })

        val cierre = sinEsperarAlServidor { r.closeSession(caja, contado, null) }

        assertFalse("todavía no se sabe quién la cerró", cierre!!.laCerroOtroAparato)
        assertTrue(r.tieneCierrePendiente(caja))
        soltar(); r.reproducirPendientes()
        assertTrue(r.laCerroOtroAparato(caja))
    }

    // MARK: - Vencer el tope no corta nada a la mitad

    /** El 200 llegó y se está escribiendo en Room cuando se acaba el tiempo: la escritura termina y no se vuelve a mandar. */
    @Test fun `el 200 que se esta escribiendo al vencer el tope queda completo`() = runBlocking {
        val lenta = daoConLaCaja(object : FakeCashDrawerDao() {
            override suspend fun insertSession(session: CashDrawerSessionEntity) {
                if (session.overShortCents == -15_000) colgado.await()
                super.insertSession(session)
            }
        })
        val r = repo(servidor { if (va(it, "close")) aceptado() else null }, dao = lenta)

        quedoPorConfirmar(r, sinEsperarAlServidor { r.closeSession(caja, contado, null) })

        soltar(); r.reproducirPendientes()
        assertEquals(-15_000, lenta.getSession(caja)!!.overShortCents)
        assertFalse(r.corteDe(caja)!!.estado.porConfirmar)
        assertTrue(almacen.laCola().isEmpty())
        assertEquals("se mandó otra vez", 1, salieron("close").size)
    }

    @Test fun `si se pierde la respuesta tarde el reenvio lleva la misma llave y queda un cierre`() = runBlocking {
        var envios = 0
        val r = repo(servidor {
            when {
                va(it, "close") -> if (++envios == 1) { colgado.await(); null } else reintentoCorto()
                va(it, "history") -> historial()
                else -> null
            }
        })
        quedoPorConfirmar(r, sinEsperarAlServidor { r.closeSession(caja, contado, null) })

        soltar(); r.reproducirPendientes()

        assertEquals("dos envíos con una sola llave", 2 to 1, llavesDelCierre().let { it.size to it.toSet().size })
        assertFalse(r.corteDe(caja)!!.estado.porConfirmar)
        assertEquals("un solo renglón de cierre", 1, dao.events.values.count { it.type == "CLOSE" })
    }

    @Test fun `si la app muere con la corrida viva la siguiente lo sube con la misma llave`() = runBlocking {
        val laQueMuere = repo(servidor { if (va(it, "close")) colgado.await(); null })
        quedoPorConfirmar(laQueMuere, sinEsperarAlServidor { laQueMuere.closeSession(caja, contado, null) })

        val otra = repo(servidor { if (va(it, "close")) aceptado() else null })
        otra.reproducirPendientes()

        assertEquals(2 to 1, llavesDelCierre().let { it.size to it.toSet().size })
        assertTrue(almacen.laCola().isEmpty())
        assertFalse(otra.corteDe(caja)!!.estado.porConfirmar)
    }

    @Test fun `un segundo cierre con la corrida viva no encola ni manda otro`() = runBlocking {
        val r = repo(servidor { if (va(it, "close")) { colgado.await(); aceptado() } else null })
        sinEsperarAlServidor { r.closeSession(caja, contado, null) }

        val otraVez = sinEsperarAlServidor { r.closeSession(caja, 111_111, null) }

        assertEquals("vale el primer conteo", contado, otraVez!!.caja.actualAmountCents)
        assertEquals(1, almacen.laCola().count { it.kind == "CLOSE" })
        soltar(); r.reproducirPendientes()
        assertEquals(1, salieron("close").size)
    }

    // MARK: - Lo que llega después del tope se ve

    @Test fun `el 409 tardio marca que la cerro otro aparato y deja su aviso`() = runBlocking {
        val r = repo(servidor { if (va(it, "close")) { colgado.await(); yaCerrada() } else null })
        quedoPorConfirmar(r, sinEsperarAlServidor { r.closeSession(caja, contado, null) })

        soltar(); r.reproducirPendientes()

        assertTrue(r.laCerroOtroAparato(caja))
        assertEquals("«Tu conteo no se guardó» por ver", listOf(caja), r.avisosDeCajaYaCerradaSinVer())
        assertNotNull(r.corteDe(caja)!!.estado.conteoNoGuardado)
        assertNull("el corte sigue con un conteo que no quedó", dao.getSession(caja)!!.actualAmountCents)
        assertTrue(almacen.laCola().isEmpty())
    }

    @Test fun `el rechazo tardio queda marcado y a la vista`() = runBlocking {
        val r = repo(servidor { if (va(it, "close")) { colgado.await(); 403 to """{"message":"no"}""" } else null })
        quedoPorConfirmar(r, sinEsperarAlServidor { r.closeSession(caja, contado, null) })
        assertFalse(r.cierreRechazado(caja))

        soltar(); r.reproducirPendientes()

        assertTrue(r.cierreRechazado(caja))
        assertEquals(listOf("CLOSE"), r.operacionesRechazadas().map { it.kind })
    }

    /** Lo mismo que cuando el cierre se hizo sin WiFi y la marca falla en la sincronización: sigue en la cola y se reintenta solo. */
    @Test fun `la marca que no se guardo en una respuesta tardia deja el cierre en la cola`() = runBlocking {
        var discoMalo = true
        every { almacen.st.setDrawerClosedElsewhereJson(any(), any()) } answers {
            if (discoMalo) throw SecureStorage.NoSeGuardoEnDisco("drawerClosedElsewhere.$VENUE_ID")
            almacen.yaCerradas = secondArg()
        }
        val r = repo(servidor { if (va(it, "close")) { colgado.await(); yaCerrada() } else null })
        quedoPorConfirmar(r, sinEsperarAlServidor { r.closeSession(caja, contado, null) })

        soltar(); r.reproducirPendientes()
        assertTrue("salió de la cola sin su marca", r.tieneCierrePendiente(caja))
        assertTrue(r.corteDe(caja)!!.estado.porConfirmar)

        discoMalo = false
        r.reproducirPendientes()
        assertTrue(r.laCerroOtroAparato(caja))
        assertEquals(listOf(caja), r.avisosDeCajaYaCerradaSinVer())
        assertEquals("una sola llave", 1, llavesDelCierre().toSet().size)
    }

    /** La marca falló a tiempo («No se pudo guardar el cierre…», la hoja sigue) y al intentar de nuevo el SERVIDOR ya no contesta. */
    @Test fun `intentar de nuevo con el SERVIDOR colgado contesta en el tope sin mandar otro cierre`() = runBlocking {
        var discoMalo = true
        every { almacen.st.setDrawerClosedElsewhereJson(any(), any()) } answers {
            if (discoMalo) throw SecureStorage.NoSeGuardoEnDisco("drawerClosedElsewhere.$VENUE_ID")
            almacen.yaCerradas = secondArg()
        }
        var mudo = false
        val r = repo(servidor { if (va(it, "close")) { if (mudo) colgado.await(); yaCerrada() } else null })
        suspend fun cerrar() = runCatching { r.closeSession(caja, contado, null) }
        assertTrue(cerrar().exceptionOrNull() is CashDrawerRepository.CierreNoGuardado)

        mudo = true
        discoMalo = false
        assertTrue("sigue sin saberse: la hoja no se va", sinEsperarAlServidor { cerrar() }.exceptionOrNull() is CashDrawerRepository.CierreNoGuardado)

        soltar(); r.reproducirPendientes()
        assertTrue("el siguiente toque da el desenlace", cerrar().getOrThrow()!!.laCerroOtroAparato)
        assertEquals("una sola llave en todos los envíos", 1, llavesDelCierre().toSet().size)
    }

    // MARK: - Cambia la persona o la sucursal con la corrida viva

    /** D80: la corrida que sigue sola conserva su sello; lo que falta por mandar no sale con la sesión de quien entró. */
    @Test fun `si entra otra persona con la corrida viva el cierre no sale con su sesion y se queda en la cola`() = runBlocking {
        repo(servidor { null }).addPayIn(PAY_IN_CENTS, "Cambio")
        enElCable.clear()
        var generacion = 7L
        every { almacen.st.generacion } answers { generacion }
        val r = repo(servidor {
            // Lo que hace `AuthInterceptor` con una petición sellada por otra sesión.
            if (it.sello != null && it.sello != generacion) throw SesionCambiada()
            when {
                va(it, "pay-in") -> { colgado.await(); 201 to """{"success":true,"data":${eventoJson("srv-in", "PAY_IN", "100.00")}}""" }
                va(it, "close") -> aceptado()
                else -> null
            }
        })
        sinEsperarAlServidor { r.closeSession(caja, contado, null) }

        generacion = 8L // el cierre automático sacó a A y entró B
        soltar(); r.reproducirPendientes() // espera a la corrida de A y corre la de B

        val cierres = synchronized(enElCable) { enElCable.filter { va(it, "close") } }
        assertEquals("la de A se frenó y la de B lo subió", listOf(7L, 8L), cierres.map { it.sello })
        assertEquals("con la misma llave", 1, llavesDelCierre().toSet().size)
        assertTrue("nada quedó como rechazado", r.operacionesRechazadas().isEmpty())
        assertTrue(almacen.laCola().isEmpty())
    }

    @Test fun `si cambia la sucursal con la corrida viva el cierre se queda en la cola de la suya`() = runBlocking {
        var sucursal = VENUE_ID
        val colas = mutableMapOf<String, String?>()
        every { almacen.st.venueId } answers { sucursal }
        every { almacen.st.pendingDrawerOpsJson(any()) } answers { colas[firstArg()] }
        every { almacen.st.setPendingDrawerOpsJson(any(), any()) } answers { colas[firstArg()] = secondArg() }
        var envios = 0
        val r = repo(servidor { if (va(it, "close")) { if (++envios == 1) colgado.await(); aceptado() } else null })
        sinEsperarAlServidor { r.closeSession(caja, contado, null) }

        sucursal = "venue-2"
        soltar(); r.reproducirPendientes()
        assertTrue("la cola de la otra sucursal: ${colas["venue-2"]}", colas["venue-2"].isNullOrBlank() || colas["venue-2"] == "[]")

        sucursal = VENUE_ID
        r.reproducirPendientes()
        assertEquals("una sola llave", 1, llavesDelCierre().toSet().size)
        assertFalse(r.tieneCierrePendiente(caja))
        assertEquals(contado, dao.getSession(caja)!!.actualAmountCents)
    }

    // MARK: - Abrir la caja siguiente con la corrida viva

    @Test fun `abrir la caja siguiente con la corrida viva no espera al SERVIDOR y sube despues del cierre`() = runBlocking {
        val r = repo(servidor {
            when {
                va(it, "close") -> { colgado.await(); aceptado() }
                va(it, "open") -> 201 to sesionJson("srv-B", cajaCreada = true, startingAmount = 500.00, openedAt = haceMinutos(0))
                else -> null
            }
        })
        sinEsperarAlServidor { r.closeSession(caja, contado, null) }

        val pintada = CompletableDeferred<CashDrawerSessionEntity>()
        val abrir = async(Dispatchers.IO) { r.openSession(50_000) { pintada.complete(it) } }
        val nueva = sinEsperarAlServidor { pintada.await() }

        assertEquals("OPEN" to 50_000, dao.getSession(nueva.id)!!.let { it.status to it.startingAmountCents })
        assertEquals(listOf("CLOSE", "OPEN"), almacen.laCola().map { it.kind })
        assertTrue("la apertura se adelantó al cierre", salieron("open").isEmpty())

        soltar()
        assertEquals("srv-B", abrir.await().id)
        assertEquals(listOf("close", "open"), salieron("close", "open"))
        assertEquals("la anterior quedó con su corte oficial", "CLOSED" to -15_000, dao.getSession(caja)!!.let { it.status to it.overShortCents })
        assertEquals("una sola caja abierta", listOf("srv-B"), dao.sessions.values.filter { it.status == "OPEN" }.map { it.id })
        assertTrue(almacen.laCola().isEmpty())
    }

    @Test fun `el 409 tardio de la anterior no toca la caja que ya se abrio`() = runBlocking {
        val r = repo(servidor {
            when {
                va(it, "close") -> { colgado.await(); yaCerrada() }
                va(it, "open") -> 201 to sesionJson("srv-B", cajaCreada = true, startingAmount = 500.00, openedAt = haceMinutos(0))
                else -> null
            }
        })
        sinEsperarAlServidor { r.closeSession(caja, contado, null) }
        sinEsperarAlServidor { r.abrirSinEsperarAlServidor(50_000) }

        soltar(); r.reproducirPendientes(); r.reproducirPendientes()

        assertEquals("el aviso es de la anterior", listOf(caja), r.avisosDeCajaYaCerradaSinVer())
        assertEquals("OPEN" to 50_000, dao.getSession("srv-B")!!.let { it.status to it.startingAmountCents })
        assertEquals("CLOSED", dao.getSession(caja)!!.status)
        assertTrue(almacen.laCola().isEmpty())
    }

    @Test fun `abrir desde un cobro con la corrida viva no espera su candado`() = runBlocking {
        val r = repo(servidor { if (va(it, "close")) { colgado.await(); aceptado() } else null })
        sinEsperarAlServidor { r.closeSession(caja, contado, null) }

        sinEsperarAlServidor { PuertaDelCobro(r, mockk(relaxed = true)).abrir(50_000, SIN_PAPEL) }

        assertEquals(listOf("CLOSE", "OPEN"), almacen.laCola().map { it.kind })
        assertEquals(1, dao.sessions.values.count { it.status == "OPEN" })
    }
}
