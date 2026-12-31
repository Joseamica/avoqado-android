package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.EntradaNoRegistrada
import com.avoqado.pos.cashdrawer.data.PendingDrawerOp
import com.avoqado.pos.cashdrawer.data.ResultadoDelRetiro
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:23d3f9ae:D2: la CAJERA de A abre con $500 y el SERVIDOR no contesta; otra tableta abre la suya (B, $300); la de A ve la de B, la cuenta y la
 * cierra. Al volver a «Caja», A enseñaba abierta su propia apertura sin subir ($500 «Por sincronizar»), y un retiro o un cobro en efectivo
 * caían en ella después del conteo (visto en la CPAD, 30-dic). El cajón ya se contó: esa apertura ya no es una caja abierta.
 */
class CajaYaContadaTest {

    private val a = "1b4e28ba-2fa1-11d2-883f-0016d3cca427"
    private val b = "cmsrvcajadelaotra00000001"
    private val abrioA = haceMinutos(20)
    private val abrioB = haceMinutos(15)

    private val almacen = AlmacenDelCierre()

    /** Lo que pasa justo antes o justo después de leer «¿qué caja está abierta?», una sola vez. */
    private var antesDeLeer: (suspend () -> Unit)? = null
    private var alLeer: (suspend () -> Unit)? = null
    private val dao = object : FakeCashDrawerDao() {
        override suspend fun getOpenSession(venueId: String, cajaId: String?): CashDrawerSessionEntity? {
            antesDeLeer?.also { antesDeLeer = null }?.invoke()
            return super.getOpenSession(venueId, cajaId).also { alLeer?.also { alLeer = null }?.invoke() }
        }
    }
    private val sinContestar = "/cash-drawer/open" to (500 to "{}")
    private val cierreBien = "/cash-drawer/close" to (200 to """{"success":true}""")
    private var rutas = mapOf(sinContestar, cierreBien)
    private val repo = cashDrawerRepo(
        dao = dao,
        client = clienteDelCierre(mutableListOf()) { rutas },
        pendingCashSales = sinCobrosEnCola(),
        secureStorage = almacen.st,
        conectividad = conectividadDePrueba(hayRed = true),
    )

    /** A abrió sin respuesta y ya ve también la caja de la otra tableta. */
    private fun lasDosAbiertas(abrioA: Long = this.abrioA) = runBlocking {
        dao.insertSession(sesionLocal(a, openedAt = abrioA, startingAmountCents = 50_000))
        dao.insertSession(sesionLocal(b, openedAt = abrioB, startingAmountCents = 30_000))
        guardarCola(PendingDrawerOp("OPEN", a, 50_000, null, "ev-open", abrioA))
    }

    private fun guardarCola(vararg ops: PendingDrawerOp) {
        almacen.cola = Json.encodeToString(ListSerializer(PendingDrawerOp.serializer()), ops.toList())
    }

    @Test fun `P1 contada la caja de la otra tableta, mi apertura sin subir ya no sale abierta`() = runBlocking {
        lasDosAbiertas()
        assertEquals("antes de contar se ve la de la otra", b, repo.getOpenSession()?.id)

        repo.closeSession(b, 30_000, null)

        assertEquals("la apertura y el cierre siguen por subir", listOf("OPEN", "CLOSE"), almacen.laCola().map { it.kind })
        assertNull("la pantalla de Caja", repo.getOpenSession())
        assertNull("el cobro en efectivo", repo.sesionVigenteDelCobro(null))
    }

    @Test fun `P1 despues de contar, nada mas cae en esa apertura`() = runBlocking {
        lasDosAbiertas()
        repo.closeSession(b, 30_000, null)

        assertTrue(repo.addPayOut(5_000, "hielo") is ResultadoDelRetiro.Rechazado)
        assertTrue(runCatching { repo.addPayIn(2_000, "cambio") }.exceptionOrNull() is EntradaNoRegistrada)
        assertNull(repo.addCashSale(5_000, "orden-1"))
        assertNull(repo.addCashSale(5_000, "orden-2", cajaDelCobro = "PRINCIPAL"))
        assertEquals("nada nuevo en la cola", listOf("OPEN", "CLOSE"), almacen.laCola().map { it.kind })
    }

