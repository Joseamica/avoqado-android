package com.avoqado.pos.cashdrawer.presentation

import com.avoqado.pos.cashdrawer.data.EndOfDaySummary
import com.avoqado.pos.cashdrawer.data.UnpaidAreaTickets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Lo más que «Imprimir corte» espera a la consulta de los vales sin cobrar (hz:ddfcd1d0:D2). Imprimir el corte no puede
 * depender del servidor: con el WiFi bien y el servidor colgado, la consulta tardaba lo que tarda en rendirse el cliente
 * HTTP (30 s para conectar y 30 s para leer, sin tope total), y el cajero se quedaba sin papel. Mismo orden que los otros
 * topes de consultas opcionales de la app (3 s al refrescar una mesa, 5 s las pantallas de cocina).
 */
const val TOPE_VALES_DEL_CORTE_MS = 3_000L

/**
 * Los vales por área sin cobrar que van en el papel de un corte que cerró (o se imprime, si es parcial) en [cierreMillis],
 * SIN frenar la impresión. `null` = la sección no sale.
 *
 * - Sin red ([enLinea] falso) ni se pregunta.
 * - La consulta corre aparte, en [alcance], y quien imprime espera su resultado a lo más [topeMs]. Vencido el tope, o si
 *   la consulta falla, el corte sale sin la sección; la respuesta que llegue después se tira.
 * - 🔴 Poner la consulta DENTRO del `withTimeoutOrNull` no sirve: la llamada es un `execute()` bloqueante dentro de
 *   `withContext(Dispatchers.IO)`, y una corrutina cancelada espera a que ese bloque termine. Por eso se lanza con `async`
 *   y sólo se espera el `await`, que sí se suelta al vencer.
 *
 * Los vales son los de HOY: sólo van en el corte de una caja de hoy ([EndOfDaySummary.valesParaElCorte]).
 */
internal suspend fun valesSinCobrarDelCorte(
    alcance: CoroutineScope,
    enLinea: Boolean,
    cierreMillis: Long,
    topeMs: Long = TOPE_VALES_DEL_CORTE_MS,
    consultar: suspend () -> EndOfDaySummary?,
): UnpaidAreaTickets? {
    if (!enLinea) return null
    val consulta = alcance.async {
        try {
            consultar()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
    val resumen = withTimeoutOrNull(topeMs) { consulta.await() }
    // Vencida o no, ya no se usa: que no se quede esperando en el alcance de la pantalla.
    if (!consulta.isCompleted) consulta.cancel()
    return resumen?.valesParaElCorte(cierreMillis)
}
