package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.pos.auth.data.model.VenueData
import com.avoqado.pos.auth.presentation.ElegirSucursal
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** hz:23ae0a89:D3 · «¿A qué sucursal vas a entrar?» en WINDOWS: sin dedo, a la última de sesenta se llega con la rueda del ratón. */
@OptIn(ExperimentalTestApi::class)
class ElegirSucursalEnLaEscenaTest {
    private val folder = Files.createTempDirectory("elegir-sucursal")
    private val context = ContextoDeEscritorio(folder)
    @AfterTest fun cleanup() { folder.toFile().deleteRecursively() }

    @Test fun `con sesenta la rueda llega a la ultima y un clic la elige`() = runComposeUiTest {
        val tocadas = mutableListOf<String>()
        setContent {
            CompositionLocalProvider(
                LocalContext provides context, LocalConfiguration provides context.resources.configuration,
                LocalView provides View(context), LocalEsEscritorio provides true,
            ) {
                AvoqadoTheme {
                    Box(Modifier.size(width = 1024.dp, height = 700.dp)) {
                        ElegirSucursal((1..60).map { VenueData(id = "v$it", name = "Sucursal %02d".format(it), role = "OWNER") }, null, null) { tocadas += it }
                    }
                }
            }
        }
        onNodeWithText("Sucursal 60").assertDoesNotExist()
        onNodeWithTag("elegir-sucursal").performMouseInput { moveTo(center); repeat(200) { scroll(5f); advanceEventTime(16) } }
        waitForIdle()
        onNodeWithText("Sucursal 60").performClick()
        assertEquals(listOf("v60"), tocadas)
    }
}
