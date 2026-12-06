package com.avoqado.pos.transactions

import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.transactions.data.model.TransactionItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Ventas (founder, 5-dic): una venta de mesa dice en su título qué mesa fue, en la lista y en el detalle. Lo manda el SERVIDOR
 * desde D4 (`tableNumber`) y las fichas de barra (`etiqueta`); se nombra con la misma regla que el plano (`etiquetaDeMesa`).
 * Y el detalle agrupa los productos por tiempo, en el orden del negocio (`courseLabel`/`courseOrder`, SERVIDOR aditivo).
 */
class VentaConMesaEnElTituloTest {

    @Test fun `mesa con numero se nombra Mesa N en la lista y en el detalle`() {
        val venta = Transaction(id = "p1", amount = 450.0, tableNumber = "5")
        assertEquals("Mesa 5", venta.mesaVisible)
        assertEquals("\$450.00 · Mesa 5", venta.tituloEnLaLista)
        assertEquals("Venta de \$450.00 · Mesa 5", venta.tituloDelDetalle)
    }

    @Test fun `mesa que ya trae nombre va tal cual y nunca Mesa Mesa`() {
        assertEquals("Bar 1", Transaction(id = "p2", tableNumber = "Bar 1").mesaVisible)
        assertEquals("Mesa 7", Transaction(id = "p3", tableNumber = "Mesa 7").mesaVisible)
    }

    @Test fun `ficha de barra dice el nombre de la cuenta`() {
        val venta = Transaction(id = "p4", amount = 120.0, tableNumber = "Barra 2", etiqueta = "Juan")
        assertEquals("Juan", venta.mesaVisible)
        assertEquals("\$120.00 · Juan", venta.tituloEnLaLista)
    }

    @Test fun `la propina cuenta en el total del titulo`() {
        assertEquals("\$110.00 · Mesa 3", Transaction(id = "p5", amount = 100.0, tipAmount = 10.0, tableNumber = "3").tituloEnLaLista)
    }

    @Test fun `sin mesa (mostrador, para llevar o SERVIDOR viejo) el titulo queda como hoy`() {
        listOf(
            Transaction(id = "p6", amount = 80.0),
            Transaction(id = "p7", amount = 80.0, orderType = "TAKEOUT"),
            Transaction(id = "p8", amount = 80.0, tableNumber = "  ", etiqueta = ""),
        ).forEach { venta ->
            assertNull(venta.mesaVisible)
            assertEquals("\$80.00", venta.tituloEnLaLista)
            assertEquals("Venta de \$80.00", venta.tituloDelDetalle)
        }
    }

    @Test fun `Codex r1 - para llevar que empezo en una mesa no dice la mesa`() {
        val venta = Transaction(id = "p12", amount = 80.0, orderType = "TAKEOUT", tableNumber = "5")
        assertNull(venta.mesaVisible)
        assertEquals("\$80.00", venta.tituloEnLaLista)
        assertEquals("Mesa 5", Transaction(id = "p13", amount = 80.0, orderType = "DINE_IN", tableNumber = "5").mesaVisible)
    }

    @Test fun `Codex r1 - una mesa quitada del plano se ve con el numero con que se vendio`() {
        assertEquals("Mesa 5", Transaction(id = "p14", tableNumber = "5 (archivada)").mesaVisible)
        assertEquals("Mesa 5", Transaction(id = "p15", tableNumber = "5 (archivada 2)").mesaVisible)
        assertEquals("Bar 1", Transaction(id = "p16", tableNumber = "Bar 1 (archivada)").mesaVisible)
    }

    @Test fun `Codex r1 - dos tiempos con el mismo nombre pero distinto lugar no se juntan`() {
        val venta = Transaction(
            id = "p17",
            items = listOf(producto("Agua", "Inmediato", 0), producto("Pozole", "Inmediato", 1), producto("Pan", "Inmediato", 0)),
        )
        assertEquals(
            listOf("Inmediato" to listOf("Agua", "Pan"), "Inmediato" to listOf("Pozole")),
            venta.productosPorTiempo!!.map { (tiempo, suyos) -> tiempo to suyos.map { it.productName } },
        )
    }

    private fun producto(nombre: String, tiempo: String? = null, orden: Int? = null) =
        TransactionItem(id = nombre, productName = nombre, courseLabel = tiempo, courseOrder = orden)

    @Test fun `detalle - los productos van por tiempo en el orden del negocio, Inmediato primero`() {
        val venta = Transaction(
            id = "p9",
            tableNumber = "5",
            items = listOf(
                producto("Flan", "Postres", 3),
                producto("Enchiladas", "Principales", 2),
                producto("Refresco", "Inmediato", 0),
                producto("Guacamole", "Aperitivos", 1),
                producto("Sopa", "Principales", 2),
            ),
        )
        assertEquals(
            listOf(
                "Inmediato" to listOf("Refresco"),
                "Aperitivos" to listOf("Guacamole"),
                "Principales" to listOf("Enchiladas", "Sopa"),
                "Postres" to listOf("Flan"),
            ),
            venta.productosPorTiempo!!.map { (tiempo, suyos) -> tiempo to suyos.map { it.productName } },
        )
    }

    @Test fun `detalle - sin tiempos (mostrador o SERVIDOR viejo) la lista queda como antes`() {
        assertNull(Transaction(id = "p10", items = listOf(producto("Café"), producto("Pan"))).productosPorTiempo)
        assertNull(Transaction(id = "p11").productosPorTiempo)
    }

    @Test fun `detalle - el SERVIDOR manda los tiempos en el json y la app los lee`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val item = json.decodeFromString<TransactionItem>("""{"id":"i1","productName":"Flan","total":30,"courseLabel":"Postres","courseOrder":3}""")
        assertEquals("Postres", item.courseLabel)
        assertEquals(3, item.courseOrder)
        val viejo = json.decodeFromString<TransactionItem>("""{"id":"i2","productName":"Café","total":30}""")
        assertNull(viejo.courseLabel)
    }
}
