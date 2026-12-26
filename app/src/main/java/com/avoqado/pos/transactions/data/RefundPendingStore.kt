package com.avoqado.pos.transactions.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.transactions.data.model.DEVOLVER_CON_SALDO
import com.avoqado.pos.transactions.data.model.esRechazoDefinitivoDeSaldo
import com.avoqado.pos.transactions.presentation.formatRefundError
import com.avoqado.pos.transactions.presentation.exchange.TextosCambio
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import javax.inject.Inject
import javax.inject.Singleton

private val Context.refundPendingDataStore by preferencesDataStore(name = "refund_pending")

/**
 * Un reembolso ya mandado (o por mandar) cuya respuesta no consta: el cuerpo EXACTO, su llave y el nombre de QUIEN lo pidió
 * ([staffName], de la sesión al tocar «Reembolsar»), sólo para el aviso. [orderId] es su cuenta, [importeCents] lo que decía el botón y
 * [aviso] lo que se dice si sale bien, y [conQue] con qué se devolvió, para quien entrega el dinero; [porFuera] = eso no lo mueve Avoqado ni
 * sale de la caja, sólo se registra. Los de una versión anterior no traen lo opcional; el `staffId` que guardaba una versión vieja se ignora al leer (`ignoreUnknownKeys`).
 */
@Serializable
data class PendingRefund(val venueId: String, val paymentId: String, val body: String, val idempotencyKey: String,
                         val staffName: String? = null, val orderId: String? = null, val importeCents: Int? = null, val aviso: String? = null,
                         val conQue: String? = null, val porFuera: Boolean = false) {
    /** Con qué se devuelve, como viaja en el cuerpo. */
    val refundMethod: String? get() = runCatching { jsonReembolsos.decodeFromString(AssociatedRefundRequest.serializer(), body).refundMethod }.getOrNull()
    val aSaldo: Boolean get() = refundMethod == DEVOLVER_CON_SALDO
}

/** El aviso del pendiente: cuánto y de quién es, si se sabe. */
fun avisoDelPendiente(pending: PendingRefund): String = listOfNotNull(
    "Reembolso", pending.importeCents?.let { "de ${formatMoneyFromCents(it)}" }, "a saldo a favor".takeIf { pending.aSaldo }, "sin confirmar",
    pending.staffName?.takeIf { it.isNotBlank() }?.let { "(lo pidió $it)" },
).joinToString(" ")

/**
 * Los reembolsos sin confirmar (spec 2026-10-30 §7, Codex r1 h4; desde hz:801a9cf9:D2 todos, no sólo a saldo a favor), en disco como
 * `ExchangePendingStore`. Se guardan ANTES del POST. Opción A (founder, 2-nov): al abrir la venta NO se reenvía nada; el detalle lo
 * muestra y sólo «Confirmar estado» (un toque humano, con la sesión de quien toca) lo reenvía con la MISMA llave (el SERVIDOR reconoce la
 * repetición y no devuelve dos veces). Uno por cuenta: el de cualquiera de sus cobros frena a los demás. Espejo de `RefundPendingStore.swift`.
 */
@Singleton
class RefundPendingStore internal constructor(private val dataStore: DataStore<Preferences>) {
    @Inject constructor(@ApplicationContext context: Context) : this(context.refundPendingDataStore)
    private fun key(venue: String, payment: String) = stringPreferencesKey("$venue:$payment")

    /** El de ese cobro o, si no, el de otro cobro de la misma cuenta. */
    suspend fun pendiente(venue: String, payment: String, order: String? = null): PendingRefund? = dataStore.data.first().buscar(venue, payment, order)

    /** Todos los de la sucursal, para avisar en la lista de Ventas. Uno ilegible no esconde a los demás. */
    suspend fun deLaSucursal(venue: String): List<PendingRefund> = dataStore.data.first().asMap().values
        .mapNotNull { runCatching { jsonReembolsos.decodeFromString<PendingRefund>(it as String) }.getOrNull() }.filter { it.venueId == venue }

    private fun Preferences.buscar(venue: String, payment: String, order: String?): PendingRefund? =
        this[key(venue, payment)]?.let { jsonReembolsos.decodeFromString<PendingRefund>(it) }
            // Uno ilegible de otra venta no frena a ésta.
            ?: order?.let { cuenta ->
                asMap().values.firstNotNullOfOrNull { guardado ->
                    runCatching { jsonReembolsos.decodeFromString<PendingRefund>(guardado as String) }.getOrNull()?.takeIf { it.venueId == venue && it.orderId == cuenta }
                }
            }

