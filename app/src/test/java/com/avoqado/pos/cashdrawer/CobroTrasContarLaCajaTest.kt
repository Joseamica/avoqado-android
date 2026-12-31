package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.PendingDrawerOp
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:d412f812:D1: la CAJERA cuenta y cierra, el cierre tarda en subir y ella cobra en efectivo. El SERVIDOR todavía cree abierta esa caja, metía la
 * venta en ella y el corte ya contado decía «−$50.00» (visto en la CPAD, 30-dic). El cobro de DESPUÉS del conteo viaja sin caja.
 */
class CobroTrasContarLaCajaTest {

    private val almacen = AlmacenDelCierre()
    private val dao = FakeCashDrawerDao()
    private var rutas = mapOf("/cash-drawer/close" to (500 to "{}"))
    private val repo = cashDrawerRepo(
        dao = dao,
        client = clienteDelCierre(mutableListOf()) { rutas },
        pendingCashSales = sinCobrosEnCola(),
        secureStorage = almacen.st,
        conectividad = conectividadDePrueba(hayRed = true),
    )
    private val venue get() = almacen.st.venueId!!
    private val contada = haceMinutos(5)

    private suspend fun cerrada(id: String, caja: String? = null, rechazadaEn: Long? = null) {
        dao.insertSession(sesionLocal(id, openedAt = haceMinutos(60), startingAmountCents = 10_000).copy(cajaId = caja, status = "CLOSED"))
        almacen.cola = Json.encodeToString(ListSerializer(PendingDrawerOp.serializer()),
            almacen.laCola() + PendingDrawerOp("CLOSE", id, 10_000, null, "ev-$id", contada, rechazadaEn = rechazadaEn))
    }

    @Test fun `P1 con el cierre por subir, lo cobrado despues de contar no es de esa caja`() = runBlocking {
        cerrada("cmsrvcaja000000000000001")
        assertTrue("en línea", repo.seCobroTrasContar(venue, null, "PRINCIPAL"))
        assertTrue("de la cola", repo.seCobroTrasContar(venue, null, "PRINCIPAL", contada + 1))
        assertTrue("una fila que no sabe su caja es de la principal", repo.seCobroTrasContar(venue, "", null, contada + 1))
    }

    @Test fun `P1 lo cobrado antes de contar sigue en su caja`() = runBlocking {
        cerrada("cmsrvcaja000000000000001")
        assertFalse(repo.seCobroTrasContar(venue, null, "PRINCIPAL", contada - 1))
    }

    @Test fun `P1 un cobro que ya dice su gaveta no cambia`() = runBlocking {
        cerrada("cmsrvcaja000000000000001")
        assertFalse(repo.seCobroTrasContar(venue, "cmsrvcaja000000000000002", "PRINCIPAL"))
    }

    @Test fun `cada caja mira su propio cierre`() = runBlocking {
        cerrada("cmsrvcajabarra0000000001", caja = "caja-barra")
        assertTrue(repo.seCobroTrasContar(venue, null, "caja-barra"))
        assertFalse(repo.seCobroTrasContar(venue, null, "PRINCIPAL"))
        assertFalse(repo.seCobroTrasContar(venue, null, "NINGUNA"))
        io.mockk.every { almacen.st.pendingDrawerOpsJson("otra-sucursal") } returns null
        assertFalse("la cola de otra sucursal", repo.seCobroTrasContar("otra-sucursal", null, "caja-barra"))
    }

    /** Un cierre rechazado no se reenvía («Ya lo vi»): esa caja se vuelve a contar con este dinero adentro. Visto en la CPAD: el aviso se queda ahí por días. */
    @Test fun `P1 un cierre rechazado no aparta las ventas de despues`() = runBlocking {
        cerrada("cmsrvcaja000000000000001", rechazadaEn = haceMinutos(1))
        assertFalse(repo.seCobroTrasContar(venue, null, "PRINCIPAL"))
    }

    @Test fun `confirmado el cierre, todo es como siempre`() = runBlocking {
        assertFalse(repo.seCobroTrasContar(venue, null, "PRINCIPAL"))
    }

    /** El recorrido de la CPAD: cierra de verdad, el SERVIDOR no contesta, y al fin sube. */
    @Test fun `P1 desde que la cajera cierra hasta que el cierre sube`() = runBlocking {
        val id = "cmsrvcaja000000000000001"
        dao.insertSession(sesionLocal(id, openedAt = haceMinutos(60), startingAmountCents = 10_000))
        assertFalse("con la caja abierta", repo.seCobroTrasContar(venue, null, "PRINCIPAL"))

        repo.closeSession(id, 10_000, null)
        assertTrue("contada y sin subir", repo.seCobroTrasContar(venue, null, "PRINCIPAL", System.currentTimeMillis()))

        rutas = mapOf("/cash-drawer/close" to (200 to """{"success":true}"""))
        almacen.cola = Json.encodeToString(ListSerializer(PendingDrawerOp.serializer()), almacen.laCola().map { it.copy(ultimoReintentoEn = null) })
        repo.reproducirPendientes()
        assertFalse("ya subió", repo.seCobroTrasContar(venue, null, "PRINCIPAL"))
    }
}
