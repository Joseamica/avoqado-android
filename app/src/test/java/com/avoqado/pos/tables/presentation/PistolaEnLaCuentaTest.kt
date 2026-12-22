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

    @Test fun `el aviso de un precio que cambio tampoco frena - llega solo, a media captura`() {
        // hz:nube0000:na04be1d (Codex r2 #1): vive aparte de los demás avisos; sin contarlo, lo escaneado en sus 5 s se perdía sin decir nada.
        val avisos = fuente().substringAfter("avisoPasajero = ", "").substringBefore("),\n")
        assertTrue(avisos, avisos.contains("actionMessage") && avisos.contains("avisoDePrecio"))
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
