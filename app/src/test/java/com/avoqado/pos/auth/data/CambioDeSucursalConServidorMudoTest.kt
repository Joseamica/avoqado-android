package com.avoqado.pos.auth.data

import com.avoqado.pos.auth.data.model.RefreshResponse
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.StoredVenue
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.RefrescoExclusivo
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.PromotionsRepository
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:fa9f0001:D3 · POS SOLO: con el SERVIDOR mudo, «Cambiando a <sucursal>…» tapaba la caja ~52 s (SAMSUNG, 15-dic). La ventana
 * espera a la red a lo más [AuthRepository.ESPERA_CON_LA_VENTANA_MS]; antes de soltarla ya están el catálogo y los ajustes guardados de
 * la sucursal nueva, y la red sigue por detrás en su orden de siempre (primero el token, luego lo demás).
 */
class CambioDeSucursalConServidorMudoTest {

    private val respuestaDelToken = CompletableDeferred<RefreshResponse>()
    private val apiService = mockk<ApiService> { coEvery { refreshToken(any()) } coAnswers { respuestaDelToken.await() } }
    private var sucursal = "venue-otra"
    private var gen = 0L
    private val secureStorage = mockk<SecureStorage>(relaxed = true) {
        every { switchVenue(any()) } answers { gen++; true }
        every { generacion } answers { gen }
        every { selloYSucursal() } answers { gen to sucursal }
        every { venueId } answers { sucursal }
        every { refreshSiSigue(any(), any()) } returns "refresh-viejo"
        every { updateTokensSiSigue(any(), any(), any()) } returns true
    }
    private val productos = mockk<ProductsRepository>(relaxed = true)
    private val descuentos = mockk<DiscountsRepository>(relaxed = true)
    private val promociones = mockk<PromotionsRepository>(relaxed = true)
    private val ajustes = mockk<TpvSettingsRepository>(relaxed = true) {
        coEvery { refreshSettingsForVenue(any()) } answers { ajustesPedidos++; Unit }
    }
    private val repository = AuthRepository(
        apiService = apiService,
        secureStorage = secureStorage,
        productsRepository = productos,
        discountsRepository = descuentos,
        promotionsRepository = promociones,
        tpvSettingsRepository = ajustes,
        savedCartsRepository = mockk(relaxed = true),
        inventoryRepository = mockk(relaxed = true),
        transactionRepository = mockk(relaxed = true),
        notificationsRepository = mockk(relaxed = true),
        refrescoExclusivo = RefrescoExclusivo(),
    )

    @Test
    fun `con el SERVIDOR mudo la ventana se suelta al tope, con lo guardado ya pintado, y la red sigue por detras`() = runTest {
        repository.alcanceDeLaRed = backgroundScope

        assertTrue(repository.switchVenue(StoredVenue(id = "venue-otra", name = "Sucursal Centro")))

        assertTrue("la ventana esperó ${currentTime} ms", currentTime <= AuthRepository.ESPERA_CON_LA_VENTANA_MS)
        coVerify(exactly = 1) { productos.hidratarDelDisco("venue-otra") }
        coVerify(exactly = 1) { ajustes.hidratarDelDisco("venue-otra") }
        coVerify(exactly = 0) { productos.fetchProducts(any(), any()) }
        assertTrue("la cola de Mesas tiene que poder esperar el token", repository.ligaDeLaSucursal?.isActive == true)

        respuestaDelToken.complete(RefreshResponse(accessToken = "a-nuevo", refreshToken = "r-nuevo"))
        // Ligar el token corre en un hilo de IO de verdad (su candado es de hilo): se le da tiempo real y luego se corre lo que siga.
        hastaQue { ajustesPedidos > 0 }

        assertTrue(repository.ligaDeLaSucursal?.isCompleted == true)
        verify { secureStorage.marcarLigada(1L) } // la liga de ESTE cambio: Mesas ya puede mandar
        coVerifyOrder {
            apiService.refreshToken(any())
            productos.fetchProducts("venue-otra", any())
            descuentos.fetchDiscounts("venue-otra", any())
            promociones.refresh("venue-otra")
            ajustes.refreshSettingsForVenue("venue-otra")
        }
    }

    @Test
    fun `si mientras ligaba el token se eligio otra sucursal, lo de esta ya no se pide`() = runTest {
        repository.alcanceDeLaRed = backgroundScope
        repository.switchVenue(StoredVenue(id = "venue-otra", name = "Sucursal Centro"))

        sucursal = "venue-tercera"
        respuestaDelToken.complete(RefreshResponse(accessToken = "a-nuevo", refreshToken = "r-nuevo"))
        hastaQue { repository.ligaDeLaSucursal?.isCompleted == true }
        repeat(5) { runCurrent() }

        coVerify(exactly = 0) { productos.fetchProducts(any(), any()) }
        coVerify(exactly = 0) { ajustes.refreshSettingsForVenue(any()) }
    }

    /** Dirección A: Centro → Norte → Centro. Lo del primer cambio no se pide aunque la sucursal vuelva a ser la misma. */
    @Test
    fun `si mientras ligaba hubo otro cambio, aunque sea a la misma sucursal, lo del primero ya no se pide`() = runTest {
        repository.alcanceDeLaRed = backgroundScope
        repository.switchVenue(StoredVenue(id = "venue-otra", name = "Sucursal Centro"))

        gen += 2 // a Norte y de regreso a Centro
        respuestaDelToken.complete(RefreshResponse(accessToken = "a-nuevo", refreshToken = "r-nuevo"))
        hastaQue { repository.ligaDeLaSucursal?.isCompleted == true }
        repeat(5) { runCurrent() }

        coVerify(exactly = 0) { productos.fetchProducts(any(), any()) }
        coVerify(exactly = 0) { ajustes.refreshSettingsForVenue(any()) }
    }

    /** En tiempo real: con el SERVIDOR contestando, la ventana se suelta hasta que ya están los ajustes de la nueva, como antes. */
    @Test
    fun `con red normal la ventana espera todo como antes`() = runBlocking {
        respuestaDelToken.complete(RefreshResponse(accessToken = "a-nuevo", refreshToken = "r-nuevo"))

        repository.switchVenue(StoredVenue(id = "venue-otra", name = "Sucursal Centro"))

        coVerify(exactly = 1) { ajustes.refreshSettingsForVenue("venue-otra") }
    }

    private var ajustesPedidos = 0

    private fun kotlinx.coroutines.test.TestScope.hastaQue(listo: () -> Boolean) {
        repeat(200) {
            runCurrent()
            if (listo()) return
            Thread.sleep(10)
        }
        runCurrent()
    }
}
