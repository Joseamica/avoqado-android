package com.avoqado.pos.timeclock.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.theme.AvoqadoTheme

/**
 * Una tecla del teclado FÍSICO sobre el PIN: dígito agrega, Retroceso borra. `null` = la tecla
 * no le toca al PIN (que siga su camino: Esc cierra el diálogo, Tab mueve el foco).
 */
internal fun pinConTecla(pin: String, caracter: Char?, borrar: Boolean, maxLength: Int): String? = when {
    borrar -> pin.dropLast(1)
    caracter != null && caracter in '0'..'9' -> if (pin.length < maxLength) pin + caracter else pin
    else -> null
}

/**
 * hz:6ee38407:D3 (WINDOWS): Enter (también el del teclado numérico) confirma como el botón de abajo. `true` = confirmar,
 * `false` = Enter con el PIN incompleto (se consume y no hace nada), `null` = no es Enter.
 */
internal fun confirmaConTecla(key: Key, pin: String, minLength: Int, maxLength: Int): Boolean? = when (key) {
    Key.Enter, Key.NumPadEnter -> pin.length in minLength..maxLength
    else -> null
}

/** Las ventanas con un teclado de PIN: ahí Enter confirma (lo mira `SinDisparosDeLaPistola`, que en las demás no deja pasar ninguno). */
internal object PinEnPantalla {
    val ventanas = mutableListOf<android.view.View>()
}

@Composable
fun PinPadView(
    pin: String,
    onPinChange: (String) -> Unit,
    /**
     * hz:6ee38407:D3: el PIN del dueño AL MOMENTO (`{ pin }` sobre su estado). Las teclas que llegan juntas (el lector de pistola
     * de WINDOWS las suelta de golpe) se atienden antes de repintar: con `pin` a secas, «1234» en ráfaga dejaba «4»; con una copia
     * propia, un PIN que el diálogo borró tras un rechazo podía revivir. Leer al dueño cubre las dos.
     */
    leerPin: () -> String,
    maxLength: Int = 10,
    minLength: Int = 4,
    compact: Boolean = false,
    /** hz:6ee38407:D3: lo mismo que el botón de confirmar de la pantalla; con él, Enter confirma un PIN completo. */
    onConfirmar: (() -> Unit)? = null,
    /**
     * D68 #1 (prueba final del 13-nov): un aviso («PIN incorrecto») en el renglón de los puntos, que tras un intento fallido queda
     * vacío. Abajo del teclado, en la N86 (592 dp útiles), el diálogo lo cortaba y el PIN se borraba sin decir nada.
     */
    aviso: String? = null,
) {
    val dotSize = if (compact) 12.dp else 14.dp
    val dotSpacing = if (compact) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.md
    val keySize = if (compact) 56.dp else 64.dp
    val rowWidth = if (compact) 0.82f else 0.7f
    val rowGap = if (compact) AvoqadoTheme.spacing.xs else AvoqadoTheme.spacing.sm

    // Teclado físico (PC con Windows, tableta con teclado): sin esto los dígitos no entraban y
    // el PIN sólo se podía poner con clic o con el dedo. Sin campo de texto: no abre teclado en pantalla.
    // Se pide al abrir Y cada vez que el PIN vuelve a quedar vacío: tras un PIN equivocado con Enter
    // en el botón, el foco se quedaba allá y los dígitos ya no entraban (Codex, 4-oct).
    val foco = remember { FocusRequester() }
    LaunchedEffect(pin.isEmpty()) { if (pin.isEmpty()) foco.requestFocus() }
    val ventana = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(ventana) {
        PinEnPantalla.ventanas += ventana
        onDispose { PinEnPantalla.ventanas -= ventana }
    }

    fun cambiar(nuevo: String) {
        if (nuevo != leerPin()) onPinChange(nuevo)
    }
    // Enter confirma sólo con el foco en el PIN mismo: con Tab en «Borrar» o en una cifra, Enter es de ese botón (como siempre).
    val propioFoco = remember { mutableStateOf(false) }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .focusRequester(foco)
            .onFocusChanged { propioFoco.value = it.isFocused }
            .focusable()
            .onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                if (onConfirmar != null && propioFoco.value) {
                    confirmaConTecla(e.key, leerPin(), minLength, maxLength)?.let { listo ->
                        if (listo) onConfirmar()
                        return@onPreviewKeyEvent true
                    }
                }
                val nuevo = pinConTecla(
                    leerPin(),
                    caracter = e.utf16CodePoint.takeIf { it > 0 }?.toChar(),
                    borrar = e.key == Key.Backspace,
                    maxLength = maxLength,
                ) ?: return@onPreviewKeyEvent false
                cambiar(nuevo)
                true
            },
    ) {
        // PIN dots — dynamic: show one filled dot per entered digit
        Row(
            // Crece sólo si el aviso no cabe en un renglón; sin aviso mide lo de siempre (nada salta).
            modifier = Modifier.heightIn(min = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(dotSpacing),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (pin.isEmpty()) {
                // Sin puntos de relleno: cuatro casillas vacías se leen como "el PIN
                // es de 4", y el rango real es 4 a 10. El texto de abajo lo dice con
                // palabras. El Row conserva su altura fija, así que nada salta.
                aviso?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                }
            } else {
                // Show one filled dot per entered digit
                repeat(pin.length) {
                    Box(
                        modifier = Modifier
                            .size(dotSize)
                            .background(
                                color = MaterialTheme.colorScheme.primary,
                                shape = CircleShape,
                            ),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(if (compact) AvoqadoTheme.spacing.xl else AvoqadoTheme.spacing.xxl))

        // Number pad
        val rows = listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            listOf("", "0", "del"),
        )

        rows.forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(rowWidth),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                row.forEach { key ->
                    when (key) {
                        "" -> Spacer(modifier = Modifier.size(keySize))
                        "del" -> {
                            IconButton(
                                onClick = {
                                    if (leerPin().isNotEmpty()) cambiar(leerPin().dropLast(1))
                                },
                                modifier = Modifier.size(keySize),
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.Backspace,
                                    contentDescription = "Borrar",
                                )
                            }
                        }
                        else -> {
                            Surface(
                                onClick = {
                                    if (leerPin().length < maxLength) cambiar(leerPin() + key)
                                },
                                modifier = Modifier.size(keySize),
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceVariant,
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = key,
                                        style = if (compact) {
                                            MaterialTheme.typography.titleLarge
                                        } else {
                                            MaterialTheme.typography.headlineMedium
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(rowGap))
        }
    }
}
