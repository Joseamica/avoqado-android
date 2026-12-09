package com.avoqado.pos.cashdrawer

import android.content.SharedPreferences
import com.avoqado.pos.cashdrawer.data.AperturaEnNinguna
import com.avoqado.pos.cashdrawer.data.AperturaNoGuardada
import com.avoqado.pos.cashdrawer.data.CajaDelAparato
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.NO_SE_GUARDO_LA_APERTURA
import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections

/**
 * Task 16 (hz:de3ca3e4:D1, Codex r2 #7): abrir la caja escribe la COLA antes que la FILA. Si el disco no guarda la apertura, no se
 * crea la caja local, no se manda nada y la cajera ve «No se pudo guardar la apertura. Intenta de nuevo.». Y M2: con el aparato en
 * «Ninguna» no se abre nada (antes abría la principal en el servidor y aquí no se veía).
 */
class OpenSessionFailStopTest {

    /** Cliente que anota cada petición y contesta «sin red». */
    private class SinRed {
        val pedidas: MutableList<Request> = Collections.synchronizedList(mutableListOf())
        val client: OkHttpClient = mockk {
            every { newCall(any()) } answers {
                val request = firstArg<Request>()
                pedidas += request
                llamadaFalsa().also { call -> every { call.execute() } throws IOException("sin red") }
            }
        }
    }

    private fun repo(dao: FakeCashDrawerDao, st: SecureStorage, red: SinRed) =
        CashDrawerRepository(dao = dao, secureStorage = st, client = red.client, pendingCashSales = sinCobrosEnCola(), conectividad = conectividadDePrueba())

    @Test
    fun `P1 si la cola no se guarda no hay caja local ni peticion y sale el texto exacto`() = runTest {
        val almacen = AlmacenDelCierre()
        // Lo que hace `SecureStorage.setPendingDrawerOpsJson` cuando `commit()` da false dos veces: regresa la memoria y lanza.
        every { almacen.st.setPendingDrawerOpsJson(any(), any()) } throws SecureStorage.NoSeGuardoEnDisco("pendingDrawerOps.$VENUE_ID")
        val dao = FakeCashDrawerDao()
        val red = SinRed()

        val error = runCatching { repo(dao, almacen.st, red).openSession(50_000) }.exceptionOrNull()

        assertTrue("avisa que no se guardó ($error)", error is AperturaNoGuardada)
        assertEquals("No se pudo guardar la apertura. Intenta de nuevo.", error?.message)
        assertEquals(NO_SE_GUARDO_LA_APERTURA, error?.message)
        assertTrue("sin caja local", dao.sessions.isEmpty())
        assertTrue("sin el evento de apertura", dao.events.isEmpty())
        assertTrue("no se mandó ninguna apertura", red.pedidas.none { it.url.encodedPath.endsWith("/open") })
    }

    @Test
    fun `P1 la cola se escribe antes que la fila`() = runTest {
        val almacen = AlmacenDelCierre()
        val dao = FakeCashDrawerDao()
        var filasAlEncolar: Int? = null
        every { almacen.st.setPendingDrawerOpsJson(any(), any()) } answers {
            val valor = secondArg<String?>()
            if (filasAlEncolar == null && valor?.contains("\"OPEN\"") == true) filasAlEncolar = dao.sessions.size
            almacen.cola = valor
        }

        val abierta = repo(dao, almacen.st, SinRed()).openSession(50_000)

        assertEquals("cuando la apertura entró a la cola todavía no había fila", 0, filasAlEncolar)
        assertEquals(abierta.id, dao.sessions.values.single().id)
        assertEquals(abierta.id, almacen.laCola().single { it.kind == "OPEN" }.sessionId)
    }

    @Test
    fun `P1 con el commit en false del disco de verdad la apertura no queda a medias`() = runTest {
        val p = PreferenciasQueFallan(llaveQueFalla = "pendingDrawerOps.v1")
        val st = p.almacen()
        val dao = FakeCashDrawerDao()

        val error = runCatching {
            CashDrawerRepository(dao = dao, secureStorage = st, client = SinRed().client, pendingCashSales = sinCobrosEnCola(),
                conectividad = conectividadDePrueba()).openSession(50_000)
        }.exceptionOrNull()

        assertTrue("avisa que no se guardó ($error)", error is AperturaNoGuardada)
        assertTrue("sin caja local", dao.sessions.isEmpty())
        assertNull("la memoria no se queda con la apertura que el disco no guardó", p.values["pendingDrawerOps.v1"])
    }

    @Test
    fun `M2 en Ninguna no se abre nada`() = runTest {
        val almacen = AlmacenDelCierre()
        val dao = FakeCashDrawerDao()
        val red = SinRed()
        val repo = repo(dao, almacen.st, red).apply { cajaDelAparato = { CajaDelAparato(nombre = "Ninguna", ninguna = true) } }

        val error = runCatching { repo.openSession(50_000) }.exceptionOrNull()

        assertTrue("no abre ($error)", error is AperturaEnNinguna)
        assertTrue(repo.aparatoEnNinguna())
        assertTrue("sin caja local", dao.sessions.isEmpty())
        assertTrue("sin apertura en la cola", almacen.laCola().isEmpty())
        assertTrue("sin peticiones", red.pedidas.none { it.url.encodedPath.endsWith("/open") })
    }

    /**
     * Preferencias que se portan como las de ANDROID: el cambio entra a la memoria aunque `commit()` diga `false`. La llave
     * [llaveQueFalla] nunca se guarda en el disco.
     */
    private class PreferenciasQueFallan(private val llaveQueFalla: String) {
        val values = mutableMapOf<String, String?>("venueId" to "v1", "userId" to "staff-1")

        fun almacen(): SecureStorage {
            val prefs = mockk<SharedPreferences>(relaxed = true)
            every { prefs.getString(any(), any()) } answers { values[firstArg()] ?: secondArg() }
            every { prefs.edit() } answers {
                val changes = mutableMapOf<String, String?>()
                val editor = mockk<SharedPreferences.Editor>(relaxed = true)
                every { editor.putString(any(), any()) } answers { changes[firstArg()] = secondArg(); editor }
                every { editor.remove(any()) } answers { changes[firstArg()] = null; editor }
                every { editor.commit() } answers { values.putAll(changes); llaveQueFalla !in changes }
                every { editor.apply() } answers { values.putAll(changes) }
                editor
            }
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            val s = unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, SecureStorage::class.java) as SecureStorage
            fun field(name: String, value: Any) { SecureStorage::class.java.getDeclaredField(name).apply { isAccessible = true }.set(s, value) }
            field("prefs", prefs); field("plainPrefs", mockk<SharedPreferences>(relaxed = true))
            field("json", kotlinx.serialization.json.Json { ignoreUnknownKeys = true })
            return s
        }
    }
}
