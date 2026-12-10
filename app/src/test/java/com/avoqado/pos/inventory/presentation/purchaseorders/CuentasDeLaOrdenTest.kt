package com.avoqado.pos.inventory.presentation.purchaseorders

import com.avoqado.pos.inventory.data.CostoSugerido
import com.avoqado.pos.inventory.data.model.PurchaseOrder
import com.avoqado.pos.inventory.data.model.PurchaseOrderItem
import com.avoqado.pos.inventory.data.model.renglonConDecimales
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CuentasDeLaOrdenTest {
    @Test
    fun `la cantidad es entera y positiva`() {
        assertEquals(3, leerCantidad("3"))
        assertEquals(3, leerCantidad(" 3 "))
        assertNull(leerCantidad("1,5"))
        assertNull(leerCantidad("1.5"))
        assertNull(leerCantidad(""))
        assertNull(leerCantidad("0"))
        assertNull(leerCantidad("-2"))
    }

    @Test
    fun `el costo acepta coma y respeta los decimales del articulo`() {
        assertEquals(12.5, leerCosto("12,50", 2)!!, 0.0)
        assertEquals(12.5, leerCosto("12.50", 2)!!, 0.0)
        assertNull(leerCosto("0.004", 2))
        assertEquals(0.004, leerCosto("0.004", 8)!!, 0.0)
        assertNull(leerCosto("0", 8))
        assertNull(leerCosto("", 2))
        assertNull(leerCosto("abc", 2))
        assertNull(leerCosto("0.123456789", 8))
    }

    @Test
    fun `P1 Codex r12 7 - lo pegado en Cantidad o Costo no se recorta en silencio`() {
        // Pegar «1,5» guardaba 15 y «-12.50» guardaba 12.50: el campo borraba la coma o el signo antes de revisar.
        assertEquals("1,5", entradaDeCantidad("1,5"))
        assertEquals("-12.50", entradaDeCosto("-12.50"))
        val sugerencia = CostoSugerido(id = "x", tipo = "PRODUCT", nombre = "Refresco", costo = 12.0, ivaCompra = "IVA_16", comprable = true)
        assertEquals("La cantidad es un número entero mayor que cero", faltaDelRenglon(entradaDeCantidad("1,5"), "10", false, sugerencia))
        assertTrue(faltaDelRenglon("2", entradaDeCosto("-12.50"), false, sugerencia) != null)
    }

    @Test
    fun `P1 Codex r12 7 - una coma de miles en el costo no se lee como decimal`() {
        // «1,500» es mil quinientos en México: leerlo como 1.50 le mandaría al proveedor otro precio (D47: no se adivina).
        assertNull(leerCosto("1,500", 2))
        assertNull(leerCosto("1,500.00", 2))
        assertNull(leerCosto("0,125", 8))
        assertEquals(
            "Para decimales usa punto (1.5); los miles van sin coma (1500)",
            faltaDelRenglon("2", "1,500", false, CostoSugerido(id = "x", tipo = "PRODUCT", nombre = "R", costo = 1.0, ivaCompra = "IVA_16", comprable = true)),
        )
        // «12,50» sí es decimal, como antes.
        assertEquals(12.5, leerCosto("12,5", 2)!!, 0.0)
    }

    @Test
    fun `el estimado suma el IVA solo de lo que lleva 16`() {
        assertEquals(Estimado(110.0, 16.0, 126.0), estimar(listOf(Triple(2.0, 50.0, "IVA_16"), Triple(1.0, 10.0, "EXENTO"))))
        assertEquals(Estimado(0.0, 0.0, 0.0), estimar(emptyList()))
        assertEquals(Estimado(75.0, 0.0, 75.0), estimar(listOf(Triple(6.0, 12.5, "IVA_0"))))
    }

    @Test
    fun `un renglon con fraccion se recibe en el panel`() {
        assertTrue(renglonConDecimales(PurchaseOrderItem(id = "a", orderedQuantity = 2.5)))
        assertTrue(renglonConDecimales(PurchaseOrderItem(id = "a", orderedQuantity = 3.0, receivedQuantity = 0.5)))
        assertFalse(renglonConDecimales(PurchaseOrderItem(id = "a", orderedQuantity = 3.0, receivedQuantity = 1.0)))
    }

    private fun sugerido(comprable: Boolean = true, motivo: String? = null) =
        CostoSugerido(id = "x", tipo = "PRODUCT", nombre = "Refresco", costo = 12.0, ivaCompra = "IVA_16", comprable = comprable, motivo = motivo)

    @Test
    fun `el costo que se ve es el tecleado o, sin tocarlo, el sugerido`() {
        assertEquals("12.5", costoVisible(null, 12.5))
        assertEquals("10", costoVisible("10", 12.5))
        assertEquals("", costoVisible("", 12.5))
        assertEquals("", costoVisible(null, null))
        assertEquals("0.0045", costoVisible(null, 0.0045))
    }

    @Test
    fun `lo que le falta al renglon se dice con su texto`() {
        assertEquals("No encontramos este artículo: quítalo de la orden", faltaDelRenglon("1", "12", false, null))
        assertEquals("Se hace con receta", faltaDelRenglon("1", "12", false, sugerido(comprable = false, motivo = "Se hace con receta")))
        assertEquals("La cantidad es un número entero mayor que cero", faltaDelRenglon("0", "12", false, sugerido()))
        assertEquals("Escribe el costo (hasta 2 decimales)", faltaDelRenglon("1", "", false, sugerido()))
        assertEquals("Escribe el costo (hasta 2 decimales)", faltaDelRenglon("1", "0.004", false, sugerido()))
        assertNull(faltaDelRenglon("1", "0.004", true, sugerido()))
        assertNull(faltaDelRenglon("3", "12,50", false, sugerido()))
    }

    @Test
    fun `lo que falta por recibir en la tablet es entero y un renglon con fraccion no se ofrece`() {
        assertEquals(12, porRecibir(PurchaseOrderItem(id = "a", orderedQuantity = 20.0, receivedQuantity = 8.0)))
        assertEquals(0, porRecibir(PurchaseOrderItem(id = "a", orderedQuantity = 2.5)))
        assertEquals(0, porRecibir(PurchaseOrderItem(id = "a", orderedQuantity = 3.0, receivedQuantity = 0.5)))
        assertEquals(0, porRecibir(PurchaseOrderItem(id = "a", orderedQuantity = 3.0, receivedQuantity = 5.0)))
    }

    @Test
    fun `la cantidad dice en que presentacion se compro`() {
        assertEquals("4 × Costal 25 kg", cantidadConPresentacion(4.0, PurchaseOrderItem(id = "a", presentationName = "Costal 25 kg")))
        assertEquals("2.5", cantidadConPresentacion(2.5, PurchaseOrderItem(id = "a")))
        assertEquals("3", cantidadConPresentacion(3.0, PurchaseOrderItem(id = "a", presentationName = " ")))
    }

    private fun orden(subtotal: Long? = null, iva: Long? = null, total: Long? = null, items: List<PurchaseOrderItem> = emptyList()) =
        PurchaseOrder(id = "po", venueId = "v", supplierName = "P", status = "DRAFT", items = items, createdAt = "", createdByName = "",
            subtotal = subtotal, taxAmount = iva, total = total)

    @Test
    fun `los totales de la orden son los del servidor, en pesos`() {
        assertEquals(Estimado(1100.0, 160.0, 1260.0), totalesDelServidor(orden(110000, 16000, 126000)))
        assertNull(totalesDelServidor(orden(110000, null, 126000)))
        assertNull(totalesDelServidor(orden()))
    }

    @Test
    fun `P2 Codex r8 11 - la comision del servidor sale en su linea y el total cuadra`() {
        val conComision = orden(110000, 16000, 129000).copy(commission = 3000)
        assertEquals(Estimado(1100.0, 160.0, 1290.0, comision = 30.0), totalesDelServidor(conComision))
    }

    @Test
    fun `P2 Codex r8 11 - el precio del renglon lleva hasta 4 decimales como el correo`() {
        assertEquals("$12.50", com.avoqado.pos.inventory.data.model.precioUnitario(12.5))
        assertEquals("$0.1234", com.avoqado.pos.inventory.data.model.precioUnitario(0.1234))
        assertEquals("$1,234.567", com.avoqado.pos.inventory.data.model.precioUnitario(1234.567))
        // Codex r9 #9: con todos sus decimales (hasta 8), igual que el correo al proveedor.
        assertEquals("$0.12345678", com.avoqado.pos.inventory.data.model.precioUnitario(0.12345678))
        assertEquals("$0.00004321", com.avoqado.pos.inventory.data.model.precioUnitario(0.00004321))
    }

    @Test
    fun `la lista ensena el total del servidor y si no lo trae, la suma de los renglones`() {
        assertEquals(1260.0, importeDeLaOrden(orden(110000, 16000, 126000))!!, 0.0)
        val renglon = PurchaseOrderItem(id = "a", orderedQuantity = 2.0, unitCost = 50.0)
        assertEquals(100.0, importeDeLaOrden(orden(items = listOf(renglon)))!!, 0.0)
        assertNull(importeDeLaOrden(orden()))
    }
}
