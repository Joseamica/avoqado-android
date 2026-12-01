package com.avoqado.pos.bloqueo

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.escritorio.configuracionDeAndroid
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * Bloqueo de pantalla con PIN (hz:5e806e4b), Codex bloqueo r2: «Cerrar sesión» siempre a la vista, también en una ventana chica de
 * WINDOWS (founder, «A, en reposo»). El teclado y los avisos se desplazan; el botón no.
 */
@OptIn(ExperimentalTestApi::class)
class PantallaDelCandadoChicaTest {
    private val folder = Files.createTempDirectory("pantalla-del-candado-chica")
    private val context = ContextoDeEscritorio(folder)
    @AfterTest fun cleanup() { folder.toFile().deleteRecursively() }

    @Composable private fun escena(content: @Composable () -> Unit) {
        CompositionLocalProvider(
            LocalContext provides context, LocalConfiguration provides configuracionDeAndroid(480.dp, 360.dp, 1f),
            LocalView provides View(context), LocalEsEscritorio provides true,
        ) { AvoqadoTheme(darkTheme = false, content = content) }
    }

    @Test fun `en una ventana chica Cerrar sesion se ve sin desplazarse`() = runComposeUiTest {
        setContent {
            escena {
                Box(Modifier.requiredSize(480.dp, 360.dp)) {
                    PantallaDelCandado(
                        estado = EstadoDelCandado(armado = Armado.ARMADO, tapada = true, nombre = "Ana López"),
                        encabezado = "Pantalla bloqueada · Local",
                        avisoDeSesion = null,
                        onEntrar = {},
                        onCerrarSesion = {},
                        onCerrarAviso = {},
                    )
                }
            }
        }
        onNodeWithText("Cerrar sesión").assertIsDisplayed()
    }
}