    /** El turno siguiente se abre y es el que manda, aunque la hora de la tableta se haya corregido hacia atrás. */
    @Test fun `P1 la caja que se abre despues es la que se ve`() = runBlocking {
        lasDosAbiertas(abrioA = haceMinutos(-30))
        guardarCola(
            PendingDrawerOp("OPEN", a, 50_000, null, "ev-open", haceMinutos(-30)),
            PendingDrawerOp("CLOSE", b, 30_000, null, "ev-close", haceMinutos(1)),
        )
        dao.updateSession(dao.getSession(b)!!.copy(status = "CLOSED"))

        val c = repo.abrirSinEsperarAlServidor(40_000)

        assertEquals(c.id, repo.getOpenSession()?.id)
        assertEquals(c.id, repo.sesionVigenteDelCobro(null))
    }

    /** Otra tableta cerró B antes de que subiera mi apertura: el SERVIDOR la creó y de verdad está abierta. Se vuelve a ver, para poder cerrarla. */
    @Test fun `si el servidor la abrio de verdad se vuelve a ver`() = runBlocking {
        lasDosAbiertas()
        repo.closeSession(b, 30_000, null)
        val enElServidor = "cmsrvcajamia0000000000001"
        rutas = mapOf(
            "/cash-drawer/open" to (201 to sesionJson(enElServidor, cajaCreada = true, localId = "ev-open", openedAt = abrioA, startingAmount = 500.0)),
            "/cash-drawer/close" to (409 to """{"success":false,"code":"CAJA_YA_CERRADA","message":"x"}"""),
        )
        almacen.cola = Json.encodeToString(ListSerializer(PendingDrawerOp.serializer()), almacen.laCola().map { it.copy(ultimoReintentoEn = null) })

        repo.reproducirPendientes()

        assertEquals(enElServidor, repo.getOpenSession()?.id)
    }

    /** Codex r1 #1: lo mismo, pero se pierde la respuesta de la apertura y es `/current` quien dice que ya está abierta. La apertura sigue en la cola. */
    @Test fun `P1 si el servidor la confirma por current se vuelve a ver aunque su apertura siga en la cola`() = runBlocking {
        lasDosAbiertas()
        repo.closeSession(b, 30_000, null)
        val enElServidor = "cmsrvcajamia0000000000001"
        rutas = mapOf(
            sinContestar,
            "/cash-drawer/current" to (200 to sesionJson(
                enElServidor, eventoJson("srv-open", "OPEN", "500.00", localId = "ev-open", createdAt = abrioA),
                localId = "ev-open", openedAt = abrioA, startingAmount = 500.0,
            )),
        )

        repo.syncFromApi()

        assertEquals("nada salió de la cola", listOf("OPEN", "CLOSE"), almacen.laCola().map { it.kind })
        assertEquals(enElServidor, repo.getOpenSession()?.id)
        assertEquals(enElServidor, repo.sesionVigenteDelCobro(null))
    }

