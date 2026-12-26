package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.CODIGO_CAJA_YA_ABIERTA
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository.EstadoDelCorte
import com.avoqado.pos.cashdrawer.data.CierreConFondo
import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
import com.avoqado.pos.cashdrawer.data.CuentaDelCierre
import com.avoqado.pos.cashdrawer.data.PendingDrawerOp
import com.avoqado.pos.cashdrawer.data.VentasPorCategoria
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.printing.data.model.PaperWidth
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:ae1ef5f1:D7: CAJERA abrió y cerró sin internet y el negocio ya tenía otra caja abierta. Su corte decía «Sin conexión… se calcula
 * sola» ya con internet y, tras «Ya lo vi», «Faltante» en rojo como un corte firmado. El SERVIDOR no conoce esa caja ni la va a conocer.
 */
class CorteDeCajaNoRegistradaTest {

    private val local = "1b4e28ba-2fa1-11d2-883f-0016d3cca427"
    private val laDelOtro = "cmsrvcajabarra000000000001"
    private val contado = 480_000
    private val llave = "ev-open"
    private val dao = FakeCashDrawerDao().apply { runBlocking { insertSession(sesionLocal(local, openedAt = haceMinutos(120))) } }
    private val almacen = AlmacenDelCierre()
    private val llamadas = mutableListOf<LlamadaCapturada>()
    private var rutas = mapOf<String, Pair<Int, String>>()
    private val repo = cashDrawerRepo(dao = dao, client = clienteDelCierre(llamadas) { rutas }, secureStorage = almacen.st)

    private val apertura = PendingDrawerOp("OPEN", local, 500_000, null, llave, haceMinutos(120))
    private fun enLaCola(vararg ops: PendingDrawerOp) {
        almacen.cola = Json.encodeToString(ListSerializer(PendingDrawerOp.serializer()), ops.toList())
    }

    /** El SERVIDOR ya tenía abierta la de otro aparato, desde hace una hora. */
    private val yaHabiaOtra = mapOf(
        "/cash-drawer/open" to (409 to """{"success":false,"code":"$CODIGO_CAJA_YA_ABIERTA","message":"x"}"""),
        "/cash-drawer/current" to (200 to sesionJson(laDelOtro, openedAt = haceMinutos(60))),
    )

    private suspend fun abrirYCerrarSinRed() {
        enLaCola(apertura)
        repo.closeSession(local, contado, null)
    }

    private suspend fun estado(id: String = local) = repo.corteDe(id)!!.estado
    private fun EstadoDelCorte.dice() = Triple(porConfirmar, rechazado, noRegistrada)

    private val nuncaRegistrada = Triple(true, false, true)
    private val sinConexion = Triple(true, false, false)

    @Test fun `antes y despues de Ya lo vi dice que nunca quedo registrada, tambien en el Historial`() = runBlocking {
        abrirYCerrarSinRed()
        assertEquals("sin internet: su apertura todavía va a subir", sinConexion, estado().dice())

        rutas = yaHabiaOtra
        repo.reproducirPendientes()
        assertEquals(nuncaRegistrada, estado().dice())

        repo.descartarRechazada(repo.operacionesRechazadas().single().localKey)
        assertTrue("«Ya lo vi» vació la cola", almacen.laCola().isEmpty())
        assertEquals(nuncaRegistrada, estado().dice())
        assertEquals("el conteo de la cajera sigue ahí", contado, repo.corteDe(local)!!.caja.actualAmountCents)
        assertEquals("la tarjeta del Historial", nuncaRegistrada, repo.cajasCerradas().single { it.caja.id == local }.estado.dice())
        assertFalse("la del otro aparato no cambia", estado(laDelOtro).noRegistrada)
    }

    @Test fun `tambien cuando el servidor contesta 201 con la caja del otro`() = runBlocking {
        abrirYCerrarSinRed()
        rutas = mapOf("/cash-drawer/open" to (201 to sesionJson(laDelOtro, cajaCreada = false, localId = "llave-de-otro", openedAt = haceMinutos(60))))

        repo.reproducirPendientes()

        assertEquals(nuncaRegistrada, estado().dice())
    }

