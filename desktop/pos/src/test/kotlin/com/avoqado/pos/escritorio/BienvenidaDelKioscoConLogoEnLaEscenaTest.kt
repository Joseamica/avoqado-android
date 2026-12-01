package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.kiosk.presentation.LOGO_DE_BIENVENIDA
import com.avoqado.pos.kiosk.presentation.Welcome
import java.awt.image.BufferedImage
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * «Bienvenida» del kiosco enseña el logo del negocio (founder, 1-dic): con logo se dibuja la imagen arriba del texto; sin logo,
 * o si no se pudo cargar, queda el nombre en letras como siempre.
 */
@OptIn(ExperimentalTestApi::class)
class BienvenidaDelKioscoConLogoEnLaEscenaTest {
    private val folder = Files.createTempDirectory("bienvenida-con-logo")
    private val context = ContextoDeEscritorio(folder)
    @AfterTest fun cleanup() { folder.toFile().deleteRecursively() }

    private fun logo(): String {
        val archivo = folder.resolve("logo.png").toFile()
        ImageIO.write(BufferedImage(400, 200, BufferedImage.TYPE_INT_ARGB), "png", archivo)
        return archivo.toURI().toString()
    }

    private fun ComposeUiTest.escena(logoUrl: String?, reintentoMs: Long = 30_000) = setContent {
        CompositionLocalProvider(
            LocalContext provides context,
            LocalConfiguration provides context.resources.configuration,
            LocalView provides View(context),
            LocalDensity provides Density(1f),
        ) {
            AvoqadoTheme(darkTheme = false) {
                Column(Modifier.size(1280.dp, 720.dp)) { Welcome(venueName = "Estudio", logoUrl = logoUrl, reintentoDelLogoMs = reintentoMs) }
            }
        }
    }

    @Test fun `con logo se dibuja la imagen y el nombre y Bienvenida siguen`() = runDesktopComposeUiTest(1280, 720) {
        escena(logo())
        waitUntil(timeoutMillis = 5_000) { altoDelLogo() > 0 }
        assertLogoDeAltoRazonable()
        onNodeWithText("Bienvenida").assertExists()
    }

    @Test fun `sin logo queda el nombre en letras y ninguna imagen`() = runDesktopComposeUiTest(1280, 720) {
        escena(null)
        onNodeWithTag(LOGO_DE_BIENVENIDA).assertDoesNotExist()
        onNodeWithText("ESTUDIO").assertExists()
        onNodeWithText("Bienvenida").assertExists()
    }

    @Test fun `si el logo no se pudo cargar queda el nombre y ningun hueco`() = runDesktopComposeUiTest(1280, 720) {
        // Sin reintento (el reloj de la prueba es virtual: un reintento cada 30 s la dejaría girando para siempre).
        escena(folder.resolve("no-existe.png").toUri().toString(), reintentoMs = Long.MAX_VALUE)
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagCount() == 0 }
        onNodeWithText("ESTUDIO").assertExists()
        onNodeWithTag(LOGO_DE_BIENVENIDA).assertDoesNotExist()
    }

    private fun ComposeUiTest.onAllNodesWithTagCount() =
        onAllNodes(androidx.compose.ui.test.hasTestTag(LOGO_DE_BIENVENIDA)).fetchSemanticsNodes().size

    private fun ComposeUiTest.altoDelLogo() =
        onAllNodes(androidx.compose.ui.test.hasTestTag(LOGO_DE_BIENVENIDA)).fetchSemanticsNodes().firstOrNull()?.size?.height ?: 0

    private fun ComposeUiTest.assertLogoDeAltoRazonable() {
        val alto = altoDelLogo()
        kotlin.test.assertTrue(alto in 1..112, "alto del logo $alto px")
    }
}
