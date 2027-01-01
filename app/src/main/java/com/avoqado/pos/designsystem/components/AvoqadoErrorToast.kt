package com.avoqado.pos.designsystem.components

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.onlineorders.data.VentanaALaVista
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * hz:dcc82294:D6: el tiempo para leer un aviso corre sólo mientras la app se ve. En segundo plano (o minimizada en WINDOWS) se detiene y al
 * volver empieza de nuevo: antes se acababa sin que nadie lo hubiera visto.
 */
internal suspend fun Lifecycle.trasVerseEnPantalla(ms: Long, hacer: () -> Unit) =
    combine(currentStateFlow, VentanaALaVista.aLaVista) { ciclo, ventana -> ventana && ciclo.isAtLeast(Lifecycle.State.STARTED) }
        .distinctUntilChanged().collectLatest { seVe -> if (seVe) { delay(ms); hacer() } }

/**
 * Reusable error overlay that mirrors [AvoqadoSuccessToast]. Red circle + X,
 * auto-dismisses after [durationMs].
 *
 * Use for recoverable failures that don't need a blocking decision — printer
 * not configured, receipt send failed, sync error, etc. For blocking errors
 * that require action, use [AvoqadoDialog] instead.
 */
@Composable
fun AvoqadoErrorToast(
    message: String,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    durationMs: Long = 2200L,
) {
    var visible by remember { mutableStateOf(false) }

    val pantalla = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(Unit) {
        visible = true
        pantalla.trasVerseEnPantalla(durationMs, onDismiss)
    }

    val scale by animateFloatAsState(
        targetValue = if (visible) 1f else 0.6f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium,
        ),
        label = "errorScale",
    )

    BarreraDeAtajos()   // POS de Windows: mientras el aviso está encima, F12/F3/F5… esperan
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
            usePlatformDefaultWidth = false,
        ),
    ) {
        // En WINDOWS no: sin botones y con hasta 60 s en pantalla, lo leído en la mesa se perdería callado (hz:8ee25992:D1, auditoría r1 #2).
        if (!LocalEsEscritorio.current) com.avoqado.pos.giftcards.presentation.SinDisparosDeLaPistola()
        Surface(
            modifier = Modifier
                .widthIn(min = 260.dp, max = 360.dp)
                .padding(horizontal = AvoqadoTheme.spacing.xl)
                .scale(scale),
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
                        .background(MaterialTheme.colorScheme.error, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(36.dp),
                    )
                }

                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

                // hz:dcc82294:D6: un texto más alto que la pantalla se desliza; antes lo de abajo no se podía leer (como [AvoqadoWarningToast]).
                Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())) {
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
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}
