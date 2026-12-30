package com.avoqado.pos.core.data.local

import android.app.Application
import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:d3f49dab:D1 · «Calendario» es de la sucursal: ni se borra al cerrar sesión ni se le pega a otra. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CalendarioDeLaSucursalTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Before fun abrir() {
        mockkStatic(EncryptedSharedPreferences::class)
        mockkConstructor(MasterKey.Builder::class)
        every { anyConstructed<MasterKey.Builder>().setKeyScheme(any()) } answers { self as MasterKey.Builder }
        every { anyConstructed<MasterKey.Builder>().build() } returns mockk()
        every { EncryptedSharedPreferences.create(any<Context>(), any(), any<MasterKey>(), any(), any()) } answers {
            app.getSharedPreferences(secondArg(), Context.MODE_PRIVATE)
        }
    }

    @After fun limpiar() { unmockkAll() }

    @Test fun `se queda al cerrar sesion y no se le pega a otra sucursal`() {
        val s = SecureStorage(app)
        s.venueId = "spa"
        s.guardarCalendario("spa", true)

        s.clearSession()
        assertFalse("sin sesión no hay sucursal", s.reservationsEnabled)

        // Otra caja encendida, otra persona: la misma sucursal.
        val despues = SecureStorage(app)
        despues.venueId = "spa"
        assertTrue(despues.reservationsEnabled)

        despues.venueId = "tienda"
        assertFalse(despues.reservationsEnabled)
        despues.venueId = "spa"
        assertTrue(despues.reservationsEnabled)
    }

    @Test fun `lo que esta caja ya tenia activado sigue hasta que la sucursal diga otra cosa`() {
        val s = SecureStorage(app)
        s.venueId = "spa"
        app.getSharedPreferences("avoqado_secure_prefs", Context.MODE_PRIVATE).edit().putBoolean("reservationsEnabled", true).commit()
        assertTrue(s.reservationsEnabled)

        s.guardarCalendario("spa", false)
        assertFalse(s.reservationsEnabled)
    }

    @Test fun `lo que contesto una sucursal se guarda en ella aunque la caja ya este en otra`() {
        val s = SecureStorage(app)
        s.venueId = "tienda"
        s.guardarCalendario("spa", true)
        assertFalse(s.reservationsEnabled)
        s.venueId = "spa"
        assertTrue(s.reservationsEnabled)
    }
}
