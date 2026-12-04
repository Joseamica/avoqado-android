package com.avoqado.pos.tables.data

import com.avoqado.pos.core.data.network.ApiService
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import retrofit2.HttpException
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException

/** Lo que contestó `/tables/version`. Espejo: avoqado-ios `ConsultaDeVersiones`. */
sealed interface ConsultaDeVersiones {
    data class Versiones(val tablesVersion: String, val floorPlanVersion: String) : ConsultaDeVersiones

    /** 404: el servidor no conoce la ruta (todavía no se despliega la fase 4a). */
    data object ServidorViejo : ConsultaDeVersiones

    /**
     * Otro error HTTP (p. ej. 500 del manejador global): la red SÍ funciona, sólo falló la versión. Esa vuelta baja
     * `/tables` completo, sin marcar servidor viejo (enmienda A7): si no, las mesas se congelarían en silencio.
     */
    data object ErrorDelServidor : ConsultaDeVersiones

    /** Sin red, tiempo agotado u otro error que no es del servidor: no se sabe nada y no se toca nada. */
    data object SinRespuesta : ConsultaDeVersiones
}

interface FuenteDeVersiones {
    suspend fun consultar(venueId: String): ConsultaDeVersiones
}

class ApiFuenteDeVersiones @Inject constructor(private val apiService: ApiService) : FuenteDeVersiones {
    override suspend fun consultar(venueId: String): ConsultaDeVersiones = try {
        val data = apiService.getTablesVersion(venueId).data
        if (data == null || data.tablesVersion.isEmpty()) {
            ConsultaDeVersiones.SinRespuesta
        } else {
            ConsultaDeVersiones.Versiones(data.tablesVersion, data.floorPlanVersion)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: HttpException) {
        if (e.code() == 404) ConsultaDeVersiones.ServidorViejo else ConsultaDeVersiones.ErrorDelServidor
    } catch (e: Exception) {
        ConsultaDeVersiones.SinRespuesta
    }
}

/**
 * Plano en el POS (spec 2026-10-09 §4.1): qué pedir al entrar a Mesas, en cada consulta de 10 s y al refrescar.
 * Uno por pantalla (lo crea el ViewModel). Espejo: avoqado-ios `Tables/TablesVersionPoller.swift`.
 */
class TablesVersionPoller(
    private val mesas: TableServiceRepository,
    private val plano: FloorPlanRepository,
    private val versiones: FuenteDeVersiones,
) {
    /**
     * El servidor no conoce `/tables/version` (404): se pide `/tables` completo cada vez, como antes de esta fase. SÓLO un 404
     * lo marca: un `/tables` sin versiones no basta, porque el servidor nuevo lo manda así si falla calcularlas (auditoría
     * Codex del código, hallazgo 2). Se recuerda en memoria y se olvida al volver a entrar (a lo más un 404 por visita).
     */
    var servidorViejo: Boolean = false
        private set(value) {
            field = value
            // Colores de mesa por tiempo: con servidor viejo, un /tables sin versión apaga los colores.
            mesas.servidorViejo = value
        }

    /** La sucursal de la última `entrar`: lo que llega tarde de otra no vuelve a apuntar los repositorios a ella (A8). */
    private var venueEnPantalla: String? = null

    /**
     * Después de cada espera: ¿sigue en pantalla esta sucursal? Y la corrutina viva: `TableServiceRepository.refresh` se
     * traga la cancelación (`runCatching`), y sin esto una vuelta cancelada seguiría pidiendo.
     */
    private suspend fun sigueEn(venueId: String): Boolean {
        currentCoroutineContext().ensureActive()
        return venueEnPantalla == null || venueEnPantalla == venueId
    }

    suspend fun entrar(venueId: String) {
        venueEnPantalla = venueId
        servidorViejo = false
        mesas.hydrate(venueId)
        if (!sigueEn(venueId)) return
        plano.hydrate(venueId)
        if (!sigueEn(venueId)) return
        val mesasAlDia = mesas.refresh(venueId).isSuccess
        if (!sigueEn(venueId)) return
        // Mesas sin versión NO es servidor viejo (eso lo decide la primera consulta, con un 404): sin plano guardado se pide
        // igual, y si las mesas no anuncian versión tampoco se puede dar por bueno el guardado.
        val guardado = plano.floorPlanVersion
        if (guardado == null || (mesasAlDia && mesas.floorPlanVersionFromTables != guardado)) {
            plano.refresh(venueId)
        }
    }

    suspend fun consultar(venueId: String) {
        if (servidorViejo) {
            mesas.refresh(venueId)
            return
        }
        val r = versiones.consultar(venueId)
        if (!sigueEn(venueId)) return
        when (r) {
            is ConsultaDeVersiones.Versiones -> {
                // También si sólo cambió el plano: publicar paredes o un nombre de área no mueve `tablesVersion`, y la
                // versión del plano que anuncian las mesas se quedaría atrás ⇒ el plano nuevo se vería «atrasado» (A10).
                if (r.tablesVersion != mesas.tablesVersion || r.floorPlanVersion != mesas.floorPlanVersionFromTables) {
                    mesas.refresh(venueId)
                    if (!sigueEn(venueId)) return
                }
                if (r.floorPlanVersion != plano.floorPlanVersion) plano.refresh(venueId)
            }
            ConsultaDeVersiones.ServidorViejo -> {
                servidorViejo = true
                mesas.refresh(venueId)
            }
            ConsultaDeVersiones.ErrorDelServidor -> mesas.refresh(venueId)
            // Sin red: lo guardado se queda; el aviso «Sin conexión» ya lo pone el banner de conectividad.
            // D8 (Codex r2 #1): sin red, la cola ya pudo saber de un rechazo de una mesa soltada: vuelve a verse ocupada.
            ConsultaDeVersiones.SinRespuesta -> mesas.reconciliarMarcasSinRed(venueId)
        }
    }

    /** El botón de refrescar: las dos cosas completas, sin mirar versiones. */
    suspend fun refrescarTodo(venueId: String) {
        mesas.refresh(venueId)
        if (!sigueEn(venueId)) return
        if (!servidorViejo) plano.refresh(venueId)
    }
}
