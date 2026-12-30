package com.avoqado.pos.tpvsettings.data

import com.avoqado.pos.core.data.local.PreferencesDataStore
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.customerdisplay.CanonicalDeviceIdProvider
import com.avoqado.pos.customerdisplay.DisplayModeAuthorityGate
import com.avoqado.pos.customerdisplay.DisplayModeJournalState
import com.avoqado.pos.customerdisplay.DisplayModePrefs
import com.avoqado.pos.customerdisplay.DisplayModeRequestJournal
import com.avoqado.pos.customerdisplay.JournalEntry
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class TpvSettingsRepositoryExchangesTest {
    @Test fun `exchangesEnabled defaults to false and keeps the last value when its component failed`() = runTest {
        val fixture = Fixture()
        val repo = fixture.repository()
        assertFalse(repo.exchangesEnabled.value)
        fixture.body = """{"data":{"exchangesEnabled":true}}"""
        repo.refreshSettingsForVenue("venue-a")
        assertTrue(repo.exchangesEnabled.value)
        assertTrue(fixture.stored)
        fixture.body = """{"data":{"exchangesEnabled":false,"componentsStatus":{"promotionsPanel":"failed"}}}"""
        repo.refreshSettingsForVenue("venue-a")
        assertTrue(repo.exchangesEnabled.value)
        assertTrue(fixture.stored)
        fixture.body = """{"data":{"exchangesEnabled":false,"componentsStatus":{"promotionsPanel":"ok"}}}"""
        repo.refreshSettingsForVenue("venue-a")
        assertFalse(repo.exchangesEnabled.value)
        assertFalse(fixture.stored)
    }

    @Test fun `storeCreditAvailable ausente queda nulo, falso y verdadero se guardan, y con el panel caído se conserva`() = runTest {
        val fixture = Fixture()
        val repo = fixture.repository()
        assertNull(repo.storeCreditAvailable.value)
        fixture.body = """{"data":{"storeCreditAvailable":false}}"""
        repo.refreshSettingsForVenue("venue-a")
        assertEquals(false, repo.storeCreditAvailable.value); assertEquals(false, fixture.storedAvailable)
        fixture.body = """{"data":{"storeCreditAvailable":true}}"""
        repo.refreshSettingsForVenue("venue-a")
        assertEquals(true, repo.storeCreditAvailable.value); assertEquals(true, fixture.storedAvailable)
        fixture.body = """{"data":{"storeCreditAvailable":false,"componentsStatus":{"promotionsPanel":"failed"}}}"""
        repo.refreshSettingsForVenue("venue-a")
        assertEquals(true, repo.storeCreditAvailable.value); assertEquals(true, fixture.storedAvailable)
        fixture.failure = IOException("offline")
        repo.refreshSettingsForVenue("venue-a")
        assertEquals(true, repo.storeCreditAvailable.value)
        fixture.failure = null
        fixture.body = """{"data":{}}"""
        repo.refreshSettingsForVenue("venue-a")
        assertNull(repo.storeCreditAvailable.value); assertNull(fixture.storedAvailable)
        fixture.storedAvailable = false
        assertEquals(false, fixture.repository().storeCreditAvailable.value)
        repo.clearCache()
        assertNull(repo.storeCreditAvailable.value); assertNull(fixture.storedAvailable)
    }

    /** hz:d3f49dab:D1 */
    @Test fun `el Calendario lo dice la sucursal, si no lo dice se queda el de la caja, y avisa ya guardado`() = runTest {
        val fixture = Fixture()
        val repo = fixture.repository()
        var avisos = 0
        repo.alGuardarLosAjustes = { avisos++ }
        suspend fun llega(ajustes: String) { fixture.body = """{"data":$ajustes}"""; repo.refreshSettingsForVenue("venue-a") }

        llega("""{"calendarInPos":true}""")
        assertTrue(fixture.calendario); assertEquals(1, avisos)
        llega("""{"calendarInPos":true}""")
        assertEquals("aunque sea igual se guarda en la sucursal", 2, fixture.guardadas)
        // Nadie decidió, un SERVIDOR anterior o una lectura caída: el campo no viaja.
        llega("{}")
        assertTrue(fixture.calendario); assertEquals("el plan pudo cambiar", 3, avisos)
        llega("""{"calendarInPos":false}""")
        assertFalse(fixture.calendario); assertEquals(4, avisos)
        // Sin red se queda lo último.
        fixture.failure = IOException("offline"); fixture.body = """{"data":{"calendarInPos":true}}"""
        repo.refreshSettingsForVenue("venue-a")
        assertFalse(fixture.calendario); assertEquals(4, avisos)
    }

    @Test fun `quien activa las reservas aqui vuelve a preguntar aunque la huella sea la de antes`() = runTest {
        val fixture = Fixture()
        val repo = fixture.repository()
        fixture.body = """{"data":{"calendarInPos":false,"fingerprints":{"settings":"apagado"}}}"""
        repo.refreshSettingsForVenue("venue-a")

        assertTrue(repo.calendarioActivado("venue-a"))
        assertTrue(fixture.calendario)
        // El dueño lo apagó en ese momento: la huella vuelve a ser la misma.
        repo.refreshIfFingerprintChanged("venue-a", "apagado")
        assertFalse(fixture.calendario)

        fixture.venue = "venue-b"
        assertFalse("ya es otra sucursal", repo.calendarioActivado("venue-a"))
        assertFalse(fixture.calendario)
    }

    @Test fun `si el SERVIDOR no pudo leer el Calendario se queda como estaba y vuelve a preguntar`() = runTest {
        val fixture = Fixture()
        val repo = fixture.repository()
        fixture.calendario = true
        fixture.body = """{"data":{"fingerprints":{"settings":"h2"},"componentsStatus":{"calendar":"failed"}}}"""
        repo.refreshSettingsForVenue("venue-a")
        assertTrue(fixture.calendario)

        fixture.body = """{"data":{"calendarInPos":false,"fingerprints":{"settings":"h2"}}}"""
        repo.refreshIfFingerprintChanged("venue-a", "h2")
        assertFalse(fixture.calendario)
    }

    /** Codex código r2 #4: en WINDOWS, si el disco falla, la memoria vuelve a lo de antes y la huella nueva quedaba por recibida. */
    @Test fun `si el Calendario no se pudo guardar en el disco vuelve a preguntar`() = runTest {
        val fixture = Fixture().apply { discoSirve = false }
        val repo = fixture.repository()
        fixture.body = """{"data":{"calendarInPos":false,"fingerprints":{"settings":"h2"}}}"""
        repo.refreshSettingsForVenue("venue-a")
        fixture.discoSirve = true; fixture.calendario = true

        repo.refreshIfFingerprintChanged("venue-a", "h2")
        assertFalse(fixture.calendario); assertEquals(2, fixture.guardadas)
        repo.refreshIfFingerprintChanged("venue-a", "h2")
        assertEquals("ya guardado no se pide otra vez", 2, fixture.guardadas)
    }

    @Test fun `el Calendario de la sucursal anterior no llega a la nueva`() = runTest {
        val fixture = Fixture()
        val repo = fixture.repository()
        var avisos = 0
        repo.alGuardarLosAjustes = { avisos++ }
        fixture.body = """{"data":{"calendarInPos":true}}"""
        fixture.beforeResponse = { fixture.venue = "venue-b" }
        repo.refreshSettingsForVenue("venue-a")
        assertFalse(fixture.calendario); assertEquals(0, avisos)
    }

    @Test fun `missing or null settings disable exchanges on a successful component read`() = runTest {
        val fixture = Fixture()
        val repo = fixture.repository()
        for (missing in listOf("{}", """{"exchangesEnabled":null}""")) {
            fixture.body = """{"data":{"exchangesEnabled":true}}"""
            repo.refreshSettingsForVenue("venue-a")
            assertTrue(repo.exchangesEnabled.value)
            fixture.body = """{"data":$missing}"""
            repo.refreshSettingsForVenue("venue-a")
            assertFalse(repo.exchangesEnabled.value)
            assertFalse(fixture.stored)
        }
        val json = Json { ignoreUnknownKeys = true }
        assertNull(json.decodeFromString<VenueSettingsData>("{}").exchangesEnabled)
        assertNull(json.decodeFromString<VenueSettingsData>("""{"exchangesEnabled":null}""").exchangesEnabled)
    }

    @Test fun `cold offline start restores the stored switch and network failure preserves it`() = runTest {
        val fixture = Fixture()
        fixture.stored = true
        val repo = fixture.repository()
        fixture.failure = IOException("offline")
        repo.refreshSettingsForVenue("venue-a")
        assertTrue(repo.exchangesEnabled.value)
        assertTrue(fixture.stored)
    }

    @Test fun `clearCache clears both memory and storage and invalidates an in-flight response`() = runTest {
        val fixture = Fixture()
        val repo = fixture.repository()
        fixture.body = """{"data":{"exchangesEnabled":true}}"""
        repo.refreshSettingsForVenue("venue-a")
        assertTrue(repo.exchangesEnabled.value)
        fixture.beforeResponse = { repo.clearCache() }
        repo.refreshSettingsForVenue("venue-a")
        assertFalse(repo.exchangesEnabled.value)
        assertFalse(fixture.stored)
        assertFalse(fixture.repository().exchangesEnabled.value)
    }

    @Test fun `a response from a previous venue cannot enable exchanges`() = runTest {
        val fixture = Fixture()
        val repo = fixture.repository()
        fixture.body = """{"data":{"exchangesEnabled":true}}"""
        fixture.beforeResponse = { fixture.venue = "venue-b" }
        repo.refreshSettingsForVenue("venue-a")
        assertFalse(repo.exchangesEnabled.value)
        assertFalse(fixture.stored)
    }

    private class Fixture {
        var venue = "venue-a"
        var stored = false
        var storedAvailable: Boolean? = null
        var calendario = false
        var guardadas = 0
        var discoSirve = true
        var body = """{"data":{}}"""
        var failure: IOException? = null
        var beforeResponse: () -> Unit = {}
        private val storage = mockk<SecureStorage>(relaxed = true).also { s ->
            every { s.accessToken } returns "test-token"
            every { s.venueId } answers { venue }
            every { s.reservationsEnabled } answers { calendario }
            every { s.guardarCalendario("venue-a", any()) } answers { calendario = secondArg(); guardadas++; discoSirve }
            every { s.guardarModoDeRedondeo(any(), any()) } returns true // relajado contesta `false`: la huella nunca se daba por recibida
            every { s.exchangesEnabled } answers { stored }
            every { s.exchangesEnabled = any() } answers { stored = firstArg() }
            every { s.storeCreditAvailable } answers { storedAvailable }
            every { s.storeCreditAvailable = any() } answers { storedAvailable = firstArg() }
        }

        fun repository(): TpvSettingsRepository {
            val preferences = mockk<PreferencesDataStore>(relaxed = true) {
                every { getString(any()) } returns flowOf(null)
                every { getBooleanOrNull(any()) } returns flowOf(null)
            }
            val client = mockk<OkHttpClient> {
                every { newCall(any()) } answers {
                    val request = firstArg<Request>()
                    mockk<Call> {
                        every { execute() } answers {
                            beforeResponse()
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
