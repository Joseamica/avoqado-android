package com.avoqado.pos.cashdrawer.presentation

import com.avoqado.pos.cashdrawer.data.EndOfDaySummary
import com.avoqado.pos.cashdrawer.data.ValesDelDia
import com.avoqado.pos.core.util.DiaDeNegocio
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
 * ¿El corte cerró (o se imprime ahora, si es parcial) en el día de negocio de HOY (de 4:00 a. m. a 4:00 a. m., hz:117e7d39:D12)?
 * Los vales que se consultan son los de ese día: una caja cerrada a las 23:50 y reimpresa a la 1:30 lleva los vales de su noche.
 */
internal fun corteDeHoy(cierreMillis: Long, ahoraMillis: Long): Boolean =
    DiaDeNegocio.de(java.time.Instant.ofEpochMilli(cierreMillis)) == DiaDeNegocio.de(java.time.Instant.ofEpochMilli(ahoraMillis))

/**
 * Los vales por área sin cobrar que van en el papel de un corte que cerró (o se imprime, si es parcial) en [cierreMillis],
 * SIN frenar la impresión. `null` = la sección no sale.
 *
 * Cuándo NI SE PREGUNTA (el corte sale al instante):
 * - sin red ([enLinea] falso);
 * - el corte no es de hoy (reimprimir el de otro día): los vales que da el servidor son los de hoy y no irían;
 * - la sucursal activa ya no es la de la caja del corte.
 *
 * 🔴 NO se salta por lo que el aparato recuerde de los ajustes de vales: ese dato no vence y mezcla el plan con el ajuste.
 * Si el dueño prende los vales a medio turno, o el plan venció con vales pendientes (el servidor los sigue reportando a
 * propósito), saltarse la consulta escondería vales. Si la sucursal usa vales lo decide siempre el servidor, dentro del tope.
 *
 * Cuando sí se pregunta:
 * - se pregunta por la sucursal DE LA CAJA ([sucursalDelCorte]), nunca por «la activa»: si el usuario cambia de sucursal
 *   mientras se espera, la respuesta se tira y el papel de una sucursal nunca lleva vales de otra;
 * - la consulta corre aparte, en [alcance], y quien imprime espera su resultado a lo más [topeMs]. Vencido el tope, o si la
 *   consulta falla, el corte sale sin la sección; la consulta se cancela y la respuesta que llegue después se tira.
 * - 🔴 Poner la consulta DENTRO del `withTimeoutOrNull` no basta si quien consulta bloquea su hilo: una corrutina cancelada
 *   espera a que ese bloque termine. Por eso se lanza con `async` y sólo se espera el `await`, que sí se suelta al vencer.
 */
internal suspend fun valesSinCobrarDelCorte(
    alcance: CoroutineScope,
    enLinea: Boolean,
    cierreMillis: Long,
    sucursalDelCorte: String,
    sucursalActiva: () -> String?,
    ahoraMillis: Long = System.currentTimeMillis(),
    topeMs: Long = TOPE_VALES_DEL_CORTE_MS,
    consultar: suspend (sucursal: String) -> EndOfDaySummary?,
): ValesDelDia? {
    if (!enLinea) return null
    if (!corteDeHoy(cierreMillis, ahoraMillis)) return null
    if (sucursalDelCorte.isBlank() || sucursalActiva() != sucursalDelCorte) return null
    val resumen = consultarConTope(alcance, topeMs) { consultar(sucursalDelCorte) }
    // El usuario cambió de sucursal mientras se esperaba: lo que llegó ya no es de la pantalla que imprime.
    if (sucursalActiva() != sucursalDelCorte) return null
    return resumen?.valesParaElCorte(cierreMillis)
}

/** Lo que conteste [consultar] en [topeMs], o `null` si no llegó o falló. Quien imprime sólo espera aquí. */
internal suspend fun <T : Any> consultarConTope(alcance: CoroutineScope, topeMs: Long, consultar: suspend () -> T?): T? {
    val consulta = alcance.async {
        try {
            consultar()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
    val respuesta = withTimeoutOrNull(topeMs) { consulta.await() }
    // Vencida o no, ya no se usa: se cancela para que suelte su conexión y no se quede en el alcance de la pantalla.
    if (!consulta.isCompleted) consulta.cancel()
    return respuesta
}
