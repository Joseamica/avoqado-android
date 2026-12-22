package com.avoqado.pos.kds.data

import android.util.Log
import com.avoqado.pos.core.data.lan.KdsComanda
import com.avoqado.pos.core.data.lan.TransporteLan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ReceptorDeComandas"

/**
 * Etapa 3 del KDS (3.5, D8) — el receptor de comandas por WiFi. Fuera del ViewModel (que vive con «Más» y muere con la
 * pantalla): se activa con `mientrasSeVe()` del Tablero y se apaga al salir; cambiar de estación re-anuncia. Una tablet
 * que eligió estación una vez y hoy está en Cobrar NO acusa: acusar una comanda que nadie ve es peor que el papel.
 */
@Singleton
class ReceptorDeComandas @Inject constructor(
    private val transporte: TransporteLan,
    private val store: KdsTicketsLocalesStore,
    private val preparacion: KitchenPreparationRepository? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * ¿Recibiendo DE VERDAD? Enganchado Y el socket del transporte sirviendo: cambia sola si la red local cae o se reabre
     * (paridad con iOS). La banda de la pantalla dice «recibiendo por el WiFi del local» sólo con esto (D11).
     */
    val activo: StateFlow<Boolean> get() = transporte.receptorActivo

    fun activar(venueId: String, stationId: String) {
        // 🔴 GUARDAR y luego acusar: el transporte sólo acusa si esto devuelve true.
        transporte.activarReceptor(setOf(stationId)) { comanda -> recibir(comanda) }
        scope.launch { store.purgar(venueId) }
    }

    /**
     * hz:74e85c6b:D2: una comanda tardía con preparación por producto trae el estado de cada uno. Se guarda PRIMERO: si no se puede, no
     * se guarda la comanda ni se acusa, y la caja la vuelve a mandar en su siguiente pasada.
     */
    private suspend fun recibir(comanda: KdsComanda): Boolean {
        if (preparacion == null || comanda.haceMillis == null || comanda.preparationVersion != 1) return store.unir(comanda)
        val conciliada = try {
            preparacion.recibirDeLaCaja(comanda)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo guardar el estado de ${comanda.sourceKey}: ${e.message}")
            return false
        }
        // Todo se quitó de la cuenta: recibida, sin tarjeta. (Lo que la cocina ya terminó sí la guarda: la esconde el tablero, y si la
        // caja lo reabre tiene dónde aparecer.)
        return conciliada == null || store.unir(conciliada)
    }

    fun desactivar() {
        transporte.desactivarReceptor()
    }
}
