package com.avoqado.pos.pos.presentation.scanner

import android.app.Application
import android.content.pm.PackageManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** hz:f28a005c:D7: en una caja sin cámara (Sunmi D3) el escáner pedía permiso de cámara y dejaba el fondo en negro. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class EscanerSinCamaraTest {
    @get:Rule val rule = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    private fun abrir(conCamara: Boolean) {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, conCamara)
        rule.setContent { AvoqadoTheme { BarcodeScannerView(onBarcodeScanned = {}, onDismiss = {}) } }
        rule.waitForIdle()
    }

    @Test fun `sin camara abre listo para la pistola, sin permiso y sin ofrecer la camara`() {
        assertFalse(hayCamara(app).also { shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, false) })
        abrir(conCamara = false)
        rule.onNodeWithText("Escanea con pistola o escribe el código").assertIsDisplayed()
        rule.onNodeWithText("Usar cámara").assertDoesNotExist()
        rule.onNodeWithText("Conceder permiso").assertDoesNotExist()
        rule.onNodeWithText("Apunta la cámara al código de barras").assertDoesNotExist()
    }

    @Test fun `con camara sigue pidiendo el permiso como hoy`() {
        abrir(conCamara = true)
        assertTrue(hayCamara(app))
        rule.onNodeWithText("Conceder permiso").assertIsDisplayed()
    }
}
