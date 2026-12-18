package com.avoqado.pos.auth.data

import com.avoqado.pos.auth.data.model.LoginResponse
import com.avoqado.pos.auth.data.model.LoginResult
import com.avoqado.pos.auth.data.model.UserData
import com.avoqado.pos.auth.data.model.VenueData
import com.avoqado.pos.bloqueo.VerificadorDePinTest
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.StoredVenue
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
        val repositorio = repositorio(almacen)

        val resultado = repositorio.loginWithEmail("l@x.com", "x")

        assertTrue("informó éxito con una entrada que no se guardó: $resultado", resultado is LoginResult.Error)
        assertEquals("la caja sigue con la sucursal de quien salió", null, almacen.selloYSucursal().second)
        assertEquals("las peticiones saldrían con la llave de quien salió", null, almacen.selloYAccess().second)
        assertFalse("la caja da por abierta la sesión de quien salió", almacen.isLoggedIn)
    }

    /** Codex r2 #1: las llaves van al final. Un apagón a media entrada deja la caja en «Iniciar sesión», no a Lupita «Vendiendo» como Ana. */
    @Test fun `P1 las llaves de quien entra se guardan despues de Vendiendo y sus sucursales`() = runTest {
        val escrituras = mutableListOf<Map<String, String?>>()
        val (almacen, _) = VerificadorDePinTest.AlmacenDePrueba.nuevo(escrituras)
        assertTrue(repositorio(almacen).loginWithEmail("l@x.com", "x") is LoginResult.Success)
        assertLasLlavesAlFinal(escrituras, "staff-lupita", "venue-2", "token-lupita")
    }

    /** Codex r3 #3: en ANDROID la lista de permisos cambia en memoria y el disco se escribe aparte: la pantalla no espera al `commit`. */
    @Test fun `guardar los permisos no espera al disco`() {
        val (almacen, values) = VerificadorDePinTest.AlmacenDePrueba.nuevo(fallaElCommit = { true })
        values["venueId"] = "venue-1"
        assertTrue(almacen.guardarPermisosDeLaSesionSi(almacen.generacion, "venue-1", listOf("orders:read")))
        assertEquals(listOf("orders:read"), almacen.venuePermissions)
        assertTrue(almacen.listaDePermisosVigente)
    }

    /**
     * hz:b258abec:D1: cada escritura puede fallar por su cuenta (en WINDOWS, un antivirus suelta el archivo entre dos). Lo que llega al
     * disco es la sucursal anterior completa o la nueva completa, nunca la nueva con el rol, los permisos o el PIN de la otra.
     */
    @Test fun `P1 el cambio de sucursal llega al disco de un golpe`() {
        val escrituras = mutableListOf<Map<String, String?>>()
        val (almacen, values) = VerificadorDePinTest.AlmacenDePrueba.nuevo(escrituras)
        values["userId"] = "staff-ana"
        almacen.switchVenue(StoredVenue("v-a", "A", role = "OWNER", permissions = listOf("de-a"), permisosVigentes = true))
        almacen.managerPinOverrideEnabled = true
        val deA = values.toMap()
        escrituras.clear()

        almacen.switchVenue(StoredVenue("v-b", "B", role = "WAITER", permissions = listOf("de-b")))

        val deB = values.toMap()
        assertEquals("v-b", deB["venueId"])
        assertEquals("WAITER", almacen.userRole)
        assertFalse(almacen.managerPinOverrideEnabled)
        assertTrue("quedó a medias: ${escrituras.filter { it != deA && it != deB }}", escrituras.all { it == deA || it == deB })
    }

    private fun repositorio(almacen: SecureStorage) = AuthRepository(
        apiService = mockk<ApiService> {
            coEvery { login(any()) } returns LoginResponse(
                success = true, accessToken = "token-lupita", refreshToken = "r",
                user = UserData(id = "staff-lupita", email = "l@x.com", venues = listOf(VenueData(id = "venue-2", name = "Otra"))),
            )
        },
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
