package com.avoqado.pos.tables.data

import com.avoqado.pos.tables.domain.etiquetaDeMesa
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * TABLE_SERVICE (PRO) — the active table context that wraps the NORMAL selling
 * flow (Square-style: a table is not a separate register, it's a check the
 * regular register is working on).
 *
 * Mirrors the [com.avoqado.pos.pos.data.ClassCheckoutSeed] hand-off pattern:
 * a singleton the Mesas screen writes and the Checkout/Payment screens read.
 * When no session is active every existing flow is byte-identical.
 *
 * Modes:
 * - [Mode.ORDERING]: the cart's CTA becomes "Enviar a cocina" — items picked
 *   with the normal grid/modifiers are appended to the table's open order and
 *   fired as per-station comandas.
 * - [Mode.PAYING]: the payment flow pays the EXISTING table order (no new
 *   order is created) and the table is released on completion.
 */
@Singleton
class TableSession @Inject constructor() {

    /**
     * hz:26a49023:D5: ids de cargos y descuentos que el SERVIDOR ya confirmó quitados. Vive aquí y no en la pantalla porque al salir y
     * volver a entrar a la mesa la copia guardada puede traer todavía la fila vieja. Los ids no se reusan.
     */
    val botonesQuitados = MutableStateFlow(emptySet<String>())

    /**
     * hz:ffa5d034:D4: rondas confirmadas que una lectura buena de su cuenta ya reflejó: lo que esa cuenta no trajo, otra caja lo anuló. Aquí
     * y no en la pantalla por lo mismo de arriba: al reabrir la mesa, el borrador todavía lo trae.
     */
    var rondasYaLeidas = emptySet<String>()

    /**
     * hz:2ff61ccf:D3: los pagos que este aparato cobró en «Pagar», donde una persona puede pagar en dos formas. La cuenta no lo dice: el
     * SERVIDOR los guarda igual que los de «Dividir importe», que son de otra persona. Aquí por lo mismo de arriba.
     */
    var pagosDeLaMismaPersona = emptySet<String>()

    enum class Mode { ORDERING, PAYING }

    data class Active(
        val tableId: String,
        val tableNumber: String,
        val areaName: String?,
        val orderId: String,
        val orderNumber: String,
        /** Order.version at session start — optimistic concurrency for add-round. */
        val version: Int,
        /** Order total in cents at session start (PAYING mode seeds the cart with it). */
        val totalCents: Int,
        val mode: Mode,
        /** "Dividir la cuenta" from the check panel: the register auto-opens
         *  the split sheet on arrival (consumed once by CheckoutScreen). */
        val openSplitOnArrival: Boolean = false,
        /** Offline-first: la mesa se abrió SIN red — orderId es un UUID local
         *  hasta que el ack de OPEN_TABLE lo promueva al id real del server. */
        val isProvisional: Boolean = false,
        /** UUID de apertura sin red: el outbox puede seguir usándolo tras la promoción. */
        val localOrderId: String? = null,
        /** Valor de las rondas sin red, compartido aunque se recree el ViewModel. */
        val valorRondasSinRedCents: Int = 0,
        /** hz:28d26371:D2: de [valorRondasSinRedCents], los cobros por servicio de la cola. Se escriben juntos ([rehidratarSaldoSinRed]). */
        val cargosSinRedCents: Int = 0,
        /** Una apertura nueva tiene cero conocido; un resumen provisional reabierto no lo acredita. */
        val saldoSinRedConocido: Boolean = true,
        /** La cuenta cambió al estar en el piso: ningún cache acredita el saldo del servidor. */
        val requiereLecturaServidor: Boolean = false,
        /** Cargo de la cuenta garantizada sin abonos; un cambio de saldo o contexto lo invalida. */
        val serviceChargeCents: Int = 0,
        /** D4 (mesas40): «Atendió» del ticket = el mesero dueño de la cuenta, aunque cobre otra persona. Null ⇒ la sesión. */
        val meseroNombre: String? = null,
        /**
         * D5 · B1: el efectivo de esta mesa del SERVIDOR va por la cola de mesas (`PAY_CASH { orderId }`, detrás de sus rondas), como
         * una provisional; tarjeta, «otra forma» y saldo de regalo en gris. Sólo la prende `preparePagar` (B2b, piloto) ANTES de abrir el
         * cobro; la quitan volver al piso y `finalizar`. Un ACK a media pantalla no la quita. Apagada (siempre en B1), todo como antes.
         */
        val cobroSinRed: Boolean = false,
        /** Cuenta con nombre: la mesa es una ficha de barra («Barra N»); la cuenta se llama [nombreDeCuenta], no «Mesa N». */
        val esFicha: Boolean = false,
        /** El nombre de la cuenta («Juan»), guardado desde el toque: tarjeta, comanda, MARCHAR, pre-cuenta y ticket lo dicen sin red. */
        val nombreDeCuenta: String? = null,
        /**
         * hz:14c40593:D4 (A10): la `version` de la lectura del SERVIDOR de la que sale [totalCents], aunque encima lleve cosas de la cola. null =
         * no hubo lectura (o el importe vino de otro lado): el cobro no la manda. Nunca el 1 por default de [version].
         */
        val versionVista: Int? = null,
        /**
         * hz:14c40593:D4 (H71): [cobroSinRed] lo prendió una separación de esta cuenta que sigue en la cola, no el piloto: se cobra en la
         * pantalla de siempre, como la cuenta nueva. Sólo vale junto con [cobroSinRed]; los dos se ponen al tocar «Pagar».
         */
        val cobroPorSeparacion: Boolean = false,
    ) {
        /** «Juan» (ficha con nombre), «Barra 7» (ficha sin nombre) o «Mesa 5»: lo que dicen la comanda, los avisos y los impresos. */
        val etiqueta: String get() = etiquetaDeMesa(tableNumber, esFicha, nombreDeCuenta)
        val label: String get() = etiqueta + (areaName?.let { " · $it" } ?: "")
        val idsDeLaOrden: Set<String> get() = setOfNotNull(orderId, localOrderId)
        /** Esta misma cuenta como está ahora: abierta sin internet cambia de id y de folio al sincronizar. Si [viva] es otra, ésta. */
        fun alDia(viva: Active?): Active = viva?.takeIf { orderId in it.idsDeLaOrden } ?: this
    }

