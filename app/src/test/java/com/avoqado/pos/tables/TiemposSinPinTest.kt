package com.avoqado.pos.tables

import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.network.ErrorNotifier
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.kds.data.KitchenPreparationRepository
import com.avoqado.pos.tables.data.ServiceCoursesRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:7f6c365e:D3 (CPAD y WINDOWS, 30-dic): al volver la red, la caja relee sola los tiempos de servicio (D72) con quien esté en la
 * pantalla. A la cocinera, que no ve mesas, le salía «Se necesita autorización · Para ver las mesas» sin haber tocado nada.
 */
class TiemposSinPinTest {
    private val pinesPedidos = mutableListOf<String>()
    private val rutas = mutableListOf<String>()
    private val avisos = ErrorNotifier()

    private val gerente = object : ManagerOverrideCoordinator(mockk(relaxed = true)) {
        override fun awaitToken(permission: String, rafaga: String?, vivo: () -> Boolean): String? {
            pinesPedidos += permission
            return null
        }
    }

    /** El SERVIDOR le niega todo a esta persona, con el PIN de gerente disponible. */
    private val client = OkHttpClient.Builder()
        .addInterceptor(ForbiddenInterceptor(avisos, gerente))
        .addInterceptor { cadena ->
            val ruta = cadena.request().url.encodedPath.substringAfterLast('/').also { rutas += it }
            val permiso = if (ruta == "service-courses") "tables:read" else "orders:read"
            Response.Builder().request(cadena.request()).protocol(Protocol.HTTP_1_1).code(403).message("Forbidden")
                .body("""{"error":"Forbidden","message":"Permission '$permiso' required","required":"$permiso","userRole":"KITCHEN","overridable":true}"""
                    .toResponseBody("application/json".toMediaType()))
                .build()
        }
        .build()

    private val storage = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns "v1"
        every { accessToken } returns "qa"
    }
    private val dao = mockk<CachedPayloadDao>(relaxed = true).also { coEvery { it.get(any()) } returns null }
    private val cocina = KitchenPreparationRepository(storage, client, dao, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
    private val cache = mockk<PayloadCache>(relaxed = true) {
        coEvery { load(ServiceCoursesRepository.TYPE, "v1") } returns PayloadCache.Cached(
            """{"success":true,"data":{"schemaVersion":1,"venueId":"v1","revision":"o:1:v:0","enabled":true,"source":"ORGANIZATION","courses":[{"id":"immediate","label":"Al momento","kind":"IMMEDIATE"},{"id":"drinks","label":"Bebidas","kind":"STANDARD"}]}}""", 1)
    }

    @Test fun `P2 releer los tiempos no le pide el PIN de gerente ni le avisa a quien no ve mesas`() = runBlocking {
        val tiempos = ServiceCoursesRepository(storage, client, cache, cocina)

        tiempos.refresh("v1")

        assertEquals("Las dos salieron de verdad", listOf("capabilities", "service-courses"), rutas)
        assertEquals("Nadie tocó nada: no se le pide PIN a nadie", emptyList<String>(), pinesPedidos)
        assertNull("Ni la ventana «No tienes permiso»", avisos.forbiddenError.value)
        assertEquals("Se queda la última lista guardada", listOf("Al momento", "Bebidas"), tiempos.courses.value.map { it.label })
        assertTrue(tiempos.notice.value!!.contains("última lista guardada"))
    }

    @Test fun `P2 quien abre la pantalla de cocina si puede pedir el PIN de gerente`() = runBlocking {
        cocina.refreshCapabilities("v1")

        assertEquals(listOf("orders:read"), pinesPedidos)
    }
}
