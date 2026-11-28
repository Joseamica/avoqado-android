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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Codex POS r2 #3 y r4 #2/#3: el modo de redondeo es de la SUCURSAL, en UNA sola llave por sucursal escrita con `commit()`; volver sin
 * red a una conocida restaura el suyo y una sucursal sin llave propia arranca sin redondeo.
 */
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
        assertEquals("al reiniciar sin red en A también", ModoDeRedondeo.UP, f.reiniciarSinRed("venue-a").cashRoundingMode.value)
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

    @Test fun `un Apagado que no llego al disco detiene la app antes de publicarse`() = runTest {
        // Codex POS r4 #2 + R-D: si el disco no confirma, la app se detiene (aquí, [ProcesoDetenido]) y el OFF nunca llega a la memoria
        // del cobro; el `catch (e: Exception)` del refresco no lo atrapa. Al reabrir, el disco dice UP.
        val f = Fixture()
        val repo = f.repository()
        f.body = """{"data":{"cashRoundingMode":"UP"}}"""
        repo.refreshSettingsForVenue("venue-a")

        f.commitFalla = true
        f.body = """{"data":{"cashRoundingMode":"OFF"}}"""
        val murio = runCatching { repo.refreshSettingsForVenue("venue-a") }.exceptionOrNull()
        assertTrue("la app se detuvo: $murio", murio is ProcesoDetenido)

        assertEquals("no quedó en disco: no se usa", ModoDeRedondeo.UP, repo.cashRoundingMode.value)
        assertEquals("y el reinicio dice lo mismo", ModoDeRedondeo.UP, f.reiniciarSinRed("venue-a").cashRoundingMode.value)
    }

    @Test fun `morir despues de cualquier escritura nunca resucita al arrancar sin red un modo que el negocio apago`() = runTest {
        // Codex POS r3 #3: A tenía «Hacia arriba» y el SERVIDOR dice que ya no redondea. Se simula que el proceso muere tras CADA edición
        // de las preferencias y que vuelve sin red: en cuanto la llave de A dice «apagado», la siguiente venta de $39.92 no pide $40.00.
        val f = Fixture()
        val repo = f.repository()
        f.body = """{"data":{"cashRoundingMode":"UP"}}"""
        repo.refreshSettingsForVenue("venue-a")
        val prefsAntes = f.prefs.toMap(); val discoAntes = f.disco.toMap()
        f.ediciones.clear()

        f.body = """{"data":{"cashRoundingMode":"OFF"}}"""
        repo.refreshSettingsForVenue("venue-a")
        assertEquals(ModoDeRedondeo.OFF, repo.cashRoundingMode.value)
        assertTrue("el apagado se guardó", f.ediciones.isNotEmpty())

        for (n in 0..f.ediciones.size) {
            val prefs = prefsAntes.toMutableMap(); val disco = discoAntes.toMutableMap()
            f.ediciones.take(n).forEach { it(prefs, disco) }
            val reiniciado = Fixture(prefs, disco).reiniciarSinRed("venue-a")
            if (prefs[llave("venue-a")] == "OFF") assertEquals("murió tras $n ediciones: $prefs", ModoDeRedondeo.OFF, reiniciado.cashRoundingMode.value)
            else assertEquals("murió antes de guardar nada: sigue lo de antes", ModoDeRedondeo.UP, reiniciado.cashRoundingMode.value)
        }
    }

    @Test fun `cambiar de A con UP a B por primera vez y morir en cualquier punto arranca B sin redondeo`() = runTest {
        // Codex POS r4 #3: el cambio de sucursal ya no borra ninguna copia global; B no tiene llave propia y una llave global vieja
        // (de una versión anterior de esta rama) no se lee.
        val f = Fixture()
        val repo = f.repository()
        f.body = """{"data":{"cashRoundingMode":"UP"}}"""
        repo.refreshSettingsForVenue("venue-a")
        f.prefs[LLAVE_GLOBAL_VIEJA] = "UP"
        val prefsAntes = f.prefs.toMap(); val discoAntes = f.disco.toMap()
        f.ediciones.clear()

        f.cambiarA("venue-b", repo)
        f.failure = IOException("offline")
        repo.refreshSettingsForVenue("venue-b")
        assertNull(repo.cashRoundingMode.value)

        for (n in 0..f.ediciones.size) {
            val prefs = prefsAntes.toMutableMap(); val disco = discoAntes.toMutableMap()
            f.ediciones.take(n).forEach { it(prefs, disco) }
            val reiniciado = Fixture(prefs, disco).apply { venue = "venue-b"; failure = IOException("offline") }.repository()
            assertNull("al arrancar en B tras $n ediciones", reiniciado.cashRoundingMode.value)
            reiniciado.refreshSettingsForVenue("venue-b")
            assertNull("y tras leer su caché sin red", reiniciado.cashRoundingMode.value)
        }
    }

    /**
     * Las preferencias del aparato como un registro de EDICIONES: cada `edit().apply()` de SharedPreferences (y cada escritura de
     * DataStore) es una entrada atómica. [ediciones] deja simular que el proceso muere después de cualquiera de ellas.
     */
    private class Fixture(val prefs: MutableMap<String, String> = mutableMapOf(), val disco: MutableMap<String, String> = mutableMapOf()) {
        var venue = "venue-a"
        /** `commit()` que devuelve false: Android ya cambió su mapa en memoria, pero el disco (lo que ve el reinicio) no. */
        var commitFalla = false
        var body = """{"data":{}}"""
        var failure: IOException? = null
        val ediciones = mutableListOf<(MutableMap<String, String>, MutableMap<String, String>) -> Unit>()
        private fun editar(edicion: (MutableMap<String, String>, MutableMap<String, String>) -> Unit) {
            ediciones += edicion
            edicion(prefs, disco)
        }
        private val storage = mockk<SecureStorage>(relaxed = true).also { s ->
            every { s.accessToken } returns "test-token"
            every { s.venueId } answers { venue }
            every { s.guardarModoDeRedondeo(any(), any()) } answers {
                val sucursal = firstArg<String>(); val valor = secondArg<String?>()
                if (commitFalla) throw ProcesoDetenido()
                editar { p, _ -> p[llave(sucursal)] = valor ?: "" }
            }
            every { s.modoDeRedondeoDeLaSucursal(any()) } answers { prefs[llave(firstArg())] }
            every { s.olvidarModoDeRedondeoDeLaSucursal(any()) } answers {
                val sucursal = firstArg<String>()
                editar { p, _ -> p.remove(llave(sucursal)) }
            }
        }

        /** Lo que hace `AuthRepository.switchVenue`: `SecureStorage.switchVenue` guarda la sucursal y el repositorio suelta su caché. */
        fun cambiarA(otra: String, repo: TpvSettingsRepository) {
            venue = otra
            repo.clearCache()
            failure = null
        }

        /** El proceso muere y vuelve sin red en [sucursal], con lo que hay en disco. */
        suspend fun reiniciarSinRed(sucursal: String): TpvSettingsRepository =
            Fixture(prefs.toMutableMap(), disco.toMutableMap()).apply { venue = sucursal; failure = IOException("offline") }
                .repository().also { it.refreshSettingsForVenue(sucursal) }

        fun repository(): TpvSettingsRepository {
            val preferences = mockk<PreferencesDataStore>(relaxed = true) {
                every { getString(any()) } answers { flowOf(disco[firstArg()]) }
                coEvery { setString(any(), any()) } answers {
                    val llave = firstArg<String>(); val valor = secondArg<String>()
                    editar { _, d -> d[llave] = valor }
                }
                coEvery { removeString(any()) } answers {
                    val llave = firstArg<String>()
                    editar { _, d -> d.remove(llave) }
                }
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

    /** Lo que hace `SecureStorage` cuando el disco no confirma: detener la app. Un `Error`, como el proceso que muere, no una `Exception`. */
    private class ProcesoDetenido : Error()

    private companion object {
        /** La única llave del modo (`SecureStorage.guardarModoDeRedondeo`). */
        fun llave(sucursal: String) = "cash_rounding_mode_$sucursal"
        /** La llave global de versiones anteriores de esta rama: ya no se lee. */
        const val LLAVE_GLOBAL_VIEJA = "cashRoundingMode"
    }
}
