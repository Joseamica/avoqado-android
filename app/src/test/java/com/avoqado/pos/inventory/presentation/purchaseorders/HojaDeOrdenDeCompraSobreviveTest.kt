package com.avoqado.pos.inventory.presentation.purchaseorders

import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.SaverScope
import com.avoqado.pos.inventory.data.model.Supplier
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * hz:e0204fcf:D12 — salir a Inicio y volver recrea la pantalla; lo capturado en «Nueva orden de compra» debe volver igual.
 * Prueba la ida y vuelta del guardado que usa la hoja (proveedor y artículos).
 */
class HojaDeOrdenDeCompraSobreviveTest {
    private val scope = SaverScope { true }

    private fun <T> idaYVuelta(saver: Saver<T, String>, valor: T): T =
        saver.restore(with(saver) { scope.save(valor) }!!)!!

    @Test
    fun `el proveedor elegido vuelve completo`() {
        val proveedor = Supplier(id = "cprov000000000000000000001", name = "Lácteos Ñuñoa", email = "a@b.mx", leadTimeDays = 3)
        assertEquals(proveedor, idaYVuelta(jsonSaver<Supplier?>(), proveedor))
    }

    @Test
    fun `sin proveedor vuelve sin proveedor`() {
        val saver = jsonSaver<Supplier?>()
        assertEquals(null, saver.restore(with(saver) { scope.save(null) }!!))
    }

    @Test
    fun `los articulos vuelven con su cantidad y en su orden`() {
        val articulos = listOf(
            SelectedPOItem(productId = "cart0000000000000000000001", productName = "Leche entera", quantity = 4),
            SelectedPOItem(productId = "cart0000000000000000000002", productName = "Azúcar", quantity = 1),
        )
        assertEquals(articulos, idaYVuelta(jsonSaver<List<SelectedPOItem>>(), articulos))
    }
}