    /** Nunca empieza otro con un pendiente de OTRA llave en la cuenta: ése puede estar escrito en el servidor. */
    suspend fun guardar(pending: PendingRefund) {
        dataStore.edit { prefs ->
            val old = prefs.buscar(pending.venueId, pending.paymentId, pending.orderId)
            if (old != null && old.idempotencyKey != pending.idempotencyKey) throw OtroReembolsoSinConfirmar()
            prefs[key(pending.venueId, pending.paymentId)] = jsonReembolsos.encodeToString(pending)
        }
    }

    /** Sólo borra si lo guardado es ESE envío (misma llave). */
    suspend fun borrar(pending: PendingRefund) {
        dataStore.edit { prefs ->
            val key = key(pending.venueId, pending.paymentId)
            val old = prefs[key]?.let { jsonReembolsos.decodeFromString<PendingRefund>(it) }
            if (old?.idempotencyKey == pending.idempotencyKey) prefs.remove(key)
        }
    }
}

/** Ya hay en el aparato un reembolso de esa cuenta con OTRA llave: no se pisa (puede estar escrito en el servidor). */
class OtroReembolsoSinConfirmar : IllegalStateException("Hay otro reembolso sin confirmar")

/** El desenlace de mandar (o reenviar) un reembolso. */
sealed interface DesenlaceDeReembolso {
    /** El servidor lo escribió (o reconoció la llave y contestó lo de la primera vez): lo pendiente se borró. */
    data class Hecho(val data: AssociatedRefundData) : DesenlaceDeReembolso
    /**
     * No se hizo nada: lo pendiente se borró y la cajera corrige con lo capturado. [definitivo]: el SERVIDOR vio la venta y lo que se enseña ya
     * no vale. [consta] = false sólo en lo que no se guarda ([enviarSinGuardar]): no se sabe si se hizo.
     */
    data class Rechazado(val mensaje: String, val code: String?, val definitivo: Boolean = true, val consta: Boolean = true) : DesenlaceDeReembolso
    /** No consta: lo pendiente se CONSERVA y «Confirmar estado» lo reenvía con la misma llave. */
    data class Pendiente(val mensaje: String) : DesenlaceDeReembolso
    /** Ya había otro sin confirmar de esa venta (otra llave): no se mandó nada; el detalle lo muestra y se confirma ése primero. */
    data object OtroPendiente : DesenlaceDeReembolso
    /** No se pudo guardar en el aparato: no se mandó nada. */
    data object GuardadoFallido : DesenlaceDeReembolso
}

/** Qué decirle a la cajera cuando lo pendiente se conserva. */
fun mensajeDeReembolsoPendiente(status: Int?, code: String?, mensaje: String?): String = when {
    code == "IDEMPOTENCY_KEY_REUSED" -> TextosCambio.REEMBOLSO_LLAVE_REUSADA
    status == 403 -> TextosCambio.REEMBOLSO_PIDE_GERENTE
    status != null && status in 400..499 && status !in setOf(401, 408, 429) && !mensaje.isNullOrBlank() -> mensaje
    else -> TextosCambio.REEMBOLSO_NO_CONFIRMADO
}

/**
 * Manda lo pendiente con SU cuerpo y SU llave. Borra sólo con éxito o si consta que no se hizo ([noSeHizo]), con el eco de su petición.
 * Siempre lo pide una persona («Reembolsar», «Confirmar estado»): va en primer plano y un 403 puede pedir
 * el PIN de gerente, que reenvía AHÍ la misma petición con la misma llave (su consentimiento).
 *
 * 🔴 Al confirmar, un 403 NUNCA borra lo pendiente, ni con el eco (Opción A, Codex apps r7 #2): el SERVIDOR revisa el permiso ANTES de
 * reconocer la llave, así que un 403 no prueba que no se escribió (el gerente autorizó con PIN, se perdió la respuesta y quien reabre no
 * tiene permiso). Se conserva y se pide que lo confirme un gerente. En el [primero] sí lo prueba, menos a saldo a favor, que sigue igual.
 */
