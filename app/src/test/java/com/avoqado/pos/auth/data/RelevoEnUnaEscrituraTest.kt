package com.avoqado.pos.auth.data

import com.avoqado.pos.auth.data.model.LoginResponse
import com.avoqado.pos.auth.data.model.SwitchUserRequest
import com.avoqado.pos.auth.data.model.UserData
import com.avoqado.pos.auth.data.model.VenueData
import com.avoqado.pos.bloqueo.VerificadorDePin
import com.avoqado.pos.bloqueo.VerificadorDePinTest
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.RefrescoExclusivo
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Bloqueo de pantalla con PIN (hz:5e806e4b), Codex bloqueo r1 #4: el relevo por PIN guarda la sesión de quien entra y su verificador
 * en UNA escritura. Un corte de corriente deja en disco a quien estaba o a quien entró completa, nunca a quien entró sin su verificador
 * (al reabrir sin internet vería «escribe tu PIN para activarlo» y la caja quedaría sin armar). Si esa escritura falla, el relevo no
 * informa éxito.
 */
class RelevoEnUnaEscrituraTest {

    private val tokenDeAna = VerificadorDePinTest.jwt("""{"sub":"staff-ana","sid":"sid-ana"}""")
    private val tokenDeLupita = VerificadorDePinTest.jwt("""{"sub":"staff-lupita","sid":"sid-lupita"}""")
    private val lupita = UserData(
        id = "staff-lupita",
        email = "lupita@x.com",
        firstName = "Lupita",
        venues = listOf(VenueData(id = "venue-1", name = "Local", role = "CASHIER")),
    )
    private val apiService = mockk<ApiService> {
        coEvery { switchUser("venue-1", SwitchUserRequest("2468")) } returns LoginResponse(
            success = true, accessToken = tokenDeLupita, refreshToken = "r", user = lupita, pinVersion = "sv-lupita:1",
        )
    }

    private lateinit var almacen: com.avoqado.pos.core.data.local.SecureStorage

    private fun repositorio(escrituras: MutableList<Map<String, String?>>, fallaElCommit: () -> Boolean = { false }): AuthRepository {
        val (almacen, values) = VerificadorDePinTest.AlmacenDePrueba.nuevo(escrituras, fallaElCommit)
        this.almacen = almacen
        // Ana tiene la caja, con su verificador.
        values["userId"] = "staff-ana"
        values["venueId"] = "venue-1"
        values["accessToken"] = tokenDeAna
        values["refreshToken"] = "r-ana"
        assertTrue(almacen.guardarVerificadorDePinSi(almacen.generacion, VerificadorDePin.crear("1234", almacen.sesionDelCandado!!, "sv-ana:3", vueltas = 1_000)))
        escrituras.clear()
        return AuthRepository(
            apiService = apiService,
            secureStorage = almacen,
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
    }

    @Test fun `P1 ningun corte de corriente deja a quien entra sin su verificador`() = runTest {
        val escrituras = mutableListOf<Map<String, String?>>()
        assertTrue(repositorio(escrituras).switchUser("2468") is SwitchUserResult.Success)

        val conLupita = escrituras.filter { it["userId"] == "staff-lupita" }
        assertTrue("La sesión de Lupita llegó al disco", conLupita.isNotEmpty())
        conLupita.forEach { disco ->
            assertEquals("Lupita en disco sin su verificador", "staff-lupita", VerificadorDePin.leer(disco["verificadorDePin"])?.staffId)
            assertEquals(tokenDeLupita, disco["accessToken"])
        }
    }

    @Test fun `P1 si la escritura del relevo falla no informa exito`() = runTest {
        var discoLleno = false
        val repositorio = repositorio(mutableListOf(), fallaElCommit = { discoLleno })
        discoLleno = true
        assertTrue(repositorio.switchUser("2468") is SwitchUserResult.Error)
    }

    @Test fun `P1 un 401 de rutina con la llave anterior mientras el relevo viaja no cierra la sesion`() = runTest {
        // QA D1 en la D3: CARLOS escribe su PIN → el SERVIDOR cierra la sesión de MARÍA → una consulta de rutina sale con la llave de
        // MARÍA → 401 → su renovación también 401 → el autenticador iba a cerrar la sesión y el aparato quedaba en «Iniciar sesión».
        val repositorio = repositorio(mutableListOf())
        var cerroLaRutina: Boolean? = null
        coEvery { apiService.switchUser("venue-1", SwitchUserRequest("2468")) } coAnswers {
            cerroLaRutina = almacen.clearSessionSiSigue("r-ana")   // lo que hace el autenticador con el 401 de la renovación
            LoginResponse(success = true, accessToken = tokenDeLupita, refreshToken = "r", user = lupita, pinVersion = "sv-lupita:1")
        }
        assertTrue(repositorio.switchUser("2468") is SwitchUserResult.Success)
        assertEquals("Con el relevo en vuelo no se cierra", false, cerroLaRutina)
        assertEquals("staff-lupita", almacen.userId)
    }
}
