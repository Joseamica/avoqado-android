package com.avoqado.pos.auth.data

import com.avoqado.pos.auth.data.model.LoginResponse
import com.avoqado.pos.auth.data.model.LoginResult
import com.avoqado.pos.auth.data.model.PaseDeGoogle
import com.avoqado.pos.auth.data.model.RefreshRequest
import com.avoqado.pos.auth.data.model.RefreshResponse
import com.avoqado.pos.auth.data.model.UserData
import com.avoqado.pos.auth.data.model.VenueData
import com.avoqado.pos.core.data.local.MarcaDeSucursal
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.RefrescoExclusivo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

/**
 * hz:23ae0a89:D3 · En un aparato nuevo, quien tiene varias sucursales elige a cuál entrar. Nada se guarda en el aparato hasta que elige,
 * y las dos llaves quedan ligadas a la que eligió aunque se haya perdido la respuesta de un intento anterior.
 */
class AuthRepositoryElegirSucursalTest {

    private val apiService = mockk<ApiService>()
    private val secureStorage = mockk<SecureStorage>(relaxed = true) {
        every { generacion } returns 7L
        every { instalarSiSigue(7L, any()) } answers { secondArg<() -> Unit>().invoke(); 8L }
        every { saveLogin(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns true
        every { guardarSucursales(any(), any()) } returns true
        every { venderComoQuienEntra(any(), any(), any()) } returns true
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

    private fun venue(id: String) = VenueData(id = id, name = "Sucursal $id", role = "ADMIN", salesEnabled = true)
    private fun respuesta(entre: List<String>?) = LoginResponse(
        success = true,
        accessToken = "acc-0",
        refreshToken = "llave-0",
        user = UserData(id = "u1", email = "a@b.com", venues = listOf(venue("centro"), venue("norte"), venue("suspendida"))),
        selectedVenueId = "centro",
        elegirSucursalEntre = entre,
    )

    private suspend fun aMedias(): EntradaPendiente {
        coEvery { apiService.login(any()) } returns respuesta(listOf("centro", "norte"))
        return (repository.loginWithEmail("a@b.com", "x") as LoginResult.EligeSucursal).pendiente
    }

    private fun contesta(llave: String, venueId: String, nueva: String, marcas: List<MarcaDeSucursal> = emptyList()) =
        coEvery { apiService.entrarALaSucursal(RefreshRequest(llave, venueId)) } returns RefreshResponse("acc-$nueva", nueva, marcas)

    private fun guardada(venueId: String, llave: String) = verify(exactly = 1) {
        secureStorage.saveLogin("u1", "a@b.com", any(), any(), venueId, "Sucursal $venueId", any(), any(), "acc-$llave", llave, any(), any(), any())
    }

    private fun http(codigo: Int, cuerpo: String = "") = HttpException(Response.error<Any>(codigo, cuerpo.toResponseBody(null)))

    @Test
    fun `falta elegir - ofrece solo las que mando el SERVIDOR y no guarda nada en el aparato`() = runTest {
        assertEquals(listOf("centro", "norte"), aMedias().sucursales.map { it.id })
        verify(exactly = 0) { secureStorage.instalarSiSigue(any(), any()) }
    }

    @Test
    fun `con Google tambien pregunta`() = runTest {
        coEvery { apiService.loginWithGoogleState(any()) } returns respuesta(listOf("centro", "norte"))
        assertTrue(repository.loginWithGoogle(PaseDeGoogle.Vuelta("s", "v"), 7L) is LoginResult.EligeSucursal)
        verify(exactly = 0) { secureStorage.instalarSiSigue(any(), any()) }
    }

    @Test
    fun `un SERVIDOR que no pregunta - entra directo como siempre`() = runTest {
        coEvery { apiService.login(any()) } returns respuesta(null)
        assertTrue(repository.loginWithEmail("a@b.com", "x") is LoginResult.Success)
        verify(exactly = 1) {
            secureStorage.saveLogin("u1", "a@b.com", any(), any(), "centro", any(), any(), any(), "acc-0", "llave-0", any(), any(), any())
        }
    }

    @Test
    fun `elegir guarda la elegida con sus llaves y con lo ultimo que se sabe de sus ventas`() = runTest {
        val p = aMedias()
        val apagada = MarcaDeSucursal(venueId = "norte", salesEnabled = false)
        contesta("llave-0", "norte", "llave-1", listOf(apagada))

        assertTrue(repository.entrarALaSucursal(p, "norte") is LoginResult.Success)

        guardada("norte", "llave-1")
        coVerify(exactly = 1) { apiService.entrarALaSucursal(any()) }
        verify(exactly = 1) { secureStorage.anotarMarcas(listOf(apagada)) }
        verify(exactly = 1) { secureStorage.anotarMarcas(any()) }
    }

    @Test
    fun `respuesta perdida y toca la misma - basta un intento`() = runTest {
        val p = aMedias()
        coEvery { apiService.entrarALaSucursal(RefreshRequest("llave-0", "norte")) } throws IOException("se perdió")
        val r = repository.entrarALaSucursal(p, "norte") as LoginResult.Error
        assertEquals(AuthRepository.SIN_CONEXION_PARA_LA_SUCURSAL, r.message)
        assertFalse(r.volverAEntrar)

        contesta("llave-0", "norte", "llave-1")
        assertTrue(repository.entrarALaSucursal(p, "norte") is LoginResult.Success)
        guardada("norte", "llave-1")
        coVerify(exactly = 2) { apiService.entrarALaSucursal(any()) }
    }

    @Test
    fun `respuesta perdida y toca OTRA - renueva una vez mas para que la llave no sea de la primera`() = runTest {
        val p = aMedias()
        coEvery { apiService.entrarALaSucursal(RefreshRequest("llave-0", "centro")) } throws IOException("se perdió")
        repository.entrarALaSucursal(p, "centro")

        contesta("llave-0", "norte", "llave-de-centro") // el SERVIDOR repite la llave que ya había emitido para Centro
        contesta("llave-de-centro", "norte", "llave-de-norte")
        assertTrue(repository.entrarALaSucursal(p, "norte") is LoginResult.Success)
        guardada("norte", "llave-de-norte")
    }

    @Test
    fun `se pierden DOS respuestas y regresa a la primera - nunca reusa una llave vieja`() = runTest {
        val p = aMedias()
        coEvery { apiService.entrarALaSucursal(RefreshRequest("llave-0", "centro")) } throws IOException("se perdió")
        repository.entrarALaSucursal(p, "centro")
        contesta("llave-0", "norte", "llave-1")
        coEvery { apiService.entrarALaSucursal(RefreshRequest("llave-1", "norte")) } throws http(504)
        assertTrue(repository.entrarALaSucursal(p, "norte") is LoginResult.Error)
        verify(exactly = 0) { secureStorage.instalarSiSigue(any(), any()) }

        contesta("llave-1", "centro", "llave-de-norte")
        contesta("llave-de-norte", "centro", "llave-de-centro")
        assertTrue(repository.entrarALaSucursal(p, "centro") is LoginResult.Success)
        guardada("centro", "llave-de-centro")
    }

    @Test
    fun `SERVIDOR mudo - deja de esperar a los 15 s y la pregunta sigue`() = runTest {
        val p = aMedias()
        coEvery { apiService.entrarALaSucursal(any()) } coAnswers { awaitCancellation() }
        val r = repository.entrarALaSucursal(p, "norte") as LoginResult.Error
        assertEquals(AuthRepository.SIN_CONEXION_PARA_LA_SUCURSAL, r.message)
        assertTrue("es un aviso en gris, no un error", AuthRepository.esAvisoSinConexion(r.message))
        assertEquals(PLAZO_DEL_PIN_MS, testScheduler.currentTime)
    }

    @Test
    fun `sucursal que ya no puede - dice el texto del SERVIDOR y puede tocar otra`() = runTest {
        val p = aMedias()
        coEvery { apiService.entrarALaSucursal(RefreshRequest("llave-0", "norte")) } throws http(403, """{"message":"Este establecimiento está suspendido."}""")
        val r = repository.entrarALaSucursal(p, "norte") as LoginResult.Error
        assertEquals("Este establecimiento está suspendido.", r.message)
        assertFalse(r.volverAEntrar)
    }

    @Test
    fun `la entrada vencio - vuelve a iniciar sesion`() = runTest {
        val p = aMedias()
        coEvery { apiService.entrarALaSucursal(any()) } throws http(401)
        assertEquals(LoginResult.Error(AuthRepository.ENTRADA_VENCIDA, volverAEntrar = true), repository.entrarALaSucursal(p, "norte"))
    }

    @Test
    fun `si otra persona entro mientras la pregunta estaba abierta, no la saca`() = runTest {
        val p = aMedias()
        contesta("llave-0", "norte", "llave-1")
        // El sello de ahora (8) sí instalaría: si la entrada tomara ése y no el suyo (7), sacaría a la otra persona.
        every { secureStorage.generacion } returns 8L
        every { secureStorage.instalarSiSigue(8L, any()) } answers { secondArg<() -> Unit>().invoke(); 9L }
        every { secureStorage.instalarSiSigue(7L, any()) } returns null
        assertEquals(LoginResult.Error(AuthRepository.OTRA_PERSONA_ENTRO, volverAEntrar = true), repository.entrarALaSucursal(p, "norte"))
        verify(exactly = 0) { secureStorage.saveLogin(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `si no se pudo guardar en el aparato, tambien vuelve a iniciar sesion`() = runTest {
        val p = aMedias()
        contesta("llave-0", "norte", "llave-1")
        every { secureStorage.guardarSucursales(any(), any()) } returns false
        assertEquals(
            LoginResult.Error(AuthRepository.NO_SE_GUARDO_LA_ENTRADA, volverAEntrar = true),
            repository.entrarALaSucursal(p, "norte"),
        )
    }
}
