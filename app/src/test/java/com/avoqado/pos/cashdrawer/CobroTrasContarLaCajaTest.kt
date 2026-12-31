package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.CajaDelAparato
import com.avoqado.pos.cashdrawer.data.PendingDrawerOp
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    // MARK: - hz:d412f812:D4: devolver en efectivo después de contar

    @Test fun `P1 lo devuelto despues de contar viaja sin caja hasta que el cierre sube`() = runBlocking {
        val id = "cmsrvcaja000000000000001"
        dao.insertSession(sesionLocal(id, openedAt = haceMinutos(60), startingAmountCents = 10_000))
        assertNull("con la caja abierta sale de ella, como siempre", repo.cajaDeLaDevolucion())

        repo.closeSession(id, 10_000, null)
        assertEquals("NINGUNA", repo.cajaDeLaDevolucion())

        rutas = mapOf("/cash-drawer/close" to (200 to """{"success":true}"""))
        almacen.cola = Json.encodeToString(ListSerializer(PendingDrawerOp.serializer()), almacen.laCola().map { it.copy(ultimoReintentoEn = null) })
        repo.reproducirPendientes()
        assertNull("ya subió", repo.cajaDeLaDevolucion())
    }

    @Test fun `un cierre rechazado no aparta la devolucion`() = runBlocking {
        cerrada("cmsrvcaja000000000000001", rechazadaEn = haceMinutos(1))
        assertNull(repo.cajaDeLaDevolucion())
    }

    @Test fun `la devolucion mira la caja de ESTE aparato`() = runBlocking {
        cerrada("cmsrvcajabarra0000000001", caja = "caja-barra")
        assertNull("está en la principal", repo.cajaDeLaDevolucion())
        repo.cajaDelAparato = { CajaDelAparato(id = "caja-barra", nombre = "Barra") }
        assertEquals("NINGUNA", repo.cajaDeLaDevolucion())
        repo.cajaDelAparato = { CajaDelAparato(nombre = "Ninguna", ninguna = true) }
        assertNull("este aparato no lleva caja", repo.cajaDeLaDevolucion())
    }

    /** Con el turno siguiente ya abierto, el dinero sale de ése: primero se sube el cierre y entonces el SERVIDOR la pone sola donde va. */
    @Test fun `P1 con el turno siguiente abierto primero intenta subir el cierre`() = runBlocking {
        cerrada("cmsrvcaja000000000000001")
        dao.insertSession(sesionLocal("cmsrvcaja000000000000002", openedAt = haceMinutos(1), startingAmountCents = 10_000))
        assertEquals("no se pudo subir: no se frena", "NINGUNA", repo.cajaDeLaDevolucion())

        rutas = mapOf("/cash-drawer/close" to (200 to """{"success":true}"""))
        almacen.cola = Json.encodeToString(ListSerializer(PendingDrawerOp.serializer()), almacen.laCola().map { it.copy(ultimoReintentoEn = null) })
        assertNull("subió: sale de la caja de hoy", repo.cajaDeLaDevolucion())
        assertTrue(almacen.laCola().none { it.kind == "CLOSE" })
    }

    @Test fun `si la subida de la cola truena la devolucion sigue diciendo que va sin caja`() = runBlocking {
        cerrada("cmsrvcaja000000000000001")
        dao.insertSession(sesionLocal("cmsrvcaja000000000000002", openedAt = haceMinutos(1), startingAmountCents = 10_000))
        var primera = true
        repo.relojMonotonico = { if (primera) { primera = false; error("disco") } else System.nanoTime() / 1_000_000 }
        assertEquals("NINGUNA", repo.cajaDeLaDevolucion())
    }
}
