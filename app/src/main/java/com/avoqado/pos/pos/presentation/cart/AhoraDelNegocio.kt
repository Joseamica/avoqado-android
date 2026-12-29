package com.avoqado.pos.pos.presentation.cart

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay
import java.time.ZonedDateTime

/** La lista vacía cuando sí hay descuentos, pero ya terminaron. */
internal const val NINGUN_DESCUENTO_AHORA = "No hay descuentos disponibles ahora."

/**
 * hz:2eb4740a:D2: el momento con que una lista abierta ofrece los descuentos con días u horas. [leer] ([CartViewModel.ahoraDelNegocio]) se
 * vuelve a leer cada 15 s, para que la fila se prenda o se apague sola; al tocar una fila se escribe aquí el de ese instante.
 */
@Composable
internal fun rememberAhoraDelNegocio(leer: () -> ZonedDateTime): MutableState<ZonedDateTime> {
    val ahora = remember { mutableStateOf(leer()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(15_000)
            ahora.value = leer()
        }
    }
    return ahora
}
