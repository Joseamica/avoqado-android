package com.avoqado.pos.auth.data

import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.customers.data.PendingGrantQueue
import com.avoqado.pos.inventory.waste.data.WasteSyncCoordinator
import com.avoqado.pos.payment.data.CancelacionDeCobroCoordinator
import com.avoqado.pos.payment.data.PayLaterQueue
import com.avoqado.pos.payment.data.PaymentSyncService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lo que la caja hace sola con su gente (hz:45c542ef:D4): suelta la sesión de quien ya salió en cuanto subió todo lo suyo, y le pregunta al
 * SERVIDOR quiénes siguen pudiendo entrar sin internet.
 */
@Singleton
class SesionesDeLaCaja @Inject constructor(
    private val secureStorage: SecureStorage,
    private val authRepository: AuthRepository,
    private val cobros: PaymentSyncService,
    private val mesas: SyncOutbox,
    private val cajon: CashDrawerRepository,
    private val merma: WasteSyncCoordinator,
    private val paquetes: PendingGrantQueue,
    private val pagarDespues: PayLaterQueue,
    private val cancelaciones: CancelacionDeCobroCoordinator,
    private val conexion: ConnectivityMonitor,
) {
    private var trabajo: Job? = null

    @Synchronized
    fun start() {
        if (trabajo != null) return
        trabajo = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            launch {
                while (isActive) {
                    soltarLasQueYaSubieron()
                    delay(CADA_MINUTO_MS)
                }
            }
            launch {
                while (isActive) {
                    if (conexion.isOnline()) authRepository.confirmarAccesos()
                    delay(CADA_15_MIN_MS)
                }
            }
            PaymentSyncService.alReconectar(
                combine(conexion.isConnected, conexion.isServerReachable) { red, servidor -> red && servidor },
            ) { authRepository.confirmarAccesos() }
        }
    }

    @Synchronized
    fun stop() {
        trabajo?.cancel()
        trabajo = null
    }

    /** Sin internet no se suelta ninguna: el SERVIDOR no se enteraría, y su dueña puede volver a entrar con ella. */
    internal suspend fun soltarLasQueYaSubieron() {
        if (!conexion.isOnline()) return
        val venueId = secureStorage.venueId ?: return
        secureStorage.sesionesGuardadas.map { it.staffId }.forEach { de ->
            val falta = cobros.faltaSubirDe(de) || mesas.faltaSubirDe(venueId, de) || cajon.faltaSubirDe(venueId, de) ||
                merma.faltaSubirDe(de) || paquetes.faltaSubirDe(de) || pagarDespues.faltaSubirDe(de) ||
                cancelaciones.faltaSubirDe(de)
            if (!falta) authRepository.avisarCierreAlServidor(secureStorage.soltarGuardada(de))
        }
    }

    private companion object {
        const val CADA_MINUTO_MS = 60_000L
        const val CADA_15_MIN_MS = 15 * 60_000L
    }
}
