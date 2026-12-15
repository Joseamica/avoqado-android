package com.avoqado.pos.auth.data

import com.avoqado.pos.auth.data.model.LoginResponse
import com.avoqado.pos.auth.data.model.LoginResult
import com.avoqado.pos.auth.data.model.UserData
import com.avoqado.pos.auth.data.model.VenueData
import com.avoqado.pos.bloqueo.VerificadorDePinTest
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.RefrescoExclusivo
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:66afeac5:D6 #1: si el disco no guarda la entrada (en WINDOWS la memoria vuelve a lo de antes: la sesión de quien salió), el
 * login no informa éxito y la sesión queda cerrada, como el relevo por PIN. Sin esto la caja abría con la identidad, la sucursal y los
 * permisos de quien salió, y lo cobrado quedaba a su nombre.
 */
class EntradaSinDiscoTest {

    @Test fun `P1 si el disco no guarda la entrada, el login falla y la sesion queda cerrada`() = runTest {
        var discoLleno = false
        val (almacen, values) = VerificadorDePinTest.AlmacenDePrueba.nuevo(fallaElCommit = { discoLleno })
        // Quien salió sigue en memoria: su salida tampoco llegó al disco.
        values["userId"] = "staff-ana"
        values["venueId"] = "venue-1"
        values["accessToken"] = "token-ana"
        discoLleno = true
        val apiService = mockk<ApiService> {
            coEvery { login(any()) } returns LoginResponse(
                success = true, accessToken = "token-lupita", refreshToken = "r",
                user = UserData(id = "staff-lupita", email = "l@x.com", venues = listOf(VenueData(id = "venue-2", name = "Otra"))),
            )
        }
        val repositorio = AuthRepository(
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

        val resultado = repositorio.loginWithEmail("l@x.com", "x")

        assertTrue("informó éxito con una entrada que no se guardó: $resultado", resultado is LoginResult.Error)
        assertEquals("la caja sigue con la sucursal de quien salió", null, almacen.selloYSucursal().second)
        assertEquals("las peticiones saldrían con la llave de quien salió", null, almacen.selloYAccess().second)
        assertFalse("la caja da por abierta la sesión de quien salió", almacen.isLoggedIn)
    }
}
