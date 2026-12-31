package com.avoqado.pos.auth.data

import com.avoqado.pos.auth.data.model.LoginResponse
import com.avoqado.pos.auth.data.model.ScreenUnlockRequest
import com.avoqado.pos.auth.data.model.ScreenUnlockResponse
import com.avoqado.pos.auth.data.model.SwitchUserRequest
import com.avoqado.pos.auth.data.model.UserData
import com.avoqado.pos.auth.data.model.VenueData
import com.avoqado.pos.bloqueo.RespuestaDelServidor
import com.avoqado.pos.bloqueo.VerificadorDePin
import com.avoqado.pos.bloqueo.VerificadorDePinTest
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.RefrescoExclusivo
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verifyOrder
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

/**
 * Bloqueo de pantalla con PIN (hz:5e806e4b): `screen-unlock` y `switch-user`. Un `SWITCHED` se instala con el MISMO código de
 * «Cambiar usuario» y el verificador de quien entra va en la MISMA escritura que su sesión. Sin respuesta o 5xx ⇒ sin respuesta;
 * cualquier otra respuesta se respeta.
 */
class AuthRepositoryDestapeTest {

    private val apiService = mockk<ApiService>()
    private val secureStorage = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns "venue-1"
        every { instalarSiSigue(any(), any()) } answers { secondArg<() -> Unit>().invoke(); 1L }
        // hz:66afeac5:D6: sucursales y «Vendiendo» esperan al disco; un mock relajado diría que no se guardaron.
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

    private val tokenDeLupita = VerificadorDePinTest.jwt("""{"sub":"staff-lupita","sid":"sid-lupita"}""")
    private val lupita = UserData(
        id = "staff-lupita",
        email = "lupita@x.com",
        firstName = "Lupita",
        venues = listOf(VenueData(id = "venue-1", name = "Local", role = "CASHIER")),
    )

    private fun error(codigo: Int, cuerpo: String = """{"message":"Lo que dijo el servidor"}""") =
        HttpException(Response.error<Any>(codigo, cuerpo.toResponseBody("application/json".toMediaType())))

    @Test fun `P1 UNLOCKED es de la titular y trae la version del PIN`() = runTest {
        coEvery { apiService.screenUnlock("venue-1", ScreenUnlockRequest("1234", true)) } returns
            ScreenUnlockResponse(result = "UNLOCKED", pinVersion = "sv-ana:4")
        assertEquals(RespuestaDelServidor.Abierto("sv-ana:4"), repository.destaparPantalla("1234", puedeRelevo = true))
    }

    @Test fun `P1 SWITCHED se instala como Cambiar usuario con el verificador de quien entra en la misma escritura`() = runTest {
        coEvery { apiService.screenUnlock("venue-1", ScreenUnlockRequest("2468", true)) } returns ScreenUnlockResponse(
            result = "SWITCHED", pinVersion = "sv-lupita:1", accessToken = tokenDeLupita, refreshToken = "r", user = lupita,
        )
        val guardado = slot<VerificadorDePin>()
        every { secureStorage.saveLogin(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), capture(guardado)) } returns true

        assertEquals(RespuestaDelServidor.Entro("Lupita"), repository.destaparPantalla("2468", puedeRelevo = true))
        verifyOrder {
            secureStorage.instalarSiSigue(any(), any())
            secureStorage.saveLogin("staff-lupita", "lupita@x.com", "Lupita", null, "venue-1", "Local", null, "CASHIER", tokenDeLupita, "r", any(), any(), any(), any())
        }
        assertEquals("sid-lupita", guardado.captured.sid)
        assertEquals("sv-lupita:1", guardado.captured.pinVersion)
        assertTrue(guardado.captured.coincide("2468"))
    }

    @Test fun `P1 Cambiar usuario de Mas tambien deja el verificador de quien entra`() = runTest {
        coEvery { apiService.switchUser("venue-1", SwitchUserRequest("2468")) } returns LoginResponse(
            success = true, accessToken = tokenDeLupita, refreshToken = "r", user = lupita, pinVersion = "sv-lupita:1",
        )
        val guardado = slot<VerificadorDePin>()
        every { secureStorage.saveLogin(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), capture(guardado)) } returns true

        assertTrue(repository.switchUser("2468") is SwitchUserResult.Success)
        assertEquals("staff-lupita", guardado.captured.staffId)
    }

    @Test fun `P1 422 es PIN incorrecto y 5xx o sin red es sin respuesta`() = runTest {
        coEvery { apiService.screenUnlock(any(), any()) } throws error(422)
        assertEquals(RespuestaDelServidor.Incorrecto, repository.destaparPantalla("0000", puedeRelevo = false))

        coEvery { apiService.screenUnlock(any(), any()) } throws error(503)
        assertEquals(RespuestaDelServidor.SinRespuesta, repository.destaparPantalla("0000", puedeRelevo = false))

        coEvery { apiService.screenUnlock(any(), any()) } throws IOException("sin red")
        assertEquals(RespuestaDelServidor.SinRespuesta, repository.destaparPantalla("0000", puedeRelevo = false))
    }

    @Test fun `P1 429 y 403 se dicen con su mensaje`() = runTest {
        coEvery { apiService.screenUnlock(any(), any()) } throws error(429, """{"message":"Espera 5 minutos."}""")
        assertEquals(RespuestaDelServidor.Mensaje("Espera 5 minutos."), repository.destaparPantalla("0000", puedeRelevo = true))

        coEvery { apiService.screenUnlock(any(), any()) } throws error(403, """{"message":"Tu puesto no puede usar la caja"}""")
        assertEquals(
            RespuestaDelServidor.Mensaje("Tu puesto no puede usar la caja"),
            repository.destaparPantalla("0000", puedeRelevo = true),
        )
    }
}