    /** hz:dcc82294:D6: lo que falta por leer de los cambios de las cuentas; lo dicen la mesa o el plano. */
    val avisos = AvisosDeMesa()

    private val lock = Any()
    private val _active = MutableStateFlow<Active?>(null)
    val active: StateFlow<Active?> = _active.asStateFlow()
    // Sólo memoria del proceso. No reconstruye dinero desde drafts, payloads o catálogo.
    private val estacionadas = mutableMapOf<Pair<String, String>, Active>()
    private val finalizadas = mutableSetOf<Pair<String, String>>()
    private var activeVenue: String? = null
    private var contexto: Pair<String?, String?>? = null
    private var epoch = 0L
    private val _contextEpoch = MutableStateFlow(0L)
    val contextEpoch: StateFlow<Long> = _contextEpoch.asStateFlow()
    // Un ACK idéntico también invalida una lectura anterior; epoch sigue siendo identidad.
    private var revision = 0L
    // Codex código r2 H3: cuántas veces se activó una cuenta ([start], [abrirDesdePiso]). Con el valor distingue «nunca entró a otra
    // mesa» de «entró y volvió a salir» (null → m13 → null). Aparte de `revision`: los acuses de la cola no la mueven.
    private var entradas = 0L
    fun contextoActual(): Long = synchronized(lock) { epoch }
    fun entradasActuales(): Long = synchronized(lock) { entradas }
    fun revisionParaPreCuenta(venueId: String, ids: Set<String>): Long? = synchronized(lock) {
        if (!acepta(venueId) || (activeVenue != null && activeVenue != venueId) || ids.any { (venueId to it) in finalizadas }) null else revision
    }
    fun idsParaPreCuenta(venueId: String, orderId: String): Set<String> = synchronized(lock) {
        val requested = setOf(orderId)
        if (!acepta(venueId)) return@synchronized requested
        val ids = requested.toMutableSet()
        _active.value?.takeIf { (activeVenue == null || activeVenue == venueId) && misma(it, requested) }
            ?.let { ids += it.idsDeLaOrden }
        estacionadas.forEach { (key, saved) ->
            if (key.first == venueId && misma(saved, requested)) ids += saved.idsDeLaOrden
        }
        ids.toSet()
    }
    private fun acepta(venueId: String) = contexto == null || contexto?.second == venueId
    private fun misma(session: Active, ids: Set<String>) = session.idsDeLaOrden.any { it in ids }

    fun sincronizarContexto(userId: String?, venueId: String?) = synchronized(lock) {
        val next = userId to venueId
        if (contexto != next) { clear(); contexto = next }
    }

