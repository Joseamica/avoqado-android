package com.avoqado.pos.tables.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.kds.data.KitchenPreparationRepository
import com.avoqado.pos.kds.domain.PreparationLine
import com.avoqado.pos.kds.domain.PreparationPage
import com.avoqado.pos.kds.domain.PreparationState
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import kotlinx.coroutines.CancellationException

/**
 * hz:fa553db3:D1: al tocar «Pagar» con algo «En espera de liberar», la cocina todavía no lo prepara y nadie lo decía: el postre se
 * cobraba y no llegaba. Se avisa sin bloquear y NUNCA se libera solo. [filas] trae una por estación; en pantalla sale una por producto.
 */
internal data class AvisoSinLiberar(
    val filas: List<PreparationLine>,
    val puedeLiberar: Boolean,
    /** Lo pidió «Partes iguales» y no «Pagar»: ahí sigue al elegir. */
    val paraDividir: Boolean,
    val liberando: Boolean = false,
    /** Por qué ahora no se puede liberar (su ronda se confirma, el aparato no la pudo guardar): se dice y queda «Cobrar sin liberar». */
    val error: String? = null,
) {
    val llaves: Set<String> get() = filas.map { it.urgencyProductKey }.toSet()
    /** Como los nombra la cuenta: «2× Flan · Postres». */
    val productos: List<String> get() = filas.distinctBy { it.urgencyProductKey }
        .map { listOfNotNull("${it.preparation.HELD}× ${it.productName}", it.serviceCourse?.label).joinToString(" · ") }
}

/** Sólo lo de un tiempo con preparación por producto nace retenido; sin eso no se lee nada y el cobro sale como siempre. */
internal fun ServiceCourseSnapshot?.seRetiene() = this?.preparationVersion == 1 && kind == "STANDARD"

// ponytail: 200 productos por cuenta; lo que siga no se avisa.
private const val PAGINAS = 4

private suspend fun todas(leer: suspend (cursor: String?) -> PreparationPage?): List<PreparationLine> {
    val filas = mutableListOf<PreparationLine>()
    var cursor: String? = null
    for (n in 1..PAGINAS) {
        val pagina = leer(cursor) ?: break
        filas += pagina.items
        cursor = pagina.nextCursor.takeIf { pagina.hasMore } ?: break
    }
    return filas
}

private fun List<PreparationLine>.retenidas() = filter { it.preparation.HELD > 0 && it.removedAt == null }

/**
 * Lo retenido de la cuenta según ESTE aparato, con lo ya liberado aquí. Una ronda viaja del borrador a lo [recienMandado] y de ahí a lo leído
 * del SERVIDOR, y nunca deja un lugar antes de estar en el siguiente: leídos en ESE orden, la que se mueve a media lectura sale en alguno
 * (auditoría r2 #1). Si dos traen el mismo producto, manda el lugar más avanzado. Nunca toca la red.
 */
internal suspend fun KitchenPreparationRepository.sinLiberarEnElAparato(venueId: String, orderId: String,
    recienMandado: () -> List<PreparationLine> = { emptyList() }): List<PreparationLine> {
    restoreCapabilities(venueId)
    if (!negotiated(venueId)) return emptyList()
    // Cada fuente por su lado: que una no se pueda leer no esconde la otra.
    suspend fun fuente(leer: suspend () -> List<PreparationLine>) = try { leer() }
        catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
    val porSubir = fuente { todas { localPage(venueId, orderId, it) } }
    val nuevas = fuente { recienMandado().chunked(100).flatMap { merge(venueId, it, acceptBaseline = false) } }
    val leidas = fuente { todas { savedPage(venueId, orderId, it) } }
    return (leidas + nuevas + porSubir).distinctBy { it.stableKey }.retenidas()
}

/**
 * Cómo salen al liberar: el SERVIDOR pide todas las estaciones de un producto con la misma cantidad, y cada ronda y cada tiempo va
 * aparte (si rechaza una ronda, las otras sí se liberan; el papel dice su tiempo). Lo que no cumple no se puede liberar desde aquí.
 */
internal fun gruposParaLiberar(filas: List<PreparationLine>): List<List<PreparationLine>> =
    filas.groupBy { it.orderItemId ?: it.externalId ?: it.id }.values
        .filter { p -> p.size == p.first().stationCount && p.all { it.unavailableReason == null && it.preparation.HELD == p.first().preparation.HELD } }
        .groupBy { p -> p.first().let { Triple(it.draftRoundKey, it.serviceCourse?.id, it.preparation.HELD) } }
        // ponytail: 20 productos por envío (el tope son 100 renglones: hasta 5 estaciones por producto).
        .values.flatMap { productos -> productos.chunked(20).map { it.flatten() } }

@Composable
internal fun AvisoSinLiberarDialog(aviso: AvisoSinLiberar, onCerrar: () -> Unit, onLiberarYCobrar: () -> Unit, onCobrarSinLiberar: () -> Unit) {
    val cerrar = { if (!aviso.liberando) onCerrar() }
    AvoqadoDialog(
        title = PreparationState.HELD.label,
        description = "La cocina no lo prepara hasta que se libere.",
        onDismiss = cerrar,
        // Sale de «Pagar», que se toca dos veces: el segundo toque cae afuera y la cerraba.
        dismissOnClickOutside = false,
        actionButton = {
            Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                // Con un motivo pasajero, «Liberar y cobrar» espera en gris en su lugar: al ponerse al día no cambia lo que hay bajo el dedo.
                if (aviso.puedeLiberar || aviso.error != null) {
                    PrimaryButton(text = "Liberar y cobrar", onClick = onLiberarYCobrar, isLoading = aviso.liberando,
                        enabled = aviso.puedeLiberar && !aviso.liberando, fullWidth = true)
                    TextButton(onClick = onCobrarSinLiberar, enabled = !aviso.liberando, modifier = Modifier.fillMaxWidth()) { Text("Cobrar sin liberar") }
                } else PrimaryButton(text = "Cobrar sin liberar", onClick = onCobrarSinLiberar, fullWidth = true)
            }
        },
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs)) {
            aviso.productos.forEach { Text(it, style = MaterialTheme.typography.bodyLarge) }
            val nota = aviso.error ?: "Desde aquí no lo puedes liberar. Avisa al mesero de la mesa.".takeIf { !aviso.puedeLiberar }
            nota?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}
