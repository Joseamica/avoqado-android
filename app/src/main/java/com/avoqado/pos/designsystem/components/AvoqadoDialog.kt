package com.avoqado.pos.designsystem.components

import android.view.View
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.onFocusedBoundsChanged
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import kotlin.math.roundToInt
import kotlinx.coroutines.ensureActive

/**
 * Standard Avoqado dialog:
 * - X close button top-right (replaces Material3's implicit Cancel)
 * - Title + optional description
 * - Content slot
 * - Single full-width pill action button
 *
 * Prefer this over Material3 [androidx.compose.material3.AlertDialog] — it enforces
 * brand consistency across the app.
 *
 * @param enLaVentana para oír (o tragarse) los toques de la ventana entera: la tarjeta con su ✕ y lo de afuera.
 */
@Composable
fun AvoqadoDialog(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    dismissOnClickOutside: Boolean = true,
    actionButton: (@Composable () -> Unit)? = null,
    centerTitle: Boolean = false,
    enLaVentana: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    BarreraDeAtajos()
    // hz:d5513640:D3: Android 9 y 10 (N86 y PAX) no le avisan del teclado a una ventana flotante; a la pantalla de atrás, sí (visto en la N86).
    // Y si ésta se abre desde otra ventana (el recibo de una cuenta), la de atrás tampoco se entera: se le pregunta a la principal.
    val principal = LocalPantallaPrincipal.current
    val tecladoAtras = (principal?.teclado ?: WindowInsets.ime).getBottom(LocalDensity.current)
    val pantallaDeAtras = principal?.vista ?: LocalView.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = dismissOnClickOutside,
            usePlatformDefaultWidth = false,
        ),
    ) {
        ImmersiveWindow()
        // hz:d5513640:D3: en un teléfono el teclado tapaba «Agregar». Una ventana del tamaño de la tarjeta no sabe cuánto le tapa el
        // teclado (cada versión de Android la mueve distinto); a pantalla completa sí, y la tarjeta se acomoda en lo que queda libre.
        // En WINDOWS no hay teclado de Android: la ventana se queda como estaba.
        val enEscritorio = LocalEsEscritorio.current
        // En WINDOWS sólo si alguien oye la ventana ([enLaVentana]): al tamaño de la tarjeta, un clic afuera la cerraba sin pasar por él (hz:0e9fdf20:D22).
        val aPantallaCompleta = !enEscritorio || enLaVentana !== Modifier
        val ventana = LocalView.current
        // El teclado de atrás se mide desde la orilla de la pantalla y este contenido no siempre acaba ahí: puede quedar arriba (las barras del
        // sistema) o pasarse (SAMSUNG con Android 16: 20 px, y la tarjeta quedaba esos 20 px debajo del teclado).
        var libreAbajo by remember { mutableIntStateOf(0) }
        val tapado = maxOf(WindowInsets.ime.getBottom(LocalDensity.current), if (tecladoAtras > 0) tecladoAtras - libreAbajo else 0)
        Box(
            modifier = if (!aPantallaCompleta) Modifier else if (enEscritorio) enLaVentana.fillMaxSize() else enLaVentana.fillMaxSize().onGloballyPositioned {
                val atras = pantallaDeAtras.rootView
                libreAbajo = arribaEnLaPantalla(atras) + atras.height - arribaEnLaPantalla(ventana) - (it.positionInRoot().y.roundToInt() + it.size.height)
            },
            contentAlignment = Alignment.Center,
        ) {
            if (aPantallaCompleta) {
                val cerrar by rememberUpdatedState(onDismiss)
                // Detrás de la tarjeta, no alrededor: así tocar la tarjeta no cuenta como tocar fuera.
                Box(
                    Modifier.matchParentSize().pointerInput(dismissOnClickOutside) {
                        if (dismissOnClickOutside) detectTapGestures { cerrar() }
                    },
                )
            }
            Box(
                Modifier.padding(bottom = with(LocalDensity.current) { tapado.toDp() })
                    .pointerInput(Unit) {}, // el margen junto a la tarjeta es suyo: tocarlo con el pulgar no cierra ni borra lo escrito
                contentAlignment = Alignment.Center,
            ) {
                AvoqadoDialogCard(title, onDismiss, modifier, description, actionButton, centerTitle, conTeclado = tapado > 0, content = content)
            }
        }
    }
}