    /** La app murió entre marcar el cierre y anotar a dónde se ligó la apertura: ésta sigue en la cola y la siguiente corrida lo termina. */
    @Test fun `si la app muere a la mitad sigue sin conexion y la siguiente corrida lo corrige`() = runBlocking {
        val cerradaEn = haceMinutos(1)
        dao.insertSession(sesionLocal(local, openedAt = haceMinutos(120), status = "CLOSED").copy(closedAt = cerradaEn, actualAmountCents = contado))
        enLaCola(apertura, PendingDrawerOp("CLOSE", local, contado, null, "ev-close", cerradaEn, rechazadaEn = haceMinutos(0)))
        assertEquals(sinConexion, estado().dice())

        rutas = yaHabiaOtra
        repo.reproducirPendientes()

        assertEquals(nuncaRegistrada, estado().dice())
    }

    /** El SERVIDOR sí creó MI caja y se perdió su respuesta: el reintento la reconoce por la llave y su cierre sube. */
    @Test fun `con la respuesta de mi apertura perdida mi corte es el de siempre`() = runBlocking {
        abrirYCerrarSinRed()
        rutas = mapOf(
            "/cash-drawer/open" to (201 to sesionJson("cmmicaja00000000000000001", cajaCreada = false, localId = llave, openedAt = haceMinutos(120))),
            "/cash-drawer/close" to (200 to """{"success":true}"""),
        )

        repo.reproducirPendientes()

        assertTrue("su cierre sí se mandó", llamadas.any { it.path.endsWith("/cash-drawer/close") })
        assertFalse(estado().noRegistrada)
    }

    /** Versiones anteriores dejaron cajas con id local que SÍ existen en el SERVIDOR: sin su respuesta no se afirma nada. */
    @Test fun `una caja vieja con id local no cambia, con alias o sin el`() = runBlocking {
        dao.insertSession(
            sesionLocal(local, openedAt = haceMinutos(120), status = "CLOSED").copy(closedAt = haceMinutos(1), actualAmountCents = contado, overShortCents = -20_000),
        )
        assertEquals(Triple(false, false, false), estado().dice())

        repo.guardarAliasDeCaja(local, null, apertura = llave)
        assertEquals(Triple(false, false, false), estado().dice())
    }

    /** No la contó: se quedó cerrada con el retiro que hizo antes de que el otro abriera ([adoptServerSession]). */
    @Test fun `la que se fundio sin contar tambien lo dice`() = runBlocking {
        dao.insertEvent(eventoLocal("ev-retiro", local, "PAY_OUT", 5_000, createdAt = haceMinutos(90)))
        enLaCola(apertura)
        rutas = yaHabiaOtra

        repo.reproducirPendientes()

        assertNull(repo.corteDe(local)!!.caja.actualAmountCents)
        assertEquals("CLOSED", repo.corteDe(local)!!.caja.status)
        assertEquals(nuncaRegistrada, estado().dice())
    }

    /** El SERVIDOR no la conoce: por hora contestaba con los cobros del otro aparato, y las categorías «aparecerán» nunca. */
    @Test fun `sus ventas no se le preguntan al servidor`() = runBlocking {
        abrirYCerrarSinRed()
        rutas = yaHabiaOtra + mapOf(
            "/tender-breakdown" to (200 to """{"success":true,"data":{"tenderBreakdown":[{"method":"CASH","total":4500,"tips":0}]}}"""),
        )
        repo.reproducirPendientes()
        llamadas.clear()

        assertEquals(emptyList<Any>(), repo.getTenderBreakdown(haceMinutos(120), haceMinutos(0), local))
        assertEquals("la sección no sale", VentasPorCategoria.SinSoporte, repo.getCategoriasDelCorte(local))
        assertTrue("$llamadas", llamadas.isEmpty())
        assertEquals("la del otro sí se pregunta", 450_000, repo.getTenderBreakdown(haceMinutos(60), haceMinutos(0), laDelOtro)!!.single().totalCents)
    }

