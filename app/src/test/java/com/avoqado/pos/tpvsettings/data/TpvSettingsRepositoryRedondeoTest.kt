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

    @Test fun `morir despues de cualquier escritura nunca resucita al arrancar sin red un modo que el negocio apago`() = runTest {
        // Codex POS r3 #3: A tenía «Hacia arriba» y el SERVIDOR dice que ya no redondea. Se simula que el proceso muere tras CADA edición
        // de las preferencias y que vuelve sin red: en cuanto alguna copia ya dice «apagado», la siguiente venta de $39.92 no pide $40.00.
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
            val algunaCopiaApagada = prefs[GLOBAL] == "OFF" || prefs["$GLOBAL.venue-a"] == "OFF"
            val reiniciado = Fixture(prefs, disco).apply { failure = IOException("offline") }.repository()
            reiniciado.refreshSettingsForVenue("venue-a")
            if (algunaCopiaApagada) assertEquals("murió tras $n ediciones: $prefs", ModoDeRedondeo.OFF, reiniciado.cashRoundingMode.value)
            else assertEquals("murió antes de guardar nada: sigue lo de antes", ModoDeRedondeo.UP, reiniciado.cashRoundingMode.value)
        }
    }

    /**
     * Las preferencias del aparato como un registro de EDICIONES: cada `edit().apply()` de SharedPreferences (y cada escritura de
     * DataStore) es una entrada atómica. [ediciones] deja simular que el proceso muere después de cualquiera de ellas.
     */
    private class Fixture(val prefs: MutableMap<String, String> = mutableMapOf(), val disco: MutableMap<String, String> = mutableMapOf()) {
        var venue = "venue-a"
        val global: String? get() = prefs[GLOBAL]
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
            every { s.cashRoundingMode } answers { prefs[GLOBAL] }
            every { s.cashRoundingMode = any() } answers {
                val valor = firstArg<String?>()
                editar { p, _ -> if (valor == null) p.remove(GLOBAL) else p[GLOBAL] = valor }
            }
            every { s.guardarModoDeRedondeo(any(), any()) } answers {
                val sucursal = firstArg<String>(); val valor = secondArg<String?>()
                editar { p, _ -> if (valor == null) p.remove(GLOBAL) else p[GLOBAL] = valor; p["$GLOBAL.$sucursal"] = valor ?: "" }
            }
            every { s.modoDeRedondeoDeLaSucursal(any()) } answers { prefs["$GLOBAL.${firstArg<String>()}"] }
            every { s.olvidarModoDeRedondeoDeLaSucursal(any()) } answers {
                val sucursal = firstArg<String>()
                editar { p, _ -> p.remove("$GLOBAL.$sucursal") }
            }
        }

        /** Lo que hace `AuthRepository.switchVenue`: `SecureStorage.switchVenue` borra la llave global y el repositorio suelta su caché. */
        fun cambiarA(otra: String, repo: TpvSettingsRepository) {
            venue = otra
            prefs.remove(GLOBAL)
            repo.clearCache()
            failure = null
        }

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

    private companion object {
        /** La llave global de SecureStorage (`KEY_CASH_ROUNDING_MODE`); la de la sucursal es `<global>.<sucursal>`. */
        const val GLOBAL = "cashRoundingMode"
    }
}
