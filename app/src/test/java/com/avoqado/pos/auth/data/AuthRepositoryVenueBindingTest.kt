package com.avoqado.pos.auth.data

import com.avoqado.pos.auth.data.model.RefreshRequest
import com.avoqado.pos.auth.data.model.RefreshResponse
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.StoredVenue
import com.avoqado.pos.dactilar.AlmacenEnMemoria
import com.avoqado.pos.dactilar.LlavesDactilares
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.RefrescoExclusivo
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.notifications.data.NotificationsRepository
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.PromotionsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.transactions.data.TransactionRepository
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthRepositoryVenueBindingTest {

    private val apiService = mockk<ApiService>()
    private val secureStorage = mockk<SecureStorage>(relaxed = true) {
        every { siSigueLaGeneracion(any(), any()) } answers { secondArg<() -> Unit>().invoke(); true }
        every { switchVenue(any()) } returns true
    }
    private val almacenDactilar = AlmacenEnMemoria()
    private val promociones = mockk<PromotionsRepository>(relaxed = true)
    private val sincronizador = mockk<com.avoqado.pos.dactilar.SincronizadorDeHuellas>(relaxed = true)
    private val repository = AuthRepository(
        apiService = apiService,
        secureStorage = secureStorage,
        productsRepository = mockk<ProductsRepository>(relaxed = true),
        discountsRepository = mockk<DiscountsRepository>(relaxed = true),
        promotionsRepository = promociones,
        tpvSettingsRepository = mockk<TpvSettingsRepository>(relaxed = true),
        savedCartsRepository = mockk<SavedCartsRepository>(relaxed = true),
        inventoryRepository = mockk<InventoryRepository>(relaxed = true),
        transactionRepository = mockk<TransactionRepository>(relaxed = true),
        notificationsRepository = mockk<NotificationsRepository>(relaxed = true),
        refrescoExclusivo = RefrescoExclusivo(),
        almacenDactilar = almacenDactilar,
        sincronizadorDeHuellas = sincronizador,
    )

    @Test
    fun `repairCurrentVenueBinding reissues the token for the locally selected venue`() = runTest {
        every { secureStorage.venueId } returns "venue-atole"
        every { secureStorage.refreshSiSigue(any(), "venue-atole") } returns "refresh-old"
        every { secureStorage.updateTokensSiSigue(any(), any(), any()) } returns true
        coEvery {
            apiService.refreshToken(RefreshRequest("refresh-old", venueId = "venue-atole"))
        } returns RefreshResponse(
            accessToken = "access-atole",
            refreshToken = "refresh-atole",
        )

        val repaired = repository.repairCurrentVenueBinding()

        assertTrue(repaired)
        coVerify(exactly = 1) {
            apiService.refreshToken(RefreshRequest("refresh-old", venueId = "venue-atole"))
        }
        verify(exactly = 1) {
            secureStorage.updateTokensSiSigue("refresh-old", "access-atole", "refresh-atole")
        }
    }

    @Test
    fun `si la sesion cambio mientras se ligaba al venue, no se pisa y no cuenta como reparada`() = runTest {
        every { secureStorage.venueId } returns "venue-atole"
        every { secureStorage.refreshSiSigue(any(), "venue-atole") } returns "refresh-old"
        every { secureStorage.updateTokensSiSigue(any(), any(), any()) } returns false
        coEvery {
            apiService.refreshToken(RefreshRequest("refresh-old", venueId = "venue-atole"))
        } returns RefreshResponse(accessToken = "access-atole", refreshToken = "refresh-atole")

        assertFalse(repository.repairCurrentVenueBinding())
        verify(exactly = 0) { secureStorage.updateTokens(any(), any()) }
    }

    @Test
    fun `D4 H3-a si mientras espera turno entra otra persona o cambia la sucursal, no se pide nada`() = runTest {
        // Sesión, sucursal y llave se leen juntas dentro del candado: si ya no son las del inicio, no hay llave.
        every { secureStorage.venueId } returns "venue-atole"
        every { secureStorage.refreshSiSigue(any(), any()) } returns null

        assertFalse(repository.repairCurrentVenueBinding())
        coVerify(exactly = 0) { apiService.refreshToken(any()) }
    }

    @Test
    fun `D4 H3-b si la sucursal cambia con la renovacion en vuelo, se guardan las llaves y se liga a la vigente`() = runTest {
        // Vuelta 1: empieza en V1 y, al guardar, ya es V2. Vuelta 2: todo V2.
        every { secureStorage.generacion } returns 4L
        every { secureStorage.venueId } returnsMany listOf("venue-atole", "venue-otra", "venue-otra", "venue-otra")
        every { secureStorage.refreshSiSigue(4L, "venue-atole") } returns "refresh-old"
        every { secureStorage.refreshSiSigue(4L, "venue-otra") } returns "refresh-v1"
        every { secureStorage.updateTokensSiSigue(any(), any(), any()) } returns true
        coEvery { apiService.refreshToken(RefreshRequest("refresh-old", venueId = "venue-atole")) } returns
            RefreshResponse(accessToken = "access-v1", refreshToken = "refresh-v1")
        coEvery { apiService.refreshToken(RefreshRequest("refresh-v1", venueId = "venue-otra")) } returns
            RefreshResponse(accessToken = "access-v2", refreshToken = "refresh-v2")

        assertTrue(repository.repairCurrentVenueBinding())
        // Las llaves de V1 NO se tiraron (el servidor ya las rotó) y la segunda vuelta ligó la sucursal vigente.
        verify(exactly = 1) { secureStorage.updateTokensSiSigue("refresh-old", "access-v1", "refresh-v1") }
        verify(exactly = 1) { secureStorage.updateTokensSiSigue("refresh-v1", "access-v2", "refresh-v2") }
    }

    @Test
    fun `D4 la segunda vuelta no adopta a quien entro mientras tanto`() = runTest {
        // Codex código r1 #4: la vuelta 1 ve el cambio de sucursal; antes de la 2 entra B. La 2 es de la sesión con que
        // empezó (sello 4): con B ya adentro no hay llave que leer y no se renueva a B.
        every { secureStorage.generacion } returns 4L
        every { secureStorage.venueId } returnsMany listOf("venue-atole", "venue-otra", "venue-otra")
        every { secureStorage.refreshSiSigue(4L, "venue-atole") } returns "refresh-old"
        every { secureStorage.refreshSiSigue(4L, "venue-otra") } returns null // ya es la sesión de B
        every { secureStorage.updateTokensSiSigue(any(), any(), any()) } returns true
        coEvery { apiService.refreshToken(RefreshRequest("refresh-old", venueId = "venue-atole")) } returns
            RefreshResponse(accessToken = "access-v1", refreshToken = "refresh-v1")

        assertFalse(repository.repairCurrentVenueBinding())
        coVerify(exactly = 1) { apiService.refreshToken(any()) }
    }

    @Test
    fun `switchVenue vacía lista y cajita de huellas y el secreto de cada caja se queda`() = runTest {
        // hz:45c542ef:D1: la lista y los PINs son de la sucursal; la activación de la caja vive en el SERVIDOR y no se pierde.
        almacenDactilar.escribir(LlavesDactilares.lista("venue-atole"), "lista")
        almacenDactilar.escribir(LlavesDactilares.pines("venue-atole"), "pines")
        almacenDactilar.escribir(LlavesDactilares.caja("venue-atole"), "secreto")
        every { secureStorage.venueId } returns "venue-otra"
        every { secureStorage.refreshSiSigue(any(), any()) } returns null

        repository.switchVenue(StoredVenue(id = "venue-otra", name = "Sucursal Centro"))

        assertNull(almacenDactilar.leer(LlavesDactilares.lista("venue-atole")))
        assertNull(almacenDactilar.leer(LlavesDactilares.pines("venue-atole")))
        assertEquals("secreto", almacenDactilar.leer(LlavesDactilares.caja("venue-atole")))
        assertEquals("una descarga de la sucursal anterior ya no escribe", 1L, almacenDactilar.epoca())
    }

    @Test
    fun `switchVenue detiene el sondeo de la sucursal anterior antes de vaciar, y vacía fuera del hilo que lo llama`() = runTest {
        // Codex windows r1 #4: un tic de la anterior entre vaciar y arrancar la nueva escribía su lista con la época nueva. Y en ANDROID
        // quien llama es el hilo de pantalla (revisión final, menor 4).
        var epocaAlDetener: Long? = null
        every { sincronizador.detener() } answers { epocaAlDetener = almacenDactilar.epoca() }
        every { secureStorage.venueId } returns "venue-otra"
        every { secureStorage.refreshSiSigue(any(), any()) } returns null

        repository.switchVenue(StoredVenue(id = "venue-otra", name = "Sucursal Centro"))

        assertEquals("se detuvo ANTES de vaciar", 0L, epocaAlDetener)
        assertEquals(1L, almacenDactilar.epoca())
        org.junit.Assert.assertNotSame("se vació en el hilo que llamó", Thread.currentThread(), almacenDactilar.hiloDelVaciado)
    }

    /**
     * Codex 4c r3 #4: si el disco no guarda la sucursal nueva, el cambio no sigue. Nada de B se pide ni se anuncia, y lo de A (huellas,
     * cachés) se queda: el POS sigue en A y el aviso «No se pudo guardar» es lo que ve la cajera.
     */
    @Test
    fun `switchVenue no sigue si el disco no guarda la sucursal nueva`() = runTest {
        every { secureStorage.switchVenue(any()) } returns false
        almacenDactilar.escribir(LlavesDactilares.lista("venue-atole"), "lista")
        var anuncios = 0
        val escucha = launch(UnconfinedTestDispatcher(testScheduler)) {
            repository.venueSwitched.collect { anuncios++ }
        }

        assertFalse(repository.switchVenue(StoredVenue(id = "venue-otra", name = "Sucursal Centro")))

        escucha.cancel()
        assertEquals("anunció un cambio que no pasó", 0, anuncios)
        coVerify(exactly = 0) { promociones.refresh(any()) }
        verify(exactly = 0) { sincronizador.detener() }
        assertEquals("se vació la lista de huellas de la sucursal que sigue", "lista", almacenDactilar.leer(LlavesDactilares.lista("venue-atole")))
    }
}
