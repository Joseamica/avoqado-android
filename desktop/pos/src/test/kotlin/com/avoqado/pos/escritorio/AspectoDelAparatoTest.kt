package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import com.avoqado.escritorio.ContextoDeEscritorio
import java.nio.file.Files
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.LocalEsOscuro
import com.avoqado.pos.designsystem.theme.SurfaceDark
import com.avoqado.pos.designsystem.theme.SurfaceLight
import org.junit.Assert.assertEquals
import org.junit.Test

/** Ajustes › Aspecto: el tema publica si se pinta oscuro, y quien antes leía el sistema lo lee de aquí. */
@OptIn(ExperimentalTestApi::class)
class AspectoDelAparatoTest {
    private val context = ContextoDeEscritorio(Files.createTempDirectory("aspecto"))

    private fun pintado(oscuro: Boolean): Pair<Boolean, Color> {
        var esOscuro: Boolean? = null
        var superficie: Color? = null
        runComposeUiTest {
            setContent {
                CompositionLocalProvider(
                    LocalContext provides context, LocalConfiguration provides context.resources.configuration,
                    LocalView provides View(context),
                ) {
                    AvoqadoTheme(darkTheme = oscuro) {
                        esOscuro = LocalEsOscuro.current
                        superficie = MaterialTheme.colorScheme.surface
                        Text("Hola")
                    }
                }
            }
            waitForIdle()
        }
        return esOscuro!! to superficie!!
    }

    @Test fun `oscuro publica oscuro y pinta la superficie oscura`() = assertEquals(true to SurfaceDark, pintado(true))

    @Test fun `claro publica claro y pinta la superficie clara`() = assertEquals(false to SurfaceLight, pintado(false))
}
