package com.avoqado.pos.reports.presentation

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.network.CargaDeFondo
import com.avoqado.pos.core.data.network.ClaseDeFallo
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.core.data.network.LecturaFallida
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.onlineorders.data.VentanaALaVista
import com.avoqado.pos.reports.data.ReportsRepository
import com.avoqado.pos.reports.data.model.VentasDeHoy
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** «Ventas de hoy»: lo que ve quien no puede ver los informes de otros días (hz:e255fb63:D1, fase 6). Nada se guarda en el aparato. */
@HiltViewModel
class VentasDeHoyViewModel @Inject constructor(
    private val repository: ReportsRepository,
    private val red: ConnectivityMonitor,
    private val ajustes: TpvSettingsRepository,
) : ViewModel() {

    /** [leidoA]: la hora del aparato en que se leyeron [ventas]. [fallo]: por qué falló la última lectura; las cifras de antes siguen. */
    data class Vista(
        val sucursal: String? = null,
        val ventas: VentasDeHoy? = null,
        val leidoA: Instant = Instant.EPOCH,
        val fallo: FalloDeLectura? = null,
        val leyendo: Boolean = false,
        /** El dueño le quitó la casilla con la caja prendida: no hay cifras que enseñar ni falla que reintentar. */
        val sinPermiso: Boolean = false,
    )

    private val _vista = MutableStateFlow(Vista())
    val vista = _vista.asStateFlow()

    internal var ahora: () -> Instant = Instant::now
    private val unaALaVez = Mutex()

    /** «Actualizar» y «Reintentar». */
    fun actualizar() {
        viewModelScope.launch { leer() }
    }

    /**
     * Mientras se ve: lee al abrir y al volver, cada vez que se va o vuelve la red, y al terminar el día de negocio (4:00 a. m.); si falló, al minuto.
     * Entre un minuto y una hora: con el reloj del aparato adelantado el SERVIDOR sigue contestando el mismo día, y atrasado no se queda
     * con lo de ayer.
     */
    internal suspend fun leerMientrasSeVe(owner: LifecycleOwner) = owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
        // En WINDOWS la ventana minimizada sigue RESUMED: ahí lo dice VentanaALaVista.
        combine(red.isConnected, VentanaALaVista.aLaVista, ::Pair).collectLatest { (_, seVe) ->
            while (seVe) {
                withContext(CargaDeFondo.enElContexto) { leer() }
                val fin = _vista.value.ventas?.hasta?.let(Instant::parse)
                val falta = if (_vista.value.sinPermiso) UNA_HORA else fin?.let { it.toEpochMilli() - ahora().toEpochMilli() + 1_000 }?.coerceIn(UN_MINUTO, UNA_HORA) ?: UN_MINUTO
                // Si mientras tanto falla un «Actualizar» (el SERVIDOR se colgó con el WiFi prendido), también se reintenta al minuto.
                // De minuto en minuto y contra el reloj: a una PC suspendida toda la noche la espera se le puede quedar congelada.
                val limite = ahora().plusMillis(falta)
                var quedan = falta
                while (quedan > 0 && ahora() < limite && _vista.value.fallo == null) {
                    withTimeoutOrNull(minOf(quedan, UN_MINUTO)) { _vista.first { it.fallo != null } }
                    quedan -= UN_MINUTO
                }
                if (_vista.value.fallo != null) delay(UN_MINUTO)
            }
        }
    }

    internal suspend fun leer() {
        if (!unaALaVez.tryLock()) return
        try {
            val sucursal = repository.sucursalActiva()
            // Otra sucursal, o un día que ya terminó desde que se leyó: esas cifras no se enseñan ni mientras llegan las nuevas.
            _vista.update { v -> (if (v.sucursal == sucursal && !yaEsDeAyer(v)) v else Vista(sucursal)).copy(leyendo = true) }
            repository.ventasDeHoy(sucursal.orEmpty()).fold(
                onSuccess = { _vista.value = Vista(sucursal, it, ahora()) },
                onFailure = { e ->
                    val fallo = e as? LecturaFallida
                    if (fallo != null && ClaseDeFallo.DENEGACION_PROPIA in fallo.clases) {
                        _vista.value = Vista(sucursal, sinPermiso = true)
                        // La lista de permisos sólo llega con los ajustes: al llegar, «Más» quita la fila y cierra esta pantalla.
                        viewModelScope.launch { ajustes.refreshSettings() }
                    } else {
                        _vista.update { it.copy(fallo = fallo?.tipo ?: FalloDeLectura.SERVIDOR, sinPermiso = false) }
                    }
                },
            )
        } finally {
            _vista.update { it.copy(leyendo = false) }
            unaALaVez.unlock()
        }
    }

    /** Los dos lados con el reloj del aparato: si está adelantado, lo recién leído no cuenta como de ayer. */
    private fun yaEsDeAyer(v: Vista): Boolean {
        val fin = v.ventas?.hasta?.let(Instant::parse) ?: return false
        return v.leidoA <= fin && ahora() > fin
    }

    private companion object {
        const val UN_MINUTO = 60_000L
        const val UNA_HORA = 3_600_000L
    }
}
