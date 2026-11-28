package com.avoqado.pos.tpvsettings.data

import com.avoqado.pos.core.data.local.PreferencesDataStore
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.customerdisplay.CanonicalDeviceIdProvider
import com.avoqado.pos.customerdisplay.DisplayModeAuthorityGate
import com.avoqado.pos.customerdisplay.DisplayModeJournalState
import com.avoqado.pos.customerdisplay.DisplayModePrefs
import com.avoqado.pos.customerdisplay.DisplayModeRequestJournal
import com.avoqado.pos.customerdisplay.JournalEntry
import com.avoqado.pos.payment.domain.ModoDeRedondeo
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

/** Codex POS r2 #3: el modo de redondeo es de la SUCURSAL; volver sin red a una conocida restaura el suyo. */
class TpvSettingsRepositoryRedondeoTest {
    @Test fun `A con UP, cambiar a B, volver a A sin red restaura UP`() = runTest {
        val f = Fixture()
        val repo = f.repository()
        f.body = """{"data":{"cashRoundingMode":"UP"}}"""
        repo.refreshSettingsForVenue("venue-a")
        assertEquals(ModoDeRedondeo.UP, repo.cashRoundingMode.value)

        f.cambiarA("venue-b", repo)
        f.body = """{"data":{}}"""
        repo.refreshSettingsForVenue("venue-b")
        assertNull("B no redondea", repo.cashRoundingMode.value)

        f.cambiarA("venue-a", repo)
        f.failure = IOException("offline")
        repo.refreshSettingsForVenue("venue-a")
        assertEquals(ModoDeRedondeo.UP, repo.cashRoundingMode.value)
        assertEquals("la llave global vuelve a ser la de la sucursal activa", "UP", f.global)
    }

    @Test fun `B sin modo guardado se queda sin redondeo aunque A tenga UP`() = runTest {
        val f = Fixture()
        val repo = f.repository()
        f.body = """{"data":{"cashRoundingMode":"UP"}}"""
        repo.refreshSettingsForVenue("venue-a")
        f.cambiarA("venue-b", repo)
        f.failure = IOException("offline")
        repo.refreshSettingsForVenue("venue-b")
        assertNull(repo.cashRoundingMode.value)
    }

    private class Fixture {
        var venue = "venue-a"
        var global: String? = null
        var body = """{"data":{}}"""
        var failure: IOException? = null
        val disco = mutableMapOf<String, String>()
        private val storage = mockk<SecureStorage>(relaxed = true).also { s ->
            every { s.accessToken } returns "test-token"
            every { s.venueId } answers { venue }
            every { s.cashRoundingMode } answers { global }
            every { s.cashRoundingMode = any() } answers { global = firstArg() }
        }

        /** Lo que hace `AuthRepository.switchVenue`: `SecureStorage.switchVenue` borra la llave global y el repositorio suelta su caché. */
        fun cambiarA(otra: String, repo: TpvSettingsRepository) {
            venue = otra
            global = null
            repo.clearCache()
            failure = null
        }

        fun repository(): TpvSettingsRepository {
            val preferences = mockk<PreferencesDataStore>(relaxed = true) {
                every { getString(any()) } answers { flowOf(disco[firstArg()]) }
                coEvery { setString(any(), any()) } answers { disco[firstArg()] = secondArg() }
                coEvery { removeString(any()) } answers { disco.remove(firstArg<String>()); Unit }
                every { getBooleanOrNull(any()) } returns flowOf(null)
            }
            val client = mockk<OkHttpClient> {
                every { newCall(any()) } answers {
                    val request = firstArg<Request>()
                    mockk<Call> {
                        every { execute() } answers {
                            failure?.let { throw it }
                            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                                .body(body.toResponseBody("application/json".toMediaType())).build()
                        }
                    }
                }
            }
            return TpvSettingsRepository(
                secureStorage = storage,
                client = client,
                preferencesDataStore = preferences,
                displayModePrefs = mockk<DisplayModePrefs>(relaxed = true) {
                    every { inverted } returns MutableStateFlow(false)
                    every { dirty } returns MutableStateFlow(false)
                    every { generation } returns MutableStateFlow(0L)
                },
                displayModeJournal = object : DisplayModeRequestJournal {
                    override fun readState(venueId: String, deviceId: String) = DisplayModeJournalState.Empty
                    override fun save(entry: JournalEntry) = Unit
                    override fun clear(venueId: String, deviceId: String, requestId: String) = Unit
                },
                deviceIdProvider = CanonicalDeviceIdProvider { "device-test" },
                displayModeAuthorityGate = DisplayModeAuthorityGate(),
            )
        }
    }
}
