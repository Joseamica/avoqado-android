package com.avoqado.pos.tables.presentation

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
        assertTrue(disparoEntraALaCuenta(escanerAbierto = false, cobroAbierto = false, panelEncima = false, ventanasAbiertas = 0))

    @Test fun `con el cobro preparandose o abierto no entra`() =
        assertFalse(disparoEntraALaCuenta(escanerAbierto = false, cobroAbierto = true, panelEncima = false, ventanasAbiertas = 0))

    @Test fun `el cobro manda aunque el escaner siga abierto`() =
        assertFalse(disparoEntraALaCuenta(escanerAbierto = true, cobroAbierto = true, panelEncima = false, ventanasAbiertas = 0))

    @Test fun `con una ventana encima no entra por debajo`() =
        assertFalse(disparoEntraALaCuenta(escanerAbierto = false, cobroAbierto = false, panelEncima = false, ventanasAbiertas = 1))

    @Test fun `con Servicio y entregas encima no entra`() =
        assertFalse(disparoEntraALaCuenta(escanerAbierto = false, cobroAbierto = false, panelEncima = true, ventanasAbiertas = 0))

    @Test fun `con Escanear abierto entra como antes aunque haya un aviso`() =
        assertTrue(disparoEntraALaCuenta(escanerAbierto = true, cobroAbierto = false, panelEncima = false, ventanasAbiertas = 1))

    @Test fun `la ficha de opciones y el aviso que se quita solo no frenan, como en Cobrar`() {
        assertEquals(0, ventanasQueNoFrenan(fichaAbierta = false, isTablet = true, avisoPasajero = false))
        assertEquals(1, ventanasQueNoFrenan(fichaAbierta = true, isTablet = true, avisoPasajero = false))
        assertEquals(2, ventanasQueNoFrenan(fichaAbierta = true, isTablet = false, avisoPasajero = false))
        assertEquals(1, ventanasQueNoFrenan(fichaAbierta = false, isTablet = true, avisoPasajero = true))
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
    private fun fuente(): String {
        val ruta = "src/main/java/com/avoqado/pos/tables/presentation/TableOrderScreen.kt"
        return listOf(File(ruta), File("app/$ruta")).first { it.isFile }.readText()
    }
}
