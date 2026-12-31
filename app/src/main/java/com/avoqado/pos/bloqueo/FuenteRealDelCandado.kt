package com.avoqado.pos.bloqueo

import com.avoqado.pos.addons.domain.AddonsManager
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.dactilar.HuellaDelPin
import com.avoqado.pos.giftcards.data.SolicitudesDeTarjetaStore
import com.avoqado.pos.inventory.waste.data.WasteSyncCoordinator
import com.avoqado.pos.maquina.CobroEnMaquinaDao
import com.avoqado.pos.maquina.CobroEnMaquinaEntity
import com.avoqado.pos.maquina.EstadoDelIntento
import com.avoqado.pos.maquina.MaquinaDeEfectivo
import com.avoqado.pos.maquina.esDeOtraPc
import com.avoqado.pos.maquina.esIncidenciaSinDuda
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.domain.PendientesDeTarjeta
import com.avoqado.pos.payment.presentation.AvisosDeCambioDeMesa
import com.avoqado.pos.settings.alEntrarConPin
import com.avoqado.pos.settings.domain.PosModeManager
import com.avoqado.pos.settings.paraElRelevo
import com.avoqado.pos.timeclock.data.MemoriaDelChecador
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lo de afuera del candado (hz:5e806e4b): el disco, la sesión, la huella de ajustes y el SERVIDOR. El relevo usa las MISMAS piezas
 * que «Cambiar usuario» de Más (`settings.paraElRelevo`, la merma de [WasteSyncCoordinator], [alEntrarConPin] y
 * `AuthRepository.instalarRelevo`).
 */
@Singleton
class FuenteRealDelCandado @Inject constructor(
    private val secureStorage: SecureStorage,
    private val authRepository: AuthRepository,
    private val tpvSettingsRepository: TpvSettingsRepository,
    private val paymentSyncService: PaymentSyncService,
    private val syncOutbox: SyncOutbox,
    private val cashDrawerRepository: CashDrawerRepository,
    private val wasteSyncCoordinator: WasteSyncCoordinator,
    private val posModeManager: PosModeManager,
    private val addonsManager: AddonsManager,
    private val avisosDeCambioDeMesa: AvisosDeCambioDeMesa,
    private val solicitudesDeTarjeta: SolicitudesDeTarjetaStore,
    private val maquina: MaquinaDeEfectivo,
    private val cobrosEnMaquinaDao: CobroEnMaquinaDao,
    private val conexion: ConnectivityMonitor,
    private val memoria: MemoriaDelChecador? = null,
    private val paquetes: com.avoqado.pos.customers.data.PendingGrantQueue? = null,
    private val pagarDespues: com.avoqado.pos.payment.data.PayLaterQueue? = null,
    private val cancelaciones: com.avoqado.pos.payment.data.CancelacionDeCobroCoordinator? = null,
) : FuenteDelCandado {
    override fun ajuste() = tpvSettingsRepository.bloqueoDePantalla.value
    override fun sesion() = secureStorage.sesionDelCandado
    override fun sello() = secureStorage.generacion
    override fun nombre(): String =
        listOfNotNull(secureStorage.userFirstName, secureStorage.userLastName).joinToString(" ").trim()
            .ifBlank { secureStorage.userEmail.orEmpty() }
    override fun pinDeLaSesion() = secureStorage.pinDeLaSesion
    override fun verificador() = secureStorage.verificadorDePin
    override fun guardarVerificador(sello: Long, v: VerificadorDePin) = secureStorage.guardarVerificadorDePinSi(sello, v)
    override fun siLaVersionSigue(sid: String, version: String, efecto: () -> Unit) =
        secureStorage.siLaVersionDelPinSigue(sid, version, efecto)
    override fun intentos() = secureStorage.intentosDelCandado
    override fun guardarIntentos(i: IntentosDelCandado) = secureStorage.guardarIntentosDelCandado(i)

    /** Intentos con la terminal sin desenlace (en disco), cobros con saldo a medias y efectivo interrumpido que espera a una persona. */
    override suspend fun cobrosSinDesenlace(): Int {
        val conTarjeta = PendientesDeTarjeta.leer(secureStorage.pendingCardChargesJson).count { !it.cobrado }
        val conSaldo = secureStorage.venueId?.let { solicitudesDeTarjeta.delNegocio(it).size } ?: 0
        return conTarjeta + conSaldo + paymentSyncService.sinConfirmarPorRevisar()
    }

    /**
     * Un folio abierto (`EN_CURSO`) o una duda (`ESPERANDO`: también la que la recuperación dejó al reiniciar) cuya resolución todavía
     * puede llegar a esta PC, o la máquina cobrando ahora. Lo de memoria al final: es lo que cambia primero cuando la cajera inicia el
     * cobro (Codex bloqueo r1 #2).
     */
    override suspend fun maquinaCobrando(): Boolean =
        cobrosEnMaquinaDao.puedenFrenar().any {
            it.estado == EstadoDelIntento.EN_CURSO || (it.estado == EstadoDelIntento.ESPERANDO && esperaSuResolucion(it))
        } || maquina.cobrandoAhora()

    /**
     * La misma regla con que la PC sigue preguntando por una duda (`SubidaDeLaMaquina.consultable`): una de OTRA PC o que el SERVIDOR
     * guardó sólo como incidencia ya no espera nada aquí, y no deja la caja sin taparse para siempre (Codex bloqueo r2).
     */
    private fun esperaSuResolucion(fila: CobroEnMaquinaEntity) = !fila.esDeOtraPc() && !fila.esIncidenciaSinDuda()

    override suspend fun paraElRelevo(): ParaElRelevo =
        paraElRelevo(paymentSyncService, syncOutbox, secureStorage, cashDrawerRepository, wasteSyncCoordinator, memoria, paquetes, pagarDespues, cancelaciones)

    override suspend fun prepararRelevo() = wasteSyncCoordinator.vaciarAntesDeCerrarSesion(secureStorage.userId)

    override suspend fun destapar(pin: String, puedeRelevo: Boolean, huella: HuellaDelPin?, conservar: Boolean, laCajitaSigue: (() -> Boolean)?) =
        authRepository.destaparPantalla(pin, puedeRelevo, huella, conservar, laCajitaSigue)

    override fun enLinea() = conexion.isOnline()

    override suspend fun aprender(pin: String) = authRepository.aprenderPinDelCandado(pin)

    override suspend fun alEntrarOtraPersona() = alEntrarConPin(posModeManager, addonsManager, avisosDeCambioDeMesa)
}
