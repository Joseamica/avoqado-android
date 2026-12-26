package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.CODIGO_CAJA_YA_ABIERTA
import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
import com.avoqado.pos.cashdrawer.data.MOTIVO_CAJA_NO_REGISTRADA
import com.avoqado.pos.cashdrawer.data.PendingDrawerOp
import com.avoqado.pos.printing.data.model.PaperWidth
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:ae1ef5f1:D6: el SERVIDOR contestaba que NO al cierre y el corte decía «Sin conexión… al volver la conexión se calcula sola».
 * Dice «no lo aceptó» sólo cuando ése es el único motivo de «por confirmar».
 */
class CorteCierreRechazadoTest {

    private val caja = "cmsrvcajabarra000000000001"
    private val contado = 480_000
    private val dao = FakeCashDrawerDao().apply { runBlocking { insertSession(sesionLocal(caja, openedAt = haceMinutos(120))) } }
    private val almacen = AlmacenDelCierre()
    private val llamadas = mutableListOf<LlamadaCapturada>()
    private var rutas = mapOf<String, Pair<Int, String>>()
    private val repo = cashDrawerRepo(dao = dao, client = clienteDelCierre(llamadas) { rutas }, secureStorage = almacen.st)

    private val no = 403 to """{"success":false,"message":"Sin permiso"}"""
    private fun cierres() = llamadas.count { it.path.endsWith("/cash-drawer/close") }
    private suspend fun estado(id: String = caja) = repo.corteDe(id)!!.estado

    private suspend fun cerrarCon(respuesta: Pair<Int, String>?) {
        rutas = respuesta?.let { mapOf("/cash-drawer/close" to it) } ?: emptyMap()
        repo.closeSession(caja, contado, null)
    }

    @Test fun `rechazado - por confirmar y rechazado, tambien en el Historial`() = runBlocking {
        cerrarCon(no)

        assertEquals(true to true, estado().porConfirmar to estado().rechazado)
        assertTrue(repo.cajasCerradas().single().estado.rechazado)
    }

    @Test fun `sin red sigue siendo sin conexion`() = runBlocking {
        cerrarCon(null)

        assertEquals(true to false, estado().porConfirmar to estado().rechazado)
    }

    @Test fun `con la respuesta perdida (200 corto) sigue siendo sin conexion`() = runBlocking {
        cerrarCon(200 to """{"success":true,"data":{"sessionId":"$caja","status":"CLOSED","reintento":true}}""")

        assertEquals(true to false, estado().porConfirmar to estado().rechazado)
    }

    @Test fun `el 409 de otro aparato no es un rechazo`() = runBlocking {
        cerrarCon(409 to """{"success":false,"code":"CAJA_YA_CERRADA","message":"x"}""")

        assertFalse(estado().rechazado)
        assertNotNull(estado().conteoNoGuardado)
    }

    /**
     * El recorrido entero: rechazado → la caja NO vuelve a salir abierta (ni se manda otro cierre) hasta «Ya lo vi» → se retoma la
     * del SERVIDOR → el segundo cierre, pendiente o aceptado, no hereda el «no» del primero.
     */
    @Test fun `tras Ya lo vi la caja se retoma y el segundo cierre no hereda el no`() = runBlocking {
        cerrarCon(no)
        val abierta = mapOf("/cash-drawer/current" to (200 to sesionJson(caja, openedAt = haceMinutos(120))))

        rutas = abierta
        repo.syncFromApi()
        assertEquals("con el rechazado en la cola sigue cerrada aquí", "CLOSED", dao.getSession(caja)!!.status)
        repo.closeSession(caja, 111_100, null)
        assertEquals("y no sale un segundo cierre", 1, cierres())
        assertTrue(estado().rechazado)

        repo.descartarRechazada(repo.operacionesRechazadas().single().localKey)
        repo.syncFromApi()
        assertEquals("OPEN", dao.getSession(caja)!!.status)

        cerrarCon(null)
        assertEquals("un solo CLOSE en la cola", 1, almacen.laCola().count { it.kind == "CLOSE" })
        assertEquals(true to false, estado().porConfirmar to estado().rechazado)

        rutas = mapOf("/cash-drawer/close" to (200 to """{"success":true}"""))
        repo.reproducirPendientes()
        assertFalse(estado().rechazado)
        assertTrue(almacen.laCola().isEmpty())
    }

    /** El «no» viejo sigue en la cola junto a un cierre nuevo de la misma caja (la fila ya es la del nuevo). */
    @Test fun `un rechazado viejo no habla por un cierre nuevo pendiente ni aceptado`() = runBlocking {
        val cerradaEn = haceMinutos(1)
        dao.insertSession(sesionLocal(caja, openedAt = haceMinutos(120), status = "CLOSED").copy(closedAt = cerradaEn, actualAmountCents = contado))
        val viejo = PendingDrawerOp("CLOSE", caja, 111_100, null, "llave-vieja", haceMinutos(9), rechazadaEn = haceMinutos(8))
        fun enLaCola(vararg ops: PendingDrawerOp) {
            almacen.cola = Json.encodeToString(ListSerializer(PendingDrawerOp.serializer()), ops.toList())
        }

        enLaCola(viejo, PendingDrawerOp("CLOSE", caja, contado, null, "llave-nueva", cerradaEn))
        assertEquals("pendiente", true to false, estado().porConfirmar to estado().rechazado)

        enLaCola(viejo)
        assertEquals("aceptado", false to false, estado().porConfirmar to estado().rechazado)
    }

