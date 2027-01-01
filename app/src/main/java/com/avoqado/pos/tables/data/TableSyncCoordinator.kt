package com.avoqado.pos.tables.data

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.data.network.CargaDeFondo
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.cuentaNacida
import com.avoqado.pos.tables.domain.cobroEnOtraCuenta
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "🔁 TableSync"

/**
 * Offline-first Corte B — escucha los acks del [SyncOutbox] y reconcilia el
 * estado de mesas del POS:
 *
 * - Ack de OPEN_TABLE (o de SPLIT_ORDER, la cuenta que se separó): promueve la
 *   sesión provisional (UUID local → orderId real del server) y refresca el plano.
 * - Ack de cualquier intent de mesa: refresca el plano para que el POS pinte
 *   la verdad del server (server reconciliation — lo local se rebasea).
 *
 * Los REJECTED solo se loguean aquí: el contador de cuarentena visible vive en
 * SyncOutbox.rejectedCount y la UI lo muestra; jamás se descartan en silencio.
 */
@Singleton
class TableSyncCoordinator @Inject constructor(
    private val outbox: SyncOutbox,
    private val tableSession: TableSession,
    private val repository: TableServiceRepository,
    private val secureStorage: SecureStorage,
    private val intents: SyncIntentDao,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /**
     * D20: tras un rechazo, el plano se relee APARTE y de uno en uno (Codex r1 #9): esperar el GET aquí frenaría la entrega de acuses y,
     * con el búfer lleno, la cola entera. Varios rechazos seguidos piden una sola lectura.
     */
    private val releerPlano = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.CONFLATED).also { canal ->
        // Codex r2 #1: si mientras esperaba se cambió de sucursal, no se relee la anterior (cargaría su plano en la nueva).
        scope.launch { for (venueId in canal) if (secureStorage.venueId == venueId) runCatching { releer(venueId) } }
    }
    private var started = false

    /**
     * El plano que se relee solo, cuando la cola sube al volver la red. En fondo (hz:7f6c365e:D3): la mesa la abrió el mesero, pero ya puede estar
     * en pantalla la de cocina, y su 403 le abría el PIN de gerente «Para ver las mesas» sin haber tocado nada.
     */
    private suspend fun releer(venueId: String) = withContext(CargaDeFondo.enElContexto) { repository.refresh(venueId) }

    fun onSessionChanged() { tableSession.sincronizarContexto(secureStorage.userId, secureStorage.venueId) }
    fun onSessionInvalidated() { tableSession.clear() }

    fun start() {
        onSessionChanged()
        if (started) return
        started = true
        scope.launch {
            outbox.acks.collect { ack ->
                runCatching { handle(ack) }.onFailure { Log.e(TAG, "❌ ack handler: ${it.message}") }
            }
        }
    }

    internal suspend fun handle(ack: com.avoqado.pos.core.data.sync.SyncAck) {
        // hz:0555ee15:D28: antes de mirar quién está en la caja: la cocina tiene que enterarse aunque ya haya entrado otra persona.
        if (ack.isAcked && ack.tipo == "CANCEL_ORDER") {
            val cuenta = ack.result?.get("orderId")?.jsonPrimitive?.contentOrNull
            val sucursal = secureStorage.venueId
            if (cuenta != null && sucursal != null) repository.cuentaCanceladaPorLaCola(sucursal, cuenta)
        }
        // Null is compatibility for manual fixtures; SyncOutbox tags every real emission.
        val sessionEpoch = ack.contextoDeSesion ?: tableSession.contextoActual()
        if (tableSession.contextoActual() != sessionEpoch) return
        if (!ack.isAcked) {
            Log.w(TAG, "🚫 Intent rechazado (${ack.errorCode}): ${ack.message}")
            // D8 (Codex r2 #1): si era de una mesa soltada sin red, vuelve a verse ocupada ya, aunque se vaya otra vez el internet.
            secureStorage.venueId?.let { venueId ->
                repository.reconciliarMarcasSinRed(venueId)
                // D20 (hz:0c7658c1:D20): con red, el plano se rebasea al SERVIDOR: una mesa cuya apertura sin red rechazó deja de
                // verse «Por sincronizar». Sin red el refresco falla y todo queda como estaba.
                if (ack.status == SyncIntentEntity.STATUS_REJECTED) releerPlano.trySend(venueId)
            }
            return
        }
        val result = ack.result ?: return
        val venueId = secureStorage.venueId ?: return
        val type = intents.preparationStatuses(venueId, listOf(ack.id)).singleOrNull()?.type
        // Preparation revisions belong to kitchen items, never to the table order.
        if (type == SyncIntentTypes.KDS_ITEM_PROGRESS || type == SyncIntentTypes.KDS_TICKET_MARK) return
        if (secureStorage.venueId != venueId || tableSession.contextoActual() != sessionEpoch) return
        val localOrderId = result["localOrderId"]?.jsonPrimitive?.contentOrNull
        val orderId = result["orderId"]?.jsonPrimitive?.contentOrNull
        val version = result["version"]?.jsonPrimitive?.intOrNull

        cuentaNacida(result)?.let {
            Log.d(TAG, "⬆️ Promoviendo sesión provisional ${it.local} → ${it.real}")
            tableSession.promoteProvisional(venueId, it.local, it.real, it.folio, it.version, sessionEpoch)
        }
        val ids = setOfNotNull(orderId, localOrderId)
        // hz:14c40593:D4 (A10): su saldo y su versión son los de la cuenta donde entró, no los de la que se cobró.
        val enOtraCuenta = if (type == SyncIntentTypes.PAY_CASH) cobroEnOtraCuenta(result) else null
        if (enOtraCuenta != null) {
            repository.avisarAlPlano(enOtraCuenta)
            tableSession.confirmarCambio(venueId, ids, null, null, sessionEpoch)
        } else if (ids.isNotEmpty()) {
            val remaining = if (type == SyncIntentTypes.PAY_CASH) result["remainingBalanceCents"]?.jsonPrimitive?.intOrNull else null
            if (remaining == 0) tableSession.finalizar(venueId, ids, sessionEpoch)
            else tableSession.confirmarCambio(venueId, ids, version, remaining, sessionEpoch)
        }

        // Server reconciliation: el plano se rebasea a la verdad del server.
        releer(venueId)
    }

    companion object {
        /** Tipos cuyo ack toca mesas (por si se filtra a futuro). */
        val TABLE_TYPES = setOf(SyncIntentTypes.OPEN_TABLE, SyncIntentTypes.ADD_ITEMS, SyncIntentTypes.PAY_CASH)
    }
}
