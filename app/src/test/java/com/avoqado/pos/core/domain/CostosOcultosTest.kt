package com.avoqado.pos.core.domain

import com.avoqado.pos.auth.data.model.VenueData
import com.avoqado.pos.auth.data.toStoredVenue
import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** hz:e255fb63:D1: la caja sabe que alguien no ve costos por lo que dijo el SERVIDOR, también después sin internet. */
class CostosOcultosTest {
    private val json = Json { ignoreUnknownKeys = true }
    private fun venue(extra: String) =
        json.decodeFromString<VenueData>("""{"id":"v1","name":"Uno","permissions":["inventory:read"],"permisosVigentes":true$extra}""")

    private fun roles(permisos: List<String>) = RoleManager(mockk<SecureStorage>(relaxed = true) { every { venuePermissions } returns permisos })

    @Test fun `al entrar, la marca queda con la sesion y con la sucursal guardada`() {
        val entra = venue(""","costosOcultos":true""")
        assertEquals(listOf("inventory:read", MARCA_COSTOS_OCULTOS), entra.permisosPorGuardar)
        assertEquals(entra.permisosPorGuardar, entra.toStoredVenue().permissions)
        assertTrue(roles(entra.permisosPorGuardar).ocultaCostos)
    }

    /** Un SERVIDOR que aún no los oculta no manda ni la marca ni la casilla: que falte `inventory:view-costs` no esconde nada. */
    @Test fun `sin la marca del SERVIDOR todos siguen viendo costos`() {
        for (extra in listOf("", ""","costosOcultos":false""")) {
            val entra = venue(extra)
            assertEquals(listOf("inventory:read"), entra.permisosPorGuardar)
            assertFalse(roles(entra.permisosPorGuardar).ocultaCostos)
        }
    }

    /** Quien vuelve sin internet se arma con lo guardado, que ya trae la marca y no el campo. */
    @Test fun `lo guardado conserva la marca y no la repite`() {
        val guardada = listOf("inventory:read", MARCA_COSTOS_OCULTOS)
        assertEquals(guardada, guardada.conMarcaDeCostos(null))
        assertEquals(guardada, guardada.conMarcaDeCostos(true))
        assertEquals(listOf("inventory:read"), guardada.conMarcaDeCostos(false))
    }

    @Test fun `la marca no concede ningun permiso`() {
        val r = roles(listOf(MARCA_COSTOS_OCULTOS))
        assertFalse(r.hasVenuePermission("inventory:read"))
        assertFalse(r.hasVenuePermission("inventory:view-costs"))
    }
}
