package com.avoqado.pos.kds.data

import com.avoqado.pos.core.data.lan.KdsComanda
import com.avoqado.pos.core.data.lan.TransporteLan
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** El receptor vive fuera del ViewModel (D8): se engancha al transporte con la estación del Tablero y guarda ANTES de acusar. */
class ReceptorDeComandasTest {

    private val transporte = mockk<TransporteLan>(relaxed = true) { every { receptorActivo } returns MutableStateFlow(false) }
    private val store = mockk<KdsTicketsLocalesStore>(relaxed = true)
    private val receptor = ReceptorDeComandas(transporte, store)

    @Test
    fun `activar anuncia la estacion y el manejador guarda y solo entonces devuelve true`() = runTest {
        val manejador = slot<suspend (KdsComanda) -> Boolean>()
        every { transporte.activarReceptor(setOf("st-barra"), capture(manejador)) } returns Unit
        coEvery { store.unir(any(), any()) } returns true

        receptor.activar("v1", "st-barra")

        val comanda = KdsComanda(venueId = "v1", deviceId = "d", sourceKey = "sale:x:st-barra", stationId = "st-barra", orderNumber = "1", orderType = "En tienda", createdAtMillis = 1, items = emptyList())
        assertTrue(manejador.captured(comanda))
        coEvery { store.unir(any(), any()) } returns false
        assertFalse(manejador.captured(comanda))
        verify { transporte.activarReceptor(setOf("st-barra"), any()) }
    }

    @Test
    fun `desactivar apaga el anuncio`() {
        receptor.desactivar()
        verify { transporte.desactivarReceptor() }
    }

    // MARK: - hz:74e85c6b:D2, la comanda que llega tarde: primero el estado de cada producto, luego la comanda, y sólo entonces el acuse

    private val preparacion = mockk<KitchenPreparationRepository>(relaxed = true)
    private fun manejador(): suspend (KdsComanda) -> Boolean {
        val capturado = slot<suspend (KdsComanda) -> Boolean>()
        every { transporte.activarReceptor(any(), capture(capturado)) } returns Unit
        ReceptorDeComandas(transporte, store, preparacion).activar("v1", "s")
        return capturado.captured
    }
    private val enVivo = KdsComanda(venueId = "v1", deviceId = "caja", sourceKey = "round:r:s", stationId = "s", orderNumber = "1",
        orderType = "Mesa 3", createdAtMillis = 1, items = emptyList(), preparationVersion = 1)

    @Test
    fun `una tardia guarda el estado de sus productos antes que la comanda`() = runTest {
        coEvery { store.unir(any(), any()) } returns true
        val tarde = enVivo.copy(haceMillis = 60_000)
        val conciliada = tarde.copy(orderNumber = "conciliada")
        coEvery { preparacion.recibirDeLaCaja(tarde) } returns conciliada
        assertTrue(manejador()(tarde))
        coVerifyOrder { preparacion.recibirDeLaCaja(tarde); store.unir(conciliada, any()) }
    }

    @Test
    fun `si todo se quito de la cuenta se acusa sin crear tarjeta`() = runTest {
        coEvery { preparacion.recibirDeLaCaja(any()) } returns null
        assertTrue(manejador()(enVivo.copy(haceMillis = 60_000)))
        coVerify(exactly = 0) { store.unir(any(), any()) }
    }

    @Test
    fun `P1 si el estado no se pudo guardar no se guarda la comanda ni se acusa`() = runTest {
        coEvery { preparacion.recibirDeLaCaja(any()) } throws IllegalStateException("disco lleno")
        assertFalse(manejador()(enVivo.copy(haceMillis = 60_000)))
        coVerify(exactly = 0) { store.unir(any(), any()) }
    }

    @Test
    fun `una comanda en vivo y una tardia de un solo Listo no tocan el estado por producto`() = runTest {
        coEvery { store.unir(any(), any()) } returns true
        assertTrue(manejador()(enVivo))
        assertTrue(manejador()(enVivo.copy(haceMillis = 60_000, preparationVersion = 0)))
        coVerify(exactly = 0) { preparacion.recibirDeLaCaja(any()) }
    }
}