    /** Le quitaron el permiso y la cerró el gerente en otro aparato: la caja ya no está abierta y el corte es el del SERVIDOR. */
    @Test fun `rechazado y despues cerrada por otro aparato ya no dice que sigue abierta`() = runBlocking {
        cerrarCon(no)
        rutas = mapOf(
            "/cash-drawer/current" to (200 to """{"success":true,"data":null}"""),
            "/cash-drawer/history" to (200 to """{"success":true,"sessions":[{"id":"$caja","venueId":"$VENUE_ID","deviceName":"Barra",
                "status":"CLOSED","openedByStaffId":"staff-1","openedByName":"Ana Ruiz","openedAt":"${isoDe(haceMinutos(120))}",
                "startingAmount":5000.00,"closedByStaffId":"staff-2","closedByName":"Gerente","closedAt":"${isoDe(haceMinutos(0) + 1_000)}",
                "actualAmount":5000.00,"overShort":0.00,"events":[]}]}"""),
        )
        repo.syncFromApi()

        assertEquals(500_000, dao.getSession(caja)!!.actualAmountCents)
        assertEquals(false to false, estado().porConfirmar to estado().rechazado)
    }

    @Test fun `caja cerrada sin red con id local - el no llega con el id del servidor y el corte lo dice`() = runBlocking {
        val local = "1b4e28ba-2fa1-11d2-883f-0016d3cca427"
        val otra = FakeCashDrawerDao().apply { insertSession(sesionLocal(local, openedAt = haceMinutos(120))) }
        val r = cashDrawerRepo(dao = otra, client = clienteDelCierre(llamadas) { rutas }, secureStorage = almacen.st)
        r.guardarAliasDeCaja(local, caja)
        rutas = mapOf("/cash-drawer/close" to no)

        r.closeSession(local, contado, null)

        assertEquals(listOf(caja), almacen.laCola().map { it.sessionId })
        assertTrue(r.corteDe(local)!!.estado.rechazado)
    }

    /**
     * Opus r1 #1: CAJERA abrió y cerró sin internet, y otro aparato ya tenía la caja abierta. Su cierre se marca sin mandarse: el
     * SERVIDOR no lo rechazó, y «ciérrala otra vez» le haría cerrar la caja del otro con su conteo.
     */
    @Test fun `el cierre de una caja que el servidor nunca conocio no dice que no lo acepto`() = runBlocking {
        val local = "1b4e28ba-2fa1-11d2-883f-0016d3cca427"
        val otra = FakeCashDrawerDao().apply { insertSession(sesionLocal(local, openedAt = haceMinutos(120))) }
        val r = cashDrawerRepo(dao = otra, client = clienteDelCierre(llamadas) { rutas }, secureStorage = almacen.st)
        almacen.cola = Json.encodeToString(ListSerializer(PendingDrawerOp.serializer()), listOf(PendingDrawerOp("OPEN", local, 500_000, null, "ev-open", haceMinutos(120))))
        r.closeSession(local, contado, null)
        rutas = mapOf(
            "/cash-drawer/open" to (409 to """{"success":false,"code":"$CODIGO_CAJA_YA_ABIERTA","message":"x"}"""),
            "/cash-drawer/current" to (200 to sesionJson(caja, openedAt = haceMinutos(60))),
        )

        r.reproducirPendientes()

        assertEquals("no se mandó", 0, cierres())
        assertEquals(MOTIVO_CAJA_NO_REGISTRADA, r.operacionesRechazadas().single { it.kind == "CLOSE" }.motivo)
        assertEquals(true to false, r.corteDe(local)!!.estado.let { it.porConfirmar to it.rechazado })
    }

    private fun papel(rechazado: Boolean): String = String(
        CorteTicketBuilder.build(
            session = sesionLocal(caja, openedAt = haceMinutos(120), status = "CLOSED").copy(closedAt = haceMinutos(1), actualAmountCents = contado),
            events = emptyList(),
            tenders = null,
            venueName = "Negocio",
            paperWidth = PaperWidth.MM58,
            isPartial = false,
            sinConfirmar = true,
            cierreRechazado = rechazado,
        ),
        Charsets.ISO_8859_1,
    )

    @Test fun `el papel de un cierre rechazado lo dice en renglones de 32 y no habla de la conexion del aviso`() {
        val t = papel(rechazado = true)

        CorteTicketBuilder.TICKET_CIERRE_RECHAZADO.forEach {
            assertTrue("«$it» no cabe en 58 mm", it.length <= 32)
            assertTrue("falta «$it»", t.contains(it))
        }
        assertFalse(t.contains("SIN CONEXIÓN"))
        assertFalse(t.contains("Reimprímelo con conexión."))
        assertTrue("sigue sin acusar faltante", t.contains(CorteTicketBuilder.ETIQUETA_POR_CONFIRMAR_TICKET))
        assertTrue("sin rechazo, el de siempre", papel(rechazado = false).contains("SIN CONEXIÓN"))
    }
}
