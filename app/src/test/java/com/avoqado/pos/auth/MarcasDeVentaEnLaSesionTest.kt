package com.avoqado.pos.auth

import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.auth.data.SwitchUserResult
import com.avoqado.pos.auth.data.model.LoginResponse
import com.avoqado.pos.auth.data.model.LoginResult
import com.avoqado.pos.auth.data.model.RefreshRequest
import com.avoqado.pos.auth.data.model.RefreshResponse
import com.avoqado.pos.auth.data.model.SwitchUserRequest
import com.avoqado.pos.auth.data.model.UserData
import com.avoqado.pos.auth.data.model.VenueData
import com.avoqado.pos.core.data.local.MarcaDeSucursal
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.StoredVenue
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.RefrescoExclusivo
import com.avoqado.pos.core.data.network.TokenRefreshAuthenticator
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:ddfcd1d0:D5 · CEDIS fase 0: el aparato aprende si cada sucursal vende en TODAS las puertas por donde el SERVIDOR se lo dice
 * (Codex r2 #4 y #5): al entrar (contraseña o Google), en el relevo por PIN, y en las tres renovaciones (la del arranque y
 * «Cambiar sucursal», la automática ante un 401, y la de la huella). Una sesión guardada por una versión anterior lo aprende en
 * su primera renovación, sin volver a entrar.
 */
class MarcasDeVentaEnLaSesionTest {

    private val almacen = MarcaDeSucursal(venueId = "venue-almacen", operationalRole = "CEDIS", salesEnabled = false)
    private val tienda = MarcaDeSucursal(venueId = "venue-tienda", operationalRole = "STORE", salesEnabled = true)

    private val apiService = mockk<ApiService>()
    private val secureStorage = mockk<SecureStorage>(relaxed = true) {
        every { instalarSiSigue(any(), any()) } answers { secondArg<() -> Unit>().invoke(); 1L }
        // hz:66afeac5:D6: el disco guarda la entrada (sesión, sucursales y vendedor esperan al disco; un mock relajado diría que no).
        every { saveLogin(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns true
        every { guardarSucursales(any(), any()) } returns true
        every { venderComoQuienEntra(any(), any(), any()) } returns true
        every { siSigueLaGeneracion(any(), any()) } answers { secondArg<() -> Unit>().invoke(); true }
    }
    private val repository = AuthRepository(
        apiService = apiService,
        secureStorage = secureStorage,
        productsRepository = mockk(relaxed = true),
        discountsRepository = mockk(relaxed = true),
        promotionsRepository = mockk(relaxed = true),
        tpvSettingsRepository = mockk(relaxed = true),
        savedCartsRepository = mockk(relaxed = true),
        inventoryRepository = mockk(relaxed = true),
        transactionRepository = mockk(relaxed = true),
        notificationsRepository = mockk(relaxed = true),
        refrescoExclusivo = RefrescoExclusivo(),
    )

    private fun venue(m: MarcaDeSucursal) =
        VenueData(id = m.venueId, name = m.venueId, role = "MANAGER", operationalRole = m.operationalRole, salesEnabled = m.salesEnabled)

    private fun respuesta(vararg marcas: MarcaDeSucursal) = LoginResponse(
        success = true,
        accessToken = "access",
        refreshToken = "refresh",
        user = UserData(id = "staff-1", email = "a@x.com", venues = marcas.map(::venue)),
    )

    @Test
    fun `al entrar con contrasena guarda la marca de cada una de sus sucursales`() = runTest {
        coEvery { apiService.login(any()) } returns respuesta(tienda, almacen)

        assertTrue(repository.loginWithEmail("a@x.com", "contraseña") is LoginResult.Success)

        verify(exactly = 1) { secureStorage.anotarMarcas(listOf(tienda, almacen)) }
    }

    @Test
    fun `el relevo por PIN guarda la marca de la sucursal donde entra`() = runTest {
        every { secureStorage.venueId } returns "venue-almacen"
        coEvery { apiService.switchUser("venue-almacen", SwitchUserRequest("9335")) } returns respuesta(almacen)

        assertTrue(repository.switchUser("9335") is SwitchUserResult.Success)

        verify(exactly = 1) { secureStorage.anotarMarcas(listOf(almacen)) }
    }

    @Test
    fun `P1 la renovacion del arranque y de Cambiar sucursal guarda las marcas de todas sus sucursales`() = runTest {
        every { secureStorage.venueId } returns "venue-almacen"
        every { secureStorage.refreshSiSigue(any(), "venue-almacen") } returns "refresh-old"
        every { secureStorage.updateTokensSiSigue(any(), any(), any()) } returns true
        coEvery { apiService.refreshToken(RefreshRequest("refresh-old", venueId = "venue-almacen")) } returns
            RefreshResponse(accessToken = "a", refreshToken = "r", marcasDeSucursal = listOf(tienda, almacen))

        assertTrue(repository.repairCurrentVenueBinding())

        verify(exactly = 1) { secureStorage.anotarMarcas(listOf(tienda, almacen)) }
    }

    @Test
    fun `P1 la huella guarda las marcas que trae su renovacion`() = runTest {
        val guardada = StoredVenue(id = "venue-almacen", name = "Almacén")
        every { secureStorage.biometricUserId } returns "staff-1"
        every { secureStorage.restoreBiometricSession(guardada) } returns true
        coEvery { apiService.refreshToken(RefreshRequest("huella-1", sucursalDeLaCaja = guardada.id)) } returns
            RefreshResponse(accessToken = "a", refreshToken = "huella-2", marcasDeSucursal = listOf(almacen))

        assertTrue(repository.entrarConHuella("huella-1", guardada, 9L))

        verify(exactly = 1) { secureStorage.anotarMarcas(listOf(almacen)) }
    }

    // MARK: - La renovación automática (ante un 401)

    private val server = MockWebServer().apply { start() }

    @After fun apagar() = server.shutdown()

    @Test
    fun `P1 la renovacion automatica tambien guarda las marcas`() {
        val storage = mockk<SecureStorage>(relaxed = true)
        every { storage.refreshToken } returns "refresh-viejo"
        every { storage.updateTokensSiSigue(any(), any(), any()) } returns true
        val autenticador = TokenRefreshAuthenticator(storage, RefrescoExclusivo())
        autenticador.refreshBaseUrl = server.url("/").toString().removeSuffix("/")
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"accessToken":"a","refreshToken":"r","marcasDeSucursal":[{"venueId":"venue-almacen","operationalRole":"CEDIS","salesEnabled":false}]}""",
            ),
        )
        val original = Response.Builder()
            .request(Request.Builder().url(server.url("/mobile/venues/v1/orders")).header("Authorization", "Bearer vencido").build())
            .protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized").build()

        autenticador.authenticate(null, original)

        verify(exactly = 1) { storage.anotarMarcas(listOf(almacen)) }
    }
}
