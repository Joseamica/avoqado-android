package com.avoqado.pos.giftcards.presentation

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.designsystem.components.*
import com.avoqado.pos.giftcards.data.*
import com.avoqado.pos.giftcards.domain.*
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

@HiltViewModel class RecuperacionDeSaldoViewModel @Inject constructor(
    private val store: SolicitudesDeTarjetaStore, private val storage: SecureStorage,
    private val coordinator: CobroConSaldoCoordinator, private val locales: CobrosLocalesDeLaCuenta,
    private val resolutor: com.avoqado.pos.giftcards.data.ResolutorDeSolicitudesDeTarjeta? = null,
) : ViewModel() {
    val solicitudes = store.solicitudes
    val pendiente = coordinator.pendienteDeConfirmar
    val sinPermiso = coordinator.llavesSinPermiso
    /** Auditor r1 #3: la sesión actual, para recalcular la franja al «Cambiar usuario» (D17 no rearma Cobrar). */
    val sesion = resolutor?.sesion
    /** hz:655766e6:D1: ¿a ESTA sesión le contestaron 403 al revisar alguno de los cobros en duda de [rows]? */
    fun sinPermisoParaRevisar(rows: List<SolicitudDeTarjeta>): Boolean =
        coordinator.sinPermisoParaRevisar(venue, storage.userId, dudasDeSaldo(rows, venue).map { it.llave }.toSet())
    val venue: String? get() = storage.venueId
    fun recuperables() = venue?.let(store::delNegocio).orEmpty().filter { it.nuevaCuenta && it.orderId == null && it.porRecuperar }
    fun avisos() = avisosDeCuentasConSaldo(venue?.let(store::delNegocio).orEmpty())
    /** hz:a5bfa5e4:D6: vuelve a leer las cuentas «por terminar»; la que ya quedó pagada deja de ofrecerse. */
    suspend fun releerCuentas() { resolutor?.resolverAhora() }
    suspend fun puedeContinuar(id: String): Boolean {
        val actual = venue ?: return false
        return runCatching { !locales.hayPendiente(actual, id) && venue == actual }.getOrDefault(false)
    }
    suspend fun recuperar(llave: String, cart: CartViewModel): Recuperacion {
        var identidadEntregada: String? = null
        return coordinator.recuperarVenta(llave, { cart.cartState.value.isEmpty },
            destinoVigente = { cart.viewModelScope.isActive && identidadEntregada != null && cart.cartState.value.identidadDeVenta == identidadEntregada }) { foto ->
            cart.restaurarFoto(foto).also { if (it) identidadEntregada = cart.cartState.value.identidadDeVenta }
        }
    }
    fun confirmar(llave: String): Boolean = coordinator.confirmarEntrega(llave)
    fun entregaPendienteDelNegocio(): String? = coordinator.entregaPendienteDelNegocio()
    fun esEntregaDelNegocio(llave: String): Boolean = SolicitudesDeTarjeta.reservas(storage.giftCardRequestsJson)
        .any { it.llave == llave && it.venueId == venue }
}

internal fun avisosDeCuentasConSaldo(rows: List<SolicitudDeTarjeta>): List<SolicitudDeTarjeta> =
    rows.filter { it.tipo == "GIFT_CARD_REDEEM" && it.porTerminar && it.orderId != null }.distinctBy { it.orderId }

/**
 * hz:6855eadb:D1: el texto de la franja de Cobrar mientras haya cobros con saldo de [venue] mandados y sin desenlace (la misma
 * regla que `cuentaTrabada` y `hayDudas()` del resolutor). Tras «Lo reviso después» el carrito queda vacío: sin esto, sin red se
 * podía volver a armar la venta y cobrarla en efectivo, y al volver la red el saldo también se cobraba. null = no hay ninguno.
 */
internal fun dudasDeSaldo(rows: List<SolicitudDeTarjeta>, venue: String?): List<SolicitudDeTarjeta> =
    rows.filter { venue != null && it.venueId == venue && it.tipo == "GIFT_CARD_REDEEM" && it.mandado && !it.porTerminar && !it.porRecuperar }

