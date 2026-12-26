package com.avoqado.pos.transactions.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.transactions.data.model.DEVOLVER_CON_SALDO
import com.avoqado.pos.transactions.data.model.esRechazoDefinitivoDeSaldo
import com.avoqado.pos.transactions.presentation.ReembolsoEnPantalla
import com.avoqado.pos.transactions.presentation.formatRefundError
import com.avoqado.pos.transactions.presentation.exchange.TextosCambio
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.util.concurrent.ConcurrentHashMap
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

    /** «Quién lo pidió» (para el aviso): el nombre de la sesión de ahora, al tocar «Reembolsar». */
    fun loPide(sesion: SecureStorage): PendingRefund =
        copy(staffName = listOfNotNull(sesion.userFirstName, sesion.userLastName).joinToString(" ").trim().ifEmpty { null })
}

/** El aviso del pendiente: cuánto y de quién es, si se sabe. */
fun avisoDelPendiente(pending: PendingRefund): String = listOfNotNull(
    "Reembolso", pending.importeCents?.let { "de ${formatMoneyFromCents(it)}" }, "a saldo a favor".takeIf { pending.aSaldo }, "sin confirmar",
    pending.staffName?.takeIf { it.isNotBlank() }?.let { "(lo pidió $it)" },
).joinToString(" ")

/**
 * Los reembolsos sin confirmar (spec 2026-10-30 §7, Codex r1 h4; desde hz:801a9cf9:D2 todos, no sólo a saldo a favor), en disco como
 * `ExchangePendingStore`. Se guardan ANTES del POST. El que se hizo se borra cuando alguien LEE cómo quedó ([ReembolsoEnPantalla.leido]): si la
 * app muere o cambia la persona antes, la venta sigue diciendo que falta confirmar, y confirmarlo no devuelve dos veces. El que NO se hizo se
 * borra en cuanto se sabe: ahí «Confirmar estado» lo haría por primera vez. Opción A (founder, 2-nov): al abrir la venta NO se reenvía nada; el
 * detalle lo muestra y sólo «Confirmar estado» (un toque humano, con la sesión de quien toca) lo reenvía con la MISMA llave (el SERVIDOR reconoce la
 * repetición y no devuelve dos veces). Uno por cuenta: el de cualquiera de sus cobros frena a los demás. Espejo de `RefundPendingStore.swift`.
 */
@Singleton
class RefundPendingStore internal constructor(private val dataStore: DataStore<Preferences>) {
    @Inject constructor(@ApplicationContext context: Context) : this(context.refundPendingDataStore)
    private fun key(venue: String, payment: String) = stringPreferencesKey("$venue:$payment")
    private fun leer(guardado: Any?): PendingRefund? = runCatching { jsonReembolsos.decodeFromString<PendingRefund>(guardado as String) }.getOrNull()
    private val PendingRefund.sigue get() = idempotencyKey !in resueltas

    /** El último envío de cada llave: sólo ése sabe si su «no se hizo» todavía cuenta. */
    private val ultimos = ConcurrentHashMap<String, Intento>()
    /** Llaves que ya no hay que confirmar. Aunque el disco no las suelte, aquí ya no salen; el siguiente cambio que sí entre las quita. */
    private val resueltas: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Un envío de lo guardado. [nuevo]: no estaba. El que ya estaba pudo salir antes, y lo que le pase a este intento no prueba nada de aquél. */
    class Intento(val nuevo: Boolean)

    /** El de ese cobro o, si no, el de otro cobro de la misma cuenta. */
    suspend fun pendiente(venue: String, payment: String, order: String? = null): PendingRefund? = dataStore.data.first().buscar(venue, payment, order)

    /** Todos los de la sucursal, para avisar en la lista de Ventas. Uno ilegible no esconde a los demás. */
    suspend fun deLaSucursal(venue: String): List<PendingRefund> = dataStore.data.first().asMap().values
        .mapNotNull(::leer).filter { it.venueId == venue && it.sigue }

    private fun Preferences.buscar(venue: String, payment: String, order: String?): PendingRefund? =
        this[key(venue, payment)]?.let { jsonReembolsos.decodeFromString<PendingRefund>(it) }?.takeIf { it.sigue }
            // Uno ilegible de otra venta no frena a ésta.
            ?: order?.let { cuenta ->
                asMap().values.firstNotNullOfOrNull { guardado -> leer(guardado)?.takeIf { it.venueId == venue && it.orderId == cuenta && it.sigue } }
            }

    /** Nunca empieza otro con un pendiente de OTRA llave en la cuenta: ése puede estar escrito en el servidor. */
    suspend fun guardar(pending: PendingRefund): Intento {
        lateinit var intento: Intento
        dataStore.edit { prefs ->
            val old = prefs.buscar(pending.venueId, pending.paymentId, pending.orderId)
            if (old != null && old.idempotencyKey != pending.idempotencyKey) throw OtroReembolsoSinConfirmar()
            intento = Intento(nuevo = old == null)
            ultimos[pending.idempotencyKey] = intento
            resueltas -= pending.idempotencyKey
            prefs.quitarResueltas()
            prefs[key(pending.venueId, pending.paymentId)] = jsonReembolsos.encodeToString(pending)
        }
        return intento
    }

