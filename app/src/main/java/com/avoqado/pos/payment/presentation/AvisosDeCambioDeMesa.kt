package com.avoqado.pos.payment.presentation

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * hz:52819893:D4 (Codex v5 r5 #6): los cambios por entregar de MESAS → PAGAR, por cuenta (sucursal + orden), mientras la app siga
 * viva. El plano destruye la pantalla del cobro y con ella su ViewModel; esto no, así que al volver a la MISMA mesa el aviso sigue
 * hasta «Listo». En ANDROID es un singleton de Hilt; en WINDOWS Guice lo crea en el inyector raíz, no en el hijo de cada pantalla.
 *
 * 🔴 Sólo memoria (founder, 30-nov, «A» en D2): nada al disco. Tras un reinicio podía pedir dos veces un cambio ya entregado y el
 * cobro esperaba al disco. Si la app se cierra, el recordatorio se pierde: aceptado.
 */
@Singleton
class AvisosDeCambioDeMesa internal constructor(private val reloj: () -> Long) {
    @Inject constructor() : this(System::currentTimeMillis)

    private data class Anotado(val cambio: PaymentFlowViewModel.CambioDeMesa, val anotadoEnMs: Long)

    private val porCuenta = mutableMapOf<Pair<String, String>, List<Anotado>>()

    private val _version = MutableStateFlow(0L)
    /** hz:52819893:D7: sube con cada anotar, quitar y vaciar (y si `leer` descarta lo vencido); la cuenta de la mesa la observa. */
    val version: StateFlow<Long> = _version.asStateFlow()

    /** Lo pendiente de la cuenta. Lo de más de [VIGENCIA_MS] ya no sale y se descarta aquí. */
    @Synchronized fun leer(venueId: String, orderId: String): List<PaymentFlowViewModel.CambioDeMesa> {
        val cuenta = venueId to orderId
        val antes = porCuenta[cuenta].orEmpty()
        val vivos = antes.filter { reloj() - it.anotadoEnMs < VIGENCIA_MS }
        if (vivos.isEmpty()) porCuenta.remove(cuenta) else porCuenta[cuenta] = vivos
        // Codex D7 r1 #3: lo vencido que descarta una lectura (p. ej. «Pagar») tampoco se queda en la cuenta abierta.
        if (vivos.size != antes.size) _version.value++
        return vivos.map { it.cambio }
    }

    /** Uno por pago, nunca sumado: el mismo pago se reemplaza en su lugar. */
    @Synchronized fun anotar(venueId: String, orderId: String, cambio: PaymentFlowViewModel.CambioDeMesa) {
        val cuenta = venueId to orderId
        val nuevo = Anotado(cambio, reloj())
        val actual = porCuenta[cuenta].orEmpty()
        porCuenta[cuenta] = if (actual.any { it.cambio.paymentId == cambio.paymentId }) {
            actual.map { if (it.cambio.paymentId == cambio.paymentId) nuevo else it }
        } else actual + nuevo
        _version.value++
    }

    /** «Listo»: quita los que el cajero ya entregó. */
    @Synchronized fun quitar(venueId: String, orderId: String, paymentIds: Set<String>) {
        val cuenta = venueId to orderId
        val quedan = porCuenta[cuenta].orEmpty().filterNot { it.cambio.paymentId in paymentIds }
        if (quedan.isEmpty()) porCuenta.remove(cuenta) else porCuenta[cuenta] = quedan
        _version.value++
    }

    /** Al cerrar la sesión o al relevo por PIN: lo de quien se fue no se le pide a quien entra. */
    @Synchronized fun vaciar() {
        porCuenta.clear()
        _version.value++
    }

    companion object {
        const val VIGENCIA_MS = 12 * 60 * 60 * 1000L
    }
}
