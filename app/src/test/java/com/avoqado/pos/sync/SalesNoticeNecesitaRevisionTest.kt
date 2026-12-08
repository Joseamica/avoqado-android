package com.avoqado.pos.sync

import com.avoqado.pos.sync.presentation.salesNoticeReason
import com.avoqado.pos.sync.presentation.salesNoticeStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D9 (hz:77672fb6:D9, QA de D6 en la SAMSUNG): una venta en efectivo que la cola ya no puede subir sola (el SERVIDOR la rechazó, o
 * se acabaron sus intentos) decía en «Ventas › Pendientes» «Sin confirmar · Todavía no podemos comprobar el resultado de este pago»,
 * y el dueño podía esperar a que se confirmara sola. Ahora dice que necesita revisión, dónde y que no se vuelva a cobrar.
 */
class SalesNoticeNecesitaRevisionTest {

    @Test fun `la venta que la cola ya no sube sola dice que necesita revision`() = runBlocking {
        SalesNoticeSqlTest.Fixture().use { f ->
            f.payment("fallida")
            f.intent("rechazada")
            f.payment("en-vuelo", changes = mapOf("syncStatus" to "EN_VUELO", "createdAt" to 2000L))

            val filas = f.dao.page("venue-A", "", null, emptySet()).rows.associateBy { it.id }
            for (id in listOf("fallida", "rechazada")) {
                assertEquals(id, "Necesita revisión", salesNoticeStatus(filas.getValue(id)))
                assertTrue(id, salesNoticeReason(filas.getValue(id)).contains("«Abrir revisión»"))
                assertTrue(id, salesNoticeReason(filas.getValue(id)).contains("No la vuelvas a cobrar"))
            }
            // La que quedó a media petición sí está en duda: sigue igual.
            assertEquals("Sin confirmar", salesNoticeStatus(filas.getValue("en-vuelo")))
        }
    }
}
