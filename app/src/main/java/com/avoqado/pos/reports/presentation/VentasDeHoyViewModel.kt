package com.avoqado.pos.reports.presentation

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.network.CargaDeFondo
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.core.data.network.LecturaFallida
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.reports.data.ReportsRepository
import com.avoqado.pos.reports.data.model.VentasDeHoy
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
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
) : ViewModel() {

    /** [leidoA]: la hora del aparato en que se leyeron [ventas]. [fallo]: por qué falló la última lectura; las cifras de antes siguen. */
    data class Vista(
        val sucursal: String? = null,
        val ventas: VentasDeHoy? = null,
        val leidoA: Instant = Instant.EPOCH,
        val fallo: FalloDeLectura? = null,
        val leyendo: Boolean = false,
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
        red.isConnected.collectLatest {
            while (true) {
                withContext(CargaDeFondo.enElContexto) { leer() }
                val fin = _vista.value.ventas?.hasta?.let(Instant::parse)
                val falta = fin?.let { it.toEpochMilli() - ahora().toEpochMilli() + 1_000 }?.coerceIn(UN_MINUTO, UNA_HORA) ?: UN_MINUTO
                // Si mientras tanto falla un «Actualizar» (el SERVIDOR se colgó con el WiFi prendido), también se reintenta al minuto.
                withTimeoutOrNull(falta) { _vista.first { it.fallo != null } }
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
                onFailure = { e -> _vista.update { it.copy(fallo = (e as? LecturaFallida)?.tipo ?: FalloDeLectura.SERVIDOR) } },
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
