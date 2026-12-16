package com.avoqado.pos.tables.presentation

import com.avoqado.pos.pos.data.CodigoLeido
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.TableWaiter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * hz:01dc5c72:D1 (16-dic): en la cuenta de una mesa la pistola sólo se escuchaba con «Escanear» abierto; un disparo normal se perdía sin
 * aviso, y en Cobrar sí agregaba. Ahora se escucha siempre, y no entra con el cobro ni con otra ventana o panel encima.
 */
class PistolaEnLaCuentaTest {
    @Test fun `con la cuenta a la vista el disparo entra`() =
        assertTrue(disparoEntraALaCuenta(cobroAbierto = false, panelEncima = false, ventanasAbiertas = 0))

    @Test fun `con el cobro preparandose o abierto no entra`() =
        assertFalse(disparoEntraALaCuenta(cobroAbierto = true, panelEncima = false, ventanasAbiertas = 0))

    @Test fun `con una ventana encima no entra por debajo`() =
        assertFalse(disparoEntraALaCuenta(cobroAbierto = false, panelEncima = false, ventanasAbiertas = 1))

    @Test fun `con Servicio y entregas encima no entra`() =
        assertFalse(disparoEntraALaCuenta(cobroAbierto = false, panelEncima = true, ventanasAbiertas = 0))

    @Test fun `la ficha de opciones y el aviso que se quita solo no frenan, como en Cobrar`() {
        assertEquals(0, ventanasQueNoFrenan(fichaAbierta = false, isTablet = true, avisoPasajero = false))
        assertEquals(1, ventanasQueNoFrenan(fichaAbierta = true, isTablet = true, avisoPasajero = false))
        assertEquals(2, ventanasQueNoFrenan(fichaAbierta = true, isTablet = false, avisoPasajero = false))
        assertEquals(1, ventanasQueNoFrenan(fichaAbierta = false, isTablet = true, avisoPasajero = true))
    }

    @Test fun `una etiqueta que la camara ya leyo no entra otra vez, tampoco con la lectura en ingles de la pistola`() {
        assertTrue(mismaEtiqueta("PIZZAS-001", CodigoLeido("PIZZAS-001")))
        assertTrue(mismaEtiqueta("PIZZAS-001", CodigoLeido("PIZZAS'001", lecturaUs = "PIZZAS-001")))
        assertFalse(mismaEtiqueta("PIZZAS-001", CodigoLeido("PIZZAS'002", lecturaUs = "PIZZAS-002")))
    }

    @Test fun `mientras carga la cuenta de otro mesero su dueno sale del plano`() {
        val sesion = TableSession.Active(tableId = "m1", tableNumber = "1", areaName = null, orderId = "o1", orderNumber = "1", version = 1, totalCents = 0,
            mode = TableSession.Mode.ORDERING)
        val plano = listOf(DiningTable(id = "m1", number = "1", openOrders = listOf(
            OpenCheckSummary(id = "o2", waiterId = "beto", waiterName = "Beto"), OpenCheckSummary(id = "o1", waiterId = "ana", waiterName = "Ana"))))
        assertEquals("ana" to "Ana", duenoDeLaCuenta(null, sesion, plano))
        assertEquals("ya cargada, manda la cuenta", "yo" to "Yo",
            duenoDeLaCuenta(OrderDetail(id = "o1", waiter = TableWaiter(id = "yo", name = "Yo")), sesion, plano))
        assertEquals("una cuenta que el plano no conoce no tiene dueño todavía", null to null, duenoDeLaCuenta(null, sesion, emptyList()))
    }

    @Test fun `la nota a medio escribir de la ficha cuenta como ventana y el disparo no la borra`() {
        val ficha = fuente("pos/presentation/product/ProductDetailPanel.kt")
        val cuenta = ficha.substringAfter("if (currentSubView != DetailSubView.MAIN) {", "").substringBefore("\n    }\n")
        assertTrue("la nota, la cortesía o el motivo dejaron de contar como ventana", cuenta.contains("ventanasAbiertas.update { it + 1 }"))
    }

    @Test fun `la pantalla escucha la pistola una sola vez y fuera del recuadro de Escanear`() {
        val pantalla = fuente().lines().filterNot { it.trimStart().startsWith("//") }.joinToString("\n")
        assertEquals(1, Regex("""codigosEscaneados\.collect""").findAll(pantalla).count())
        val recuadro = pantalla.substringAfter("if (showBarcodeScanner) {").substringBefore("codigoDoble?.let")
        assertTrue("no se encontró el recuadro de Escanear", recuadro.contains("BarcodeScannerView("))
        assertFalse("la pistola volvió a escucharse sólo con «Escanear» abierto", recuadro.contains("codigosEscaneados"))
    }

    @Test fun `los paneles a pantalla completa que no son ventana frenan el disparo`() {
        val condicion = fuente().substringAfter("panelEncima = show").substringBefore(",\n")
        listOf("Preparation", "showUrgentPreparation", "showCustomerPicker").forEach {
            assertTrue("$it tapa la cuenta y el disparo agregaría por debajo", condicion.contains(it))
        }
    }

    /** El working dir de los tests es `app/` o la raíz del repo según cómo se invoque Gradle. */
    private fun fuente(archivo: String = "tables/presentation/TableOrderScreen.kt"): String {
        val ruta = "src/main/java/com/avoqado/pos/$archivo"
        return listOf(File(ruta), File("app/$ruta")).first { it.isFile }.readText()
    }
}
