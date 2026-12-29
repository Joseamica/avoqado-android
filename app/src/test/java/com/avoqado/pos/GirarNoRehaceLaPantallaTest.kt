package com.avoqado.pos

import android.content.ComponentName
import android.content.pm.ActivityInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Girar la tablet sólo reacomoda la caja: si el manifiesto deja que Android la rehaga, se vuelve a borrar lo que se iba
 * tecleando y se cierra lo que estaba abierto a medio cobro (hz:254955fc:D1).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GirarNoRehaceLaPantallaTest {
    @Test
    fun `la caja atiende el giro sin rehacerse`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val caja = app.packageManager.getActivityInfo(ComponentName(app.packageName, MainActivity::class.java.name), 0)
        val giro = ActivityInfo.CONFIG_ORIENTATION or ActivityInfo.CONFIG_SCREEN_SIZE or
            ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE or ActivityInfo.CONFIG_SCREEN_LAYOUT
        assertEquals(giro, caja.configChanges and giro)
    }
}
