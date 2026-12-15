package com.avoqado.pos.transactions.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.domain.ActionVisibility
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.transactions.presentation.exchange.ExchangeStoreCreditCustomer
import com.avoqado.pos.transactions.presentation.exchange.TextosCambio
import com.avoqado.pos.transactions.presentation.exchange.crearClienteDelSaldo
import com.avoqado.pos.transactions.presentation.exchange.fichaDeLaClientaDeLaVenta
import com.avoqado.pos.transactions.presentation.exchange.motivoAlGuardarTelefono
import com.avoqado.pos.transactions.presentation.exchange.pedidoDeTelefonoDelSaldo
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * El saldo a favor de la hoja de Reembolso (spec 2026-10-30 §4, §7; A3): a quién se abona (la clienta de la venta o la que se escoja
 * con «Cambiar») y su teléfono obligatorio. Mismo comportamiento y textos que el Cambio (A2). El envío NO vive aquí: lo lleva
 * `TransactionsViewModel.enviarReembolsoASaldo`, que sobrevive a la hoja.
 */
@HiltViewModel
class SaldoAFavorDelReembolsoViewModel @Inject constructor(
    private val customers: CustomersRepository,
    private val settings: TpvSettingsRepository,
    private val role: RoleManager,
    private val monitor: ConnectivityMonitor,
) : ViewModel() {
    val storeCreditOnly = settings.storeCreditOnly
    val storeCreditAvailable = settings.storeCreditAvailable
    private val _cliente = MutableStateFlow<ExchangeStoreCreditCustomer?>(null)
    val cliente = _cliente.asStateFlow()
    private val _guardando = MutableStateFlow(false)
    val guardando = _guardando.asStateFlow()
    private val _mensaje = MutableStateFlow<String?>(null)
    val mensaje = _mensaje.asStateFlow()
    val puedeCrearCliente: Boolean get() = role.hasVenuePermission("customers:create")
    /** hz:a3cf9914:D28: «Crear cliente» al escoger a quién se abona; con candado pide el PIN al tocar. */
    val crearCliente: ActionVisibility get() = crearClienteDelSaldo(role, settings.managerPinOverrideEnabled.value)
    private var ficha: Customer? = null
    /** Cada apertura de la hoja cuenta: lo que llega tarde de otra apertura (un teléfono guardado) se tira (Codex apps r1, P1). */
    private var apertura = 0L

    /** En CADA apertura de la hoja (como iOS): la clienta de la venta (llega sin teléfono: lo revisa el servidor), sin mensaje viejo. */
    fun abrir(sale: Transaction) {
        apertura++
        _guardando.value = false
        ficha = null
        _mensaje.value = null
        _cliente.value = sale.customerId?.let { ExchangeStoreCreditCustomer(it, sale.customerName.orEmpty()) }
        // O-3 (A5): su teléfono, de lo que manda el servidor, igual que el Cambio; lo de otra apertura o tras escoger a otra se tira.
        if (sale.customerId == null || !monitor.isOnline()) return
        val miApertura = apertura
        viewModelScope.launch {
            val encontrada = fichaDeLaClientaDeLaVenta(customers, sale) ?: return@launch
            if (miApertura != apertura || ficha != null || _guardando.value || _cliente.value?.id != encontrada.id) return@launch
            ficha = encontrada
            _cliente.value = ExchangeStoreCreditCustomer(encontrada.id, encontrada.fullName,
                encontrada.phone?.takeIf { it.isNotBlank() }, phoneChecked = true)
        }
    }

    fun escoger(customer: Customer) {
        if (_guardando.value) return
        ficha = customer
        _mensaje.value = null
        _cliente.value = ExchangeStoreCreditCustomer(customer.id, customer.fullName, customer.phone?.takeIf { it.isNotBlank() }, phoneChecked = true)
    }

    /** El servidor pidió el teléfono de la clienta (`STORE_CREDIT_CUSTOMER_PHONE_REQUIRED`): ahora se pide aquí antes de volver a mandar. */
    fun pedirTelefono() { _cliente.value = _cliente.value?.copy(phone = null, phoneChecked = true) }

    /** Igual que el Cambio: sin red no se guarda ni se encola; si falla, se queda lo capturado con el motivo. */
    fun guardarTelefono(phone: String) {
        val c = _cliente.value ?: return
        if (_guardando.value) return
        if (!monitor.isOnline()) { _mensaje.value = TextosCambio.SALDO_SIN_RED; return }
        val (original, request) = pedidoDeTelefonoDelSaldo(c, ficha, phone)
            ?: run { _mensaje.value = TextosCambio.SALDO_TELEFONO_INVALIDO; return }
        _guardando.value = true
        val miApertura = apertura
        viewModelScope.launch {
            try {
                val resultado = customers.updateCustomer(original, request)
                // La hoja se cerró y se abrió otra (otra destinataria): esta respuesta ya no es de nadie en pantalla.
                if (miApertura != apertura) return@launch
                resultado.fold(
                    onSuccess = { updated ->
                        ficha = updated
                        _cliente.value = c.copy(phone = updated.phone?.takeIf { it.isNotBlank() }, phoneChecked = true)
                        _mensaje.value = null
                    },
                    onFailure = { e -> _mensaje.value = motivoAlGuardarTelefono(e) },
                )
            } finally { if (miApertura == apertura) _guardando.value = false }
        }
    }

}
