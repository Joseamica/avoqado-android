package com.avoqado.pos.settings.ajustes

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme

/** Los textos de las páginas de «Este aparato»: la página y el buscador (`palabras`) leen los mismos. */
internal object TextosDelAparato {
    const val ASPECTO = "Cómo se ve la app en este aparato. La pantalla del cliente no cambia."
    const val NO_SE_GUARDO = "No se pudo guardar en este aparato. Revisa que tenga espacio libre y vuelve a intentarlo."
    const val DERECHA = "Derecha"
    const val IZQUIERDA = "Izquierda"
    const val LADO_DEL_CARRITO = "En Cobrar y en Mesas, de qué lado va la cuenta."
    const val SONAR = "Sonar si no se cobra la tarjeta"
    const val SONAR_DESCRIPCION = "Suena junto con el aviso rojo cuando la terminal no cobra la tarjeta."
    const val ESCANER = "Abrir el escáner con la cámara"
    const val ESCANER_DESCRIPCION = "Apágalo si usas una pistola de códigos: el escáner abre en «Escanea con pistola o escribe " +
        "el código» y la cámara se prende con un toque."
    const val VERSION_INSTALADA = "Versión instalada:"
    const val BUSCAR_EN_PLAY = "Buscar actualización en Google Play"
    const val BUSCAR_EN_STORE = "Buscar actualización en Microsoft Store"
    const val SI_NO_SE_ABRE = "Si no se abre, entra a apps.microsoft.com y busca Avoqado."
    const val NO_SE_ABRIO_PLAY = "No se pudo abrir Google Play en este aparato. Busca Avoqado en la tienda de apps del aparato."
    const val SUNMI = "Esta caja se actualiza desde la tienda de Sunmi."
    const val PRENDIDO = "Prendido"
    const val APAGADO = "Apagado"
}

internal fun prendido(valor: Boolean): String = if (valor) TextosDelAparato.PRENDIDO else TextosDelAparato.APAGADO

/**
 * Dónde se actualiza la app, en orden: la primera que se abre gana. ANDROID: Play y, sin Play, su página web. WINDOWS: sólo
 * la página web de la Store, porque en la PC `startActivity` cae en `Desktop.browse`, que no avisa si falló
 * (`ContextoDeEscritorio.kt`): la liga web siempre abre y su página ofrece «Abrir en Store». Ids de `emailDescargarApp.ts`.
 */
fun ligasDeLaTienda(esEscritorio: Boolean): List<String> =
    if (esEscritorio) listOf("https://apps.microsoft.com/detail/9PCZG05M3PVC")
    else listOf("market://details?id=com.avoqado.pos", "https://play.google.com/store/apps/details?id=com.avoqado.pos")

/**
 * La liga `market://` va directo a Google Play. Sin el paquete, una Samsung pregunta «Abrir con: Google Play Store / Galaxy Store»
 * y en la Galaxy no está Avoqado (visto en la SAMSUNG del laboratorio, 13-dic). Sin Play, `startActivity` falla y sigue la web.
 */
fun intentDeLaTienda(url: String): android.content.Intent =
    android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
        if (url.startsWith("market:")) setPackage("com.android.vending")
    }

/** Las Sunmi no traen Play: su app se reparte por la tienda de Sunmi (`docs/proyectos/actualizador-del-pos.md`). */
fun esSunmi(fabricante: String = Build.MANUFACTURER): Boolean = fabricante.trim().equals("SUNMI", ignoreCase = true)

@Composable
private fun CuerpoDePagina(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(AvoqadoTheme.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
    ) { content() }
}

@Composable
private fun Descripcion(texto: String) =
    Text(texto, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** El cambio regresó porque el aparato no lo guardó (Codex código r5 #3): sin esto el toque parecía ignorado. */
@Composable
private fun AvisoDeNoSeGuardo(mostrar: Boolean) {
    if (mostrar) Text(TextosDelAparato.NO_SE_GUARDO, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
}

/** Una opción de varias, con radios (como los renglones de «Modo»). */
@Composable
fun PaginaDeOpciones(
    descripcion: String,
    opciones: List<String>,
    elegida: Int,
    noSeGuardo: Boolean = false,
    alElegir: (Int) -> Unit,
) = CuerpoDePagina {
    Descripcion(descripcion)
    AvisoDeNoSeGuardo(noSeGuardo)
    opciones.forEachIndexed { i, opcion ->
        Row(
            Modifier.fillMaxWidth().clickable { alElegir(i) }.padding(vertical = AvoqadoTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = i == elegida, onClick = { alElegir(i) })
            Text(opcion, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}

/** Un interruptor con su explicación (como «Fijar Avoqado en pantalla»). */
@Composable
fun PaginaDeInterruptor(
    titulo: String,
    descripcion: String,
    prendido: Boolean,
    noSeGuardo: Boolean = false,
    alCambiar: (Boolean) -> Unit,
) = CuerpoDePagina {
    AvisoDeNoSeGuardo(noSeGuardo)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        // `weight(1f)`: el texto cede y envuelve; el interruptor nunca se aplasta contra el borde.
        Column(Modifier.weight(1f).padding(end = AvoqadoTheme.spacing.md)) {
            Text(titulo, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            Descripcion(descripcion)
        }
        Switch(checked = prendido, onCheckedChange = alCambiar)
    }
}

/** «Actualizar la app»: la versión instalada y el botón a la tienda de este aparato. [abrir] dice si la liga se abrió. */
@Composable
fun PaginaDeActualizar(version: String, esEscritorio: Boolean, esSunmi: Boolean, abrir: (String) -> Boolean) = CuerpoDePagina {
    Text(TextosDelAparato.VERSION_INSTALADA, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(version, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
    Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
    if (esSunmi && !esEscritorio) {
        Descripcion(TextosDelAparato.SUNMI)
    } else {
        // Sin Play ni navegador, las dos ligas fallan: se dice en vez de quedarse callado (Codex código r3 #3).
        var noSeAbrio by remember { mutableStateOf(false) }
        PrimaryButton(
            text = if (esEscritorio) TextosDelAparato.BUSCAR_EN_STORE else TextosDelAparato.BUSCAR_EN_PLAY,
            onClick = { noSeAbrio = ligasDeLaTienda(esEscritorio).firstOrNull(abrir) == null },
            fullWidth = true,
        )
        if (esEscritorio) Descripcion(TextosDelAparato.SI_NO_SE_ABRE)
        else if (noSeAbrio) Descripcion(TextosDelAparato.NO_SE_ABRIO_PLAY)
    }
}
