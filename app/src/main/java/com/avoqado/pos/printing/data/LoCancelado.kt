package com.avoqado.pos.printing.data

import android.util.Log
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.printing.routing.TicketPlan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * hz:ffa5d034:D6 — qué renglones de una comanda atrasada ya se cancelaron, en esta caja o en otra. Se le pregunta al servidor justo
 * antes de imprimirla, para que la cocina no prepare algo que el cliente ya no espera.
 *
 * 🔴 Sólo quita lo que el servidor CONFIRMA cancelado. Sin internet, sin respuesta a tiempo o con un servidor que no lo sabe
 * contestar, la comanda sale completa, como siempre: es peor perder un platillo pedido que preparar uno de más.
 */
@Singleton
class LoCancelado @Inject constructor(private val api: ApiService) {

    /** Lo último que confirmó el servidor, por si la impresora vuelve justo cuando se fue el internet. Se va al cerrar la app. */
    private val sabidas: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Sin respuesta, las siguientes comandas de la misma pasada no esperan otra vez. */
    @Volatile private var noPreguntarHasta = 0L

    suspend fun de(trabajo: TrabajoPendiente, ahora: Long = System.currentTimeMillis()): Set<String> {
        val venueId = trabajo.venueId ?: return emptySet()
        val llaves = trabajo.planes.flatMap { plan -> plan.lines.flatMap { it.piezas.orEmpty().keys } }.toSet()
        if (llaves.isEmpty()) return emptySet()
        if (llaves.size <= TOPE_DE_LLAVES && ahora >= noPreguntarHasta) {
            val canceladas = try {
                withTimeoutOrNull(TOPE_MS) { api.comandasCanceladas(venueId, ComandasCanceladasRequest(llaves.toList())).data?.canceladas }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo preguntar qué se canceló: ${e.message}")
                null
            }
            if (canceladas == null) {
                noPreguntarHasta = ahora + DESCANSO_MS
            } else {
                sabidas.removeAll(llaves)
                sabidas.addAll(canceladas.filter { it in llaves })
            }
        }
        return llaves.filterTo(mutableSetOf()) { it in sabidas }
    }

    private companion object {
        const val TAG = "LoCancelado"
        const val TOPE_MS = 2_000L
        const val DESCANSO_MS = 30_000L

        /** El del servidor. Una hoja con más renglones sale completa. */
        const val TOPE_DE_LLAVES = 300
    }
}

/** El plan sin las piezas canceladas: los renglones iguales van sumados, así que se RESTA lo suyo y no se borra el renglón entero. */
fun TicketPlan.sin(canceladas: Set<String>): TicketPlan = if (canceladas.isEmpty()) this else copy(
    lines = lines.mapNotNull { linea ->
        val quitadas = linea.piezas.orEmpty().filterKeys { it in canceladas }.values.sum()
        when {
            quitadas == 0 -> linea
            quitadas >= linea.quantity -> null
            else -> linea.copy(quantity = linea.quantity - quitadas)
        }
    },
)

@Serializable
data class ComandasCanceladasRequest(val llaves: List<String>)

@Serializable
data class ComandasCanceladasResponse(val success: Boolean = false, val data: Datos? = null) {
    @Serializable
    data class Datos(val canceladas: List<String>? = null)
}