    /**
     * Codex r2 #1: `/current` la confirmó, pero ANTES de ver la de la otra tableta: sólo hay una caja abierta a la vez, así que al ver B el SERVIDOR ya
     * había cerrado A (el historial, que lo diría, no bajó). Contada B, no hay caja abierta.
     */
    @Test fun `P1 si se confirmo antes de contar la otra no se vuelve a ver`() = runBlocking {
        val enElServidor = "cmsrvcajamia0000000000001"
        dao.insertSession(sesionLocal(a, openedAt = abrioA, startingAmountCents = 50_000))
        guardarCola(PendingDrawerOp("OPEN", a, 50_000, null, "ev-open", abrioA))
        rutas = mapOf(sinContestar, "/cash-drawer/current" to (200 to sesionJson(
            enElServidor, eventoJson("srv-open", "OPEN", "500.00", localId = "ev-open", createdAt = abrioA),
            localId = "ev-open", openedAt = abrioA, startingAmount = 500.0,
        )))
        repo.syncFromApi()
        assertEquals("confirmada, y su apertura sigue en la cola", enElServidor to 1, repo.getOpenSession()?.id to almacen.laCola().size)

        rutas = mapOf(sinContestar, "/cash-drawer/current" to (200 to sesionJson(
            b, eventoJson("srv-open-b", "OPEN", "300.00", localId = "llave-de-la-otra", createdAt = abrioB),
            localId = "llave-de-la-otra", openedAt = abrioB, startingAmount = 300.0,
        )))
        repo.syncFromApi()
        assertEquals("se ve la de la otra", b, repo.getOpenSession()?.id)
        Thread.sleep(5) // la cajera tarda más que un milisegundo en contar
        repo.closeSession(b, 30_000, null)

        assertNull(repo.getOpenSession())
        assertNull(repo.addCashSale(5_000, "orden-1"))
    }

    /** Codex r2 #2: mientras se lee, la apertura sube, se liga a la de la otra tableta y su fila desaparece. La venta no se cuelga de ella. */
    @Test fun `P1 si la apertura sube mientras se lee la venta no cae en ella`() = runBlocking {
        lasDosAbiertas()
        repo.closeSession(b, 30_000, null)
        alLeer = { dao.deleteSession(a); almacen.cola = null }

        assertNull(repo.addCashSale(5_000, "orden-1"))
    }

    /** Y al revés: la caja se cuenta entre que se mira la cola y se lee la fila. */
    @Test fun `P1 si se cuenta mientras se lee la venta tampoco cae en ella`() = runBlocking {
        lasDosAbiertas()
        antesDeLeer = {
            guardarCola(
                PendingDrawerOp("OPEN", a, 50_000, null, "ev-open", abrioA),
                PendingDrawerOp("CLOSE", b, 30_000, null, "ev-close", System.currentTimeMillis()),
            )
            dao.updateSession(dao.getSession(b)!!.copy(status = "CLOSED"))
        }

        assertNull(repo.addCashSale(5_000, "orden-1"))
    }

    /** Lo de siempre: una apertura sin subir es la caja abierta mientras nadie cuente, aunque delante haya un cierre del turno anterior. */
    @Test fun `una apertura sin subir se sigue viendo si nadie conto despues`() = runBlocking {
        dao.insertSession(sesionLocal(a, openedAt = abrioA, startingAmountCents = 50_000))
        guardarCola(
            PendingDrawerOp("CLOSE", b, 30_000, null, "ev-close", haceMinutos(30)),
            PendingDrawerOp("OPEN", a, 50_000, null, "ev-open", abrioA),
        )

        assertEquals(a, repo.getOpenSession()?.id)
        assertEquals(a, repo.sesionVigenteDelCobro(null))
    }

    /** Con varias cajas, contar «Barra» no esconde la apertura de la principal. */
    @Test fun `el cierre de otra caja no la esconde`() = runBlocking {
        dao.insertSession(sesionLocal(a, openedAt = abrioA, startingAmountCents = 50_000))
        dao.insertSession(sesionLocal(b, openedAt = abrioB, startingAmountCents = 30_000).copy(cajaId = "barra", status = "CLOSED"))
        guardarCola(
            PendingDrawerOp("OPEN", a, 50_000, null, "ev-open", abrioA),
            PendingDrawerOp("CLOSE", b, 30_000, null, "ev-close", haceMinutos(1)),
        )

        assertEquals(a, repo.getOpenSession()?.id)
    }
}
