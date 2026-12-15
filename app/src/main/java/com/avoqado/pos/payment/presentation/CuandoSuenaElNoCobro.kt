package com.avoqado.pos.payment.presentation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.staticCompositionLocalOf
import com.avoqado.pos.payment.data.model.PaymentErrorSource
import com.avoqado.pos.payment.data.model.PaymentFlowState

/**
 * «Sonar si no se cobra la tarjeta» (Ajustes › Sonidos) es ESPEJO de la pantalla (founder, 13-dic, dirección A): suena cuando se
 * PINTA un aviso rojo de que la terminal no cobró, y sólo entonces. La tablet no decide qué es un rechazo. Son tres avisos: el
 * error del cobro con fuente `TERMINAL` ([suenaElNoCobro]; lo gris y «Sin conexión» no), el rechazo del último pago de una
 * mesa (`AvisoDeRechazoDelUltimoPago`) y el cambio cancelado tras la tarjeta («Cambio»). Cada uno llama a [TonoDeNoCobro].
 */
fun suenaElNoCobro(estado: PaymentFlowState): Boolean =
    estado is PaymentFlowState.Error && estado.source == PaymentErrorSource.TERMINAL && !estado.volverAMetodosMixtos

/** El tono; lo publica la raíz de cada app (`MainActivity`, `AppEscritorio`). Sin raíz (pruebas), mudo. */
val LocalTonoDeNoCobro = staticCompositionLocalOf<() -> Unit> { {} }

/**
 * Suena una vez por aviso: cuando [clave] (el texto del aviso rojo) aparece; `null` = no hay aviso. Va a la altura de la pantalla,
 * no dentro del aviso, para que acomodar la pantalla (girar la tablet, cambiar el ancho de la ventana de WINDOWS) no lo repita.
 * Si la cajera se fue a «Más» mientras la terminal contestaba, suena cuando regresa y lo ve. Al quitarse el aviso («Entendido»,
 * «Reintentar») se olvida: el siguiente rechazo suena aunque diga lo mismo. Con la ventana de WINDOWS tapada por otra SÍ suena
 * (el aviso está pintado; el sonido es justo para quien no está mirando; Codex código r1 #1, decidido).
 */
@Composable
fun TonoDeNoCobro(clave: String?, sonada: MutableState<String?> = rememberTonoSonado(clave)) {
    val tono = LocalTonoDeNoCobro.current
    LaunchedEffect(clave) {
        if (clave != null && clave != sonada.value) { sonada.value = clave; tono() }
    }
}

/**
 * Lo que ya sonó, y se olvida cuando el aviso se quita. Va arriba de la pantalla, antes de las hojas que la reemplazan (saldo):
 * taparla y destaparla no repite el tono (Codex código r2 #3).
 */
@Composable
fun rememberTonoSonado(clave: String?): MutableState<String?> {
    val sonada = rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(clave) { if (clave == null) sonada.value = null }
    return sonada
}

/** El aviso rojo del cobro: el error de la terminal ([suenaElNoCobro]) y, en una mesa, el rechazo del último pago. */
fun claveDelTonoDelCobro(estado: PaymentFlowState): String? = when {
    suenaElNoCobro(estado) -> (estado as PaymentFlowState.Error).message
    estado is PaymentFlowState.SelectingPaymentMethod -> estado.rechazoDefinitivoUltimoPago
    else -> null
}
