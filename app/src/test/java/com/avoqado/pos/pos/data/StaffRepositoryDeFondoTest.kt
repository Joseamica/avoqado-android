package com.avoqado.pos.pos.data

import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.PasadaConSello
import com.avoqado.pos.core.data.network.SesionCambiada
import com.avoqado.pos.core.data.network.sello
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

/** Codex r1 (19-oct, «Operaciones por revisar»): la lista de nombres de quien revisó es un dato auxiliar; un 403 no
 *  debe sacar el aviso de permisos (header de fondo) y cae a la copia guardada, igual que sin red. */
class StaffRepositoryDeFondoTest {
    private val headers = mutableListOf<String?>()
    private val sellos = mutableListOf<Long?>()
    private fun repo(code: Int, cache: String?): StaffRepository {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            headers.add(chain.request().header(ForbiddenInterceptor.BACKGROUND_HEADER))
            sellos.add(chain.request().sello)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .body("""{"error":"Forbidden","message":"Permission 'teams:read' required"}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val storage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns "FULLTEST-A" }
        val payloads = mockk<PayloadCache>(relaxed = true).also {
            coEvery { it.load("staff", "FULLTEST-A") } returns cache?.let { json -> PayloadCache.Cached(json, 0) }
        }
        return StaffRepository(storage, client, payloads)
    }

    @Test fun de_fondo_manda_el_header_y_un_403_usa_la_copia_guardada() = runTest {
        val r = repo(403, """{"success":true,"data":[{"id":"staff-9","firstName":"Ana","lastName":"López"}]}""")
        assertEquals(listOf("staff-9"), r.getActiveStaff(deFondo = true).getOrThrow().map { it.id })
        assertEquals(listOf("1"), headers)
    }

    @Test fun normal_no_cambia_un_403_sigue_siendo_falla_sin_header() = runTest {
        val r = repo(403, """{"success":true,"data":[{"id":"staff-9","firstName":"Ana"}]}""")
        assertTrue(r.getActiveStaff().isFailure)
        assertEquals(listOf<String?>(null), headers)
    }

    /** hz:7f6c365e:D3 (Codex r4): la misma cajera volvió a entrar en ese instante. No es un corte de red: la copia vieja no da de baja a nadie. */
    @Test fun si_la_sesion_cambio_no_usa_la_copia_guardada() = runTest {
        val storage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns "FULLTEST-A" }
        val copia = mockk<PayloadCache>(relaxed = true).also {
            coEvery { it.load("staff", "FULLTEST-A") } returns PayloadCache.Cached("""{"success":true,"data":[{"id":"staff-9","firstName":"Ana"}]}""", 0)
        }
        val r = StaffRepository(storage, OkHttpClient.Builder().addInterceptor { throw SesionCambiada() }.build(), copia)
        assertTrue(r.getActiveStaff().exceptionOrNull() is SesionCambiada)
    }

    /** hz:7f6c365e:D3: sale con la sesión de quien lo pidió; si entra otra persona en ese instante, su 403 no le abre el PIN a ella. */
    @Test fun lleva_el_sello_de_quien_lo_pidio_y_sin_sello_no_cambia() = runTest {
        val r = repo(200, null)
        withContext(PasadaConSello(7)) { r.getActiveStaff() }
        r.getActiveStaff()
        assertEquals(listOf(7L, null), sellos)
    }
}