    fun start(session: Active, venueId: String? = null) = synchronized(lock) {
        if (venueId != null && !acepta(venueId)) return@synchronized
        val previous = _active.value
        val owner = venueId ?: activeVenue?.takeIf { previous != null && misma(previous, session.idsDeLaOrden) }
            ?: contexto?.second
        revision++; entradas++
        _active.value = session
        activeVenue = owner
        if (owner != null) estacionadas.entries.removeAll { it.key.first == owner && misma(it.value, session.idsDeLaOrden) }
    }

    /** La respuesta de apertura no puede sustituir una cuenta activada mientras esperaba, ni reactivar una mesa ya dejada ([expectedEntradas]). */
    fun startIfCurrent(session: Active, expected: Active?, venueId: String, expectedEpoch: Long, expectedEntradas: Long): Boolean = synchronized(lock) {
        if(epoch != expectedEpoch || !acepta(venueId) || (activeVenue != null && activeVenue != venueId) || _active.value != expected ||
            entradas != expectedEntradas) return@synchronized false
        start(session, venueId)
        true
    }

    /** 🔴 hz:f240839f:D18: cambia la cuenta abierta en un solo paso. `start(current().copy(…))` la revivía si su cobro subía y la cerraba en medio. */
    fun cambiar(cambio: (Active) -> Active) = synchronized(lock) { _active.value?.let { start(cambio(it)) } }

    fun current(): Active? = synchronized(lock) { _active.value }
    fun sumarRondaSinRed(cents: Int) = synchronized(lock) {
        revision++
        _active.update { it?.copy(valorRondasSinRedCents = Math.addExact(it.valorRondasSinRedCents, cents.coerceAtLeast(0))) }
    }
    fun revisionActual(): Long = synchronized(lock) { revision }

    /** D5 · B2a: la mesa abierta sin red toma de disco el valor de sus rondas (manda sobre el de memoria), sólo si nada cambió al leerlo. */
    fun rehidratarSaldoSinRed(venueId: String, expected: Active, expectedRevision: Long, valorRondasCents: Int, cargosCents: Int = 0): Boolean = synchronized(lock) {
        if (!acepta(venueId) || (activeVenue != null && activeVenue != venueId) || revision != expectedRevision || _active.value != expected ||
            !expected.isProvisional || valorRondasCents < 0) return@synchronized false
        revision++
        _active.value = expected.copy(valorRondasSinRedCents = valorRondasCents, cargosSinRedCents = cargosCents, saldoSinRedConocido = true)
        true
    }
    fun updateVersion(version: Int) = synchronized(lock) { revision++; _active.update { it?.copy(version = version) } }
    fun updateRemaining(remainingCents: Int) = synchronized(lock) { revision++; _active.update { it?.copy(totalCents = remainingCents, versionVista = null, serviceChargeCents = 0) } }

    /** Reset de identidad/logout, no navegación. No borra el outbox ni el draft durable. */
    fun clear() = synchronized(lock) {
        epoch++; revision++
        _active.value = null; activeVenue = null; contexto = null
        estacionadas.clear(); finalizadas.clear()
        _contextEpoch.value = epoch
    }

    fun estacionar(venueId: String, expected: Active): Boolean = synchronized(lock) {
        if (!acepta(venueId) || (activeVenue != null && activeVenue != venueId) || _active.value != expected) return@synchronized false
        revision++
        val saved = expected.copy(mode = Mode.ORDERING, serviceChargeCents = 0, cobroSinRed = false,
            requiereLecturaServidor = expected.requiereLecturaServidor || !expected.isProvisional)
        estacionadas.entries.removeAll { it.key.first == venueId && misma(it.value, saved.idsDeLaOrden) }
        estacionadas[venueId to saved.orderId] = saved
        _active.value = null; activeVenue = null
        true
    }

    /** Sólo los callers del piso/selector llaman este método; start nunca restaura automáticamente. */
    fun abrirDesdePiso(venueId: String, resumen: Active): Active? = synchronized(lock) {
        if (!acepta(venueId)) return@synchronized null
        revision++; entradas++
        val live = _active.value?.takeIf { (activeVenue == null || activeVenue == venueId) && it.tableId == resumen.tableId && misma(it, resumen.idsDeLaOrden) }
        val entry = estacionadas.entries.firstOrNull { it.key.first == venueId && it.value.tableId == resumen.tableId && misma(it.value, resumen.idsDeLaOrden) }
        val wasFinalized = resumen.idsDeLaOrden.any { (venueId to it) in finalizadas }
        val restored = (live ?: entry?.value ?: resumen.copy(saldoSinRedConocido = !resumen.isProvisional,
            requiereLecturaServidor = resumen.requiereLecturaServidor || wasFinalized)).copy(mode = Mode.ORDERING, serviceChargeCents = 0, cobroSinRed = false)
        if (entry != null) estacionadas.remove(entry.key)
        _active.value = restored; activeVenue = venueId
        restored
    }