/** La pantalla que está detrás de todas las ventanas, con su dato del teclado. La pone MainActivity; en WINDOWS no hay (null). */
data class PantallaPrincipal(val teclado: WindowInsets, val vista: View)

val LocalPantallaPrincipal = staticCompositionLocalOf<PantallaPrincipal?> { null }

private fun arribaEnLaPantalla(vista: View): Int = IntArray(2).also(vista::getLocationOnScreen)[1]

/** La tarjeta de [AvoqadoDialog] sin su ventana: para la pantalla que ya abrió la suya (el cobro de una cuenta). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AvoqadoDialogCard(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    actionButton: (@Composable () -> Unit)? = null,
    centerTitle: Boolean = false,
    conTeclado: Boolean = WindowInsets.ime.getBottom(LocalDensity.current) > 0,
    content: @Composable () -> Unit,
) {
    val techo = (LocalConfiguration.current.screenHeightDp * 0.85f).dp
    Surface(
        modifier = modifier
            .widthIn(min = 280.dp, max = 480.dp)
            .padding(horizontal = AvoqadoTheme.spacing.xl)
            .anilloDeFoco(),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.xl),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier
                // Techo de altura: sin esto el diálogo crece con el contenido
                // hasta salirse de la pantalla.
                .heightIn(max = techo)
                .padding(
                    start = AvoqadoTheme.spacing.xl,
                    end = AvoqadoTheme.spacing.sm,
                    top = AvoqadoTheme.spacing.sm,
                    bottom = AvoqadoTheme.spacing.xl,
                ),
        ) {
            // hz:d5513640:D3: con el teclado puesto queda poco alto (~240 dp en la D3 acostada). El botón se queda a la vista y lo demás,
            // con todo y título, se desliza hasta el campo que se está escribiendo. Sin teclado, nada cambia.
            val desplazamiento = rememberScrollState()
            // Al salir el teclado, el campo donde se escribe se trae a la vista: Android 9 y 10 lo avisan de golpe y Compose no lo seguía solo.
            val aLaVista = remember { BringIntoViewRequester() }
            var contenido by remember { mutableStateOf<LayoutCoordinates?>(null) }
            var campo by remember { mutableStateOf<LayoutCoordinates?>(null) }
            val orillaDelCampo = with(LocalDensity.current) { 14.dp.toPx() } // el campo mide sólo su texto; ésta es su píldora
            var altoLibre by remember { mutableIntStateOf(0) }
            LaunchedEffect(conTeclado, campo, altoLibre) { // el teclado sube en varios cuadros: se acomoda hasta el último
                if (!conTeclado) return@LaunchedEffect
                withFrameNanos {} // ya medido con el alto que dejó el teclado
                ensureActive() // si en este mismo cuadro llegó otro alto, manda ése: Compose truena con una petición ya cancelada
                val dentroDe = contenido?.takeIf { it.isAttached } ?: return@LaunchedEffect
                val escribiendo = campo?.takeIf { it.isAttached } ?: return@LaunchedEffect
                val lugar = dentroDe.localBoundingBoxOf(escribiendo, clipBounds = false)
                aLaVista.bringIntoView(lugar.copy(top = lugar.top - orillaDelCampo, bottom = lugar.bottom + orillaDelCampo))
            }
            // 🔴 El deslizamiento está SIEMPRE puesto y sólo se activa con el teclado. Ponerlo al salir el teclado metía un nodo de foco encima
            // del campo que ya lo tenía: lo tecleado se perdía y el siguiente toque cerraba la app («ActiveParent with no focused child»,
            // SAMSUNG, 23-dic). Por eso el contenido se mide con tope: sin teclado, el lugar que hay; con teclado, el de la tarjeta entera.
            val techoPx = with(LocalDensity.current) { techo.roundToPx() }
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .onFocusedBoundsChanged { campo = it }
                    .layout { medible, limites ->
                        altoLibre = limites.maxHeight
                        medible.measure(limites).run { layout(width, height) { place(0, 0) } }
                    }
                    .verticalScroll(desplazamiento, enabled = conTeclado)
                    .bringIntoViewRequester(aLaVista)
                    .onPlaced { contenido = it }
                    .layout { medible, limites ->
                        medible.measure(limites.copy(maxHeight = if (conTeclado) techoPx else altoLibre)).run { layout(width, height) { place(0, 0) } }
                    },
            ) {
                // Header: title + X
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .padding(end = if (centerTitle) AvoqadoTheme.spacing.md else 0.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Reserve the same space as the close control so the title
                    // stays centered in the dialog, including when it wraps.
                    if (centerTitle) Spacer(Modifier.size(36.dp))
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = if (centerTitle) TextAlign.Center else TextAlign.Start,
                        modifier = Modifier
                            .weight(1f)
                            .padding(vertical = AvoqadoTheme.spacing.md),
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Cerrar",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                if (description != null) {
                    Text(
                        text = description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(
                            end = AvoqadoTheme.spacing.md,
                            bottom = AvoqadoTheme.spacing.md,
                        ),
                    )
                }

                // 🔴 El contenido cede espacio ANTES que la acción. Con una lista
                // larga (Separar en otra cuenta, Fusionar, Menús…) el botón
                // primario se salía por abajo y NO había forma de confirmar: se
                // podían marcar artículos y no separar nada. `fill = false` deja
                // que un diálogo corto siga siendo corto.
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .padding(end = AvoqadoTheme.spacing.md),
                ) {
                    content()
                }
            }

            if (actionButton != null) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
                Box(modifier = Modifier.padding(end = AvoqadoTheme.spacing.md)) {
                    actionButton()
                }
            }
        }
    }
}

/**
 * Pill-shaped single-line text field for dialogs and forms.
 * Matches the brand standard: 48dp height, rounded background, inline placeholder.
 *
 * 🔴 Nunca uses `OutlinedTextField` crudo de Material3 en su lugar. Su etiqueta
 * flotante se monta sobre el borde y, dentro de una hoja apretada, se ve
 * CORTADA y con dos contornos encimados — medido en la D3 el 2026-08-17 en el
 * campo "Importe" del reembolso. Aquí no hay etiqueta flotante a propósito: la
 * etiqueta va de placeholder dentro de la píldora, o como texto encima.
 *
 * @param readOnly el valor no se teclea: lo elige otra cosa (un menú, un
 *   selector). El campo SÍ se pinta como campo, pero el teclado no sale. Quien
 *   lo use suele poner encima un `Box` transparente con el `clickable`.
 * @param leading contenido fijo al inicio — el "$" de un importe, un ícono.
 * @param trailing contenido fijo al final — el chevron de un desplegable.
 */
@Composable
fun AvoqadoPillTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    imeAction: ImeAction = ImeAction.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    /** hz:9520ac8a:D2: mayúsculas desde el TECLADO (un código de cupón). Pasar el texto por `uppercase()` en `onValueChange` se come
     *  letras con el autocompletado del teclado (visto en la D3: «d2qaviejo» quedó «D2AVIEJ»). */
    capitalization: androidx.compose.ui.text.input.KeyboardCapitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(50))
            .background(
                if (enabled) MaterialTheme.colorScheme.surface
                else MaterialTheme.colorScheme.surfaceVariant,
            )
            .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
    ) {
        leading?.invoke()
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                enabled = enabled,
                readOnly = readOnly,
                textStyle = MaterialTheme.typography.bodyLarge.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction, capitalization = capitalization),
                keyboardActions = keyboardActions,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        trailing?.invoke()
    }
}