    /**
     * Ya no hay qué confirmar de [pending]. Con [de], sólo si fue su último envío: si otra persona lo mandó después con la misma llave, el «no»
     * que llega tarde no quita lo que ella está confirmando.
     */
    suspend fun borrar(pending: PendingRefund, de: Intento? = null) {
        dataStore.edit { prefs ->
            if (de == null || ultimos[pending.idempotencyKey] === de) resueltas += pending.idempotencyKey
            prefs.quitarResueltas()
        }
    }

    private fun MutablePreferences.quitarResueltas() = asMap().filterValues { leer(it)?.sigue == false }.keys.forEach { remove(it) }
}

/** Ya hay en el aparato un reembolso de esa cuenta con OTRA llave: no se pisa (puede estar escrito en el servidor). */
class OtroReembolsoSinConfirmar : IllegalStateException("Hay otro reembolso sin confirmar")

/** El desenlace de mandar (o reenviar) un reembolso. */
sealed interface DesenlaceDeReembolso {
    /** El servidor lo escribió (o reconoció la llave y contestó lo de la primera vez). */
    data class Hecho(val data: AssociatedRefundData) : DesenlaceDeReembolso
    /** No se hizo nada: la cajera corrige con lo capturado. [definitivo]: el SERVIDOR vio la venta y lo que se enseña ya no vale. */
    data class Rechazado(val mensaje: String, val code: String?, val definitivo: Boolean = true) : DesenlaceDeReembolso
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
 * Manda lo pendiente con SU cuerpo y SU llave. Que no se hizo sólo se dice si consta ([noSeHizo]), con el eco de su petición.
 * Siempre lo pide una persona («Reembolsar», «Confirmar estado»): va en primer plano y un 403 puede pedir
 * el PIN de gerente, que reenvía AHÍ la misma petición con la misma llave (su consentimiento).
 *
 * 🔴 Al confirmar, un 403 NUNCA borra lo pendiente, ni con el eco (Opción A, Codex apps r7 #2): el SERVIDOR revisa el permiso ANTES de
 * reconocer la llave, así que un 403 no prueba que no se escribió (el gerente autorizó con PIN, se perdió la respuesta y quien reabre no
 * tiene permiso). Se conserva y se pide que lo confirme un gerente. En el [primero] sí lo prueba, menos a saldo a favor, que sigue igual.
 */
suspend fun enviarReembolsoPendiente(
    repo: RefundRepository, pending: PendingRefund, sello: Long? = null, primero: Boolean = false,
): DesenlaceDeReembolso {
    val resultado = repo.enviarCuerpo(pending.paymentId, pending.body, sello)
    resultado.getOrNull()?.let { return DesenlaceDeReembolso.Hecho(it) }
    val e = resultado.exceptionOrNull()
    if (e is CancellationException) throw e
    // Un rechazo sin el eco de SU X-Correlation-ID (un proxy, un portal, un túnel) se trata como la red: lo pendiente se conserva.
    val api = (e as? RefundApiException)?.takeIf { it.delServidor }
    // El primero que nunca salió no se hizo, tampoco a saldo a favor: ahí sigue la hoja con lo capturado.
    if (pending.aSaldo && !(primero && e != null && nuncaSalio(e))) {
        if (api != null && esRechazoDefinitivoDeSaldo(api.statusCode, api.code))
            return DesenlaceDeReembolso.Rechazado(api.message.ifBlank { TextosCambio.REEMBOLSO_NO_CONFIRMADO }, api.code)
    } else if (e != null && noSeHizo(e, primero)) {
        return DesenlaceDeReembolso.Rechazado(textoDeQueNoSeHizo(e, pending.refundMethod), api?.code, definitivo = api?.esDefinitivo == true)
    }
    return DesenlaceDeReembolso.Pendiente(mensajeDeReembolsoPendiente(api?.statusCode, api?.code, api?.message))
}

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

/** Borrar es a lo mejor posible (como el `try?` de iOS): si el disco falla, esta app ya no lo enseña y nunca se cae. */
suspend fun borrarALoMejor(store: RefundPendingStore, pending: PendingRefund, de: RefundPendingStore.Intento? = null) {
    try {
        store.borrar(pending, de)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w("💸 RefundPending", "No se pudo borrar el reembolso pendiente", e)
    }
}

/** El envío: guarda ANTES de tocar la red y manda. Si no se pudo guardar, no se manda nada; en un [reenvio] ya estaba guardado y sale igual. */
class EnvioDeReembolso(private val repo: RefundRepository, private val store: RefundPendingStore) {
    suspend fun enviar(pending: PendingRefund, sello: Long? = null, reenvio: Boolean = false): DesenlaceDeReembolso {
        val intento = try {
            store.guardar(pending)
        } catch (e: CancellationException) {
            throw e
        } catch (_: OtroReembolsoSinConfirmar) {
            return DesenlaceDeReembolso.OtroPendiente
        } catch (_: Exception) {
            if (!reenvio) return DesenlaceDeReembolso.GuardadoFallido
            null
        }
        val desenlace = enviarReembolsoPendiente(repo, pending, sello, primero = !reenvio && intento?.nuevo == true)
        // No se hizo: no queda nada que confirmar, y otra persona no debe hacerlo por primera vez creyendo que sólo pregunta (Codex r9 #1 y #2).
        if (desenlace is DesenlaceDeReembolso.Rechazado) borrarALoMejor(store, pending, intento)
        return desenlace
    }
}