    fun requiereRevisarSaldo(venueId: String, ids: Set<String>): Boolean = synchronized(lock) {
        if (!acepta(venueId)) return@synchronized true
        val current = _active.value
        (current != null && (activeVenue == null || activeVenue == venueId) && misma(current, ids) &&
            current.mode != Mode.PAYING && (current.requiereLecturaServidor || !current.saldoSinRedConocido)) ||
            estacionadas.any { it.key.first == venueId && misma(it.value, ids) && (it.value.requiereLecturaServidor || !it.value.saldoSinRedConocido) } ||
            ids.any { (venueId to it) in finalizadas }
    }

    fun finalizar(venueId: String, ids: Set<String>, expectedEpoch: Long = contextoActual()) = synchronized(lock) {
        if (!acepta(venueId) || epoch != expectedEpoch) return@synchronized
        revision++
        val related = estacionadas.filter { it.key.first == venueId && misma(it.value, ids) }
        val allIds = ids + related.values.flatMap { it.idsDeLaOrden }
        related.keys.forEach { estacionadas.remove(it) }
        val current = _active.value
        if ((activeVenue == null || activeVenue == venueId) && current != null && misma(current, allIds)) {
            finalizadas.addAll(current.idsDeLaOrden.map { venueId to it })
            _active.value = null; activeVenue = null
        }
        finalizadas.addAll(allIds.map { venueId to it })
    }

    fun marcarSaldoDesconocido(venueId: String, ids: Set<String>, expectedEpoch: Long) = synchronized(lock) {
        if (!acepta(venueId) || epoch != expectedEpoch) return@synchronized
        revision++
        estacionadas.replaceAll { key, value -> if (key.first == venueId && misma(value, ids)) value.copy(saldoSinRedConocido = false, requiereLecturaServidor = true, serviceChargeCents = 0) else value }
        _active.update { if ((activeVenue == null || activeVenue == venueId) && it != null && misma(it, ids)) it.copy(saldoSinRedConocido = false, requiereLecturaServidor = true, serviceChargeCents = 0) else it }
    }

    /** Compatibilidad del contrato anterior: sólo la Active actual. */
    fun promoteProvisional(localOrderId: String, orderId: String, orderNumber: String?, version: Int) = synchronized(lock) {
        revision++
        _active.update { current -> promover(current, localOrderId, orderId, orderNumber, version) }
    }
    private fun promover(current: Active?, local: String, real: String, number: String?, version: Int): Active? =
        if (current?.isProvisional != true || current.orderId != local) current
        else current.copy(orderId = real, orderNumber = number ?: current.orderNumber, version = version,
            isProvisional = false, localOrderId = current.localOrderId ?: local, valorRondasSinRedCents = 0,
            requiereLecturaServidor = true, serviceChargeCents = 0)

    fun promoteProvisional(venueId: String, localOrderId: String, orderId: String, orderNumber: String?, version: Int,
        expectedEpoch: Long) = synchronized(lock) {
        if (!acepta(venueId) || epoch != expectedEpoch) return@synchronized
        revision++
        if (activeVenue == null || activeVenue == venueId) _active.update { promover(it, localOrderId, orderId, orderNumber, version) }
        val entry = estacionadas.entries.firstOrNull { it.key.first == venueId && it.value.isProvisional && it.value.orderId == localOrderId }
        if (entry != null) {
            val promoted = promover(entry.value, localOrderId, orderId, orderNumber, version)!!
            estacionadas.remove(entry.key)
            estacionadas[venueId to promoted.orderId] = promoted
        }
    }

    fun confirmarCambio(venueId: String, ids: Set<String>, version: Int?, remainingCents: Int?, expectedEpoch: Long) = synchronized(lock) {
        if (!acepta(venueId) || epoch != expectedEpoch) return@synchronized
        revision++
        fun changed(s: Active) = s.copy(version = version ?: s.version,
            totalCents = remainingCents?.takeIf { it >= 0 } ?: s.totalCents, versionVista = s.versionVista.takeIf { remainingCents == null },
            saldoSinRedConocido = s.saldoSinRedConocido && !(s.isProvisional && remainingCents != null), requiereLecturaServidor = true, serviceChargeCents = 0)
        estacionadas.replaceAll { key, value -> if (key.first == venueId && misma(value, ids)) changed(value) else value }
        _active.update { if ((activeVenue == null || activeVenue == venueId) && it != null && misma(it, ids)) changed(it) else it }
    }
}