    private fun papel(vararg ventas: CashDrawerEventEntity) = String(
        CorteTicketBuilder.build(
            session = sesionLocal(local, openedAt = haceMinutos(120), status = "CLOSED").copy(closedAt = haceMinutos(1), actualAmountCents = contado),
            events = ventas.toList(),
            tenders = emptyList(), // lo que contesta [CashDrawerRepository.getTenderBreakdown]
            venueName = "Negocio",
            paperWidth = PaperWidth.MM58,
            isPartial = false,
            sinConfirmar = true,
            noRegistrada = true,
        ),
        Charsets.ISO_8859_1,
    )

    /** Van a la otra caja: aquí decía «No se pudo consultar… aparecerán», luego «No hubo cobros», y del esperado salía la diferencia. */
    @Test fun `no habla de sus ventas, ni antes ni despues de que se vayan a la otra caja`() {
        val entrada = eventoLocal("ev-entrada", local, "PAY_IN", 2_000, createdAt = haceMinutos(70))
        listOf(papel(entrada, eventoLocal("ev-venta", local, "CASH_SALE", 5_000, createdAt = haceMinutos(60))), papel(entrada)).forEach { t ->
            listOf("RESUMEN DE VENTAS", "DESGLOSE", "consultar", "No hubo cobros", "Ventas en efectivo", "Efectivo esperado").forEach {
                assertFalse("sigue «$it»: $t", t.contains(it))
            }
            assertTrue("la entrada que se quedó aquí se ve", t.contains("Entradas de efectivo"))
            assertFalse("un $0 sería falso: $t", t.contains("Retiros de efectivo"))
        }
    }

    /** Medido en la PC: la entrada de $20 se fue a la otra caja y el corte decía «Entradas de efectivo +$0.00». */
    @Test fun `si sus entradas y retiros se fueron a la otra caja, no dice que hubo cero`() {
        val t = papel()
        assertFalse(t, t.contains("Entradas de efectivo") || t.contains("Retiros de efectivo"))
    }

    @Test fun `el papel lo dice en renglones de 32, sin hablar de la conexion ni acusar faltante`() {
        val t = papel()
        CorteTicketBuilder.TICKET_CAJA_NO_REGISTRADA.forEach {
            assertTrue("«$it» no cabe en 58 mm", it.length <= 32)
            assertTrue("falta «$it»", t.contains(it))
        }
        assertFalse(t.contains("SIN CONEXIÓN"))
        assertFalse(t.contains("Faltante"))
        // Sus ventas van a la otra caja: contra este conteo no hay diferencia que confirmar.
        assertFalse(t.contains(CorteTicketBuilder.ETIQUETA_POR_CONFIRMAR_TICKET) || t.contains("Diferencia"))
        assertTrue("el conteo sí", t.contains("Conteo real"))
    }

    /** Su cierre se marcó sin mandarse: el servidor no lo rechazó. Un conteo que no se guardó sigue mandando sobre los dos. */
    @Test fun `el recuadro de Dejar fondo no culpa al servidor`() {
        val cuenta = CuentaDelCierre(contadoCents = 12_300, fondoCents = 2_300)
        assertEquals(
            "No retires nada: esta caja nunca quedó registrada.",
            CierreConFondo.textoDelRecuadro(cuenta, puedeRetirar = true, conteoNoGuardado = null, cierreRechazado = true, noRegistrada = true),
        )
        assertEquals(
            CierreConFondo.NO_RETIRES_SE_CERRO_SOLA,
            CierreConFondo.textoDelRecuadro(cuenta, true, CorteTicketBuilder.conteoNoGuardado(seCerroSola = true), noRegistrada = true),
        )
    }
}
