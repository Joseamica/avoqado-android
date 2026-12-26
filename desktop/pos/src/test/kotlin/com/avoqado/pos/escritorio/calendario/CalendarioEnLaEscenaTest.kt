package com.avoqado.pos.escritorio.calendario

import androidx.compose.material3.DatePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import com.avoqado.pos.designsystem.components.AvoqadoDatePickerDialog
import java.util.Locale
import kotlin.test.Test

/** El calendario de la casa en la escena real de Compose: en español aunque Windows esté en otro idioma. */
@OptIn(ExperimentalTestApi::class, ExperimentalMaterial3Api::class)
class CalendarioEnLaEscenaTest {
    @Composable private fun Calendario() = MaterialTheme {
        AvoqadoDatePickerDialog({}, { Text("Aceptar") }) {
            DatePicker(rememberDatePickerState(initialSelectedDateMillis = 1_792_022_400_000L))   // 2026-10-15T00:00:00Z
        }
    }

    /** Guarda y restaura los TRES valores del locale (general, pantalla, formatos): restaurar sólo el general pisa las categorías. */
    private fun conLocaleRestaurado(bloque: () -> Unit) {
        val general = Locale.getDefault()
        val pantalla = Locale.getDefault(Locale.Category.DISPLAY)
        val formatos = Locale.getDefault(Locale.Category.FORMAT)
        try { bloque() } finally {
            Locale.setDefault(general)
            Locale.setDefault(Locale.Category.DISPLAY, pantalla)
            Locale.setDefault(Locale.Category.FORMAT, formatos)
        }
    }

    @Test fun `con Windows en ingles y formatos de Mexico el calendario dice Seleccionar fecha`() = conLocaleRestaurado {
        Locale.setDefault(
            com.avoqado.pos.escritorio.idiomaDeLaApp(
                pantalla = Locale.forLanguageTag("en-US"),
                formatos = Locale.forLanguageTag("es-MX"),
            ),
        )
        runComposeUiTest {
            setContent { Calendario() }
            onNodeWithText("Seleccionar fecha").assertExists()
            onNodeWithText("Select date").assertDoesNotExist()
        }
    }

    @Test fun `control - sin el arreglo, con locale en-US, el calendario sale en ingles`() = conLocaleRestaurado {
        Locale.setDefault(Locale.forLanguageTag("en-US"))
        runComposeUiTest {
            setContent { Calendario() }
            onNodeWithText("Select date").assertExists()
        }
    }

    // El arreglo del P1 deja FORMAT como lo tiene Windows: el calendario debe seguir en español aunque los formatos sean
    // de otro idioma (Material3 lee Locale.getDefault(), no la categoría FORMAT). Con la pantalla en-US y formatos en-GB.
    @Test fun `con el idioma aplicado y formatos en-GB el calendario sigue en espanol`() = conLocaleRestaurado {
        Locale.setDefault(Locale.forLanguageTag("en-US"))
        Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("en-GB"))
        com.avoqado.pos.escritorio.aplicarIdiomaDeLaApp()
        runComposeUiTest {
            setContent { Calendario() }
            onNodeWithText("Seleccionar fecha").assertExists()
            onAllNodes(hasText("October", substring = true), useUnmergedTree = true).assertCountEquals(0)
        }
    }
}