/** [sinPermiso] (hz:655766e6:D1): la sesión recibió 403 al revisar uno de esos cobros; la franja dice a quién pedírselo. */
internal fun avisoDeSaldoSinConfirmar(rows: List<SolicitudDeTarjeta>, venue: String?, sinPermiso: Boolean = false): String? {
    val dudas = dudasDeSaldo(rows, venue)
    if (dudas.isEmpty()) return null
    val montos = dudas.map { s -> runCatching {
        val cuerpo = kotlinx.serialization.json.Json.parseToJsonElement(s.cuerpo).jsonObject
        val saldo = cuerpo.getValue("amount").jsonPrimitive.double
        kotlin.math.round((saldo + (cuerpo["tip"]?.jsonPrimitive?.doubleOrNull ?: 0.0)) * 100).toInt()
    }.getOrNull() }
    val texto = TextosDeTarjetas.saldoSinConfirmar(dudas.size, if (montos.any { it == null }) null else montos.sumOf { it!! })
    return if (sinPermiso) "$texto ${TextosDeTarjetas.SALDO_SIN_PERMISO_PARA_REVISAR}" else texto
}

@Composable fun VentaPorRecuperar(cart: CartViewModel, vm: RecuperacionDeSaldoViewModel = hiltViewModel()) {
    val rows by vm.solicitudes.collectAsState()
    val pendienteGuardada by vm.pendiente.collectAsState()
    val pendiente = remember(pendienteGuardada, vm.venue) { vm.entregaPendienteDelNegocio()?.takeIf(vm::esEntregaDelNegocio) }
    val cartState by cart.cartState.collectAsState()
    val scope = rememberCoroutineScope()
    var vistas by remember(vm.venue) { mutableStateOf(setOf<String>()) }
    var mensaje by remember { mutableStateOf<String?>(null) }
    // hz:a23ac506:D1: con la caja tapada (bloqueo de pantalla) el aviso espera a que se destape; hz:d1835da2:D1: y en el arranque.
    val avisosEsperan by com.avoqado.pos.bloqueo.PantallaDelPos.avisosEsperan.collectAsState()
    if (avisosEsperan) return
    if (pendiente != null) AvoqadoDialog(onDismiss = {}, title = TextosDeTarjetas.NO_SE_PUDO_RECUPERAR, dismissOnClickOutside = false) {
        PrimaryButton(text = TextosDeTarjetas.REINTENTAR, onClick = { pendiente?.let(vm::confirmar) })
    } else {
        val fila = remember(rows, vm.venue, vistas) { vm.recuperables().firstOrNull { it.llave !in vistas } }
        if (fila != null) AvoqadoDialog(onDismiss = { vistas += fila.llave }, title = TextosDeTarjetas.VENTA_POR_RECUPERAR) {
            if (!cartState.isEmpty) Text(TextosDeTarjetas.TERMINA_LA_VENTA_ACTUAL)
            mensaje?.let { Text(it) }
            PrimaryButton(text = TextosDeTarjetas.RECUPERAR_VENTA, enabled = cartState.isEmpty, onClick = recuperar@{
                // D9 (Codex r2 #7): con el cobro abierto (el recibo de otra venta) no se reserva nada en disco: se avisa.
                if (cart.avisarSiElCobroEstaAbierto()) return@recuperar
                scope.launch {
                    when (vm.recuperar(fila.llave, cart)) {
                        Recuperacion.RECUPERADA -> vistas += fila.llave
                        Recuperacion.PENDIENTE_DE_CONFIRMAR -> Unit
                        else -> mensaje = TextosDeTarjetas.NO_SE_PUDO_RECUPERAR
                    }
                }
            })
            TextButton(onClick = { vistas += fila.llave }) { Text(TextosDeTarjetas.LO_REVISO_DESPUES) }
        }
    }
}
