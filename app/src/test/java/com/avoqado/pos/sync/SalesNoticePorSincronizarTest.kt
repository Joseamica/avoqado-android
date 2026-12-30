package com.avoqado.pos.sync

import com.avoqado.pos.sync.presentation.salesNoticeReason
import com.avoqado.pos.sync.presentation.salesNoticeStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * hz:29f1cd57:D4: un cobro en efectivo espera en la cola sin red, pero también con internet y el SERVIDOR lento o con error. El
 * detalle decía «Se registrará al recuperar la conexión» en los dos casos, y el gerente creía que se había caído el internet.
 */
class SalesNoticePorSincronizarTest {

    @Test fun `el efectivo que espera subir no culpa al internet y pide no cobrarlo otra vez`() = runBlocking {
        SalesNoticeSqlTest.Fixture().use { f ->
            f.payment("venta", changes = mapOf("syncStatus" to "PENDING"))
            f.payment("subiendo", changes = mapOf("syncStatus" to "SYNCING", "createdAt" to 2000L))
            f.intent("mesa", changes = mapOf("status" to "PENDING"))

            val filas = f.dao.page("venue-A", "", null, emptySet()).rows.associateBy { it.id }
            for (id in listOf("venta", "subiendo", "mesa")) {
                assertEquals(id, "Por sincronizar", salesNoticeStatus(filas.getValue(id)))
                assertEquals(
                    id,
                    "El efectivo está guardado en este aparato. Falta sincronizarlo: se envía solo, no lo cobres otra vez.",
                    salesNoticeReason(filas.getValue(id)),
                )
            }
        }
    }
}