suspend fun enviarReembolsoPendiente(
    repo: RefundRepository, store: RefundPendingStore, pending: PendingRefund, sello: Long? = null, primero: Boolean = false,
): DesenlaceDeReembolso {
    val resultado = repo.enviarCuerpo(pending.paymentId, pending.body, sello)
    resultado.getOrNull()?.let { borrarALoMejor(store, pending); return DesenlaceDeReembolso.Hecho(it) }
    val e = resultado.exceptionOrNull()
    if (e is CancellationException) throw e
    // Un rechazo sin el eco de SU X-Correlation-ID (un proxy, un portal, un túnel) se trata como la red: lo pendiente se conserva.
    val api = (e as? RefundApiException)?.takeIf { it.delServidor }
    // El primero que nunca salió no se hizo, tampoco a saldo a favor: ahí sigue la hoja con lo capturado.
    if (pending.aSaldo && !(primero && e != null && nuncaSalio(e))) {
        if (api != null && esRechazoDefinitivoDeSaldo(api.statusCode, api.code)) {
            if (!borrarALoMejor(store, pending)) return SIGUE_GUARDADO
            return DesenlaceDeReembolso.Rechazado(api.message.ifBlank { TextosCambio.REEMBOLSO_NO_CONFIRMADO }, api.code)
        }
    } else if (e != null && noSeHizo(e, primero)) {
        if (!borrarALoMejor(store, pending)) return SIGUE_GUARDADO
        return DesenlaceDeReembolso.Rechazado(textoDeQueNoSeHizo(e, pending.refundMethod), api?.code, definitivo = api?.esDefinitivo == true)
    }
    return DesenlaceDeReembolso.Pendiente(mensajeDeReembolsoPendiente(api?.statusCode, api?.code, api?.message))
}

/** No se hizo, pero el disco no lo soltó: «Confirmar estado» SÍ lo haría, así que se dice y la venta lo sigue enseñando. */
private val SIGUE_GUARDADO = DesenlaceDeReembolso.Pendiente(TextosCambio.REEMBOLSO_SIGUE_GUARDADO)

/** ¿Consta que no se hizo? Un envío que nunca conectó sólo lo prueba si fue el [primero]: al confirmar, la duda es del anterior. */
private fun noSeHizo(e: Throwable, primero: Boolean): Boolean =
    if (primero) (e as? RefundApiException)?.noEntro == true || nuncaSalio(e) else (e as? RefundApiException)?.esDefinitivo == true

private fun nuncaSalio(e: Throwable): Boolean = e is SesionSinRenovar || e is ReembolsoNoSalio

private fun textoDeQueNoSeHizo(e: Throwable, refundMethod: String?): String = when {
    // Alguien lo rehízo por otro lado: que nadie entregue el dinero dos veces.
    (e as? RefundApiException)?.code == "PACK_NEW_REFUND" -> TextosCambio.REEMBOLSO_YA_HAY_OTRO
    // La marca del SERVIDOR dura 3 minutos y nadie le avisa que allá lo cancelaron.
    (e as? RefundApiException)?.code == "STORE_CREDIT_TERMINAL_REFUND_IN_PROGRESS" -> TextosCambio.REEMBOLSO_ESPERA_A_LA_TERMINAL
    e is RefundApiException -> formatRefundError(e, refundMethod)
    // `servidor:` quiere decir que sí hay red y que contestó (ver D3): ahí no se dice «Sin conexión».
    e is SesionSinRenovar && e.motivo.startsWith("servidor:") -> TextosCambio.REEMBOLSO_NO_SALIO
    else -> TextosCambio.REEMBOLSO_NO_SALIO_SIN_RED
}

/** Donde nadie lo puede guardar (la devolución completa de una tarjeta de regalo): sale tal cual y la hoja dice qué pasó. */
suspend fun enviarSinGuardar(repo: RefundRepository, pending: PendingRefund): DesenlaceDeReembolso =
    repo.enviarCuerpo(pending.paymentId, pending.body).fold({ DesenlaceDeReembolso.Hecho(it) }) { e ->
        if (e is CancellationException) throw e
        val api = e as? RefundApiException
        DesenlaceDeReembolso.Rechazado(formatRefundError(e, pending.refundMethod), api?.code, definitivo = api?.esDefinitivo == true, consta = noSeHizo(e, primero = true))
    }

/**
 * Borrar después del desenlace es a lo mejor posible (como el `try?` de iOS): si el disco falla, lo pendiente se queda y «Confirmar
 * estado» lo reenvía con la misma llave; el SERVIDOR repite la respuesta. Nunca tumba la app.
 */
private suspend fun borrarALoMejor(store: RefundPendingStore, pending: PendingRefund): Boolean =
    try {
        store.borrar(pending)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w("💸 RefundPending", "No se pudo borrar el reembolso pendiente", e)
        false
    }

/** El envío: guarda ANTES de tocar la red y manda. Si no se pudo guardar, no se manda nada. */
class EnvioDeReembolso(private val repo: RefundRepository, private val store: RefundPendingStore) {
    suspend fun enviar(pending: PendingRefund, sello: Long? = null): DesenlaceDeReembolso {
        try {
            store.guardar(pending)
        } catch (e: CancellationException) {
            throw e
        } catch (_: OtroReembolsoSinConfirmar) {
            return DesenlaceDeReembolso.OtroPendiente
        } catch (_: Exception) {
            return DesenlaceDeReembolso.GuardadoFallido
        }
        return enviarReembolsoPendiente(repo, store, pending, sello, primero = true)
    }
}
