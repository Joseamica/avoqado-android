package com.avoqado.pos.designsystem.components

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PriorityHigh
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.avoqado.pos.bloqueo.cuentaComoUso
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Warning
import com.avoqado.pos.giftcards.presentation.VentanaDeAviso

/**
 * Aviso ámbar NO bloqueante — el hermano de advertencia de [AvoqadoSuccessToast]
 * (misma anatomía y animación; cambia el color y el icono).
 *
 * Úsalo cuando una acción SÍ procedió pero dejó algo que el usuario debe saber
 * — p. ej. vender un producto que marcaba 0 ("quedará en negativo, revisa tus
 * existencias"). NUNCA para errores que detienen el flujo: eso va inline en el
 * formulario, como manda la regla de la casa.
 *
 * Auto-dismiss un poco más largo que el de éxito: hay texto que leer.
 *
 * @param primaryLabel botón primario OPCIONAL (p. ej. "Volver a imprimir"). Requiere
 *   [onPrimary]; sin los dos, no se dibuja nada extra — así ningún consumidor existente
 *   cambia con sólo actualizar el componente.
 * @param primaryLoading el botón primario está OCUPADO (p. ej. un reintento manual ya en
 *   vuelo) — se deshabilita y muestra su spinner en vez de aceptar otro toque. Sin esto un
 *   doble toque sobre "Volver a imprimir" podía disparar DOS ciclos de reintento en paralelo
 *   y duplicar el ticket de cocina.
 * @param secondaryLabel acción secundaria OPCIONAL, de texto (p. ej. "Ya la canté"). Cierra
 *   el aviso igual que [onDismiss] — es otra forma de decir "ya lo vi", no una acción propia.
 *
 * 🔴 Con un botón presente el aviso deja de autodesaparecer: un "Volver a imprimir" que se
 * esfuma en 2.6 s mientras el cajero todavía está leyendo la causa es el mismo bug que esto
 * vino a arreglar (Testarudo, 2026-08-31) — el cajero se queda sin poder actuar.
 */
@Composable
fun AvoqadoWarningToast(
    message: String,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    durationMs: Long = 2600L,
    primaryLabel: String? = null,
    onPrimary: (() -> Unit)? = null,
    primaryLoading: Boolean = false,
    secondaryLabel: String? = null,
    /**
     * Qué hacer cuando el aviso se cierra SIN que nadie toque un botón — tocar fuera o el botón
     * Atrás.
     *
     * 🔴 Por default es [onDismiss], que es lo correcto para un aviso informativo. Pero cuando
     * `onDismiss` significa «esto ya se resolvió» —el caso de la comanda que no salió, donde
     * además BORRA el pendiente del aparato— un toque accidental fuera del recuadro equivalía a
     * declarar resuelto un pedido que la cocina nunca recibió (P2 #11 de la 2ª auditoría de
     * Codex, 2026-09-07). Ahí se pasa un cierre que sólo OCULTA.
     */
    onCerrarSinResolver: (() -> Unit)? = null,
    /**
     * D14 (hz:87f4b879:D14): el aviso es de «Sin conexión»: un estado normal (regla «todo funciona sin red»), no una advertencia.
     * Mismo aviso, en gris y con el wifi tachado, como el «Sin conexión» de la pantalla de cobro.
     */
    sinRed: Boolean = false,
    /**
     * El aviso sale por la pistola o por la ronda del mesero («marcaba 0», «Ronda enviada»): no le quita la pistola a la pantalla de abajo
     * (hz:bddf63f4:D1). Por default se queda con el teclado, como siempre: los demás se leen antes de seguir (Codex r10).
     */
    pasajero: Boolean = false,
    /**
     * hz:ffa5d034:D1: `true` = salió solo y puede quedarse horas sin que nadie lo toque: no impide que la pantalla se bloquee. Sólo
     * para quien se quita con `PantallaDelPos.avisosEsperan`; si no, quedaría encima del candado.
     */
    dejaBloquear: Boolean = false,
) {
    var visible by remember { mutableStateOf(false) }
    val esAccionable = (primaryLabel != null && onPrimary != null) || secondaryLabel != null

    // 🔴 Ronda de arreglo 1 (hallazgo del revisor): la llave depende del CONTENIDO, no de
    // `Unit` — si el aviso se recompone con un texto NUEVO (p. ej. "intento 2 de 6" → "intento
    // 3 de 6"), el timer de autodesaparición viejo no puede seguir corriendo con la cuenta
    // regresiva de la versión anterior: eso producía el parpadeo (aparece, se desvanece a los
    // ~2.6s, reaparece) durante los ~50s de reintento. Con la llave nueva, cada mensaje
    // distinto arranca SU PROPIA cuenta — el timer viejo se cancela sin llegar a disparar su
    // `onDismiss` sobre un aviso que, para entonces, ya cambió.
    val pantalla = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(message, subtitle) {
        visible = true
        if (!esAccionable) pantalla.trasVerseEnPantalla(durationMs, onDismiss)
    }

    val scale by animateFloatAsState(
        targetValue = if (visible) 1f else 0.6f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "warningScale",
    )

    // Un aviso ámbar se lee antes de seguir: con él encima, las teclas de la pantalla esperan (Windows).
    BarreraDeAtajos(cuentaComoVentana = !dejaBloquear)
    // Sólo el que pide quien lo pinta y sin botones. Con el foco suelto, Enter apretaba «Venta nueva» detrás del saldo (Codex r9 #1) y la
    // cajera podía seguir sin leer «La terminal sí cobró» o «Venta a medio cobrar» (r10).
    VentanaDeAviso(pasajero = pasajero && !esAccionable, alCerrar = onCerrarSinResolver ?: onDismiss) {
        // Con botones espera una decisión: en WINDOWS tampoco deja que la pistola meta algo detrás (hz:8ee25992:D1). En ANDROID ya lo hace la ventana.
        if (esAccionable) com.avoqado.pos.giftcards.presentation.SinDisparosDeLaPistola()
        Surface(
            // Con `dejaBloquear` el reloj corre, y leer o desplazar una comanda larga también es usar la caja (hz:f240839f:D11).
            modifier = Modifier
                .widthIn(min = 260.dp, max = 360.dp)
                .padding(horizontal = AvoqadoTheme.spacing.xl)
                .cuentaComoUso()
                .scale(scale)
                .anilloDeFoco(),
            shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.xl),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 8.dp,
            shadowElevation = 8.dp,
        ) {
            Column(
                modifier = Modifier.padding(
                    horizontal = AvoqadoTheme.spacing.xxl,
                    vertical = AvoqadoTheme.spacing.xxl,
                ),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .background(if (sinRed) MaterialTheme.colorScheme.surfaceVariant else Warning, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (sinRed) Icons.Filled.WifiOff else Icons.Filled.PriorityHigh,
                        contentDescription = if (sinRed) "Sin conexión" else null,
                        tint = if (sinRed) MaterialTheme.colorScheme.onSurfaceVariant else Color.White,
                        modifier = Modifier.size(36.dp),
                    )
                }

                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

                Text(
                    text = message,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )

                if (subtitle != null) {
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        // Un texto largo se desplaza: los botones de abajo nunca se quedan fuera de la pantalla.
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    )
                }

                if (primaryLabel != null && onPrimary != null) {
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
                    PrimaryButton(
                        text = primaryLabel,
                        onClick = onPrimary,
                        fullWidth = true,
                        isLoading = primaryLoading,
                    )
                }

                if (secondaryLabel != null) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = secondaryLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
