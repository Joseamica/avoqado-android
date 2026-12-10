package com.avoqado.pos.dactilar

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.Fingerprint
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import com.avoqado.pos.designsystem.LocalModoLigero
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Success
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** Cómo se ve la huella arriba del teclado de PIN y en el registro (sesión del dedo, 9-dic, T4; hz:45c542ef:D1). */
enum class FormaDeLaHuella(internal val llenado: Float) {
    QUIETA(0f), LEYENDO(1f), RECONOCIDA(1f), NO_RECONOCIDA(0f), EN_PAUSA(0f)
}

/**
 * La huella del teclado y su línea. [mandado]: el dedo mandó el PIN de la cajita y se espera al SERVIDOR (la palomita y «Hola, Ana»
 * se quedan hasta que conteste; si rechaza, [conError] la quita). [sacudidas] sube con cada «No reconocí»: la huella tiembla una vez.
 */
data class VistaDelDedo(
    val forma: FormaDeLaHuella = FormaDeLaHuella.QUIETA,
    val texto: String = AvisoDelDedo.PON_TU_DEDO.texto,
    val sacudidas: Int = 0,
    val mandado: Boolean = false,
) {
    fun conAviso(a: AvisoDelDedo): VistaDelDedo = when {
        a == AvisoDelDedo.NO_TE_RECONOCI -> VistaDelDedo(FormaDeLaHuella.NO_RECONOCIDA, a.texto, sacudidas + 1)
        a.esPausa -> VistaDelDedo(FormaDeLaHuella.EN_PAUSA, a.texto, sacudidas)
        else -> VistaDelDedo(FormaDeLaHuella.QUIETA, a.texto, sacudidas)
    }

    /**
     * Se compara el dedo que acaban de poner; al terminar sin desenlace (otro teclado se quedó con él), vuelve a quieta. [ocupado]: la
     * hoja ya manda un PIN; una lectura nueva no cambia nada, pero el fin de una lectura sí regresa a quieta (W5', Codex r2 #9: el
     * dibujo se quedaba lleno hasta la siguiente lectura).
     */
    fun leyendo(si: Boolean, ocupado: Boolean = false): VistaDelDedo = when {
        si && ocupado -> this
        si -> copy(forma = FormaDeLaHuella.LEYENDO, mandado = false)
        forma == FormaDeLaHuella.LEYENDO -> copy(forma = FormaDeLaHuella.QUIETA)
        else -> this
    }

    /** «{nombre}» es el nombre de pila. Con el PIN cambiado, lo dice (sesión del dedo, 9-dic): no es su primera vez. */
    fun conDedo(dedo: DelDedo): VistaDelDedo {
        val hola = "Hola, ${dedo.huella.nombre.trim().substringBefore(' ')}"
        return when (dedo) {
            is DelDedo.MandarPin -> copy(forma = FormaDeLaHuella.RECONOCIDA, texto = hola, mandado = true)
            is DelDedo.PrimeraVez -> copy(
                forma = FormaDeLaHuella.RECONOCIDA,
                texto = if (dedo.pinCambio) "$hola. Tu PIN cambió: escríbelo una vez" else "$hola. Primera vez con tu huella en esta caja: escribe tu PIN",
                mandado = false,
            )
        }
    }

    /**
     * El PIN no entró: se quita la palomita del que mandó el dedo y una huella que se quedó «leyendo» vuelve a quieta (W5'). Lo de la
     * «Primera vez» se queda (sigue pidiendo teclear).
     */
    fun conError(): VistaDelDedo = when {
        mandado -> VistaDelDedo(sacudidas = sacudidas)
        forma == FormaDeLaHuella.LEYENDO -> copy(forma = FormaDeLaHuella.QUIETA)
        else -> this
    }
}

private val DelDedo.huella
    get() = when (this) {
        is DelDedo.MandarPin -> huella
        is DelDedo.PrimeraVez -> huella
    }

/** Cuánto dura llenarse o temblar: corto, como el resto del POS. */
private const val DURACION_MS = 400

/**
 * Una huella dibujada con el ícono de Material: en contorno, se llena de abajo hacia arriba con [llenado] (0..1), palomita en
 * [FormaDeLaHuella.RECONOCIDA], gris en pausa, y roja temblando un momento cada vez que cambia [sacudida] (> 0). En el modo ligero
 * de WINDOWS (o sin animaciones del sistema) no se mueve: salta al estado final y el rojo dura lo mismo.
 */
@Composable
fun HuellaAnimada(
    forma: FormaDeLaHuella,
    modifier: Modifier = Modifier,
    llenado: Float = forma.llenado,
    sacudida: Int = 0,
    tamano: Dp = AvoqadoTheme.dimensions.iconXLarge,
) {
    val animar = !LocalModoLigero.current && ValueAnimator.areAnimatorsEnabled()
    val lleno by animateFloatAsState(llenado.coerceIn(0f, 1f), if (animar) tween(DURACION_MS) else snap(), label = "huella")
    val desplazamiento = remember { Animatable(0f) }
    var roja by remember { mutableStateOf(false) }
    val amplitud = with(LocalDensity.current) { AvoqadoTheme.spacing.xs.toPx() }
    LaunchedEffect(sacudida) {
        if (sacudida <= 0) return@LaunchedEffect
        roja = true
        try {
            if (animar) {
                desplazamiento.animateTo(0f, keyframes {
                    durationMillis = DURACION_MS
                    amplitud at 50
                    -amplitud at 150
                    amplitud * 0.6f at 250
                    -amplitud * 0.3f at 330
                })
            } else {
                delay(DURACION_MS.toLong())
            }
        } finally {
            roja = false
        }
    }

    val colores = MaterialTheme.colorScheme
    val contorno = when {
        roja -> colores.error
        forma == FormaDeLaHuella.EN_PAUSA -> colores.outlineVariant
        else -> colores.onSurfaceVariant
    }
    Box(modifier.size(tamano).offset { IntOffset(desplazamiento.value.roundToInt(), 0) }) {
        if (forma == FormaDeLaHuella.RECONOCIDA) {
            Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = Success, modifier = Modifier.fillMaxSize())
            return@Box
        }
        Icon(Icons.Outlined.Fingerprint, contentDescription = null, tint = contorno, modifier = Modifier.fillMaxSize())
        if (lleno > 0f) {
            Icon(
                Icons.Outlined.Fingerprint,
                contentDescription = null,
                tint = if (roja) colores.error else colores.primary,
                modifier = Modifier.fillMaxSize().drawWithContent {
                    clipRect(top = size.height * (1f - lleno)) { this@drawWithContent.drawContent() }
                },
            )
        }
    }
}
