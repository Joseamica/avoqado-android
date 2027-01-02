package com.avoqado.pos.payment.presentation

import com.avoqado.pos.pos.domain.etiquetasEnCocina
import com.avoqado.pos.giftcards.data.*
import com.avoqado.pos.giftcards.domain.*
import com.avoqado.pos.tables.presentation.etiquetaDelTipoDeOrden
import kotlinx.serialization.json.*
import com.avoqado.pos.payment.data.model.ObjetivoDeLaDeclaracion
import com.avoqado.pos.payment.data.model.OrigenDeLaDeclaracion
import com.avoqado.pos.payment.data.model.PeticionDePinDeGerente
import com.avoqado.pos.core.data.network.OverrideResult
import com.avoqado.pos.payment.domain.CajonDeDinero
import com.avoqado.pos.payment.domain.ModoDeRedondeo
import com.avoqado.pos.payment.domain.decidirTrasCorreccion
import com.avoqado.pos.payment.domain.redondearEfectivo
import com.avoqado.pos.payment.domain.textoDeRedondeo
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.areatickets.data.AreaTicketCheckout
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.areatickets.data.DESCUENTO_SIN_COMPROBAR
import com.avoqado.pos.areatickets.data.armadaSinAbono
import com.avoqado.pos.areatickets.data.tieneAbono
import com.avoqado.pos.areatickets.data.RenglonEnPantalla
import com.avoqado.pos.areatickets.data.VALES_CAMBIARON
import com.avoqado.pos.areatickets.data.moneyToCents
import com.avoqado.pos.areatickets.data.sueltosDeLosVales
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.kds.data.KDSRepository
import com.avoqado.pos.kds.domain.KDSOrderBus
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.loyalty.data.SaleStampOutcome
import com.avoqado.pos.loyalty.data.SaleStampReason
import com.avoqado.pos.loyalty.data.versionSiEsCombo
import com.avoqado.pos.pos.data.model.pedidoDelAlta
import com.avoqado.pos.pos.data.model.PremioTrasSalir
import com.avoqado.pos.loyalty.domain.RenglonDelSello
import com.avoqado.pos.loyalty.domain.TextosDelSello
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.CashPaymentRepository.EfectivoDeAbonoConfirmado
import com.avoqado.pos.payment.data.CashPaymentResult
import com.avoqado.pos.payment.data.ContextoDeCobro
import com.avoqado.pos.payment.data.OnlineTerminal
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.data.TerminalListResult
import com.avoqado.pos.payment.data.TerminalPaymentResult
import com.avoqado.pos.payment.data.ResultadoDeDeclaracion
import com.avoqado.pos.payment.data.comoEstadoDeLaCuenta
import com.avoqado.pos.payment.data.leerCuenta
import com.avoqado.pos.payment.data.leerDetalleDeCuenta
import com.avoqado.pos.payment.domain.CancelacionDeCobro
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.ColaDelCobro
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.payment.data.model.CreateOrderResponse
import com.avoqado.pos.payment.data.model.OrderData
import com.avoqado.pos.payment.data.model.PaymentContext
import com.avoqado.pos.payment.data.model.PaymentErrorSource
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.data.model.PaymentFlowState.LeyendoLaCuenta
import com.avoqado.pos.payment.data.model.PaymentFlowState.LeyendoLaCuenta.Paso
import com.avoqado.pos.payment.data.model.PaymentItem
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.data.model.SincronizacionDelCobro
import com.avoqado.pos.payment.data.model.StampRewardOnOrder
import com.avoqado.pos.payment.data.model.CORTESIA_DE_CUENTA_LA_DA_UN_GERENTE
import com.avoqado.pos.payment.data.model.CORTESIA_DE_CUENTA_PIDE_PIN
import com.avoqado.pos.payment.data.model.CORTESIA_DE_CUENTA_SIN_RED
import com.avoqado.pos.payment.data.model.CORTESIA_DE_PRODUCTO_LA_DA_UN_GERENTE
import com.avoqado.pos.payment.data.model.CORTESIA_DE_PRODUCTO_PIDE_PIN
import com.avoqado.pos.payment.data.model.CORTESIA_DE_PRODUCTO_SIN_RED
import com.avoqado.pos.payment.data.model.SALDO_NO_LLEVA_PIN_DE_GERENTE
import com.avoqado.pos.payment.data.model.DESCUENTO_CON_APROBACION_LO_APLICA_UN_GERENTE
import com.avoqado.pos.payment.data.model.DESCUENTO_CON_APROBACION_PIDE_PIN
import com.avoqado.pos.payment.data.model.CAMBIO_DE_PRECIO
import com.avoqado.pos.payment.data.model.DESCUENTO_CON_APROBACION_SIN_RED
import com.avoqado.pos.payment.data.model.MENSAJE_CUPON_SIN_RED
import com.avoqado.pos.payment.data.model.MENSAJE_PREMIO_SIN_RED
import com.avoqado.pos.payment.data.model.avisoDeEfectivoCortoPorCupon
import com.avoqado.pos.payment.data.model.avisoDeEfectivoCortoPorLaCuenta
import com.avoqado.pos.payment.data.model.avisoDeTotalNuevoDeLaCuenta
import com.avoqado.pos.payment.data.model.avisoDeEfectivoCortoPorPremio
import com.avoqado.pos.payment.data.model.avisoDePagoPorFueraConOtroTotal
import com.avoqado.pos.payment.data.model.cobroConPremio
import com.avoqado.pos.payment.data.model.totalACobrarCents
import com.avoqado.pos.payment.domain.CardChargeDecision
import com.avoqado.pos.payment.domain.CardChargeOutcome
import com.avoqado.pos.payment.domain.ChargeStatusProbe
import com.avoqado.pos.payment.domain.ProbeDecision
import com.avoqado.pos.payment.domain.CierreDeLaCuenta
import com.avoqado.pos.payment.domain.EstadoDeLaCuenta
import com.avoqado.pos.payment.domain.RepartoDeParte
import com.avoqado.pos.payment.domain.UltimoPagoDeMesa
import com.avoqado.pos.payment.domain.repartirParte
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.pos.presentation.cart.motivoDeCuentaQueViaja
import com.avoqado.pos.core.data.local.AVISO_VENTAS_APAGADAS
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.core.domain.printing.NoStationsFallback
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.ReplayDeComandasPendientes
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.ComboPrintLines
import com.avoqado.pos.printing.data.model.PagoDelTicket
import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.printing.data.model.ReceiptItem
import com.avoqado.pos.printing.presentation.AvisosDeComanda
import com.avoqado.pos.printing.routing.RoutableItem
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import com.avoqado.pos.payment.domain.FormaPreparadaDeMesa
import com.avoqado.pos.payment.domain.IntentoDePagoPreparado
import com.avoqado.pos.payment.domain.ManualPaymentChoice
import com.avoqado.pos.payment.domain.PartePreparadaDeMesa
import com.avoqado.pos.payment.domain.PaymentOverlayState
import com.avoqado.pos.payment.domain.PagoDeLaCuenta
import com.avoqado.pos.payment.domain.PreparacionDeMesa
import com.avoqado.pos.payment.domain.dejaUnEfectivoCorto
import com.avoqado.pos.payment.domain.ResultadoPreparacionDeMesa
import com.avoqado.pos.payment.domain.repartirPreparacion
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import com.avoqado.pos.pos.data.model.CambioDePrecio
import com.avoqado.pos.pos.data.model.MENSAJE_RESERVA_SIN_RETIRAR
import com.avoqado.pos.pos.data.model.acumularCambiosDePrecio
import com.avoqado.pos.pos.data.model.avisoDePrecioDeLaCreacion
import javax.inject.Inject

data class PaymentCompletion(
    val splitType: String,
    val remainingBalanceCents: Int,
    val conSaldo: Boolean = false,
    /** D7 (27-oct): `remainingBalanceCents` lo confirmó el SERVIDOR (efectivo o lectura tras tarjeta), no la resta local. */
    val saldoDelServidor: Boolean = false,
    val paidItemIds: Set<String> = emptySet(),
    /**
     * La orden que quedó cobrada, cuando la hubo (una venta rápida sin orden la
     * deja en null). El upsell la necesita para atar su métrica a la venta REAL:
     * el ingreso del reporte sale de las líneas cobradas, nunca de lo que reportó
     * el POS.
     */
    val orderId: String? = null,
    /**
     * 🔴 Lo que el servidor CONFIRMÓ del premio de cartilla al crear la orden (0 = lo rechazó); null =
     * la venta no llevaba premio. El carrito lo usa para que la parte siguiente de un pago dividido
     * descuente lo confirmado y no vuelva a estimar (`CartViewModel.aplicarCobroConfirmado`).
     */
    val premioConfirmadoCents: Int? = null,
    val carritoGuardadoDelCobro: String? = null,
    val identidadDeVenta: String? = null,
    /**
     * hz:83064746:D5 (Codex r4 #4): los cobros con tarjeta que este flujo aplicó. El carrito suelta su venta de la lista de
     * ventas ya pagadas sólo después de retirar su copia guardada; soltarla antes dejaba la copia libre para cobrarse otra vez.
     */
    val cobrosConTarjeta: List<String> = emptyList(),
    /**
     * 🔴 Lo que el servidor corrigió en las líneas de ESTA venta (acumulado: un 409 y el 201 del reintento), para que el carrito
     * de la caja quede con el precio de la orden. Vacío = nada que corregir (el carrito ni el descuento se tocan).
     */
    val cambiosDePrecio: List<com.avoqado.pos.pos.data.model.CambioDePrecio> = emptyList(),
    /** El descuento de cuenta que quedó fijo en la orden (sólo tras un 201 con cambios). Ver `CartState.conPreciosDelServidor`. */
    val descuentoDeCuentaCongelado: com.avoqado.pos.pos.data.model.DescuentoCongelado? = null,
    /**
     * D1 (26-oct): este cobro NO subió todavía; quedó en la cola sin red con esta llave (`pending_payments`). Con saldo, el
     * resto de la venta espera a que suba (`CartViewModel.esperarParteEnCola`). null = subió, o no se encoló.
     */
    val parteEnCola: String? = null,
    /** En Mesas también hay efectivo guardado en el outbox. */
    val colaDelCobro: ColaDelCobro? = null,
    /** Null para los flujos anteriores. El pago mixto declara si pudo leer el saldo después de esta parte. */
    val saldoConfirmado: Boolean? = null,
    /** hz:08ce1314:D1: cuántas personas faltan tras cobrar una de «Partes iguales»; null = se cobró de otra forma o ya no se debe nada. */
    val personasQueFaltan: Int? = null,
    /** hz:fb02e3e1:D6: este cobro mandó a cocina todo lo del carrito, no sólo lo pagado: lo que quede no se manda otra vez. */
    val comandaMandada: Boolean = false,
)

const val LOCAL_PRINTER_UNAVAILABLE = "__LOCAL_PRINTER_UNAVAILABLE__"

/** D7 (27-oct): el texto del aviso cuando, tras una parte con tarjeta, no se pudo confirmar el saldo con el SERVIDOR. */
const val AVISO_SALDO_SIN_CONFIRMAR =
    "El cobro sí quedó, pero no se pudo confirmar con Avoqado cuánto falta de esta venta. Revísala en Ventas antes de cobrar el resto."

/**
 * hz:bdd815fd:D4: el aviso tras «la cuenta cambió». Con el carrito ya puesto al día dice cuánto falta y que el carrito lo trae; si no se
 * pudo (otra venta en pantalla, saldo desconocido), el texto del SERVIDOR, que manda a cobrar el saldo pendiente.
 */
fun textoDeCuentaCambiada(aviso: PaymentFlowViewModel.CuentaDeValesCambio, carritoAlDia: Boolean): String {
    val saldo = aviso.saldoCents
    return if (aviso.pagada) {
        "No se cobró la tarjeta: otro cobro ya pagó esta cuenta completa mientras se cobraba. No hay nada más que cobrarle; " +
            "vacía el carrito para seguir."
    } else if (carritoAlDia && saldo != null) {
        "No se cobró la tarjeta: la cuenta cambió mientras se cobraba (se registró otro pago o un reembolso). " +
            "Ahora falta ${com.avoqado.pos.core.util.formatMoneyFromCents(saldo)} y el carrito ya trae ese saldo. " +
            "Revísalo con el cliente y vuelve a cobrar."
    } else {
        aviso.textoDelServidor
    }
}

/** hz:bdd815fd:D4: cuánto espera la relectura de los vales tras «la cuenta cambió» antes de salir con el saldo del rechazo. */
const val RELEER_VALES_TRAS_CAMBIO_MS = 5_000L

/**
 * D13 (Codex r1 #6): lo más que espera la cajera en «Procesando…» al tocar «Reintentar» con la bandera vieja: resolver, conectar y leer la
 * salud del SERVIDOR, todo junto. Al vencer cuenta como «no contestó» y sale el aviso «Sin conexión…» de siempre.
 */
const val PLAZO_DE_LA_PREGUNTA_AL_SERVIDOR_MS = 8_000L

/** D39 (D3, 26-nov): el cobro de una cuenta con canje de esta caja se quedó sin respuesta; «Reintentar» manda la misma llave. */
const val COBRO_SIN_RESPUESTA_SOLO_CON_RED =
    "No se sabe si el pago entró. Toca «Reintentar» con conexión: si ya había entrado, no se cobra otra vez."

/** Mismo texto en iOS (`AreaTicketPaymentError.ventaConAbono`) y en «Vaciar» (D5, 20-oct). */
const val VALES_CON_ABONO = "Esta venta de vales ya tiene un abono: cobra su saldo pendiente para terminarla."

/** «Cobrar» no pudo preguntar cómo quedó la cuenta de vales: pudo cambiar (hz:afea9bc6:D7) o sólo pasársele el tiempo (hz:4683c57c:D1). */
const val VALES_SIN_CONFIRMAR = "No hay conexión con Avoqado y no pudimos confirmar los vales de la cuenta. Inténtalo otra vez."

/** hz:afea9bc6:D2: por qué «Dividir importe» va en gris con la cuenta de los vales ya armada ([PaymentFlowViewModel.motivoSinDividir]). */
const val VALES_YA_ARMADOS = "Para dividir, cierra el cobro y vuelve a escanear el vale"

/** hz:afea9bc6:D5: lo mismo con la venta de Cobrar ya creada: dividir abriría otra y ésta quedaría por cobrar. */
const val VENTA_YA_CREADA = "Para dividir, cierra el cobro y vuelve a tocar «Cobrar»"

internal const val VALES_CAMBIARON_SIN_RELEER =
    "Los vales cambiaron y no se cobró nada. No pudimos leer cómo quedaron: inténtalo otra vez con conexión."

/** Mismo texto en iOS (`AreaTicketRepositoryError.noActiveCheckout`). */
const val VALES_SIN_APARTADO = "Estos vales ya no están apartados para esta venta: quítalos y vuelve a escanear el vale."

/** Ronda final (A2): el cobro en efectivo no se pudo guardar en el aparato tras fallar la red; su apartado sigue del flujo. */
const val MENSAJE_EFECTIVO_SIN_GUARDAR = "No se pudo guardar el cobro en el aparato. Intenta de nuevo o cancélalo."

/**
 * 🔴 DINERO. ¿El carrito trae exactamente los vales de la sesión del servidor? Renglón por renglón y en centavos, como los pone
 * `CartViewModel.replaceAreaTicketLines`. Lo usa `PaymentFlowViewModel.valesNoCoinciden` antes de cobrar. Compara el bruto Y el
 * descuento de cada renglón (`total` y `discountAmount`): con el mismo bruto y otro descuento se cobraría otro neto.
 */
internal fun cobraLosValesDeLaSesion(items: List<CartItem>, checkout: AreaTicketCheckout): Boolean =
    renglonesDeValeEnPantalla(items).sortedBy { it.lineId } ==
        checkout.tickets.flatMap { it.lines }
            .map { RenglonEnPantalla(it.id, it.total.moneyToCents(), it.discountAmount.moneyToCents()) }
            .sortedBy { it.lineId }

/** Lo que la caja va a cobrar de sus vales, renglón por renglón. También viaja al armar la venta (hz:310453f8:D2). */
internal fun renglonesDeValeEnPantalla(items: List<CartItem>): List<RenglonEnPantalla> =
    items.mapNotNull { item -> item.areaTicketLineId?.let { RenglonEnPantalla(it, item.unitPrice * item.quantity, item.itemDiscountCents) } }

/**
 * D12 (final fix, I-2): lo que la copia de «Pedidos» debe saber de un cobro de ESTE aparato. Uno encolado no la toca: su marca local
 * (cobro sin sincronizar, luego «esta caja ya subió un cobro») ya la deja en gris. Uno que el servidor registró: pagada ⇒ sale de la
 * copia; con saldo ⇒ «ya tiene un abono» con el saldo del servidor (sin él, «sin saldo»). Sin orden (venta rápida) no hay cuenta.
 */
internal fun evidenciaDelCobro(c: PaymentCompletion, encolado: Boolean): com.avoqado.pos.orders.data.EvidenciaDelDetalle? = when {
    encolado || c.orderId == null -> null
    c.saldoConfirmado == false -> com.avoqado.pos.orders.data.EvidenciaDelDetalle.Abono(null, c.conSaldo)
    c.remainingBalanceCents <= 0 -> com.avoqado.pos.orders.data.EvidenciaDelDetalle.NoExiste
    else -> com.avoqado.pos.orders.data.EvidenciaDelDetalle.Abono(c.remainingBalanceCents.takeIf { c.saldoDelServidor }, c.conSaldo)
}

/**
 * El aviso de un cobro con tarjeta de OTRA venta que quedó sin confirmar, o que SÍ pasó. 🔴 Founder, 25-sep: esa duda ya no
 * frena la tarjeta de esta venta; se DICE en la selección de terminal.
 *
 * @param yaCobrado consta que ese cobro SÍ pasó: se ofrece «Entendido» en vez de «Revisar».
 */
data class AvisoDeOtroCobro(val requestId: String, val texto: String, val yaCobrado: Boolean)

@HiltViewModel
class PaymentFlowViewModel @Inject constructor(
    private val tableSession: com.avoqado.pos.tables.data.TableSession,
    private val syncOutbox: com.avoqado.pos.core.data.sync.SyncOutbox,
    private val orderRepository: OrderRepository,
    private val cashPaymentRepository: CashPaymentRepository,
    private val tenderTypeRepository: com.avoqado.pos.payment.data.TenderTypeRepository,
    private val terminalPaymentService: TerminalPaymentService,
    private val tpvSettingsRepository: TpvSettingsRepository,
    private val paymentSyncService: PaymentSyncService,
    private val cashDrawerRepository: CashDrawerRepository,
    // ponytail: sin uso desde la fase 3.3 del KDS (el servidor arma la comanda al cobrar). Se quedan porque ocho tests
    // de cobro los pasan (dos son WIP de otra sesión el 27-sep); se quitan en la tarea de seguimiento del Cierre.
    private val kdsRepository: KDSRepository,
    private val kdsOrderBus: KDSOrderBus,
    private val printerService: PrinterService,
    private val secureStorage: SecureStorage,
    private val comandaDispatcher: ComandaDispatcher,
    /** Sobrevive a que la app muera con una comanda sin salir — ver [ComandasPendientesStore]. */
    private val comandasPendientesStore: ComandasPendientesStore,
    /**
     * 🔴 El botón «Volver a imprimir» pasa por AQUÍ, no por el dispatcher directo: es el mismo
     * ejecutor —y el mismo candado— que usa el reloj que reintenta sola. Si cada uno mandara por
     * su cuenta, el tic y el toque del cajero podrían coincidir y la cocina recibiría DOS.
     */
    private val replayDeComandas: ReplayDeComandasPendientes,
    private val customerDisplay: com.avoqado.pos.customerdisplay.CustomerDisplayState,
    private val areaTicketRepository: AreaTicketRepository,
    /**
     * 🔴 La cancelación de un cobro con tarjeta NO vive en esta pantalla: se guarda en disco antes
     * de tocar la red y la reproduce un coordinador que sobrevive a que el cajero se vaya y a que
     * el proceso muera. Ver [com.avoqado.pos.payment.data.CancelacionDeCobroCoordinator].
     */
    private val cancelacionDeCobro: com.avoqado.pos.payment.data.CancelacionDeCobroCoordinator,
    private val savedStateHandle: androidx.lifecycle.SavedStateHandle,
    /**
     * Tras un 409 de precio se pide el catálogo nuevo (un refresco en vuelo deja UNO más para después). Lleva default por el
     * mismo patrón que `CartViewModel.serviceCoursesRepository`: las pruebas que construyen el VM a mano no lo conocen; Hilt (y
     * Guice en Windows) inyecta siempre el singleton real.
     */
    private val refrescoDelCatalogo: com.avoqado.pos.pos.data.RefrescoDelCatalogo? = null,
    private val connectivityMonitor: com.avoqado.pos.core.util.ConnectivityMonitor? = null,
    private val cobroConSaldo: com.avoqado.pos.giftcards.data.CobroConSaldoCoordinator? = null,
    private val tarjetasRepository: com.avoqado.pos.giftcards.data.GiftCardsRepository? = null,
    private val rolesDeSaldo: com.avoqado.pos.core.domain.RoleManager? = null,
    private val cobrosLocalesDeSaldo: com.avoqado.pos.giftcards.data.CobrosLocalesDeLaCuenta? = null,
    /** hz:a5bfa5e4:D6: la categoría de cada producto (decide su estación) para la comanda de una cuenta ya guardada. Default para las pruebas. */
    private val productsRepository: com.avoqado.pos.pos.data.ProductsRepository? = null,
    /**
     * Familia B (rediseño r9, paridad con iOS `handleTablePaymentSuccess(original:venueId:expectedEpoch:)`): la mesa de una venta
     * que ya no está en pantalla se libera con SU contexto. Default por el mismo patrón que [refrescoDelCatalogo].
     */
    private val tableServiceRepository: com.avoqado.pos.tables.data.TableServiceRepository? = null,
    private val lanHub: com.avoqado.pos.core.data.lan.LanHubService? = null,
    /**
     * D2 (founder, 28-oct): «Configurar impresora» abre «Impresoras y cajón» desde el cobro, y esa hoja necesita la config del
     * panel (sus impresoras y estaciones). Default por el mismo patrón que [refrescoDelCatalogo].
     */
    val printConfigRepository: com.avoqado.pos.printing.routing.PrintConfigRepository? = null,
    /** D4 (5-nov): lo que depende de este cobro. Cada intento se anota ANTES de salir. Default por el mismo patrón que [refrescoDelCatalogo]. */
    private val pendingGrantQueue: com.avoqado.pos.customers.data.PendingGrantQueue? = null,
    /** D12 (final fix, I-2): la copia de «Pedidos», que cada cobro con red pone al día. Default por el mismo patrón que [refrescoDelCatalogo]. */
    private val copiaDeCuentas: com.avoqado.pos.orders.data.CopiaDeCuentas? = null,
    /** D12 · Opción D: la puerta única de un cobro nuevo sobre una cuenta de Pedidos (la caja que la abrió da el permiso). */
    private val cuentasEntreCajas: com.avoqado.pos.core.data.lan.CuentasEntreCajas? = null,
    /**
     * hz:e0b12f00:D2: el PIN de gerente (el teclado de siempre) para un «Descuento de la cuenta» que deja los productos en $0, pedido
     * ANTES de crear la venta. Default por el mismo patrón que [refrescoDelCatalogo]: Hilt y Guice inyectan siempre el singleton.
     */
    private val managerOverrideCoordinator: com.avoqado.pos.core.data.network.ManagerOverrideCoordinator? = null,
    /**
     * C5: la máquina de efectivo de esta PC (WINDOWS). Default por el mismo patrón que [refrescoDelCatalogo]: Hilt y Guice inyectan
     * siempre el singleton; sin la casilla y la credencial ([com.avoqado.pos.maquina.MaquinaDeEfectivo.activa]) todo queda como hoy.
     */
    private val maquinaDeEfectivo: com.avoqado.pos.maquina.MaquinaDeEfectivo? = null,
    /**
     * hz:52819893:D4: los cambios por entregar, por cuenta y sólo en memoria: sobreviven a que el plano destruya esta pantalla. Hilt y
     * Guice inyectan siempre el singleton; el default (uno propio) es para las pruebas que arman el VM a mano.
     */
    private val avisosDeCambio: AvisosDeCambioDeMesa = AvisosDeCambioDeMesa(),
    /**
     * Task 16 (hz:de3ca3e4:D1): la puerta de la caja del aparato antes de cobrar, y la gaveta de cada cobro por la caja con que EMPEZÓ.
     * Default por el mismo patrón que [refrescoDelCatalogo]: Hilt y Guice inyectan siempre el singleton; sin ella (pruebas que arman
     * el VM a mano) no hay puerta y la gaveta se lee como antes.
     */
    private val puertaDeLaCaja: com.avoqado.pos.cashdrawer.data.PuertaDelCobro? = null,
) : ViewModel(), com.avoqado.pos.customerdisplay.CobroALaVista {
    // MARK: - La puerta de la caja (Task 16)

    private val hojaDeLaCaja = puertaDeLaCaja?.let { com.avoqado.pos.cashdrawer.presentation.HojaDeAbrirCaja(it, viewModelScope) }

    /** La hoja «Abrir caja «X»» o el aviso «La caja «X» está cerrada…» que la pantalla pinta antes de empezar el cobro. */
    val puertaDeLaCajaEnPantalla: StateFlow<com.avoqado.pos.cashdrawer.presentation.HojaDeAbrirCaja.Estado?> =
        hojaDeLaCaja?.estado ?: MutableStateFlow(null)

    private val _cajaAbiertaDesdeElCobro = MutableStateFlow(0)

    /** Sube cada vez que la cajera abre la caja desde la hoja: la pantalla vuelve a arrancar el cobro con el mismo carrito. */
    val cajaAbiertaDesdeElCobro: StateFlow<Int> = _cajaAbiertaDesdeElCobro.asStateFlow()

    /** La caja del aparato con la que la puerta dejó pasar a la apertura del cobro: [startPaymentFlow] la congela tal cual. */
    private var cajaRevisada: Pair<String, String?>? = null

    /**
     * 🔴 LA PUERTA, antes de crear orden o pago (Task 16). La llama la pantalla justo antes de [startPaymentFlow] (su ÚNICO llamador
     * de pantalla). true = cobra; false = la pantalla pinta [puertaDeLaCajaEnPantalla] y no empieza nada. La misma apertura ya en
     * curso no vuelve a preguntar (girar la pantalla), y no hay segunda revisión al confirmar el efectivo. Nunca espera a la red.
     */
    suspend fun pasaLaPuertaDeLaCaja(apertura: String?): Boolean {
        val hoja = hojaDeLaCaja ?: return true
        if (apertura != null && apertura == aperturaEnCurso) return true
        // vc-r5 #4: siempre la caja del aparato AL COBRAR (como Square), también en la cuenta de una venta de tarjetas.
        val revision = hoja.revisar(apertura) { _cajaAbiertaDesdeElCobro.value++ } ?: return false
        cajaRevisada = apertura?.let { it to revision.cajaDelCobro }
        return true
    }

    fun abrirCajaDesdeElCobro(fondoCents: Int, papel: com.avoqado.pos.cashdrawer.data.PedidoDelPapel) { hojaDeLaCaja?.abrir(fondoCents, papel) }

    /** Cerrar la hoja o el aviso sin abrir: el cobro no empieza (la pantalla sale y el carrito queda igual). */
    fun cerrarPuertaDeLaCaja() { hojaDeLaCaja?.descartar() }

    /**
     * C5: la máquina vista desde este cobro. Su `vista` es null sin la máquina activa en esta PC (todo como hoy); con ella, el punto
     * común de cobro sólo ofrece la máquina y la tarjeta (R4-5).
     */
    val maquina: com.avoqado.pos.maquina.CajaConMaquina? =
        maquinaDeEfectivo?.let { com.avoqado.pos.maquina.CajaConMaquina(it, viewModelScope) { c -> alPagarEnLaMaquina(c) } }

    private val cuentaDeTarjetas = MutableStateFlow(false)
    val metodosHabilitados: StateFlow<Boolean> by lazy {
        combine(cuentaDeTarjetas, connectivityMonitor?.isConnected ?: flowOf(false),
            connectivityMonitor?.isServerReachable ?: flowOf(false)) { cuenta, ruta, servidor ->
            !cuenta || (ruta && servidor)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, !cuentaDeTarjetas.value ||
            (connectivityMonitor?.isConnected?.value == true && connectivityMonitor.isServerReachable.value))
    }

    private fun bloquearCuentaSinRed(): Boolean {
        if (bloqueoDelSaldoActual()) return true
        if (!cuentaDeTarjetas.value || (connectivityMonitor?.isConnected?.value == true &&
                connectivityMonitor.isServerReachable.value)) return false
        _state.value = PaymentFlowState.Error(com.avoqado.pos.giftcards.domain.TextosDeTarjetas.CUENTA_SIN_RED,
            PaymentErrorSource.NETWORK)
        return true
    }

    private val _state = MutableStateFlow<PaymentFlowState>(PaymentFlowState.Loading)
    val state: StateFlow<PaymentFlowState> = _state.asStateFlow()

    /**
     * 🔴 DINERO. El premio de cartilla NO se pudo aplicar (o se aplicó por otro monto que el del
     * carrito): el cajero tiene que saberlo, porque el total que cobra ya no es el que anunció.
     * null = nada que decir. Nunca en silencio.
     */
    private val _avisoDelPremio = MutableStateFlow<String?>(null)
    val avisoDelPremio: StateFlow<String?> = _avisoDelPremio.asStateFlow()

    fun descartarAvisoDelPremio() {
        _avisoDelPremio.value = null
    }

    /**
     * 🔴 DINERO. El servidor cobró un precio distinto del que mostró la caja (201 con `priceChanges`) o lo rechazó en línea
     * (409 `ORDER_PRICE_CHANGED`): se dice con palabras y «Entendido» (no se esfuma solo). null = nada que decir. Espejo de
     * `avisoDePrecio` de iOS.
     */
    private val _avisoDePrecio = MutableStateFlow<String?>(null)
    val avisoDePrecio: StateFlow<String?> = _avisoDePrecio.asStateFlow()

    fun descartarAvisoDePrecio() {
        _avisoDePrecio.value = null
    }

    /** Lo que el servidor corrigió en ESTA venta (un 409 y el 201 del reintento, acumulados). Va al carrito en la completion. */
    private var cambiosDeEstaVenta: List<CambioDePrecio> = emptyList()

    /** El total que vio el cajero antes del primer 409 de esta venta. null = no hubo 409: no se dice «Total nuevo». */
    private var totalAntesDelRechazoDePrecio: Int? = null

    /** D7 (hz:ca384958:D7): la corrección del 409 `ORDER_TOTAL_CHANGED` que espera al CARRITO. Se entrega una vez ([tomarTotalCambiado]). */
    private var totalCambiadoPorEntregar: com.avoqado.pos.pos.data.model.TotalCambiadoDelCobro? = null

    /**
     * D7: el cobro se cerró por ese 409: ningún toque tardío elige, crea, cobra ni registra hasta el siguiente `startPaymentFlow`.
     * También con el aviso temprano de la cita (hz:62375354:D2): «Volver al carrito» es la única salida.
     */
    private var cerradoPorElTotal = false

    /** D7: lo que `CheckoutScreen` le pasa a `CartViewModel.cerrarCobro`, en cada salida del cobro. */
    fun tomarTotalCambiado(): com.avoqado.pos.pos.data.model.TotalCambiadoDelCobro? =
        totalCambiadoPorEntregar.also { totalCambiadoPorEntregar = null }

    /** El último aviso de precio publicado: uno idéntico no reaparece tras «Entendido». */
    private var ultimoAvisoDePrecio: String? = null

    /**
     * Apartados de efectivo de una venta que YA terminó cobrada por otro camino (otra llave, tarjeta) y cuyo borrado NO se pudo
     * escribir en el aparato. Mientras existan, ningún cobro sale: primero se reintenta el borrado (ver
     * [primeroDescartarLosPendientes]). No se sueltan al empezar otra venta: soltarlos los daría por cobrados (D2 v7).
     */
    private val porDescartar = linkedSetOf<String>()

    /** Lo que el servidor CONFIRMÓ del premio al crear la venta (0 si no lo aplicó). null = aún no se sabe. */
    private var premioConfirmadoCents: Int? = null

    /**
     * 🔴 Cuánto bajó la cuenta el premio, para el ticket y la pantalla del cliente: lo confirmado si ya se
     * sabe, si no el estimado del carrito. Sin esto el ticket diría «Subtotal $100 · Total $70» sin el
     * renglón que explica la diferencia.
     */
    private fun premioEnLaCuenta(cart: CartState): Int = premioConfirmadoCents ?: cart.stampRewardCents
    private var completionConsumed = false

    /**
     * La propina la captura el CLIENTE en su pantalla: requiere
     * pantalla montada Y que el negocio lo haya activado en Ajustes (tener el
     * hardware no garantiza que el cliente esté enfrente).
     */
    val customerDisplayActive: StateFlow<Boolean> = customerDisplay.customerCapturesInput

    private val _onlineTerminals = MutableStateFlow<List<OnlineTerminal>>(emptyList())
    val onlineTerminals: StateFlow<List<OnlineTerminal>> = _onlineTerminals.asStateFlow()
    private var hayListaDeTerminales = false

    /// Terminal availability, probed UP-FRONT at flow start (the audit's
    /// flagship late-validation fix). Before, availability was only checked
    /// AFTER tip+rating when the user picked CARD — a venue with zero online
    /// terminals walked the whole flow only to dead-end at "No hay terminales".
    enum class TerminalAvailability { CHECKING, AVAILABLE, NONE, ERROR }
    private val _terminalAvailability = MutableStateFlow(TerminalAvailability.CHECKING)
    val terminalAvailability: StateFlow<TerminalAvailability> = _terminalAvailability.asStateFlow()

    /**
     * D68 #12 (prueba final del 13-nov): la sonda corrió CON internet y sin terminal conectada (gris, «No hay terminales conectadas»),
     * se cortó la red y el gris se quedó: el cajero leía «no hay terminales» cuando lo cierto era «sin internet», y sólo «Reintentar»
     * lo destrababa. Ahora el gris sólo vale con red; sin red la fila se toca y el cobro dice «Sin conexión: el cobro con tarjeta
     * necesita internet…» ([TARJETA_SIN_RED]). Sin monitor (pruebas a mano), como antes.
     */
    val terminalesNoConectadas: StateFlow<Boolean> by lazy {
        combine(_terminalAvailability, connectivityMonitor?.isConnected ?: flowOf(true),
            connectivityMonitor?.isServerReachable ?: flowOf(true)) { disponibilidad, ruta, servidor ->
            terminalesNoConectadasCon(disponibilidad, ruta && servidor)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, terminalesNoConectadasCon(_terminalAvailability.value,
            connectivityMonitor?.let { it.isConnected.value && it.isServerReachable.value } ?: true))
    }

    /**
     * Tarjeta de la nube na8a23ce (encargo 0199df): sin red, el subtítulo del cobro decía «Envía el cobro a una terminal para procesar el
     * pago» ([SUBTITULO_SIN_RED]). La MISMA señal que apaga el gris de la fila de la terminal (D68 #12): sin ruta o sin servidor. Sin monitor (pruebas a mano), con red.
     */
    val sinRedEnElCobro: StateFlow<Boolean> by lazy {
        combine(connectivityMonitor?.isConnected ?: flowOf(true), connectivityMonitor?.isServerReachable ?: flowOf(true)) { ruta, servidor ->
            !(ruta && servidor)
        }.stateIn(viewModelScope, SharingStarted.Eagerly,
            connectivityMonitor?.let { !(it.isConnected.value && it.isServerReachable.value) } ?: false)
    }

    private var cartState: CartState? = null
    // Copias del cobro, anteriores a cualquier suspensión; el piso/sucursal vivos pueden cambiar después.
    private var mesaDelCobro: com.avoqado.pos.tables.data.TableSession.Active? = null
    /** hz:a5bfa5e4:D6: un abono con saldo salta el recibo y sigue en la cuenta sólo fuera de una mesa (la mesa sigue su propio camino). */
    val cobroDeMesa: Boolean get() = mesaDelCobro != null
    internal val meseroDelCobro: String? get() = mesaDelCobro?.meseroNombre
    /** El contexto de la sesión de mesas al abrir el cobro: con él se libera la mesa de ESTA venta aunque ya haya otra. */
    private var contextoDeLaMesaDelCobro = 0L

    /** La mesa de una venta, fotografiada antes de su primera suspensión (familia B). */
    private data class MesaCapturada(
        val mesa: com.avoqado.pos.tables.data.TableSession.Active,
        val venueId: String,
        val contexto: Long,
    )

    private fun mesaCapturada(venueId: String): MesaCapturada? =
        mesaDelCobro?.let { MesaCapturada(it, venueId, contextoDeLaMesaDelCobro) }

    /**
     * D5 · B1: ¿el efectivo de [orderId] va por la cola de mesas? La abierta sin red y la que se cobra con `cobroSinRed`. hz:14c40593:D4 (A12):
     * lo dice la foto del cobro, no la sesión viva: si la cuenta sube con el cobro abierto, la sesión ya trae el id del SERVIDOR, pero este
     * cobro sigue con la llave de aquí, que sólo la cola traduce (un `/pay` contesta 404 y no se encola).
     */
    private fun vaPorLaColaDeMesas(orderId: String?): Boolean =
        mesaDelCobro?.let { (it.isProvisional || it.cobroSinRed) && it.orderId == orderId } == true

    private var nombreDelNegocioDelCobro: String = "Avoqado"
    /** D4 (mesas40): quien tiene la sesión al abrir el cobro — «Atendió» sin mesero ni vendedor elegido. Nunca «Staff». */
    private var nombreDeLaSesionDelCobro: String? = null
    private var selectedMethod: PaymentMethod? = null
    /**
     * Las estrellas se piden ya pagado, sobre el ticket ([com.avoqado.pos.customerdisplay.CalificacionYaPagada], founder, 25-dic-2026):
     * ningún cobro nuevo las lleva. ponytail: `rating` sigue pasando por el motor del cobro, siempre null; las ventas en cola de antes
     * sí lo traen (`PaymentSyncService`). Quitarlo toca ~40 renglones de dinero sin cambiar nada: que vaya aparte.
     */
    private val currentRating: Int? = null
    private var currentTipCents: Int = 0
    /** hz:2ff61ccf:D2: lo que faltaba según la tablet al elegir la propina sin haber leído la cuenta. null = no hay ninguna por guardar. */
    private var faltabaAlElegirSinLeer: Int? = null
    private var createdOrderId: String? = null
    private var createdOrderNumber: String? = null  // folio real del backend
    /**
     * La última orden que este cobro creó o cobró, con su folio. El carrito liga la parte 2 de una venta dividida sólo por el
     * id (`resumeOrderId`); sin esto su ticket caía a los últimos 4 del id y cada parte decía otro folio (Codex plan-r2 #2).
     * En memoria, igual que ese vínculo: con la app cerrada entre partes se pierden los dos.
     */
    private var ultimoFolio: Pair<String, String>? = null

    private fun recordarFolio() {
        val orden = createdOrderId?.takeIf { it.isNotBlank() } ?: return
        val folio = createdOrderNumber?.takeIf { it.isNotBlank() } ?: return
        ultimoFolio = orden to folio
    }

    /**
     * Etapa 3 del KDS (3.4): el `externalId` con el que se creó (o encoló) la orden de ESTA venta — la base del folio
     * `sale:<externalId>` de la marca del papel de respaldo. Se copia aquí porque `paymentIdempotencyKey` se limpia al
     * llegar a Success, antes de que la comanda salga.
     */
    private var externalIdDeLaVenta: String? = null

    /// Re-entrancy guard: a fast double-tap on a cash preset or a terminal row
    /// used to enter processCashPayment/confirmPayment TWICE — both saw
    /// createdOrderId == null and created two orders + recorded two payments.
    /// Set synchronously at entry, cleared centrally when the flow reaches a
    /// terminal state (Success/Error) — see the collector in startFlowGuard().
    private var isProcessingPayment = false

    /// One idempotency key per payment SESSION (not per attempt): a retry after
    /// a network-error-but-server-recorded response reuses the key so the
    /// backend can dedupe instead of recording a SECOND payment. Cleared on
    /// Success (same collector as the processing flag) and on cancel/reset.
    private var paymentIdempotencyKey: String? = null

    /**
     * hz:f32fb920:D1: el pago de vales en efectivo que se quedó sin respuesta, con la generación de su venta. «Reintentar» lo manda
     * igual (misma llave y orden) mientras siga siendo esa venta; cualquier otro camino lo deja atrás.
     */
    private var pagoDeValesSinRespuesta: Pair<Int, suspend () -> Unit>? = null

    private fun sessionIdempotencyKey(): String =
        paymentIdempotencyKey ?: java.util.UUID.randomUUID().toString().also { paymentIdempotencyKey = it }

    /**
     * 🔴 D2 v7 (24-oct): las llaves de efectivo que ESTA venta guardó en el aparato ANTES de mandarlas (ver `reservarEfectivo`):
     * la del intento actual y las de intentos anteriores de la misma venta (p. ej. la del 409 de precio). Son del flujo mientras
     * la venta viva, sea cual sea el desenlace que vio la cajera: el aparato nunca las borra por lo que contestó la red.
     * - Las borra (y espera el borrado) una ACCIÓN de la cajera sobre esta venta: «Cancelar» ([descartarApartadosDeEstaVenta]),
     *   volver a cobrarla con otra llave (el apartado nuevo reemplaza a los viejos) o terminarla cobrada por otro camino.
     * - Empezar otra venta, recrear la pantalla u `onCleared` NO deciden nada: se sueltan y se dan por cobradas (Toast).
     */
    private val apartadosDeEstaVenta = linkedSetOf<String>()

    /** La llave que apartó el intento de efectivo EN CURSO (null = el intento actual no apartó). Es la del cobro si termina bien. */
    private var apartadoDelIntento: String? = null

    /** Un «Cancelar» está escribiendo el borrado de los apartados: ni otro «Cancelar» ni un cobro nuevo hasta que termine. */
    private var descartandoApartados = false

    /** Codex r15 #1: `onCleared` ya corrió. Un borrado que termina después suelta lo que no pudo borrar ([descartarApartadosDeEstaVenta]). */
    private var destruido = false

    /**
     * 🔴 Ronda final (A5, espejo de iOS `alFallarElIntento`): el apartado del intento EN CURSO si es «Ya pagó de otra forma»
     * (método manual o tipo del catálogo). No es de [apartadosDeEstaVenta]: nunca se borra ni se da por cobrado; si el intento
     * falla se suelta y queda «sin confirmar», como hoy.
     */
    private var reservaNoEfectivo: String? = null

    /**
     * Ronda final (M-1, espejo de iOS): el último «Cancelar» no pudo borrar los apartados. Mientras siga así, «Reintentar» de la
     * pantalla de error reintenta la CANCELACIÓN, nunca el cobro.
     */
    private var cancelacionFallida = false

    /**
     * Ronda final (A3, Codex r8 #5): cuál venta está en pantalla. Sólo `startPaymentFlow` la cambia (la generación cambia también
     * al cancelar): una respuesta tardía de una venta ANTERIOR no escribe nada en la nueva.
     */
    private var ventaEnCurso = 0

    /** hz:f240839f:D15: la solicitud que ESTA venta mandó a la terminal. El servicio es uno para todas: «Cancelar» sólo toca la propia. */
    private var envioDeEstaVenta: String? = null

    /**
     * Qué dice la pantalla de resultado de un cobro encolado, EN VIVO (30-sep-2026: «Se sincronizará
     * cuando haya conexión» se quedaba pegado aunque la cola ya hubiera subido la venta).
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val sincronizacionDelCobro: StateFlow<com.avoqado.pos.payment.data.model.SincronizacionDelCobro> =
        _state
            .map { (it as? PaymentFlowState.Success)?.takeIf { exito -> exito.isQueued } }
            .distinctUntilChanged()
            .flatMapLatest { exito ->
                if (exito == null) flowOf(SincronizacionDelCobro.NINGUNA) else conRedSeEstaRegistrando(sincronizacionDe(exito.colaDelCobro))
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, com.avoqado.pos.payment.data.model.SincronizacionDelCobro.NINGUNA)

    /**
     * Pendiente CON red (WiFi y SERVIDOR) = se está subiendo, no espera a la conexión. E1 (obs. 2) lo hizo para la máquina; D9
     * (hz:77672fb6:D9, QA de D6 en la SAMSUNG) para toda la cola: con un 408/429 de un intermediario o la red lenta, el recibo
     * decía «Se sincronizará cuando haya conexión» con el WiFi bien. Sólo la pantalla: los desenlaces siguen leyendo [sincronizacionDe].
     */
    private fun conRedSeEstaRegistrando(estado: Flow<SincronizacionDelCobro>): Flow<SincronizacionDelCobro> = combine(
        estado,
        connectivityMonitor?.let { m -> combine(m.isConnected, m.isServerReachable) { ruta, servidor -> ruta && servidor } } ?: flowOf(false),
    ) { s, conRed -> if (s == SincronizacionDelCobro.PENDIENTE && conRed) SincronizacionDelCobro.REGISTRANDO else s }

    /**
     * E1 (recorrido real, el FAIL) y full-testing (WARN 1): lo que la pantalla de éxito de un cobro de la MÁQUINA afirma de su cierre, en vivo
     * y decidido como su papel ([com.avoqado.pos.maquina.cierreQueSeEnsena]): el cambio sólo si la máquina lo respalda, y «Te debemos $X de
     * cambio… · Folio» o «Revisar en el panel · Folio». null = no es un cobro de la máquina.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val cierreQueSeEnsena: StateFlow<com.avoqado.pos.maquina.CierreQueSeEnsena?> =
        _state
            .map { ((it as? PaymentFlowState.Success)?.colaDelCobro as? ColaDelCobro.Maquina)?.referenceCC }
            .distinctUntilChanged()
            .flatMapLatest { ref -> ref?.let { maquinaDeEfectivo?.cierreDelFolio(it) } ?: flowOf(null) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * El estado de UN cobro encolado según su cola, en vivo. Lo leen el aviso «Venta sincronizada» y el renglón del sello
     * ([cambiarLaPromesaAlSincronizar]): la MISMA señal, para que la pantalla nunca diga dos cosas distintas.
     */
    private fun sincronizacionDe(cola: ColaDelCobro?): Flow<SincronizacionDelCobro> = when (cola) {
        is ColaDelCobro.Pagos -> cashPaymentRepository.observarEstado(cola.id).map(SincronizacionDelCobro::dePago)
        is ColaDelCobro.Outbox -> syncOutbox.observarEstado(cola.intentId).map(SincronizacionDelCobro::deIntent)
        // E1 (obs. 2): la máquina encola SIEMPRE, también con red; «Registrando la venta…» lo pone [conRedSeEstaRegistrando].
        is ColaDelCobro.Maquina -> maquinaDeEfectivo?.sincronizacion(cola.referenceCC) ?: flowOf(SincronizacionDelCobro.PENDIENTE)
        // Encolado sin fila que mirar: se queda como hasta hoy, pendiente.
        null -> flowOf(SincronizacionDelCobro.PENDIENTE)
    }

    /** El id que el SERVIDOR le dio a UN cobro encolado; null si aún no sube, si su fila ya se limpió o si no quedó pago. */
    private suspend fun pagoDelServidorDe(cola: ColaDelCobro?): String? = try {
        when (cola) {
            is ColaDelCobro.Pagos -> cashPaymentRepository.pagoDelServidor(cola.id)
            is ColaDelCobro.Outbox -> syncOutbox.pagoDelServidor(cola.intentId)
            is ColaDelCobro.Maquina -> maquinaDeEfectivo?.pagoDelServidor(cola.referenceCC)
            null -> null
        }
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    /**
     * hz:2d85d6fc:D5: el pago del cobro encolado que está EN PANTALLA, en cuanto dice «Venta sincronizada»: con él se prenden «Enviar por
     * correo» y «WhatsApp». Va aparte de `Success.paymentId` a propósito: cambiarlo ahí repetiría la animación de «cobrado».
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val pagoYaSincronizado: StateFlow<String?> =
        _state
            .map { (it as? PaymentFlowState.Success)?.takeIf { exito -> exito.isQueued } }
            .distinctUntilChanged()
            .flatMapLatest { exito ->
                if (exito == null) flowOf(null)
                else sincronizacionDe(exito.colaDelCobro)
                    .map { if (it == SincronizacionDelCobro.SINCRONIZADA) pagoDelServidorDe(exito.colaDelCobro) else null }
                    .onStart { emit(null) }
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** El pago y el recibo cuyo ticket se manda. De uno encolado, sólo SU pago: los `last…` pueden ser de una parte anterior de la mesa. */
    private fun ticketEnPantalla(): Pair<String?, String?> =
        if ((_state.value as? PaymentFlowState.Success)?.isQueued == true) pagoYaSincronizado.value to null
        else lastPaymentId to lastReceiptAccessKey

    /** Por qué no hay ticket que mandar (lo lee la cajera, y el cliente en su pantalla). */
    private fun sinTicketQueMandar(): String = when (sincronizacionDelCobro.value) {
        SincronizacionDelCobro.PENDIENTE, SincronizacionDelCobro.REGISTRANDO -> "El ticket se podrá mandar en cuanto se sincronice la venta."
        else -> "No se encontró el identificador del ticket"
    }

    /**
     * 🔴 Un 4xx al crear la orden NO significa "no pasó nada".
     *
     * Con promociones el server crea la orden PRIMERO y aplica el combo después:
     * si el combo no se puede aplicar, anula la orden y libera el `externalId`
     * — pero esa limpieza es best-effort. Si falla, la llave queda tomada por
     * una orden CANCELADA y vacía, y el reintento con la MISMA llave entra por
     * el atajo de idempotencia: 201 con una orden de $0 y el combo regalado.
     *
     * Por eso un rechazo de negocio estrena llave. Es seguro: si la orden no se
     * creó, no hubo cobro que deduplicar.
     *
     * 🔴 Y SÓLO un rechazo de negocio (4xx de nuestra API). Un fallo de RED
     * —timeout, socket cerrado— conserva la llave a propósito: ahí el intento
     * lento SÍ pudo aterrizar, y estrenarla crearía una SEGUNDA orden en vez de
     * deduplicar contra la primera. Es la regla 2.4 de offline-first.
     *
     * 🔴 hz:ca384958:D14: tampoco un 4xx que NO dijo nuestra API (`rechazoDeLaApi = false`): 408/429, el JSON o la página de un
     * intermediario, o el 409 que arma la app tras un 201. Tras una respuesta perdida, la orden A pudo crearse; con llave nueva el
     * siguiente «Reintentar» creaba y cobraba B, y A quedaba abierta (con el premio canjeado, si lo llevaba).
     */
    private fun estrenarLlaveTrasRechazoDeOrden(error: Throwable) {
        // Codex r6 #1: salvo que la llave siga en duda ([altaSinVenta]): un intento anterior pudo crear la venta y el reintento la recupera.
        if (esNoDeLaApiAlCrear(error) && paymentIdempotencyKey !in llavesConAltaEnviada) paymentIdempotencyKey = null
    }

    /** D14: el SERVIDOR dijo «no» a crear esta venta (4xx con su marca). Sólo así la creación queda resuelta y la llave se estrena. */
    private fun esNoDeLaApiAlCrear(error: Throwable): Boolean =
        error is OrderRepository.ServerException && error.code in 400..499 && error.rechazoDeLaApi

    /**
     * hz:ca384958:D3 (Codex r4 #1): crear la venta nunca salió del aparato. Las marcas («combo enviado» y «creación en duda») se ponen
     * antes de llamar, para que un «Cancelar» a media conexión no las pierda; TODA salida local que prueba que nada salió las quita
     * aquí, en un solo lugar: el cajón que espera su apertura, cualquier alto de [OrderRepository.createOrder] antes de la red
     * ([OrderRepository.AltaSinSalir]) y [com.avoqado.pos.core.data.network.RendirseRapido], que lanza antes de mandar nada. Un fallo
     * de conexión común no prueba nada (OkHttp pudo reenviar el POST que ya había salido): ése sigue en duda.
     */
    private fun noSalioDelAparato(error: Throwable): Boolean =
        error is EsperaSuTurno || error is OrderRepository.AltaSinSalir ||
            error is com.avoqado.pos.core.data.network.RendirseRapido.SinRespuestaReciente

    /**
     * Codex r5 #1: las llaves con algún intento de alta que pudo salir del aparato. Se anota justo antes de mandar ([intentoDeAlta]); un
     * alto local sólo prueba que ESE intento no salió, así que no resuelve la llave si uno anterior de la misma ya pudo salir (su
     * respuesta perdida pudo dejar la venta creada, con el premio apartado). Se quita al resolverse la creación.
     */
    private val llavesConAltaEnviada = mutableSetOf<String>()

    /** Justo antes de mandar el alta con [llave]: true si un intento anterior de esa llave ya pudo salir. */
    private fun intentoDeAlta(llave: String): Boolean = !llavesConAltaEnviada.add(llave)

    /**
     * La creación quedó resuelta sin venta en el SERVIDOR: su «no» (D14) o un alta que nunca salió del aparato, ni este intento ni uno
     * anterior de la misma llave (Codex r4 #1, r5 #1). Se llama una vez por fallo.
     *
     * Codex r6 #1: con un combo y un intento anterior que pudo salir, sólo asienta un «no» que habla de la llave ([hablaDeLaLlave]). Los
     * demás (un vendedor dado de baja, otra validación) el SERVIDOR los da antes del candado de la llave, mientras el primer intento
     * todavía puede crear la venta y apartar el premio: la duda sigue y, al «Cancelar», A16 le pregunta al SERVIDOR.
     */
    private fun altaSinVenta(error: Throwable, llave: String, salioAntes: Boolean): Boolean {
        val noDeLaApi = esNoDeLaApiAlCrear(error) && (!salioAntes || comboEnviado == null || hablaDeLaLlave(error))
        val sinVenta = noDeLaApi || (noSalioDelAparato(error) && !salioAntes)
        if (sinVenta) llavesConAltaEnviada -= llave
        return sinVenta
    }

    /**
     * Codex r6 #1: el «no» del alta prueba que esa llave no tiene venta. El SERVIDOR sólo da estos códigos dentro de la transacción del
     * alta, después de tomar el candado de la llave y de ver que no tenía venta (`crearVentaDeMostradorEnTx`, order.mobile.service.ts):
     * la llave cerrada, el efectivo que no alcanza para el combo y el combo en un solo pago. La venta cancelada con esa llave la armamos
     * aquí con la orden que el SERVIDOR devolvió por ella.
     *
     * Codex r7 §3: el precio o el total que cambiaron (`ORDER_PRICE_CHANGED`, `ORDER_TOTAL_CHANGED`) NO están: salen tras el candado pero
     * dejan la llave abierta, y un intento anterior todavía en camino podría crear la venta si el precio regresa. Con ellos la duda
     * sigue: en este cobro el reintento usa la MISMA llave (el SERVIDOR decide bajo su candado) y, al salir, [salirDelFlujo] se la
     * encarga al coordinador.
     *
     * Codex r8 §4: tampoco `STAMP_COMBO_CASH_SHORT` ni `STAMP_COMBO_ONE_PAYMENT`: revierten SU intento y dejan la llave abierta igual.
     * Sólo `ORDER_KEY_RELEASED` (un cierre durable) prueba que esa llave ya no tendrá venta. Con ellos la venta vuelve al carrito con su
     * aviso como siempre ([salirPorRechazoDelCombo]) y esa salida entrega la llave en duda.
     */
    private fun hablaDeLaLlave(error: Throwable): Boolean = error is OrderRepository.ServerException &&
        (error.codigo in NO_TRAS_EL_CANDADO_DE_LA_LLAVE || error.message == OrderRepository.VENTA_CANCELADA_CON_ESTA_LLAVE)

    private val NO_TRAS_EL_CANDADO_DE_LA_LLAVE = setOf("ORDER_KEY_RELEASED")

    /** Quien compra sólo un paquete de clases todavía no recibe nada: no se le pregunta en ninguna pantalla (hz:736a17d8:D1). */
    private fun soloPaquetes() = cartState?.items.orEmpty().let { it.isNotEmpty() && it.all { r -> r.type is CartItemType.CreditPack } }

    /** Lo que decide esta caja; en qué pantalla y cuántas preguntas, lo dice el SERVIDOR con el ticket. */
    private fun estaVentaSeCalifica() =
        settings.showReviewScreen && !cuentaDeTarjetas.value && origenDelCobro.pideCalificacionYPropina && !soloPaquetes() &&
            // A domicilio, enfrente está el repartidor. Un cobro de puros importes llega al SERVIDOR sin su tipo: por eso lo dice la caja.
            cartState?.orderType != "DELIVERY"

    /**
     * 🔴 D4 (5-nov): la identidad de este intento, en disco ANTES de salir, en la fila de los paquetes de esta venta. Si la app muere, con
     * ella se pregunta si el cobro sucedió; sin intentos no salió ninguno. false = no se pudo guardar y el cobro no debe salir.
     */
    private fun anotarIntentoDePaquetes(tipo: com.avoqado.pos.customers.data.IntentoDeCobro.Tipo, id: String): Boolean {
        val cart = cartState ?: return true
        val llevaPaquetes = cart.items.any { it.type is CartItemType.CreditPack }
        return pendingGrantQueue?.anotarIntento(cart.identidadDeVenta, com.avoqado.pos.customers.data.IntentoDeCobro(tipo, id), llevaPaquetes) ?: true
    }

    /** La llave de este cobro (efectivo u «otra forma»), anotada; si el disco no la acepta, el error sale y el cobro no empieza. */
    private fun anotarLlaveDePaquetes(llave: String): Boolean {
        val tipo = if (manualMethod == null && selectedTender == null) {
            com.avoqado.pos.customers.data.IntentoDeCobro.Tipo.EFECTIVO
        } else {
            com.avoqado.pos.customers.data.IntentoDeCobro.Tipo.OTRA_FORMA
        }
        if (anotarIntentoDePaquetes(tipo, llave)) return true
        isProcessingPayment = false
        _state.value = PaymentFlowState.Error(
            message = "No se pudo guardar el cobro. Intenta de nuevo antes de recibir el pago.",
            source = PaymentErrorSource.UNKNOWN,
        )
        return false
    }

    /**
     * 🔴 Guarda el cobro en efectivo en el aparato ANTES de mandarlo (regla «se persiste antes de tocar
     * la red», `.claude/rules/todo-funciona-sin-red.md` pregunta 2). Con la MISMA llave que el intento
     * en línea, la creación de la orden y la cola: si la app muere a media petición, al reabrir se da
     * por cobrado (D2 v7) y sube con esa llave, y el servidor deduplica en vez de crear otra venta.
     *
     * 🔴 D2 v7: es volver a cobrar ESTA venta. Si es con otra llave (tras el 409 de precio o un rechazo que la estrenó), el
     * apartado nuevo borra los de los intentos anteriores en la MISMA escritura; con la misma llave reemplaza su propia fila.
     * Ya no suelta nada al empezar: los apartados de la venta son del flujo hasta que la cajera decide.
     *
     * No se reserva donde no hay cola que lo pueda reproducir: fichas de área (su cobro no se encola),
     * mesa abierta sin red (va por el outbox, que ya guarda antes) y venta con premio de lealtad (el
     * canje es en línea a propósito).
     *
     * @return 🔴 qué apartado quedó en disco (también si la venta cambió mientras se escribía). Con [Apartado.EFECTIVO] la venta en el
     *   cajón la anota su salida de `EN_VUELO` (`SalidaDelApartado`), no este intento (rediseño r9). Con CUALQUIER apartado la orden de
     *   esta venta no se cancela si otra empezó (ruling N1 de la ronda corta) y la fila lleva su orden e importe antes del `/pay`.
     */
    private suspend fun reservarEfectivo(
        generacion: Int,
        /**
         * 🔴 Ronda final (A1, Codex r8 #1): la foto de los apartados de ESTA venta, tomada al EMPEZAR el intento (antes de la primera
         * suspensión, en su generación). Leerla al escribir podía traer los de OTRA venta que empezó mientras tanto, y borrarlos.
         */
        anterioresDeEstaVenta: List<String>,
        cart: CartState?,
        total: Int,
        cashReceivedCents: Int,
        changeCents: Int,
        tipCapturado: Int,
        splitCapturado: String,
        llave: String,
        manualCapturado: com.avoqado.pos.payment.domain.ManualPaymentMethod?,
        tenderCapturado: com.avoqado.pos.payment.domain.TenderTypeOption?,
        pedido: CreateOrderRequest?,
        ordenCapturada: String?,
        empleadoCapturado: String,
        clienteCapturado: String?,
        ratingCapturado: Int?,
        venueCapturado: String,
        provisionalCapturada: Boolean,
        permiteColaCapturada: Boolean,
        cajaCapturada: String?,
        /** Agregado 2 de la ronda corta: quién cobra (la sesión al confirmar). La venta que el flujo anote va a su nombre. */
        actorCapturado: String,
        nombreActorCapturado: String,
        /** D1: el papel de esta parte ([papelDeLaParte]). Null = la reserva no lleva copia. */
        papel: PapelDelCobro? = null,
        /** D12: el saldo que la cuenta debe quedar tras este cobro hecho con la copia; el MISMO viaja a la cola. null = no aplica. */
        restanteEsperadoCents: Int? = null,
        /** Codex r3 #2: lo que corre justo antes del INSERT ([reservarConPermisoVigente]). */
        antesDeGuardar: (() -> Unit)? = null,
        /** Redondeo de efectivo: el ajuste y su modo de ESTE intento, guardados con la fila ANTES de la red. */
        redondeoCents: Int = 0,
        modoDeRedondeo: String? = null,
        /**
         * r10 #2: la orden NUEVA de una venta con premio o cupón ya nació (con el premio o el cupón ya validados por el SERVIDOR): su fila
         * se escribe ahora, antes del `/pay`, con el importe, el ajuste y el cambio definitivos. Antes del POST de la orden no se aparta.
         */
        trasCrearLaOrden: Boolean = false,
        /** Codex POS r1 #3: el cambio que vio la cajera, si no es [changeCents]; va a la captura para el aviso al reabrir. */
        cambioEnsenadoCents: Int? = null,
        /** M1: la caja del aparato con que EMPEZÓ esta venta (`cajaDelCobro`), capturada por quien llama. */
        cajaDelAparato: String?,
        loQueVio: com.avoqado.pos.payment.data.LoQueVio? = null,
    ): Apartado {
        if (cart == null || pedido == null) return Apartado.NINGUNO
        if (!permiteColaCapturada) return Apartado.NINGUNO
        if (provisionalCapturada) return Apartado.NINGUNO
        if (cart.pendingStampRewardId != null && cart.premioAplica && !trasCrearLaOrden) return Apartado.NINGUNO
        // D5: sin orden todavía, el cupón no se aparta: el apartado se sube como venta de la cola, donde el cupón no se valida.
        val ordenExistente = ordenCapturada?.takeIf { it.isNotBlank() }
        if (cart.couponCode != null && ordenExistente == null) return Apartado.NINGUNO
        // Encargo 1afe04 (Codex r2 #2 y r3): con un descuento que pide aprobación o un «Ajuste de precio» el apartado se guarda igual
        // (si la app muere tras crear la venta, el efectivo no se pierde), pero NO se da por cobrado solo: sin red esa venta no se
        // cobra ni se encola (D4 r2 #1), así que subirlo al reiniciar la registraría sin aprobar. Queda «sin confirmar» para una persona.
        // D13 (Codex r3 #1): la cortesía con PIN, igual (D15: sin red no se encola; su token no va a disco).
        val seDaPorCobrada = !((cart.pideAprobacionDeGerente || pideAprobacionPorElServidor || cortesiaDeProductoConPin(cart)) &&
            ordenExistente == null)
        try {
            cashPaymentRepository.reservarCobro(
                orderRequest = pedido,
                amountCents = total - tipCapturado,
                tipCents = tipCapturado,
                splitType = splitCapturado,
                staffId = empleadoCapturado,
                cashTenderedCents = cashReceivedCents,
                changeCents = changeCents,
                rating = ratingCapturado,
                orderId = ordenExistente,
                // La MISMA identidad con que se crea la orden en línea: si la creación sí llegó, el
                // reintento la encuentra en vez de crear otra. Codex POS r2 #1: también la orden que ACABA de nacer con esa llave
                // (cupón o premio): su pedido guardado lleva `llave`, no `offline-order:<llave>`, o la consulta por llave lo rechaza.
                orderExternalId = if (ordenExistente == null || trasCrearLaOrden) llave else null,
                customerId = clienteCapturado,
                idempotencyKey = llave,
                manualMethod = manualCapturado,
                tenderType = tenderCapturado,
                venueId = venueCapturado,
                cajaDelCobro = cajaCapturada,
                cajaDelAparato = cajaDelAparato,
                // D1: la copia del papel viaja con la reserva, ANTES de la red: si la app muere, la cola la reenvía.
                lineasDelTicket = papel?.copia(total - tipCapturado),
                // Si la venta ya cambió, este intento guarda SU captura sin borrar nada.
                enLugarDe = if (generacion == paymentGeneration) anterioresDeEstaVenta else emptyList(),
                restanteEsperadoCents = restanteEsperadoCents,
                antesDeGuardar = antesDeGuardar,
                seDaPorCobradaAlAbandonar = seDaPorCobrada,
                cashRoundingCents = redondeoCents,
                cashRoundingMode = modoDeRedondeo,
                cambioEnsenadoCents = cambioEnsenadoCents,
                loQueVio = loQueVio,
                tarjetaPorConfirmar = tarjetaPorConfirmarDe(generacion, llave),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: PermisoVencido) {
            throw e // no se guardó nada: quien llama vuelve a comprometer
        } catch (e: PagoMixtoSinConexion) {
            throw e
        } catch (e: Exception) {
            // No POST without its original durable capture. The caller presents the error. Los apartados viejos siguen del flujo.
            throw IllegalStateException("No se pudo guardar el cobro. Intenta de nuevo antes de recibir el pago.", e)
        }
        cashPaymentRepository.recordarCajero(llave, actorCapturado, nombreActorCapturado)
        val efectivoPuro = manualCapturado == null && tenderCapturado == null
        val apartado = if (efectivoPuro) Apartado.EFECTIVO else Apartado.OTRA_FORMA
        if (generacion != paymentGeneration) {
            // La venta de este intento ya no está en pantalla (otra venta empezó mientras se escribía): nadie decide por él.
            cashPaymentRepository.olvidarReservaEnMemoria(llave)
            barrerYa() // ronda final: lo soltado se da por cobrado en el acto
            return apartado
        }
        apartadosDeEstaVenta.removeAll(anterioresDeEstaVenta.toSet()) // se borraron en la misma escritura (o es su misma llave)
        if (efectivoPuro) {
            apartadosDeEstaVenta += llave
        } else {
            reservaNoEfectivo = llave // «Ya pagó de otra forma»: sigue como hoy (A5)
        }
        apartadoDelIntento = llave
        return apartado
    }

    /**
     * hz:15ec4b14:D11: esta venta se cobra de otra forma con una tarjeta suya que nadie sabe si pasó. Viaja con el cobro para que, si las dos
     * pasaron, el SERVIDOR les avise al dueño y a los gerentes. null = lo de siempre.
     */
    private fun tarjetaPorConfirmarDe(generacion: Int, llave: String): String? {
        // Primero la que se guardó con este cobro: si justo ésa se supo que pasó antes de mandarlo, con otra (o sin ninguna) nadie avisaba.
        tarjetaDeLaLlave?.takeIf { it.first == llave }?.let { return it.second }
        return cartState?.takeIf { generacion == paymentGeneration }
            ?.let { terminalPaymentService.porConfirmarDe(it.llaveParaLaMaquina).lastOrNull()?.requestId }
            ?.also { tarjetaDeLaLlave = llave to it }
    }
    private var tarjetaDeLaLlave: Pair<String, String>? = null

    /** Lo que [reservarEfectivo] dejó en disco para este intento. */
    private enum class Apartado {
        /** Sin apartado (premio, vales, mesa provisional, sin carrito): nada durable antes de la red. */
        NINGUNO,
        /** Efectivo puro: si nadie decide, se da por cobrado; su venta la anota su salida de `EN_VUELO`. */
        EFECTIVO,
        /** «Ya pagó de otra forma» (método manual o tipo del catálogo): queda «sin confirmar» y lo decide una persona. */
        OTRA_FORMA,
    }

    /**
     * Borra, y ESPERA a que quede escrito, cada apartado de [llaves] (sólo los `EN_VUELO` con captura). false = el disco falló:
     * los que no se pudieron borrar siguen siendo del flujo.
     */
    private suspend fun descartar(llaves: Collection<String>, porCuentaYaPagada: Boolean = false): Boolean = try {
        withContext(kotlinx.coroutines.NonCancellable) {
            llaves.forEach {
                if (porCuentaYaPagada) cashPaymentRepository.descartarPorCuentaYaPagada(it) else cashPaymentRepository.descartarReservaRechazada(it)
            }
        }
        true
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e("💵", "No se pudieron borrar los apartados $llaves: ${e.message}")
        false
    }

    /**
     * 🔴 D2 v7 — «Cancelar» de la cajera sobre ESTA venta: se borran, y se espera a que quede escrito, todos sus apartados de
     * efectivo, sea cual sea el desenlace que vio (es su decisión, tomada sabiendo si tiene el billete). true = ya no queda
     * ninguno y la pantalla puede cerrarse. false = no se pudo: la pantalla dice «No se pudo cancelar el cobro. Intenta de
     * nuevo.», no se cierra y los apartados siguen del flujo. Con el POST del efectivo en vuelo no hay cancelación (punto 5).
     */
    suspend fun descartarApartadosDeEstaVenta(): Boolean {
        if (cobroProtegidoEnCurso()) return false
        return borrarApartadosDeEstaVenta()
    }

    private suspend fun borrarApartadosDeEstaVenta(): Boolean {
        if (descartandoApartados) return false
        val llaves = apartadosDeEstaVenta.toList()
        if (llaves.isEmpty()) return true
        // 🔴 Codex r14 B1: la venta dueña de estas llaves, y las llaves fuera de la lista ANTES del disco: si otra venta empieza mientras
        // se borran, no las suelta (soltarlas las daría por cobradas a medio borrar). El borrado de las llaves de A termina igual.
        val venta = ventaEnCurso
        apartadosDeEstaVenta.removeAll(llaves.toSet())
        descartandoApartados = true
        try {
            // 🔴 Codex r15 #1: el desenlace se decide en NonCancellable, así que también corre si la pantalla se destruyó mientras se
            // borraba. Lo que no se pudo borrar y ya no tiene dueño (pantalla destruida u otra venta) se suelta y se barre en el acto,
            // como en cualquier suelta; si no, quedaba EN_VUELO reservado por un ViewModel muerto, sin barrido, hasta reiniciar.
            val borrados = withContext(kotlinx.coroutines.NonCancellable) {
                val ok = descartar(llaves)
                if (!ok && (destruido || otraVenta(venta))) {
                    llaves.forEach(cashPaymentRepository::olvidarReservaEnMemoria)
                    barrerYa()
                }
                ok
            }
            // Nadie decide ya por A: nada se escribe en B ni en una pantalla destruida.
            if (destruido || otraVenta(venta)) return false
            if (!borrados) {
                apartadosDeEstaVenta += llaves // siguen del flujo
                _cancelFailure.value = com.avoqado.pos.payment.domain.CancelacionDeCobro.NO_SE_PUDO_CANCELAR_EL_COBRO
                return false
            }
            cancelacionFallida = false
            if (apartadoDelIntento in llaves) apartadoDelIntento = null
            return true
        } finally {
            descartandoApartados = false
        }
    }

    /** Los cierres genéricos ignoran el último pago en curso. El lector tiene su propia acción con folio. */
    private fun cobroProtegidoEnCurso(): Boolean =
        (_state.value as? PaymentFlowState.Processing)?.efectivoEnVuelo == true || ultimoPagoEnCurso()

    private fun ultimoPagoEnCurso(): Boolean = when (val fase = _state.value) {
        is PaymentFlowState.Processing -> fase.ultimoPagoDeMesa != null
        is PaymentFlowState.SentToTerminal -> fase.ultimoPagoDeMesa != null
        is LeyendoLaCuenta -> fase.esperaReciboDeMesa
        else -> false
    }

    /**
     * D12 (final fix, I-2): un cobro de este aparato (tarjeta, saldo de regalo, efectivo, «Ya pagó de otra forma»; desde «Pedidos», el
     * carrito, Mesas o la bandeja) pone al día la copia de «Pedidos»: si no, al irse la red se volvía a ofrecer «Cobrar $X en efectivo»
     * de una cuenta recién pagada. Todos los cobros terminan en este `Success`; sólo toca filas que ya están en la copia.
     */
    private fun ponerAlDiaLaCopia(c: PaymentCompletion, encolado: Boolean, venue: String? = secureStorage.venueId) {
        val copia = copiaDeCuentas ?: return
        val evidencia = evidenciaDelCobro(c, encolado) ?: return
        val orderId = c.orderId ?: return
        if (venue == null) return
        // El turno de AHORA: una lectura que salió antes del cobro ya no la regresa a cobrable. Menor 3 (ronda 2): se anota en el acto (no
        // suspende) y en orden, y leer, decodificar y guardar la copia va fuera del hilo principal.
        copia.anotarYa(venue, orderId, evidencia, copia.abrirLectura())
        viewModelScope.launch(kotlinx.coroutines.NonCancellable) {
            runCatching { copia.aplicarAnotado(venue) }
                .onFailure { Log.w("💵", "No se pudo guardar en la copia de «Pedidos» el cobro de $orderId: ${it.message}") }
        }
    }

    /**
     * La venta se cobró (D2 v5, punto 2). El apartado del intento que cobró sólo se suelta (ya subió, se encoló o se da por
     * cobrado); los de intentos anteriores de esta venta sobran y se borran. Si ese borrado falla, se reintenta antes del
     * siguiente cobro ([primeroDescartarLosPendientes]).
     */
    private fun alCobrarLaVenta(st: PaymentFlowState.Success): kotlinx.coroutines.Job? {
        val cobrado = apartadoDelIntento?.takeIf { st.method == PaymentMethod.CASH }
        val anteriores = apartadosDeEstaVenta.filter { it != cobrado }
        apartadosDeEstaVenta.clear()
        apartadoDelIntento = null
        reservaNoEfectivo?.takeIf { it != cobrado }?.let(cashPaymentRepository::olvidarReservaEnMemoria)
        reservaNoEfectivo = null
        if (cobrado == null && anteriores.isEmpty()) return null
        return viewModelScope.launch(kotlinx.coroutines.NonCancellable) {
            cobrado?.let { llave ->
                runCatching { cashPaymentRepository.soltarReserva(llave) }
                    .onFailure { Log.e("💵", "No se pudo soltar el apartado cobrado $llave: ${it.message}") }
            }
            if (anteriores.isNotEmpty() && !descartar(anteriores)) porDescartar += anteriores
        }
    }

    /**
     * La venta ya no está en pantalla sin que la cajera decidiera (otra venta, pantalla recreada, `onCleared`): sus apartados
     * dejan de ser del flujo y la cola los da por cobrados con su misma llave (D2 v7, punto 3). Nunca borra.
     */
    private fun soltarLosApartadosDeEstaVenta() {
        soltarLaReservaNoEfectivo()
        if (apartadosDeEstaVenta.isEmpty()) return
        apartadosDeEstaVenta.forEach(cashPaymentRepository::olvidarReservaEnMemoria)
        apartadosDeEstaVenta.clear()
        apartadoDelIntento = null
        barrerYa()
    }

    /** A5: «Ya pagó de otra forma» que no se cobró se suelta (queda «sin confirmar», como hoy); nunca se borra ni se da por cobrado. */
    private fun soltarLaReservaNoEfectivo() {
        val llave = reservaNoEfectivo ?: return
        reservaNoEfectivo = null
        if (apartadoDelIntento == llave) apartadoDelIntento = null
        cashPaymentRepository.olvidarReservaEnMemoria(llave)
    }

    /** Ronda 1 (M4): lo soltado se da por cobrado EN EL ACTO (aunque haya una vuelta corriendo) y la cola lo sube ya. */
    private fun barrerYa() {
        runCatching { paymentSyncService.darPorCobradasLasAbandonadasYa(); paymentSyncService.syncNow() }
            .onFailure { Log.e("💵", "No se pudo pedir la vuelta de la cola; los apartados suben en la siguiente: ${it.message}") }
    }

    /**
     * 🔴 Ronda final (A2, Codex r8 #6): un fallo inesperado del cobro en efectivo (p. ej. el encolado sin red que truena) no tumba la
     * app ni deja «Procesando» sin salida: sale el error del efectivo y la cajera decide; su apartado sigue del flujo («Cancelar» lo
     * borra; salir sin cancelar lo da por cobrado, v7).
     */
    private fun alFallarElEfectivo(generacion: Int) = kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
        Log.e("💵", "El cobro en efectivo falló sin desenlace: ${e.message}", e)
        if (generacion != paymentGeneration) return@CoroutineExceptionHandler
        isProcessingPayment = false
        _state.value = PaymentFlowState.Error(MENSAJE_EFECTIVO_SIN_GUARDAR, PaymentErrorSource.UNKNOWN)
    }

    /**
     * 🔴 LA CAJA DE LA VENTA, leída UNA vez al confirmar el cobro (efectivo sin red en el turno correcto, 21-oct-2026).
     *
     * Va en la reserva (antes de la red) y en cada encolado, siempre la MISMA: si la caja abierta cambiara a media petición (una
     * adopción, otro aparato que cierra), la venta seguiría siendo de la caja en que se cobró. Es el id que el aparato tiene
     * (local si la apertura no ha llegado; el del servidor si se abrió con red o se adoptó de otro aparato); la cola lo
     * traduce al reproducir. Leerla nunca detiene una venta: si falla, el cobro va sin caja, como hoy.
     */
    /**
     * 🔴 Codex apps r1 #1: la caja de ESTA venta todavía espera a que su apertura llegue al servidor (la cola del cajón la retiene
     * detrás del cierre de la caja anterior, que espera a sus ventas). Mandar el efectivo EN LÍNEA ahora lo sumaría a la caja
     * anterior, que el servidor sigue viendo abierta. Se trata como sin red: va a la cola con su caja y sube detrás de su apertura.
     * Leerlo nunca detiene una venta: si falla, va en línea como hoy.
     */
    private fun laCajaEsperaSuApertura(caja: String?): Boolean =
        caja != null && runCatching { caja in cashDrawerRepository.cajasQueEsperanSuApertura() }.getOrDefault(false)

    /**
     * hz:0dc01bdd:D1 (Codex r7 #2): a la cuenta le falta subir un cambio que este aparato guardó antes que este efectivo (el tipo elegido sin
     * internet). Mandado directo se le adelantaba: el SERVIDOR cerraba la cuenta y rechazaba el cambio. Guardado sale detrás, con la regla de
     * siempre (`TrabajoSinResolver.vaAntesDe`). Leerlo nunca detiene una venta: si falla, va en línea como hoy.
     */
    private suspend fun laCuentaTieneCambiosPorSubir(venueId: String, mesa: MesaCapturada?): Boolean = mesa != null && try {
        syncOutbox.trabajoSinResolverDeLaOrden(venueId, mesa.mesa.idsDeLaOrden).enCamino > 0
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { false }

    /**
     * El «sin red» de [laCajaEsperaSuApertura] y de [laCuentaTieneCambiosPorSubir]: un IOException, así que cada camino lo encola como siempre
     * ([OrderRepository.isQueueableError]).
     */
    private class EsperaSuTurno : java.io.IOException("Este cobro va detrás de algo que todavía no sube al servidor")

    /**
     * Varias cajas (hz:de3ca3e4:D1): la caja del APARATO al empezar este cobro, como viaja en `cajaDelCobro` (`PRINCIPAL`, `NINGUNA` o el
     * id). La fija [startPaymentFlow] y no la cambia el sondeo, salvo en la venta de tarjetas, que la relee al confirmar el efectivo
     * ([cajaDelAparatoAlConfirmar], vc-r6 #3). null = el aparato no la conoce (SERVIDOR viejo): el cuerpo no la lleva.
     * No es la gaveta (`cajaCapturada`, la sesión del cajón).
     */
    internal var cajaDelAparatoDelCobro: String? = null
        private set

    private fun leerCajaDelAparato(): String? =
        runCatching { cashDrawerRepository.cajaDelAparato()?.paraElCobro?.takeIf { it.isNotBlank() } }.getOrNull()

    /**
     * La caja del aparato con que se confirma el efectivo, leída antes de la primera suspensión. vc-r6 #3 (founder, ronda 7: «A»): la
     * venta de tarjetas (desde «Pedidos» o el cobro directo) cobra con la caja que el aparato tiene AL TOCAR «Efectivo», como Square,
     * nunca con la de cuando se abrió la pantalla de pago. Las demás ventas, con la de cuando EMPEZARON ([startPaymentFlow], vc-r3 #1).
     * Un reintento de la misma venta (ya con su efectivo apartado) conserva la del primer toque: ese POST pudo haber llegado.
     */
    private fun cajaDelAparatoAlConfirmar(): String? {
        if (cuentaDeTarjetas.value && apartadosDeEstaVenta.isEmpty()) cajaDelAparatoDelCobro = leerCajaDelAparato()
        return cajaDelAparatoDelCobro
    }

    /**
     * La gaveta de ESTE cobro, por la caja del aparato con que EMPEZÓ ([cajaDelAparato], la capturada), nunca la caja actual (sección 2
     * de la revisión de la Task 15; vc-r3 #1): manda el sondeo, salvo una apertura de este aparato más nueva, y si no Room
     * ([com.avoqado.pos.cashdrawer.data.CashDrawerRepository.sesionVigenteDelCobro]). Sin la puerta (pruebas viejas), como antes.
     */
    private suspend fun cajaAbiertaAlConfirmar(cajaDelAparato: String?): String? = try {
        if (puertaDeLaCaja != null) puertaDeLaCaja.sesionDelCobro(cajaDelAparato)
        else cashDrawerRepository.getOpenSession()?.id?.takeIf { it.isNotBlank() }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("💵", "No se pudo leer la caja abierta; el cobro sigue sin caja: ${e.message}")
        null
    }

    // MARK: - Se cobra el precio que vio el cliente (17-oct)

    /**
     * El carrito del cobro con el precio que decidió el servidor. Con [cambios] vacío no toca nada y devuelve false. Las partes
     * por artículo o iguales se recalculan; el monto que eligió el cajero se conserva, topado al total nuevo.
     *
     * ponytail: el carrito de `CartViewModel` sólo se corrige al confirmar el cobro (la completion). Si el cajero cancela tras un
     * 409 sin cobrar, conserva el precio viejo; el siguiente cobro vuelve a recibir el 409 y se corrige solo.
     */
    private fun corregirPrecios(cambios: List<CambioDePrecio>, congelar: Boolean): Boolean {
        if (cambios.isEmpty()) return false
        val corregido = cartState?.conPreciosDelServidor(cambios, congelar) ?: return false
        cartState = corregido
        // D10 (Codex r1 #4): con el precio corregido la parte puede pasar a ser TODO lo que falta: se lleva todos los productos.
        if (_splitType.value == "BYPRODUCT" && parteDeLaSeleccion(corregido).todoLoQueFalta) {
            splitSelectedItemIds = corregido.items.map { it.id }.toSet()
        }
        if (splitBaseAmountOverride != null) splitBaseAmountOverride = resolveSplitBaseAmount(corregido)
        cambiosDeEstaVenta = acumularCambiosDePrecio(cambiosDeEstaVenta, cambios)
        return true
    }

    /** El aviso de lo acumulado en esta venta; el «Total nuevo» sólo cuenta si hubo un 409. null limpia uno que ya no aplica. */
    private fun publicarAvisoDePrecio(totalNuevoCents: Int, cambioDeMasCents: Int = 0, cambioCorrectoCents: Int? = null) {
        val aviso = avisoDePrecioDeLaCreacion(cambiosDeEstaVenta, totalNuevoCents, totalAntesDelRechazoDePrecio, cambioDeMasCents, cambioCorrectoCents)
        if (aviso == ultimoAvisoDePrecio) return
        ultimoAvisoDePrecio = aviso
        _avisoDePrecio.value = aviso
    }

    /**
     * 🔴 DINERO. 409 `ORDER_PRICE_CHANGED` al crear la orden: el servidor no creó nada y no se tomó dinero (la cola sin red nunca
     * lo recibe). 🔴 D2 v7: el apartado de este intento NO se borra aquí —recibir un «no» no es una decisión de la cajera—; sigue
     * del flujo y se borra cuando ella decide: al guardar el apartado del nuevo intento (otra llave) o al tocar «Cancelar». Si
     * la pantalla se va sin que decida, se da por cobrado. Llave nueva, precios corregidos SIN congelar, catálogo nuevo y el
     * total nuevo a la vista.
     */
    private fun volverAElegirTrasCambioDePrecio(error: Throwable, cambios: List<CambioDePrecio>, totalAntes: Int, tipCapturado: Int) {
        estrenarLlaveTrasRechazoDeOrden(error)
        if (totalAntesDelRechazoDePrecio == null) totalAntesDelRechazoDePrecio = totalAntes
        corregirPrecios(cambios, congelar = false)
        if (comboSinCotizarSale(cartState)) return // Rumbo A (A3): con los precios nuevos el combo se cotiza otra vez
        val nuevo = currentBaseAmount() + tipCapturado
        publicarAvisoDePrecio(totalNuevoCents = nuevo)
        refrescoDelCatalogo?.refrescarAhora()
        isProcessingPayment = false
        _state.value = PaymentFlowState.SelectingPaymentMethod(nuevo)
    }

    /** Con tarjeta, la venta ya creada debe más de lo que se veía: no se cobró nada; se dice y el siguiente toque cobra ESA venta. */
    private fun volverAElegirConElTotalNuevo(totalCents: Int, antes: String? = null) {
        _avisoDePrecio.value = listOfNotNull(antes, avisoDeTotalNuevoDeLaCuenta(totalCents)).joinToString("\n")
        isProcessingPayment = false
        _state.value = PaymentFlowState.SelectingPaymentMethod(totalCents)
    }

    /**
     * 🔴 DINERO. D7 (hz:ca384958:D7): el SERVIDOR no creó la venta con premio porque su total no era el que vio el cliente (409
     * `ORDER_TOTAL_CHANGED`; nada se cobró ni se canjeó). La corrección, con lo que esta venta ya corrigió antes, espera al CARRITO, y el
     * cobro ya no acepta toques: la cajera revisa el total en el carrito y vuelve a tocar «Cobrar».
     */
    private fun guardarTotalCambiado(
        t: com.avoqado.pos.pos.data.model.TotalCambiado, cart: CartState, pagadoPorFueraCents: Int? = null, propinaPorFueraCents: Int = 0,
    ) {
        cambiosDeEstaVenta = acumularCambiosDePrecio(cambiosDeEstaVenta, t.cambiosDePrecio)
        totalCambiadoPorEntregar = com.avoqado.pos.pos.data.model.TotalCambiadoDelCobro(
            cart.identidadDeVenta, t.copy(cambiosDePrecio = cambiosDeEstaVenta), pagadoPorFueraCents, propinaPorFueraCents,
        )
        cerradoPorElTotal = true
    }

    /** D7: la misma salida que «Cancelar». Una venta con premio no aparta antes de crear, así que casi siempre sale directo al carrito. */
    private fun cerrarCobroPorTotalCambiado() {
        isProcessingPayment = false
        val venta = ventaEnCurso
        viewModelScope.launch {
            if (borrarApartadosDeEstaVenta()) {
                alSalirSinCobrar()
                salirDelFlujo()
            } else if (!otraVenta(venta)) {
                _state.value = PaymentFlowState.Error(message = "No se pudo cancelar el cobro. Intenta de nuevo.", source = PaymentErrorSource.SERVER)
            }
        }
    }

    /** D7 (r8 #3): con el total revisado, el 201 ES el total que vio el cliente: sus `priceChanges` (un extra que bajó) no corrigen nada. */
    private fun cambiosQueCorrigen(pedido: CreateOrderRequest, respuesta: CreateOrderResponse, porFuera: Boolean): List<CambioDePrecio> =
        when {
            totalRevisadoPorElServidor(pedido, respuesta) != null -> emptyList()
            // v30 (r31 #1, #2): como `develop`, que nunca manda el precio visto de un extra: tomar sólo la baja del extra, sin el descuento
            // que la compensaba, cobraba $41 de una venta de $51. Por fuera («Ya pagó de otra forma») tampoco: ese dinero ya entró, así que
            // se registra lo que entró y no lo que hoy vale el extra (founder, 7-dic; hz:nube0000:nba5c5af).
            pedido.stampRewardExpectedTotal != null || porFuera -> respuesta.data?.priceChanges.orEmpty().filter { it.modifierId == null }
            else -> respuesta.data?.priceChanges.orEmpty()
        }

    /**
     * 🔴 DINERO. D7 (r29 #1, r30 #2): el total que vio el cliente, sólo si el SERVIDOR dice que lo revisó y lo registró
     * (`stampReward.totalRevisado`). Un SERVIDOR anterior ignora el campo y no lo manda: null, y el cobro sale como hoy.
     */
    private fun totalRevisadoPorElServidor(pedido: CreateOrderRequest, respuesta: CreateOrderResponse): Int? =
        pedido.stampRewardExpectedTotal?.takeIf { respuesta.data?.stampReward?.totalRevisado == true }

    /**
     * D7: el pedido de mostrador con premio lleva el total que vio el cliente (o null, y sale como hoy) si se cobra en la caja. El que entra
     * por fuera («Ya pagó de otra forma» o un tipo que no abre el cajón) con un premio de UNA parte sale como en `develop`, sin total ni
     * extras: el dinero ya entró y un 409 lo dejaría sin registrar (v35, decisión del founder: A). Con un COMBO viaja siempre, también por
     * fuera (dirección B, hz:ca384958:D3, 15-dic): si el SERVIDOR calcula otro total no nace nada y la cajera, con la clienta enfrente,
     * vuelve a cobrar con el total nuevo. Con un premio de una parte, el precio de los extras sólo viaja con el total y si este SERVIDOR ya
     * mostró que revisa (v32, r33 #2), y con todos los renglones completos. Con el combo cotizado (A2, A4), siempre que los renglones estén
     * completos: la misma condición que su cotización.
     */
    private fun conTotalQueVioElCliente(pedido: CreateOrderRequest, cart: CartState, porFuera: Boolean): CreateOrderRequest {
        val total = com.avoqado.pos.pos.data.model.totalQueVioElCliente(cart)?.takeIf { !porFuera || cart.premioEsCombo }
        return pedido.copy(
            // Codex rumbo A r2 #1: con el combo cotizado se garantiza el TOTAL, no cada renglón («A · exacto en dinero»). Lo que vio cada
            // renglón haría que el SERVIDOR rechazara por renglón con el total igual, y cada «Cobrar» repetiría el mismo 409.
            items = if (cart.desgloseDelCombo != null) pedido.items.map { it.copy(lineaQueVioElCliente = null) } else pedido.items,
            stampRewardExpectedTotal = total,
            // A2 y A4 (Codex rumbo A r2 #3): con el combo cotizado van siempre (efectivo, terminal y por fuera), sin la bandera: el alta
            // manda el mismo cuerpo que la cotización, cuyo SERVIDOR ya los lee. El premio de una parte, como antes: con el total y la bandera.
            preciosDeExtras = com.avoqado.pos.pos.data.model.renglonesCompletos(cart) && (cart.desgloseDelCombo != null ||
                total != null && com.avoqado.pos.pos.data.model.RevisionDelTotal.laHaceElServidor),
        )
    }

    /**
     * 🔴 DINERO. D7 v16-v18 (hz:ca384958:D7), «una sola salida al carrito»: el 409 de total, o el de precio de una venta con premio cuyo
     * dinero se cobra en la caja (el que entró por fuera con un premio de una parte sigue como hoy, dentro del cobro: r18 #2; con un combo,
     * como en la caja: dirección B), sólo con sus precios (v21). null = el rechazo sigue como hoy.
     */
    private fun correccionDelRechazo(error: Throwable, cart: CartState, porFuera: Boolean): com.avoqado.pos.pos.data.model.TotalCambiado? {
        val ex = error as? OrderRepository.ServerException ?: return null
        ex.totalCambiado?.let {
            com.avoqado.pos.pos.data.model.RevisionDelTotal.laHaceElServidor = true
            return it
        }
        if ((porFuera && !cart.premioEsCombo) || cart.pendingStampRewardId == null || !cart.premioAplica || ex.cambiosDePrecio.isEmpty()) return null
        return com.avoqado.pos.pos.data.model.TotalCambiado(
            premioAplicado = true, premioCents = null, motivoDelPremio = null,
            // v21 (r21 #1, r22 #2): sólo los precios, como hoy. Tomar además los descuentos sin el extra del combo o de un renglón sin hora
            // de catálogo (que el 409 no puede nombrar) rompía cambios que hoy se compensan.
            descuentos = emptyList(), cambiosDePrecio = ex.cambiosDePrecio,
        )
    }

    /** hz:d412f812:D1: la caja que se le dice al SERVIDOR en línea. Lo que entró al cajón después de contarlo no es de ese corte; lo cobrado por fuera no cambia. */
    private suspend fun cajaQueViaja(venue: String, gaveta: String?, delAparato: String?, manual: com.avoqado.pos.payment.domain.ManualPaymentMethod?, tender: com.avoqado.pos.payment.domain.TenderTypeOption?): String? =
        if (!cobradoPorFuera(manual, tender) && cashDrawerRepository.seCobroTrasContar(venue, gaveta, delAparato)) com.avoqado.pos.cashdrawer.data.CAJA_NINGUNA else delAparato

    /** D7: el efectivo de «Ya pagó de otra forma» o de un tipo del catálogo que no abre el cajón ya entró por fuera de la caja. */
    private fun cobradoPorFuera(manual: com.avoqado.pos.payment.domain.ManualPaymentMethod?, tender: com.avoqado.pos.payment.domain.TenderTypeOption?) =
        manual != null || (tender != null && tender.opensCashDrawer != true)

    /**
     * hz:e0b12f00:D2 y D4: los tokens del PIN de gerente de ESTE intento, por permiso (un uso; valen 60 s en el servidor). Nunca se
     * guardan en disco. Viajan juntos en `X-Permission-Override`, separados por coma: cada revisión del SERVIDOR gasta sólo el suyo.
     */
    private val permisosDeGerente = linkedMapOf<String, String>()
    private var pidiendoPinDeCortesia = false

    /**
     * D13 (hz:ca384958): la venta ([ventaEnCurso]) cuya cajera tocó «Reintentar». Tras una caída, la bandera «sin servidor» sólo se
     * apaga con una respuesta buena o con el ping de cada 10 s: con ella, [primeroElPinDeCortesia] decía «Sin conexión» sin intentar.
     * Con esta marca, si la bandera dice «sin red», se le pregunta UNA vez al SERVIDOR antes de decidir. Se gasta al usarla.
     */
    private var reintentoDeLaVenta: Pair<Int, PaymentMethod?>? = null

    /**
     * D13 (Codex r1 #2/#3/#5): la pregunta al SERVIDOR en curso: de qué venta y generación del cobro es, y qué había en pantalla antes de
     * «Procesando…». Sólo cuenta como candado mientras sigan siendo las de ahora ([preguntaVigente]): «Cancelar», «Salir» u otra venta
     * suben la generación o la venta y la sueltan solas, sin que un toque de la venta siguiente se pierda.
     */
    private class PreguntaAlServidor(val venta: Int, val generacion: Int, val anterior: PaymentFlowState, val avisoSinRed: String)

    private var preguntaAlServidor: PreguntaAlServidor? = null

    private fun preguntaVigente(): PreguntaAlServidor? =
        preguntaAlServidor?.takeIf { it.venta == ventaEnCurso && it.generacion == paymentGeneration }

    /** hz:e0b12f00:D2 (Codex r1 #1): el SERVIDOR dijo que el descuento de esta venta regala aunque la app no lo esperaba. */
    private var pideCortesiaPorElServidor = false

    /** D4: el SERVIDOR pidió aprobar un descuento aunque la app no lo esperaba (catálogo o permisos guardados de otro momento). */
    private var pideAprobacionPorElServidor = false

    /**
     * Los permisos de gerente que le faltan a esta venta para crearse, en orden. Codex r2 #2: si el SERVIDOR ya dijo que no (permisos
     * guardados viejos), manda él, no la lista del aparato.
     * - hz:e0b12f00:D2: un «Descuento de la cuenta» que deja en $0 los productos (`orders:comp`).
     * - D15 (hz:87f4b879:D15): un PRODUCTO regalado (cortesía del renglón o descuento de catálogo tipo cortesía), también `orders:comp`.
     * - D4 (hz:f34960c5:D4): un % o fijo con «Requiere aprobación» (`tpv-orders:discount`).
     */
    private fun permisosQueFaltan(cart: CartState, roles: com.avoqado.pos.core.domain.RoleManager): List<String> = buildList {
        val regala = cart.descuentoDeCuentaRegala || cart.regalaUnProducto || pideCortesiaPorElServidor
        if (regala && (!roles.canCompOrders || pideCortesiaPorElServidor)) {
            add(PERMISO_DE_CORTESIA)
        }
        if ((cart.pideAprobacionDeGerente || pideAprobacionPorElServidor) && (!roles.canApproveDiscounts || pideAprobacionPorElServidor)) {
            add(PERMISO_DE_APROBACION)
        }
    }

    /**
     * hz:e0b12f00:D2 (igual que la TPV, D1) y D4: lo que esta venta necesita de un gerente se pide ANTES de crear la venta y de apartar
     * el efectivo, un PIN por permiso. El cobro es `FAIL_FAST`: ahí el teclado no se abre solo con el 403. true = este toque se detiene
     * aquí: se dijo por qué (PIN apagado, sin red), o espera el PIN y [seguir] reanuda el cobro con el token ya guardado. Cancelar el
     * teclado no manda ni guarda nada. D4: un descuento que pide aprobación no se cobra sin red para nadie (lo subiría la cola sin aprobar).
     */
    private fun primeroElPinDeCortesia(seguir: () -> Unit): Boolean {
        if (pidiendoPinDeCortesia || preguntaVigente() != null) return true
        val cart = cartState ?: return false
        // Con la orden ya creada (mesa, parte siguiente de una venta dividida) su descuento ya lo decidió el servidor al crearla.
        if (!createdOrderId.isNullOrBlank()) return false
        // Codex r2 #3: sólo si este cobro CREA la venta con su descuento. La venta rápida de puros importes libres (`/fast`) y los
        // vales no lo mandan al servidor (fuera de la promesa, como en la TPV). D4: con un descuento que pide aprobación la venta
        // rápida sí crea su orden (`esVentaRapidaDividida`); los vales los decide el SERVIDOR (sin PIN).
        if (valesDelCobro() != null || !(hasProductItems(cart) || esVentaRapidaDividida(cart))) return false
        val sinRed = connectivityMonitor?.let { !(it.isConnected.value && it.isServerReachable.value) } == true
        // La marca es de ESTA venta y del medio que se reintentó (Codex r1 #4): el efectivo tras reintentar la lista de terminales no pregunta.
        val pidioReintento = reintentoDeLaVenta == (ventaEnCurso to selectedMethod)
        reintentoDeLaVenta = null
        // Sólo con red en el aparato: sin WiFi ni datos no hay a quién preguntarle y el aviso sale al instante, como siempre.
        if (sinRed && pidioReintento && connectivityMonitor?.isConnected?.value == true && hayQueDecidirSinRed(cart)) {
            preguntarAlServidorAntesDeDecidir(avisoSinRed(cart), seguir)
            return true
        }
        if (cart.pideAprobacionDeGerente && sinRed) {
            _state.value = PaymentFlowState.Error(DESCUENTO_CON_APROBACION_SIN_RED, PaymentErrorSource.NETWORK)
            return true
        }
        // Sin quien sepa los permisos (pruebas viejas) decide el servidor, como hoy.
        val roles = rolesDeSaldo ?: return false
        val permiso = permisosQueFaltan(cart, roles).firstOrNull { it !in permisosDeGerente } ?: return false
        val coordinador = managerOverrideCoordinator
        val esCortesia = permiso == PERMISO_DE_CORTESIA
        // D14 (hz:87f4b879:D14): con el PIN apagado no hay nada que reintentar y no es una falla del cobro: aviso gris, sin «Reintentar».
        if (!tpvSettingsRepository.managerPinOverrideEnabled.value || coordinador == null) {
            _state.value = PaymentFlowState.Error(
                if (esCortesia) textoDeCortesia(cart, CORTESIA_DE_PRODUCTO_LA_DA_UN_GERENTE, CORTESIA_DE_CUENTA_LA_DA_UN_GERENTE)
                else DESCUENTO_CON_APROBACION_LO_APLICA_UN_GERENTE,
                PaymentErrorSource.SOLO_GERENTE,
            )
            return true
        }
        if (sinRed) {
            _state.value = PaymentFlowState.Error(
                if (esCortesia) textoDeCortesia(cart, CORTESIA_DE_PRODUCTO_SIN_RED, CORTESIA_DE_CUENTA_SIN_RED) else DESCUENTO_CON_APROBACION_SIN_RED,
                PaymentErrorSource.NETWORK,
            )
            return true
        }
        pidiendoPinDeCortesia = true
        val venta = ventaEnCurso
        // D4: el gerente ve qué aprueba («Descuento: 10% gerencial»); D15: y qué regala («Cortesía: Helado»), porque con los dos salen
        // dos teclados seguidos.
        val contexto = if (esCortesia) nombresQueRegala(cart)?.let { "Cortesía: $it" }
            else nombresQuePidenAprobacion(cart)?.let { "Descuento: $it" }
        viewModelScope.launch {
            val token = try {
                val autorizo = if (contexto == null) coordinador.preauthorize(permiso) else coordinador.preauthorize(permiso, contexto = contexto)
                if (autorizo) coordinador.tomarPreautorizado(permiso) else null
            } finally {
                pidiendoPinDeCortesia = false
            }
            // Canceló, venció o ya es otra venta: no sale nada.
            if (token == null || otraVenta(venta)) return@launch
            permisosDeGerente[permiso] = token
            seguir()
        }
        return true
    }

    /** D13: ¿con la bandera «sin red» este cobro se detendría por su descuento con aprobación o por un PIN de gerente? */
    private fun hayQueDecidirSinRed(cart: CartState): Boolean {
        if (cart.pideAprobacionDeGerente) return true
        val roles = rolesDeSaldo ?: return false
        return permisosQueFaltan(cart, roles).any { it !in permisosDeGerente } &&
            tpvSettingsRepository.managerPinOverrideEnabled.value && managerOverrideCoordinator != null
    }

    /**
     * D13 (hz:ca384958): la cajera tocó «Reintentar» y la bandera todavía dice «sin red». Se le pregunta UNA vez a la salud profunda
     * del SERVIDOR (`elServidorContesta`, que apaga la bandera si contesta bien) mientras ella ve «Procesando…». Si contesta, el cobro
     * sigue por el mismo camino (PIN si hace falta, y la venta); si no, el mismo aviso de siempre, sin PIN, sin crear y sin encolar.
     * «Cancelar» u otra venta mientras pregunta: no sale nada.
     */
    private fun preguntarAlServidorAntesDeDecidir(avisoSinRed: String, seguir: () -> Unit) {
        val monitor = connectivityMonitor ?: return
        // Codex r1 #5: lo que había en pantalla (el aviso con «Reintentar») regresa antes de seguir: si el gerente cierra el PIN, la cajera
        // queda donde estaba y no en un «Procesando…» sin salida.
        val pregunta = PreguntaAlServidor(ventaEnCurso, paymentGeneration, _state.value, avisoSinRed)
        preguntaAlServidor = pregunta
        _state.value = PaymentFlowState.Processing(currentBaseAmount() + currentTipCents)
        viewModelScope.launch {
            // Codex r1 #6: plazo TOTAL (resolver, conectar y leer); al vencer cuenta como «no».
            val contesto = monitor.elServidorContestaEn(PLAZO_DE_LA_PREGUNTA_AL_SERVIDOR_MS, aunqueNadieContestara = true)
            // Codex r1 #2/#3: la soltaron «Cancelar», «Salir», otra venta o la salida de la pantalla: no sale nada.
            if (preguntaAlServidor !== pregunta) return@launch
            preguntaAlServidor = null
            if (preguntaSoltada(pregunta)) return@launch
            // No contestó: el aviso sin red de ESTA venta, el que valía al preguntar, sin volver a leer la bandera (Codex r1 #1) ni los
            // permisos (Codex r2 #1): nada sigue solo. La marca ya se gastó, así que nunca pregunta en bucle.
            if (!contesto) {
                _state.value = PaymentFlowState.Error(pregunta.avisoSinRed, PaymentErrorSource.NETWORK)
                return@launch
            }
            // Contestó: la bandera ya se apagó y el cobro sigue (PIN si hace falta) desde la pantalla que había.
            _state.value = pregunta.anterior
            seguir()
        }
    }

    /** D13: el aviso que el cobro daría sin red para este carrito (el mismo que pone [primeroElPinDeCortesia]). */
    private fun avisoSinRed(cart: CartState): String {
        if (cart.pideAprobacionDeGerente) return DESCUENTO_CON_APROBACION_SIN_RED
        val faltaCortesia = rolesDeSaldo?.let { roles -> permisosQueFaltan(cart, roles).firstOrNull { it !in permisosDeGerente } } == PERMISO_DE_CORTESIA
        return if (faltaCortesia) textoDeCortesia(cart, CORTESIA_DE_PRODUCTO_SIN_RED, CORTESIA_DE_CUENTA_SIN_RED) else DESCUENTO_CON_APROBACION_SIN_RED
    }

    private fun preguntaSoltada(pregunta: PreguntaAlServidor): Boolean =
        pregunta.venta != ventaEnCurso || pregunta.generacion != paymentGeneration || _state.value !is PaymentFlowState.Processing

    /** D13 (Codex r1 #3): la pantalla del cobro se fue a media pregunta: su respuesta ya no hace nada y el aviso vuelve a su lugar. */
    private fun soltarPreguntaAlServidor() {
        val pregunta = preguntaAlServidor ?: return
        preguntaAlServidor = null
        if (!preguntaSoltada(pregunta)) _state.value = pregunta.anterior
    }

    /** D4: los nombres de los descuentos de esta venta que piden aprobación, para el teclado del gerente. */
    private fun nombresQuePidenAprobacion(cart: CartState): String? =
        (listOfNotNull(cart.orderDiscount?.takeIf { it.pideAprobacion && !cart.descuentoDeCuentaDormido }?.name) +
            cart.items.filter { it.itemDiscountPideAprobacion && !it.isCortesia }.mapNotNull { it.itemDiscountName } +
            // Encargo 1afe04: el encargado ve también que aprueba un «Ajuste de precio».
            listOfNotNull(AJUSTE_DE_PRECIO.takeIf { cart.llevaAjusteDePrecio }))
            .distinct().joinToString(" · ").takeIf { it.isNotBlank() }

    /** D15: los productos que regala esta venta, para el teclado del gerente. null con el descuento de cuenta que regala (D2, sin texto). */
    private fun nombresQueRegala(cart: CartState): String? =
        if (cart.descuentoDeCuentaRegala) null
        else cart.items.filter { it.regalaElProducto }.map { it.name }.distinct().joinToString(" · ").takeIf { it.isNotBlank() }

    /** D15: el texto de la cortesía según lo que regala: sólo productos, o el descuento de la cuenta que la deja en $0 (D2). */
    private fun textoDeCortesia(cart: CartState?, deProducto: String, deCuenta: String): String =
        if (cart != null && cart.regalaUnProducto && !cart.descuentoDeCuentaRegala) deProducto else deCuenta

    /**
     * D15 (Codex r1 #1): la venta regala un producto y quien cobra no tiene el permiso (pidió el PIN), según el aparato o porque el
     * SERVIDOR ya dijo que no (Codex r2 #1: permisos guardados viejos). Si la red se cae al crearla NO se encola: el token no va a
     * disco (vale 60 s y una vez) y el SERVIDOR rechaza con 403 esa venta de la cola. Con el permiso propio se encola como hoy.
     */
    private fun cortesiaDeProductoConPin(cart: CartState): Boolean =
        cart.regalaUnProducto && (rolesDeSaldo?.canCompOrders == false || pideCortesiaPorElServidor)

    /** Los tokens de este intento: los toma la venta que sale ahora y nadie más. */
    private fun tomarPermisoDeCortesia(): String? =
        permisosDeGerente.values.joinToString(",").takeIf { it.isNotEmpty() }.also { permisosDeGerente.clear() }

    /**
     * hz:e0b12f00:D2 y D4: el 403 de `orders:comp` o de `tpv-orders:discount` al crear la venta (la app no lo esperaba, o su PIN no
     * alcanzó).
     */
    private fun esCortesiaQuePideGerente(error: Throwable): Boolean =
        error is OrderRepository.ServerException && error.code == 403 &&
            (error.requerido == PERMISO_DE_CORTESIA || error.requerido == PERMISO_DE_APROBACION)

    /**
     * hz:e0b12f00:D2 (Codex r1 #1): el rechazo es definitivo y la venta NO se creó. Sus apartados de efectivo se borran ANTES de
     * enseñar el error (como el folio cancelado, A3): si no, salir sin «Cancelar» los daría por cobrados y la cola los subiría sin PIN.
     * El siguiente toque pide el PIN. Si el disco falla, siguen del flujo como hoy («Cancelar» los borra).
     *
     * Codex r3/r4: la reserva de «Ya pagó de otra forma» NO se borra (A5: puede ser dinero que entró por otro lado y lo decide una
     * persona; el disco tampoco la deja borrar). Por eso la LLAVE NO se estrena tras este 403: el reintento con el PIN reusa esa misma
     * reserva y esa misma orden, y un «Sí, se cobró» posterior no puede subir una segunda venta (el servidor deduplica por la llave).
     */
    private suspend fun alPedirCortesiaElServidor(error: Throwable) {
        val esAprobacion = (error as? OrderRepository.ServerException)?.requerido == PERMISO_DE_APROBACION
        if (esAprobacion) pideAprobacionPorElServidor = true else pideCortesiaPorElServidor = true
        val llaves = apartadosDeEstaVenta.toList()
        if (llaves.isNotEmpty() && descartar(llaves)) {
            apartadosDeEstaVenta.removeAll(llaves.toSet())
            if (apartadoDelIntento in llaves) apartadoDelIntento = null
        }
        // D14: no es una falla del cobro: el siguiente toque pide el PIN («Volver a cobrar»), en gris.
        _state.value = PaymentFlowState.Error(
            if (esAprobacion) DESCUENTO_CON_APROBACION_PIDE_PIN
            else textoDeCortesia(cartState, CORTESIA_DE_PRODUCTO_PIDE_PIN, CORTESIA_DE_CUENTA_PIDE_PIN),
            PaymentErrorSource.PIDE_PIN,
        )
    }

    /**
     * Un borrado que no se pudo escribir ([porDescartar]) se reintenta ANTES de cualquier cobro, y sólo si sale bien el cobro
     * sigue ([seguir]). true = había borrados pendientes y esta función se encargó.
     */
    private fun primeroDescartarLosPendientes(seguir: () -> Unit): Boolean {
        if (porDescartar.isEmpty()) return false
        val llaves = porDescartar.toList()
        val venta = ventaEnCurso
        val toque = generacionDeToques // D7 v21 (r22 #5)
        isProcessingPayment = true
        // Es sólo una escritura en el aparato, pero sin «Cancelar»: al terminar arranca el cobro que la cajera pidió.
        val ultimo = (_state.value as? PaymentFlowState.Processing)?.ultimoPagoDeMesa
        _state.value = PaymentFlowState.Processing(
            currentBaseAmount() + currentTipCents, efectivoEnVuelo = true, ultimoPagoDeMesa = ultimo,
        )
        viewModelScope.launch {
            val borrados = descartar(llaves)
            if (borrados) porDescartar.removeAll(llaves.toSet())
            // 🔴 Codex r14 B1: si otra venta empezó mientras se borraba, ni la bandera, ni el error, ni el cobro de A van sobre ella.
            if (otraVenta(venta)) return@launch
            if (!borrados) {
                isProcessingPayment = false
                _state.value = PaymentFlowState.Error(MENSAJE_RESERVA_SIN_RETIRAR, PaymentErrorSource.UNKNOWN)
                return@launch
            }
            isProcessingPayment = false
            // D7 v21 (r22 #5): la tarjeta todavía no sale; si la cajera salió durante el borrado, no se manda (la venta queda sin pagar).
            if (toque != generacionDeToques && selectedMethod == PaymentMethod.CARD) {
                _state.value = PaymentFlowState.SelectingPaymentMethod(currentBaseAmount() + currentTipCents)
                return@launch
            }
            seguir()
        }
        return true
    }

    /// Invalidates in-flight terminal sends: cancel() bumps it, and a late
    /// result from a cancelled send is ignored instead of overwriting the
    /// screen, marking Success and PRINTING a receipt for a cancelled payment.
    private var paymentGeneration = 0

    /**
     * La consulta de «cómo quedó el cobro» que va en vuelo, con la generación (pantalla) que la lanzó y si sigue siendo la
     * automática de D2 (mesas40) o ya la hizo suya el cajero con «Volver a consultar».
     *
     * 🔴 Ronda 2 de Codex: la consulta vive en el VM y sobrevive a salir. Una pantalla NUEVA no hereda su espera —si la hacía
     * suya, el desenlace se descartaba por la generación y se quedaba en «Consultando…» para siempre—: lanza la suya, y el
     * servicio la une al mismo GET por `requestId`.
     */
    private class ConsultaEnVuelo(val requestId: String, val generacion: Int, var automatica: Boolean)
    private var consultaEnVuelo: ConsultaEnVuelo? = null

    /** El toque de «Cobrar» que arrancó el cobro en pantalla. Ver `startPaymentFlow`. */
    private var aperturaEnCurso: String? = null

    /** Quién abrió el cobro en curso (`startPaymentFlow`). Ver [esCobroDeVales]. */
    private var origenDelCobro: com.avoqado.pos.payment.domain.OrigenDelCobro = com.avoqado.pos.payment.domain.OrigenDelCobro.NORMAL

    /** A3: el texto del folio para el 400 de cuenta cancelada ([startPaymentFlow]); null = como siempre. */
    private var siLaCuentaSeCancelo: (() -> String?)? = null

    /** D12 (Codex r3 H3): la revalidación en vivo justo antes de recibir el efectivo ([startPaymentFlow]); null = como siempre. */
    private var antesDeRecibirEfectivo: (suspend () -> String?)? = null

    /** D39 r10: el efectivo de este cobro no se guarda en el aparato si la red se cae ([startPaymentFlow]); false = como siempre. */
    private var soloConConexion = false

    /** D12 · Opción D: a quién decirle que la puerta dijo que no (la cuenta enseña ese gris); null = el flujo lo enseña como error. */
    private var alNoPasarLaPuerta: ((String) -> Unit)? = null

    private data class PermisoDeLaCuenta(
        val venueId: String, val orderId: String, val pasa: com.avoqado.pos.core.data.lan.CuentasEntreCajas.Puerta.Pasa, val quien: String,
        /** La llave del cobro con que se pasó (la fila que decide «cobrada» o «suelta»). */
        val llave: String,
    )

    private val _avisoDeLaPuerta = MutableStateFlow<String?>(null)

    /**
     * I1: el «no» de la puerta EN LÍNEA (Pedidos con red, el carrito, la tarjeta de la dueña), con su texto neutro: nunca la pantalla roja
     * de error. La pantalla lo enseña y, al cerrarlo, sale del cobro. null = nada.
     */
    val avisoDeLaPuerta: StateFlow<String?> = _avisoDeLaPuerta.asStateFlow()

    fun cerrarAvisoDeLaPuerta() {
        _avisoDeLaPuerta.value = null
    }

    /** I1: la puerta dijo que no, con red: sin cobrar y sin rojo. */
    private fun noPasoLaPuerta(texto: String) {
        isProcessingPayment = false
        _avisoDeLaPuerta.value = texto
        _state.value = PaymentFlowState.Loading
    }

    /** C1: «Reintentar» con otra llave y el efectivo ya apartado: el permiso sigue, con la llave nueva (la fila que lo decide). */
    private suspend fun renovarLlaveDelPermiso(orden: String?, llave: String) {
        val p = permisoDeLaCuenta?.takeIf { it.orderId == orden && it.llave != llave } ?: return
        val nuevo = runCatching { cuentasEntreCajas?.cambiarLlave(p.venueId, p.orderId, p.pasa, llave) }.getOrNull() ?: return
        permisoDeLaCuenta = p.copy(pasa = nuevo, llave = llave)
    }

    /** D12 · Opción D: el permiso de la cuenta que cobra esta venta (null = ninguno). Termina con el cobro, otra venta o al salir. */
    private var permisoDeLaCuenta: PermisoDeLaCuenta? = null

    /**
     * D12 · Opción D (R4): la ÚNICA puerta de un cobro nuevo que sigue una cuenta ya abierta sin mesa ([continua]: «Cobrar» de Pedidos con
     * y sin red, y el carrito que la continúa). Va JUSTO antes de reservar el efectivo o de mandar la tarjeta. null = sigue; un texto = no
     * se cobra. La dueña compromete en local y en disco (R2); otra caja, en vivo, y su autorización vale 20 s desde el envío (R1): si ya
     * pasaron, vuelve a comprometer con el MISMO intento. «Revisar» y la cola no pasan por aquí.
     */
    private suspend fun pasarLaPuerta(venue: String, orden: String?, llave: String, continua: Boolean, esTarjeta: Boolean, desdeLaCopia: Boolean): String? {
        val cuentas = cuentasEntreCajas ?: return null
        if (!continua || orden.isNullOrBlank() || venue.isBlank()) return null
        val quien = secureStorage.selectedStaffNameForCurrentVenue ?: secureStorage.userFirstName.orEmpty()
        val previo = permisoDeLaCuenta?.takeIf { it.orderId == orden }?.pasa?.intento
        val esDePedidos = desdeLaCopia || runCatching {
            copiaDeCuentas?.cuenta(venue, orden)?.cuenta
                ?.let { com.avoqado.pos.orders.data.razonParaNoCobrar(it) != com.avoqado.pos.orders.data.RazonSinRed.NO_ES_DE_MOSTRADOR }
        }.getOrNull() == true
        // Codex r3 #1 y familia C (Codex r4 #2): con la copia nunca es «en línea». Si no, que el SERVIDOR conteste AHORA lo pregunta la
        // puerta (`CuentasEntreCajas.puerta`), sólo en una cuenta de Pedidos y sólo cuando la respuesta cambia algo, con plazo total.
        val enLinea = !desdeLaCopia
        suspend fun una(intentoPrevio: String?) = cuentas.puerta(venue, orden, llave, quien, enLinea = enLinea, esTarjeta = esTarjeta,
            esCuentaDePedidos = esDePedidos, intentoPrevio = intentoPrevio)
        var p = una(previo)
        if (p is com.avoqado.pos.core.data.lan.CuentasEntreCajas.Puerta.Pasa && !cuentas.autorizacionVigente(p)) p = una(p.intento)
        // Codex r3 #2: la segunda respuesta también se comprueba; vencida otra vez no se usa (su intento se suelta sin dinero).
        if (p is com.avoqado.pos.core.data.lan.CuentasEntreCajas.Puerta.Pasa && !cuentas.autorizacionVigente(p)) {
            cuentas.terminarEnFondo(venue, orden, p, quien, cobrado = false, subida = false)
            return sinContactoCon(venue, orden)
        }
        return when (p) {
            is com.avoqado.pos.core.data.lan.CuentasEntreCajas.Puerta.Pasa -> { permisoDeLaCuenta = PermisoDeLaCuenta(venue, orden, p, quien, llave); null }
            is com.avoqado.pos.core.data.lan.CuentasEntreCajas.Puerta.NoPasa -> p.texto
            com.avoqado.pos.core.data.lan.CuentasEntreCajas.Puerta.Libre -> {
                // Familia A · Menor 2: ESTE intento no tiene nada que coordinar. Un permiso viejo de esta cuenta (de un intento que no guardó
                // su efectivo) se termina sin dinero —lo decide lo durable— y deja de comprobarse: no puede hacer fallar un `Libre`.
                if (permisoDeLaCuenta?.orderId == orden) terminarPermiso(cobrado = false)
                null
            }
        }
    }

    /**
     * D12 · Opción D: el cobro de la cuenta terminó ([cobrado]: con dinero, [subida]: ya en el servidor) o el flujo se fue. Lo que no se sabe
     * lo decide lo durable (la fila del efectivo, la lista de tarjetas): la dueña cierra o suelta, otra caja avisa «cobrada» o «suelta».
     */
    private fun terminarPermiso(cobrado: Boolean, subida: Boolean = false, conAbono: Boolean = false) {
        val p = permisoDeLaCuenta ?: return
        permisoDeLaCuenta = null
        cuentasEntreCajas?.terminarEnFondo(p.venueId, p.orderId, p.pasa, p.quien, cobrado, subida, conAbono)
    }

    /** Codex r3 #2: no hay contacto vigente con la caja que abrió la cuenta: el texto oficial «no recibas el efectivo» (con su nombre si se sabe). */
    private suspend fun sinContactoCon(venue: String, orden: String?): String {
        val caja = try {
            orden?.let { cuentasEntreCajas?.cajaQueLaAbrio(venue, it) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        return caja?.let(com.avoqado.pos.payment.domain.TextosDeCuentaSinRed::sePerdioElContacto)
            ?: com.avoqado.pos.payment.domain.TextosDeCuentaSinRed.SE_ABRIO_EN_OTRA_CAJA
    }

    /** R1 · Codex r3 #2: la autorización de otra caja venció justo antes del INSERT de la reserva: no se guardó nada. */
    private class PermisoVencido : IllegalStateException("La autorización de la caja que abrió la cuenta venció antes de guardar el cobro")

    /** Al volver a comprometer, la puerta dijo que no: [texto] es lo que ve la cajera. Nada se guardó. */
    private class NoPasoAlGuardar(val texto: String) : IllegalStateException(texto)

    /** Lo que la reserva corre JUSTO antes de su INSERT: con permiso de OTRA caja, su vigencia (R1). null = no hay nada que comprobar. */
    private fun vigenciaDelPermiso(orden: String?): (() -> Unit)? {
        val cuentas = cuentasEntreCajas ?: return null
        val p = permisoDeLaCuenta?.takeIf { it.orderId == orden && !it.pasa.esDueno }?.pasa ?: return null
        return { if (!cuentas.autorizacionVigente(p)) throw PermisoVencido() }
    }

    /**
     * R1 · Codex r3 #2: la vigencia se comprobaba en la puerta, ANTES de las esperas de disco de la reserva (o de la app congelada). Ahora
     * la comprueba la reserva justo antes de su INSERT. Vencida: no se guardó nada; se vuelve a comprometer UNA vez con el MISMO intento (si
     * la dueña ya lo canceló, no pasa) y se reintenta con la autorización nueva, que también se comprueba. Sin reserva ([Apartado.NINGUNO])
     * se comprueba al volver, antes del POST. Si la dueña dice que no o vuelve a vencer: [NoPasoAlGuardar], no se recibe el efectivo.
     * [revisar] falso = el efectivo de esta venta ya está apartado (C1, «Reintentar»): el dinero ya se recibió y no se vuelve a preguntar.
     */
    private suspend fun reservarConPermisoVigente(
        venue: String, orden: String?, llave: String, desdeLaCopia: Boolean, revisar: Boolean,
        reservar: suspend (antesDeGuardar: (() -> Unit)?) -> Apartado,
    ): Apartado {
        if (!revisar) return reservar(null)
        suspend fun intento(): Apartado {
            val vigencia = vigenciaDelPermiso(orden)
            return reservar(vigencia).also { if (it == Apartado.NINGUNO) vigencia?.invoke() }
        }
        try {
            return intento()
        } catch (e: PermisoVencido) {
            Log.w("💵", "La autorización de la cuenta venció antes de guardar el efectivo; se vuelve a comprometer")
        }
        // Familia A · Menor 3: el re-comprometer traduce sus errores igual que la llamada original (nada se guardó: el texto oficial).
        val texto = try {
            pasarLaPuerta(venue, orden, llave, continua = true, esTarjeta = false, desdeLaCopia = desdeLaCopia)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("💵", "La puerta de la cuenta falló al volver a comprometer; no se cobra: ${e.message}")
            com.avoqado.pos.core.data.lan.CuentasEntreCajas.NO_SE_GUARDO
        }
        texto?.let { throw NoPasoAlGuardar(it) }
        return try {
            intento()
        } catch (e: PermisoVencido) {
            throw NoPasoAlGuardar(sinContactoCon(venue, orden))
        }
    }

    /** La puerta dijo que no ANTES del efectivo: nada se cobra. Desde la copia, el gris de la cuenta; en línea, el aviso neutro (I1). */
    private fun noSeCobraPorLaPuerta(texto: String, generacion: Int, alNoPasar: ((String) -> Unit)?) {
        if (generacion != paymentGeneration) return
        isProcessingPayment = false
        if (alNoPasar != null) {
            alNoPasar(texto)
            salirDelFlujo()
        } else {
            noPasoLaPuerta(texto)
        }
    }

    /**
     * D12 · Opción D: la pantalla del cobro se fue (sin `onCleared`: el ViewModel puede seguir vivo). Con un cobro en curso no: su
     * desenlace (o la siguiente venta) lo termina.
     */
    fun alSalirDeLaPantalla(gira: Boolean = false) {
        if (!gira) {
            // D7 v17-v18 (r18 #4, r19 #3): la pantalla del cobro se fue (p. ej. a «Más» desde un aviso), no sólo giró: ningún toque
            // pendiente sigue, y la tarjeta que todavía crea la venta se detiene como con «Cancelar» en ese momento.
            anularToquesPendientes()
            // hz:afea9bc6:D7 (Codex r5 #5): se fue mientras se comprobaban los vales. Nada se abre a sus espaldas; al volver, está en el carrito.
            if (lecturaDeLosVales?.isActive == true) salirDelFlujo()
            // v21 (r22 #5): sólo el «Procesando…» de la tarjeta que crea la venta; el del borrado local (`efectivoEnVuelo`) lo corta su espera.
            val fase = _state.value
            if (fase is PaymentFlowState.Processing && !fase.efectivoEnVuelo && createdOrderId == null && isProcessingPayment &&
                selectedMethod == PaymentMethod.CARD
            ) {
                paymentGeneration++
                isProcessingPayment = false
                _state.value = PaymentFlowState.CancelandoCobro(currentBaseAmount() + currentTipCents)
            }
        }
        soltarPreguntaAlServidor()
        // C1: con efectivo de esta venta apartado tampoco: lo termina su desenlace («Cancelar», el cobro, otra venta o `onCleared`).
        if (!isProcessingPayment && apartadosDeEstaVenta.isEmpty()) terminarPermiso(cobrado = false)
    }

    /** R100: el cobro salió de la bandeja «Pedidos en línea» ([startPaymentFlow]); viaja con la tarjeta. null = otro cobro. */
    private var cobroDeLaBandeja: com.avoqado.pos.onlineorders.data.CobroDeLaBandeja? = null

    /**
     * 🔴 D13: la foto de la puerta del efectivo de ESTE cobro ([startPaymentFlow]): la orden que ya existía, lo que la pantalla creyó que
     * faltaba ([FotoDelCobro.saldoCents], R0) y el dinero que ese saldo ya contaba. La traen la bandeja y «Pedidos → detalle», que fijan
     * su saldo con el SERVIDOR (o con la copia) en un momento conocido. null = sin puerta, como hoy: la mesa y las partes 2..N calculan su
     * saldo en el aparato a partir de lecturas de otros momentos, y una foto al arrancar no diría qué contó (Codex r1 #1 de la puerta).
     */
    private var fotoDelCobro: FotoDelCobro? = null

    private class FotoDelCobro(val orderId: String, val saldoCents: Long, val conocido: com.avoqado.pos.payment.domain.DineroConocido)

    /** D14: la orden y lo que faltaba al arrancar este cobro (el total de su carrito), para el contexto de una tarjeta fuera de la bandeja. */
    private var saldoAlArrancar: Pair<String, Long>? = null

    /**
     * D13: TODO el dinero de [orderId] que tiene este aparato, en cualquier estado. Primero la cola (UNA lectura de Room, la única espera)
     * y DESPUÉS, sin ninguna espera hasta decidir, lo de tarjeta (Codex r2 #1: una tarjeta que se confirma mientras se lee Room se ve):
     * la lista, sus marcas y las marcas soltadas desde la foto ([desde]), en ese orden, porque un cobro sólo avanza lista → marca →
     * soltada y así nunca se pierde entre dos lecturas.
     */
    private suspend fun dineroDeLaOrden(venueId: String, orderId: String, desde: Long): List<com.avoqado.pos.payment.domain.DineroDeLaOrden> {
        val efectivo = cashPaymentRepository.cobrosDelPedido(orderId, venueId)
        val tarjetas = terminalPaymentService.cobrosConTarjetaDelNegocio(venueId).filter { it.orderId == orderId && it.cobrado }.map {
            // Sin importe en su contexto no se adivina: cuenta como todo (falla cerrado).
            com.avoqado.pos.payment.domain.DineroDeLaOrden(com.avoqado.pos.payment.domain.PuertaDelEfectivo.llaveDeTarjeta(it.requestId),
                it.amountCents?.toLong() ?: (Long.MAX_VALUE / 4), esTarjeta = true)
        }
        val marcas = com.avoqado.pos.onlineorders.data.FoliosCobradosConTarjeta(secureStorage).marcasDe(venueId)
            .filter { it.orderId == orderId }.mapNotNull { com.avoqado.pos.onlineorders.data.FoliosCobradosConTarjeta.dineroDe(it) }
        val soltadas = com.avoqado.pos.onlineorders.data.FoliosCobradosConTarjeta.liberadasDe(orderId, desde)
        return efectivo + tarjetas + marcas + soltadas
    }

    /**
     * 🔴 D13, la puerta del efectivo (se llama bajo `PuertaDelEfectivo.candadoDe(orden)`, junto con el apartado).
     * null = puede apartar; si no, el texto de por qué no. Sólo para una orden que ya existe: en una venta nueva nadie más pudo cobrarla.
     * [foto] y [propias] son las del INTENTO, fotografiadas antes de su primera espera (Codex r4 #1: si otra venta arranca en esta
     * pantalla mientras tanto, su foto no le quita la puerta a este efectivo). [propias] = las llaves de ESTE intento (su apartado y
     * los anteriores de esta venta, que reemplaza: es el mismo dinero).
     */
    private suspend fun frenoDeLaPuerta(foto: FotoDelCobro?, orderId: String?, venueId: String, efectivoCents: Int, propias: Collection<String>): String? {
        if (orderId.isNullOrBlank() || foto == null || foto.orderId != orderId) return null
        return try {
            com.avoqado.pos.payment.domain.PuertaDelEfectivo.decidir(foto.conocido, dineroDeLaOrden(venueId, orderId, foto.conocido.soltadasHasta),
                propias.map(com.avoqado.pos.payment.domain.PuertaDelEfectivo::llaveDeEfectivo).toSet(), foto.saldoCents, efectivoCents.toLong())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("💵", "D13: no se pudo revisar el dinero de la orden $orderId: ${e.message}")
            com.avoqado.pos.payment.domain.PuertaDelEfectivo.TEXTO_NO_SE_PUDO
        }
    }

    /** D13: [accion] bajo [candado] si hay puerta; si no, como antes. Inline: un `return@launch` de adentro suelta el candado. */
    private suspend inline fun <T> conCandado(candado: kotlinx.coroutines.sync.Mutex?, accion: () -> T): T =
        if (candado == null) accion() else candado.withLock { accion() }

    /**
     * D14: la tarjeta de una cuenta que ya existía y no es mesa, cobrada FUERA de la bandeja («Pedidos → detalle», partes 2..N): su
     * contexto lleva lo que esta pantalla creyó que faltaba, y su positivo deja la marca «aquí ya se cobró» igual que la de la bandeja.
     */
    private fun cobroFueraDeLaBandeja(): com.avoqado.pos.onlineorders.data.CobroDeLaBandeja? {
        if (!continuaVentaPartida || createdOrderId.isNullOrBlank()) return null
        val saldo = saldoAlArrancar?.takeIf { it.first == createdOrderId }?.second ?: return null
        return com.avoqado.pos.onlineorders.data.CobroDeLaBandeja(saldo, esFolio = false, fueraDeLaBandeja = true)
    }

    /**
     * A3 (m3): el 400 de cuenta cancelada llegó pero su apartado NO se pudo borrar. La pantalla dice «No se pudo cancelar el cobro»
     * (nunca «cóbralo como venta normal» con la reserva viva) y «Reintentar» borra primero; borrado, enseña este texto.
     */
    private var textoDeFolioPorBorrar: String? = null

    /** ¿Esta apertura ya arrancó el cobro que está en pantalla? Entonces la pantalla no reparte ni arranca otra vez. */
    fun esElCobroEnCurso(apertura: String): Boolean = apertura == aperturaEnCurso

    /** La mesa que se está cobrando. null = ya se cerró o se soltó (p. ej. subió su efectivo guardado mientras salía «Abrir caja»). */
    fun mesaPorCobrar() = tableSession.current()?.takeIf { it.mode == com.avoqado.pos.tables.data.TableSession.Mode.PAYING }

    // MARK: - Cancelación durable del cobro (§C.4)

    /**
     * 🔴 La orden la creó ESTE flujo, así que cancelarlo puede cancelarla.
     *
     * Sin esta distinción, cancelar el cobro de una mesa (sesión PAYING) o de la parte 2 de un
     * split borraba una cuenta que ya existía y que nadie pidió cancelar.
     */
    private var ordenCreadaPorEsteFlujo = false

    // MARK: - Tarjeta de sellos fase 2 (hz:ca384958:D3): el premio combo y la salida al carrito («quitar salvo prueba»)

    /** Este cobro mandó un alta con un combo en el cuerpo (aunque no volviera respuesta): su venta y su premio. null = no mandó. */
    private var comboEnviado: PremioTrasSalir? = null

    /** El alta con combo volvió sin canjearlo (`applied:false`) o un «no» de NUESTRA API prueba que no se creó: el carrito lo conserva. */
    private var comboSinCanjear = false

    /** CPAD: la llave del alta en EFECTIVO que llevó un combo (también «Ya pagó de otra forma»). Ver [registrarLaLlaveDelAltaEnDuda]. */
    private var llaveDelAltaConCombo: String? = null
    /** Codex r9 §1: la sucursal que mandó ESA alta. La intención va a ella aunque al salir la sesión ya sea de otra sucursal. */
    private var venueDelAltaConCombo: String? = null
    /** La que borra la marca de alta en duda del carrito de ESA alta (D7 r10 #2: se captura al mandarla). */
    private var resolverDeLaAltaConCombo: (String) -> Unit = {}

    /** La venta que creó ESTE cobro volvió con `stampReward.combo = true` (S5). Nunca se decide por el carrito (r10 #6). */
    private var ventaConCombo = false

    /**
     * Codex r3 #1: el SERVIDOR dijo que la mercancía de ESTA venta quedó en $0 (combo). Desde ahí ningún camino (reintentar, volver a
     * elegir la terminal, confirmar) pide dinero por ella: la base es 0 y lo único que se hace es registrar $0 o «Cancelar».
     */
    private var mercanciaEnCeroPorCombo = false

    /** El aviso que reemplaza al de [com.avoqado.pos.pos.data.model.AVISO_PREMIO_QUITADO] en la salida (p. ej. «Salir»). */
    private var avisoDelComboAlSalir: String? = null

    /** Salida al carrito con el premio y un aviso (efectivo corto, un solo pago): el SERVIDOR probó que no se creó nada. */
    private var avisoSinQuitarAlSalir: PremioTrasSalir? = null

    /**
     * Lo que `CheckoutScreen` le pasa a `CartViewModel.cerrarCobro` en cada salida del cobro (una vez). Sin [comboEnviado], null
     * (CONSERVAR, como hoy); con la prueba, null; en lo demás, QUITAR con su aviso (r14 #1, r15 #1, v18–v19).
     */
    fun tomarPremioTrasSalir(): PremioTrasSalir? {
        // Fix round 1 #9: tras un cobro que sí pasó, el premio ya es de esa venta: no se toca el carrito.
        val enviado = comboEnviado?.takeIf { _state.value !is PaymentFlowState.Success }
        val r = avisoSinQuitarAlSalir ?: enviado?.takeIf { !comboSinCanjear }?.let { e -> avisoDelComboAlSalir?.let { e.copy(aviso = it) } ?: e }
        comboEnviado = null
        comboSinCanjear = false
        avisoDelComboAlSalir = null
        avisoSinQuitarAlSalir = null
        return r
    }

    /** Lo que va en el alta: anota [comboEnviado] ANTES de tocar la red si el cuerpo lleva un combo. */
    private fun anotarComboEnviado(cart: CartState) {
        val premio = cart.pendingStampReward?.takeIf { cart.premioAplica } ?: return
        if (premio.versionSiEsCombo() == null) return
        comboEnviado = PremioTrasSalir(cart.identidadDeVenta, premio.id, com.avoqado.pos.pos.data.model.AVISO_PREMIO_QUITADO)
        comboSinCanjear = false
    }

    /** El alta volvió: ¿canjeó el combo? (`applied:false` es la prueba de que el premio no quedó en una venta viva). */
    private fun alVolverElAlta(response: CreateOrderResponse) {
        val premio = response.data?.stampReward
        ventaConCombo = premio?.combo == true
        // Fix round 1 #3: el `applied:false` de una venta que ya no se cobra (cancelada, `combo:true`) no prueba nada.
        if (comboEnviado != null && premio?.applied == false && premio.cobrable != false && premio.combo != true) comboSinCanjear = true
    }

    /**
     * El alta falló: un «no» de NUESTRA API o un alta que nunca salió del aparato prueban que no se creó (el 409 local de una llave ya
     * cancelada no es prueba).
     */
    private fun alFallarElAlta(error: Throwable, sinVenta: Boolean) {
        if (comboEnviado != null && sinVenta &&
            error.message != OrderRepository.VENTA_CANCELADA_CON_ESTA_LLAVE
        ) comboSinCanjear = true
    }

    /** `STAMP_COMBO_CASH_SHORT` o `STAMP_COMBO_ONE_PAYMENT` al crear: vuelve al carrito con el premio y el aviso. true = salió. */
    private fun salirPorRechazoDelCombo(error: Throwable, cart: CartState, llaveEnDuda: Boolean): Boolean {
        val codigo = (error as? OrderRepository.ServerException)?.codigo ?: return false
        val aviso = when (codigo) {
            "STAMP_COMBO_CASH_SHORT" -> com.avoqado.pos.pos.data.model.AVISO_FALTO_EFECTIVO_COMBO
            "STAMP_COMBO_ONE_PAYMENT" -> com.avoqado.pos.pos.data.model.COMBO_UN_SOLO_PAGO
            else -> return false
        }
        // Codex r9 §2: un alta anterior de la misma llave sigue en duda y pudo quedarse con el premio. Como toda alta en duda, el premio
        // sale del carrito y se escanea otra vez: para entonces el coordinador ya cerró esa llave o canceló su venta, y la caja no cobra
        // por adelantado una venta sin el premio.
        if (llaveEnDuda) return salirAlCarritoConElPremio(cart, com.avoqado.pos.pos.data.model.avisoDeRechazoConElAltaEnDuda(codigo), quitar = true)
        return salirAlCarritoConElPremio(cart, aviso)
    }

    private fun salirAlCarritoConElPremio(cart: CartState?, aviso: String, quitar: Boolean = false): Boolean {
        val premioId = cart?.pendingStampReward?.id ?: return false
        avisoSinQuitarAlSalir = PremioTrasSalir(cart.identidadDeVenta, premioId, aviso, quitar = quitar)
        paymentGeneration++
        isProcessingPayment = false
        salirDelFlujo()
        return true
    }

    /**
     * Codex r1 #2: la llave ya era de la venta con combo que la limpieza canceló (respuesta perdida y luego «Reintentar»): el 409 local de
     * [OrderRepository.VENTA_CANCELADA_CON_ESTA_LLAVE]. No se ofrece guardarla otra vez con el premio en pantalla: la venta cancelada sola.
     */
    private fun ventaConComboCanceladaAlCrear(error: Throwable): Boolean {
        if (comboEnviado == null || (error as? OrderRepository.ServerException)?.message != OrderRepository.VENTA_CANCELADA_CON_ESTA_LLAVE) {
            return false
        }
        estrenarLlaveTrasRechazoDeOrden(error)
        mostrarVentaConComboCanceladaSola()
        return true
    }

    /** La venta con combo que la limpieza canceló: el texto de v19 y sólo «Volver al carrito» (sin DELETE). */
    private fun mostrarVentaConComboCanceladaSola() {
        undeterminedRequestId = null
        isProcessingPayment = false
        _state.value = PaymentFlowState.Error(
            message = com.avoqado.pos.pos.data.model.VENTA_CON_COMBO_CANCELADA_SOLA,
            source = PaymentErrorSource.SERVER,
            soloVolverAlCarrito = true,
        )
    }

    /** «Volver al carrito» de la venta cancelada sola: sale sin mandar el DELETE (ya está cancelada) y sin el combo. */
    fun volverAlCarritoSinCancelar() {
        if ((_state.value as? PaymentFlowState.Error)?.soloVolverAlCarrito != true) return
        paymentGeneration++
        isProcessingPayment = false
        salirDelFlujo()
    }

    /**
     * `stampReward.cobrable = false` (r8 #11, r9 #7): no se manda dinero; se relee la venta por su id y se decide. Pagada ⇒ el cobro ya
     * ocurrió (el de esta solicitud, o el texto de cuenta cambiada); cancelada ⇒ la venta cancelada sola; lo demás ⇒ «La venta cambió…».
     */
    private fun decidirVentaNoCobrable(orderId: String, generacion: Int, sinImporte: Boolean = false) {
        ventaPorReleer = null
        isProcessingPayment = false
        _state.value = PaymentFlowState.Loading
        viewModelScope.launch {
            val saldo = leerSaldoTrasTarjeta(orderId)
            if (generacion != paymentGeneration) return@launch
            val estado = saldo?.status?.uppercase()
            when {
                saldo?.paymentStatus?.uppercase() == "PAID" || estado == "COMPLETED" -> {
                    val propio = ultimoIntento?.requestId
                    if (propio != null) aplicarElCobroQueSiOcurrio(propio)
                    else _state.value = PaymentFlowState.Error(
                        message = textoDeCuentaCambiada(
                            CuentaDeValesCambio(orderId, 0, "", cartState?.identidadDeVenta, pagada = true, conAbono = false),
                            carritoAlDia = false,
                        ),
                        source = PaymentErrorSource.SERVER,
                    )
                }
                estado == "CANCELLED" || estado == "DELETED" -> mostrarVentaConComboCanceladaSola()
                // Fix round 1 #8: sin lectura no se sabe si cambió: texto neutro y «Reintentar» la vuelve a leer (nunca cobra).
                saldo == null -> {
                    ventaPorReleer = orderId to sinImporte
                    _state.value = PaymentFlowState.Error(com.avoqado.pos.pos.data.model.NO_SE_PUDO_LEER_LA_VENTA, PaymentErrorSource.SERVER)
                }
                // Fix round 1 #1 y #5: abierta pero no cobrable con este cuerpo (o sin el importe del SERVIDOR): sólo «Cancelar».
                else -> _state.value = PaymentFlowState.Error(
                    message = if (sinImporte) com.avoqado.pos.pos.data.model.NO_SE_PUDO_LEER_LA_VENTA
                    else com.avoqado.pos.pos.data.model.VENTA_CAMBIO_MIENTRAS_SE_COBRABA,
                    source = PaymentErrorSource.SERVER,
                    sinReintentar = true,
                )
            }
        }
    }

    /** Fix round 1 #8: la venta (y si le faltaba el importe) que «Reintentar» vuelve a leer en vez de cobrar. */
    private var ventaPorReleer: Pair<String, Boolean>? = null

    /** Un solo pago (fase 2): con un combo que aplica no se divide ni se paga mixto. */
    fun unSoloPagoPorCombo(): Boolean = cartState?.comboQueAplica == true || ventaConCombo

    /**
     * Por qué «Dividir importe» va en gris; null = se puede. 🔴 DINERO (hz:afea9bc6:D2, Codex r3 #3): con la cuenta de los vales ya armada (o
     * pedida, si se perdió la respuesta), dividir abre OTRO cobro: parte el total viejo y [AreaTicketRepository.materialize] cancela la
     * cuenta con la primera parte ya recibida. Con un abono no: la venta sigue por su saldo.
     */
    fun motivoSinDividir(): String? = when {
        unSoloPagoPorCombo() -> com.avoqado.pos.pos.data.model.COMBO_UN_SOLO_PAGO
        esCobroDeVales() && areaTicketRepository.session.let { it.current()?.armadaSinAbono(it.cobroQueLaArmo) } == true -> VALES_YA_ARMADOS
        ventaCreadaSinCobrar() -> VENTA_YA_CREADA
        else -> null
    }

    /**
     * 🔴 DINERO (hz:afea9bc6:D5). Este cobro ya creó su venta y sigue eligiendo cómo pagarla (salió más cara de lo que se veía, o el
     * efectivo no alcanzó). Salir la cancela ([cancelarVenta], como tras un error de la terminal): si no, quedaba una cuenta por cobrar
     * que nadie abrió, y el siguiente «Cobrar» crea otra.
     */
    fun ventaCreadaSinCobrar(): Boolean = ordenCreadaPorEsteFlujo && createdOrderId != null && !esCobroDeVales() &&
        _state.value.let {
            it is PaymentFlowState.SelectingPaymentMethod || it is PaymentFlowState.CollectingCashAmount ||
                it is PaymentFlowState.SelectingTerminal // la ✕ de la pantalla anterior, con el selector de terminal abriéndose
        }

    /** Codex r2 #5: sin red, con un combo en el carrito el aviso es el del premio (no manda a cobrar en efectivo); un premio de una parte, como hoy. */
    private fun textoDeTarjetaSinRed(): String = if (cartState?.comboQueAplica == true) MENSAJE_PREMIO_SIN_RED else TARJETA_SIN_RED

    /**
     * 🔴 DINERO. Rumbo A (hz:ca384958:D3), A3: con un combo ninguna puerta manda el alta sin su cotización vigente. Si dejó de valer
     * dentro del cobro (precios corregidos, la venta restaurada tras el saldo), el cobro se cierra y la cajera vuelve a «Cobrar», que
     * cotiza otra vez. Con un alta con combo en duda, como toda alta en duda, el premio sale del carrito (Codex r9 §2). true = salió.
     */
    private fun comboSinCotizarSale(cart: CartState?, aviso: String = com.avoqado.pos.loyalty.data.COMBO_TOCA_COBRAR_OTRA_VEZ): Boolean {
        if (cart?.comboSinCotizar != true || createdOrderId != null) return false
        val enDuda = comboEnviado != null && !comboSinCanjear
        return salirAlCarritoConElPremio(cart, if (enDuda) com.avoqado.pos.pos.data.model.AVISO_PREMIO_QUITADO else aviso, quitar = enDuda)
    }

    /** D9: consta que el SERVIDOR borró, sin dinero, la orden que creó ESTE cobro (su cancelación cerró con ESA orden). */
    private var ordenAnuladaPorEsteFlujo = false

    /**
     * D9 (hz:cf6cbc51:D9): el PIN del descuento de cuenta con que nació la orden que creó ESTE cobro, si consta que esa orden se
     * anuló sin cobrarse. El SERVIDOR lo gasta aunque la orden se anule, así que el carrito lo suelta y el siguiente «Cobrar» pide
     * otro. null en todo lo demás (Codex D9 r1 #1 y r2 #1, #2 y #4): con el cobro pendiente («Salir (queda pendiente)»), la orden
     * por borrar o con dinero, la cancelación de OTRA venta o la respuesta perdida, el PIN gastado se queda y el SERVIDOR sigue
     * frenando una segunda orden de la misma venta (founder 7-dic: «A»).
     */
    fun pinDeCuentaGastado(): String? = cartState?.takeIf { ordenAnuladaPorEsteFlujo }
        ?.let { venta -> venta.autorizacionDeCuenta?.token?.takeIf { it == venta.autorizacionQueViaja } }

    /** El último cobro que ESTE flujo mandó a una terminal, y si consta que no llegó a crearse. */
    private data class UltimoIntentoDeCobro(val requestId: String?, val noSeCreo: Boolean)
    private var ultimoIntento: UltimoIntentoDeCobro? = null

    /** La intención de cancelar que esta pantalla está observando. */
    private var cancelacionObservada: String? = null

    /**
     * D1 (hz:34b8fc6d:D1): el cobro cuyo cancel aceptó la terminal y cuya venta se conservó para «Reintentar tarjeta». Se va al
     * salir un cobro nuevo (ése es ahora el dueño de la venta) o al empezar otra cancelación; si la cajera sale antes, la venta
     * se borra como hoy ([borrarLaVentaConservada]).
     */
    private var cobroConservado: String? = null
    private var observadorDeCancelacion: kotlinx.coroutines.Job? = null

    /**
     * C2 (fix 1, I1): la intención cuya declaración «Ya revisé la terminal: no se cobró» va en vuelo. Es PROPIA de la
     * declaración: el `checking` de la pantalla también lo mueve el coordinador cuando consulta solo, y usarlo de guarda
     * tiraba en silencio el «Sí, no se cobró» del cajero.
     */
    private var declaracionEnVuelo: String? = null

    /**
     * C2 (fix 1, m1): la intención cuyo cobro el servidor ya liberó por la declaración. Si una corrida vieja del
     * coordinador (su consulta salió ANTES de la liberación) contesta «no consta», se le vuelve a preguntar UNA vez.
     */
    private var liberadaPorDeclaracion: String? = null

    /**
     * C4 (22-oct, P4): la declaración «no se cobró» que espera el PIN de un gerente. El servidor la rechazó con
     * `SUPERVISOR_AUTHORIZATION_REQUIRED` (quien opera la tablet no tiene `payments:reconcile-uncharged`) y la pantalla abrió
     * el teclado. Guarda lo necesario para repetir la MISMA declaración con el PIN y aplicar su respuesta por el MISMO camino
     * que la primera. 🔴 Nunca guarda el PIN: ése sólo vive en la llamada que lo manda.
     */
    private class EsperaDelPin(
        val peticion: PeticionDePinDeGerente,
        val objetivo: ObjetivoDeLaDeclaracion,
        val generacion: Int,
        val aplicarLaRespuesta: (ResultadoDeDeclaracion) -> Unit,
        /** Lo que contestó el servidor sin PIN. Si el teclado se cierra sin PIN, la declaración falla con esto, como antes. */
        val rechazo: ResultadoDeDeclaracion.Rechazada,
    ) {
        /** El envío con PIN en vuelo. Mientras exista, cerrar el teclado no hace nada y otro envío espera a éste. */
        var envio: kotlinx.coroutines.Deferred<OverrideResult>? = null
    }
    private var esperaDelPin: EsperaDelPin? = null
    private var ultimaPeticionDePin = 0L

    private val _pidiendoPinDeGerente = MutableStateFlow<PeticionDePinDeGerente?>(null)

    /** C4: el servidor pidió el PIN de un gerente para declarar «no se cobró»; la pantalla de su origen muestra el teclado. */
    val pidiendoPinDeGerente: StateFlow<PeticionDePinDeGerente?> = _pidiendoPinDeGerente.asStateFlow()

    /** El cobro que esta pantalla ya aplicó tras descubrir que la terminal sí cobró. */
    private var cobroAplicadoTrasCancelar: String? = null

    private val _debeSalir = MutableStateFlow(false)

    /** El flujo terminó por una cancelación: la pantalla anfitriona lo cierra. */
    val debeSalir: StateFlow<Boolean> = _debeSalir.asStateFlow()

    fun consumirSalida(): PaymentCompletion? {
        _debeSalir.value = false
        return completionAlSalirMixto.also { completionAlSalirMixto = null }
    }

    private val PaymentFlowState.esperaRespuesta get() = this is PaymentFlowState.Processing || this is PaymentFlowState.SentToTerminal

    /** hz:77a30fe8:D8: para «Se cerró la sesión», si este cobro iba a medio registrar. La sucursal, sólo si la persona tiene varias. */
    private val avisoDeCobroAMedias: () -> String? = {
        val sucursal = nombreDelNegocioDelCobro.takeIf { secureStorage.venuesList.size > 1 }?.let { " de $it" }.orEmpty()
        "Estabas cobrando una cuenta$sucursal: revisa si quedó pagada antes de volver a cobrarla.".takeIf { _state.value.esperaRespuesta }
    }

    /** hz:7fab3d27:D1: lo último de ESTE cobro que se pintó en la pantalla del cliente. Va ANTES del init, que ya pinta (Main.immediate). */
    private var ultimoPintado: PaymentFlowState? = null

    init {
        // Refresca el catálogo de tipos de pago al entrar al flujo de cobro. Es
        // cache-first: si falla, conserva la última lista buena — nunca deja al
        // cajero sin poder registrar la venta que acaba de entregar.
        viewModelScope.launch { tenderTypeRepository.refresh() }
        // 🔴 hz:77a30fe8:D8: al cerrarse la sesión se va la pantalla, pero Navigation no destruye este ViewModel y su efectivo quedaba
        // apartado hasta reiniciar la app. Se suelta como en [onCleared], y sólo cuando su petición ya contestó. Si la venta se cobró,
        // [alCobrarLaVenta] ya decide por sus intentos.
        viewModelScope.launch {
            secureStorage.sessionInvalidated.collectLatest { generacionDelCierre ->
                // Como en AppState: si ya entró otra persona, ese cierre no es de quien está y la venta sigue en pantalla.
                if (!secureStorage.siSigueLaGeneracion(generacionDelCierre)) return@collectLatest
                val fin = _state.first { !it.esperaRespuesta }
                if (fin !is PaymentFlowState.Success) soltarLosApartadosDeEstaVenta()
            }
        }
        // OJO: el espejo del estado de envío (enviando/enviado/error) vive en un
        // init MÁS ABAJO, después de declarar los StateFlow que colecta. Aquí
        // arriba crashea: viewModelScope usa Main.immediate y correría el collect
        // de inmediato, cuando _whatsAppSending/etc aún son null.

        viewModelScope.launch {
            _state.collect { st ->
                // Undetermined también libera el guard: si no, la pantalla honesta se queda
                // sin poder re-consultar ni cobrar de nuevo (el cajero atrapado sin salida).
                if (st is PaymentFlowState.Success ||
                    st is PaymentFlowState.Error ||
                    st is PaymentFlowState.Undetermined
                ) {
                    isProcessingPayment = false
                }
                when (st) {
                    is PaymentFlowState.Success -> if (completionMixta == null) {
                        val completion = buildCompletion()
                        cerrarParteCobrada(st, completion)
                        ponerAlDiaLaCopia(completion, st.isQueued)
                    }
                    is PaymentFlowState.Processing, is LeyendoLaCuenta -> Unit
                    // A5: un «Ya pagó de otra forma» rechazado se suelta, queda «sin confirmar».
                    else -> soltarLaReservaNoEfectivo()
                }
                mirrorToCustomerDisplay(st)
            }
        }
    }

    override fun onCleared() {
        // D1: sin pantalla nadie ofrece «Reintentar tarjeta»: la cancelación en curso y la venta conservada borran como hoy.
        cancelacionObservada?.let(cancelacionDeCobro::olvidarConservar)
        borrarLaVentaConservada()
        maquina?.cerrar()
        terminarPermiso(cobrado = false)
        desvincularRecuperacionDeFoto?.invoke()
        desvincularRecuperacionDeFoto = null
        destruido = true
        if (PaymentOverlayState.avisoSiSeCierraLaSesion === avisoDeCobroAMedias) PaymentOverlayState.avisoSiSeCierraLaSesion = null
        // CPAD (hz:ca384958:D3): la pantalla se fue con un alta en efectivo con combo en duda: nadie la va a cobrar.
        entregarLaLlaveDelAltaEnDudaAlSalir()
        // 🔴 D2 v7: la pantalla se fue sin que la cajera decidiera (con o sin el POST en vuelo): los apartados se quedan
        // guardados, nunca se borran aquí, y la cola los da por cobrados con su misma llave.
        // ponytail: un borrado ya decidido que el disco no dejó escribir ([porDescartar]) también se suelta y se da por cobrado:
        // venta doble que el gerente cancela (riesgo aceptado de v7). Mejorar si el disco que falla deja de ser raro.
        val habiaPorDescartar = porDescartar.isNotEmpty()
        porDescartar.forEach(cashPaymentRepository::olvidarReservaEnMemoria)
        porDescartar.clear()
        if (habiaPorDescartar && apartadosDeEstaVenta.isEmpty()) barrerYa() // ronda final: también en el acto
        soltarLosApartadosDeEstaVenta()
        // hz:7fab3d27:D1: la mesa se cerró y este cobro ya no puede mandar el ticket: el cliente conserva el QR sin un «Enviar» muerto.
        customerDisplay.olvidar(this)
        super.onCleared()
    }

    /** Los mensajes de éxito de envío contienen "enviado"; los de error, no. */
    private fun receiptSendFrom(msg: String) =
        if (msg.contains("enviado", ignoreCase = true))
            com.avoqado.pos.customerdisplay.CustomerDisplayState.ReceiptSend.Sent
        else
            com.avoqado.pos.customerdisplay.CustomerDisplayState.ReceiptSend.Error

    /**
     * Espejo del flujo de pago a la pantalla del cliente. Traduce estado →
     * contenido; NO decide nada y los montos llegan ya resueltos (la propina, con la misma cuenta que el cajero).
     */
    private fun mirrorToCustomerDisplay(st: PaymentFlowState) {
        // hz:7fab3d27:D1: escondido no tapa lo de otra venta; lo suyo se enseña al volver a él ([volverALaVista]).
        if (!customerDisplay.puedePintar(this)) return
        // Un «Gracias» que el cliente ya vio no regresa después de lo de otra venta, aunque su resultado cambie tarde (r6 #2).
        if (yaEnsenoSuGracias(st) && !customerDisplay.loPinto(this)) return
        ultimoPintado = st
        tomarLosToquesDelCliente()
        customerDisplay.show(
            when (st) {
                is PaymentFlowState.CollectingTip ->
                    com.avoqado.pos.customerdisplay.CustomerContent.Tip(
                        amountCents = st.amount,
                        // Montos ya calculados sobre la MISMA base que ve el cajero (sin IVA): ver tipCentsForPercent.
                        options = opcionesDePropinaDelCliente(),
                        selectedTipCents = null,
                        de = this,
                    )

                is PaymentFlowState.Confirming ->
                    com.avoqado.pos.customerdisplay.CustomerContent.Charging(
                        totalCents = st.amount + st.tip,
                        message = "Confirmando tu pago…",
                    )

                is PaymentFlowState.SentToTerminal ->
                    com.avoqado.pos.customerdisplay.CustomerContent.Charging(
                        totalCents = st.totalAmount,
                        message = "Sigue las instrucciones en la terminal",
                    )

                is PaymentFlowState.Processing ->
                    com.avoqado.pos.customerdisplay.CustomerContent.Charging(
                        totalCents = st.totalAmount,
                        message = "Procesando tu pago…",
                    )

                // hz:a5bfa5e4:D6: un abono con saldo no es la compra terminada: ni «Gracias» ni QR; el cliente ve lo que falta.
                is PaymentFlowState.Success -> cobroParcialConSaldo?.takeIf { it.orderRemaining > 0 }?.let {
                    com.avoqado.pos.customerdisplay.CustomerContent.Total(
                        totalCents = it.orderRemaining.toString().moneyToCents(), etiqueta = "Falta por pagar")
                } ?: run {
                    // hz:2d85d6fc:D20: una mesa pagada en varias partes: toda la cuenta, como la lee la caja, y abajo lo que se acaba de pagar.
                    val enPartes = estadoDeLaCuenta.value
                        ?.takeIf { it.admitePagoMixto && it.cierre == null && it.faltaCents == 0 && it.totalCents != st.saleCents }
                    com.avoqado.pos.customerdisplay.CustomerContent.Done(
                        totalCents = enPartes?.totalCents ?: st.totalAmount,
                        ultimoPagoCents = st.totalAmount.takeIf { enPartes != null },
                        // La URL del backend si vino; si no, se arma contra el DASHBOARD.
                        // Sin llave de recibo no se dibuja QR: mejor nada que un
                        // código que no lleva a ningún lado.
                        receiptUrl = com.avoqado.pos.core.data.network.resolveReceiptUrl(
                            st.receiptUrl,
                            st.receiptAccessKey,
                        ),
                        // «Ofrecer recibo» de la copia del cobro (`settings` = `flowSettings`), igual que la caja.
                        offerReceipt = settings.showReceiptScreen,
                        // Redondeo de efectivo: el cliente ve lo cobrado y, en gris, la venta y el redondeo.
                        roundingCents = if (enPartes == null) st.roundingCents else 0,
                        // Ya pagado (founder, 25-dic-2026). Sin llave (en cola, sin red) no hay ticket que calificar; un pedido de
                        // plataforma y la cuenta de tarjetas de regalo no preguntan, igual que con la propina.
                        ticketPorCalificar = st.receiptAccessKey?.takeIf {
                            // Un abono con saldo de tarjeta de regalo no es la venta terminada, tampoco en las cuentas que sí llevan su ticket.
                            it.isNotBlank() && estaVentaSeCalifica() && ultimoCobroConSaldo?.takeIf { r -> r.paymentId == st.paymentId && r.orderRemaining > 0 } == null
                        },
                    )
                }

                // Le toca al cajero: el cliente ve su total, sin nada tocable.
                // Antes esto era `return` (no actualizar) y la pantalla del
                // cliente se quedaba con la propina puesta y sus botones VIVOS
                // después de que el cajero ya había avanzado.
                // Turno del cajero: el cliente ve el DESGLOSE tipo recibo
                // (productos + subtotal + descuento + propina + total), armado
                // desde el carrito + propina actuales, no un total pelón.
                is PaymentFlowState.SelectingPaymentMethod,
                is PaymentFlowState.CollectingCashAmount,
                is PaymentFlowState.SelectingTerminal,
                ->
                    checkoutBreakdown()

                // Sin venta que mostrar (cargando, error): de vuelta a la marca.
                // Undetermined es asunto del CAJERO —él revisa la terminal—: al cliente no se
                // le pone ni un éxito que no consta ni un error que quizá no ocurrió.
                is PaymentFlowState.Loading,
                is LeyendoLaCuenta,
                is PaymentFlowState.Error,
                is PaymentFlowState.Undetermined,
                // La cancelación es del mismo tipo: es asunto del cajero y de la terminal.
                is PaymentFlowState.CancelandoCobro,
                is PaymentFlowState.CancelacionPendiente,
                ->
                    com.avoqado.pos.customerdisplay.CustomerContent.Idle
            },
            de = this,
        )
    }

    /**
     * Desglose tipo recibo para la pantalla del cliente durante el cobro. Espeja
     * el carrito (productos, subtotal, descuento, impuestos) y le suma la propina
     * ya elegida. Sin productos (monto personalizado) se cae a "solo total".
     * Cero fuente de verdad: los montos vienen ya calculados de CartState.
     */
    private fun checkoutBreakdown(): com.avoqado.pos.customerdisplay.CustomerContent.Total {
        val cart = cartState
        return com.avoqado.pos.customerdisplay.desgloseDelCobro(
            cart = cart,
            tipCents = currentTipCents,
            premioCents = cart?.let { premioEnLaCuenta(it) } ?: 0,
            // Una parte de cuenta dividida se ve como «Tu parte» con lo que de verdad se cobra.
            esPagoCompleto = esPagoCompleto(),
            montoACobrarCents = currentBaseAmount(),
            cambioDePrecioCents = serverTotalOverrideCents?.let { ajusteDePrecio() },
            brutoCents = cart?.let(::brutoConElCambio),
            mesa = estadoDeLaCuenta.value?.takeIf { it.admitePagoMixto },
        )
    }
    private var selectedTerminalId: String? = null
    /**
     * `requestId` del cobro con tarjeta cuyo desenlace no consta, **según esta pantalla**.
     * Mientras no sea null, `retry()` tiene prohibido cobrar: primero re-consulta.
     *
     * Vive en `SavedStateHandle` para sobrevivir a la muerte del proceso. La copia
     * autoritativa y durable es la del servicio (disco); ésta sirve para distinguir
     * "el cobro sin resolver es MÍO" de "es de una venta anterior" — sin esa distinción,
     * re-consultar un cobro viejo podría marcar como pagada una venta que nadie cobró.
     */
    /** hz:83064746:D5 (Codex r4 #4): los cobros con tarjeta de este flujo, para que el carrito suelte su venta ([PaymentCompletion.cobrosConTarjeta]). */
    private val cobrosConTarjetaAplicados = mutableListOf<String>()
    /** hz:15ec4b14:D11: la tarjeta de «Revisa la terminal» en pantalla: «Reintentar» pregunta por ella antes de ofrecer otra terminal. */
    private var dichoSinConfirmar: String? = null

    private var undeterminedRequestId: String?
        get() = savedStateHandle[KEY_UNDETERMINED_REQUEST]
        set(value) { savedStateHandle[KEY_UNDETERMINED_REQUEST] = value }

    private var lastPaymentId: String? = null
        set(value) {
            field = value
            // hz:2ff61ccf:D3: por aquí pasa el id de todo cobro hecho con la pantalla abierta. El que se supo al volver: [resolverPreparadoAnterior].
            if (value != null && aperturaMixta != null) tableSession.pagosDeLaMismaPersona += value
        }
    /** Marca y últimos 4 del cobro con tarjeta que devolvió la terminal. Van al ticket impreso. */
    private var lastCardBrand: String? = null
    private var lastCardLastFour: String? = null
    private var lastReceiptAccessKey: String? = null
    /** URL del recibo tal como la mandó el backend (dashboard). Ver `resolveReceiptUrl`. */
    private var lastReceiptUrl: String? = null
    private var lastAreaDeliveryCode: String? = null
    private var lastCashTenderedCents: Int? = null
    private var splitSelectedItemIds: Set<String> = emptySet()

    /**
     * D7 (27-oct): este cobro sigue una venta YA partida en tienda (`resumeOrderId`, no mesa). Sólo aquí el saldo del
     * SERVIDOR manda también en el pago completo del resto: otra caja o la terminal pudieron cambiar la venta entre partes.
     */
    private var continuaVentaPartida = false

    /** hz:fb02e3e1:D6: este cobro ya mandó su comanda, con todo el carrito. Ver [PaymentCompletion.comandaMandada]. */
    private var comandaMandada = false

    /**
     * 🔴 hz:bdd815fd:D5: la orden y lo que le faltaba según la pantalla que abrió ESTE cobro ([startPaymentFlow]: `saldoLeidoDeLaCuenta` o la mesa).
     * Se fija al arrancar y no cambia en los reintentos del mismo cobro (la terminal no estaba, el 412): si se releyera, el abono que
     * entró en medio pasaría. Se suelta en cuanto este cobro registra dinero: lo que falta cambió por él mismo y un envío posterior
     * lo frenaría sin razón. Nunca la columna guardada del SERVIDOR (la de D53): la pantalla enseña otra cuenta (`saldoPorCobrar`).
     */
    private class SaldoQueVioLaPantalla(val orderId: String, val cents: Int)
    private var saldoQueVioLaPantalla: SaldoQueVioLaPantalla? = null

    /** hz:bdd815fd:D5: lo que faltaba de la orden a la que va ESTE envío según su pantalla, o null (el cuerpo sale igual que siempre). */
    private fun loQueFaltabaEnPantalla(orderId: String?): Int? = saldoQueVioLaPantalla?.takeIf { it.orderId == orderId }?.cents

    /** D7: tras una parte con tarjeta no se pudo confirmar el saldo con el SERVIDOR (el éxito lo dice). */
    private var saldoSinConfirmar = false
    private var splitNumberOfParts: Int? = null
    private var splitCustomAmountCents: Int? = null
    private var splitBaseAmountOverride: Int? = null

    /**
     * 🔴 DINERO. Total (centavos, propina incluida) de la orden que el server
     * acaba de crear, cuando difiere del estimado del carrito. Manda sobre el
     * estimado: la orden es la deuda real y el server tolera 1 centavo antes de
     * dejarla PARTIAL. null = se cobra el carrito, como siempre.
     *
     * Se llena SÓLO en ventas con promoción y pago completo (ver
     * `totalACobrarCents`), y se limpia al arrancar cada venta.
     */
    private var serverTotalOverrideCents: Int? = null
    /** hz:afea9bc6:D4: lo que cambiaron los combos de ESTA venta entre el carrito y la cuenta ([cambioDeLosCombos]). Sólo cuenta con el total del server. */
    private var cambioDeLosCombosCents = 0

    /**
     * 🔴 DINERO. Total (centavos, propina incluida) que el server le puso a la
     * orden de ESTA venta, cuando la venta llevaba promoción.
     *
     * Se guarda SIEMPRE que la orden se crea — también en pago DIVIDIDO, donde
     * no manda sobre lo que se cobra ahora (ese importe lo eligió el cajero)
     * pero sí sobre **lo que queda por cobrar**: ver `buildCompletion`.
     */
    private var serverOrderTotalCents: Int? = null

    /**
     * 🔴 DINERO. Saldo (centavos) que el SERVER dice que le queda a la orden
     * después del pago que acaba de entrar. Manda sobre la aritmética local del
     * carrito en [buildCompletion]: es el único que conoce los pagos que este
     * dispositivo no vio (otra caja, un link, un abono anterior).
     *
     * null = el server no lo mandó (versión vieja, camino de tarjeta, cobro
     * encolado sin red) y se usa el cálculo de siempre. Se limpia al arrancar
     * cada venta: arrastrarlo dejaría un saldo fantasma en la siguiente.
     */
    private var serverRemainingBalanceCents: Int? = null

    // WhatsApp receipt sending state
    private val _whatsAppSending = MutableStateFlow(false)
    val whatsAppSending: StateFlow<Boolean> = _whatsAppSending.asStateFlow()

    private val _whatsAppResult = MutableStateFlow<String?>(null)
    val whatsAppResult: StateFlow<String?> = _whatsAppResult.asStateFlow()

    fun clearWhatsAppResult() {
        _whatsAppResult.value = null
    }

    // Email receipt sending state
    private val _emailSending = MutableStateFlow(false)
    val emailSending: StateFlow<Boolean> = _emailSending.asStateFlow()

    private val _emailResult = MutableStateFlow<String?>(null)
    val emailResult: StateFlow<String?> = _emailResult.asStateFlow()

    fun clearEmailResult() {
        _emailResult.value = null
    }

    // Espejo del estado de envío del recibo hacia la pantalla del cliente
    // (enviando/enviado/error). En un init APARTE porque viewModelScope usa
    // Main.immediate y colecta de inmediato: debe correr DESPUÉS de declarar
    // los StateFlow de arriba, o sería null (crash de orden de init).
    init {
        viewModelScope.launch {
            _whatsAppSending.collect { if (it) customerDisplay.setReceiptSend(com.avoqado.pos.customerdisplay.CustomerDisplayState.ReceiptSend.Sending) }
        }
        viewModelScope.launch {
            _emailSending.collect { if (it) customerDisplay.setReceiptSend(com.avoqado.pos.customerdisplay.CustomerDisplayState.ReceiptSend.Sending) }
        }
        viewModelScope.launch {
            _whatsAppResult.collect { r -> r?.let { customerDisplay.setReceiptSend(receiptSendFrom(it)) } }
        }
        viewModelScope.launch {
            _emailResult.collect { r -> r?.let { customerDisplay.setReceiptSend(receiptSendFrom(it)) } }
        }
    }

    // Manual receipt reprint state
    private var lastReceipt: ReceiptData? = null
    /**
     * hz:d97109a2:D2 (Codex r2 #1): el ticket de toda la cuenta que reemplazó a [lastReceipt], con el de este cobro. La terminal no imprime
     * tickets con varias formas de pago: «Imprimir en la terminal» manda el de este cobro, como antes.
     */
    private var reciboFinalYElDeEsteCobro: Pair<ReceiptData, ReceiptData>? = null

    /** hz:ea7cb746:D2 (Codex r1 #4): el ticket de este cobro y la relectura que lo completa (5 s como máximo). */
    private var reciboFinalEnCamino: Pair<ReceiptData, kotlinx.coroutines.Deferred<ReceiptData>>? = null

    /** Quien pide el papel antes de que termine la relectura espera el completo, en vez de llevarse «Saldo pendiente». */
    private suspend fun conElReciboFinal(receipt: ReceiptData): ReceiptData =
        reciboFinalEnCamino?.takeIf { it.first === receipt }?.second?.await() ?: receipt

    private val _printSending = MutableStateFlow(false)
    val printSending: StateFlow<Boolean> = _printSending.asStateFlow()

    private val _printResult = MutableStateFlow<String?>(null)
    val printResult: StateFlow<String?> = _printResult.asStateFlow()

    /**
     * Se resolvió un cobro pendiente que venía de OTRA venta: el flujo debe CERRARSE y
     * devolver al cajero a donde estaba, con este mensaje.
     *
     * 🔴 No basta con avisar y seguir: el cajero vino a resolver un pendiente, no a cobrar.
     * Antes se le soltaba en el primer paso de la venta nueva mientras un toast verde se
     * desvanecía encima — o sea que el desenlace del cobro viejo (¡dinero!) pasaba volando
     * mientras la pantalla ya le pedía otra cosa. El mensaje lo pinta quien queda en
     * pantalla, no la pantalla que se va.
     */
    private val _previousChargeResolved = MutableStateFlow<String?>(null)
    val previousChargeResolved: StateFlow<String?> = _previousChargeResolved.asStateFlow()

    fun clearPreviousChargeResolved() { _previousChargeResolved.value = null }

    /**
     * 🔴 DINERO. Un cobro de vales se detuvo sin cobrar porque el carrito no traía los vales de la sesión del servidor
     * ([valesNoCoinciden]). Lo pinta el carrito, que es quien se queda, y al verlo toma los vales de la sesión.
     */
    private val _valesNoCoincidian = MutableStateFlow(false)
    val valesNoCoincidian: StateFlow<Boolean> = _valesNoCoincidian.asStateFlow()

    fun reconocerValesNoCoincidian() { _valesNoCoincidian.value = false }

    /**
     * 🔴 hz:bdd815fd:D4. El cobro con tarjeta de una venta de vales se detuvo sin cobrar porque la cuenta cambió mientras se cobraba
     * (412 de D53, o su lápida por la consulta): la caja releyó los vales y salió del cobro. El checkout deja el carrito en «Saldo
     * pendiente» por [saldoCents], ligado a [orderId], si sigue siendo la venta [venta]; y enseña el aviso.
     */
    data class CuentaDeValesCambio(
        val orderId: String?,
        val saldoCents: Int?,
        val textoDelServidor: String,
        val venta: String?,
        /** Codex D4 r1 #2: la relectura dice que otro cobro ya la liquidó. El carrito no se toca solo; el aviso lo dice. */
        val pagada: Boolean = false,
        /**
         * La relectura confirmó que la cuenta tiene un abono. Sólo entonces el carrito pasa a «Saldo pendiente» (Codex D4 r1 #3 y r2 #2:
         * un cambio sin pagos, o una relectura que no se pudo, deja el carrito como estaba y la salida de siempre).
         */
        val conAbono: Boolean = false,
    )

    private val _cuentaDeValesCambio = MutableStateFlow<CuentaDeValesCambio?>(null)
    val cuentaDeValesCambio: StateFlow<CuentaDeValesCambio?> = _cuentaDeValesCambio.asStateFlow()

    fun reconocerCuentaDeValesCambio() { _cuentaDeValesCambio.value = null }

    /**
     * H2 (26-sep): el cobro que SÍ pasó del que habla el mensaje de [previousChargeResolved]. Sigue en la lista durable,
     * marcado, hasta que el cajero cierra «Cobro anterior resuelto» ([reconocerCobroAnteriorResuelto]) o vence su ventana.
     * ponytail: sólo en memoria — si el proceso muere antes de cerrarlo, la entrada sigue en disco (su ventana) y se vuelve a decir.
     */
    private var cobroQueSiPasoPorReconocer: String? = null

    /**
     * 🔴 DINERO (hz:afea9bc6:D10). ¿Este cobro ya creó su venta y nadie la ha cobrado? Entonces de revisar otro cobro se REGRESA a ella: cerrar
     * la dejaba por cobrar sin que nadie la cancelara. La conservada (D1) se borra sola al salir y la de vales la guarda su sesión.
     */
    private fun hayVentaPorTerminar(): Boolean =
        ordenCreadaPorEsteFlujo && createdOrderId != null && cobroConservado == null && !esCobroDeVales()

    /** D10: «Salir» de la revisión de un cobro de OTRA venta regresa a ésta. Con uno de ésta no: su tarjeta sigue en duda y se queda pendiente. */
    fun salirRegresaAEstaVenta(): Boolean = hayVentaPorTerminar() && revisaCobroDeOtraVenta()

    /** [sinConfirmar]: nadie contestó, así que no consta que no pasó (hz:15ec4b14:D11). Con su importe, si salió de este aparato. */
    private fun comoQuedo(requestId: String, siPaso: Boolean, sinConfirmar: Boolean = false): AvisoDeOtroCobro {
        val suyo = terminalPaymentService.contextoDe(requestId)
        val texto = when {
            siPaso -> textoCobroQueSiPaso(suyo?.let(::totalDe), esDeEsteCarrito(suyo))
            sinConfirmar -> textoCobroSinConfirmar(suyo?.let(::totalDe), suyo?.desdeMillis, reloj(), esDeEsteCarrito(suyo))
            else -> OTRO_COBRO_NO_SE_REALIZO
        }
        return AvisoDeOtroCobro(requestId, texto, yaCobrado = siPaso)
    }

    /** A elegir terminal de ESTA venta. Lo que la revisión deje en vuelo (otra consulta, la declaración, el PIN) ya no gobierna esta pantalla. */
    private fun regresarAEstaVenta(aviso: AvisoDeOtroCobro?) {
        descartarEsperaDelPin()
        paymentGeneration++
        ofrecerTerminales(currentBaseAmount() + currentTipCents, aviso)
    }

    /** El mensaje de un cobro anterior resuelto; si SÍ pasó, trae su `requestId` para que «Entendido» lo quite (H2). */
    private fun resolverCobroAnterior(mensaje: String, cobroQueSiPaso: String? = null, sinConfirmar: Boolean = false) {
        // D10: si SÍ pasó y era de ESTA venta ya tiene su dinero: no se vuelve a ofrecer la terminal.
        val revisado = cobroEnRevision?.requestId?.takeIf { hayVentaPorTerminar() && (cobroQueSiPaso == null || revisaCobroDeOtraVenta()) }
        if (revisado != null) {
            regresarAEstaVenta(comoQuedo(revisado, siPaso = cobroQueSiPaso != null, sinConfirmar = sinConfirmar))
            return
        }
        entregarLaLlaveDelAltaEnDudaAlSalir() // Codex r8 §3
        borrarLaVentaConservada() // D1 (Codex r5 #1): con este mensaje el flujo se cierra; es salir sin cobro nuevo
        cobroQueSiPasoPorReconocer = cobroQueSiPaso
        _previousChargeResolved.value = mensaje
    }

    /** Cerrar «Cobro anterior resuelto» («Entendido» o la X): si ese cobro SÍ pasó, sale de la lista durable — sólo ése. */
    fun reconocerCobroAnteriorResuelto() {
        cobroQueSiPasoPorReconocer?.let { terminalPaymentService.reconocerCobro(it) }
        cobroQueSiPasoPorReconocer = null
    }

    /**
     * El cobro sin confirmar (o que SÍ pasó) de OTRA venta, pintado en la selección de terminal. Es la única protección
     * contra volver a cobrar esa duda, así que sale AL INSTANTE de la lista guardada, sin red; la consulta sólo lo afina.
     */
    private val _avisoDeOtroCobro = MutableStateFlow<AvisoDeOtroCobro?>(null)
    val avisoDeOtroCobro: StateFlow<AvisoDeOtroCobro?> = _avisoDeOtroCobro.asStateFlow()

    /** I-2 (re-revisión): con un «SÍ pasó» en la primera línea, la duda vigente más nueva de otra venta va DEBAJO — nunca la tapa. */
    private val _segundoAviso = MutableStateFlow<AvisoDeOtroCobro?>(null)
    val segundoAviso: StateFlow<AvisoDeOtroCobro?> = _segundoAviso.asStateFlow()

    /** hz:afea9bc6:D10: cómo quedó el cobro que se fue a revisar, en el selector de terminal al que se regresa. «Entendido» lo quita. */
    private val _avisoDeLoRevisado = MutableStateFlow<AvisoDeOtroCobro?>(null)
    val avisoDeLoRevisado: StateFlow<AvisoDeOtroCobro?> = _avisoDeLoRevisado.asStateFlow()

    /**
     * «Entendido» sobre el aviso de un cobro de otra venta que SÍ pasó: sale de la lista durable SÓLO ése (H2), y el
     * siguiente confirmado —si hay— toma su lugar. Un aviso SIN confirmar no se descarta: su dinero todavía no consta.
     */
    fun descartarAvisoDeOtroCobro(requestId: String) {
        val revisado = _avisoDeLoRevisado.value?.takeIf { it.requestId == requestId }
        if (revisado != null) _avisoDeLoRevisado.value = null
        if (listOfNotNull(revisado, _avisoDeOtroCobro.value).none { it.requestId == requestId && it.yaCobrado }) return
        terminalPaymentService.reconocerCobro(requestId)
        publicarAviso(terminalPaymentService.pendientesDeOtrasVentas(ordenEnCurso()))
    }

    /**
     * M-5: el título «Cobro anterior sin confirmar» sólo cuando el cobro en revisión es de OTRA venta. Con el encabezado
     * «…de esta venta.» el título es «Cobro sin confirmar».
     */
    fun revisaCobroDeOtraVenta(): Boolean =
        (_state.value as? PaymentFlowState.Undetermined)?.fromPreviousSale == true &&
            cobroEnRevision?.encabezado != SAME_SALE_CHARGE_PREFIX

    /** H7: el reloj del vencimiento del aviso. Se inyecta en pruebas para moverlo con el tiempo virtual. */
    @androidx.annotation.VisibleForTesting
    internal var reloj: () -> Long = System::currentTimeMillis

    /** H7: el recálculo local programado al vencimiento del aviso SIN confirmar que está en pantalla. */
    private var vencimientoDelAviso: kotlinx.coroutines.Job? = null

    /** Sólo publica la revisión más reciente: una que contesta tarde no pisa el aviso de la venta o la pantalla actual. */
    private var revisionDeOtrasVentas = 0

    /**
     * Un cobro abierto como REVISIÓN (no adoptado): del que habla «Cobro anterior sin confirmar», y con qué encabezado —
     * «de otra venta» si llegó por «Revisar», «de esta venta» si es de esta orden pero no se adoptó.
     *
     * @param ajeno C1 (22-oct): llegó por «Revisar ese cobro» (el que ocupa la terminal, de otra solicitud). Se conserva en
     *   TODA la revisión —«Volver a consultar», la consulta automática de cada 5 s y el resultado que llega tarde— para que
     *   ninguna lo meta a la lista durable ni al aviso de este aparato (Codex plan-r1-7).
     */
    private data class CobroEnRevision(val requestId: String, val encabezado: String, val ajeno: Boolean = false)
    private var cobroEnRevision: CobroEnRevision? = null

    /** C1: quién ocupaba la terminal en el último «Terminal ocupada», con su alcance. Lo lee [revisarCobroQueOcupa]. */
    private var bloqueadorEnPantalla: com.avoqado.pos.payment.data.BloqueadorDeCobro? = null

    /**
     * La cancelación de la orden fue RECHAZADA por el server (típicamente 409: ya está pagada).
     * Antes esto sólo se logueaba mientras la app navegaba afuera, así que el cajero se quedaba
     * creyendo que canceló algo que sigue vivo — y encima el cobro podía aterrizar sobre esa
     * orden. Ahora se ve.
     */
    private val _cancelFailure = MutableStateFlow<String?>(null)
    val cancelFailure: StateFlow<String?> = _cancelFailure.asStateFlow()

    fun clearCancelFailure() { _cancelFailure.value = null }

    /**
     * «Reintentando la comanda»: describe algo en curso de ESTA venta, es de esta pantalla y se cierra solo.
     *
     * 🔴 El cobro nunca se frena por una impresora, pero callar el fallo deja a la barra sin enterarse del pedido: el fallo FINAL va a
     * [avisosDeComanda], que no cambia de comanda mientras alguien la lee (hz:4268d38a:D2).
     */
    private val _comandaInsistiendo = MutableStateFlow<EstadoDeComanda.Insistiendo?>(null)
    val comandaInsistiendo: StateFlow<EstadoDeComanda.Insistiendo?> = _comandaInsistiendo.asStateFlow()

    /** Cerrar el «Reintentando» sólo lo quita de la vista: no resuelve ninguna comanda (KDS 3.5, N-I1). */
    fun ocultarInsistiendo() { _comandaInsistiendo.value = null }

    /** Las comandas que no salieron, con la misma regla que el plano de mesas. Las pintan el cobro y Cobrar (es el mismo ViewModel). */
    val avisosDeComanda = AvisosDeComanda(comandasPendientesStore, replayDeComandas, viewModelScope)

    private val _canPrintOnTerminal = MutableStateFlow(false)
    val canPrintOnTerminal: StateFlow<Boolean> = _canPrintOnTerminal.asStateFlow()

    fun clearPrintResult() {
        _printResult.value = null
    }

    /**
     * D2 (founder, 28-oct): «Imprimir recibo» dice «Sin impresora · Configurar» ANTES de tocarlo. `true` hasta revisarlo:
     * mientras no se sabe, la fila se ve como siempre. La misma regla que [PrinterService.manualPrintReceipt].
     */
    private val _hayImpresoraDeRecibos = MutableStateFlow(true)
    val hayImpresoraDeRecibos: StateFlow<Boolean> = _hayImpresoraDeRecibos.asStateFlow()

    /** La hoja «Impresoras y cajón» abierta desde el cobro. */
    val impresoras: PrinterService get() = printerService

    fun revisarImpresoraDeRecibos() {
        viewModelScope.launch {
            _hayImpresoraDeRecibos.value = runCatching { printerService.hayImpresoraDeRecibos() }.getOrDefault(true)
        }
    }

    // Customer attachment state
    private val _customerAttachSending = MutableStateFlow(false)
    val customerAttachSending: StateFlow<Boolean> = _customerAttachSending.asStateFlow()

    private val _customerAttachResult = MutableStateFlow<String?>(null)
    val customerAttachResult: StateFlow<String?> = _customerAttachResult.asStateFlow()

    /**
     * Cliente de ESTA venta. Se siembra con el que ya venía elegido en el
     * carrito y lo sobrescribe el alta desde la pantalla de recibo.
     *
     * 🔴 Antes vivía sólo como estado local de la pantalla de recibo, arrancando
     * en null: el cajero elegía "Juan Pérez" en el carrito, cobraba, y al
     * terminar la pantalla le ofrecía "Agregar cliente" como si no hubiera
     * nadie. No era sólo la etiqueta — la orden se creaba SIN `customerId`, así
     * que la venta quedaba anónima en el server: sin historial de compra, sin
     * lealtad y sin cliente que facturar.
     */
    private val _attachedCustomerName = MutableStateFlow<String?>(null)
    val attachedCustomerName: StateFlow<String?> = _attachedCustomerName.asStateFlow()

    /** Id del cliente que viaja en `POST /orders`. */
    private val _clienteDeLaVenta = MutableStateFlow<String?>(null)
    val clienteDeLaVenta: StateFlow<String?> = _clienteDeLaVenta.asStateFlow()
    private var attachedCustomerId: String? by _clienteDeLaVenta::value

    /**
     * Renglón del sello en «Cobro exitoso» (sellos tardíos, 14-oct): «✓ +1 sello · 3 de 7», el premio, o por qué no
     * sumó. Es estado APARTE de [customerAttachResult] a propósito: «Imprimir» y «Enviar» borran ese aviso y el cajero
     * tiene que seguir viendo si la venta sumó. null = no se pinta nada.
     */
    private val _renglonDelSello = MutableStateFlow<RenglonDelSello?>(null)
    val renglonDelSello: StateFlow<RenglonDelSello?> = _renglonDelSello.asStateFlow()

    /**
     * La venta cuyo renglón del sello ya se decidió. `Success` se vuelve a emitir con `copy(...)` (avisos que se
     * limpian) y eso no puede volver a preguntar ni pisar lo que dijo la liga.
     */
    private var ventaDelSello: String? = null
    private var consultaDelSello: kotlinx.coroutines.Job? = null

    /**
     * 🔴 Nunca bloquea ni retrasa «Cobro exitoso»: corre aparte, y cualquier fallo es silencio (el renglón no sale).
     * - Cuenta dividida con saldo: la venta aún no está saldada; el renglón (o la promesa sin red) lo da la parte que la
     *   salda. Va ANTES de lo encolado: la parte 1 sin red tampoco puede prometer un sello que sólo llega al saldarse.
     * - Venta encolada sin red: no hay pago que consultar; si este aparato ya vio que el negocio tiene sellos, dice
     *   «El sello se suma al sincronizar» — sólo si la cola LLEVA al cliente (ver [laColaLlevaAlCliente]).
     *   Al sincronizar, la promesa se cambia por el sello real (ver [cambiarLaPromesaAlSincronizar]).
     * - PENDING: la lealtad aún no termina de procesarse; UN reintento a los [REINTENTO_DEL_SELLO_MS] y luego nada.
     */
    private fun alLlegarAExito(exito: PaymentFlowState.Success) {
        val paymentId = exito.paymentId ?: lastPaymentId
        val clave = paymentId ?: exito.colaDelCobro?.toString() ?: return
        if (clave == ventaDelSello) return
        ventaDelSello = clave
        consultaDelSello?.cancel()
        if (attachedCustomerId == null) return
        if (buildCompletion().remainingBalanceCents > 0) return

        if (exito.isQueued) {
            val venueId = secureStorage.venueId
            val cola = exito.colaDelCobro as? ColaDelCobro.Pagos
            if (cola != null && laColaLlevaAlCliente(exito) && venueId != null && orderRepository.programaDeSellosActivo(venueId) == true) {
                // hz:797e1cc9:D4: la venta que no cobró nada no suma sello (SERVIDOR, D3): no se promete; al sincronizar, lo que diga él.
                val cart = cartState
                _renglonDelSello.value = if (cart == null) {
                    RenglonDelSello.SE_SUMA_AL_SINCRONIZAR
                } else {
                    com.avoqado.pos.loyalty.data.renglonDelSelloSinRed(
                        cart.items, cart.totalCents, cart.stampRewardCents, premioConfirmadoCents,
                        // r7 #1: sin propina (el SERVIDOR la excluye), como la manda la cola.
                        exito.totalAmount - exito.roundingCents - currentTipCents,
                    )
                }
                cambiarLaPromesaAlSincronizar(cola, clave)
            }
            return
        }
        if (paymentId == null) return

        consultaDelSello = viewModelScope.launch {
            val sello = consultarSelloConReintento(paymentId)
            if (ventaDelSello != clave) return@launch
            _renglonDelSello.value = RenglonDelSello.desde(sello)
        }
    }

    /** La consulta del sello de una venta, con UN reintento a los [REINTENTO_DEL_SELLO_MS] si la lealtad sigue PENDING. */
    private suspend fun consultarSelloConReintento(paymentId: String): SaleStampOutcome? {
        var sello = orderRepository.consultarSelloDeLaVenta(paymentId)
        if (sello != null && sello.stampsEnabled && sello.reasonCode == SaleStampReason.PENDING) {
            delay(REINTENTO_DEL_SELLO_MS)
            sello = orderRepository.consultarSelloDeLaVenta(paymentId)
        }
        return sello
    }

    /**
     * Info-7 (QA en la D3, 15-oct): la venta cobrada sin red decía «El sello se suma al sincronizar» y lo SEGUÍA diciendo
     * con «Venta sincronizada» arriba, aunque el servidor ya hubiera dado el sello. Ahora, en cuanto la cola confirma ESTA
     * venta (la misma señal del aviso, [sincronizacionDe]), se pregunta por su sello con el id que le dio el servidor y se
     * pinta lo que pasó. Si no se puede saber (consulta fallida, PENDING tras el reintento, fila ya limpiada) o la cola la
     * RECHAZA, se QUITA la promesa: una promesa vieja miente.
     * 🔴 Vive en [consultaDelSello]: «Venta nueva» la cancela. Y antes de pintar se revisa que la pantalla siga siendo la de
     * ESTA venta (misma venta, misma generación y el mismo cobro encolado en «Cobro exitoso»); si no, no pinta nada.
     */
    private fun cambiarLaPromesaAlSincronizar(cola: ColaDelCobro.Pagos, clave: String) {
        val generacion = paymentGeneration
        consultaDelSello = viewModelScope.launch {
            // El primer desenlace: sincronizada o RECHAZADA. Rechazada, la venta no subió y la promesa se quita.
            val desenlace = sincronizacionDe(cola).firstOrNull { it != SincronizacionDelCobro.PENDIENTE } ?: return@launch
            val sello = if (desenlace == SincronizacionDelCobro.SINCRONIZADA) {
                cashPaymentRepository.pagoDelServidor(cola.id)?.let { consultarSelloConReintento(it) }
            } else {
                null
            }
            val sigueEnPantalla = ventaDelSello == clave && generacion == paymentGeneration &&
                (_state.value as? PaymentFlowState.Success)?.colaDelCobro == cola
            if (!sigueEnPantalla) return@launch
            _renglonDelSello.value = RenglonDelSello.desde(sello)
        }
    }

    /**
     * ¿Al sincronizar, la venta llega al servidor CON su cliente? Sólo entonces se puede prometer el sello.
     * - Cola de pagos (`pending_payments`) de MOSTRADOR: sí — el cobro rápido manda `customerId` en el replay, y la orden
     *   creada (en línea o al reproducir, con `orderRequestJson`) nació con él.
     * - Mesa: no se sabe. El `PAY_CASH` de una mesa provisional (outbox) y su `OPEN_TABLE` no llevan cliente, y el pago
     *   encolado de una mesa existente va a `/orders/:id/pay`, que no lo liga: la orden de la mesa puede no tenerlo.
     */
    private fun laColaLlevaAlCliente(exito: PaymentFlowState.Success): Boolean =
        exito.colaDelCobro is com.avoqado.pos.payment.data.model.ColaDelCobro.Pagos && mesaDelCobro == null

    fun clearCustomerAttachResult() {
        _customerAttachResult.value = null
    }

    fun attachCustomerToCurrentPayment(customerId: String, customerName: String) {
        // 🔴 Un doble toque en la fila del cliente llegaba aquí dos veces antes de que la hoja se cerrara: dos POST de
        // liga. Se marca «enviando» ANTES de lanzar, así el segundo toque ya lo ve.
        if (_customerAttachSending.value) return
        // 🔴 Venta ENCOLADA (cola de pagos, outbox de una mesa, o sin fila): sólo SU pago. «El último pago de $X del mismo
        // empleado en 15 min» puede ser otra venta igual (dos cafés de $100) y el cliente y su sello caerían ahí. Sin el id
        // del servidor no se llama: se dice. Espejo de iOS (Codex r1 #1, 18-oct; mesa y sin fila, 18-oct).
        val encolada = (_state.value as? PaymentFlowState.Success)?.takeIf { it.isQueued }
        if (encolada != null) {
            ligarClienteAVentaEncolada(encolada.colaDelCobro, customerId, customerName)
            return
        }
        val paymentId = lastPaymentId
        val amountCents = currentBaseAmount()
        val tipCents = currentTipCents
        // 🔴 La venta de ESTA liga (auditoría A #4). Si el cajero toca «Venta nueva» con la petición en vuelo, la respuesta
        // llega a una pantalla que ya es de OTRA venta y no puede escribir nada en ella.
        val generacion = paymentGeneration
        _customerAttachSending.value = true
        _customerAttachResult.value = null

        viewModelScope.launch {
            val result = if (!paymentId.isNullOrBlank()) {
                orderRepository.attachCustomerToPayment(paymentId, customerId)
            } else {
                orderRepository.attachCustomerToLatestPayment(
                    customerId = customerId,
                    amountCents = amountCents,
                    tipCents = tipCents,
                    staffId = selectedStaffId(),
                )
            }
            alResponderLaLiga(result, generacion, customerId, customerName)
        }
    }

    /**
     * La venta encolada se liga con el id que el servidor le dio a SU fila (cola de pagos) o a SU intent `PAY_CASH` (mesa
     * abierta sin red); sin él, o sin fila, ni se llama al servidor.
     */
    private fun ligarClienteAVentaEncolada(cola: ColaDelCobro?, customerId: String, customerName: String) {
        val generacion = paymentGeneration
        _customerAttachSending.value = true
        _customerAttachResult.value = null
        viewModelScope.launch {
            // La venta de la máquina lleva su cliente en el carrito congelado; ligarlo después no se ofrece (1a).
            val pagoDelServidor = pagoDelServidorDe(cola.takeUnless { it is ColaDelCobro.Maquina })
            if (pagoDelServidor == null) {
                if (generacion == paymentGeneration) {
                    _customerAttachResult.value = TextosDelSello.VENTA_SIN_SINCRONIZAR
                    _customerAttachSending.value = false
                }
                return@launch
            }
            alResponderLaLiga(orderRepository.attachCustomerToPayment(pagoDelServidor, customerId), generacion, customerId, customerName)
        }
    }

    private fun alResponderLaLiga(
        result: Result<SaleStampOutcome?>,
        generacion: Int,
        customerId: String,
        customerName: String,
    ) {
        if (generacion != paymentGeneration) {
            // Ni cliente, ni nombre, ni aviso, ni renglón, ni «enviando» (lo reinició `startPaymentFlow` y puede ser ya
            // el de la liga de la venta nueva). Éxito o error: igual. La liga del servidor quedó en la venta anterior.
            Log.d("👤", "Respuesta de la liga de una venta anterior: no toca la venta en pantalla")
            return
        }
        result
            .fold(
                onSuccess = { sello ->
                    attachedCustomerId = customerId
                    _attachedCustomerName.value = customerName
                    _customerAttachResult.value = "Cliente agregado: $customerName"
                    // Sellos tardíos: el servidor ya sumó (o no) el sello al ligar; aquí sólo se dice.
                    consultaDelSello?.cancel()
                    _renglonDelSello.value = RenglonDelSello.desde(sello)
                    // El aviso ya se resolvió: la venta SÍ tiene cliente ahora. Dejarlo
                    // puesto es estado que miente — y era la única divergencia con iOS
                    // en el campo que este cambio introdujo.
                    (_state.value as? PaymentFlowState.Success)?.let { exito ->
                        _state.value = exito.copy(customerLinkWarning = null)
                    }
                },
                onFailure = { error ->
                    // Agregar cliente después de cobrar es online-only A PROPÓSITO (spec §4): sin red se dice en
                    // llano y con el plazo, nunca «Unable to resolve host…».
                    _customerAttachResult.value = if (ServerErrorText.isOffline(error)) {
                        TextosDelSello.SIN_RED_AL_AGREGAR_CLIENTE
                    } else {
                        ServerErrorText.humanize(error, fallback = "No se pudo agregar el cliente. Inténtalo de nuevo.")
                    }
                },
            )
        _customerAttachSending.value = false
    }

    fun reprintReceipt() {
        if (_printSending.value && estadoDeImpresionEsMixto) return
        estadoDeImpresionEsMixto = false
        val receipt = lastReceipt ?: buildReceiptSnapshot()?.also { lastReceipt = it }
        // Codex código r3 #11: el papel de una venta de la máquina pasa por EL camino de su folio: si el original no salió, sale el
        // original (una vez); si ya salió, una COPIA marcada.
        cierreDeLaMaquina?.let { c -> return reimprimirDeLaMaquina(c.referenceCC, receipt) }
        val usarTerminal = receipt?.pagos == null && !selectedTerminalId.isNullOrBlank()
        if (receipt == null) {
            if (usarTerminal) {
                _printResult.value = LOCAL_PRINTER_UNAVAILABLE
            } else {
                _printResult.value = "No hay ticket disponible para reimprimir"
            }
            return
        }
        // 🔴 Codex r14 B5: la reimpresión de A termina, pero su resultado y su bandera sólo se publican si A sigue en pantalla.
        val venta = ventaEnCurso
        val negocio = secureStorage.venueId
        viewModelScope.launch {
            _printSending.value = true
            _printResult.value = null
            try {
                val papel = conElReciboFinal(receipt)
                if (secureStorage.venueId != negocio) return@launch
                // El motivo importa: "pon papel" y "configura una impresora" son
                // acciones distintas, y decir "Recibo impreso" cuando no salió
                // nada deja al cajero sin ticket creyendo que sí se imprimió.
                val resultado = when (val outcome = printerService.manualPrintReceipt(papel)) {
                    is PrinterService.PrintOutcome.Printed -> "Ticket impreso"
                    is PrinterService.PrintOutcome.OutOfPaper -> "La impresora no tiene papel"
                    is PrinterService.PrintOutcome.Failed ->
                        if (usarTerminal) LOCAL_PRINTER_UNAVAILABLE
                        else "No se pudo imprimir: ${outcome.reason}"
                    is PrinterService.PrintOutcome.NoPrinter ->
                        if (usarTerminal) LOCAL_PRINTER_UNAVAILABLE
                        else "No hay impresora de tickets en esta caja. Agrégala en Más › Impresoras y cajón."
                }
                if (!otraVenta(venta)) _printResult.value = resultado
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!otraVenta(venta)) _printResult.value = "Error al imprimir: ${e.message ?: "desconocido"}"
            } finally {
                if (!otraVenta(venta)) _printSending.value = false
            }
        }
    }

    private fun reimprimirDeLaMaquina(referenceCC: String, receipt: ReceiptData?) {
        val maquina = maquinaDeEfectivo ?: return
        val venta = ventaEnCurso
        viewModelScope.launch {
            _printSending.value = true
            _printResult.value = null
            val resultado = try {
                when (val outcome = maquina.imprimirPapelDelFolio(referenceCC, receipt, aPedido = true)) {
                    is PrinterService.PrintOutcome.Printed -> "Ticket impreso"
                    is PrinterService.PrintOutcome.OutOfPaper -> "La impresora no tiene papel"
                    is PrinterService.PrintOutcome.Failed -> "No se pudo imprimir: ${outcome.reason}"
                    is PrinterService.PrintOutcome.NoPrinter -> "No hay impresora de tickets en esta caja. Agrégala en Más › Impresoras y cajón."
                    null -> "El ticket de este cobro se está imprimiendo"
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                "Error al imprimir: ${e.message ?: "desconocido"}"
            }
            if (!otraVenta(venta)) {
                _printResult.value = resultado
                _printSending.value = false
            }
        }
    }

    fun printReceiptOnTerminal() {
        if (_printSending.value && estadoDeImpresionEsMixto) return
        val receipt = reciboFinalYElDeEsteCobro?.takeIf { it.first === lastReceipt }?.second
            ?: lastReceipt ?: buildReceiptSnapshot()?.also { lastReceipt = it }
        if (receipt?.pagos != null) return
        val terminalId = selectedTerminalId
        if (receipt == null) {
            estadoDeImpresionEsMixto = false
            _printResult.value = "No hay ticket disponible para imprimir"
            return
        }
        if (terminalId.isNullOrBlank()) {
            estadoDeImpresionEsMixto = false
            _printResult.value = "No hay TPV seleccionada para imprimir"
            return
        }

        enviarImpresionATerminal(terminalId, receipt, lastPaymentId, lastReceiptAccessKey, secureStorage.venueId)
    }

    fun imprimirComprobanteDeTarjeta(paymentId: String) {
        val recibo = _comprobantesDeTarjeta.value[paymentId] ?: return
        val apertura = aperturaMixta ?: return
        val sesion = sesionDeComprobantes
        fun mismaSesion(): Boolean {
            val actual = aperturaMixta ?: return false
            return sesionDeComprobantes === sesion && actual.aceptaToquesPendientes &&
                actual.orderId == apertura.orderId && actual.venueId == apertura.venueId &&
                secureStorage.venueId == apertura.venueId
        }
        if (!mismaSesion()) return
        if (comprobanteDuranteLectura(paymentId) == null &&
            estadoDeLaCuenta.value?.pagos?.any { it.paymentId == paymentId } != true) return
        enviarImpresionATerminal(recibo.terminalId, recibo.recibo, paymentId, recibo.llaveDelRecibo, apertura.venueId, ::mismaSesion)
    }

    internal fun comprobanteDuranteLectura(paymentId: String): ComprobanteDeTarjeta? {
        val lectura = _state.value as? LeyendoLaCuenta ?: return null
        when (lectura.paso) {
            Paso.LEYENDO, Paso.REINTENTAR, Paso.CERRADA -> Unit
            else -> return null
        }
        val apertura = aperturaMixta?.takeIf { it.aceptaToquesPendientes } ?: return null
        if (!sigueLaAperturaMixta(apertura, paymentGeneration, contextoDeLaMesaDelCobro)) return null
        // La aprobación ya dio el id, la terminal y el recibo. La lectura sólo confirma el saldo de la mesa.
        return _comprobantesDeTarjeta.value[paymentId]
    }

    private fun enviarImpresionATerminal(
        terminalId: String,
        receipt: ReceiptData,
        pago: String?,
        llaveDelRecibo: String?,
        venueId: String?,
        mismaSesion: (() -> Boolean)? = null,
    ) {
        if (_printSending.value) return
        val venta = ventaEnCurso
        fun dueñaDeLaImpresion(): Boolean = mismaSesion?.invoke() ?: !otraVenta(venta)
        estadoDeImpresionEsMixto = mismaSesion != null
        _printSending.value = true
        _printResult.value = null
        viewModelScope.launch {
            try {
                if (!dueñaDeLaImpresion() || secureStorage.venueId != venueId) return@launch
                // La terminal no imprime una lista de pagos: con varios va el ticket de este cobro. Ya pedido, el papel sale aunque mientras
                // se espera la relectura empiece otra venta (Codex r2 #1); si cambiaron de sucursal, no.
                val papel = conElReciboFinal(receipt).takeIf { it.pagos == null } ?: receipt
                if (secureStorage.venueId != venueId) return@launch
                val resultado = terminalPaymentService.printReceiptOnTerminal(
                    terminalId = terminalId,
                    receipt = papel,
                    paymentId = pago,
                    receiptAccessKey = llaveDelRecibo,
                ).fold(
                    onSuccess = { "Ticket impreso en la terminal" },
                    onFailure = { error -> error.message ?: "No se pudo imprimir en TPV" },
                )
                if (dueñaDeLaImpresion()) _printResult.value = resultado
            } finally {
                if (dueñaDeLaImpresion()) _printSending.value = false
            }
        }
    }

    // Split payment support
    private val _splitType = MutableStateFlow("FULLPAYMENT")
    val splitType: StateFlow<String> = _splitType.asStateFlow()

    fun setSplitType(type: String) {
        if (type != "FULLPAYMENT" && unSoloPagoPorCombo()) return // fase 2: el combo se cobra en un solo pago
        _splitType.value = type
        splitSelectedItemIds = emptySet()
        splitNumberOfParts = null
        splitCustomAmountCents = null
        splitBaseAmountOverride = null
    }

    fun setSplitConfig(
        type: String,
        selectedItemIds: List<String> = emptyList(),
        numberOfParts: Int? = null,
        customAmountCents: Int? = null,
    ) {
        _splitType.value = type
        splitSelectedItemIds = selectedItemIds.toSet()
        splitNumberOfParts = numberOfParts
        splitCustomAmountCents = customAmountCents
    }

    private val _preparacionDeMesa = MutableStateFlow(PreparacionDeMesa())
    val preparacionDeMesa: StateFlow<PreparacionDeMesa> = _preparacionDeMesa.asStateFlow()
    private var preparacionLegible = false
    private var usaPreparacionDeMesa = false
    private val impideEntradasLegadasDePreparacion: Boolean
        get() = usaPreparacionDeMesa && (estadoDeLaCuenta.value?.esRepartible() == true || preparacionDeMesa.value.intento != null)
    private var registroEnEstaMesa = false
    private var selloDelRegistro = -1L
    private var recuperarPreparacionDeMesa = false

    private fun cargarPreparacionDeMesa(apertura: AperturaMixta) {
        val registro = runCatching { secureStorage.leerPreparacionDeMesa(apertura.venueId, apertura.orderId) }
        preparacionLegible = registro.isSuccess
        _preparacionDeMesa.value = registro.getOrNull() ?: PreparacionDeMesa()
        currentTipCents = _preparacionDeMesa.value.propinaPendienteCents
        if (!preparacionLegible) _avisoPagoMixto.value = "No se pudo leer la preparación de esta mesa."
    }

    private fun guardarPreparacion(preparacion: PreparacionDeMesa): Boolean {
        val apertura = aperturaMixta ?: return false
        val anterior = _preparacionDeMesa.value
        if (!preparacionLegible || !sigueLaAperturaMixta(apertura, paymentGeneration, contextoDeLaMesaDelCobro)) return false
        val sello = secureStorage.generacion
        val escrita = runCatching {
            secureStorage.guardarPreparacionDeMesa(
                apertura.venueId, apertura.orderId, anterior.revision.takeIf { it > 0 }, preparacion, sello,
            )
        }.getOrDefault(false)
        if (!escrita) {
            preparacionLegible = false
            _avisoPagoMixto.value = "No se pudo guardar la preparación de esta mesa. Vuelve a abrirla para revisar."
            return false
        }
        _preparacionDeMesa.value = preparacion.copy(revision = anterior.revision + 1)
        return true
    }

    private fun cuentaParaEditarPreparacion(): EstadoDeLaCuenta? =
        estadoDeLaCuenta.value?.takeIf { it.esRepartible() && preparacionLegible && !conMaquina() &&
            !isProcessingPayment && !registroEnEstaMesa && preparacionDeMesa.value.intento == null &&
            _state.value is PaymentFlowState.SelectingPaymentMethod && !bloquearCobroMixto() }

    fun efectivoParaPrepararDeMesa(montoCents: Int): Pair<Int, Int> {
        val cuenta = estadoDeLaCuenta.value ?: return montoCents to 0
        val plan = preparacionDeMesa.value.copy(numerosAutorizados = emptyList()).agregar(montoCents, FormaPreparadaDeMesa.Efectivo())
            ?: return montoCents to 0
        val monto = repartirPreparacion(plan, cuenta.faltaCents, modoDeRedondeoDelCobro ?: ModoDeRedondeo.OFF)
            as? ResultadoPreparacionDeMesa.Valida
        val ajuste = monto?.partes?.lastOrNull()?.redondeoCents ?: 0
        return (montoCents + ajuste) to ajuste
    }

    /**
     * Codex v5 #5: lo que se pide en efectivo para la ÚLTIMA fila ya preparada, con el mismo reparto que usará el registro
     * (no la simula otra vez: eso la duplicaba y perdía el redondeo). Null si la última no es efectivo o el reparto no cuadra.
     */
    fun efectivoDeLaUltimaFilaDeMesa(): Int? {
        val cuenta = estadoDeLaCuenta.value ?: return null
        val plan = preparacionDeMesa.value.copy(numerosAutorizados = emptyList())
        val ultima = plan.pagos.lastOrNull()?.takeIf { it.forma is FormaPreparadaDeMesa.Efectivo } ?: return null
        val reparto = repartirPreparacion(plan, cuenta.faltaCents, modoDeRedondeoDelCobro ?: ModoDeRedondeo.OFF)
            as? ResultadoPreparacionDeMesa.Valida ?: return null
        val parte = reparto.partes.lastOrNull()?.takeIf { it.numero == ultima.numero } ?: return null
        return ultima.montoCents + parte.redondeoCents
    }

    /**
     * Codex v5 r2: lo que se pediría en efectivo para la fila [numero] si pasara a [montoCents], con el mismo reparto (y
     * redondeo) que usará el registro. Se calcula sin lo recibido para no depender de él.
     */
    fun efectivoAlEditarFilaDeMesa(numero: Long, montoCents: Int): Int {
        val cuenta = estadoDeLaCuenta.value ?: return montoCents
        val plan = preparacionDeMesa.value.copy(numerosAutorizados = emptyList())
        if (plan.pagos.none { it.numero == numero }) return montoCents
        val editado = plan.editar(numero, montoCents, FormaPreparadaDeMesa.Efectivo(null)) ?: return montoCents
        val reparto = repartirPreparacion(editado, cuenta.faltaCents, modoDeRedondeoDelCobro ?: ModoDeRedondeo.OFF)
            as? ResultadoPreparacionDeMesa.Valida ?: return montoCents
        return montoCents + (reparto.partes.firstOrNull { it.numero == numero }?.redondeoCents ?: 0)
    }

    fun prepararPagoDeMesa(montoCents: Int, forma: FormaPreparadaDeMesa) {
        val cuenta = cuentaParaEditarPreparacion() ?: return
        val foto = preparacionDeMesa.value
        if (montoCents <= 0 || foto.pagos.sumOf { it.montoCents.toLong() } + montoCents >
            cuenta.faltaCents.toLong() + foto.propinaPendienteCents
        ) return
        when (forma) {
            is FormaPreparadaDeMesa.Efectivo -> if (forma.recibidoCents?.let { it < efectivoParaPrepararDeMesa(montoCents).first } == true) return
            is FormaPreparadaDeMesa.Tarjeta -> if (!origenDelCobro.permiteTarjeta || forma.terminalId.isBlank()) return
            is FormaPreparadaDeMesa.Otro -> if (origenDelCobro.soloEfectivoPuro || !forma.choice.vigenteEnElCatalogo()) return
        }
        // hz:0e17ea18:D2: la primera fila guarda los pagos que la cuenta ya trae; las siguientes conservan esa foto (lo que otro
        // registre entre una y otra se revisa antes de cobrar).
        // Sin red no hay lista de pagos: se queda la de cuando se eligió la propina, o un anticipo parecería de otra persona (auditoría r3 #4).
        val base = foto.sinAutorizacion().let {
            if (it.pagos.isEmpty() && aperturaMixta?.saldoLocal != true) it.copy(pagosVistosIds = cuenta.pagos.idsDePagos()) else it
        }
        val preparado = base.agregar(montoCents, forma) ?: return
        if (guardarPreparacion(preparado)) {
            _avisoPagoMixto.value = null
        }
    }

    private fun ManualPaymentChoice.vigenteEnElCatalogo(): Boolean = when (this) {
        is ManualPaymentChoice.Fixed -> true
        is ManualPaymentChoice.Tender -> tenderTypes.value.any { it.id == option.id && it.captureTip == option.captureTip }
    }

    fun modificarPagoDeMesa(numero: Long, montoCents: Int) {
        val cuenta = cuentaParaEditarPreparacion() ?: return
        val foto = preparacionDeMesa.value
        if (montoCents <= 0 || foto.pagos.none { it.numero == numero } ||
            foto.pagos.filterNot { it.numero == numero }.sumOf { it.montoCents.toLong() } + montoCents >
            cuenta.faltaCents.toLong() + foto.propinaPendienteCents
        ) return
        val fila = foto.pagos.singleOrNull { it.numero == numero } ?: return
        // Codex v5 r2: un efectivo con lo recibido capturado no crece más allá de lo que alcanza (con su redondeo).
        (fila.forma as? FormaPreparadaDeMesa.Efectivo)?.recibidoCents?.let { if (it < efectivoAlEditarFilaDeMesa(numero, montoCents)) return }
        if (!edicionDeMesaValida(numero, montoCents)) return
        val editada = foto.sinAutorizacion().editar(numero, montoCents, fila.forma) ?: return
        guardarPreparacion(editada)
    }

    /**
     * Codex v5 r3: al cambiar una fila, otra puede pasar a liquidar y pedir redondeo. La edición vale sólo si el reparto completo
     * sigue alcanzando con lo recibido de cada efectivo (el mismo reparto que usa el registro).
     */
    fun edicionDeMesaValida(numero: Long, montoCents: Int): Boolean {
        val cuenta = estadoDeLaCuenta.value ?: return true
        val foto = preparacionDeMesa.value
        val fila = foto.pagos.singleOrNull { it.numero == numero } ?: return true
        val editada = foto.copy(numerosAutorizados = emptyList()).editar(numero, montoCents, fila.forma) ?: return false
        // Codex v5 r4: sólo lo que este lápiz puede romper (lo recibido de un efectivo); los demás motivos los revisa el registro.
        return !repartirPreparacion(editada, cuenta.faltaCents, modoDeRedondeoDelCobro ?: ModoDeRedondeo.OFF).dejaUnEfectivoCorto()
    }

    fun quitarPagoDeMesa(numero: Long) {
        val cuenta = cuentaParaEditarPreparacion() ?: return
        val foto = preparacionDeMesa.value
        if (foto.pagos.none { it.numero == numero }) return
        val preparado = foto.sinAutorizacion().quitar(numero) ?: return
        if (guardarPreparacion(preparado)) quitarPropinaSiOtroCobro(cuenta)?.let(::seguirSinPropina)
    }

    /**
     * hz:0e17ea18:D2: «Son otros pagos». Da por revisados SÓLO los pagos que el mesero tenía en pantalla (Codex promesa r1 #5):
     * uno que llegue después de pintarla se sigue avisando.
     */
    fun confirmarPagosDeOtros(mostrados: Set<String>) {
        val cuenta = cuentaParaEditarPreparacion() ?: return
        val foto = preparacionDeMesa.value
        val revisados = mostrados intersect cuenta.pagos.idsDePagos()
        if (foto.pagos.isEmpty() || foto.pagosVistosIds.containsAll(revisados)) return
        val quitada = quitarPropina(foto) // antes que lo revisado: si la app se cierra en medio, se vuelve a preguntar
        if (!guardarPreparacion(preparacionDeMesa.value.copy(pagosVistosIds = foto.pagosVistosIds + revisados))) return
        _avisoPagoMixto.value = null
        quitada?.let(::seguirSinPropina)
    }

    /**
     * hz:14c40593:D13: la propina pendiente era de toda la cuenta y otra caja u otra persona ya cobró una parte: si se quedara, la pagaría
     * completa quien cubre lo que falta. Con pagos preparados se quita al revisarlos: «Son otros pagos» o quitar el último.
     * @return lo que se le dice a la cajera si la quitó.
     */
    private fun quitarPropinaSiOtroCobro(cuenta: EstadoDeLaCuenta): String? = preparacionDeMesa.value
        .takeIf { it.pagos.isEmpty() && it.intento == null && !it.pagosVistosIds.containsAll(cuenta.pagos.idsDePagos()) }
        ?.let { quitarPropina(it) }

    /**
     * hz:2ff61ccf:D2: la propina que se eligió sin red, antes de leer la cuenta, sólo estaba en memoria, y lo que se cobra es la preparación.
     * Sólo se pregunta si la mesa no traía propina ni pagos preparados ([propinaYaVista]). Si falta menos que al elegirla, ningún pago se da
     * por visto: [quitarPropinaSiOtroCobro] la quita y lo dice.
     */
    private fun guardarPropinaElegidaSinLeer(cuenta: EstadoDeLaCuenta) {
        val faltaba = faltabaAlElegirSinLeer ?: return
        if (!usaPreparacionDeMesa || !cuenta.esRepartible()) return
        faltabaAlElegirSinLeer = null
        if (currentTipCents > 0) {
            guardarPreparacion(preparacionDeMesa.value.copy(propinaPendienteCents = currentTipCents, propinaSobreCents = cuenta.faltaCents,
                pagosVistosIds = if (cuenta.faltaCents < faltaba) emptySet() else cuenta.pagos.idsDePagos()))
        }
        currentTipCents = preparacionDeMesa.value.propinaPendienteCents
    }

    private fun quitarPropina(foto: PreparacionDeMesa, porque: String = "Ya se cobró una parte de esta cuenta"): String? {
        val propina = foto.propinaPendienteCents
        if (propina == 0 || !guardarPreparacion(foto.copy(propinaPendienteCents = 0))) return null
        currentTipCents = 0
        return "$porque: se quitó la propina anterior de ${formatMoneyFromCents(propina)}."
    }

    private fun seguirSinPropina(aviso: String) {
        limpiarMontoDeParte()
        _avisoPagoMixto.value = aviso
        _state.value = PaymentFlowState.SelectingPaymentMethod(currentBaseAmount())
    }

    private fun List<PagoDeLaCuenta>.idsDePagos(): Set<String> = mapTo(mutableSetOf()) { it.paymentId }

    private fun PreparacionDeMesa.sinAutorizacion() =
        copy(saldoBaseEsperadoCents = null, pagosAntesIds = emptySet(), numerosAutorizados = emptyList())

    fun refrescarPreparacionDeMesa() {
        if (registroEnEstaMesa || isProcessingPayment || aperturaMixta == null || sinConexionDePagoMixto()) return
        if (_state.value !is PaymentFlowState.SelectingPaymentMethod) return
        pedirLecturaDelPagoMixto(LecturaMixta.SALDO_CAMBIO)
    }

    /**
     * hz:52819893:D6 #1: el SERVIDOR acaba de rechazar un pago de esta mesa porque otra caja la liquidó o la cambió: la mesa se relee
     * SIEMPRE, también sin red. Antes la relectura se omitía sin red y el saldo viejo seguía a la vista: otro «Finalizar» creaba otra llave,
     * se encolaba y el SERVIDOR la registra sobre la cuenta (lo ya capturado nunca se rechaza): la misma deuda pagada dos veces. La lectura
     * suelta el saldo antes del GET; si no contesta, la mesa queda en «Reintentar». [aviso] se ve mientras tanto (Codex r1 #3, r2 #1).
     */
    private fun releerTrasCambioDeOtraCaja(aviso: String, motivo: LecturaMixta = LecturaMixta.SALDO_CAMBIO) {
        if (registroEnEstaMesa || isProcessingPayment || aperturaMixta == null || _state.value !is PaymentFlowState.SelectingPaymentMethod) return
        pedirLecturaDelPagoMixto(motivo, aviso = aviso)
    }

    fun registrarPreparadosDeMesa(foto: PreparacionDeMesa, numeroDeAbono: Long? = null) {
        val cuenta = cuentaParaEditarPreparacion() ?: return
        // hz:3642d917:D1: por contenido, no por copia. Al volver a abrir la mesa la caja lee del disco una preparación IGUAL a la
        // que ya pintaba la pantalla, y Compose se queda con la que tenía (descarta un valor igual): la pantalla mandaba una copia
        // igual pero no la misma y «Finalizar cobro» no hacía nada. La revisión sube en cada guardado, así que igual = vigente.
        if (foto != preparacionDeMesa.value || foto.pagos.isEmpty()) return
        // hz:0e17ea18:D2: otro registró un pago de esta cuenta desde que se preparó: el mesero revisa antes («Son otros pagos»).
        foto.cobradoPorOtrosCents(cuenta.pagos).takeIf { it > 0 }?.let {
            _avisoPagoMixto.value = textoDePagosDeOtros(it)
            return
        }
        val base = foto.sinAutorizacion()
        val elegidas = if (numeroDeAbono == null) base.pagos else base.pagos.filter { it.numero == numeroDeAbono }
        val reparto = validarPreparados(base.copy(pagos = elegidas), cuenta) ?: return
        if (!reparto.alcanzaParaFinalizar && elegidas.size > 1) {
            _avisoPagoMixto.value = "Elige qué abono vas a registrar."
            return
        }
        val autorizada = base.copy(
            saldoBaseEsperadoCents = cuenta.faltaCents,
            pagosAntesIds = cuenta.pagos.map { it.paymentId }.toSet(),
            numerosAutorizados = reparto.partes.map { it.numero },
        )
        if (!guardarPreparacion(autorizada)) return
        // Codex d3-d4 #6: empezar un registro NO borra los cambios por entregar (antes, si este abono fallaba, el anterior ya se
        // había borrado). Sólo «Listo» los quita.
        registrarSiguientePreparado(cuenta)
    }

    private fun validarPreparados(foto: PreparacionDeMesa, cuenta: EstadoDeLaCuenta): ResultadoPreparacionDeMesa.Valida? {
        val modo = modoDeRedondeoDelCobro ?: ModoDeRedondeo.OFF
        val autorizadas = foto.numerosAutorizados.toSet()
        val lote = if (autorizadas.isEmpty()) foto else foto.copy(pagos = foto.pagos.filter { it.numero in autorizadas })
        val reparto = repartirPreparacion(lote, cuenta.faltaCents, modo, cuenta.pagos.map { it.paymentId }.toSet())
        if (reparto !is ResultadoPreparacionDeMesa.Valida || reparto.partes.isEmpty()) {
            // hz:52819893:D1: ya autorizado, lo recibido sólo deja de alcanzar si al abrir la siguiente parte cambió el redondeo.
            _avisoPagoMixto.value = if (autorizadas.isNotEmpty() && reparto.dejaUnEfectivoCorto()) {
                "Cambió el redondeo: revisa lo recibido de este efectivo."
            } else "Revisa los importes, la propina y el efectivo recibido de los pagos preparados."
            return null
        }
        if ((sinConexionDePagoMixto() || cobroDeMesaSinRed()) && !reparto.seGuardaSinRed()) {
            _avisoPagoMixto.value = "Se necesita conexión para registrar estos pagos. La preparación quedó guardada."
            return null
        }
        return reparto
    }

    /** Sin red sólo se registra un efectivo que cubre todo. */
    private fun ResultadoPreparacionDeMesa.Valida.seGuardaSinRed(): Boolean =
        alcanzaParaFinalizar && partes.singleOrNull()?.forma is FormaPreparadaDeMesa.Efectivo && !soloConConexion

    private fun registrarSiguientePreparado(cuenta: EstadoDeLaCuenta) {
        val apertura = aperturaMixta ?: return
        val foto = preparacionDeMesa.value
        if (foto.intento != null || foto.numerosAutorizados.isEmpty()) return
        val primera = validarPreparados(foto, cuenta)?.partes?.firstOrNull { it.numero == foto.numerosAutorizados.first() }
        if (primera == null) {
            // hz:52819893:D1: nada reanuda este registro (quien llama baja `registroEnEstaMesa` enseguida); si la autorización
            // se quedara, el selector dejaría las filas que faltan sin lápiz ni Finalizar. Vuelven a ser editables, con su aviso.
            guardarPreparacion(foto.sinAutorizacion())
            return
        }
        val fase = PaymentFlowState.Processing(primera.montoCents, ultimoPagoDeMesa = resumenPreparado(primera))
        val generacion = paymentGeneration
        val contexto = contextoDeLaMesaDelCobro
        val sesion = secureStorage.generacion
        // M1 (revisión de la Task 15): la caja del aparato de ESTE cobro, antes de la primera suspensión.
        val cajaDelAparatoCapturada = cajaDelAparatoDelCobro
        registroEnEstaMesa = true
        selloDelRegistro = sesion
        _state.value = fase
        _avisoPagoMixto.value = null
        viewModelScope.launch {
            fun sigue(): Boolean = _state.value === fase && preparacionDeMesa.value === foto &&
                secureStorage.generacion == sesion && sigueLaAperturaMixta(apertura, generacion, contexto)
            // D1 (Codex v12 clientes r1 #4): la sesión de caja del TOQUE, antes de esperar la cuenta. Si mientras tanto se firma A y
            // la tablet adopta B, el intento conserva A y el cobro se detiene con «Cambió el turno de caja»: nunca se registra en B.
            val turnoDelToque = cajaAbiertaAlConfirmar(cajaDelAparatoCapturada)
            val fresca = if (sinConexionDePagoMixto()) cuenta else kotlinx.coroutines.withTimeoutOrNull(5_000) {
                tableServiceRepository?.leerCuenta(apertura.venueId, apertura.orderId)
            }?.conLoRechazado(apertura.venueId) // fuera de los 5 s del SERVIDOR (Codex r6 #2)
            if (!sigue()) return@launch
            if (fresca == null) {
                detenerPreparacion("No se pudo consultar la cuenta. Revisa la conexión antes de registrar.")
                return@launch
            }
            if (!fresca.esRepartible() || fresca.faltaCents != foto.saldoBaseEsperadoCents ||
                fresca.pagos.map { it.paymentId }.toSet() != foto.pagosAntesIds
            ) {
                _estadoDeLaCuenta.value = fresca
                detenerPreparacion("La cuenta cambió. Revisa el saldo y los pagos preparados antes de registrar.")
                return@launch
            }
            if (maquina?.takeIf { it.revisarSinMaquina }?.ventaBloqueadaEnDisco() == true) {
                if (sigue()) detenerPreparacion(com.avoqado.pos.maquina.TEXTO_VENTA_EN_DUDA)
                return@launch
            }
            if (!sigue()) return@launch
            val forma = primera.forma
            if (forma is FormaPreparadaDeMesa.Tarjeta) {
                val lista = terminalPaymentService.fetchOnlineTerminals()
                if (!sigue()) return@launch
                if (lista !is TerminalListResult.Success || lista.terminals.none { it.terminalId == forma.terminalId && it.isOnline } ||
                    sinConexionDePagoMixto()
                ) {
                    detenerPreparacion("No se pudo conectar con la terminal elegida. Revisa la forma de pago.")
                    return@launch
                }
            }
            if (forma is FormaPreparadaDeMesa.Otro && !forma.choice.vigenteEnElCatalogo()) {
                detenerPreparacion("La forma de pago cambió. Revisa los pagos preparados.")
                return@launch
            }
            if (validarPreparados(foto, fresca)?.partes?.firstOrNull { it.numero == primera.numero } != primera) {
                detenerPreparacion("Cambió la conexión o el efectivo requerido. Revisa la preparación.")
                return@launch
            }
            val intento = IntentoDePagoPreparado(
                numero = primera.numero,
                llave = java.util.UUID.randomUUID().toString(),
                baseCents = primera.baseCents,
                propinaCents = primera.propinaCents,
                saldoBaseEsperadoCents = fresca.faltaCents,
                pagosAntesIds = foto.pagosAntesIds,
                operadorId = secureStorage.userId.orEmpty(),
                turnoId = turnoDelToque,
            )
            if (!sigue()) return@launch
            if (intento.operadorId.isBlank()) {
                detenerPreparacion("La sesión cambió. Vuelve a abrir la cuenta.")
                return@launch
            }
            if (!guardarPreparacion(foto.copy(intento = intento))) {
                detenerPreparacion("No se pudo guardar el intento. No se envió el pago.", guardar = false)
                return@launch
            }
            // Las rutas de efectivo y de lector conservan sus reservas, impresión, caja y recuperación.
            paymentIdempotencyKey = intento.llave
            _repartoDeParte.value = RepartoDeParte.Ok(primera.baseCents, primera.propinaCents, 0)
            montoDeParte = MontoDeParte(primera.montoCents, llevaPropina = true,
                esEfectivo = forma is FormaPreparadaDeMesa.Efectivo, elegidoEnPagoMixto = true)
            setSplitType("CUSTOMAMOUNT")
            splitCustomAmountCents = primera.baseCents
            splitBaseAmountOverride = primera.baseCents
            currentTipCents = primera.propinaCents
            manualMethod = ((forma as? FormaPreparadaDeMesa.Otro)?.choice as? ManualPaymentChoice.Fixed)?.method
            selectedTender = ((forma as? FormaPreparadaDeMesa.Otro)?.choice as? ManualPaymentChoice.Tender)?.option
            if (forma is FormaPreparadaDeMesa.Tarjeta) {
                selectedMethod = PaymentMethod.CARD
                pagarEnTerminalElegida(forma.terminalId)
            } else {
                selectedMethod = PaymentMethod.CASH
                processCashPaymentRevisado(primera.recibidoCents ?: primera.montoCents, ultimoConfirmado = resumenPreparado(primera))
            }
        }
    }

    private fun resumenPreparado(parte: PartePreparadaDeMesa): UltimoPagoDeMesa {
        val forma = parte.forma
        return UltimoPagoDeMesa(
            parte.montoCents,
            when (forma) {
                is FormaPreparadaDeMesa.Efectivo -> "Efectivo"
                is FormaPreparadaDeMesa.Tarjeta -> "Tarjeta"
                is FormaPreparadaDeMesa.Otro -> when (val choice = forma.choice) {
                    is ManualPaymentChoice.Fixed -> choice.method.label
                    is ManualPaymentChoice.Tender -> choice.option.name
                }
            },
            nombreTerminal = (forma as? FormaPreparadaDeMesa.Tarjeta)?.nombre,
            recibidoCents = parte.recibidoCents,
            cambioCents = parte.cambioCents.takeIf { parte.recibidoCents != null },
            redondeoCents = parte.redondeoCents,
        )
    }

    private fun detenerPreparacion(aviso: String, guardar: Boolean = true, rechazoDeTerminal: Boolean = false) {
        val foto = preparacionDeMesa.value
        if (guardar) guardarPreparacion(foto.copy(intento = null, numerosAutorizados = emptyList(),
            saldoBaseEsperadoCents = null, pagosAntesIds = emptySet()))
        registroEnEstaMesa = false
        isProcessingPayment = false
        limpiarMontoDeParte()
        selectedMethod = null
        currentTipCents = preparacionDeMesa.value.propinaPendienteCents
        val cuenta = estadoDeLaCuenta.value
        // hz:3642d917:D2: el motivo de un rechazo de la terminal (p. ej. «Abre la caja» en la PAX) se queda con «Entendido», como
        // el del último pago; en el aviso de 2.6 s el cajero, que mira la terminal, nunca sabía por qué no se cobró.
        val fijo = rechazoDeTerminal && cuenta?.esRepartible() == true
        _avisoPagoMixto.value = aviso.takeUnless { fijo }
        _state.value = if (cuenta?.esRepartible() == true) {
            PaymentFlowState.SelectingPaymentMethod(cuenta.faltaCents + currentTipCents, rechazoDefinitivoUltimoPago = aviso.takeIf { fijo })
        } else LeyendoLaCuenta(Paso.CERRADA, aviso = cuenta?.rechazoEnLaCola ?: aviso)
    }

    private suspend fun resolverPreparadoAnterior(
        apertura: AperturaMixta,
        cuenta: EstadoDeLaCuenta,
        leyendo: LeyendoLaCuenta,
    ): Boolean {
        val foto = preparacionDeMesa.value
        val intento = foto.intento ?: return false
        val forma = foto.pagos.firstOrNull { it.numero == intento.numero }?.forma
        val sesion = secureStorage.generacion
        val contexto = contextoDeLaMesaDelCobro
        val generacion = paymentGeneration
        fun sigue(): Boolean = _state.value === leyendo && preparacionDeMesa.value === foto &&
            secureStorage.generacion == sesion && sigueLaAperturaMixta(apertura, generacion, contexto)
        var rechazado: String? = null
        var llaveDelTicket: String? = null
        // D6 (Codex r3): el «no se cobró» de la tarjeta llega DESPUÉS de leer la cuenta; esa lectura ya no sirve para cobrar.
        var releerLaCuenta = false
        val id = try {
            if (forma is FormaPreparadaDeMesa.Tarjeta && !sinConexionDePagoMixto()) {
                val estado = kotlinx.coroutines.withTimeoutOrNull(5_000) {
                    terminalPaymentService.consultarEstado(intento.llave, apertura.venueId).probe
                } as? ChargeStatusProbe.Known
                if (!sigue()) return true
                val desenlace = estado?.let { CardChargeDecision.decide(it, isFinalAttempt = true) } as? ProbeDecision.Resolved
                val comprobado = estado != null && estado.orderId == apertura.orderId &&
                    estado.terminalId?.let { it == forma.terminalId } != false
                // hz:736a17d8:D6 (Codex r1 #2): si el envío nunca llegó al SERVIDOR, su «no se cobró» declarado no trae orden ni terminal.
                // La llave es de este intento y basta para NO cobrado; un cobro sí exige su orden.
                val nuncaLlego = estado != null && estado.orderId.isNullOrBlank() && estado.terminalId.isNullOrBlank()
                if ((comprobado || nuncaLlego) && desenlace?.outcome is CardChargeOutcome.NotCharged) {
                    // Codex r2 #1: el servicio guarda aparte su pendiente; sin soltarlo, el siguiente cobro ni salía. Antes de cerrar el intento.
                    terminalPaymentService.soltarSinCobro(intento.llave)
                    rechazado = (desenlace.outcome as CardChargeOutcome.NotCharged).message
                    releerLaCuenta = true
                }
                (desenlace?.outcome as? CardChargeOutcome.Charged)?.takeIf { comprobado }?.also { llaveDelTicket = it.receiptAccessKey }?.paymentId
            } else if (forma != null && forma !is FormaPreparadaDeMesa.Tarjeta) {
                kotlinx.coroutines.withTimeoutOrNull(500) {
                    val pago = (cashPaymentRepository.pagoDelServidor(intento.llave) ?: syncOutbox.pagoDelServidor(intento.llave))
                        ?.takeIf { it.isNotBlank() }
                    // Codex D3 #1: un rechazo (409 de D3, «ya está pagada») borra el apartado ANTES de limpiar el intento: así un reinicio
                    // en medio nunca deja un apartado huérfano que la cola daría por cobrado. Si el intento de un efectivo quedó sin fila
                    // en el aparato, nada puede ya mandar ese dinero; y si la cuenta fresca no trae un pago nuevo de su importe (un cobro
                    // sin apartado que sí entró), el servidor tampoco lo registró: la mesa vuelve a cobrarse con la cuenta fresca.
                    // D6 #2: «suyo» sólo puede ser un EFECTIVO de su importe; la tarjeta de otra caja por lo mismo ya no lo traba.
                    if (pago == null && forma is FormaPreparadaDeMesa.Efectivo &&
                        !cashPaymentRepository.tieneLaFila(intento.llave) && !syncOutbox.tieneElIntento(intento.llave) &&
                        (cuenta.pagada || cuenta.pagos.none {
                            it.paymentId !in intento.pagosAntesIds && it.montoCents == intento.montoCents && it.esEfectivo
                        })
                    ) {
                        rechazado = PAGO_ANTERIOR_NO_REGISTRADO
                    }
                    pago
                }
            } else null
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
        if (!sigue()) return true
        if (rechazado != null) {
            recuperarPreparacionDeMesa = false
            lecturaMixtaPendiente = null
            detenerPreparacion(rechazado)
            if (releerLaCuenta) releerTrasCambioDeOtraCaja(rechazado, LecturaMixta.RECONEXION)
            return true
        }
        if (id != null && asentarPreparado(intento, cuenta, id)) {
            tableSession.pagosDeLaMismaPersona += id
            recuperarPreparacionDeMesa = false
            currentTipCents = preparacionDeMesa.value.propinaPendienteCents
            if (forma is FormaPreparadaDeMesa.Tarjeta) terminalPaymentService.reconocerCobro(intento.llave)
            _avisoPagoMixto.value = "El pago anterior ya está registrado."
            if (cuenta.pagada && !sinConexionDePagoMixto()) {
                val pago = requireNotNull(identificarPagoPreparado(intento, cuenta, id))
                lastPaymentId = pago.paymentId
                val exito = PaymentFlowState.Success(
                    totalAmount = pago.montoCents + pago.redondeoCents,
                    method = if (forma is FormaPreparadaDeMesa.Tarjeta) PaymentMethod.CARD else PaymentMethod.CASH,
                    changeAmount = pago.cambioCents ?: 0,
                    roundingCents = pago.redondeoCents,
                    paymentId = pago.paymentId,
                    receiptAccessKey = llaveDelTicket,
                )
                // Ya se cobró, se publica el respaldo para leer el recibo de la mesa sin abrir el cajón ni volver a cobrar.
                val parte = IntentoDeParteMixta(apertura, generacion, contexto, cuenta, null)
                val respaldo = construirCompletion(null).copy(saldoConfirmado = false)
                parteCobradaMixta = ParteCobradaMixta(parte, exito, respaldo, null, null)
                lecturaMixtaPendiente = null
                leerSaldoDeLaParteCobrada()
                return true
            }
            return false
        }
        // La falta de una respuesta, fila o identidad aún no autoriza repetir ese envío.
        _state.value = leyendo.copy(paso = Paso.REINTENTAR, aviso = "Falta confirmar el pago anterior. Consulta el folio o revisa Pendientes.")
        return true
    }

    private fun identificarPagoPreparado(intento: IntentoDePagoPreparado, cuenta: EstadoDeLaCuenta, id: String?) =
        id?.takeIf { it !in intento.pagosAntesIds }?.let { nuevo -> cuenta.pagos.firstOrNull { it.paymentId == nuevo } }

    private fun asentarPreparado(intento: IntentoDePagoPreparado, cuenta: EstadoDeLaCuenta, id: String?): Boolean {
        val foto = preparacionDeMesa.value
        if (foto.intento != intento) return false
        val pago = identificarPagoPreparado(intento, cuenta, id) ?: return false
        val ids = cuenta.pagos.map { it.paymentId }.toSet()
        val baseRegistrada = pago.montoCents - pago.propinaCents
        val coincide = baseRegistrada == intento.baseCents && pago.propinaCents == intento.propinaCents &&
            cuenta.faltaCents == intento.saldoBaseEsperadoCents - intento.baseCents && ids == intento.pagosAntesIds + pago.paymentId
        val conservarAutorizacion = coincide && registroEnEstaMesa && !sinConexionDePagoMixto() && !cuenta.pagada
        val guardada = guardarPreparacion(foto.copy(
            pagos = foto.pagos.filterNot { it.numero == intento.numero },
            propinaPendienteCents = (foto.propinaPendienteCents - pago.propinaCents).coerceAtLeast(0),
            propinaSobreCents = foto.propinaSobreCents?.let { (it - baseRegistrada).coerceAtLeast(0) },
            saldoBaseEsperadoCents = cuenta.faltaCents.takeIf { conservarAutorizacion },
            pagosAntesIds = if (conservarAutorizacion) ids else emptySet(),
            numerosAutorizados = if (conservarAutorizacion) foto.numerosAutorizados - intento.numero else emptyList(),
            intento = null,
            // hz:0e17ea18:D2: el pago propio no es «de otro»; si además entró otro, ése sí se avisa.
            pagosVistosIds = foto.pagosVistosIds + pago.paymentId,
        ))
        if (!coincide) _avisoPagoMixto.value = "El pago se registró. La cuenta cambió, revisa el saldo antes de continuar."
        return guardada
    }

    private data class AperturaMixta(val venueId: String, val orderId: String, val continuacion: Boolean) {
        var aceptaToquesPendientes = true
        var saldoLocal = false
    }
    private data class MontoDeParte(
        val montoCents: Int,
        val llevaPropina: Boolean,
        val esEfectivo: Boolean,
        val enviadaATerminal: Boolean = false,
        val recibidoInicialCents: Int? = null,
        val elegidoEnPagoMixto: Boolean = false,
    )
    private enum class LecturaMixta { ENTRADA, RECONEXION, SALDO_CAMBIO, CUENTA_NO_COBRABLE, INEXISTENTE, APROBADO_HEREDADO }
    private data class LecturaMixtaPendiente(
        val motivo: LecturaMixta,
        val solicitudAprobada: String?,
        val faseAlReconectar: PaymentFlowState?,
        /** D6 (Codex r1 #3): el motivo de una relectura que espera (p. ej. «Este cobro no se registró»), hasta que alguna lectura conteste. */
        val aviso: String? = null,
    )
    private class PagoMixtoSinConexion : IllegalStateException()

    private data class IntentoDeParteMixta(
        val apertura: AperturaMixta,
        val generacion: Int,
        val contexto: Long,
        val cuenta: EstadoDeLaCuenta,
        val ultimoPagoDeMesa: UltimoPagoDeMesa?,
        val preparado: IntentoDePagoPreparado? = null,
    )

    private class ConfirmacionDeMesa(
        val foto: IntentoDeParteMixta,
        val revisionMesa: Long,
        val sesion: Long,
        val propinaCents: Int,
        val terminalId: String?,
    ) {
        var comprobandoPago: PaymentFlowState.Processing? = null
    }

    private var confirmacionDeMesa: ConfirmacionDeMesa? = null
    internal val ultimoPagoDeMesa get() = (_state.value as? PaymentFlowState.SelectingPaymentMethod)?.ultimoPago

    private data class EnvioDeParteMixta(
        val parte: IntentoDeParteMixta,
        val terminalId: String,
        var requestId: String? = null,
    )

    private data class IntentoEnCaja(val llave: String, val generacion: Int, val parteMixta: IntentoDeParteMixta?)

    private class EfectivoEnRevision(
        val recibidoCents: Int,
        val totalCents: Int,
        val propinaCents: Int,
        val abiertoSinFoto: Boolean,
        val sigueLaApertura: () -> Boolean,
        val revalidarSaldo: () -> Boolean,
        val fase: PaymentFlowState,
    )

    private var efectivoEnRevision: EfectivoEnRevision? = null

    private data class ParteCobradaMixta(
        val intento: IntentoDeParteMixta,
        val exito: PaymentFlowState.Success,
        val respaldo: PaymentCompletion,
        val cierreDeReserva: kotlinx.coroutines.Job?,
        val ultimoPagoRegistrado: UltimoPagoDeMesa?,
        /** hz:14c40593:D4 (A10): el dinero entró a otra cuenta; al releer ésta ya no hay nada que cobrar y se dice dónde quedó. */
        val enOtraCuenta: String? = null,
        /** Lo recibido por esta parte: en la cola todavía no tiene el id de su pago; se anota con él al subir. */
        val efectivo: EfectivoDeAbonoConfirmado? = null,
    )

    private var aperturaMixta: AperturaMixta? = null
    private var sesionDeComprobantes = Any()
    private var estadoDeImpresionEsMixto = false
    private var envioMixtoEnCurso: EnvioDeParteMixta? = null
    private var intentoDeLaMesaEnCaja: IntentoEnCaja? = null
    private var parteCobradaMixta: ParteCobradaMixta? = null
    private var completionMixta: PaymentCompletion? = null
    private var completionAlSalirMixto: PaymentCompletion? = null
    private val etiquetasDeAbonosLocales = mutableMapOf<String, String>()
    private val efectivoDePartes = mutableMapOf<String, EfectivoDeAbonoConfirmado>()
    /**
     * Founder 29-nov (opción B, «uno por pago»): el cambio de CADA efectivo, pegado a su pago, como el «Change due» de Toast.
     * Nunca se suma: dos personas que pagan en efectivo ven cada quien el suyo, y una interrupción no lo mezcla.
     */
    data class CambioDeMesa(val paymentId: String, val cents: Int, val pagadoCents: Int, val recibidoCents: Int)
    /** Lo que se ve: la copia de [avisosDeCambio] para la cuenta abierta. La lista de verdad vive allá (D4: sobrevive al plano). */
    private val _cambiosDeMesa = MutableStateFlow<List<CambioDeMesa>>(emptyList())
    internal val cambiosDeMesa = _cambiosDeMesa.asStateFlow()

    private fun mostrarCambiosDeMesa() {
        _cambiosDeMesa.value = aperturaMixta?.let { avisosDeCambio.leer(it.venueId, it.orderId) }.orEmpty()
    }

    /** «Listo»: el cajero ya entregó los cambios que estaban a la vista. Es lo único que los quita. */
    internal fun entenderCambiosDeMesa(entregados: List<CambioDeMesa>) {
        val ids = entregados.map { it.paymentId }.toSet()
        aperturaMixta?.let { avisosDeCambio.quitar(it.venueId, it.orderId, ids) }
        _cambiosDeMesa.value = _cambiosDeMesa.value.filterNot { it.paymentId in ids }
    }

    private fun anotarCambioDeMesa(cuenta: AperturaMixta, paymentId: String, cambioCents: Int, recibidoCents: Int) {
        if (cambioCents <= 0) return
        avisosDeCambio.anotar(cuenta.venueId, cuenta.orderId, CambioDeMesa(paymentId, cambioCents, recibidoCents - cambioCents, recibidoCents))
        mostrarCambiosDeMesa()
    }
    private val _comprobantesDeTarjeta = MutableStateFlow<Map<String, ComprobanteDeTarjeta>>(emptyMap())
    val comprobantesDeTarjeta: StateFlow<Map<String, ComprobanteDeTarjeta>> = _comprobantesDeTarjeta.asStateFlow()
    private var lecturaMixtaPendiente: LecturaMixtaPendiente? = null
    /** Lo que la caja veía por cobrar antes de releer la cuenta; un reintento de la misma lectura conserva el primero (auditoría r3 #2). */
    private var faltabaEnPantalla: Int? = null
    private var montoDeParte: MontoDeParte? = null
    private val _estadoDeLaCuenta = MutableStateFlow<EstadoDeLaCuenta?>(null)
    val estadoDeLaCuenta: StateFlow<EstadoDeLaCuenta?> = _estadoDeLaCuenta.asStateFlow()
    private val _avisoPagoMixto = MutableStateFlow<String?>(null)
    private val _ofreceTotalSinRed = MutableStateFlow(false)
    val avisoPagoMixto: StateFlow<String?> = combine(
        _avisoPagoMixto, _ofreceTotalSinRed, sinRedEnElCobro, state, estadoDeLaCuenta.combine(preparacionDeMesa) { cuenta, foto -> cuenta to foto },
    ) { aviso, ofreceTotal, sinRed, fase, (cuenta, foto) ->
        when {
            aviso != null -> aviso
            !ofreceTotal || !sinRed || fase !is PaymentFlowState.SelectingPaymentMethod || cuenta?.admitePagoMixto == false -> null
            // H52: ya es una sola forma de pago; lo que falta es el toque.
            cuenta != null && foto.intento == null && (repartirPreparacion(foto, cuenta.faltaCents, modoDeRedondeoDelCobro ?: ModoDeRedondeo.OFF)
                as? ResultadoPreparacionDeMesa.Valida)?.seGuardaSinRed() == true -> PAGO_LISTO_SIN_CONEXION
            else -> PAGO_MIXTO_SIN_CONEXION
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun descartarAvisoPagoMixto() { _avisoPagoMixto.value = null }
    private val _repartoDeParte = MutableStateFlow<RepartoDeParte?>(null)
    val repartoDeParte: StateFlow<RepartoDeParte?> = _repartoDeParte.asStateFlow()

    private fun EstadoDeLaCuenta.esRepartible(): Boolean = admitePagoMixto && permiteCobrar && faltaCents > 0

    private fun EstadoDeLaCuenta.motivoParaNoCobrar(): String? = when {
        cierre == CierreDeLaCuenta.CANCELADA -> CancelacionDeCobro.CUENTA_CANCELADA
        cierre == CierreDeLaCuenta.JUNTADA -> CancelacionDeCobro.CUENTA_JUNTADA
        cierre == CierreDeLaCuenta.CERRADA -> "Esta cuenta está cerrada."
        pagada -> "Esta cuenta ya está pagada."
        else -> rechazoEnLaCola
    }

    /**
     * hz:b7db38c8:D2 (Codex r3 #1): otra caja juntó una cuenta en ésta con el cobro ya abierto, y el SERVIDOR le había rechazado a ESTE
     * aparato algo de aquélla (una ronda): lo que falta no lo trae. El mismo aviso que «Pagar» de la mesa. Sin poder leer la cola, sigue:
     * «Pagar» ya la leyó al abrir.
     */
    private suspend fun EstadoDeLaCuenta.conLoRechazado(venueId: String): EstadoDeLaCuenta {
        if (otrasLlaves.isEmpty()) return this
        // Codex r7 #2: con tope propio; si el disco no contesta, sigue como si no se pudiera leer.
        val trabajo = try { kotlinx.coroutines.withTimeoutOrNull(2_000) { syncOutbox.trabajoSinResolverDeLaOrden(venueId, otrasLlaves.toSet()) } ?: return this }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { Log.w("💳", "No se pudo revisar la cola de las cuentas unidas: ${e.message}"); return this }
        return if (trabajo.rechazados == 0) this
        else copy(rechazoEnLaCola = com.avoqado.pos.tables.presentation.motivoDeRechazo(trabajo.cobroRechazado))
    }

    /** Las cuentas que en la última lectura todavía traían algo por subir: por eso no se leyó, y es lo que dice «Reintentar». */
    private var porSubir = emptySet<String>()

    private fun LeyendoLaCuenta.paraReintentar() = copy(paso = Paso.REINTENTAR,
        aviso = if (porSubir.isNotEmpty()) com.avoqado.pos.tables.presentation.CAMBIOS_SIN_SINCRONIZAR else aviso)

    /**
     * La cuenta como se va a cobrar: TODA relectura de esta pantalla pasa por aquí (Codex r5 #1 y #2). Hasta que sube lo que este aparato trae
     * en la cola, el SERVIDOR no lo sabe: le falta la última ronda (hz:14c40593:D11) o sigue contando lo que ya se separó (hz:14c40593:D4). Al
     * volver la red la cola sube sola: se le dan 5 s y, si no, no hay lectura (null) y la pantalla ofrece «Reintentar».
     */
    private suspend fun leerCuentaACobrar(apertura: AperturaMixta): EstadoDeLaCuenta? {
        porSubir = emptySet()
        suspend fun leer() = tableServiceRepository?.leerCuenta(apertura.venueId, apertura.orderId)
        val trabajo = esperarALaCola(apertura.venueId, setOf(apertura.orderId)) ?: return null
        if (trabajo.enCamino > 0) { porSubir = setOf(apertura.orderId); return null }
        val cuenta = leer() ?: return null
        if (trabajo.rechazados > 0) return cuenta.copy(rechazoEnLaCola = com.avoqado.pos.tables.presentation.motivoDeRechazo(trabajo.cobroRechazado))
        // Algo por subir con otra llave (la cuenta que otra caja juntó en ésta, o con la que nació al separarse): esta lectura no lo trae.
        val otras = cuenta.otrasLlaves.toSet()
        if (otras.isEmpty() || (loDeLaCola(apertura.venueId, otras)?.enCamino ?: 0) == 0) return cuenta.conLoRechazado(apertura.venueId)
        if ((esperarALaCola(apertura.venueId, otras)?.enCamino ?: 1) > 0) { porSubir = otras; return null }
        return leer()?.conLoRechazado(apertura.venueId)
    }

    /** Lo que queda en la cola de [ids] cuando termina de subir, o a los 5 s; null = no se pudo leer. */
    private suspend fun esperarALaCola(venueId: String, ids: Set<String>): com.avoqado.pos.core.data.sync.TrabajoSinResolver? {
        var trabajo = loDeLaCola(venueId, ids)
        kotlinx.coroutines.withTimeoutOrNull(5_000) {
            while ((trabajo?.enCamino ?: 0) > 0) { delay(250); trabajo = loDeLaCola(venueId, ids) }
        }
        return trabajo
    }

    private suspend fun loDeLaCola(venueId: String, ids: Set<String>): com.avoqado.pos.core.data.sync.TrabajoSinResolver? = try {
        kotlinx.coroutines.withTimeoutOrNull(2_000) { syncOutbox.trabajoSinResolverDeLaOrden(venueId, ids) }
    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
    catch (e: Exception) { Log.w("💳", "No se pudo revisar la cola de la cuenta: ${e.message}"); null }

    val pagoMixtoDisponible: StateFlow<Boolean> by lazy {
        combine(estadoDeLaCuenta, sinRedEnElCobro) { cuenta, sinRed ->
            cuenta?.esRepartible() == true && !sinRed
        }.stateIn(viewModelScope, SharingStarted.Eagerly,
            estadoDeLaCuenta.value?.esRepartible() == true && !sinConexionDePagoMixto())
    }

    private fun sinConexionDePagoMixto(): Boolean =
        connectivityMonitor?.let { !it.isConnected.value || !it.isServerReachable.value } == true

    private fun limpiarMontoDeParte() {
        confirmacionDeMesa = null
        _avisoDePropina.value = null
        montoDeParte = null
        _repartoDeParte.value = null
        setSplitType("FULLPAYMENT")
    }

    private fun sigueLaAperturaMixta(apertura: AperturaMixta, generacion: Int, contexto: Long, yaCobrada: Boolean = false): Boolean =
        aperturaMixta === apertura && generacion == paymentGeneration &&
            secureStorage.venueId == apertura.venueId && tableSession.contextoActual() == contexto &&
            tableSession.current().let { it?.orderId == apertura.orderId || (yaCobrada && it == null) }

    private suspend fun EstadoDeLaCuenta.conDatosLocales(apertura: AperturaMixta): EstadoDeLaCuenta {
        if (!admitePagoMixto || cierre != null) return this
        val sinDatosLocales = pagos.asSequence()
            .filter { it.esEfectivo && it.paymentId !in efectivoDePartes }.map { it.paymentId }.toSet()
        val recibidos = try {
            kotlinx.coroutines.withTimeoutOrNull(500) {
                cashPaymentRepository.efectivoDeAbonosConfirmados(apertura.venueId, apertura.orderId, sinDatosLocales)
            }.orEmpty()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // El monto y los pagos siguen siendo los del servidor si esta caja no puede leer su evidencia.
            emptyMap()
        }
        return copy(pagos = pagos.map { pago ->
            val efectivo = (efectivoDePartes[pago.paymentId] ?: recibidos[pago.paymentId])
                ?.takeIf { it.recibidoCents >= pago.montoCents.toLong() + it.redondeoCents }
            pago.copy(
                etiqueta = etiquetasDeAbonosLocales[pago.paymentId] ?: pago.etiqueta,
                recibidoCents = efectivo?.recibidoCents,
                cambioCents = efectivo?.let { it.recibidoCents - pago.montoCents - it.redondeoCents },
                redondeoCents = efectivo?.redondeoCents ?: 0,
            )
        })
    }

    private fun pedirLecturaDelPagoMixto(
        motivo: LecturaMixta,
        cambioAnteriorCents: Int = 0,
        solicitudAprobada: String? = null,
        faseAlReconectar: PaymentFlowState? = null,
        aviso: String? = null,
    ) {
        val apertura = aperturaMixta ?: return
        val generacion = paymentGeneration
        val contexto = contextoDeLaMesaDelCobro
        val aprobadaAntesDelGet = solicitudAprobada ?: solicitudAprobadaDeLaCuenta(apertura)
        if (lecturaMixtaPendiente == null) faltabaEnPantalla = estadoDeLaCuenta.value?.faltaCents ?: cartState?.totalCents
        lecturaMixtaPendiente = LecturaMixtaPendiente(motivo, aprobadaAntesDelGet, faseAlReconectar, aviso)
        _estadoDeLaCuenta.value = null
        saldoQueVioLaPantalla = null
        limpiarMontoDeParte()
        selectedMethod = null
        isProcessingPayment = false
        if (motivo == LecturaMixta.INEXISTENTE) {
            lecturaMixtaPendiente = null
            _state.value = LeyendoLaCuenta(Paso.CERRADA, aviso = CancelacionDeCobro.RECHAZO_CUENTA_INEXISTENTE)
            return
        }
        val leyendo = LeyendoLaCuenta(cambioCents = cambioAnteriorCents, aviso = aviso)
        _state.value = leyendo
        viewModelScope.launch {
            // hz:f240839f:D18: si la mesa se cerró mientras se leía, se dice; antes se quedaba en «Leyendo la cuenta…» hasta tocar la X.
            fun sigue(): Boolean {
                if (sigueLaAperturaMixta(apertura, generacion, contexto)) return true
                if (tableSession.current() == null && _state.value === leyendo) _state.value = LeyendoLaCuenta(Paso.CERRADA)
                return false
            }
            suspend fun ofrecerReintentar() {
                val espera = leyendo.paraReintentar()
                _state.value = espera
                // En cuanto sube, sigue sola: la cajera no tiene cómo saber que ya puede cobrar.
                while (porSubir.isNotEmpty() && _state.value === espera) {
                    delay(1_000)
                    if (loDeLaCola(apertura.venueId, porSubir)?.enCamino != 0) continue
                    if (_state.value === espera && sigueLaAperturaMixta(apertura, generacion, contexto))
                        pedirLecturaDelPagoMixto(motivo, cambioAnteriorCents, aprobadaAntesDelGet, faseAlReconectar, aviso)
                    break
                }
            }
            var cuenta = leerCuentaACobrar(apertura)
            if (!sigue()) return@launch
            val aprobada = (aprobadaAntesDelGet ?: solicitudAprobadaDeLaCuenta(apertura))
                ?.takeUnless { recuperarPreparacionDeMesa && it == preparacionDeMesa.value.intento?.llave }
            if (aprobada != null) {
                // La aprobación puede llegar mientras el GET trae una foto que aún no la incluye.
                lecturaMixtaPendiente = LecturaMixtaPendiente(motivo, aprobada, faseAlReconectar, aviso)
                val contextoDelCobro = terminalPaymentService.contextoDe(aprobada)
                val contextoIncompatible = contextoDelCobro != null && (
                    contextoDelCobro.requestId != aprobada ||
                        contextoDelCobro.orderId?.takeIf { it.isNotBlank() }?.let { it != apertura.orderId } == true ||
                        contextoDelCobro.venueId?.takeIf { it.isNotBlank() }?.let { it != apertura.venueId } == true
                    )
                val estadoDeLaSolicitud = if (contextoIncompatible) null
                else terminalPaymentService.consultarEstado(aprobada, apertura.venueId).probe as? ChargeStatusProbe.Known
                if (!sigue()) return@launch
                val idDelPago = pagoVerificadoDeSolicitud(estadoDeLaSolicitud)
                val ordenDelPago = estadoDeLaSolicitud?.orderId?.takeIf { it.isNotBlank() }
                if (idDelPago == null || ordenDelPago != apertura.orderId) {
                    _state.value = leyendo.copy(paso = Paso.REINTENTAR)
                    if (contextoIncompatible || idDelPago != null && ordenDelPago != null) {
                        resolverCobroAnterior(CancelacionDeCobro.COBRO_ANTERIOR_SI_PASO)
                    }
                    return@launch
                }
                if (cuenta?.pagos?.any { it.paymentId == idDelPago } != true) {
                    cuenta = leerCuentaACobrar(apertura)
                    if (!sigue()) return@launch
                }
                if (cuenta?.pagos?.any { it.paymentId == idDelPago } != true ||
                    solicitudAprobadaDeLaCuenta(apertura)?.let { it != aprobada } == true
                ) {
                    ofrecerReintentar()
                    return@launch
                }
                terminalPaymentService.reconocerCobro(aprobada)
                _avisoPagoMixto.value = "El cobro anterior sí se había realizado"
            }
            if (cuenta == null) {
                ofrecerReintentar()
                return@launch
            }
            val cuentaConDatosLocales = cuenta.conDatosLocales(apertura)
            if (!sigue()) return@launch
            _estadoDeLaCuenta.value = cuentaConDatosLocales
            apertura.saldoLocal = false
            if (recuperarPreparacionDeMesa && resolverPreparadoAnterior(apertura, cuentaConDatosLocales, leyendo)) return@launch
            lecturaMixtaPendiente = null
            cuenta.motivoParaNoCobrar()?.let { mensaje ->
                // D6 (CPad, WARN 1): la relectura tras un rechazo de otra caja (trae [aviso]) dice la cuenta cerrada con el texto largo y
                // su salida («Volver a la cuenta»); el error rojo dejaba un «Reintentar» que no hacía nada. Ese cobro no se registró.
                // hz:b7db38c8:D2 (Codex r4 #1): igual con lo rechazado de una cuenta unida: del error se podía volver a las formas de pago.
                _state.value = if (motivo == LecturaMixta.RECONEXION || motivo == LecturaMixta.CUENTA_NO_COBRABLE || aviso != null || cuenta.rechazoEnLaCola != null)
                    leyendo.copy(paso = Paso.CERRADA, aviso = if (aviso != null && cuenta.pagada) ServerErrorText.CUENTA_YA_PAGADA else mensaje)
                else PaymentFlowState.Error(mensaje, PaymentErrorSource.SERVER)
                return@launch
            }
            if (cuenta.esRepartible()) saldoQueVioLaPantalla = SaldoQueVioLaPantalla(apertura.orderId, cuenta.faltaCents)
            guardarPropinaElegidaSinLeer(cuenta)
            val propinaQuitada = quitarPropinaSiOtroCobro(cuenta)
            val cambio = "La cuenta cambió: ahora faltan ${formatMoneyFromCents(cuenta.faltaCents)}".takeIf {
                motivo == LecturaMixta.SALDO_CAMBIO ||
                    // Al volver la red el total cambiaba en silencio. Un aviso que ya está en pantalla (de su propio pago) no se tapa.
                    // El «ya puedes cobrar» que pidió esta relectura sí: con otro saldo ya no es cierto (hz:736a17d8:D6).
                    motivo == LecturaMixta.RECONEXION && cuenta.faltaCents != faltabaEnPantalla &&
                    _avisoPagoMixto.value.let { it == null || it == aviso || it == CancelacionDeCobro.DECLARACION_LISTO }
            }
            listOfNotNull(cambio, propinaQuitada).takeIf { it.isNotEmpty() }?.let { _avisoPagoMixto.value = it.joinToString(". ") }
            if (registroEnEstaMesa && preparacionDeMesa.value.numerosAutorizados.isNotEmpty()) {
                registrarSiguientePreparado(cuentaConDatosLocales)
                if (_state.value !== leyendo) return@launch
            }
            registroEnEstaMesa = false
            val base = currentBaseAmount()
            val fasePendiente = faseAlReconectar.takeIf { cuenta.pagadoCents == 0 }
            when {
                fasePendiente is PaymentFlowState.CollectingTip -> _state.value = fasePendiente.copy(amount = base)
                motivo != LecturaMixta.ENTRADA || apertura.continuacion || cuenta.pagadoCents > 0 ||
                    preparacionDeMesa.value.propinaPendienteCents > 0 || preparacionDeMesa.value.pagos.isNotEmpty() ->
                    _state.value = PaymentFlowState.SelectingPaymentMethod(base + currentTipCents)
                else -> enterInitialState(base)
            }
        }
    }

    private fun puedePrepararOtraParte(permiteTotalSinRed: Boolean = false): Boolean =
        !isProcessingPayment && !bloquearCobroMixto() && apartadosDeEstaVenta.isEmpty() && reservaNoEfectivo == null &&
            _state.value !is PaymentFlowState.Undetermined && _state.value !is PaymentFlowState.Success &&
            (permiteTotalSinRed || !sinConexionDePagoMixto())

    fun fijarMontoDeLaParte(montoCents: Int, llevaPropina: Boolean, esEfectivo: Boolean): RepartoDeParte =
        fijarMontoDeLaParte(montoCents, llevaPropina, esEfectivo, permiteTotalSinRed = false)

    private fun fijarMontoDeLaParte(
        montoCents: Int, llevaPropina: Boolean, esEfectivo: Boolean, permiteTotalSinRed: Boolean,
    ): RepartoDeParte {
        val cuenta = estadoDeLaCuenta.value?.takeIf { it.esRepartible() } ?: return RepartoDeParte.MontoInvalido
        if (!puedePrepararOtraParte(permiteTotalSinRed) ||
            permiteTotalSinRed && montoCents != cuenta.faltaCents + currentTipCents
        ) return RepartoDeParte.MontoInvalido
        montoDeParte = MontoDeParte(montoCents, llevaPropina, esEfectivo)
        val reparto = repartirParte(montoCents, cuenta.faltaCents, currentTipCents, llevaPropina, esEfectivo)
        _repartoDeParte.value = reparto
        setSplitType(if (reparto is RepartoDeParte.Ok) "CUSTOMAMOUNT" else "FULLPAYMENT")
        if (reparto is RepartoDeParte.Ok) {
            splitCustomAmountCents = reparto.baseCents
            splitBaseAmountOverride = reparto.baseCents
            currentTipCents = reparto.propinaCents
        }
        return reparto
    }

    class AvisoDePropina internal constructor(
        val titulo: String,
        val propinaCents: Int,
        internal val intentarSinPropina: () -> Unit,
        internal val permiteTotalSinRed: Boolean = false,
    )

    private val _avisoDePropina = MutableStateFlow<AvisoDePropina?>(null)
    val avisoDePropina: StateFlow<AvisoDePropina?> = _avisoDePropina.asStateFlow()

    private fun prepararParteParaElMedio(
        montoCents: Int,
        llevaPropina: Boolean,
        esEfectivo: Boolean,
        permiteTotalSinRed: Boolean = false,
        intentarSinPropina: () -> Unit,
    ): Boolean {
        val reparto = fijarMontoDeLaParte(montoCents, llevaPropina, esEfectivo, permiteTotalSinRed)
        if (reparto is RepartoDeParte.PropinaDebeIrEnEstePago) {
            _avisoDePropina.value = AvisoDePropina(
                titulo = if (llevaPropina) "Este monto no cubre la propina" else "Esta forma de pago no lleva propina",
                propinaCents = reparto.propinaCents,
                permiteTotalSinRed = permiteTotalSinRed,
                intentarSinPropina = intentarSinPropina,
            )
        }
        return reparto is RepartoDeParte.Ok
    }

    fun elegirOtraForma(aviso: AvisoDePropina? = _avisoDePropina.value) {
        if (aviso == null || aviso !== _avisoDePropina.value) return
        _avisoDePropina.value = null
        val cuenta = estadoDeLaCuenta.value?.takeIf { it.esRepartible() } ?: return
        if (bloquearCobroMixto() || isProcessingPayment) return
        selectedMethod = null
        manualMethod = null
        selectedTender = null
        _state.value = PaymentFlowState.SelectingPaymentMethod(cuenta.faltaCents + currentTipCents)
    }

    fun quitarPropina(aviso: AvisoDePropina? = _avisoDePropina.value): RepartoDeParte? {
        if (aviso !== _avisoDePropina.value || _repartoDeParte.value !is RepartoDeParte.PropinaDebeIrEnEstePago) return null
        val apertura = aperturaMixta ?: return null
        if (!sigueLaAperturaMixta(apertura, paymentGeneration, contextoDeLaMesaDelCobro)) return null
        // Consumir el aviso antes de volver a entrar a la misma puerta de cobro.
        _avisoDePropina.value = null
        val permiteTotalSinRed = aviso?.permiteTotalSinRed == true
        if (!puedePrepararOtraParte(permiteTotalSinRed)) {
            if (aviso != null && sinConexionDePagoMixto() && !bloquearCobroMixto() && !isProcessingPayment) {
                volverAlTotalSinConexion()
            }
            return null
        }
        val cuenta = estadoDeLaCuenta.value?.takeIf { it.esRepartible() } ?: return null
        val parte = montoDeParte ?: return null
        val monto = if (parte.esEfectivo) parte.montoCents else parte.montoCents.coerceAtMost(cuenta.faltaCents)
        currentTipCents = 0
        if (aviso != null) _state.value = PaymentFlowState.SelectingPaymentMethod(cuenta.faltaCents)
        val reparto = fijarMontoDeLaParte(monto, parte.llevaPropina, parte.esEfectivo, permiteTotalSinRed)
        if (reparto is RepartoDeParte.Ok) aviso?.intentarSinPropina?.invoke()
        return reparto
    }

    /** Al volver la red, la semilla del cobro sin conexión no acredita el saldo para otro toque. */
    internal fun aplazarCobroHastaLeerLaMesa(): Boolean {
        val apertura = aperturaMixta ?: return false
        if (sinConexionDePagoMixto() || estadoDeLaCuenta.value != null && !apertura.saldoLocal) return false
        if (apertura.aceptaToquesPendientes && sigueLaAperturaMixta(apertura, paymentGeneration, contextoDeLaMesaDelCobro) &&
            lecturaMixtaPendiente == null && !isProcessingPayment && intentoDeLaMesaEnCaja == null &&
            efectivoEnRevision?.let(::sigueElToqueDeEfectivo) != true
        ) {
            val fasePendiente = _state.value as? PaymentFlowState.CollectingTip
            pedirLecturaDelPagoMixto(LecturaMixta.RECONEXION, faseAlReconectar = fasePendiente)
        }
        return true
    }

    private fun bloquearCobroMixto(): Boolean =
        ultimoPagoDeMesa != null || confirmacionDeMesa?.comprobandoPago != null ||
            aperturaMixta?.aceptaToquesPendientes == false || bloquearPorEstadoDelCobroMixto() ||
            efectivoEnRevision?.let(::sigueElToqueDeEfectivo) == true

    private fun bloquearPorEstadoDelCobroMixto(): Boolean {
        val estado = _state.value
        val cuenta = estadoDeLaCuenta.value
        return _avisoDePropina.value != null || estado is LeyendoLaCuenta || aperturaMixta != null &&
            (lecturaMixtaPendiente != null || cuenta?.permiteCobrar == false ||
                (estado is PaymentFlowState.CollectingTip && cuenta?.esRepartible() == true) ||
                estado is PaymentFlowState.Undetermined || estado is PaymentFlowState.Success)
    }

    private fun montoParaElegirForma(cuenta: EstadoDeLaCuenta): Int =
        montoDeParte?.takeUnless { it.enviadaATerminal }?.montoCents ?: (cuenta.faltaCents + currentTipCents)

    private fun parteMixtaInvalida(): Boolean =
        montoDeParte != null && _repartoDeParte.value !is RepartoDeParte.Ok

    private fun esParteMixta(baseCents: Int): Boolean =
        estadoDeLaCuenta.value?.takeIf { it.esRepartible() }?.let { baseCents in 1 until it.faltaCents } == true

    private fun cobroCompletoSinRedPorRutaLegada(): Boolean {
        val cuenta = estadoDeLaCuenta.value?.takeIf { it.esRepartible() } ?: return false
        val totalSeleccionado = if (montoDeParte == null) esPagoCompleto()
        else (_repartoDeParte.value as? RepartoDeParte.Ok)?.baseCents == cuenta.faltaCents
        return totalSeleccionado && aperturaMixta?.continuacion == false && sinConexionDePagoMixto() &&
            apartadosDeEstaVenta.isEmpty() && reservaNoEfectivo == null
    }

    private fun volverAlTotalSinConexion() {
        isProcessingPayment = false
        limpiarMontoDeParte()
        selectedMethod = null
        manualMethod = null
        selectedTender = null
        _state.value = PaymentFlowState.SelectingPaymentMethod(currentBaseAmount() + currentTipCents)
    }

    /** La elección sigue siendo reversible. La reserva, el lector y el recibo empiezan al confirmar. */
    private fun prepararUltimoPagoDeMesa(recibido: Int? = null, terminalId: String? = null): Boolean {
        val foto = capturarParteMixta(createdOrderId, secureStorage.venueId.orEmpty()) ?: return false
        if (conMaquina() || currentBaseAmount() != foto.cuenta.faltaCents) return false
        if (!foto.sigueVigente() || !foto.apertura.aceptaToquesPendientes) return true
        val total = currentBaseAmount() + currentTipCents
        val (efectivo, redondeo) = if (recibido != null) efectivoACobrar(total) else total to 0
        if (recibido != null && recibido < efectivo) return false
        val nombreTerminal = terminalId?.let { id ->
            onlineTerminals.value.firstOrNull { it.terminalId == id }?.name?.takeIf { it.isNotBlank() } ?: "Terminal de cobro"
        }
        val etiqueta = when {
            terminalId != null -> PaymentMethod.CARD.displayName
            recibido != null -> PaymentMethod.CASH.displayName
            else -> selectedTender?.name ?: manualMethod?.label ?: return false
        }
        val resumen = UltimoPagoDeMesa(total, etiqueta, nombreTerminal, recibido, recibido?.minus(efectivo), redondeo)
        confirmacionDeMesa = ConfirmacionDeMesa(foto, tableSession.revisionActual(), secureStorage.generacion, currentTipCents, terminalId)
        _state.value = PaymentFlowState.SelectingPaymentMethod(total, resumen)
        return true
    }

    internal fun cambiarUltimoPago(pago: UltimoPagoDeMesa) {
        if (ultimoPagoDeMesa !== pago) return
        descartarUltimoPagoDeMesa()
    }

    private fun descartarUltimoPagoDeMesa() {
        confirmacionDeMesa = null
        volverAlTotalSinConexion()
        lastCashTenderedCents = null
        _avisoPagoMixto.value = null
    }

    internal fun terminalDelUltimoPagoDisponible(pago: UltimoPagoDeMesa, terminales: List<OnlineTerminal>): Boolean {
        if (ultimoPagoDeMesa !== pago) return false
        val id = confirmacionDeMesa?.terminalId ?: return true
        return terminalDeLaMesaDisponible(id, terminales)
    }

    private fun terminalDeLaMesaDisponible(id: String, terminales: List<OnlineTerminal>): Boolean =
        !hayListaDeTerminales || terminales.any { it.terminalId == id && it.isOnline }

    private fun confirmacionDeMesaVigente(pago: UltimoPagoDeMesa, confirmacion: ConfirmacionDeMesa): Boolean {
        if (confirmacionDeMesa !== confirmacion || descartandoApartados) return false
        val comprobando = confirmacion.comprobandoPago
        val faseVigente = if (comprobando == null) {
            ultimoPagoDeMesa === pago && !isProcessingPayment
        } else {
            _state.value === comprobando
        }
        if (!faseVigente) return false
        val foto = confirmacion.foto
        if (!foto.sigueVigente() || secureStorage.generacion != confirmacion.sesion) {
            confirmacionDeMesa = null
            isProcessingPayment = false
            salirDelFlujo()
            return false
        }
        if (foto.cuenta !== estadoDeLaCuenta.value || tableSession.revisionActual() != confirmacion.revisionMesa ||
            currentTipCents != confirmacion.propinaCents || currentBaseAmount() + currentTipCents != pago.montoCents
        ) {
            confirmacionDeMesa = null
            pedirLecturaDelPagoMixto(LecturaMixta.SALDO_CAMBIO)
            return false
        }
        val aprobada = solicitudAprobadaDeLaCuenta(foto.apertura)
        if (aprobada != null) {
            confirmacionDeMesa = null
            pedirLecturaDelPagoMixto(LecturaMixta.APROBADO_HEREDADO, solicitudAprobada = aprobada)
            return false
        }
        val perdioConexion = confirmacion.terminalId != null && sinConexionDePagoMixto()
        if (conMaquina() || perdioConexion ||
            (pago.recibidoCents != null && efectivoACobrar(pago.montoCents).second != pago.redondeoCents)
        ) {
            descartarUltimoPagoDeMesa()
            if (comprobando != null && perdioConexion) {
                _avisoPagoMixto.value = "Se perdió la conexión antes de registrar el pago."
            }
            return false
        }
        return true
    }

    internal fun finalizarUltimoPago(pago: UltimoPagoDeMesa) {
        if (ultimoPagoDeMesa !== pago) return
        val confirmacion = confirmacionDeMesa ?: return
        if (!confirmacionDeMesaVigente(pago, confirmacion)) return
        val terminalId = confirmacion.terminalId
        if (terminalId != null && !terminalDeLaMesaDisponible(terminalId, onlineTerminals.value)) return
        val caja = maquina?.takeIf { it.revisarSinMaquina }
        val estado = PaymentFlowState.Processing(
            pago.montoCents, efectivoEnVuelo = terminalId == null, ultimoPagoDeMesa = pago,
        )
        confirmacion.comprobandoPago = estado
        isProcessingPayment = true
        _avisoPagoMixto.value = null
        _state.value = estado
        viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            if (terminalId != null) {
                val lista = terminalPaymentService.fetchOnlineTerminals()
                currentCoroutineContext().ensureActive()
                if (!confirmacionDeMesaVigente(pago, confirmacion)) return@launch
                when (lista) {
                    is TerminalListResult.Error -> {
                        devolverUltimoPago(pago, confirmacion,
                            "No se pudo comprobar la conexión de la terminal. Toca Finalizar cobro para reintentar.",
                        )
                        return@launch
                    }
                    is TerminalListResult.Success -> publicarTerminales(lista.terminals)
                }
            }
            if (caja != null) {
                val bloqueada = try {
                    caja.ventaBloqueadaEnDisco()
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    Log.w("PaymentFlow", "No se pudo revisar la máquina antes de finalizar", e)
                    null
                }
                if (!confirmacionDeMesaVigente(pago, confirmacion)) return@launch
                if (bloqueada != false) {
                    val aviso = if (bloqueada == true) {
                        com.avoqado.pos.maquina.TEXTO_VENTA_EN_DUDA
                    } else {
                        "No se pudo revisar la máquina. Toca Finalizar cobro para reintentar."
                    }
                    devolverUltimoPago(pago, confirmacion, aviso)
                    return@launch
                }
            }

            if (terminalId != null && !terminalDeLaMesaDisponible(terminalId, onlineTerminals.value)) {
                devolverUltimoPago(pago, confirmacion, "La terminal elegida se desconectó. Puedes cambiar la forma de pago.")
                return@launch
            }
            confirmacionDeMesa = null
            isProcessingPayment = false
            if (terminalId == null) {
                processCashPaymentRevisado(pago.recibidoCents ?: pago.montoCents, ultimoConfirmado = pago)
            } else {
                val pendiente = terminalPaymentService.pendienteDeLaVenta(confirmacion.foto.apertura.orderId)
                if (pendiente.isNullOrBlank()) pagarEnTerminalElegida(terminalId)
                else esperarCobroDeEstaOrden(pendiente, pago.montoCents, CardChargeDecision.UNDETERMINED_MESSAGE)
            }
        }
    }

    private fun devolverUltimoPago(pago: UltimoPagoDeMesa, confirmacion: ConfirmacionDeMesa, aviso: String) {
        confirmacion.comprobandoPago = null
        isProcessingPayment = false
        _avisoPagoMixto.value = aviso
        _state.value = PaymentFlowState.SelectingPaymentMethod(pago.montoCents, pago)
    }

    private fun releerPagoMixtoPorCambio(error: TerminalPaymentResult.Error): Boolean {
        if ((!error.cuentaCambio && !error.cuentaNoCobrable) || aperturaMixta == null ||
            estadoDeLaCuenta.value?.esRepartible() != true) return false
        _avisoPagoMixto.value = error.remainingCents?.let { "La cuenta cambió: ahora faltan ${formatMoneyFromCents(it)}" }
            ?: error.message
        val motivo = when {
            error.cuentaInexistente -> LecturaMixta.INEXISTENTE
            error.cuentaNoCobrable -> LecturaMixta.CUENTA_NO_COBRABLE
            else -> LecturaMixta.SALDO_CAMBIO
        }
        pedirLecturaDelPagoMixto(motivo)
        return true
    }

    private fun solicitudAprobadaDeLaCuenta(apertura: AperturaMixta): String? =
        terminalPaymentService.pendienteDeLaVenta(apertura.orderId)?.takeIf(terminalPaymentService::yaCobrado)

    private fun pagoVerificadoDeSolicitud(estado: ChargeStatusProbe.Known?): String? {
        if (estado == null) return null
        val desenlace = CardChargeDecision.decide(estado, isFinalAttempt = true) as? ProbeDecision.Resolved
        return (desenlace?.outcome as? CardChargeOutcome.Charged)?.paymentId?.takeIf { it.isNotBlank() }
    }

    private fun cerrarParteCobrada(exito: PaymentFlowState.Success, completion: PaymentCompletion): kotlinx.coroutines.Job? {
        isProcessingPayment = false
        paymentIdempotencyKey = null
        // Sólo un resultado que ya comprometió dinero termina la propiedad del apartado.
        val cierre = alCobrarLaVenta(exito)
        terminarPermiso(cobrado = true, subida = !exito.isQueued, conAbono = completion.remainingBalanceCents > 0)
        return cierre
    }

    private fun capturarParteMixta(orderId: String?, venueId: String): IntentoDeParteMixta? {
        val apertura = aperturaMixta?.takeIf { it.orderId == orderId && it.venueId == venueId } ?: return null
        val cuenta = estadoDeLaCuenta.value?.takeIf { it.esRepartible() } ?: return null
        val ultimo = (_state.value as? PaymentFlowState.Processing)?.ultimoPagoDeMesa
        val preparado = preparacionDeMesa.value.intento?.takeIf { registroEnEstaMesa }
        return IntentoDeParteMixta(apertura, paymentGeneration, contextoDeLaMesaDelCobro, cuenta, ultimo, preparado)
    }

    /** hz:14c40593:D4 (A10): lo que debía la cuenta y su versión, de la misma lectura: la que hizo «Cobrar» o, sin ella, la de la mesa. */
    private fun loQueVio(intento: IntentoDeParteMixta?, mesa: com.avoqado.pos.tables.data.TableSession.Active?, orderId: String?) =
        intento?.cuenta?.let { com.avoqado.pos.payment.data.LoQueVio(it.faltaCents, it.version) }
            ?: mesa?.takeIf { it.orderId == orderId && it.totalCents >= 0 }?.let { com.avoqado.pos.payment.data.LoQueVio(it.totalCents, it.versionVista) }

    private fun IntentoDeParteMixta.sigueVigente() = sigueLaAperturaMixta(apertura, generacion, contexto)

    /**
     * hz:14c40593:D11 (visto en la D3): ya cobrada, la mesa puede ya no estar activa: con la cuenta pagada, `TableSyncCoordinator` la da por terminada
     * con la misma confirmación de la cola que esta pantalla espera. Otra mesa abierta sí la detiene.
     */
    private fun IntentoDeParteMixta.sigueTrasCobrar() = sigueLaAperturaMixta(apertura, generacion, contexto, yaCobrada = true)

    private fun publicarParteMixta(
        exito: PaymentFlowState.Success,
        propinaCents: Int,
        intento: IntentoDeParteMixta?,
        etiqueta: String? = null,
        efectivoRecibidoCents: Int? = null,
        tarjeta: TerminalPaymentResult.Success? = null,
        saldoDelPost: Int? = null,
        propinaRegistradaCents: Int? = null,
        enOtraCuenta: String? = null,
    ): Boolean {
        if (intento == null) {
            // Auditoría r4 #2 (hz:14c40593:D13): sin la cuenta leída, el cobro no pasa por la preparación, y la propina que llevaba seguía guardada
            // para el siguiente. No usa [quitarPropina]: el ticket de este cobro todavía la lee de [currentTipCents].
            preparacionDeMesa.value.takeIf { propinaCents > 0 && it.propinaPendienteCents > 0 }
                ?.let { guardarPreparacion(it.copy(propinaPendienteCents = 0)) }
            return false
        }
        if (intento.generacion != paymentGeneration || aperturaMixta !== intento.apertura || parteCobradaMixta != null) {
            return true
        }
        val antes = intento.cuenta
        val baseCobrada = if (antes.pagos.any { it.paymentId == exito.paymentId }) 0
        else (exito.saleCents - propinaCents).coerceAtLeast(0)
        val respaldo = construirCompletion(exito.colaDelCobro).copy(
            remainingBalanceCents = saldoDelPost ?: (antes.faltaCents - baseCobrada).coerceAtLeast(0),
            saldoDelServidor = saldoDelPost != null,
            // El POST confirmó el pago. La mesa y el recibo todavía esperan el desglose fresco.
            saldoConfirmado = false,
        )
        val cierre = cerrarParteCobrada(exito, respaldo)
        if (!intento.sigueTrasCobrar()) return true

        // Conservar la forma de esta parte antes de que la nueva apertura limpie el tender.
        abrirCajonSiCorresponde(exito.method, exito.totalAmount)
        // Codex v5 r3 (dirección «un solo aviso»): el cambio se anota cuando se abre el cajón —con red o en cola— y sólo
        // «Listo» lo quita. Ninguna relectura del SERVIDOR lo agrega ni lo borra, así no se pide dos veces ni se pierde.
        if (efectivoRecibidoCents != null) {
            // Sin id del SERVIDOR (efectivo en cola), una llave única en toda la app: otra pantalla no puede pisar un aviso pendiente.
            val clave = exito.paymentId?.takeIf { it.isNotBlank() } ?: "cajon-${java.util.UUID.randomUUID()}"
            anotarCambioDeMesa(intento.apertura, clave, exito.changeAmount, efectivoRecibidoCents)
        }
        val efectivo = efectivoRecibidoCents?.let { EfectivoDeAbonoConfirmado(it, exito.roundingCents) }
        val ultimos4 = tarjeta?.cardLastFour?.takeIf { it.length == 4 && it.all { digito -> digito in '0'..'9' } }
        exito.paymentId?.takeIf { it.isNotBlank() }?.let { pago ->
            val etiquetaDelPago = etiqueta ?: ultimos4?.let { "Tarjeta ····$it" }
            if (etiquetaDelPago != null) etiquetasDeAbonosLocales[pago] = etiquetaDelPago
            if (efectivo != null) efectivoDePartes[pago] = efectivo
            if (tarjeta != null) guardarComprobanteDeTarjeta(pago, tarjeta, ultimos4, exito, intento)
        }
        val ultimoPagoRegistrado = intento.ultimoPagoDeMesa?.takeUnless { exito.isQueued }?.let { preparado ->
            UltimoPagoDeMesa(
                montoCents = exito.totalAmount,
                etiqueta = preparado.etiqueta,
                nombreTerminal = preparado.nombreTerminal,
                recibidoCents = efectivoRecibidoCents,
                cambioCents = exito.changeAmount.takeIf { efectivoRecibidoCents != null },
                redondeoCents = exito.roundingCents,
                propinaRegistradaCents = propinaRegistradaCents,
                urlDelReciboDelPago = com.avoqado.pos.core.data.network.resolveReceiptUrl(exito.receiptUrl, exito.receiptAccessKey),
            )
        }
        parteCobradaMixta = ParteCobradaMixta(intento, exito, respaldo, cierre, ultimoPagoRegistrado, enOtraCuenta, efectivo)
        if (exito.isQueued) {
            if (intento.preparado != null) registroEnEstaMesa = false
            val espera = LeyendoLaCuenta(Paso.EN_COLA, exito.changeAmount)
            _state.value = espera
            observarLaParteEnCola(espera)
        } else {
            leerSaldoDeLaParteCobrada()
        }
        return true
    }

    private fun observarLaParteEnCola(espera: LeyendoLaCuenta) {
        val parte = parteCobradaMixta ?: return
        val cola = parte.exito.colaDelCobro ?: return
        val sesion = secureStorage.generacion
        fun sigueEnCola(): Boolean = _state.value === espera && parteCobradaMixta === parte &&
            parte.intento.sigueTrasCobrar() && secureStorage.generacion == sesion

        viewModelScope.launch {
            val desenlace = merge(
                sincronizacionDe(cola).filter {
                    it == SincronizacionDelCobro.SINCRONIZADA || it == SincronizacionDelCobro.RECHAZADA
                },
                state.filter { it !== espera }.map { SincronizacionDelCobro.NINGUNA },
            ).firstOrNull()
            if (!sigueEnCola()) return@launch

            when (desenlace) {
                SincronizacionDelCobro.SINCRONIZADA -> {
                    // Sólo la cola puede relacionar su llave con el id del pago. El GET puede traer pagos de otras cajas.
                    val pago = pagoDelServidorDe(cola)
                    if (!sigueEnCola()) return@launch
                    lastPaymentId = pago
                    // El efectivo de una mesa sube por la cola de mesas, donde [conDatosLocales] no busca: sin esto el recibo no traía el cambio.
                    if (pago != null && parte.efectivo != null) efectivoDePartes[pago] = parte.efectivo
                    parteCobradaMixta = parte.copy(
                        exito = parte.exito.copy(
                            paymentId = pago,
                            isQueued = false,
                            colaDelCobro = null,
                            changeAmount = 0,
                            roundingCents = 0,
                        ),
                        respaldo = parte.respaldo.copy(parteEnCola = null, colaDelCobro = null),
                    )
                    leerSaldoDeLaParteCobrada("Cobro sincronizado. Falta confirmar el saldo de la mesa.")
                }
                SincronizacionDelCobro.RECHAZADA ->
                    _state.value = espera.copy(aviso = "No se pudo sincronizar este cobro. Revísalo en Pendientes.")
                else -> Unit
            }
        }
    }

    private fun guardarComprobanteDeTarjeta(
        pago: String,
        tarjeta: TerminalPaymentResult.Success,
        ultimos4: String?,
        exito: PaymentFlowState.Success,
        intento: IntentoDeParteMixta,
    ) {
        val envio = envioMixtoEnCurso?.takeIf { it.parte === intento } ?: return
        val recibo = buildReceiptSnapshot(PaymentMethod.CARD, successState = exito)?.copy(
            paymentMethod = "Tarjeta",
            cardLastFour = ultimos4,
            cardBrand = tarjeta.cardBrand,
            transactionId = pago,
            receiptUrl = com.avoqado.pos.core.data.network.resolveReceiptUrl(tarjeta.receiptUrl, tarjeta.receiptAccessKey),
        ) ?: return
        _comprobantesDeTarjeta.value += pago to ComprobanteDeTarjeta(
            pago, envio.terminalId, recibo, ultimos4.orEmpty(), tarjeta.receiptAccessKey,
        )
    }

    private fun leerSaldoDeLaParteCobrada(avisoDeCola: String? = null) {
        val parte = parteCobradaMixta ?: return
        val leyendo = LeyendoLaCuenta(
            cambioCents = parte.exito.changeAmount,
            aviso = avisoDeCola,
            ultimoPagoDeMesa = parte.ultimoPagoRegistrado,
        )
        val sesion = secureStorage.generacion
        fun sigueLaLectura(): Boolean = _state.value === leyendo && parteCobradaMixta === parte &&
            parte.intento.sigueTrasCobrar() && secureStorage.generacion == sesion
        _state.value = leyendo
        viewModelScope.launch {
            parte.cierreDeReserva?.join()
            if (!sigueLaLectura()) return@launch
            val detalle = kotlinx.coroutines.withTimeoutOrNull(5_000) {
                tableServiceRepository?.leerDetalleDeCuenta(parte.intento.apertura.venueId, parte.intento.apertura.orderId)
            }
            if (!sigueLaLectura()) return@launch
            val cuenta = detalle?.comoEstadoDeLaCuenta()?.conLoRechazado(parte.intento.apertura.venueId)?.conDatosLocales(parte.intento.apertura)
            if (!sigueLaLectura()) return@launch
            if (detalle == null || cuenta == null) {
                _state.value = leyendo.copy(paso = Paso.REINTENTAR)
                return@launch
            }
            _estadoDeLaCuenta.value = cuenta
            if (cuenta.cierre != null || !cuenta.admitePagoMixto) {
                // hz:14c40593:D4 (A12): esta parte ya se registró. Si subió por la cola no trae [enOtraCuenta], pero si la cuenta se juntó entró a
                // donde quedaron sus productos, y la lectura ya dice cuál es.
                val dondeQuedo = parte.enOtraCuenta ?: detalle.juntadaCon
                    ?.takeIf { cuenta.cierre == CierreDeLaCuenta.JUNTADA }?.let { com.avoqado.pos.tables.domain.cobroQuedoEn(it.orderNumber) }
                _state.value = leyendo.copy(paso = Paso.CERRADA, aviso = dondeQuedo ?: cuenta.motivoParaNoCobrar(), ultimoPagoDeMesa = null)
                return@launch
            }
            val intentoPreparado = parte.intento.preparado
            if (intentoPreparado != null && !asentarPreparado(intentoPreparado, cuenta, parte.exito.paymentId)) {
                registroEnEstaMesa = false
                recuperarPreparacionDeMesa = true
                if (!cuenta.pagada) {
                    _state.value = leyendo.copy(paso = Paso.REINTENTAR, aviso = "Pago registrado. Falta confirmar esta forma de pago.")
                    return@launch
                }
                // Si el servidor ya cerró la mesa, el recibo completo es comprobable aun sin asociar la fila local.
            }
            val falta = if (cuenta.pagada) 0 else cuenta.faltaCents
            // Codex v5 r5 (parada): el aviso no se corrige con la relectura; corregir una instrucción que el cajero quizá ya siguió
            // crea dobles entregas. El cruce raro (otra caja cobra en el mismo segundo + respuesta perdida) queda en el pizarrón.
            val confirmada = parte.respaldo.copy(remainingBalanceCents = falta, saldoDelServidor = true, saldoConfirmado = true)
            completionMixta = confirmada
            ponerAlDiaLaCopia(confirmada, encolado = false, venue = parte.intento.apertura.venueId)
            if (falta == 0) {
                val pagoDeCola = parte.exito.paymentId?.takeIf { avisoDeCola != null }
                    ?.let { id -> cuenta.pagos.firstOrNull { it.paymentId == id } }
                val exito = pagoDeCola?.let { pago ->
                    parte.exito.copy(
                        totalAmount = pago.montoCents + pago.redondeoCents,
                        changeAmount = pago.cambioCents ?: 0,
                        roundingCents = pago.redondeoCents,
                    )
                } ?: parte.exito
                _state.value = exito
                val pagos = listOfNotNull(cuenta.anticipoEnElTicket()) + cuenta.pagos.map { pago ->
                    val tarjeta = _comprobantesDeTarjeta.value[pago.paymentId]
                    PagoDelTicket(
                        etiqueta = if (tarjeta != null) "Tarjeta" else pago.etiqueta,
                        montoCents = pago.montoCents,
                        recibidoCents = pago.recibidoCents,
                        cambioCents = pago.cambioCents,
                        ultimos4 = tarjeta?.ultimos4,
                        redondeoCents = pago.redondeoCents,
                    )
                }
                val recibo = buildReceiptSnapshot(exito.method, exito.changeAmount)
                    ?.conDatosDeLaMesa(detalle, cuenta, pagos)
                autoPrintAfterPayment(exito.method, exito.changeAmount, cajonYaAbierto = true, reciboDeMesa = recibo)
            } else {
                val aviso = if (parte.exito.cobroTrasCancelar) "El cobro sí se realizó" else null
                _state.value = leyendo.copy(paso = Paso.CONTINUAR, aviso = aviso, ultimoPagoDeMesa = null)
            }
        }
    }

    fun salirDeLaLecturaMixta() {
        val lectura = _state.value as? LeyendoLaCuenta ?: return
        if (lectura.paso == Paso.CONTINUAR || lectura.paso == Paso.LEYENDO && lectura.esperaReciboDeMesa) return
        parteCobradaMixta?.let { parte ->
            completionAlSalirMixto = parte.respaldo
            ponerAlDiaLaCopia(parte.respaldo, parte.exito.isQueued, parte.intento.apertura.venueId)
        }
        parteCobradaMixta = null
        paymentGeneration++
        isProcessingPayment = false
        salirDelFlujo()
    }

    fun volverAMetodosTrasRechazoMixto() {
        val error = _state.value as? PaymentFlowState.Error ?: return
        if (!error.volverAMetodosMixtos) return
        val cuenta = estadoDeLaCuenta.value?.takeIf { it.esRepartible() } ?: return
        isProcessingPayment = false
        ultimoIntento = null
        limpiarMontoDeParte()
        selectedMethod = null
        val motivoPersistente = error.message.takeIf { error.rechazoDefinitivoUltimoPago }
        _avisoPagoMixto.value = error.message.takeUnless { motivoPersistente != null }
        _state.value = PaymentFlowState.SelectingPaymentMethod(
            cuenta.faltaCents + currentTipCents,
            rechazoDefinitivoUltimoPago = motivoPersistente,
        )
    }

    internal fun reconocerRechazoDefinitivoDelUltimoPago(fase: PaymentFlowState.SelectingPaymentMethod) {
        if (_state.value !== fase || fase.rechazoDefinitivoUltimoPago == null) return
        _state.value = fase.copy(rechazoDefinitivoUltimoPago = null)
    }

    private fun esRechazoDefinitivoDelUltimoPago(error: TerminalPaymentResult.Error, intento: IntentoDeParteMixta?): Boolean =
        intento?.ultimoPagoDeMesa != null && error.requestId != null && !error.noSeCreo && esRechazoMixto(error)

    /**
     * hz:3642d917:D2: lo que diga la terminal de una tarjeta preparada (rechazo, caja cerrada, ocupada, sin permiso) se queda con
     * «Entendido»: en un aviso de 2.6 s el cajero, que mira la terminal, nunca lo leía (Codex r3: elegir cuáles sí se quedaban
     * abría un caso nuevo en cada ronda). Sólo la cuenta que cambió va aparte: relee la mesa con su propio aviso. Al reconsultar o
     * reabrir sigue el aviso corto (el SERVIDOR no trae ahí el motivo de la terminal; límite escrito en la promesa).
     */
    private fun seQuedaElRechazo(error: TerminalPaymentResult.Error): Boolean = !error.cuentaCambio && !error.cuentaNoCobrable

    private fun esRechazoMixto(error: TerminalPaymentResult.Error): Boolean =
        error.bloqueador == null && !error.cuentaCambio && !error.cuentaNoCobrable && !error.sinCobroNiRechazo &&
            estadoDeLaCuenta.value?.esRepartible() == true

    /**
     * 🔴 Copia de los ajustes del cobro en curso, tomada al arrancarlo (`startPaymentFlow`). El poll, ON_RESUME y la
     * reconexión refrescan los ajustes en segundo plano: leídos vivos, un refresco a media venta cambiaba los pasos
     * o los porcentajes con el cliente ya frente a ellos. Un refresco sólo cuenta para el
     * SIGUIENTE cobro. Es local: sin red funciona igual.
     */
    private var flowSettings: TpvSettings? = null

    val settings: TpvSettings get() = flowSettings ?: tpvSettingsRepository.getCurrentSettings()

    private fun selectedStaffId(): String {
        return cartState?.selectedStaffId?.takeIf { it.isNotBlank() }
            ?: secureStorage.userId.orEmpty()
    }

    /**
     * @param customerId Cliente que el cajero ya eligió en el carrito. Viaja en
     *   `POST /orders` para que la venta quede ligada a él (historial, lealtad,
     *   facturación). Va como parámetro de ESTA función —y no en un setter
     *   aparte— porque aquí mismo se limpia el estado de la venta anterior: un
     *   setter externo se podía llamar antes y quedar borrado en silencio.
     * @param resumeOrderId 🔴 DINERO. La orden que esta venta ya tiene abierta
     *   porque una parte se cobró antes (split de MOSTRADOR, sin mesa). Va como
     *   parámetro por lo mismo que `customerId`: aquí se borra el estado de la
     *   venta anterior, así que un setter externo se perdería en silencio — y
     *   perderlo es exactamente el bug que esto cierra. Lo resuelve el carrito,
     *   que es el dueño de la venta (`CartViewModel.resolvePendingSplitOrderForCharge`).
     * @param origen Quién abrió el cobro ([com.avoqado.pos.payment.domain.OrigenDelCobro]). Con `PEDIDO_EN_LINEA` una mesa
     *   en PAYING no reemplaza a [resumeOrderId]. Default `NORMAL`: todo cobro de hoy queda igual.
     */
    private var ventaVivaDeSaldo: (() -> CartState)? = null
    private var fotoDeSaldo: (() -> com.avoqado.pos.giftcards.domain.FotoDeLaVenta)? = null
    private var vaciarDeSaldo: (() -> Unit)? = null
    private var restaurarDeSaldo: ((com.avoqado.pos.giftcards.domain.FotoDeLaVenta) -> CartState?)? = null
    private var desdeCuentasDeSaldo = false
    private var alRestaurarSnapshotDeSaldo: (CartState) -> Unit = {}
    private var ultimoCobroConSaldo: CobroConSaldo? = null
    /**
     * hz:a5bfa5e4:D6 (plan B): el último cobro con saldo de este cobro fue un ABONO (falta algo). Sin ticket ni comanda: la pantalla
     * pasa directo a la cuenta para cobrar lo que falta, y los dos salen cuando quede pagada.
     */
    var cobroParcialConSaldo: CobroConSaldo? = null
        private set
    private var cuentaNacidaDeSaldo: com.avoqado.pos.giftcards.data.CuentaNacidaDeSaldo? = null
    val cuentaDelResultadoDeSaldo: String? get() = ultimoCobroConSaldo?.orderId
    val llaveDeLaSolicitudDeSaldo: String? get() = llaveDelSaldo
    /** D2: el saldo frenó por el descuento del cliente; el carrito relee su aviso (ofrece «Pedir autorización»). */
    private var alFrenarPorDescuentoDelCliente: () -> Unit = {}
    fun configurarSaldo(ventaViva: () -> CartState, foto: (() -> com.avoqado.pos.giftcards.domain.FotoDeLaVenta)? = null,
        vaciar: (() -> Unit)? = null, restaurar: ((com.avoqado.pos.giftcards.domain.FotoDeLaVenta) -> CartState?)? = null, desdeCuentas: Boolean = false,
        alRestaurarSnapshot: (CartState) -> Unit = {}, alFrenarPorDescuento: () -> Unit = {}) {
        ventaVivaDeSaldo = ventaViva; fotoDeSaldo = foto; vaciarDeSaldo = vaciar; restaurarDeSaldo = restaurar; desdeCuentasDeSaldo = desdeCuentas
        alRestaurarSnapshotDeSaldo = alRestaurarSnapshot; alFrenarPorDescuentoDelCliente = alFrenarPorDescuento
    }
    private var desvincularRecuperacionDeFoto: (() -> Unit)? = null
    private var otrosDuenosPermitenCobrar: () -> Boolean = { true }
    private var restaurandoFotoDeEsteCobro = false
    private var aperturaInvalidadaPorFoto = false

    fun vincularRecuperacionDeFoto(registrar: ((() -> Boolean, () -> Boolean, () -> Unit) -> Pair<() -> Unit, () -> Boolean>)?) {
        desvincularRecuperacionDeFoto?.invoke()
        val dueno = java.lang.ref.WeakReference(this)
        val vinculo = registrar?.invoke({ dueno.get()?.puedeSoltarLaFoto() ?: true },
            { dueno.get()?.puedeEmpezarOtroCobro() ?: true }, { dueno.get()?.invalidarPorFotoRecuperada() })
        desvincularRecuperacionDeFoto = vinculo?.first
        otrosDuenosPermitenCobrar = vinculo?.second ?: { true }
    }

    // Los apartados de efectivo de esta venta cuentan como dinero en curso: si se soltaran, se darían por cobrados (D2 v7).
    private fun dineroEnCurso(): Boolean = isProcessingPayment || cobrandoSaldo || saldoEnVuelo.value ||
        apartadosDeEstaVenta.isNotEmpty() || porDescartar.isNotEmpty() || descartandoApartados || undeterminedRequestId != null

    private fun esDuenoLocalDeFotoT1(): Boolean = viewModelScope.isActive && venueDelSaldo == secureStorage.venueId &&
        createdOrderId == null && cartState?.let(::hasProductItems) == true

    // Tener orden permite recuperar otra foto, pero no iniciar otro cobro sobre los mismos artículos.
    private fun puedeSoltarLaFoto(): Boolean = restaurandoFotoDeEsteCobro || !esDuenoLocalDeFotoT1() || !dineroEnCurso()

    private fun puedeEmpezarOtroCobro(): Boolean = !viewModelScope.isActive || venueDelSaldo != secureStorage.venueId ||
        cartState?.identidadDeVenta != ventaVivaDeSaldo?.invoke()?.identidadDeVenta || !dineroEnCurso()

    private fun invalidarPorFotoRecuperada() {
        if (restaurandoFotoDeEsteCobro || !esDuenoLocalDeFotoT1()) return
        paymentGeneration++
        aperturaEnCurso = null; aperturaInvalidadaPorFoto = true; completionConsumed = true
        cartState = null; createdOrderId = null; createdOrderNumber = null; paymentIdempotencyKey = null
        llaveDelSaldo = null
        _state.value = PaymentFlowState.Error(TextosDeTarjetas.NO_SE_PUDO_RECUPERAR, PaymentErrorSource.SERVER)
    }

    private var regresoDeSaldo: Triple<String, String, String>? = null
    private var regresandoSaldo = false
    private var mesaDelRegreso: Pair<com.avoqado.pos.tables.data.TableSession.Active, Long>? = null
    /** Permisos 4e-2 (hz:1c2e2347:D7): con `giftCards:redeem` el regreso va sin PIN y sin tope: no espera a que la cuenta se relea. */
    val puedeRegresarSinPin: Boolean get() = rolesDeSaldo?.canRedeemGiftCards == true
    /** Permisos 4e-2: el interruptor del PIN del gerente como estado: si lo prenden o apagan con la cuenta abierta, la pantalla cambia. */
    val pinDeGerentePrendido: StateFlow<Boolean> get() = tpvSettingsRepository.managerPinOverrideEnabled
    /** Permisos 4e-2: el PIN del gerente atado a ESTA cuenta, a su tope y a quien lo pidió, como el de «Cancelar cuenta». */
    private val pinDelRegreso = com.avoqado.pos.core.domain.pinAtado(managerOverrideCoordinator, tpvSettingsRepository, secureStorage,
        connectivityMonitor)
    /**
     * Permisos 4e-2 (hz:1c2e2347:D7): con el permiso, como siempre. Sin él, sólo con el PIN del gerente prendido y el saldo en tarjetas
     * que dio el SERVIDOR ([saldoCents]): es el tope que el gerente autoriza. Un SERVIDOR viejo no lo manda y entonces no se ofrece.
     */
    fun ofreceRegresarSaldo(cobrosConSaldo: Int, pagada: Boolean, saldoCents: Long? = null): Boolean =
        cobrosConSaldo > 0 && !pagada &&
            (puedeRegresarSinPin || pinDelRegreso.prendido() && (saldoCents ?: 0) > 0)
    /** El tope sólo decide si se ofrece: el que cuenta es el que trae la pantalla al tocar ([regresarSaldoYCancelar]). */
    fun prepararRegresoDeSaldo(orderId: String, cobrosConSaldo: Int, pagada: Boolean, saldoCents: Long? = null): Boolean {
        if (regresandoSaldo || orderId.isBlank() || !ofreceRegresarSaldo(cobrosConSaldo, pagada, saldoCents)) return false
        val venue = secureStorage.venueId ?: return false
        regresoDeSaldo = Triple(venue, orderId, java.util.UUID.randomUUID().toString())
        mesaDelRegreso = tableSession.current()?.takeIf { it.orderId == orderId }?.let { it to tableSession.contextoActual() }
        _cancelFailure.value = null
        return true
    }
    /** La mesa del diálogo sigue siendo la misma (misma cuenta, mismo contexto) o el diálogo no es de una mesa. */
    private fun mesaDelRegresoSigue(): Boolean = mesaDelRegreso?.let { (original, epoch) ->
        val actual = tableSession.current()
        tableSession.contextoActual() == epoch && actual?.tableId == original.tableId && actual.orderId == original.orderId
    } ?: true
    /**
     * [saldoCents]: el saldo en tarjetas más nuevo que tiene la pantalla al tocar; sin el permiso es el tope del PIN (llave y texto
     * salen de él). [releer]: si el SERVIDOR dice que la autorización ya no sirve (el saldo cambió), la pantalla vuelve a leer la cuenta
     * antes de dejar tocar otra vez.
     */
    suspend fun regresarSaldoYCancelar(saldoCents: Long? = null, releer: suspend () -> Unit = {}): Boolean {
        val (venue, orderId, key) = regresoDeSaldo ?: return false
        if (regresandoSaldo || secureStorage.venueId != venue) return false
        val puede = puedeRegresarSinPin
        val tope = saldoCents?.takeIf { it > 0 }
        if (!puede && tope == null) return false
        if (!mesaDelRegresoSigue()) return false
        if (connectivityMonitor?.isConnected?.value != true || connectivityMonitor.isServerReachable.value != true) {
            _cancelFailure.value = TextosDeTarjetas.SIN_RED; return false
        }
        if (cobroConSaldo?.cuentaTrabada(orderId) == true) { _cancelFailure.value = TextosDeTarjetas.COMPROBANDO_COBRO; return false }
        regresandoSaldo = true
        return try {
            // Permisos 4e-2 (hz:1c2e2347:D7): con el permiso y un SERVIDOR viejo (sin tope) va como siempre, sin PIN.
            val llave = tope?.let { com.avoqado.pos.core.domain.LlavesDeCuenta.regresarSaldo(orderId, it) }
            val sello = pinDelRegreso.sello()
            val token = if (tope == null || llave == null) null else when (val envio = pinDelRegreso.autorizar(llave, "giftCards:redeem",
                puede, com.avoqado.pos.core.domain.LlavesDeCuenta.textoDeRegreso(tope))) {
                com.avoqado.pos.core.domain.PinAtado.Envio.SinPin -> null
                is com.avoqado.pos.core.domain.PinAtado.Envio.ConPin -> envio.token
                com.avoqado.pos.core.domain.PinAtado.Envio.SinRed -> {
                    _cancelFailure.value = com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea.PIN_SIN_RED
                    return false
                }
                com.avoqado.pos.core.domain.PinAtado.Envio.NoMandar -> return false
            }
            // Mientras el gerente tecleaba pudo cambiar la mesa o la sucursal: lo autorizado era para la de antes.
            if (!mesaDelRegresoSigue() || secureStorage.venueId != venue) return false
            val r = tarjetasRepository?.regresarSaldoYCancelar(venue, orderId, key, token, tope.takeIf { token != null },
                sello.takeIf { token != null })
            // Entró o salió alguien con la petición en camino: su respuesta no se pinta y sus PIN se tiran.
            if (token != null && pinDelRegreso.sello() != sello) { pinDelRegreso.olvidarTodo(); return false }
            // Una respuesta definitiva gasta el PIN; sin respuesta se queda para el siguiente toque de la misma persona.
            // Codex código 4e-2 r1 #2: el 429 propio del SERVIDOR frena antes de gastar el PIN: se conserva para el siguiente toque.
            if (llave != null && (r is Respuesta.Ok || r is Respuesta.Rechazo && r.fallo.http != 429)) pinDelRegreso.olvidar(llave)
            when (r) {
                is Respuesta.Ok -> { regresoDeSaldo = null; secureStorage.venueId == venue }
                is Respuesta.Rechazo -> {
                    _cancelFailure.value = when {
                        r.fallo.http == 404 -> TextosDeTarjetas.CUENTA_NO_ENCONTRADA
                        else -> com.avoqado.pos.giftcards.data.CobroConSaldoCoordinator.texto(r.fallo)
                    }
                    if (r.fallo.code == "AUTORIZACION_NO_SIRVE") releer()
                    false
                }
                else -> { _cancelFailure.value = TextosDeTarjetas.REGRESO_SIN_CONFIRMAR; false }
            }
        } finally { regresandoSaldo = false }
    }

    private var venueDelSaldo: String? = null
    private var cobrandoSaldo = false
    private var llaveDelSaldo: String? = null
    private var volverAIntentarSaldoEn = 0L
    private val resultadoDeSaldo = MutableStateFlow<DesenlaceDeCobro?>(null)
    val desenlaceDeSaldo = resultadoDeSaldo.asStateFlow()
    fun descartarAvisoAlIdentificar() {
        // Una hoja que se abre de nuevo no hereda el aviso del intento anterior (ni el saldo del 409, que no dice de qué
        // tarjeta es). Lo que sigue en duda (Incierto, Reintentable) se queda.
        // Codex r1 #1: un rechazo sobre una cuenta que ya existe decide a dónde lleva la X (`cuentaParaContinuarConSaldo`): ése se queda.
        val previo = resultadoDeSaldo.value
        if (previo is DesenlaceDeCobro.SaldoInsuficiente || previo is DesenlaceDeCobro.NoSalio ||
            previo is DesenlaceDeCobro.Rechazado && cuentaParaContinuarConSaldo == null) {
            resultadoDeSaldo.value = null
        }
    }
    private val saldoEnVuelo = MutableStateFlow(false)
    val procesandoSaldo = saldoEnVuelo.asStateFlow()
    private val filaDeSaldo = MutableStateFlow(ConductaDeTarjeta(FilaDeLaCaja.T12,false,false,null))
    val conductaDelSaldo = filaDeSaldo.asStateFlow()
    val conexionDelSaldo: StateFlow<Boolean> = connectivityMonitor?.isConnected ?: MutableStateFlow(false)
    val servidorDelSaldo: StateFlow<Boolean> = connectivityMonitor?.isServerReachable ?: MutableStateFlow(false)
    init {
        viewModelScope.launch {
            combine(conexionDelSaldo, servidorDelSaldo,
                tarjetasRepository?.cambiosDeAjustes ?: MutableStateFlow<Map<String, EstadoDeAjustes>>(emptyMap())) { _, _, _ -> Unit }
                .collect { actualizarFilaDeSaldo() }
        }
        // D68 #12: al volver la red con la pantalla de «¿cómo paga?» a la vista, se vuelve a preguntar por las terminales (en
        // segundo plano, como al arrancar): lo que se supo antes de cortarse ya puede no ser cierto.
        viewModelScope.launch {
            var antes: Boolean? = null
            combine(conexionDelSaldo, servidorDelSaldo) { conectado, servidor -> conectado && servidor }.collect { enLinea ->
                val volvio = antes == false && enLinea
                antes = enLinea
                if (!enLinea) {
                    ultimoPagoDeMesa?.takeIf { confirmacionDeMesa?.terminalId != null }?.let(::cambiarUltimoPago)
                    interrumpirRecepcionParcialSinRed()
                }
                val fase = _state.value
                val eligiendo = fase is PaymentFlowState.SelectingPaymentMethod || fase is PaymentFlowState.CollectingTip
                if (enLinea && (eligiendo || fase is PaymentFlowState.CollectingCashAmount ||
                        fase is PaymentFlowState.SelectingTerminal)
                ) aplazarCobroHastaLeerLaMesa()
                if (volvio && eligiendo && _terminalAvailability.value != TerminalAvailability.CHECKING) probeTerminalAvailability()
            }
        }
        // El «Sin conexión» de un intento fallido deja de ser cierto al volver la red. Un rechazo del servidor se queda.
        viewModelScope.launch {
            combine(conexionDelSaldo, servidorDelSaldo) { conectado, servidor -> conectado && servidor }.collect { enLinea ->
                if (enLinea && _cancelFailure.value in setOf(TextosDeTarjetas.SIN_RED,
                        com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea.PIN_SIN_RED)) _cancelFailure.value = null
            }
        }
    }
    private fun ajustesParaSaldo(): EstadoDeAjustes = secureStorage.venueId?.let { secureStorage.leerAjustesDeTarjetas(it) }?.let {
        if (it == "null") EstadoDeAjustes.NoDisponible else runCatching { EstadoDeAjustes.Disponible(GiftCardsApi.parsearAjustes(it)) }.getOrNull()
    } ?: EstadoDeAjustes.Desconocido
    suspend fun conductaDeSaldo(): ConductaDeTarjeta {
        if (preparacionDeMesa.value.pagos.isNotEmpty() || preparacionDeMesa.value.intento != null) {
            return ConductaDeTarjeta(FilaDeLaCaja.T12, false, false, "Quita los pagos preparados antes de canjear una tarjeta de regalo.")
        }
        if (bloquearCobroMixto()) {
            val motivo = estadoDeLaCuenta.value?.motivoParaNoCobrar() ?: "Leyendo la cuenta…"
            return ConductaDeTarjeta(FilaDeLaCaja.T12, false, false, motivo)
        }
        // D12: sólo efectivo puro: el saldo de regalo no se ofrece, no se abre y no se cobra (abrir, cobrar y reintentar pasan por aquí).
        if (origenDelCobro.soloEfectivoPuro) return ConductaDeTarjeta(FilaDeLaCaja.T12,false,false,null)
        val cart = ventaVivaDeSaldo?.invoke() ?: cartState ?: return ConductaDeTarjeta(FilaDeLaCaja.T12,false,false,null)
        val id = createdOrderId
        val venue = secureStorage.venueId
        val pendiente = if (venue != null && id != null) try { cobrosLocalesDeSaldo?.hayPendiente(venue,id) ?: true }
            catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { true } else false
        // A1: un pedido de la bandeja ofrece saldo sólo si es folio; abierto sin el saldo del servidor, en gris (`conOrigen`).
        val fila = conOrigen(estadoDeLaVenta(ajustesParaSaldo(),
            connectivityMonitor?.isConnected?.value == true && connectivityMonitor.isServerReachable.value,
            rolesDeSaldo?.canRedeemGiftCards == true,cuentaDeTarjetas.value,
            cart.items.any { it.areaTicketId != null },cart.items.any { it.type is CartItemType.CreditPack },
            // D5 · B1: la mesa cobrada por la cola de mesas tampoco ofrece saldo (T3), con o sin red.
            id != null || cart.items.any { it.type is CartItemType.ProductItem },mesaDelCobro?.let { it.isProvisional || it.cobroSinRed } == true,
            cart.creacionIncierta != null,cart.vinoDeCarritoGuardado,cobroConSaldo?.cuentaTrabada(id) == true,
            mesaDelCobro != null,desdeCuentasDeSaldo,id != null,pendiente,
            rolesDeSaldo?.canReadGiftCards == true,rolesDeSaldo?.hasVenuePermission("orders:create") == true),
            origenDelCobro, cobroDeLaBandeja?.esFolio == true)
        return conductaDeSaldoDeLaMesa(fila, estadoDeLaCuenta.value)
    }

    internal fun conductaDeSaldoDeLaMesa(fila: ConductaDeTarjeta, cuenta: EstadoDeLaCuenta?): ConductaDeTarjeta =
        if (fila.visible && cuenta != null && cuenta.pagadoCents > 0) {
            fila.copy(habilitada = false, motivo = "La tarjeta de regalo no se combina con los abonos de esta mesa.")
        } else fila

    /** A1: el folio venció o lo canceló otra caja con la hoja abierta (400 de cuenta cancelada): el texto del folio, como el efectivo. */
    private fun conTextoDelFolio(r: DesenlaceDeCobro): DesenlaceDeCobro =
        if (r is DesenlaceDeCobro.Rechazado && r.codigo == CODIGO_CUENTA_CANCELADA) siLaCuentaSeCancelo?.invoke()?.let { r.copy(texto = it) } ?: r else r
    suspend fun abrirSaldoDesdeConsultar(tarjeta: TarjetaIdentificada, desde: Long, onAbrir: (TarjetaIdentificada) -> Unit): Boolean {
        if (aplazarCobroHastaLeerLaMesa()) return false
        val fila = conductaDeSaldo()
        filaDeSaldo.value = fila
        if (!fila.habilitada || !tarjeta.tarjeta.usable || venueDelSaldo != secureStorage.venueId) return false
        // D7 v18: [desde] es el número de antes del refresco; si la cajera tocó otra forma mientras tanto, la preselección no se abre.
        if (desde != generacionDeToques || isProcessingPayment || cerradoPorElTotal) return false
        toqueDeLaCajera()
        onAbrir(tarjeta)
        return true
    }
    suspend fun actualizarFilaDeSaldo(refrescar: Boolean = false) {
        val venue = secureStorage.venueId
        if (refrescar && venue != null && connectivityMonitor?.isConnected?.value == true && connectivityMonitor.isServerReachable.value)
            tarjetasRepository?.refrescarAjustes(venue)
        if (venue == secureStorage.venueId) filaDeSaldo.value = conductaDeSaldo()
    }
    suspend fun abrirHojaDeSaldo(): Boolean {
        if (aplazarCobroHastaLeerLaMesa()) return false
        // D7 v17 (r18 #3): «Tarjeta de regalo» es otra forma de pago, también en el mostrador (sin cobro mixto).
        if (isProcessingPayment || cerradoPorElTotal) return false
        toqueDeLaCajera()
        val mio = generacionDeToques
        val sigueElToque = aperturaMixta?.let { vigenciaDelToqueMixto() }
        if (sigueElToque != null && (_state.value !is PaymentFlowState.SelectingPaymentMethod || !sigueElToque())) return false
        actualizarFilaDeSaldo()
        return filaDeSaldo.value.habilitada && sigueElToque?.invoke() != false && mio == generacionDeToques && !cancelandoEstaVenta()
    }

    suspend fun cobrarConSaldo(
        identificada: TarjetaIdentificada,
        montoCents: Int,
        sigueLaHoja: (() -> Boolean)? = null,
    ): DesenlaceDeCobro {
        val sigueElToque = aperturaMixta?.let { vigenciaDelToqueMixto() }
        // D7 (r12 #5): la apertura también sin cobro mixto: un toque que esperó al disco no cobra en el cobro siguiente ni en el cerrado.
        val apertura = ventaEnCurso
        val mio = generacionDeToques // D7 v17: también sin cobro mixto, una salida lo anula
        fun puedeEnviar(): Boolean = mio == generacionDeToques && !otraVenta(apertura) && !cerradoPorElTotal && !cancelandoEstaVenta() &&
            sigueLaHoja?.invoke() != false &&
            (sigueElToque == null || _state.value is PaymentFlowState.SelectingPaymentMethod && sigueElToque())

        val sinEnviar = DesenlaceDeCobro.NoSalio(TextosDeTarjetas.NO_SE_PUDO_PREPARAR_EL_COBRO)
        if (!puedeEnviar() || aplazarCobroHastaLeerLaMesa()) return sinEnviar
        if (conMaquina()) return DesenlaceDeCobro.NoSalio(com.avoqado.pos.maquina.TEXTO_SOLO_MAQUINA_O_TARJETA).also { resultadoDeSaldo.value = it }
        // Codex código r2 H1: con la máquina apagada, la venta con su efectivo en duda tampoco se cobra con saldo.
        val bloqueadaPorMaquina = maquina?.takeIf { it.revisarSinMaquina }?.ventaBloqueadaEnDisco() == true
        if (!puedeEnviar()) return sinEnviar
        if (bloqueadaPorMaquina) {
            return DesenlaceDeCobro.NoSalio(com.avoqado.pos.maquina.TEXTO_VENTA_EN_DUDA).also { resultadoDeSaldo.value = it }
        }
        if (bloqueoDeEntregaDeSaldo()) return DesenlaceDeCobro.NoSalio(TextosDeTarjetas.NO_SE_PUDO_RECUPERAR).also { resultadoDeSaldo.value = it }
        // 🔴 hz:83064746:D5: también con saldo de una tarjeta de regalo.
        ventaPagadaConTarjetaEn()?.let { return DesenlaceDeCobro.NoSalio(com.avoqado.pos.pos.presentation.cart.textoVentaYaCobrada(it)).also { resultadoDeSaldo.value = it } }
        if (preparacionDeMesa.value.pagos.isNotEmpty() || preparacionDeMesa.value.intento != null) {
            return DesenlaceDeCobro.NoSalio("Quita los pagos preparados antes de canjear una tarjeta de regalo.")
                .also { resultadoDeSaldo.value = it }
        }
        if (!otrosDuenosPermitenCobrar()) return DesenlaceDeCobro.NoSalio(TextosDeTarjetas.COMPROBANDO_COBRO).also { resultadoDeSaldo.value = it }
        if (cobrandoSaldo || llaveDelSaldo != null) return resultadoDeSaldo.value ?: DesenlaceDeCobro.Incierto
        cobrandoSaldo = true; saldoEnVuelo.value = true
        val venue = venueDelSaldo
        val epoch = paymentGeneration
        val cajaDelSaldo = cajaDelAparatoDelCobro
        try {
            val fila = conductaDeSaldo()
            if (!puedeEnviar()) return sinEnviar
            if (!fila.habilitada || bloquearCobroMixto()) return DesenlaceDeCobro.NoSalio(fila.motivo ?: TextosDeTarjetas.NO_SE_PUDO_PREPARAR_EL_COBRO)
                .also { resultadoDeSaldo.value = it }
            // Fase 2 (hz:ca384958:D3): con un combo, sólo la deuda completa (un solo pago).
            if (unSoloPagoPorCombo() && montoCents != currentBaseAmount())
                return DesenlaceDeCobro.NoSalio(com.avoqado.pos.pos.data.model.COMBO_UN_SOLO_PAGO).also { resultadoDeSaldo.value = it }
            if (venue == null || venue != secureStorage.venueId || epoch != paymentGeneration)
                return DesenlaceDeCobro.NoSalio(TextosDeTarjetas.NO_SE_PUDO_PREPARAR_EL_COBRO).also {resultadoDeSaldo.value=it}
            val snapshot = cartState ?: return DesenlaceDeCobro.NoSalio(TextosDeTarjetas.NO_SE_PUDO_PREPARAR_EL_COBRO)
            if (ventaVivaDeSaldo?.invoke()?.let { it != snapshot } == true)
                return DesenlaceDeCobro.NoSalio(TextosDeTarjetas.NO_SE_PUDO_PREPARAR_EL_COBRO).also {resultadoDeSaldo.value=it}
            val monto = montoParaSaldo(identificada)
            if (!identificada.tarjeta.usable || montoCents <= 0 || montoCents > monto.montoCents)
                return DesenlaceDeCobro.NoSalio(TextosDeTarjetas.NO_SE_PUDO_PREPARAR_EL_COBRO).also {resultadoDeSaldo.value=it}
            val coordinator = cobroConSaldo ?: return DesenlaceDeCobro.NoSalio(TextosDeTarjetas.NO_SE_PUDO_PREPARAR_EL_COBRO)
            // hz:ddfcd1d0:D5 (Codex r6 #2): en una sucursal que no vende el saldo no cobra, ni una cuenta nueva ni la que ya existe (la
            // marca pudo llegar con la hoja abierta). El SERVIDOR también lo niega.
            secureStorage.avisoSinVentasDe(venue)?.takeIf { it.isNotBlank() }
                ?.let { aviso -> return DesenlaceDeCobro.NoSalio(textoDeSinVentas(aviso)).also { resultadoDeSaldo.value = it } }
            val anteriores = SolicitudesDeTarjeta.leer(secureStorage.giftCardRequestsJson).map {it.llave}.toSet()
            val resultado = conTextoDelFolio(if (fila.fila == FilaDeLaCaja.T1) {
                // 🔴 D2 (spec punto 18): esta entrada CREA la venta. Con el descuento del cliente y sin permiso ni PIN suficiente (un
                // carrito restaurado por otra sesión), no sale nada: el mismo texto del 403.
                // D15 (Codex r1 #2): esta puerta (`/gift-cards/pay-new-order`) no lleva el PIN de un gerente. Si la venta lo necesita
                // (cortesía o descuento con aprobación, sin el permiso), no sale nada y se dice qué hacer; antes el SERVIDOR la rechazaba
                // con un 403 «No tienes permiso».
                if (rolesDeSaldo?.let { permisosQueFaltan(snapshot, it).isNotEmpty() } == true)
                    return DesenlaceDeCobro.NoSalio(SALDO_NO_LLEVA_PIN_DE_GERENTE).also { resultadoDeSaldo.value = it }
                // 🔴 D6: el descuento de cuenta sin «Aplicar descuentos» ni el PIN vigente que se pidió al ponerlo no sale.
                if (snapshot.descuentoDeCuentaPideGerente(rolesDeSaldo?.canApplyDiscounts == true))
                    return DesenlaceDeCobro.NoSalio(com.avoqado.pos.pos.presentation.cart.DESCUENTO_DE_CUENTA_PIDE_GERENTE)
                        .also { resultadoDeSaldo.value = it }
                if (!snapshot.puedeCrearOrdenConDescuentoDelCliente(attachedCustomerId, rolesDeSaldo?.canApplyDiscounts == true)) {
                    alFrenarPorDescuentoDelCliente()
                    return DesenlaceDeCobro.NoSalio(
                        com.avoqado.pos.pos.presentation.cart.textoNoPuedeAplicarDescuentoDelCliente(_attachedCustomerName.value),
                    ).also { resultadoDeSaldo.value = it }
                }
                if (comboSinCotizarSale(snapshot)) return DesenlaceDeCobro.NoSalio(com.avoqado.pos.loyalty.data.COMBO_TOCA_COBRAR_OTRA_VEZ)
                    .also { resultadoDeSaldo.value = it }
                val foto = fotoDeSaldo?.invoke() ?: return DesenlaceDeCobro.NoSalio(TextosDeTarjetas.NO_SE_PUDO_PREPARAR_EL_COBRO)
                val vaciar = vaciarDeSaldo ?: return DesenlaceDeCobro.NoSalio(TextosDeTarjetas.NO_SE_PUDO_PREPARAR_EL_COBRO)
                val payload = Json.parseToJsonElement(OrderRepository.buildCreateOrderPayload(buildOrderRequest(snapshot),selectedStaffId(),attachedCustomerId,
                    orderType=snapshot.orderType,stampRewardId=snapshot.pendingStampReward?.id?.takeIf { snapshot.premioAplica },
                    // hz:a029cb6b:D26 (Codex r1 #3): los extras que vio la clienta, con la misma condición que la cotización del combo.
                    preciosDeExtras=snapshot.desgloseDelCombo != null && com.avoqado.pos.pos.data.model.renglonesCompletos(snapshot),
                    // Rumbo A (A5): con un combo, el importe de su cotización vigente (`comboSinCotizarSale` lo garantiza arriba).
                    stampRewardExpectedDiscount=snapshot.stampRewardCents,stampRewardExpectedZeroExplicit=true,
                    stampRewardVersion=snapshot.pendingStampReward?.takeIf { snapshot.premioAplica }?.versionSiEsCombo(),
                    stampRewardSkipParts=snapshot.partesQueSeSaltan(),rating=currentRating)).jsonObject
                var identidadEntregada: String? = null
                // Fix round 1 #7: el alta por saldo también anota el combo antes de tocar la red.
                if (!otraVenta(apertura)) anotarComboEnviado(snapshot)
                coordinator.cobrarNuevaCuenta(venue,payload,foto,identificada.prueba,montoCents,monto.propinaCents,vaciar,
                    destinoVigente = { viewModelScope.isActive && identidadEntregada != null && ventaVivaDeSaldo?.invoke()?.identidadDeVenta == identidadEntregada },
                    cajaDelCobro = cajaDelSaldo) { photo ->
                    restaurarEnEsteCobro(photo, venue, epoch)?.also { identidadEntregada = it.identidadDeVenta } != null
                }
            } else {
                val id = createdOrderId ?: return DesenlaceDeCobro.NoSalio(TextosDeTarjetas.CUENTA_NO_ENCONTRADA)
                // A1: un folio también es T2 (su cuenta ya existe), pero no es venta de mostrador: no vacía nada ni deja «venta por
                // terminar» (lo que falte sale en «Por pagar»), y al confirmarse deja la marca de la bandeja.
                val deMostrador = fila.fila == FilaDeLaCaja.T2 && !origenDelCobro.esPedidoEnLinea
                coordinator.cobrar(venue,id,identificada.prueba,montoCents,monto.propinaCents,
                    vaciarCarrito=if(deMostrador) vaciarDeSaldo else null,deMostrador=deMostrador,
                    deFolio=origenDelCobro.esPedidoEnLinea && cobroDeLaBandeja?.esFolio == true, cajaDelCobro = cajaDelSaldo, rating = currentRating)
            })
            if (venue == secureStorage.venueId && epoch == paymentGeneration) {
                llaveDelSaldo = SolicitudesDeTarjeta.leer(secureStorage.giftCardRequestsJson).firstOrNull {
                    it.venueId==venue && it.tipo=="GIFT_CARD_REDEEM" && it.llave !in anteriores && it.mandado && !it.porRecuperar && !it.porTerminar
                }?.llave
                // Fix round 1 #7: un «no» del SERVIDOR (o lo que nunca salió) prueba que el alta por saldo no canjeó el combo.
                if (fila.fila == FilaDeLaCaja.T1 && comboEnviado != null && (resultado is DesenlaceDeCobro.Rechazado ||
                        resultado is DesenlaceDeCobro.SaldoInsuficiente || resultado is DesenlaceDeCobro.NoSalio)) comboSinCanjear = true
                // Fix round 1 #6: el SERVIDOR pide un solo pago: vuelve al carrito con el texto fijo y el premio.
                salidaDelComboConSaldo(resultado)?.let { return it }
                resultadoDeSaldo.value=resultado
                if (resultado is DesenlaceDeCobro.Cobrado) mostrarCobroConSaldo(resultado.cobro)
                if (resultado is DesenlaceDeCobro.Reintentable) volverAIntentarSaldoEn=System.currentTimeMillis()+(resultado.retryAfterSeg ?: 0)*1000L
            }
            return resultado
        } finally { cobrandoSaldo=false;saldoEnVuelo.value=false }
    }

    /**
     * Fase 2 (hz:ca384958:D3): el saldo de una venta con combo no se cobró y el premio sigue (`STAMP_COMBO_ONE_PAYMENT`: la caja ya
     * garantizó un solo pago, así que lo que cambió es el total, D26; o Codex r2 #1: el SERVIDOR no tiene el cobro de la llave). Se dice
     * su texto y el flujo sale al carrito con el premio: la pantalla cierra la hoja al ver `debeSalir` (Codex r2 #3). Rumbo A (A3): si
     * no, una venta restaurada en este cobro, que nace sin cotización, también sale con el texto del desenlace. null = no es ese caso.
     */
    private fun salidaDelComboConSaldo(r: DesenlaceDeCobro): DesenlaceDeCobro? {
        val texto = when ((r as? DesenlaceDeCobro.Rechazado)?.codigo) {
            "STAMP_COMBO_ONE_PAYMENT" -> com.avoqado.pos.loyalty.data.COMBO_TOTAL_CAMBIO
            com.avoqado.pos.giftcards.data.CobroConSaldoCoordinator.COMBO_NO_SALIO -> (r as DesenlaceDeCobro.Rechazado).texto
            else -> {
                // El SERVIDOR probó que no se cobró y devolvió la venta: su texto («saldo insuficiente»…) va al carrito.
                val dice = when (r) {
                    is DesenlaceDeCobro.Rechazado -> r.texto
                    is DesenlaceDeCobro.SaldoInsuficiente -> r.texto
                    is DesenlaceDeCobro.NoSalio -> r.texto
                    else -> com.avoqado.pos.loyalty.data.COMBO_TOCA_COBRAR_OTRA_VEZ
                }
                return if (comboSinCotizarSale(cartState, dice)) r else null
            }
        }
        r as DesenlaceDeCobro.Rechazado
        val conTexto = r.copy(texto = texto)
        resultadoDeSaldo.value = conTexto
        salirAlCarritoConElPremio(cartState, texto)
        return conTexto
    }

    private fun restaurarEnEsteCobro(photo: com.avoqado.pos.giftcards.domain.FotoDeLaVenta, venue: String, epoch: Int): CartState? {
        if (!viewModelScope.isActive || venue != secureStorage.venueId || epoch != paymentGeneration) return null
        restaurandoFotoDeEsteCobro = true
        val nueva = try { restaurarDeSaldo?.invoke(photo) } finally { restaurandoFotoDeEsteCobro = false } ?: return null
        if (venue != secureStorage.venueId || epoch != paymentGeneration) return null
        alRestaurarSnapshotDeSaldo(nueva)
        cartState=nueva;createdOrderId=null;createdOrderNumber=null;paymentIdempotencyKey=null
        // Rumbo A (A3): la venta restaurada nace sin cotización; con un combo sale al carrito tras leer el desenlace
        // (`salidaDelComboConSaldo`), para que un «no» del SERVIDOR diga su texto.
        if (!nueva.comboSinCotizar) _state.value=PaymentFlowState.SelectingPaymentMethod(nueva.totalCents)
        return nueva
    }

    fun puedeReintentarSaldo(ahora: Long = System.currentTimeMillis()): Boolean =
        !aperturaInvalidadaPorFoto && otrosDuenosPermitenCobrar() && !cobrandoSaldo && llaveDelSaldo != null && ahora >= volverAIntentarSaldoEn
    suspend fun reintentarSaldo(): DesenlaceDeCobro? {
        if (!puedeReintentarSaldo()) return resultadoDeSaldo.value
        val llave = llaveDelSaldo ?: return resultadoDeSaldo.value
        val venue = venueDelSaldo ?: return resultadoDeSaldo.value
        val epoch=paymentGeneration
        if (venue != secureStorage.venueId || connectivityMonitor?.isConnected?.value != true || connectivityMonitor.isServerReachable.value != true)
            return resultadoDeSaldo.value
        cobrandoSaldo=true;saldoEnVuelo.value=true
        try {
            var identidadEntregada: String? = null
            val result=conTextoDelFolio(cobroConSaldo?.resolver(llave,
                destinoVigente = { viewModelScope.isActive && identidadEntregada != null && ventaVivaDeSaldo?.invoke()?.identidadDeVenta == identidadEntregada }) { photo ->
                restaurarEnEsteCobro(photo, venue, epoch)?.also { identidadEntregada = it.identidadDeVenta } != null
            } ?: DesenlaceDeCobro.Incierto)
            if(venue==secureStorage.venueId && epoch==paymentGeneration) {
                // Codex r2 #3: «Reintentar» con un combo: «un solo pago» o «no salió» también vuelve al carrito con el premio.
                salidaDelComboConSaldo(result)?.let { return it }
                resultadoDeSaldo.value=result
                if (result is DesenlaceDeCobro.Cobrado) mostrarCobroConSaldo(result.cobro)
                if(result is DesenlaceDeCobro.Cobrado || SolicitudesDeTarjeta.leer(secureStorage.giftCardRequestsJson).none { it.llave==llave }) llaveDelSaldo=null
                if(result is DesenlaceDeCobro.Reintentable) volverAIntentarSaldoEn=System.currentTimeMillis()+(result.retryAfterSeg ?: 0)*1000L
            }
            return result
        } finally {cobrandoSaldo=false;saldoEnVuelo.value=false}
    }
    fun montoParaSaldo(identificada: TarjetaIdentificada): MontoOfrecido =
        montoOfrecido(currentBaseAmount(), ((resultadoDeSaldo.value as? DesenlaceDeCobro.SaldoInsuficiente)?.saldoDisponible ?: identificada.tarjeta.balance).toString().moneyToCents(), currentTipCents,
            unSoloPago = unSoloPagoPorCombo())
    val cuentaParaContinuarConSaldo: String? get() = createdOrderId?.takeIf {
        mesaDelCobro == null && (resultadoDeSaldo.value is DesenlaceDeCobro.Rechazado || resultadoDeSaldo.value is DesenlaceDeCobro.SaldoInsuficiente)
    }
    val venueParaSaldo: String? get() = venueDelSaldo
    fun ajustesDelSaldo(): AjustesDeTarjetas? = (ajustesParaSaldo() as? EstadoDeAjustes.Disponible)?.ajustes
    private fun mostrarCobroConSaldo(r: CobroConSaldo) {
        ultimoCobroConSaldo = r
        createdOrderId = r.orderId; createdOrderNumber = r.orderNumber; lastPaymentId = r.paymentId
        lastReceiptAccessKey = r.receiptAccessKey; lastReceiptUrl = r.receiptUrl
        currentTipCents = r.tipAmount.toString().moneyToCents()
        // hz:14c40593:D13: en una mesa, este abono es del mismo cobro: no es de otra persona, y la propina que ya trae no se pide otra vez.
        preparacionDeMesa.value.takeIf { usaPreparacionDeMesa && it.propinaPendienteCents > 0 }?.let {
            guardarPreparacion(it.copy(propinaPendienteCents = (it.propinaPendienteCents - currentTipCents).coerceAtLeast(0),
                propinaSobreCents = it.propinaSobreCents?.let { sobre -> (sobre - r.amount.toString().moneyToCents()).coerceAtLeast(0) },
                pagosVistosIds = it.pagosVistosIds + r.paymentId))
        }
        // Codex r3 #10: sólo en la venta que NACE de saldo (aquí, o al retomarla) el abono no termina la venta. En las demás cuentas (una de
        // «Pagar después», una venta ya partida) el abono con saldo conserva su comprobante y su ticket, como antes.
        val parcial = (r.externalIdDeLaCuenta != null || cuentaNacidaDeSaldo != null) &&
            esAbonoConSaldo(r, cobradoCents = r.amount.toString().moneyToCents(), baseDeLaVentaCents = currentBaseAmount())
        cobroParcialConSaldo = r.takeIf { parcial }
        if (r.orderRemaining > 0) {
            // hz:a5bfa5e4:D6: la base del pago parcial es lo cobrado con saldo. Sin ella, el ticket que se imprime a mano desde el recibo
            // (la bandeja, una mesa) salía con el total de la cuenta («Pago parcial $100») y lo que falta como «Descuento $20».
            _splitType.value = "CUSTOMAMOUNT"; splitCustomAmountCents = r.amount.toString().moneyToCents()
            splitBaseAmountOverride = splitCustomAmountCents
            // Codex r1 #3: el total que corrigió el SERVIDOR en un intento anterior (un cupón recalculado) le ganaba a lo cobrado.
            serverTotalOverrideCents = null
        }
        _state.value = PaymentFlowState.Success(totalAmount = (r.amount + r.tipAmount).toString().moneyToCents(),
            method = PaymentMethod.CARD, paymentId = r.paymentId, receiptAccessKey = r.receiptAccessKey, receiptUrl = r.receiptUrl)
        // hz:a5bfa5e4:D6 (plan B, founder 14-dic): un ABONO con saldo no cierra la venta: ni ticket ni comanda; los dos salen una vez, al
        // quedar pagada (el SERVIDOR también arma ésas al liquidar). Un cobro que la PAGA, como cualquier tarjeta: su
        // ticket y, si es la primera parte de la venta (Codex r1 #1), su comanda con el folio del SERVIDOR (#2). Una mesa va por la mesa.
        if (mesaDelCobro == null && !parcial) autoPrintAfterPayment(PaymentMethod.CARD, conComanda = !continuaVentaPartida,
            externalIdDeLaCuenta = r.externalIdDeLaCuenta)
    }
    private fun bloqueoDeEntregaDeSaldo(): Boolean = aperturaInvalidadaPorFoto || (!desdeCuentasDeSaldo && mesaDelCobro == null &&
        SolicitudesDeTarjeta.reservas(secureStorage.giftCardRequestsJson).any { it.venueId == secureStorage.venueId })
    /** hz:83064746:D5: la venta de mostrador de este cobro (la llave del carrito); null en mesas. */
    private var ventaDelCobro: String? = null

    /**
     * 🔴 DINERO. hz:83064746:D5: una tarjeta mandada antes por esta venta se aprobó y nadie la aplicó (la cajera ya se había ido de ese
     * cobro): no se recibe otro pago, con ninguna forma. Los pagos de este mismo cobro no cuentan: al aplicarlos salen de la lista.
     */
    /** hz:83064746:D5: cuándo salió la tarjeta anterior que YA pagó esta venta (aprobada con el cobro abierto); null = se puede cobrar. */
    private fun ventaPagadaConTarjetaEn(): Long? =
        ventaDelCobro?.takeIf(terminalPaymentService::ventaYaCobrada)?.let(terminalPaymentService::ventaCobradaEn)

    private fun bloqueoDelSaldoActual(): Boolean {
        ventaPagadaConTarjetaEn()?.let {
            // Gris y sin reintentar: lo único es «Volver al carrito», donde «Cobrar» dice lo mismo (Codex r3 #7: con la hora).
            _state.value = PaymentFlowState.Error(com.avoqado.pos.pos.presentation.cart.textoVentaYaCobrada(it), PaymentErrorSource.RECHAZADO,
                sinReintentar = true, titulo = "Esta venta ya se cobró")
            return true
        }
        if (bloqueoDeEntregaDeSaldo()) {
            _state.value = PaymentFlowState.Error(TextosDeTarjetas.NO_SE_PUDO_RECUPERAR, PaymentErrorSource.SERVER)
            return true
        }
        if (!otrosDuenosPermitenCobrar()) {
            _state.value = PaymentFlowState.Error(TextosDeTarjetas.COMPROBANDO_COBRO, PaymentErrorSource.SERVER)
            return true
        }
        val rows=SolicitudesDeTarjeta.leer(secureStorage.giftCardRequestsJson)
        if(!cobrandoSaldo && !saldoEnVuelo.value && rows.none {it.venueId==secureStorage.venueId && it.tipo=="GIFT_CARD_REDEEM" && it.mandado && !it.porTerminar && !it.porRecuperar &&
            (it.llave==llaveDelSaldo || createdOrderId!=null && it.orderId==createdOrderId)}) {
            val snapshot = cartState
            if (!desdeCuentasDeSaldo && mesaDelCobro == null && createdOrderId == null && snapshot != null &&
                ventaVivaDeSaldo?.invoke()?.identidadDeVenta?.let { it != snapshot.identidadDeVenta } == true) {
                _state.value = PaymentFlowState.Error(TextosDeTarjetas.NO_SE_PUDO_PREPARAR_EL_COBRO, PaymentErrorSource.SERVER)
                return true
            }
            return false
        }
        _state.value=PaymentFlowState.Error(TextosDeTarjetas.COMPROBANDO_COBRO,PaymentErrorSource.SERVER)
        return true
    }

    private var onCreacionIncierta: (String, String) -> Unit = { _, _ -> }
    private var onCreacionResuelta: (String) -> Unit = {}
    private var onIntentoConTarjeta: (String) -> Unit = {}

    fun startPaymentFlow(
        cart: CartState,
        customerId: String? = null,
        customerName: String? = null,
        resumeOrderId: String? = null,
        apertura: String? = null,
        cuentaDeTarjetas: Boolean = false,
        onCreacionIncierta: (String, String) -> Unit = { _, _ -> },
        onCreacionResuelta: (String) -> Unit = {},
        /**
         * Codex código POS r7 #1: la venta (su `identidadDeVenta`) mandó un cobro con tarjeta a la terminal. El carrito lo guarda para
         * siempre ([CartState.intentoConTarjeta]): la máquina de efectivo ya no la cobra.
         */
        onIntentoConTarjeta: (String) -> Unit = {},
        origen: com.avoqado.pos.payment.domain.OrigenDelCobro = com.avoqado.pos.payment.domain.OrigenDelCobro.NORMAL,
        /**
         * Tienda híbrida (A3, decisión 16): el cobro es de un folio. Si el SERVIDOR rechaza el efectivo EN VIVO porque la cuenta ya
         * se canceló (`ORDER_CANCELLED_NO_NEW_CHARGE`: el folio venció o lo cancelaron con esta pantalla abierta), nada se registró:
         * el apartado se borra y la pantalla dice este texto. Si se soltara, la cola lo subiría como captura previa, reabriría el
         * folio y la cajera ya lo cobró como venta normal: el dinero contaría dos veces. El texto se pide AL FALLAR (venció o lo
         * canceló otra caja). null, o que devuelva null = como siempre.
         */
        textoSiLaCuentaSeCancelo: (() -> String?)? = null,
        /**
         * Tienda híbrida (R100): el cobro es de un pedido de la bandeja «Pedidos en línea» (folio o «Mi equipo») que debía esto. Viaja
         * en el contexto durable de la tarjeta: cuando su positivo sale de la lista, `TerminalPaymentService` deja la marca «aquí ya se
         * cobró» en el mismo commit, y la bandeja ya no ofrece efectivo encima con una lista vieja. null = otro cobro (como siempre).
         */
        cobroDeLaBandeja: com.avoqado.pos.onlineorders.data.CobroDeLaBandeja? = null,
        /**
         * D12 (Codex r3 H3): se corre en [processCashPayment] JUSTO ANTES de apartar el efectivo, antes de cualquier llamada de red.
         * null = sigue; un texto = no se aparta ni se manda nada y el flujo se cierra ([debeSalir]): la cuenta enseña su gris. Con
         * efectivo de esta venta ya apartado (`EN_VUELO`) no se vuelve a preguntar: se conserva y se concilia como siempre.
         * null = como siempre.
         */
        antesDeRecibirEfectivo: (suspend () -> String?)? = null,
        /** D12 · Opción D: la puerta de la cuenta dijo que no; se le pasa el texto y el flujo se cierra. null = el flujo lo enseña como error. */
        alNoPasarLaPuerta: ((String) -> Unit)? = null,
        /**
         * 🔴 D13: la foto de la puerta del efectivo tomada por quien fijó el saldo ANTES de leerlo (bandeja, «Pedidos → detalle»). null =
         * sin puerta, como antes (mesa, partes 2..N: su saldo se arma en el aparato y una foto al arrancar no diría qué contó).
         */
        dineroConocido: com.avoqado.pos.payment.domain.DineroConocido? = null,
        /**
         * 🔴 hz:bdd815fd:D5: lo que faltaba de [resumeOrderId] según la pantalla que abrió este cobro («Pedidos → Cobrar»: el
         * `preBillBalance.remainingBalanceCents` que le dio el SERVIDOR). Viaja como `expectedRemainingCents` en cada envío de ESTE cobro a
         * la terminal: si un abono entró en medio, el SERVIDOR no cobra (412). null = como siempre (venta nueva, partes 2..N, cuyo
         * saldo arma el aparato y no viene de una lectura del SERVIDOR). Una mesa no lo usa: manda el total de su apertura (hz:1df30f99:D1).
         */
        saldoLeidoDeLaCuenta: Int? = null,
        /**
         * hz:a5bfa5e4:D6 (plan B): [resumeOrderId] es una venta de Cobrar que nació de un abono con saldo. El cobro que la deje pagada
         * manda su comanda (una vez, con el folio del SERVIDOR) e imprime su ticket con los productos y todas las formas de pago. null = como
         * siempre.
         */
        cuentaNacidaDeSaldo: com.avoqado.pos.giftcards.data.CuentaNacidaDeSaldo? = null,
        /**
         * D39 r10 (Codex r9 #1, founder «Sí, como Toast»): una cuenta en la que esta caja canjeó (o intentó canjear) puntos se cobra sólo
         * con conexión desde esta caja: si la red se cae a media petición, el efectivo NO se guarda en el aparato (su importe pudo ser el
         * de antes del canje). La venta con la respuesta comprobada (2xx) sigue como siempre.
         */
        soloConConexion: Boolean = false,
        habilitarPagoMixtoDeMesa: Boolean = false,
        continuacionDePagoMixto: Boolean = false,
        prepararMediosDeMesa: Boolean = false,
        /**
         * 🔴 DINERO (hz:f240839f:D18): la mesa que se cobra. La pasa sólo la pantalla de la mesa, con la única lectura que decide
         * ([mesaPorCobrar]). null = no es cobro de mesa: una que siga «cobrando» (su «liberar» va por la red, D15) no se lo lleva.
         */
        mesa: com.avoqado.pos.tables.data.TableSession.Active? = null,
    ) {
        if (bloquearSinVentas()) return
        PaymentOverlayState.avisoSiSeCierraLaSesion = avisoDeCobroAMedias
        // 🔴 La MISMA apertura (un toque de «Cobrar») no reinicia el cobro. La pantalla vuelve a
        // componerse al cambiar de pestaña o girar la tablet y relanza este arranque con lo que
        // haya en el carrito: tras cobrar, vacío. En la D3 (29-sep) eso volvía a pedir la
        // calificación de una venta ya pagada y terminaba en un cobro de $0.00 con «Efectivo $0».
        if (apertura != null && apertura == aperturaEnCurso) {
            Log.d("💰", "Mismo cobro (apertura $apertura): se sigue donde iba")
            return
        }
        // Fase 2 (r8 #7): un `splitConfig` ya preparado se vuelve a revisar con ESTE carrito: el combo se cobra en un solo pago.
        if (cart.comboQueAplica && _splitType.value != "FULLPAYMENT") {
            _splitType.value = "FULLPAYMENT"
            splitSelectedItemIds = emptySet()
            splitNumberOfParts = null
            splitCustomAmountCents = null
            splitBaseAmountOverride = null
        }
        val aperturaMixtaAnterior = aperturaMixta
        val continuarPreparados = registroEnEstaMesa && continuacionDePagoMixto &&
            selloDelRegistro == secureStorage.generacion
        val sesionDelRegistro = selloDelRegistro
        registroEnEstaMesa = false
        recuperarPreparacionDeMesa = false
        preparacionLegible = false
        usaPreparacionDeMesa = false
        _preparacionDeMesa.value = PreparacionDeMesa()
        val cambioAnterior = parteCobradaMixta?.exito?.changeAmount ?: 0
        val cobradaTrasCancelar = parteCobradaMixta?.exito?.cobroTrasCancelar == true
        aperturaEnCurso = apertura
        aperturaMixta = null
        confirmacionDeMesa = null
        envioMixtoEnCurso = null
        intentoDeLaMesaEnCaja = null
        efectivoEnRevision = null
        parteCobradaMixta = null
        completionMixta = null
        completionAlSalirMixto = null
        _estadoDeLaCuenta.value = null
        _avisoPagoMixto.value = null
        _ofreceTotalSinRed.value = false
        _avisoDePropina.value = null
        lecturaMixtaPendiente = null
        montoDeParte = null
        _repartoDeParte.value = null
        aperturaInvalidadaPorFoto = false
        this.onCreacionIncierta = onCreacionIncierta
        this.onCreacionResuelta = onCreacionResuelta
        this.onIntentoConTarjeta = onIntentoConTarjeta
        this.cuentaDeTarjetas.value = cuentaDeTarjetas
        origenDelCobro = origen
        siLaCuentaSeCancelo = textoSiLaCuentaSeCancelo
        this.antesDeRecibirEfectivo = antesDeRecibirEfectivo
        this.soloConConexion = soloConConexion
        this.alNoPasarLaPuerta = alNoPasarLaPuerta
        terminarPermiso(cobrado = false) // otra venta: el permiso de la anterior lo decide lo durable
        // hz:e0b12f00:D2: el PIN y la marca del servidor son de UNA venta.
        permisosDeGerente.clear()
        pideCortesiaPorElServidor = false
        pideAprobacionPorElServidor = false
        this.cobroDeLaBandeja = cobroDeLaBandeja
        textoDeFolioPorBorrar = null
        // Después del corte de «misma apertura» (volver de otra pestaña conserva la copia) y antes de `enterInitialState`.
        flowSettings = tpvSettingsRepository.getCurrentSettings()
        // Redondeo de efectivo: el modo del negocio se CONGELA al abrir el cobro; si el dueño lo cambia a media venta, esta venta no.
        modoDeRedondeoDelCobro = leerModoDeRedondeo()
        // Varias cajas (vc-r3 #1): la caja del aparato se CONGELA al empezar; si el sondeo lo mueve a media venta, esta venta no.
        // La venta de tarjetas la vuelve a leer al confirmar el efectivo ([cajaDelAparatoAlConfirmar], vc-r6 #3).
        cajaDelAparatoDelCobro = cajaRevisada?.takeIf { apertura != null && it.first == apertura }?.second ?: leerCajaDelAparato()
        cajaRevisada = null
        paymentGeneration++
        cobroDeValesId = java.util.UUID.randomUUID().toString()
        ventaEnCurso++
        envioDeEstaVenta = null
        cancelacionFallida = false
        // Una venta nueva arranca sin cobro propio: el pendiente de SU orden se lee vivo de la lista, al elegir tarjeta.
        undeterminedRequestId = null
        dichoSinConfirmar = null
        entregarLaLlaveDelAltaEnDudaAlSalir() // Codex r8 §3: con los datos del cobro anterior, antes de que el nuevo los reemplace
        borrarLaVentaConservada() // D1: con su orden y su importe, antes de que la venta nueva los reemplace
        cartState = cart
        venueDelSaldo = secureStorage.venueId; llaveDelSaldo = null; resultadoDeSaldo.value = null; volverAIntentarSaldoEn = 0
        // 🔴 DINERO. El cobro de un pedido web (bandeja «Pedidos en línea») NUNCA adopta una mesa: una sesión que quedó en
        // PAYING reemplazaba abajo a `resumeOrderId` y el dinero liquidaba la cuenta de la mesa (Codex plan r1 #1). Sin mesa
        // tampoco hay ticket ni saldo esperado de mesa. NORMAL queda exactamente como antes.
        // La única que se adopta sin que la pase su pantalla es la de ESTA cuenta, abierta en «Más › Cuentas»: su efectivo sigue por la cola de mesas.
        mesaDelCobro = if (origen.esPedidoEnLinea) null else mesa ?: mesaPorCobrar()?.takeIf { resumeOrderId in it.idsDeLaOrden }
        contextoDeLaMesaDelCobro = tableSession.contextoActual()
        ventaDelCobro = cart.llaveParaLaMaquina.takeIf { mesaDelCobro == null }
        cobrosConTarjetaAplicados.clear() // Codex r5 #7: los de la venta anterior no sueltan ésta
        nombreDelNegocioDelCobro = secureStorage.venueName ?: "Avoqado"
        nombreDeLaSesionDelCobro = listOfNotNull(secureStorage.userFirstName, secureStorage.userLastName).joinToString(" ").trim()
            .ifEmpty { secureStorage.userEmail.orEmpty() }.takeIf { it.isNotBlank() }
        completionConsumed = false
        // Un «Reintentando» de la venta anterior describe algo que ya terminó: se borra. Una comanda que NO salió se queda en
        // [avisosDeComanda] hasta que una persona la resuelva (P1 #6 de Codex, 7-sep): el caso normal es que falle después de «Listo».
        _comandaInsistiendo.value = null
        // D4 (27-oct): una pieza de un combo arrastra a todo su combo. Una sola vez, aquí: el importe, el saldo, la pantalla y
        // el recibo leen la MISMA selección, y el carrito (que quita el combo entero) nunca queda con dinero sin renglón.
        splitSelectedItemIds = conCombosCompletos(cart.items, splitSelectedItemIds)
        // D10 (27-oct): si la parte saldría en $0 o dejaría ≤ 1 ¢, se lleva TODO lo que queda (selección, importe y recibo).
        if (_splitType.value == "BYPRODUCT" && splitSelectedItemIds.isNotEmpty() && parteDeLaSeleccion(cart).todoLoQueFalta) {
            splitSelectedItemIds = cart.items.map { it.id }.toSet()
        }
        splitBaseAmountOverride = resolveSplitBaseAmount(cart)
        // El total autoritativo es de la venta ANTERIOR: arrastrarlo cobraría
        // esta venta al precio de la pasada.
        serverTotalOverrideCents = null
        cambioDeLosCombosCents = 0
        mercanciaEnCeroPorCombo = false // antes de `currentBaseAmount()`: la venta nueva no hereda el $0 del combo anterior
        serverOrderTotalCents = null
        serverRemainingBalanceCents = null
        ultimoCobroConSaldo = null
        cobroParcialConSaldo = null
        _avisoDelPremio.value = null
        premioConfirmadoCents = null
        // 🔴 D2 v7: otra venta (o la pantalla recreada) no decide nada de la anterior: sus apartados se sueltan y se dan por
        // cobrados, nunca se borran. `porDescartar` NO: son borrados ya decididos que esperan su escritura.
        soltarLosApartadosDeEstaVenta()
        // Las correcciones de precio eran de la venta anterior.
        _avisoDePrecio.value = null
        ultimoAvisoDePrecio = null
        cambiosDeEstaVenta = emptyList()
        totalAntesDelRechazoDePrecio = null
        totalCambiadoPorEntregar = null
        cerradoPorElTotal = false
        val amount = currentBaseAmount()

        // Reset transient state from any previous session.
        isProcessingPayment = false
        paymentIdempotencyKey = null
        selectedMethod = null
        currentTipCents = 0
        faltabaAlElegirSinLeer = null
        createdOrderId = null
        createdOrderNumber = null
        externalIdDeLaVenta = null
        comandaMandada = false
        // Una venta nueva no hereda la cancelación de la anterior: ni su observación, ni su aviso,
        // ni su salida. El aviso de «no se pudo guardar» describía la venta pasada y reaparecía
        // encima de ésta.
        dejarDeObservarLaCancelacion()
        // C4: tampoco hereda un teclado de PIN de gerente de la venta anterior.
        descartarEsperaDelPin()
        ordenCreadaPorEsteFlujo = false
        ordenAnuladaPorEsteFlujo = false
        ventaConCombo = false
        comboEnviado = null
        comboSinCanjear = false
        llaveDelAltaConCombo = null
        avisoDelComboAlSalir = null
        avisoSinQuitarAlSalir = null
        ventaPorReleer = null
        ultimoIntento = null
        cobroAplicadoTrasCancelar = null
        _debeSalir.value = false
        _cancelFailure.value = null
        // El aviso y la revisión de «otra venta» describían la venta pasada. Se vuelve a pintar desde el disco al elegir
        // tarjeta: un «SÍ pasó» sin «Entendido» sigue ahí (H2), sólo la copia en pantalla se va.
        publicarAviso(emptyList())
        revisionDeOtrasVentas++
        cobroEnRevision = null

        // 🔴 DINERO — MOSTRADOR: partes 2..N de un split.
        //
        // Al quedar saldo, el checkout sustituye el carrito por una línea
        // "Saldo pendiente" (o le quita los artículos ya cobrados). Sin esto, la
        // parte 2 arrancaba sin orden: efectivo caía al cobro rápido y tarjeta
        // creaba un pago suelto —o, con productos reales, una SEGUNDA orden con
        // las líneas duplicadas—. La venta quedaba partida en dos, la orden
        // original PARTIAL para siempre y **el stock nunca se descontaba** (sólo
        // se descuenta al llegar a PAID).
        //
        // Sembrarlo aquí basta: las dos ramas de cobro ya prefieren la orden que
        // existe (`recordCashPaymentForOrder` en efectivo, `orderId` a la
        // terminal en tarjeta), y el importe sale de `currentBaseAmount()`, que
        // ya refleja el resto.
        //
        // Quién garantiza que NO se filtre a la venta siguiente: el carrito. El
        // vínculo muere con él (`CartViewModel.clearCart`), y se revalida contra
        // el carrito real antes de cada cobro.
        resumeOrderId?.takeIf { it.isNotBlank() }?.let { orden ->
            createdOrderId = orden
            createdOrderNumber = ultimoFolio?.takeIf { it.first == orden }?.second
        }

        // TABLE_SERVICE (PRO) seam — a PAYING table session means this payment
        // settles the table's EXISTING order: preset its id so (a) the card path
        // sends orderId to the terminal (the TPV records against the order and
        // marks it PAID, its native table flow) and (b) the cash path records
        // against it via recordCashPaymentForOrder — and NO new order is ever
        // created for this charge. With no session active this is a no-op and
        // every retail/quick flow is byte-identical.
        mesaDelCobro?.let { createdOrderId = it.orderId }
        continuaVentaPartida = mesaDelCobro == null && !resumeOrderId.isNullOrBlank()
        this.cuentaNacidaDeSaldo = cuentaNacidaDeSaldo?.takeIf { mesaDelCobro == null && it.detalle.id == resumeOrderId }
        // hz:bdd815fd:D5: sólo si la orden que se cobra ES la que leyó la pantalla (una mesa en PAYING la reemplaza arriba).
        // hz:1df30f99:D1: la mesa manda el total con el que se abrió su cobro, de donde sale cada parte; «Pagar» lo cambia por el que relee.
        // La mesa que se cobra sin red no llega a la terminal (`elegirMetodo`).
        saldoQueVioLaPantalla = mesaDelCobro?.let { SaldoQueVioLaPantalla(it.orderId, cart.totalCents) }
            ?: saldoLeidoDeLaCuenta?.takeIf { it >= 0 }?.let { saldo ->
                resumeOrderId?.takeIf { it.isNotBlank() && it == createdOrderId }?.let { SaldoQueVioLaPantalla(it, saldo) }
            }
        // 🔴 D13: la foto de la puerta del efectivo, con el saldo que esta pantalla cree que falta (sólo si la trae quien fijó el saldo).
        val ordenAlArrancar = createdOrderId
        saldoAlArrancar = ordenAlArrancar?.let { it to cart.totalCents.toLong() }
        fotoDelCobro = if (dineroConocido != null && !ordenAlArrancar.isNullOrBlank()) {
            FotoDelCobro(ordenAlArrancar, cart.totalCents.toLong(), dineroConocido)
        } else {
            null
        }
        saldoSinConfirmar = false
        // D4: un aviso de «la cuenta cambió» que nadie aplicó es de un cobro anterior: el cobro nuevo ya parte del carrito de ahora.
        _cuentaDeValesCambio.value = null
        // Regla 9 (vales, r7): el apartado que cobra ESTE cobro; terminar, soltar y salir actúan sobre él, nunca sobre el vigente.
        sesionDelCobro = areaTicketRepository.session.current()?.id?.takeIf { esCobroDeVales() }
        // 🔴 hz:bdd815fd:D4: la parte 2..N de una venta de vales (desde el carrito del checkout) manda lo que la cajera ve que falta: su
        // «Saldo pendiente», de donde sale el importe de esta parte. Si el saldo del SERVIDOR ya es otro, no cobra (412) y la caja vuelve
        // al carrito con el saldo nuevo ([salirPorCuentaCambiada]). «Pedidos → Cobrar» (trae `dineroConocido`) y la mesa, no.
        if (continuaVentaPartida && origen == com.avoqado.pos.payment.domain.OrigenDelCobro.NORMAL && dineroConocido == null &&
            sesionDelCobro != null && ordenAlArrancar != null && ordenAlArrancar == areaTicketRepository.session.current()?.order?.id
        ) {
            saldoAlArmarLosVales = SaldoAlArmar(cobroDeValesId, ordenAlArrancar, cart.totalCents)
        }
        selectedTerminalId = null
        hayListaDeTerminales = false
        _canPrintOnTerminal.value = false
        lastPaymentId = null
        lastCardBrand = null
        lastCardLastFour = null
        lastReceiptAccessKey = null
        lastReceiptUrl = null
        lastAreaDeliveryCode = null
        lastCashTenderedCents = null
        // 🔴 Sin esto, un cobro con TARJETA hereda el método manual/catálogo de la venta
        // anterior (el ViewModel sobrevive a más de una venta — split, o dos ventas seguidas
        // del mismo turno): `manualMethodLabel` seguía devolviendo "Transferencia"/"Uber Eats"
        // y `buildReceiptSnapshot` imprimía ese texto en vez de "Tarjeta", perdiendo además la
        // marca y los últimos 4 que sí trajo la terminal. Antes NO se limpiaban aquí pese a que
        // el comentario de `manualMethod`/`selectedTender` afirmaba lo contrario.
        manualMethod = null
        selectedTender = null
        _onlineTerminals.value = emptyList()

        // Clear receipt sending state from previous payment
        _whatsAppResult.value = null
        _whatsAppSending.value = false
        _emailResult.value = null
        _emailSending.value = false
        _customerAttachResult.value = null
        _customerAttachSending.value = false
        _renglonDelSello.value = null
        soltarLaRevisionDeLaCita()
        // La consulta del sello de la venta ANTERIOR no puede pintar sobre ésta.
        consultaDelSello?.cancel()
        consultaDelSello = null
        ventaDelSello = null
        attachedCustomerId = customerId?.takeIf { it.isNotBlank() }
        _attachedCustomerName.value = customerName?.takeIf { it.isNotBlank() }
        lastReceipt = null

        Log.d("💰", "Starting payment flow - amount: $amount")

        // Probe terminal availability up-front so the CARD option can disable
        // itself before we collect tip/rating.
        probeTerminalAvailability()

        // 🔴 Antes de dejar cobrar nada: ¿quedó un cobro con tarjeta sin resolver? La llave
        // vive en disco, así que sobrevive al cambio de pestaña y a la muerte del proceso —
        // que es justo cuando la pantalla de advertencia se evaporaba y el siguiente "Cobrar"
        // arrancaba limpio. Se resuelve ESE antes de ofrecer uno nuevo.
        // 🔴 FOUNDER, 21-sep, viéndolo en la D3: «lo que no quiero es que bloquee las siguientes
        // ventas, o que el cajero se queje porque no puede vender». Esto CORTABA el flujo entero —
        // `return` antes de `enterInitialState`—, así que un cobro con tarjeta sin resolver dejaba
        // al negocio sin poder cobrar NI EN EFECTIVO. Medido en el aparato: al tocar «Cobrar» se
        // saltaba la pantalla de métodos de pago y no había forma de llegar al efectivo.
        //
        // El alcance era demasiado ancho. Un cargo de TARJETA incierto no se puede duplicar
        // cobrando en efectivo ni registrando «ya pagó de otra forma»: son instrumentos distintos.
        // Lo único que de verdad choca es volver a mandar ESTA venta a una terminal, y eso se
        // sigue bloqueando (abajo, al elegir TARJETA).
        //
        // 🔑 Aquí NO se guarda copia de la llave pendiente: la rama de TARJETA la lee VIVA, para
        // que resolverla a media venta («Volver a consultar») desbloquee de inmediato en vez de
        // obligar al cajero a salir y empezar otra. Medido en la D3 el 21-sep.
        // C5: la máquina de efectivo (WINDOWS). Sin ella activa en esta PC, su vista queda null y nada cambia.
        cierreDeLaMaquina = null
        maquina?.abrir(ventaParaLaMaquina(cart))
        if (habilitarPagoMixtoDeMesa && !cuentaDeTarjetas && esPagoCompleto() &&
            !esCobroDeVales() && cart.items.none { it.type is CartItemType.CreditPack || it.areaTicketLineId != null }
        ) {
            // hz:14c40593:D4 (H71): con una separación suya en la cola, la original se cobra como la cuenta nueva: «Pago exitoso», ticket y mesa
            // libre. En tres columnas, el SERVIDOR no puede confirmar nada hasta que suba y la cajera se quedaba viendo un círculo.
            val mesa = mesaDelCobro?.takeUnless { it.isProvisional ||
                it.cobroSinRed && (it.cobroPorSeparacion || !prepararMediosDeMesa || !sinConexionDePagoMixto()) }
            val venue = secureStorage.venueId?.takeIf { it.isNotBlank() }
            if (mesa != null && venue != null) aperturaMixta = AperturaMixta(venue, mesa.orderId, continuacionDePagoMixto)
        }
        _ofreceTotalSinRed.value = aperturaMixta != null && !soloConConexion && !conMaquina()
        val continuaMismaMesa = continuacionDePagoMixto && aperturaMixtaAnterior?.orderId == aperturaMixta?.orderId &&
            aperturaMixtaAnterior?.venueId == aperturaMixta?.venueId
        // Los comprobantes acompañan la mesa al pasar a la siguiente parte. Las demás impresiones siguen ligadas a la venta.
        val continuaSesionDeComprobantes = continuaMismaMesa && aperturaMixta != null &&
            aperturaMixtaAnterior?.aceptaToquesPendientes == true
        if (!continuaSesionDeComprobantes) sesionDeComprobantes = Any()
        if (!continuaSesionDeComprobantes || !estadoDeImpresionEsMixto) {
            estadoDeImpresionEsMixto = false
            _printResult.value = null
            _printSending.value = false
        }
        // Codex v5 r4 y hz:52819893:D4: el aviso del cambio es de la cuenta, hasta «Listo». Otra cuenta enseña los suyos sin borrar
        // los de ésta, y volver a esta mesa (también en una pantalla nueva, tras el plano) los vuelve a enseñar.
        mostrarCambiosDeMesa()
        if (!continuaMismaMesa) {
            etiquetasDeAbonosLocales.clear()
            efectivoDePartes.clear()
            _comprobantesDeTarjeta.value = emptyMap()
        }
        if (continuaMismaMesa && cobradaTrasCancelar) _avisoPagoMixto.value = "El cobro sí se realizó"
        if (prepararMediosDeMesa && !conMaquina()) aperturaMixta?.let { mesa ->
            usaPreparacionDeMesa = true
            cargarPreparacionDeMesa(mesa)
            registroEnEstaMesa = continuarPreparados && continuaMismaMesa && sesionDelRegistro == secureStorage.generacion
            // hz:52819893:D1 (Codex): una autorización que nadie va a continuar (app cerrada entre dos filas, apertura cancelada)
            // dejaba el selector sin lápiz ni Finalizar. Sin intento en curso, las filas que faltan vuelven a ser editables.
            preparacionDeMesa.value.takeIf { !registroEnEstaMesa && it.intento == null && it.numerosAutorizados.isNotEmpty() }
                ?.let { guardarPreparacion(it.sinAutorizacion()) }
            recuperarPreparacionDeMesa = preparacionDeMesa.value.intento != null
        }
        val aprobadaPendiente = aperturaMixta?.let(::solicitudAprobadaDeLaCuenta)
        val saldoLocal = mesaDelCobro?.takeIf { mesa -> usaPreparacionDeMesa && sinConexionDePagoMixto() &&
            !mesa.isProvisional && mesa.mode == com.avoqado.pos.tables.data.TableSession.Mode.PAYING &&
            (!mesa.requiereLecturaServidor || mesa.cobroSinRed) && mesa.totalCents > 0 }
        when {
            apertura != null && detenerCobroDeLosVales() -> Unit // sin apertura es «Consultar» una tarjeta de regalo
            aperturaMixta != null && (continuacionDePagoMixto || !sinConexionDePagoMixto() ||
                aprobadaPendiente != null || recuperarPreparacionDeMesa) ->
                pedirLecturaDelPagoMixto(LecturaMixta.ENTRADA, cambioAnterior.takeIf { continuaMismaMesa } ?: 0, aprobadaPendiente)
            saldoLocal != null -> {
                val total = saldoLocal.totalCents
                _estadoDeLaCuenta.value = EstadoDeLaCuenta(total, 0, total, 0, false, emptyList(), version = saldoLocal.versionVista)
                aperturaMixta?.saldoLocal = true
                abrirSinLeer(total)
            }
            continuacionDePagoMixto ->
                _state.value = LeyendoLaCuenta(Paso.CERRADA, aviso = "La cuenta ya no está abierta.")
            else -> abrirSinLeer(amount)
        }
        // 🔴 D2 (30-nov): un «Cobrar» nuevo repinta la pantalla del cliente aunque el estado no cambie. La X (`alSalirSinCobrar`)
        // deja el estado como estaba y el carrito pinta «Tu compra»; el siguiente cobro por el mismo importe escribía el MISMO
        // `CollectingTip`, el StateFlow no emitía y el cliente nunca veía la propina mientras la caja lo esperaba.
        // El espejo sólo traduce el estado: repetirlo no toca nada más.
        mirrorToCustomerDisplay(_state.value)
        // Sin apertura es «Consultar» una tarjeta de regalo: la pantalla del cobro no está y el aviso la dejaría sin respuesta.
        reservaDelCobro = cart.reservationId?.takeIf { it.isNotBlank() }
        if (apertura != null) {
            _citaEnOtraCuenta.value = null
            revisarLaCitaAntesDeCobrar(cart)
        }
    }

    /**
     * 🔴 DINERO (hz:afea9bc6:D2, Codex r3 #3, r4 #1 y r5 #1). La cuenta de estos vales la armó OTRO cobro y no se pudo soltar al salir (se fue
     * el internet). Sólo sirve dentro del cobro que la armó (regla 4) y [AreaTicketRepository.materialize] la cancelaba al cobrar, con el
     * dinero ya recibido. Aquí es la entrada de TODO cobro (carrito, «Dividir cuenta», «Pedidos»): se suelta antes de ofrecer cómo pagar
     * y los vales se vuelven a escanear. Mientras el SERVIDOR no la suelte (una tarjeta sigue viva en la terminal) no se ofrece otra forma
     * de pago: abrir «para consultarla» dejaba recibir una transferencia que se perdía al soltarla (Codex r6 #1); consultarla ya lo hizo
     * «Cobrar» antes de abrir. Lo que armar la cuenta va a rechazar de todos modos ([motivoParaNoCobrarLosVales]) se dice aquí, y no
     * después de recibir la transferencia (visto en la D3). true = todavía no se ofrece cómo pagar.
     */
    private fun detenerCobroDeLosVales(yaPregunto: Boolean = false): Boolean {
        val sesion = areaTicketRepository.session
        val apartado = sesion.current()?.takeIf { esCobroDeVales() } ?: return false
        fun noSeCobra(motivo: String) {
            cerradoPorElTotal = true
            _state.value = PaymentFlowState.Error(message = motivo, source = PaymentErrorSource.RECHAZADO, soloVolverAlCarrito = true)
        }
        motivoParaNoCobrarLosVales(apartado, createdOrderId)?.let { noSeCobra(it); return true }
        val venta = ventaEnCurso
        if (!apartado.armadaSinAbono(sesion.cobroQueLaArmo)) {
            // hz:afea9bc6:D7: un vale escaneado o quitado sin respuesta. Antes se ofrecía cobrar lo que decía la pantalla y el SERVIDOR lo
            // rechazaba al armar la cuenta, con la transferencia ya recibida. Se lee cómo quedó; si es lo de la pantalla, se cobra normal.
            // hz:4683c57c:D1: tampoco la que se le pasó el tiempo y el latido todavía no revive: se pregunta una vez (el reloj de la tablet puede ir mal).
            val pasada = !yaPregunto && apartado.status == "OPEN" &&
                !com.avoqado.pos.areatickets.data.isAreaTicketCheckoutUsable(apartado.status, apartado.expiresAt)
            if (sesion.cambioSinRespuesta != apartado.id && !pasada) return false
            cerradoPorElTotal = true
            _state.value = PaymentFlowState.Loading
            lecturaDeLosVales = viewModelScope.launch {
                val lectura = kotlinx.coroutines.withTimeoutOrNull(RELEER_VALES_TRAS_CAMBIO_MS) {
                    runCatching { areaTicketRepository.comprobarCambioSinRespuesta(apartado.id) }
                }
                if (otraVenta(venta)) return@launch
                when {
                    lectura?.isSuccess != true -> noSeCobra(
                        (lectura?.exceptionOrNull() as? com.avoqado.pos.areatickets.data.AreaTicketException)
                            ?.takeIf { it.code != com.avoqado.pos.areatickets.data.SIN_CONEXION }?.message
                            ?: VALES_SIN_CONFIRMAR,
                    )
                    sesion.current()?.let { cobraLosValesDeLaSesion(cartState?.items.orEmpty(), it) } != true -> volverALaCuentaConSusVales()
                    !detenerCobroDeLosVales(yaPregunto = true) -> {
                        cerradoPorElTotal = false
                        abrirSinLeer(currentBaseAmount())
                    }
                }
            }
            return true
        }
        cerradoPorElTotal = true
        _state.value = PaymentFlowState.Loading
        viewModelScope.launch {
            val fallo = runCatching { areaTicketRepository.cancel(soloSi = apartado.id) }.exceptionOrNull()
            val codigo = (fallo as? com.avoqado.pos.areatickets.data.AreaTicketException)?.code
            // Otra caja ya le abonó y esta copia no lo sabía: se relee y no se sigue, porque el importe de este cobro es de antes del abono
            // (Codex r7 #2). El siguiente «Cobrar» (el aviso del carrito o «Pedidos», que vuelve a leer la cuenta) ya va por el saldo.
            val conAbono = codigo == "CHECKOUT_HAS_PAYMENT"
            if (conAbono) runCatching { areaTicketRepository.refresh(objetivo = apartado) }
            if (otraVenta(venta)) return@launch
            noSeCobra(
                when {
                    fallo == null -> com.avoqado.pos.pos.presentation.cart.COBRO_DE_VALES_SOLTADO
                    conAbono -> VALES_CON_ABONO
                    codigo == CancelacionDeCobro.ORDER_CANCEL_BLOCKED_BY_TERMINAL_CHARGE -> CancelacionDeCobro.COBRO_EN_CURSO_BLOQUEA_CUENTA
                    else -> fallo.message ?: com.avoqado.pos.areatickets.data.CAMBIO_DE_VALES_SIN_CONFIRMAR
                },
            )
        }
        return true
    }

    /** Por qué esta venta de vales no se cobra tal como está, si continúa la orden [ordenQueContinua]; null = sí se cobra. */
    private fun motivoParaNoCobrarLosVales(checkout: AreaTicketCheckout, ordenQueContinua: String?): String? = when {
        checkout.status in setOf("PAYMENT_PENDING", "RECONCILIATION_REQUIRED") ->
            "Este cobro sigue en confirmación. No vuelvas a cobrar; revisa el estado del pago."
        checkout.order != null && checkout.order.id != ordenQueContinua && checkout.tieneAbono() -> VALES_CON_ABONO
        else -> null
    }

    /** hz:afea9bc6:D7: la lectura de los vales con que abre el cobro. Se suelta al salir o al empezar otra venta: ya no abre nada. */
    private var lecturaDeLosVales: kotlinx.coroutines.Job? = null

    private var revisionDeLaCita: kotlinx.coroutines.Job? = null

    /**
     * hz:62375354:D5: la cita de este cobro que el SERVIDOR dijo que se cobra en otra cuenta (el aviso temprano o el rechazo del alta),
     * con su texto. Sigue tras «Volver al carrito»: la ventana «¿Vaciar carrito?» no debe decir que la clase queda SIN cobro. El
     * siguiente «Cobrar» la borra y vuelve a preguntar.
     */
    data class CitaEnOtraCuenta(val reservationId: String, val motivo: String)

    private val _citaEnOtraCuenta = MutableStateFlow<CitaEnOtraCuenta?>(null)
    val citaEnOtraCuenta: StateFlow<CitaEnOtraCuenta?> = _citaEnOtraCuenta.asStateFlow()

    /** La cita del carrito de este cobro, para saber de quién es un rechazo del alta por la cita. */
    private var reservaDelCobro: String? = null

    private fun soltarLaRevisionDeLaCita() {
        revisionDeLaCita?.cancel()
        revisionDeLaCita = null
        lecturaDeLosVales?.cancel()
        lecturaDeLosVales = null
    }

    /**
     * 🔴 DINERO (hz:62375354:D2). La cita de este carrito pudo cobrarse en otra cuenta con el carrito abierto. Antes la cajera elegía
     * «Efectivo», recibía el billete y hasta el final se enteraba. Se pregunta al abrir el cobro y un «no» sale como «No se cobró».
     *
     * Corre aparte: el cobro no la espera. Se suelta cuando la cajera toca una forma de pago ([toqueDeLaCajera]: desde ahí puede haber
     * una hoja, un PIN o un cobro en camino que el aviso no debe pisar), al salir o al empezar otra venta. Con el aviso en pantalla
     * el cobro queda cerrado y no se ha recibido, creado ni apartado nada. Quien decide de verdad es crear la venta.
     */
    private fun revisarLaCitaAntesDeCobrar(cart: CartState) {
        val reserva = cart.reservationId?.takeIf { it.isNotBlank() } ?: return
        if (createdOrderId != null || !(hasProductItems(cart) || esVentaRapidaDividida(cart))) return
        if (connectivityMonitor?.isFullyConnected == false) return
        val venta = ventaEnCurso
        revisionDeLaCita = viewModelScope.launch {
            // Si la cuenta que estorba es la de una venta que esta caja está cancelando en este momento, el aviso es cierto en ese
            // instante y la cajera vuelve a cobrar en cuanto termine: no se filtra (decisión A del 17-dic, ver la promesa).
            val personas = cart.personasQueViajan?.let { it to cart.lugaresDeLaCita }
            val (motivo, codigo) = orderRepository.motivoParaNoCobrarLaCita(reserva, personasYLugares = personas) ?: return@launch
            val estado = _state.value
            val sinElegir = estado is PaymentFlowState.CollectingTip || estado is PaymentFlowState.SelectingPaymentMethod ||
                lecturaDeLosVales?.isActive == true
            if (otraVenta(venta) || !sinElegir || isProcessingPayment) return@launch
            lecturaDeLosVales?.cancel() // el aviso de la cita manda: comprobar los vales ya no abre el cobro
            Log.w("💳", "La cita $reserva ya no se cobra: $motivo")
            cerradoPorElTotal = true
            if (codigo != LA_CITA_CAMBIO_DE_PERSONAS) _citaEnOtraCuenta.value = CitaEnOtraCuenta(reserva, motivo)
            _state.value = PaymentFlowState.Error(message = motivo, source = PaymentErrorSource.RECHAZADO, soloVolverAlCarrito = true)
        }
    }

    /**
     * hz:62375354:D2: el SERVIDOR no creó la venta. Si fue porque la cita ya se cobró o se cobra en otra cuenta (otra caja ganó en ese
     * segundo), nada falló: «No se cobró», sin «Reintentar» (daría lo mismo). [conDineroEnMano]: el cliente pudo pagar ya (billete,
     * transferencia) y la venta no nació; qué hacer con él lo dice el motivo («cóbrala ahí», «no se cobra otra vez»).
     */
    private fun errorAlCrearLaOrden(error: Throwable, conDineroEnMano: Boolean): PaymentFlowState.Error {
        val sinTexto = "Error al crear la orden"
        // hz:afea9bc6:D9: el corte de la conexión trae un texto en inglés con la dirección del servidor.
        val texto = if (error is java.io.IOException) com.avoqado.pos.core.data.network.ServerErrorText.humanize(error, sinTexto) else error.message ?: sinTexto
        val codigo = (error as? com.avoqado.pos.payment.data.OrderRepository.ServerException)?.codigo
        // hz:3d4be3d8:D3: la firma del descuento no se reconoce: repetir da el mismo «no». Se quita en el carrito y se vuelve a cobrar.
        if (codigo == DESCUENTO_SIN_COMPROBAR) return PaymentFlowState.Error(message = texto, source = PaymentErrorSource.RECHAZADO)
        if (codigo !in CODIGOS_DE_CITA_YA_COBRADA) return PaymentFlowState.Error(message = texto, source = PaymentErrorSource.SERVER)
        // D5: también para «¿Vaciar carrito?». Si sólo cambió de personas no hay otra cuenta: al vaciar, la clase sí queda SIN cobro.
        if (codigo != LA_CITA_CAMBIO_DE_PERSONAS) reservaDelCobro?.let { _citaEnOtraCuenta.value = CitaEnOtraCuenta(it, texto) }
        return PaymentFlowState.Error(
            message = if (conDineroEnMano) "$texto $NO_QUEDO_REGISTRADO" else texto,
            source = PaymentErrorSource.RECHAZADO,
        )
    }

    /** Primer paso del cobro según la configuración de la TPV (propina → método; las estrellas van ya pagado). */
    /**
     * hz:14c40593:D13: sin red no hay lista de pagos. Si según la tablet falta menos que al elegir la propina de toda la cuenta, se quita y se
     * dice; si no, sigue puesta. Los dos caminos sin red pasan por aquí (auditoría r3).
     */
    private fun abrirSinLeer(faltaCents: Int) {
        preparacionDeMesa.value.takeIf { faltaCents < (it.propinaSobreCents ?: 0) }?.let { quitarPropina(it, "La cuenta bajó") }
            ?.let { _avisoPagoMixto.value = it }
        enterInitialState(faltaCents)
    }

    /**
     * Al volver a una mesa, su propina y sus pagos preparados ya se eligieron, y con un abono la propina se agrega con su botón; con el saldo
     * guardado en la tablet nunca se ofrece.
     */
    private fun propinaYaVista(): Boolean =
        aperturaMixta?.saldoLocal == true || (aperturaMixta != null && (estadoDeLaCuenta.value?.pagadoCents ?: 0) > 0) ||
            preparacionDeMesa.value.let { it.propinaPendienteCents > 0 || it.pagos.isNotEmpty() }

    /** [amount] va sin propina: si la mesa ya traía una, se suma aquí. */
    private fun enterInitialState(amount: Int) {
        if (cuentaDeTarjetas.value || !origenDelCobro.pideCalificacionYPropina) {
            // La cuenta de tarjetas de regalo no pide propina. Rappi 2b: la propina ya viene en el pedido; pedir otra sumaría una segunda. Directo al método (sólo efectivo).
            _state.value = PaymentFlowState.SelectingPaymentMethod(amount + currentTipCents)
        } else if (settings.showTipScreen && !propinaYaVista()) {
            _state.value = PaymentFlowState.CollectingTip(amount)
        } else {
            _state.value = PaymentFlowState.SelectingPaymentMethod(amount + currentTipCents)
        }
    }

    // MARK: - Máquina de efectivo (C5)

    /** El `PAGADO` de la máquina que cobró ESTA venta (o el que confirmó un gerente): lo leen el cajón y el ticket. */
    private var cierreDeLaMaquina: com.avoqado.pos.maquina.CierreEnPantalla? = null

    /** R4-5: con la máquina activa en esta PC, el punto común de cobro sólo cobra con la máquina o con tarjeta. */
    private fun conMaquina(): Boolean = maquina?.activa == true

    /**
     * La venta en pantalla, como la ve la máquina. «Nueva» = la máquina la puede cobrar: sin orden en el SERVIDOR (la orden nace
     * con el cierre, R4-1), sin mesa, sin dividir, del cobro de siempre y sin vales ni cuenta de tarjetas.
     */
    private fun ventaParaLaMaquina(cart: CartState): com.avoqado.pos.maquina.VentaEnPantalla? {
        val venue = secureStorage.venueId?.takeIf { it.isNotBlank() } ?: return null
        return com.avoqado.pos.maquina.VentaEnPantalla(
            venueId = venue,
            // Codex código r1 #2: la de la copia guardada si de ahí vino: «Restaurar» no abre una venta nueva para la máquina.
            llaveDeVenta = cart.llaveParaLaMaquina,
            conProductos = hasProductItems(cart),
            ventaNueva = createdOrderId == null && mesaDelCobro == null && esPagoCompleto() && sesionDelCobro == null &&
                origenDelCobro == com.avoqado.pos.payment.domain.OrigenDelCobro.NORMAL && !cuentaDeTarjetas.value,
            // Codex código POS r7 #1: la venta mandó alguna vez una tarjeta a la terminal (pegajoso; sustituye la lista de pendientes
            // por su llave, que vencía a los 10 min).
            intentoConTarjeta = cart.intentoConTarjeta,
            // Decisión A (Codex código POS r5 #2, r6 y r8 #2): todo carrito que no nació vacío en esta caja —«Restaurar», «Venta por
            // recuperar», la foto de un rechazo de saldo, de cualquier versión— nunca va a la máquina: su tarjeta pudo salir con otra versión
            // o aprobarse hace más de su ventana, y la lista ya no lo sabría.
            restaurada = cart.vinoDeCarritoGuardado || !cart.nacioEnEstaCaja,
            // Decisión B (Codex código POS r6): una reserva o una clase se cobra en caja o con tarjeta, con o sin red.
            conReserva = !cart.reservationId.isNullOrBlank(),
            conDescuento = com.avoqado.pos.maquina.pedidoConDescuento(org.json.JSONObject(pedidoParaLaMaquina(cart))),
        )
    }

    /** El MISMO cuerpo de `POST /orders` que la cola. */
    private fun pedidoParaLaMaquina(cart: CartState): String = buildOrderRequest(cart).let { r ->
        OrderRepository.buildCreateOrderPayload(
            request = r,
            staffId = selectedStaffId(),
            customerId = attachedCustomerId,
            orderType = r.orderType ?: "TAKEOUT",
            // R5#4: el premio pendiente viaja para que la máquina (y el SERVIDOR) lo vean y no cobren.
            stampRewardId = cart.pendingStampRewardId,
            rating = currentRating,
        )
    }

    /**
     * «Efectivo en la máquina» (C5). Arma el MISMO cuerpo de `POST /orders` que la cola y se lo da a la máquina: ella lo cotiza y,
     * si se puede, lo congela en `cobros_en_maquina` ANTES del `paycash`. La orden NO se crea aquí (R3#1): viaja con el cierre.
     * No pide caja ni toca el cajón.
     */
    fun cobrarConMaquina() {
        if (cerradoPorElTotal) return // D7
        val caja = maquina ?: return
        val vista = caja.vista.value ?: return
        val cart = cartState ?: return
        if (_state.value !is PaymentFlowState.SelectingPaymentMethod || isProcessingPayment || !vista.fila.habilitada) return
        // Codex código POS r7 #1 y r8 #2: el carrito VIVO, al tocar, con LA regla de qué venta nunca va a la máquina (la fila pudo pintarse
        // antes de que saliera la tarjeta, o el cobro cambió de carrito tras un rechazo de saldo). Se vuelve a abrir la vista para que diga por qué.
        val enVivo = ventaParaLaMaquina(cart) ?: return
        if (enVivo.motivoSinMaquina != null) return caja.abrir(enVivo)
        val venueId = secureStorage.venueId?.takeIf { it.isNotBlank() } ?: return
        val pedido = pedidoParaLaMaquina(cart)
        // Codex código r1 #14: los renglones del ticket de la caja, por si no hay red para cotizar (con red mandan los del SERVIDOR). Codex
        // código POS r4 #11: con el IVA aparte y quién atendió del MISMO papel, para que el ticket armado de la fila salga igual.
        val papel = papelDelCobro(currentBaseAmount(), cobrado = currentBaseAmount())
        val venta = com.avoqado.pos.maquina.VentaPorCobrar(
            venueId, cart.llaveParaLaMaquina, pedido, currentBaseAmount(), currentTipCents,
            renglonesLocales = com.avoqado.pos.maquina.renglonesParaCongelar(papel.renglones),
            impuestoAgregadoCents = papel.impuestoAgregado, atendio = atendioDelCobro(cart),
        )
        // Codex código r1 #1: la venta queda apartada en ESTE toque, antes de pedir el turno o cotizar: la tarjeta (F4) ya no sale.
        if (!caja.apartar()) return
        toqueDeLaCajera() // D7 v16: la máquina es otra forma de pago
        selectedMethod = PaymentMethod.CASH
        manualMethod = null
        selectedTender = null
        viewModelScope.launch { caja.cobrar(venta) }
    }

    /**
     * El `PAGADO` de la máquina: la venta queda cobrada en efectivo (el cajero no tecleó nada: lo dijo la máquina), en la cola
     * propia de la máquina, y sale su ticket. Una sola vez por folio ([com.avoqado.pos.maquina.CajaConMaquina]).
     */
    private fun alPagarEnLaMaquina(c: com.avoqado.pos.maquina.CierreEnPantalla) {
        if (_state.value !is PaymentFlowState.SelectingPaymentMethod) return
        selectedMethod = PaymentMethod.CASH
        manualMethod = null
        selectedTender = null
        lastCashTenderedCents = c.creditCents
        cierreDeLaMaquina = c
        // Codex código r1 #17: el folio de la comanda es el de la orden que nace con el cierre (`maquina-<folio>`, como la arma el
        // SERVIDOR): con él la estación «sólo pantalla» recibe la entrega por WiFi y el papel de respaldo queda marcado.
        externalIdDeLaVenta = "maquina-${c.referenceCC}"
        _state.value = PaymentFlowState.Success(
            totalAmount = c.dueCents,
            method = PaymentMethod.CASH,
            changeAmount = c.changeDispensedCents,
            isQueued = true,
            colaDelCobro = com.avoqado.pos.payment.data.model.ColaDelCobro.Maquina(c.referenceCC),
        )
        autoPrintAfterPayment(PaymentMethod.CASH, c.changeDispensedCents)
    }

    fun abrirPropinaDesdeElCobro() {
        val cuenta = estadoDeLaCuenta.value?.takeIf { it.esRepartible() } ?: return
        if (_state.value !is PaymentFlowState.SelectingPaymentMethod || !puedePrepararOtraParte()) return
        _state.value = PaymentFlowState.CollectingTip(cuenta.faltaCents)
    }

    fun cerrarPropina() {
        submitTip(if (estadoDeLaCuenta.value?.esRepartible() == true) currentTipCents else 0)
    }

    fun submitTip(tipCents: Int) {
        // 🔴 MONEY: un toque tardío del cliente NO puede cambiar la propina con
        // el cajero ya en método de pago / efectivo / terminal — cambiaría el
        // total por debajo de una pantalla que ya mostraba otro.
        if (_state.value !is PaymentFlowState.CollectingTip || aplazarCobroHastaLeerLaMesa()) return
        if (estadoDeLaCuenta.value?.esRepartible() == true) {
            val plan = preparacionDeMesa.value
            if (preparacionLegible && plan.propinaPendienteCents != tipCents &&
                !guardarPreparacion(plan.copy(propinaPendienteCents = tipCents, numerosAutorizados = emptyList(),
                    saldoBaseEsperadoCents = null, pagosAntesIds = emptySet(),
                    // Los pagos que ya había al elegirla: uno que aparezca después la quita ([quitarPropinaSiOtroCobro]).
                    propinaSobreCents = estadoDeLaCuenta.value?.faltaCents,
                    pagosVistosIds = if (plan.pagos.isEmpty()) estadoDeLaCuenta.value?.pagos.orEmpty().idsDePagos() else plan.pagosVistosIds))
            ) return
            limpiarMontoDeParte()
        }
        currentTipCents = tipCents
        val amount = currentBaseAmount()
        faltabaAlElegirSinLeer = amount.takeIf { estadoDeLaCuenta.value == null }

        _state.value = PaymentFlowState.SelectingPaymentMethod(amount + tipCents)
    }

    /**
     * hz:a5bfa5e4:D7 + hz:7fab3d27:D1: quien PINTA la pantalla del cliente recibe sus toques ([mirrorToCustomerDisplay]): lo que se ve y
     * lo que responde son siempre del mismo cobro. Antes se tomaban en el init y ganaba el último cobro CREADO: «Regresar saldo»
     * (`hiltViewModel(key = "regreso-<orden>")`, nace al abrir una cuenta abierta y nunca cobra) se quedaba con la propina
     * del cliente hasta reiniciar la app. Son los MISMOS métodos del cajero: dos superficies, un camino.
     */
    private fun tomarLosToquesDelCliente() {
        // D7 (Codex r4/r5): sólo «Sin propina» o una opción de ESTE cobro. Así una propina nunca se cobra con la base de otra venta.
        customerDisplay.onTipPicked = { cents -> if (cents == 0 || opcionesDePropinaDelCliente().any { it.tipCents == cents }) submitTip(cents) }
        customerDisplay.onWhatsAppSubmit = { sendReceiptWhatsApp(it) }
        customerDisplay.onEmailSubmit = { sendReceiptEmail(it) }
    }

    // MARK: - hz:7fab3d27:D1 · la pantalla del cliente es del cobro que la cajera tiene a la vista

    /** La pantalla de cobro se montó. */
    fun alAparecer() = customerDisplay.aparece(this)

    /** La pantalla de cobro se fue; el cobro puede seguir vivo (una terminal que todavía no contesta). */
    fun alDesaparecer() = customerDisplay.desaparece(this)

    /**
     * Se volvió a este cobro sin que empezara de nuevo (la misma apertura), o se cerró el que estaba encima. Un «Gracias» que el cliente
     * ya vio no regresa: revivía el formulario del ticket ya enviado y tapaba el de quien acaba de pagar (Codex r2 #5, r5 #2).
     */
    override fun volverALaVista() {
        val st = _state.value
        if (!yaEnsenoSuGracias(st)) mirrorToCustomerDisplay(st)
    }

    private fun yaEnsenoSuGracias(st: PaymentFlowState) = st is PaymentFlowState.Success && ultimoPintado is PaymentFlowState.Success

    /** Después de la X: en «Cobrar» el carrito ya repintó y no hay nada que quitar; en las demás nadie lo hacía. */
    fun quitarBotonesDelCliente() = customerDisplay.quitarBotones()

    /** Las opciones de propina que ve el cliente, ya en centavos, con la MISMA base del cajero. */
    private fun opcionesDePropinaDelCliente(): List<com.avoqado.pos.customerdisplay.TipOption> =
        currentTipPercentageBaseCents().let { base ->
            settings.tipSuggestions.map { com.avoqado.pos.customerdisplay.TipOption(it, tipCentsForPercent(base, it)) }
        }

    fun currentTipPercentageBaseCents(): Int {
        return estadoDeLaCuenta.value?.takeIf { it.esRepartible() }?.baseDeLaPropinaCents(tableSession.pagosDeLaMismaPersona)
            ?: computeTipPercentageBaseAmount(currentBaseAmount())
    }

    fun elegirEfectivoMixto(montoCents: Int, tecleado: Boolean = false) =
        selectPaymentMethod(PaymentMethod.CASH, montoCents, montoEfectivoTecleado = tecleado)

    internal fun elegirEfectivoExactoMixto(montoCents: Int) {
        if (impideEntradasLegadasDePreparacion) return
        val cuenta = estadoDeLaCuenta.value?.takeIf { it.esRepartible() } ?: return
        val totalSinRed = montoCents == totalDelSelectorSinRed()
        if (conMaquina() || (!totalSinRed && !parteVisiblePuedeElegirMedio(cuenta, montoCents))) return
        if (!prepararParteParaElMedio(montoCents, llevaPropina = true, esEfectivo = true, permiteTotalSinRed = totalSinRed) {
                elegirEfectivoExactoMixto(montoCents.coerceAtMost(cuenta.faltaCents))
            }) return
        montoDeParte = montoDeParte?.copy(elegidoEnPagoMixto = true)
        confirmCashPreset(efectivoACobrar(montoCents).first)
    }

    internal val recibidoInicialMixtoCents: Int? get() = montoDeParte?.recibidoInicialCents

    fun recepcionMixtaPreparada(): Boolean =
        _state.value is PaymentFlowState.CollectingCashAmount && montoDeParte?.elegidoEnPagoMixto == true

    internal fun recepcionMixtaEsUltima(): Boolean =
        recepcionMixtaPreparada() && liquidaLaCuenta(currentBaseAmount())

    private fun interrumpirRecepcionParcialSinRed(): Boolean {
        if (!sinConexionDePagoMixto() || !recepcionMixtaPreparada() || recepcionMixtaEsUltima()) return false
        val monto = montoDeParte?.montoCents ?: return false
        limpiarMontoDeParte()
        selectedMethod = null
        lastCashTenderedCents = null
        _avisoPagoMixto.value = ABONO_SIN_CONEXION
        _state.value = PaymentFlowState.SelectingPaymentMethod(monto)
        return true
    }

    private fun totalDelSelectorSinRed(): Int? {
        if (!sinConexionDePagoMixto() || aperturaMixta == null ||
            _state.value !is PaymentFlowState.SelectingPaymentMethod || bloquearCobroMixto()
        ) return null
        return estadoDeLaCuenta.value?.takeIf { it.esRepartible() }?.let { it.faltaCents + currentTipCents }
    }

    fun cerrarRecepcionMixta() {
        if (_state.value !is PaymentFlowState.CollectingCashAmount || bloquearCobroMixto()) return
        val cuenta = estadoDeLaCuenta.value?.takeIf { it.esRepartible() } ?: return
        limpiarMontoDeParte()
        selectedMethod = null
        _state.value = PaymentFlowState.SelectingPaymentMethod(cuenta.faltaCents + currentTipCents)
    }

    fun selectPaymentMethod(method: PaymentMethod, montoMixtoCents: Int? = null, montoEfectivoTecleado: Boolean = false) {
        if (cerradoPorElTotal) return // D7
        if (bloquearSinVentas()) return
        if (impideEntradasLegadasDePreparacion) return
        val caja = maquina?.takeIf { conMaquina() }
        if (caja != null) {
            // R4-5: el efectivo de esta PC es sólo el de la máquina. R2#1: con un intento de ESTA venta en la máquina (abierto, en
            // duda o terminado), tampoco tarjeta: se lee el disco, no la pantalla.
            if (method == PaymentMethod.CASH) return
            toqueDeLaCajera(esTarjeta = method == PaymentMethod.CARD) // D7 v17: otro medio elegido
            // Codex código r1 #1: tras leer el disco se vuelve a preguntar, síncrono, si la máquina la apartó mientras tanto.
            val sigueElToque = vigenciaDelToqueMixto()
            viewModelScope.launch {
                if (!caja.bloqueaLaTarjeta() && !caja.apartadaAhora() && sigueElToque()) elegirMetodo(method, montoMixtoCents, montoEfectivoTecleado)
            }
            return
        }
        toqueDeLaCajera(esTarjeta = method == PaymentMethod.CARD) // D7 v17: otro medio elegido
        siLaVentaNoEsperaALaMaquina { elegirMetodo(method, montoMixtoCents, montoEfectivoTecleado) }
    }

    /**
     * Codex código r2 H1: con la máquina apagada, desemparejada o en otra sucursal, una venta que tiene en disco un intento abierto, en
     * duda o pagado NO se cobra por ningún medio (sería cobrarla dos veces): se lee el disco, nunca la casilla. Sin máquina en esta PC
     * (una tableta) [accion] corre como hoy, sin leer nada.
     */
    private fun siLaVentaNoEsperaALaMaquina(accion: () -> Unit) {
        val caja = maquina?.takeIf { it.revisarSinMaquina } ?: return accion()
        val sigueElToque = vigenciaDelToqueMixto()
        viewModelScope.launch { if (!caja.ventaBloqueadaEnDisco() && sigueElToque()) accion() }
    }

    /**
     * 🔴 D7 v16-v19 (r17 #1): el número del último toque de forma de pago de la CAJERA. Lo suben sólo sus entradas (elegir un medio, una
     * hoja de «Ya pagó de otra forma» o «Personalizado», «Tarjeta de regalo», la máquina) y las salidas del cobro; las continuaciones de
     * un toque lo conservan. Un toque que vuelve del disco sólo sigue si nadie lo subió: el último manda y una salida los anula todos.
     */
    private var generacionDeToques = 0L
    val toqueActual: Long get() = generacionDeToques
    /** Una salida del cobro: ningún toque pendiente sigue. */
    fun anularToquesPendientes() { generacionDeToques++ }
    /** v21 (r22 #4): un toque de forma de pago de la cajera. Con un cobro ya en curso no sube: ese toque se descarta y no anula al válido. */
    fun toqueDeLaCajera(esTarjeta: Boolean = false) {
        if (isProcessingPayment) return
        soltarLaRevisionDeLaCita()
        generacionDeToques++
        // D1: otro medio elegido: la venta conservada ya no espera «Reintentar tarjeta» ni se borra al salir (como tras un rechazo).
        if (!esTarjeta) cobroConservado = null
    }

    private fun vigenciaDelToqueMixto(): () -> Boolean {
        // D7 (r11 #4, r12 #5): el toque es de ESTA apertura; si se abrió otro cobro o éste se cerró por el total, ya no vale.
        val apertura = ventaEnCurso
        val mio = generacionDeToques
        // D7 r16 #1 y #2: también sin foto, el toque vale sólo si la pantalla y el cobro siguen donde estaban al tocar. Un «Tarjeta» que
        // vuelve del disco después de registrar «Transferencia», o el segundo toque de efectivo de un doble toque, ya no actúan.
        val faseDelToque = _state.value
        val procesandoAlTocar = isProcessingPayment
        val foto = capturarParteMixta(createdOrderId, secureStorage.venueId.orEmpty())
            ?: return {
                mio == generacionDeToques && !otraVenta(apertura) && !cerradoPorElTotal && estadoDeLaCuenta.value?.esRepartible() != true &&
                    faseDelToque === _state.value && procesandoAlTocar == isProcessingPayment
            }
        val revision = tableSession.revisionActual()
        val sesion = secureStorage.generacion
        val fase = _state.value
        val parte = montoDeParte
        val forma = selectedMethod
        val recibido = lastCashTenderedCents
        // Abrir y cerrar la propina puede volver a mostrar el mismo total con una fase nueva.
        return vigente@{
            if (mio != generacionDeToques || otraVenta(apertura) || cerradoPorElTotal) return@vigente false
            if (bloquearCobroMixto() || fase !== _state.value || parte !== montoDeParte || forma != selectedMethod ||
                recibido != lastCashTenderedCents || !foto.sigueVigente() || sesion != secureStorage.generacion
            ) return@vigente false
            revalidarSaldoDelToque(foto, revision)
        }
    }

    private fun revalidarSaldoDelToque(foto: IntentoDeParteMixta, revision: Long): Boolean {
        if (foto.cuenta === estadoDeLaCuenta.value && revision == tableSession.revisionActual()) return true
        pedirLecturaDelPagoMixto(LecturaMixta.SALDO_CAMBIO)
        return false
    }

    private fun elegirMetodo(method: PaymentMethod, montoMixtoCents: Int?, montoEfectivoTecleado: Boolean) {
        if (cancelandoEstaVenta()) return
        if (bloquearCobroMixto() || (aperturaMixta != null && isProcessingPayment)) return
        // D5 · B1: la mesa cobrada por la cola de mesas nunca va a la terminal, aunque vuelva la red ([motivoSinTarjeta]).
        if (method == PaymentMethod.CARD && (!origenDelCobro.permiteTarjeta || ventaRapidaEnCero() || vaPorLaColaDeMesas(mesaDelCobro?.orderId))) return
        if (bloquearCuentaSinRed() || aplazarCobroHastaLeerLaMesa()) return
        val cuenta = estadoDeLaCuenta.value?.takeIf { it.esRepartible() }
        val totalSinRed = totalDelSelectorSinRed()?.takeIf {
            method == PaymentMethod.CASH && (montoMixtoCents == null || montoMixtoCents == it)
        }
        if (montoMixtoCents != null && totalSinRed == null &&
            !parteVisiblePuedeElegirMedio(cuenta, montoMixtoCents, method == PaymentMethod.CASH)
        ) return
        if (cuenta != null && (!sinConexionDePagoMixto() || totalSinRed != null)) {
            when (method) {
                PaymentMethod.CARD -> {
                    val monto = montoMixtoCents ?: montoParaElegirForma(cuenta)
                    if (!prepararParteParaElMedio(monto, llevaPropina = true, esEfectivo = false) {
                            selectPaymentMethod(method)
                        }) return
                }
                PaymentMethod.CASH -> if (totalSinRed != null || montoMixtoCents != null) {
                    val monto = totalSinRed ?: requireNotNull(montoMixtoCents)
                    val saldoConPropina = cuenta.faltaCents + currentTipCents
                    val cubreElEfectivo = monto >= saldoConPropina ||
                        (montoEfectivoTecleado && cubreSaldoEnEfectivoMixto(monto, saldoConPropina))
                    val aplicado = if (cubreElEfectivo) saldoConPropina else monto
                    if (!prepararParteParaElMedio(aplicado, llevaPropina = true, esEfectivo = true, permiteTotalSinRed = totalSinRed != null) {
                            selectPaymentMethod(method)
                        }) return
                    // El billete tecleado pertenece a este toque, incluso si hubo que esperar la revisión del disco.
                    val recibidoInicial = montoMixtoCents.takeIf { montoEfectivoTecleado && cubreElEfectivo }
                    montoDeParte = montoDeParte?.copy(recibidoInicialCents = recibidoInicial)
                } else if (montoDeParte?.esEfectivo == false || parteMixtaInvalida()) limpiarMontoDeParte()
            }
        }
        if (parteMixtaInvalida()) return
        // Tocar «Tarjeta» o «Efectivo» deja atrás la forma de «Ya pagó de otra forma» que se eligió antes (D7 r15 #1: tras un 409 de
        // precio que regresa a elegir, el comprobante de la tarjeta decía «Transferencia» y perdía marca y últimos 4).
        manualMethod = null
        selectedTender = null
        selectedMethod = method
        val baseAmount = currentBaseAmount()
        val total = baseAmount + currentTipCents

        when (method) {
            PaymentMethod.CASH -> {
                if (montoDeParte?.esEfectivo == true) {
                    montoDeParte = montoDeParte?.copy(elegidoEnPagoMixto = totalSinRed != null || !sinConexionDePagoMixto())
                }
                _state.value = PaymentFlowState.CollectingCashAmount(total)
            }
            PaymentMethod.CARD -> {
                // 🔴 Founder, 25-sep: sólo la MISMA venta espera. La duda de otra venta se avisa y NO frena la tarjeta; la
                // protección contra cobrarla dos veces la sigue dando el servidor, que cerca SU orden en toda terminal.
                // SE LEE LA LISTA VIVA, nunca una copia (Sunmi D3, 21-sep: la copia sobrevivía a su propia causa).
                // Una llave en blanco no es un pendiente: no hay a quién preguntarle por ella.
                val deEstaVenta = terminalPaymentService.pendienteDeLaVenta(ordenEnCurso())
                if (!deEstaVenta.isNullOrBlank()) {
                    esperarCobroDeEstaOrden(deEstaVenta, total, CardChargeDecision.UNDETERMINED_MESSAGE)
                    return
                }
                ofrecerTerminales(total)
            }
        }
    }

    /** Cash preset tapped directly from payment method screen (iOS-style direct confirm) */
    /**
     * Cobro registrado a mano: el dinero NO pasó por Avoqado (terminal ajena,
     * transferencia). null = efectivo. Se limpia en `startPaymentFlow()` para
     * que la SIGUIENTE venta no herede el método de la anterior — un tiempo
     * en que NO se limpiaba ahí hizo que un cobro con tarjeta imprimiera el
     * método manual de la venta previa (y perdiera marca/últimos 4).
     */
    private var manualMethod: com.avoqado.pos.payment.domain.ManualPaymentMethod? = null

    /**
     * Tipo de pago del catálogo del negocio elegido para ESTE cobro ("Uber Eats").
     * Se limpia igual que `manualMethod`, en `startPaymentFlow()`, por la misma razón.
     */
    private var selectedTender: com.avoqado.pos.payment.domain.TenderTypeOption? = null

    /**
     * El mesero declara que ya le pagaron por otro medio. No hay teclado ni
     * cambio: el monto es exactamente el total, así que se cobra de una.
     */
    /** Etiqueta del cobro manual para la pantalla de éxito y el recibo. */
    val manualMethodLabel: String? get() = if (ultimoCobroConSaldo != null) "Tarjeta de regalo" else selectedTender?.name ?: manualMethod?.label

    /**
     * Catálogo del negocio para la hoja de "¿cómo pagó el cliente?".
     *
     * 🔴 Es un StateFlow, NO un getter. Con un getter, Compose no tiene cómo enterarse
     * de que el refresh terminó: al abrir el cobro la caché estaba vacía, la hoja se
     * componía sin tipos y la respuesta llegaba a un valor que nadie volvía a leer —
     * o sea que **la primera venta después de abrir la app nunca veía los tipos del
     * negocio**. Medido en el D3 (2026-08-17). Si lo vuelves a un getter, vuelve el bug.
     */
    val tenderTypes: StateFlow<List<com.avoqado.pos.payment.domain.TenderTypeOption>> =
        tenderTypeRepository.tenderTypes

    private fun parteVisiblePuedeElegirMedio(cuenta: EstadoDeLaCuenta?, montoCents: Int, esEfectivo: Boolean = false): Boolean =
        _state.value is PaymentFlowState.SelectingPaymentMethod && !sinConexionDePagoMixto() &&
            cuenta != null && montoCents > 0 && (esEfectivo || montoCents <= cuenta.faltaCents + currentTipCents)

    private fun cubreSaldoEnEfectivoMixto(montoCents: Int, saldoConPropina: Int): Boolean =
        montoCents >= efectivoACobrar(saldoConPropina).first

    fun confirmManualChoice(choice: com.avoqado.pos.payment.domain.ManualPaymentChoice, montoMixtoCents: Int? = null) {
        if (cerradoPorElTotal) return // D7
        if (impideEntradasLegadasDePreparacion) return
        // Un pedido de plataforma o una cuenta cobrada con la copia (D12) se cobran SÓLO en efectivo puro (la pantalla ni lo ofrece).
        if (origenDelCobro.soloEfectivoPuro) return
        // R4-5: con la máquina, «Ya pagó de otra forma» no existe en esta PC (ni su propina en cero).
        if (conMaquina()) return
        if (isProcessingPayment || bloquearCuentaSinRed() || bloquearCobroMixto()) return
        toqueDeLaCajera() // D7 v17
        siLaVentaNoEsperaALaMaquina { confirmarManual(choice, montoMixtoCents) }
    }

    private fun confirmarManual(choice: com.avoqado.pos.payment.domain.ManualPaymentChoice, montoMixtoCents: Int?) {
        if (aplazarCobroHastaLeerLaMesa()) return
        val cuenta = estadoDeLaCuenta.value?.takeIf { it.esRepartible() }
        val sinRed = sinConexionDePagoMixto()
        val totalSinRed = totalDelSelectorSinRed()
        if (sinRed && cuenta != null && totalSinRed == null) return
        if (montoMixtoCents != null) {
            if (totalSinRed != null && montoMixtoCents != totalSinRed) {
                _avisoPagoMixto.value = ABONO_SIN_CONEXION
                return
            }
            if (totalSinRed == null && !parteVisiblePuedeElegirMedio(cuenta, montoMixtoCents)) return
        }
        if (cuenta != null) {
            val llevaPropina = choice !is com.avoqado.pos.payment.domain.ManualPaymentChoice.Tender || choice.option.captureTip
            val monto = totalSinRed ?: montoMixtoCents ?: montoParaElegirForma(cuenta)
            if (!prepararParteParaElMedio(monto, llevaPropina, esEfectivo = false, permiteTotalSinRed = totalSinRed != null) {
                    confirmManualChoice(choice)
                }) return
        }
        when (choice) {
            is com.avoqado.pos.payment.domain.ManualPaymentChoice.Fixed -> {
                manualMethod = choice.method
                selectedTender = null
            }
            is com.avoqado.pos.payment.domain.ManualPaymentChoice.Tender -> {
                // El server RECHAZA tip>0 en un tipo sin propina; no le mandamos una venta que sabemos que va a rebotar. Pero la propina
                // sólo se quita si la cajera ya lo aceptó (D27): sin eso no se registra ni se borra nada.
                if (cuenta == null && !choice.option.captureTip && currentTipCents > 0) {
                    if (!choice.sinPropina) return
                    // El total que puso el SERVIDOR (cupón, promoción, premio) ya la trae: sin restarla se registraría como venta.
                    serverTotalOverrideCents = serverTotalOverrideCents?.let { currentBaseAmount() }
                    currentTipCents = 0
                }
                manualMethod = null
                selectedTender = choice.option
            }
        }
        selectedMethod = PaymentMethod.CASH
        val total = currentBaseAmount() + currentTipCents
        lastCashTenderedCents = total
        // El saldo conocido queda como propuesta antes de la siguiente espera de caja.
        if (cuenta != null && prepararUltimoPagoDeMesa()) return
        processCashPayment(total)
    }

    fun confirmCashPreset(tenderedCents: Int) {
        if (cerradoPorElTotal) return // D7
        if (impideEntradasLegadasDePreparacion) return
        if (bloquearCobroMixto() || (aperturaMixta != null && isProcessingPayment)) return
        if (interrumpirRecepcionParcialSinRed()) return
        val totalSinRed = totalDelSelectorSinRed()
        if (totalSinRed != null && montoDeParte?.elegidoEnPagoMixto != true) {
            if (tenderedCents < efectivoACobrar(totalSinRed).first ||
                fijarMontoDeLaParte(totalSinRed, llevaPropina = true, esEfectivo = true, permiteTotalSinRed = true) !is RepartoDeParte.Ok
            ) return
            montoDeParte = montoDeParte?.copy(elegidoEnPagoMixto = true)
        }
        manualMethod = null
        selectedTender = null
        selectedMethod = PaymentMethod.CASH
        lastCashTenderedCents = tenderedCents
        toqueDeLaCajera() // D7 v17
        processCashPayment(tenderedCents)
    }

    /** Custom cash amount confirmed from bottom sheet keypad */
    fun confirmCashCustom(tenderedCents: Int) = confirmCashPreset(tenderedCents)

    /**
     * Sonda de disponibilidad: pregunta si hay terminales conectadas para poder
     * deshabilitar "Cobrar con terminal" ANTES de que el cajero lo intente.
     *
     * @param background por defecto SÍ, porque el arranque del cobro la dispara
     * solo — nadie la pidió, y su fracaso no impide nada (falla en abierto: la
     * opción se queda habilitada y el error real sale al enviar). Sólo el enlace
     * "Reintentar", que es un toque explícito sobre esta misma pantalla, la corre
     * en primer plano: ahí el "no" tiene que verse.
     */
    fun probeTerminalAvailability(background: Boolean = true) {
        _terminalAvailability.value = TerminalAvailability.CHECKING
        val consulta = ++consultaDeTerminales
        viewModelScope.launch {
            val result = terminalPaymentService.fetchOnlineTerminals(background = background)
            if (consulta != consultaDeTerminales) return@launch // D7 (r14 #2): una sonda vieja no pisa la lista del cobro nuevo
            when (result) {
                is TerminalListResult.Success -> publicarTerminales(result.terminals)
                is TerminalListResult.Error -> {
                    // Fail OPEN: can't verify (network) shouldn't block a working
                    // terminal — keep the option enabled and let the send-step
                    // surface any real error.
                    _terminalAvailability.value = TerminalAvailability.ERROR
                }
            }
        }
    }

    /**
     * hz:9934d7f6:D2: la terminal que se prende (o que vuelve tras publicar el SERVIDOR) con «No hay terminales conectadas» a la vista se
     * ofrece sola. La corre el propio aviso y sólo mientras se ve. A los 5 min se rinde y queda «Reintentar». No pasa por CHECKING (la fila
     * no parpadea), no cuenta como consulta (nunca le gana a una que pidió el cajero) ni opina sobre la conexión.
     */
    suspend fun esperarQueVuelvaUnaTerminal() {
        kotlinx.coroutines.withTimeoutOrNull(5 * 60_000L) {
            while (true) {
                delay(5_000)
                val consulta = consultaDeTerminales
                val terminales = (terminalPaymentService.fetchOnlineTerminals(background = true, sinOpinar = true) as? TerminalListResult.Success)
                    ?.terminals
                if (terminales.isNullOrEmpty() || consulta != consultaDeTerminales) continue
                publicarTerminales(terminales)
                (_state.value as? PaymentFlowState.SelectingTerminal)?.takeIf { it.sinLista == SIN_TERMINALES_CONECTADAS }
                    ?.let { _state.value = it.copy(sinLista = null) }
                break
            }
        }
    }

    private fun publicarTerminales(terminales: List<OnlineTerminal>) {
        hayListaDeTerminales = true
        _onlineTerminals.value = terminales
        _terminalAvailability.value = if (terminales.isEmpty()) TerminalAvailability.NONE else TerminalAvailability.AVAILABLE
    }

    /**
     * Trae la lista para ELEGIR terminal. Nace del toque "Cobrar con terminal" y
     * su fracaso impide exactamente lo que el cajero pidió, así que NO va marcada
     * como de fondo: aquí el 403 debe verse.
     */
    /**
     * D7 (r13 #2, r14 #2): la consulta de terminales más reciente, sea la sonda del arranque o la del selector; sólo ella escribe la
     * lista, la disponibilidad y «sin lista» (una vieja no tapa ni vacía la lista del cobro nuevo).
     */
    private var consultaDeTerminales = 0

    private fun fetchTerminals() {
        val consulta = ++consultaDeTerminales
        viewModelScope.launch {
            val result = terminalPaymentService.fetchOnlineTerminals()
            if (consulta != consultaDeTerminales) return@launch
            when (result) {
                is TerminalListResult.Success -> {
                    publicarTerminales(result.terminals)
                    // Paridad con iOS (26-sep): sin terminales tampoco es la pantalla de error, que tapaba las líneas ámbar de
                    // otras ventas: se dice en lugar de la lista, con «Reintentar».
                    if (result.terminals.isEmpty()) {
                        (_state.value as? PaymentFlowState.SelectingTerminal)?.let {
                            _state.value = it.copy(sinLista = SIN_TERMINALES_CONECTADAS)
                        }
                    }
                }
                // B7b-5 (QA 26-sep) y N6 (Codex r2): que la lista no cargue NO es «Error en el pago» — esa pantalla tapaba las
                // líneas ámbar de otras ventas. La pantalla se queda, lo dice en lugar de la lista (sin red: que la tarjeta
                // necesita internet) y ofrece «Reintentar».
                is TerminalListResult.Error -> (_state.value as? PaymentFlowState.SelectingTerminal)?.let {
                    _state.value = it.copy(sinLista = if (result.sinRed) textoDeTarjetaSinRed() else result.message)
                }
            }
        }
    }

    // MARK: - Cobros sin confirmar de OTRAS ventas (founder, 25-sep): se avisan, no frenan

    /** La orden de la venta en curso: exactamente la que viaja a `sendPaymentToTerminal(orderId = …)`. Null en un cobro rápido. */
    private fun ordenEnCurso(): String? = createdOrderId

    /**
     * 🔴 El pendiente de ESTA orden frena la tarjeta (la misma cerca que el servidor). Sólo sigue siendo de ESTE flujo el
     * cobro que este flujo mandó (`undeterminedRequestId`, fijado por su propio POST): se consulta como suyo, como antes de
     * este plan. Cualquier otro que se encuentre en la lista se abre SIEMPRE como REVISIÓN («…de esta venta»): confirmarlo
     * jamás da por pagada esta venta. Controlador (26-sep): los importes no distinguen partes ni intentos (2 × $250; la
     * parte 2 de mostrador llega como pago completo), así que no se comparan. Si sí pasó, se dice («El cobro anterior sí
     * se había realizado») y el servidor rechaza un segundo cobro sobre una orden ya pagada. La pantalla fija el cobro
     * del que habla, leído VIVO al elegir tarjeta.
     */
    private fun esperarCobroDeEstaOrden(requestId: String, total: Int, message: String) {
        // H2: ya consta que ESE cobro de esta orden SÍ pasó (sigue en disco su ventana) y no lo mandó este flujo.
        // No se manda otro ni se pregunta: se dice con el texto de siempre, y su «Entendido» en «Cobro anterior resuelto»
        // lo quita. El PROPIO sigue abajo: «Volver a consultar» lo aplica como su pago (pantalla de éxito).
        if (requestId != undeterminedRequestId && terminalPaymentService.yaCobrado(requestId)) {
            val apertura = aperturaMixta
            if (apertura != null) {
                pedirLecturaDelPagoMixto(LecturaMixta.APROBADO_HEREDADO, solicitudAprobada = requestId)
                return
            }
            resolverCobroAnterior(CancelacionDeCobro.COBRO_ANTERIOR_SI_PASO, cobroQueSiPaso = requestId)
            return
        }
        if (requestId == undeterminedRequestId) {
            _state.value = PaymentFlowState.Undetermined(totalAmount = total, message = message)
            return
        }
        cobroEnRevision = CobroEnRevision(requestId, SAME_SALE_CHARGE_PREFIX)
        _state.value = PaymentFlowState.Undetermined(
            totalAmount = total, message = conEncabezado(SAME_SALE_CHARGE_PREFIX, message), fromPreviousSale = true,
        )
    }

    /**
     * A elegir terminal. TODA entrada a esta pantalla pasa por aquí, para que ninguna llegue sin el aviso de las otras
     * ventas — también la que viene de resolver el cobro de ésta. [loRevisado] (D10): cómo quedó el que se fue a revisar; sólo en esta entrada.
     */
    private fun ofrecerTerminales(total: Int, loRevisado: AvisoDeOtroCobro? = null) {
        _avisoDeLoRevisado.value = loRevisado
        _state.value = PaymentFlowState.SelectingTerminal(total)
        fetchTerminals()
        revisarPendientesDeOtrasVentas()
    }

    /**
     * 1. YA, sin red: el aviso sale de la lista guardada — un cobro que SÍ pasó primero (H2: sigue en disco, marcado,
     *    su ventana de 10 min, en TODA venta y tras reiniciar), y la duda más reciente de menos de [VENTANA_AVISO_MS].
     * 2. Consulta un lote de hasta 3 que elige el servicio (H6: los consultados hace más tiempo primero, para que todos
     *    tengan turno). Lo que ya consta como cobrado no se vuelve a consultar.
     * 3. El definitivo, releyendo el disco: la consulta MARCÓ lo que sí pasó y soltó lo que consta como NO cobrado; un fallo
     *    de red deja la entrada como está, y se sigue nombrando. Una revisión obsoleta no publica, y no pierde nada: lo
     *    probado ya quedó en disco para la siguiente.
     */
    private fun revisarPendientesDeOtrasVentas() {
        val turno = ++revisionDeOtrasVentas
        val otras = terminalPaymentService.pendientesDeOtrasVentas(ordenEnCurso())
        publicarAviso(otras)
        loGuardadoMandaSobreLoRevisado()
        val aConsultar = terminalPaymentService.loteDeRevision(otras.filterNot { it.cobrado })
        if (aConsultar.isEmpty()) return
        viewModelScope.launch {
            val consultas = aConsultar.map { it to async { desenlaceSinTragarseLaCancelacion(it.requestId) } }
            val desenlaces = consultas.associate { (ctx, consulta) -> ctx.requestId to consulta.await() }
            if (turno != revisionDeOtrasVentas) return@launch
            // D10: el que se fue a revisar ya tiene desenlace: su línea lo dice en vez de desaparecer.
            _avisoDeLoRevisado.value?.takeIf { !it.yaCobrado }?.let { revisado ->
                when (val desenlace = desenlaces[revisado.requestId]) {
                    is TerminalPaymentResult.Success -> _avisoDeLoRevisado.value = comoQuedo(revisado.requestId, siPaso = true)
                    is TerminalPaymentResult.Error ->
                        _avisoDeLoRevisado.value = comoQuedo(revisado.requestId, siPaso = false, sinConfirmar = desenlace.nadieContesto)
                    else -> Unit
                }
            }
            publicarAviso(
                terminalPaymentService.pendientesDeOtrasVentas(ordenEnCurso())
                    // N3 (Codex r2): lo que ya consta como cobrado no lo esconde el negativo de esta consulta.
                    .filter { it.cobrado || desenlaces[it.requestId] !is TerminalPaymentResult.Error }
                    .map { if (desenlaces[it.requestId] is TerminalPaymentResult.Success) it.copy(cobrado = true) else it },
            )
        }
    }

    /** Cuando esta caja sabe algo nuevo de una tarjeta, lo haya preguntado quien lo haya preguntado. */
    val revisionDeTarjetas: StateFlow<Int> get() = terminalPaymentService.revisionDeTarjetas

    /** hz:15ec4b14:D11: los avisos de «Seleccionar terminal» se vuelven a leer con cada [revisionDeTarjetas], sin red. */
    fun releerAvisosDelSelector() {
        if (_state.value !is PaymentFlowState.SelectingTerminal) return
        publicarAviso(terminalPaymentService.pendientesDeOtrasVentas(ordenEnCurso()))
        loGuardadoMandaSobreLoRevisado()
    }

    /**
     * D10 (Codex r4 y r5): una consulta que nadie publica pudo ya guardar que el revisado SÍ pasó: lo guardado manda sobre la duda. Sale del cobro
     * mismo, no de la lista de avisos: a los 10 min de hecho ya no viene en ella.
     */
    private fun loGuardadoMandaSobreLoRevisado() {
        _avisoDeLoRevisado.value?.takeIf { !it.yaCobrado && terminalPaymentService.contextoDe(it.requestId)?.cobrado == true }
            ?.let { _avisoDeLoRevisado.value = comoQuedo(it.requestId, siPaso = true) }
    }

    /**
     * Pinta el aviso de [pendientes] (el más nuevo primero). H7: un «SÍ pasó» se calla a los 10 min aunque la pantalla siga
     * abierta — un recálculo LOCAL al vencer, sin red (el servicio lo purga del disco al releerlo). P3: una DUDA no vence
     * nunca por reloj, sigue hasta que alguien la resuelva; por eso el vencimiento se calcula sólo con los «SÍ pasó» y,
     * sin ninguno en pantalla, no se programa (así tampoco se republica en bucle).
     */
    private fun publicarAviso(pendientes: List<ContextoDeCobro>) {
        vencimientoDelAviso?.cancel()
        val (primero, segundo) = avisosDe(pendientes)
        _avisoDeOtroCobro.value = primero
        _segundoAviso.value = segundo
        val vence = listOfNotNull(primero, segundo)
            .filter { it.yaCobrado }
            .mapNotNull { aviso -> pendientes.firstOrNull { it.requestId == aviso.requestId }?.desdeMillis }
            .minOrNull()?.plus(VENTANA_AVISO_MS) ?: return
        vencimientoDelAviso = viewModelScope.launch {
            delay((vence - reloj()).coerceAtLeast(0))
            if (reloj() >= vence) publicarAviso(terminalPaymentService.pendientesDeOtrasVentas(ordenEnCurso()))
        }
    }

    /**
     * Las líneas vigentes: un «SÍ pasó» sólo mientras tenga menos de [VENTANA_AVISO_MS] desde el cobro; una duda siempre
     * (P3). Un cobro que SÍ pasó va primero (pudo ser esta misma venta rehecha) y, I-2, la duda más nueva va debajo; sin
     * «SÍ pasó», la duda va sola arriba.
     */
    private fun avisosDe(pendientes: List<ContextoDeCobro>): Pair<AvisoDeOtroCobro?, AvisoDeOtroCobro?> {
        val ahora = reloj()
        val vigentes = pendientes.filter { !it.cobrado || ahora - (it.desdeMillis ?: ahora) < VENTANA_AVISO_MS }
        val siPaso = vigentes.firstOrNull { it.cobrado }?.let {
            AvisoDeOtroCobro(it.requestId, textoCobroQueSiPaso(totalDe(it), esDeEsteCarrito(it)), yaCobrado = true)
        }
        val duda = vigentes.firstOrNull { !it.cobrado }?.let {
            // hz:15ec4b14:D11: si es de este mismo carrito, no se le dice «otra venta».
            AvisoDeOtroCobro(it.requestId, textoCobroSinConfirmar(totalDe(it), it.desdeMillis, ahora, esDeEsteCarrito(it)), yaCobrado = false)
        }
        return if (siPaso != null) siPaso to duda else duda to null
    }

    private fun esDeEsteCarrito(cobro: ContextoDeCobro?): Boolean = cobro?.venta != null && cobro.venta == cartState?.llaveParaLaMaquina

    /** Importe + propina del cobro pendiente; `null` si su contexto no lo guardó (nunca un cero inventado). */
    private fun totalDe(ctx: ContextoDeCobro): Long? =
        ctx.amountCents?.let { (it + (ctx.tipCents ?: 0)).toLong() }

    /** Una consulta que falla no tumba a las demás ni se lee como desenlace; la cancelación del scope SÍ se propaga. */
    private suspend fun desenlaceSinTragarseLaCancelacion(requestId: String): TerminalPaymentResult? =
        try {
            terminalPaymentService.resolveOutcome(requestId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("PaymentFlow", "⚠️ No se pudo revisar el cobro $requestId de otra venta: ${e.message}")
            null
        }

    /**
     * hz:afea9bc6:D5: con la venta ya creada (el aviso del total nuevo, un error de la terminal) el aviso va sin botón, y la cajera la cobra o la
     * cierra con la ✕; en el siguiente «Cobrar» está. Tampoco mientras nace: la respuesta del otro cobro cerraría éste. Con la venta
     * conservada sí: al salir se borra sola. («Revisar ese cobro», de «Terminal ocupada», sí regresa: [hayVentaPorTerminar].)
     */
    fun puedeRevisarOtroCobro(): Boolean =
        !isProcessingPayment && (!ordenCreadaPorEsteFlujo || cobroConservado != null || esCobroDeVales())

    /** «Revisar» en el aviso: la pantalla de siempre sobre ESE cobro de otra venta. Confirmarlo nunca paga ésta. */
    fun revisarCobroDeOtraVenta(requestId: String) {
        if (puedeRevisarOtroCobro()) reconcileThenOffer(
            requestId, currentBaseAmount() + currentTipCents,
            encabezado = if (esDeEsteCarrito(terminalPaymentService.contextoDe(requestId))) SAME_SALE_CHARGE_PREFIX else PREVIOUS_CHARGE_PREFIX,
        )
    }

    /**
     * C1 (fix round 4, m1 de la re-revisión): ¿ese cobro lo mandó ESTA tablet? Está en su lista durable (una duda
     * cuenta aunque su contexto no se pueda leer) o lo soltó este proceso. Entonces su venta puede seguir abierta y el
     * texto sin red no invita al efectivo, igual que desde el aviso. Sólo decide el TEXTO: lo que se guarda o no lo sigue
     * gobernando `ajeno`.
     */
    private fun loConoceEstaTablet(requestId: String): Boolean =
        terminalPaymentService.contextoDe(requestId) != null || requestId in terminalPaymentService.unresolvedRequestIds

    /**
     * C1 (22-oct): «Revisar ese cobro» en «Terminal ocupada». Abre la pantalla de siempre de un cobro sin confirmar sobre
     * el cobro que OCUPA la terminal —con su consulta, «Volver a consultar» y la declaración «Ya revisé la terminal: no se
     * cobró»—. Sólo pregunta: nunca cobra ni paga esta venta.
     *
     * 🔴 Es AJENO (Review Focus #5): casi siempre lo mandó otro aparato. Se muestra, pero no se guarda en la lista durable
     * ni en el aviso de éste. Con alcance `ORDER` es un cobro de ESTA venta y el encabezado lo dice («…de esta venta.»).
     */
    fun revisarCobroQueOcupa() {
        val id = (_state.value as? PaymentFlowState.Error)?.revisarCobroId ?: return
        val deEstaVenta = bloqueadorEnPantalla?.let { it.requestId == id && it.scope == CardChargeDecision.SCOPE_ORDER } == true
        reconcileThenOffer(
            id,
            currentBaseAmount() + currentTipCents,
            encabezado = if (deEstaVenta) SAME_SALE_CHARGE_PREFIX else PREVIOUS_CHARGE_PREFIX,
            ajeno = true,
        )
    }

    /**
     * El cobro sin confirmar del que habla la pantalla: el de otra venta que el cajero abrió con «Revisar», o el de ESTA
     * venta (el que vio esta pantalla o, si el proceso murió, el que la lista durable guarda para su orden).
     */
    private fun cobroSinConfirmarEnPantalla(): String? =
        if ((_state.value as? PaymentFlowState.Undetermined)?.fromPreviousSale == true) cobroEnRevision?.requestId
        else cobroPendienteDeEstaVenta()

    /**
     * hz:ddfcd1d0:D5: en una sucursal que no vende (almacén o ventas apagadas) no se cobra, con o sin red: el dato es de la sesión
     * guardada. Se lee al arrancar y otra vez en cada toque que cobra (Codex r3 #1: la marca pudo llegar con «Cobrar» ya abierto).
     * Gris, no rojo: no falló nada, aquí no se vende. hz:0fa69c17:D1: igual que el 403 del servidor (D9), sin «Reintentar» (daría el mismo
     * aviso: la marca de la sucursal sólo cambia al renovar la sesión) y con «Volver al carrito»; con las ventas apagadas (no almacén)
     * dice también a quién pedirlo, con el mismo texto de la ventana global.
     */
    private fun bloquearSinVentas(): Boolean {
        val aviso = secureStorage.avisoSinVentas?.takeIf { it.isNotBlank() } ?: return false
        _state.value = PaymentFlowState.Error(textoDeSinVentas(aviso), PaymentErrorSource.RECHAZADO)
        return true
    }

    /** hz:0fa69c17:D2: el aviso de «no se vende» que ve la cajera, con a quién pedirlo cuando son ventas apagadas; igual en el cobro y en el saldo. */
    private fun textoDeSinVentas(aviso: String): String =
        if (aviso == AVISO_VENTAS_APAGADAS) com.avoqado.pos.core.data.network.ErrorNotifier.VENTAS_APAGADAS else aviso

    private fun cobroPendienteDeEstaVenta(): String? =
        undeterminedRequestId ?: terminalPaymentService.pendienteDeLaVenta(ordenEnCurso())?.takeIf { it.isNotBlank() }

    fun selectTerminalAndPay(terminalId: String) {
        if (cerradoPorElTotal) return // D7
        if (bloquearSinVentas()) return
        // hz:afea9bc6:D5: un toque de esta pantalla que llega cuando ya se volvió a elegir (otro total) o se revisa otro cobro no manda nada.
        if (_state.value.let { it is PaymentFlowState.SelectingPaymentMethod || (it as? PaymentFlowState.Undetermined)?.fromPreviousSale == true }) return
        if (aperturaMixta != null) {
            if (_state.value !is PaymentFlowState.SelectingTerminal || bloquearCobroMixto() || isProcessingPayment) return
            if (!conMaquina() && estadoDeLaCuenta.value?.esRepartible() == true && sinConexionDePagoMixto()) {
                volverAlTotalSinConexion()
                return
            }
            if (prepararUltimoPagoDeMesa(terminalId = terminalId)) return
        }
        pagarEnTerminalElegida(terminalId)
    }

    /**
     * La cajera ya eligió cancelar y la venta se está borrando: un toque de la pantalla anterior (Esc y F4 juntos, hz:afea9bc6:D5) no
     * cobra ni quita la cancelación de la pantalla. Lo miran los puntos por donde pasa todo cobro: tarjeta, efectivo, saldo y elegir forma.
     */
    private fun cancelandoEstaVenta(): Boolean =
        _state.value is PaymentFlowState.CancelandoCobro || _state.value is PaymentFlowState.CancelacionPendiente

    private fun pagarEnTerminalElegida(terminalId: String) {
        selectedTerminalId = terminalId
        _canPrintOnTerminal.value = true
        confirmPayment()
    }

    fun confirmPayment() {
        if (cerradoPorElTotal) return // D7
        if (cancelandoEstaVenta()) return
        if ((_state.value as? PaymentFlowState.Error)?.sinReintentar == true) return // fase 2, fix round 1 #1
        if (bloquearSinVentas()) return
        // D12: un cobro sólo de efectivo puro nunca manda nada a la terminal (su efectivo va por `processCashPayment`).
        if (origenDelCobro.soloEfectivoPuro) return
        if (isProcessingPayment) return
        if (descartandoApartados) return
        if (bloquearCuentaSinRed() || bloquearCobroMixto() || parteMixtaInvalida()) return
        if (aperturaMixta != null && selectedMethod == PaymentMethod.CASH) {
            processCashPayment(lastCashTenderedCents ?: (currentBaseAmount() + currentTipCents))
            return
        }
        if (aperturaMixta != null && selectedMethod == PaymentMethod.CARD && estadoDeLaCuenta.value == null) {
            // Aunque la red vuelva mientras se lee caja, no se envía una tarjeta iniciada con la semilla sin leer.
            aplazarCobroHastaLeerLaMesa()
            return
        }
        if (esParteMixta(currentBaseAmount()) && sinConexionDePagoMixto()) {
            volverAlTotalSinConexion()
            return
        }
        if (primeroDescartarLosPendientes { confirmPayment() }) return
        if (primeroElPinDeCortesia { confirmPayment() }) return
        // 🔴 Ronda 1 (I3): mandar ESTA venta a la tarjeta es volver a cobrarla por otro método. Antes de la terminal se borran, y se
        // espera, sus apartados de efectivo; si no se pudo, la tarjeta no sale («No se pudo cancelar el cobro…») y la venta sigue
        // con su propiedad. Sin esto, «Salir (queda pendiente)» soltaba el efectivo y se daba por cobrado: venta doble.
        // («Ya pagó de otra forma» pasa por `processCashPayment`: su apartado nuevo ya borra los viejos con `reservarEnLugarDe`.)
        if (selectedMethod == PaymentMethod.CARD && apartadosDeEstaVenta.isNotEmpty()) {
            val generacionAlBorrar = paymentGeneration
            val registrandoUltimo = (_state.value as? PaymentFlowState.Processing)?.registrandoUltimoDeMesa == true
            viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                val borrados = if (registrandoUltimo) borrarApartadosDeEstaVenta() else descartarApartadosDeEstaVenta()
                // Ronda final: sólo si sigue siendo ESTA venta y ESTE método (otra venta pudo empezar mientras se borraba).
                if (generacionAlBorrar == paymentGeneration && selectedMethod == PaymentMethod.CARD) {
                    if (borrados) confirmPayment()
                    else if (registrandoUltimo) {
                        _state.value = PaymentFlowState.Error(MENSAJE_RESERVA_SIN_RETIRAR, PaymentErrorSource.UNKNOWN)
                    }
                }
            }
            return
        }
        val cart = cartState ?: return
        if (detenerSiHayValesSinApartado(cart)) return
        if (comboSinCotizarSale(cart)) return
        isProcessingPayment = true
        // D7 (r10 #2): «Consultar saldo» vuelve a llamar a `startPaymentFlow` con la función vacía; el alta en vuelo usa la suya.
        val resolverCreacion = onCreacionResuelta
        val permisoCapturado = tomarPermisoDeCortesia()
        // N2: un cobro nuevo deja atrás el «Cancelar» que falló; si no, «Reintentar» de SU error cancelaría la venta.
        cancelacionFallida = false
        pagoDeValesSinRespuesta = null // hz:f32fb920:D1: lo deja atrás un intento nuevo
        apartadoDelIntento = null // este intento no aparta efectivo
        val venueCapturado = secureStorage.venueId.orEmpty()
        val actorCapturado = secureStorage.userId.orEmpty()
        val nombreActorCapturado = "${secureStorage.userFirstName.orEmpty()} ${secureStorage.userLastName.orEmpty()}"
            .trim().ifEmpty { secureStorage.userEmail ?: "Staff" }
        val metodoCapturado = selectedMethod
        val manualCapturado = manualMethod
        val tenderCapturado = selectedTender
        val tipCapturado = currentTipCents
        val splitCapturado = _splitType.value
        val pagoCompletoCapturado = esPagoCompleto()
        val llaveCapturada = sessionIdempotencyKey()
        if (!anotarLlaveDePaquetes(llaveCapturada)) return
        val total = currentBaseAmount() + tipCapturado
        // La hora de la venta se captura UNA vez, con el pedido (igual que en `processCashPayment`): la cola la hereda.
        val pedidoCapturado = conTotalQueVioElCliente(buildOrderRequest(cart).copy(createdAtLocal = System.currentTimeMillis()), cart, porFuera = false)
        // D1: el papel de esta parte, con lo demás capturado (null si no es parte de una venta dividida).
        val papelCapturado = papelDeLaParte()
        val ordenCapturada = createdOrderId
        val provisionalCapturada = vaPorLaColaDeMesas(ordenCapturada)
        val valesCapturados = valesDelCobro()
        val permiteColaCapturada = valesCapturados == null && !soloConConexion
        val empleadoCapturado = selectedStaffId()
        val clienteCapturado = attachedCustomerId
        val ratingCapturado = currentRating
        val mesaCapturada = mesaCapturada(venueCapturado)
        val continuaCapturada = continuaVentaPartida
        // Ronda 1 (M1): el `/pay` legado de «Confirmar» en efectivo también es un POST de efectivo: sin «Cancelar» mientras viaja.
        val ultimoDeMesa = (_state.value as? PaymentFlowState.Processing)?.ultimoPagoDeMesa
        _state.value = PaymentFlowState.Processing(total, efectivoEnVuelo = metodoCapturado == PaymentMethod.CASH,
            ultimoPagoDeMesa = ultimoDeMesa)
        // 🔴 La generación con la que entró este cobro. Crear la orden tarda, y en ese rato el
        // cajero puede tocar «Cancelar»: si cuando vuelve la creación la generación cambió, el
        // cobro NO se envía y lo único que queda es cancelar la orden recién creada.
        val generacion = paymentGeneration
        // Ronda final (A3): y si lo que cambió es la VENTA, nada de ésta se escribe en la nueva.
        val venta = ventaEnCurso
        // M1 (revisión de la Task 15): la caja del aparato de ESTA venta, con el resto de lo capturado (otra venta pudo empezar).
        val cajaDelAparatoCapturada = cajaDelAparatoAlConfirmar()

        viewModelScope.launch {
            try {
                val cajaCapturada = cajaAbiertaAlConfirmar(cajaDelAparatoCapturada)
                val preparado = preparacionDeMesa.value.intento?.takeIf { registroEnEstaMesa && it.llave == llaveCapturada }
                if (preparado != null && (preparado.turnoId != cajaCapturada || preparado.operadorId != secureStorage.userId)) {
                    if (generacion == paymentGeneration) detenerPreparacion("Cambió la caja. Revisa la preparación.")
                    return@launch
                }
                // Agregado 4 de la ronda corta, corregido: con TARJETA todavía no hubo dinero; si otra venta empezó mientras se leía la
                // caja, no se crea su orden ni se manda nada. Con EFECTIVO el billete ya está en la mano (R5: lo durable se conserva): la
                // venta sigue con su orden, su cobro y su cola, con su contexto capturado, y no escribe nada en la nueva.
                val conBilleteEnMano = metodoCapturado == PaymentMethod.CASH
                if (otraVenta(venta) && !conBilleteEnMano) return@launch
                // D7 v18-v19 (r19 #3, r20 #3): «Cancelar» o la salida de la pantalla durante la lectura: no se crea nada. Después de
                // `otraVenta`: un intento viejo nunca cierra el cobro de otra venta.
                if (generacion != paymentGeneration && !conBilleteEnMano) {
                    cancelarLoCreadoTrasCancelar(orderId = null)
                    return@launch
                }
                if (valesCapturados != null) {
                    val ordenDeLosVales = materializeAreaTicketCheckout(cart, venta, valesCapturados, venueCapturado) ?: return@launch
                    if (otraVenta(venta) && !conBilleteEnMano) return@launch // ronda final (A3): otra venta en pantalla
                    if (!otraVenta(venta) && generacion != paymentGeneration) {
                        cancelarLoCreadoTrasCancelar(orderId = null)
                        return@launch
                    }
                    val enPantalla = !otraVenta(venta)
                    val cobrar = importeDeLosVales(ordenDeLosVales, total, tipCapturado, pagoCompletoCapturado, cobradoPorFuera(manualCapturado, tenderCapturado), enPantalla)
                    if (enPantalla && !conBilleteEnMano && cobrar > total) {
                        // Codex r3 #2: nada va a la terminal por más de lo que se veía. Se dice y se vuelve a elegir, como en Cobrar.
                        volverAElegirConElTotalNuevo(cobrar)
                        return@launch
                    }
                    if (enPantalla && (conBilleteEnMano || cobrar != total)) {
                        _state.value = PaymentFlowState.Processing(cobrar, efectivoEnVuelo = conBilleteEnMano)
                    }
                    val papel = if (cobrar == total) papelCapturado else papelDeLaParte()
                    processPaymentMethod(cobrar, generacion, tipCapturado, splitCapturado, llaveCapturada, manualCapturado, tenderCapturado, venueCapturado, actorCapturado, nombreActorCapturado, metodoCapturado, pedidoCapturado, ordenDeLosVales.id, empleadoCapturado, clienteCapturado, ratingCapturado, provisionalCapturada, permiteColaCapturada, cajaCapturada, mesaCapturada, papel, cajaDelAparato = cajaDelAparatoCapturada)
                    return@launch
                }
                // D12 · Opción D: la tarjeta de la DUEÑA (y el `/pay` en efectivo) de una cuenta ya abierta pasa por la misma puerta. La
                // tarjeta de otra caja no entra en D (puede durar 330 s y quedar en duda): sigue como hoy.
                if (!ordenCapturada.isNullOrBlank() && continuaCapturada) {
                    val texto = try {
                        pasarLaPuerta(venueCapturado, ordenCapturada, llaveCapturada, continua = true, esTarjeta = metodoCapturado == PaymentMethod.CARD, desdeLaCopia = false)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        com.avoqado.pos.core.data.lan.CuentasEntreCajas.NO_SE_GUARDO
                    }
                    if (texto != null) {
                        if (!otraVenta(venta)) noPasoLaPuerta(texto)
                        return@launch
                    }
                }
                val hasRealProducts = hasProductItems(cart)

                // D2 etapa 2: una venta rápida DIVIDIDA también crea su orden («Otro importe») y las partes le abonan.
                if (hasRealProducts || creaOrden(pedidoCapturado)) {
                    if (ordenCapturada == null) {
                        // Create order only once per payment session.
                        val orderRequest = requireNotNull(pedidoCapturado)
                        val orderExternalId = llaveCapturada
                        // Familia B (rediseño r9): tras leer la caja (suspende), el folio sólo es de ESTA venta si sigue en pantalla.
                        if (!otraVenta(venta)) externalIdDeLaVenta = orderExternalId
                        if (cerradoPorElTotal) return@launch // D7: la orden con premio nace sólo aquí
                        onCreacionIncierta(cart.identidadDeVenta, orderExternalId)
                        if (!otraVenta(venta)) {
                            anotarComboEnviado(cart)
                            // Codex r7 §2: igual que el efectivo. Si la cajera se va con esta llave en duda, se le encarga al coordinador.
                            if (comboEnviado != null) {
                                llaveDelAltaConCombo = orderExternalId
                                venueDelAltaConCombo = venueCapturado
                                resolverDeLaAltaConCombo = resolverCreacion
                            }
                        }
                        val salioAntes = intentoDeAlta(orderExternalId)
                        val orderResult = orderRepository.createOrder(
                            orderRequest,
                            staffId = empleadoCapturado,
                            customerId = clienteCapturado,
                            orderType = cart.orderType,
                            externalId = orderExternalId,
                            // 🔴 El premio viaja EN LA CREACIÓN. El total que devuelva
                            // esta llamada es el que se cobra (`adoptarTotalDelServer`),
                            // así que el descuento tiene que existir antes de que
                            // vuelva. Con una segunda llamada quedaría una ventana con
                            // la cuenta al total completo.
                            stampRewardId = cart.pendingStampRewardId?.takeIf { cart.premioAplica },
                            stampRewardExpectedDiscount = cart.stampRewardCents.takeIf { it > 0 },
                            capturedVenueId = venueCapturado,
                            permisoDeGerente = permisoCapturado,
                            stampRewardVersion = cart.pendingStampReward?.takeIf { cart.premioAplica }?.versionSiEsCombo(),
                            stampRewardSkipParts = cart.partesQueSeSaltan(),
                        )

                        orderResult.fold(
                            onSuccess = { response ->
                                if (otraVenta(venta)) {
                                    // Ronda final (A3): otra venta en pantalla; nada de ésta se escribe en ella.
                                    val ordenDeEstaVenta = response.data?.id
                                    if (conBilleteEnMano && !ordenDeEstaVenta.isNullOrBlank()) {
                                        // Corrección del agregado 4: el efectivo ya está en la mano: su orden se cobra con el contexto de esta
                                        // venta (el total que vio la cajera; el del servidor no se adopta: escribiría en la nueva).
                                        processPaymentMethod(total, generacion, tipCapturado, splitCapturado, llaveCapturada, manualCapturado, tenderCapturado, venueCapturado, actorCapturado, nombreActorCapturado, metodoCapturado, pedidoCapturado, ordenDeEstaVenta, empleadoCapturado, clienteCapturado, ratingCapturado, provisionalCapturada, permiteColaCapturada, cajaCapturada, mesaCapturada, papelCapturado, cajaDelAparato = cajaDelAparatoCapturada)
                                    } else {
                                        // N1: con tarjeta nadie la va a cobrar: se cancela por la vía durable, sin escribir nada en la nueva.
                                        cancelarLaOrdenDeOtraVenta(ordenDeEstaVenta, response.data?.orderNumber, total, venueCapturado, empleadoCapturado, actorCapturado, nombreActorCapturado)
                                    }
                                    return@fold
                                }
                                val orderId = response.data?.id
                                if (orderId.isNullOrBlank()) {
                                    _state.value = PaymentFlowState.Error(
                                        message = "No se pudo obtener la orden creada",
                                        source = PaymentErrorSource.SERVER,
                                    )
                                    return@fold
                                }
                                resolverCreacion(orderExternalId)
                                llavesConAltaEnviada -= orderExternalId
                                createdOrderId = orderId
                                createdOrderNumber = response.data?.orderNumber
                                recordarFolio()
                                ordenCreadaPorEsteFlujo = true
                                alVolverElAlta(response)
                                if (generacion != paymentGeneration) {
                                    // Se canceló mientras se creaba: ni un cobro más, y la orden
                                    // que acaba de nacer se cancela por la vía durable.
                                    cancelarLoCreadoTrasCancelar(orderId)
                                    return@fold
                                }
                                // Fase 2 (r8 #11, r9 #7): la venta ya no se puede cobrar con ESTE cuerpo: ni un peso; se relee y se decide.
                                val premioDelAlta = response.data?.stampReward
                                if (premioDelAlta?.cobrable == false) {
                                    decidirVentaNoCobrable(orderId, generacion)
                                    return@fold
                                }
                                // Fix round 1 #5: una venta con combo sin el importe del SERVIDOR no se cobra con el estimado del carrito.
                                if ((comboEnviado != null || premioDelAlta?.combo == true) && premioDelAlta?.amountDueCents == null) {
                                    decidirVentaNoCobrable(orderId, generacion, sinImporte = true)
                                    return@fold
                                }
                                // 🔴 El servidor cobró otro precio en algunas líneas: el carrito del cobro se
                                // corrige (el descuento de cuenta que viajó queda fijo) y el estimado sale de él.
                                val cambios = cambiosQueCorrigen(orderRequest, response, porFuera = false)
                                val estimado = if (corregirPrecios(cambios, congelar = true)) currentBaseAmount() + tipCapturado else total
                                // La orden ya existe y todavía no se ha tomado
                                // dinero: se cobra lo que dice el server, no el
                                // estimado del carrito. Ver `totalACobrarCents`.
                                val adoptado = adoptarTotalDelServer(orderRequest, response, estimado)
                                if (cambios.isNotEmpty() || totalAntesDelRechazoDePrecio != null) publicarAvisoDePrecio(totalNuevoCents = adoptado)
                                // 🔴 hz:afea9bc6:D5: el paquete terminó o el cupón cambió a media venta. Nada va a la terminal por más de lo
                                // que se veía (un centavo es redondeo). Sólo el premio lo compara el SERVIDOR (409, D7), y no si hay un paquete:
                                // ahí se detiene la caja, haya subido el paquete o se haya caído el premio (hz:afea9bc6:D8, Codex r3, r4 y r5 #1).
                                val nadieLoComparo = response.data?.stampReward == null || orderRequest.items.any { it.promotionRef != null }
                                if (!conBilleteEnMano && adoptado > total + 1 && nadieLoComparo) {
                                    volverAElegirConElTotalNuevo(adoptado, antes = _avisoDePrecio.value.takeIf { cambios.isNotEmpty() })
                                    return@fold
                                }
                                // D1: el papel se vuelve a tomar: sigue siendo ESTA venta, y el servidor pudo corregir sus precios.
                                processPaymentMethod(adoptado, generacion, tipCapturado, splitCapturado, llaveCapturada, manualCapturado, tenderCapturado, venueCapturado, actorCapturado, nombreActorCapturado, metodoCapturado, pedidoCapturado, orderId, empleadoCapturado, clienteCapturado, ratingCapturado, provisionalCapturada, permiteColaCapturada, cajaCapturada, mesaCapturada, papelDeLaParte(), cajaDelAparato = cajaDelAparatoCapturada)
                            },
                            onFailure = { error ->
                                // D14: un 4xx del camino no la resuelve. D7 (r9 #2): lo primero, también tras «Cancelar» o con otra venta: sólo
                                // borra la marca de creación incierta de ESE id.
                                val sinVenta = altaSinVenta(error, orderExternalId, salioAntes)
                                if (sinVenta) resolverCreacion(orderExternalId)
                                if (!otraVenta(venta)) alFallarElAlta(error, sinVenta)
                                if (!otraVenta(venta) && generacion == paymentGeneration && salirPorRechazoDelCombo(error, cart, llaveEnDuda = !sinVenta)) return@fold
                                if (!otraVenta(venta) && generacion == paymentGeneration && ventaConComboCanceladaAlCrear(error)) return@fold
                                // Ronda final (A3): con otra venta en pantalla nada de ésta se escribe en ella. Agregado 7 de la ronda
                                // corta: pero lo durable se conserva: el efectivo de ESTA venta que no llegó al servidor se encola igual.
                                val otra = otraVenta(venta)
                                // 🔴 D7: el SERVIDOR no creó la venta (su total no era el que vio el cliente): el cobro se cierra y el CARRITO
                                // toma la corrección. Si la cajera ya tocó «Cancelar», sale como hoy, y la corrección espera igual.
                                val totalCambiado = correccionDelRechazo(error, cart, porFuera = false)?.takeIf { !otra }
                                if (totalCambiado != null) {
                                    guardarTotalCambiado(totalCambiado, cart)
                                    estrenarLlaveTrasRechazoDeOrden(error)
                                    if (generacion != paymentGeneration) cancelarLoCreadoTrasCancelar(orderId = null) else cerrarCobroPorTotalCambiado()
                                    return@fold
                                }
                                if (!otra && generacion != paymentGeneration) {
                                    // Se canceló mientras se creaba y la orden ni siquiera nació:
                                    // no se encola nada ni se pinta un error sobre la cancelación.
                                    cancelarLoCreadoTrasCancelar(orderId = null)
                                    return@fold
                                }
                                // 409 de precio: nada se creó ni se cobró. Antes de mirar si es encolable.
                                val cambios = (error as? OrderRepository.ServerException)?.cambiosDePrecio.orEmpty()
                                if (cambios.isNotEmpty()) {
                                    if (!otra) volverAElegirTrasCambioDePrecio(error, cambios, totalAntes = total, tipCapturado = tipCapturado)
                                    return@fold
                                }
                                // hz:e0b12f00:D2: nada se creó; la siguiente vez se pide el PIN, con la MISMA llave.
                                if (!otra && esCortesiaQuePideGerente(error)) {
                                    alPedirCortesiaElServidor(error)
                                    return@fold
                                }
                                // For CASH payments: queue offline if network/server error
                                if (metodoCapturado == PaymentMethod.CASH) {
                                    val isQueueable = OrderRepository.isQueueableError(error) ||
                                        (error is OrderRepository.ServerException && OrderRepository.isQueueableHttpCode(error.code))

                                    if (isQueueable && cart.pendingStampRewardId != null && cart.premioAplica) {
                                        // 🔴 El canje de lealtad es online A PROPÓSITO (regla offline §5, como
                                        // Square): no se encola ni se registra. El cajero reintenta (la misma
                                        // llave deduplica si la creación sí llegó) o quita el premio.
                                        if (otra) return@fold
                                        _state.value = PaymentFlowState.Error(
                                            message = MENSAJE_PREMIO_SIN_RED,
                                            source = PaymentErrorSource.NETWORK,
                                        )
                                    } else if (isQueueable && cart.couponCode != null) {
                                        // 🔴 D5: el cupón, igual: necesita validarse, y encolado se subiría como un descuento libre.
                                        if (otra) return@fold
                                        _state.value = PaymentFlowState.Error(
                                            message = MENSAJE_CUPON_SIN_RED,
                                            source = PaymentErrorSource.NETWORK,
                                        )
                                    } else if (isQueueable && (cart.pideAprobacionDeGerente || pideAprobacionPorElServidor)) {
                                        // 🔴 D4 (Codex r2 #1): la red cayó al crear la venta. Un descuento que pide aprobación no
                                        // entra sin red para nadie: encolado subiría sin el PIN (el token es de un uso y 60 s).
                                        if (otra) return@fold
                                        _state.value = PaymentFlowState.Error(
                                            message = DESCUENTO_CON_APROBACION_SIN_RED,
                                            source = PaymentErrorSource.NETWORK,
                                        )
                                    } else if (isQueueable && cortesiaDeProductoConPin(cart)) {
                                        // 🔴 D15 (Codex r1 #1): igual con un producto regalado con el PIN de un gerente: encolada
                                        // subiría sin el token y el SERVIDOR la rechazaría (403). Se dice y se reintenta con red.
                                        if (otra) return@fold
                                        _state.value = PaymentFlowState.Error(
                                            message = CORTESIA_DE_PRODUCTO_SIN_RED,
                                            source = PaymentErrorSource.NETWORK,
                                        )
                                    } else if (isQueueable) {
                                        val idEnCola = cashPaymentRepository.queueCashPayment(
                                            orderRequest = orderRequest,
                                            amountCents = total - tipCapturado,
                                            tipCents = tipCapturado,
                                            splitType = splitCapturado,
                                            staffId = empleadoCapturado,
                                            customerId = clienteCapturado,
                                            idempotencyKey = llaveCapturada,
                                            cashTenderedCents = null,
                                            changeCents = null,
                                            rating = ratingCapturado,
                                            orderId = null,
                                            orderExternalId = orderExternalId,
                                            manualMethod = manualCapturado,
                                            tenderType = tenderCapturado,
                                            venueId = venueCapturado,
                                            cajaDelCobro = cajaCapturada,
                                            cajaDelAparato = cajaDelAparatoCapturada,
                                            lineasDelTicket = papelCapturado?.copia(total - tipCapturado),
                                        )
                                        // Record cash sale in drawer (defensive: same fix as B4)
                                        recordCashSale(total, null, manualCapturado, tenderCapturado, venueCapturado, actorCapturado, nombreActorCapturado, llaveCapturada, conApartado = false, cajaDelCobro = cajaDelAparatoCapturada)
                                        // Codex r9 #5: encolar suspende. Si mientras tanto empezó otra venta, su éxito no se pinta en ella.
                                        if (otraVenta(venta)) return@fold
                                        _state.value = PaymentFlowState.Success(
                                            totalAmount = total,
                                            method = PaymentMethod.CASH,
                                            changeAmount = 0,
                                            isQueued = true,
                                            colaDelCobro = com.avoqado.pos.payment.data.model.ColaDelCobro.Pagos(idEnCola),
                                        )
                                        autoPrintAfterPayment(PaymentMethod.CASH)
                                    } else {
                                        if (otra) return@fold
                                        estrenarLlaveTrasRechazoDeOrden(error)
                                        _state.value = errorAlCrearLaOrden(error, conDineroEnMano = true)
                                    }
                                } else if (otra) {
                                    return@fold // tarjeta: nada que conservar aquí; la venta nueva no se toca
                                } else if (com.avoqado.pos.core.data.network.ServerErrorText.isOffline(error)) {
                                    // Tarjeta sin red (también si la sesión venció y no hubo red para renovarla,
                                    // Testarudo 15-oct): se dice como en el selector de terminal, nunca con el
                                    // mensaje crudo del servidor. La llave se conserva: si la orden sí aterrizó,
                                    // el reintento la deduplica.
                                    // Codex r1 #5: con un combo, el efectivo tampoco sirve sin red: el aviso del premio.
                                    _state.value = PaymentFlowState.Error(
                                        message = if (comboEnviado != null) MENSAJE_PREMIO_SIN_RED else TARJETA_SIN_RED,
                                        source = PaymentErrorSource.NETWORK,
                                    )
                                } else {
                                    estrenarLlaveTrasRechazoDeOrden(error)
                                    _state.value = errorAlCrearLaOrden(error, conDineroEnMano = false)
                                }
                            },
                        )
                    } else {
                        // Ya hay orden: se reusa en vez de crear otra. Entran por
                        // aquí el reintento de tarjeta y —desde el fix del split de
                        // mostrador— la parte 2 de una venta por artículos, donde el
                        // carrito conserva productos reales y crear una segunda orden
                        // duplicaría esas líneas en base.
                        processPaymentMethod(total, generacion, tipCapturado, splitCapturado, llaveCapturada, manualCapturado, tenderCapturado, venueCapturado, actorCapturado, nombreActorCapturado, metodoCapturado, pedidoCapturado, ordenCapturada, empleadoCapturado, clienteCapturado, ratingCapturado, provisionalCapturada, permiteColaCapturada, cajaCapturada, mesaCapturada, papelCapturado, cajaDelAparato = cajaDelAparatoCapturada)
                    }
                } else {
                    // Custom amount only — use Fast Payment endpoint
                    Log.d("💰", "Custom amount payment (fast) - total: $total")
                    processPaymentMethod(total, generacion, tipCapturado, splitCapturado, llaveCapturada, manualCapturado, tenderCapturado, venueCapturado, actorCapturado, nombreActorCapturado, metodoCapturado, pedidoCapturado, ordenCapturada, empleadoCapturado, clienteCapturado, ratingCapturado, provisionalCapturada, permiteColaCapturada, cajaCapturada, mesaCapturada, papelCapturado, cajaDelAparato = cajaDelAparatoCapturada)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("💰", "Payment error: ${e.message}")
                // Codex r11 #4: lo que esta venta ya dejó durable (servidor, cola) se conserva; su error sólo se pinta si sigue en pantalla.
                if (otraVenta(venta)) return@launch
                _state.value = PaymentFlowState.Error(
                    message = e.message ?: "Error inesperado",
                    source = PaymentErrorSource.UNKNOWN,
                )
            }
        }
    }

    private suspend fun processPaymentMethod(
        total: Int,
        generacion: Int,
        tipCapturado: Int,
        splitCapturado: String,
        llaveCapturada: String,
        manualCapturado: com.avoqado.pos.payment.domain.ManualPaymentMethod?,
        tenderCapturado: com.avoqado.pos.payment.domain.TenderTypeOption?,
        venueCapturado: String,
        actorCapturado: String,
        nombreActorCapturado: String,
        metodoCapturado: PaymentMethod?,
        pedidoCapturado: CreateOrderRequest?,
        ordenCapturada: String?,
        empleadoCapturado: String,
        clienteCapturado: String?,
        ratingCapturado: Int?,
        provisionalCapturada: Boolean,
        permiteColaCapturada: Boolean,
        cajaCapturada: String?,
        /** La mesa de esta venta, fotografiada al empezar el cobro (familia B). */
        mesaCapturada: MesaCapturada?,
        /** D1: el papel de esta parte ([papelDeLaParte]); su copia viaja en el `/pay` y en la cola. Null = no viaja. */
        papel: PapelDelCobro? = null,
        /** M1: la caja del aparato con que EMPEZÓ esta venta (`cajaDelCobro`), capturada por quien llama. */
        cajaDelAparato: String?,
    ) {
        when (metodoCapturado) {
            PaymentMethod.CARD -> {
                val terminalId = selectedTerminalId
                if (terminalId == null) {
                    _state.value = PaymentFlowState.Error(
                        message = "No se seleccionó una terminal",
                        source = PaymentErrorSource.TERMINAL,
                    )
                    return
                }

                // 🔴 Última puerta antes de que una tarjeta pueda cobrarse: si el cajero ya
                // canceló, este cobro no sale. Lo que quede por cancelar ya se registró.
                if (generacion != paymentGeneration) {
                    Log.d("💰", "Cancelado antes de enviar: el cobro no se manda a la terminal")
                    return
                }
                // 🔴 Un premio que deja la cuenta en $0 (un café gratis como único producto): no hay nada que
                // cobrarle a una tarjeta, y el servidor rechaza un cobro de terminal ≤ 0. La orden se cierra
                // con un registro de $0, igual que una cortesía total.
                val ordenEnCero = ordenCapturada
                // Fase 2 (r12 #6): con combo, el cierre mira sólo la mercancía; la propina no va a la terminal y se dice.
                val ceroPorCombo = ventaConCombo && (mercanciaEnCeroPorCombo || tipCapturado > 0 && total - tipCapturado <= 0)
                if ((total <= 0 || ceroPorCombo) && !ordenEnCero.isNullOrBlank() && pedidoCapturado != null) {
                    if (ceroPorCombo) {
                        _avisoDelPremio.value = com.avoqado.pos.pos.data.model.CUENTA_EN_CERO_SIN_PROPINA_CON_TARJETA
                        // Codex r2 #2: la propina no se registra (se cobra en efectivo aparte): el ticket imprime lo registrado.
                        currentTipCents = 0
                        mercanciaEnCeroPorCombo = true
                    }
                    // Ronda 1 (M1): el cierre en $0 es un `/pay` en efectivo: sin «Cancelar» mientras viaja.
                    _state.value = PaymentFlowState.Processing(0, efectivoEnVuelo = true)
                    recordCashPaymentForOrder(
                        generacion = generacion,
                        orderId = ordenEnCero,
                        total = 0,
                        cashReceivedCents = 0,
                        changeCents = 0,
                        orderRequest = pedidoCapturado,
                        tipCapturado = 0,
                        splitCapturado = splitCapturado,
                        llaveCapturada = llaveCapturada,
                        manualCapturado = manualCapturado,
                        tenderCapturado = tenderCapturado,
                        venueCapturado = venueCapturado,
                        actorCapturado = actorCapturado,
                        nombreActorCapturado = nombreActorCapturado,
                        empleadoCapturado = empleadoCapturado,
                        clienteCapturado = clienteCapturado,
                        ratingCapturado = ratingCapturado,
                        provisionalCapturada = provisionalCapturada,
                        permiteColaCapturada = permiteColaCapturada,
                        cajaCapturada = cajaCapturada,
                        conApartado = false, // confirmPayment no aparta efectivo
                        mesaCapturada = mesaCapturada,
                        papel = papel,
                        cajaDelAparato = cajaDelAparato,
                    )
                    return
                }
                if (bloqueoDelSaldoActual()) { isProcessingPayment = false; return }
                val intentoMixto = capturarParteMixta(ordenCapturada, venueCapturado)
                if (sinConexionDePagoMixto() && (esParteMixta(total - tipCapturado) || intentoMixto != null && !conMaquina())) {
                    val registrandoUltimo = (_state.value as? PaymentFlowState.Processing)?.registrandoUltimoDeMesa == true
                    volverAlTotalSinConexion()
                    if (registrandoUltimo) _avisoPagoMixto.value = "Se perdió la conexión antes de registrar el pago."
                    return
                }
                // Reconsultar este mismo envío conserva la ruta y el saldo del momento de mandar.
                val envioMixto = intentoMixto?.let { EnvioDeParteMixta(it, terminalId) }
                envioMixtoEnCurso = envioMixto
                montoDeParte = montoDeParte?.copy(enviadaATerminal = true)
                val preparandoUltimo = (_state.value as? PaymentFlowState.Processing)?.takeIf { it.registrandoUltimoDeMesa }
                if (preparandoUltimo == null) _state.value = PaymentFlowState.SentToTerminal(total)
                val generation = paymentGeneration
                val venta = ventaEnCurso
                cobroConservado = null // D1: el cobro nuevo es ahora el dueño de la venta
                // El servicio entrega la llave de ESTE envío bajo el candado antes de tocar la red.
                envioDeEstaVenta = null
                terminalPaymentService.antesDelProximoEnvio = { requestId ->
                    envioDeEstaVenta = requestId
                    envioMixto?.requestId = requestId
                    val preparado = pendingGrantQueue == null ||
                        anotarIntentoDePaquetes(com.avoqado.pos.customers.data.IntentoDeCobro.Tipo.TARJETA, requestId)
                    if (preparado && preparandoUltimo != null && _state.value === preparandoUltimo) {
                        _state.value = PaymentFlowState.SentToTerminal(total, ultimoPagoDeMesa = preparandoUltimo.ultimoPagoDeMesa)
                    }
                    preparado
                }
                // D4: el apartado de ESTE envío, por si la sesión se suelta mientras viaja (Codex D4 r2 #4); la consulta posterior de
                // este mismo cobro lo vuelve a usar (r3 #1).
                val apartadoDelEnvio = sesionDelCobro?.let { id -> areaTicketRepository.session.current()?.takeIf { it.id == id } }
                apartadoDelUltimoEnvio = apartadoDelEnvio
                // Codex código POS r7 #1 (regla pegajosa): desde ANTES de mandar la tarjeta, esta venta ya no se cobra en la máquina, nunca:
                // si esta tarjeta se aprueba tarde (aunque pasen los 10 min del aviso), la máquina cobraría la misma compra otra vez.
                cartState?.let { venta ->
                    cartState = venta.copy(intentoConTarjeta = true)
                    onIntentoConTarjeta(venta.identidadDeVenta)
                }
                terminalPaymentService.ventaDelProximoEnvio = ventaDelCobro
                val terminalResult = terminalPaymentService.sendPaymentToTerminal(
                    terminalId = terminalId,
                    amountCents = currentBaseAmount(),
                    tipCents = currentTipCents,
                    rating = currentRating,
                    orderId = createdOrderId,
                    processedByStaffId = selectedStaffId(),
                    // 🔴 EL CLIENTE DE LA VENTA. Es el valor CONGELADO al abrir el cobro
                    // (`clienteDelCobro` de CheckoutScreen → startPaymentFlow), nunca el
                    // flujo vivo del carrito. En el cobro rápido con tarjeta no hay orden
                    // (`createdOrderId` va nulo), así que sin esta línea la venta `FAST-*`
                    // nacía anónima aunque el cajero sí lo hubiera elegido. Espejo exacto
                    // del camino de EFECTIVO (`recordFastCashPayment`).
                    customerId = attachedCustomerId,
                    // hz:f0195707:D2: y quien la recomendó, por lo mismo. Con orden ya viajó en ella.
                    referralCode = cartState?.referido?.codigo?.takeIf { createdOrderId == null },
                    // R100: un cobro de la bandeja lleva su saldo; su positivo deja la marca «aquí ya se cobró» al reconocerse.
                    // D14: también la de una cuenta que ya existía cobrada fuera de la bandeja.
                    deLaBandeja = cobroDeLaBandeja ?: cobroFueraDeLaBandeja(),
                    // D53: el cobro de vales lleva lo que debía su orden al armarla; si cambió, el SERVIDOR no cobra.
                    expectedBalanceBeforeCents = saldoEsperadoDeLosVales(createdOrderId),
                    // Sólo las entradas con saldo leído llevan lo que faltaba antes de esta parte.
                    expectedRemainingCents = intentoMixto?.preparado?.saldoBaseEsperadoCents
                        ?: loQueFaltabaEnPantalla(createdOrderId),
                    requestIdPreparado = intentoMixto?.preparado?.llave,
                    // Tras un abono la caja pasa al siguiente cobro sin enseñar estrellas: ahí pregunta la terminal (hz:736a17d8:D1).
                    posHandlesReview = (soloPaquetes() || estaVentaSeCalifica() && customerDisplay.customerCapturesInput.value &&
                        !esParteMixta(total - tipCapturado)).takeIf { it },
                )
                // hz:f240839f:D15: la respuesta tardía de otra venta no es «el último intento» de ésta (al cancelarla, la pagaría con ese dinero).
                if (generation == paymentGeneration || aperturaMixta == null && !otraVenta(venta)) recordarIntentoDeCobro(terminalResult)
                if (terminalResult is TerminalPaymentResult.Success && terminalResult.alreadyRecovered) return
                if (generation != paymentGeneration) {
                    // El cajero canceló mientras el envío seguía en vuelo (hasta 330 s): no se
                    // marca Success/Error ni se imprime sobre una pantalla de la que ya se fue.
                    // Pero el DINERO no se descarta con la navegación — ver handleStaleCardResult.
                    handleStaleCardResult(terminalResult)
                    return
                }
                when (terminalResult) {
                    is TerminalPaymentResult.Success -> applyCardCharged(terminalResult, total, intentoMixto = intentoMixto)
                    is TerminalPaymentResult.Error -> {
                        // Consta que no se cobró: reintentar vuelve a ser seguro.
                        undeterminedRequestId = null
                        dichoSinConfirmar = terminalResult.requestId.takeIf { terminalResult.nadieContesto && aperturaMixta == null }
                        bloqueadorEnPantalla = terminalResult.bloqueador
                        // Fase 2 (B, v19): la limpieza canceló la venta con combo: sin DELETE, sólo «Volver al carrito».
                        if (terminalResult.cuentaCancelada && ventaConCombo) {
                            mostrarVentaConComboCanceladaSola()
                            return
                        }
                        // D4: este intento nunca nació; preguntar por él sólo daría un 404 que parecería una duda.
                        if (terminalResult.noSeCreo) terminalResult.requestId?.let { requestId ->
                            cartState?.identidadDeVenta?.let { venta ->
                                pendingGrantQueue?.quitarIntento(venta, com.avoqado.pos.customers.data.IntentoDeCobro(com.avoqado.pos.customers.data.IntentoDeCobro.Tipo.TARJETA, requestId))
                            }
                        }
                        val preparado = intentoMixto?.preparado
                        // Sin `requestId` la solicitud no llegó a existir (hz:736a17d8:D6): el servicio regresó antes de mandarla.
                        if (preparado != null && (terminalResult.requestId.let { it == null || it == preparado.llave } || terminalResult.noSeCreo)) {
                            detenerPreparacion(terminalResult.message, rechazoDeTerminal = seQuedaElRechazo(terminalResult))
                            if (terminalResult.cuentaCambio || terminalResult.cuentaNoCobrable) releerTrasCambioDeOtraCaja(terminalResult.message)
                            return
                        }
                        if (releerPagoMixtoPorCambio(terminalResult)) return
                        // hz:bdd815fd:D4: la cuenta cambió (412 de D53): no es una pantalla de error, se vuelve al carrito con el saldo nuevo.
                        // Sólo en el cobro de vales: «Pedidos → Cobrar» (D5, hz:bdd815fd) usa el mismo 412 con su propia pantalla.
                        if (terminalResult.cuentaCambio && (apartadoDelEnvio != null || esCobroDeVales())) {
                            salirPorCuentaCambiada(terminalResult.message, apartadoDelEnvio)
                            return
                        }
                        _state.value = PaymentFlowState.Error(
                            message = terminalResult.message,
                            source = if (terminalResult.sinCobroNiRechazo) PaymentErrorSource.NO_SE_COBRO else PaymentErrorSource.TERMINAL,
                            titulo = CardChargeDecision.NADIE_CONTESTO_TITULO.takeIf { terminalResult.nadieContesto },
                            // C1: «Terminal ocupada» con salida — «Revisar ese cobro» sólo si el servidor nombró un cobro
                            // real (con `"unknown"` no hay a quién preguntar).
                            revisarCobroId = terminalResult.bloqueador?.revisable,
                            volverAMetodosMixtos = esRechazoMixto(terminalResult),
                            rechazoDefinitivoUltimoPago = esRechazoDefinitivoDelUltimoPago(terminalResult, intentoMixto),
                            // hz:1df30f99:D1: ese importe ya se rechazó; si la cuenta vuelve a subir, «Reintentar» lo cobraría.
                            sinReintentar = terminalResult.cuentaCambio,
                        )
                    }
                    // 🔴 No se sabe si la tarjeta se cobró. Ni Success ni Error: su propia
                    // pantalla, sin Reintentar a ciegas. Ver PaymentFlowState.Undetermined.
                    // `inherited` (25-sep) = el servicio NO lo mandó porque ESTA orden ya tiene un cobro sin confirmar: se
                    // espera; es de este flujo sólo si es el cobro que él mismo mandó (ver `esperarCobroDeEstaOrden`).
                    is TerminalPaymentResult.Undetermined -> if (terminalResult.inherited) {
                        // hz:736a17d8:D6: se espera OTRO cobro de la cuenta; la tarjeta preparada no salió. Con su intento abierto, resuelto el
                        // otro, la mesa preguntaba por una solicitud que el SERVIDOR no conoce y ya no se podía cobrar.
                        if (intentoMixto?.preparado?.llave.let { it != null && it != terminalResult.requestId }) {
                            detenerPreparacion(terminalResult.message)
                        }
                        esperarCobroDeEstaOrden(terminalResult.requestId, total, terminalResult.message)
                    } else {
                        undeterminedRequestId = terminalResult.requestId
                        _state.value = PaymentFlowState.Undetermined(
                            totalAmount = total,
                            message = terminalResult.message,
                            terminalLibreVentaEnDuda = terminalResult.terminalLibreVentaEnDuda,
                        )
                    }
                }
            }
            PaymentMethod.CASH -> {
                // Record cash payment on the order
                val orderId = ordenCapturada
                if (orderId != null) {
                    val subtotal = total - tipCapturado
                    // Salida A (#6): como los otros dos caminos del efectivo, el cobro no sale antes que la apertura de su caja: si
                    // ésta sigue en la cola, va a la cola detrás de ella (el `onFailure` de abajo lo encola; sin pedido que encolar,
                    // sale en línea con la llave de su apertura, que el SERVIDOR resuelve).
                    val payResult = if (permiteColaCapturada && pedidoCapturado != null && (laCajaEsperaSuApertura(cajaCapturada) || laCuentaTieneCambiosPorSubir(venueCapturado, mesaCapturada))) Result.failure(EsperaSuTurno()) else orderRepository.recordCashPayment(
                        orderId = orderId,
                        amount = subtotal,
                        staffId = empleadoCapturado,
                        tip = tipCapturado,
                        splitType = splitCapturado,
                        idempotencyKey = llaveCapturada,
                        manualMethod = manualCapturado,
                        tenderType = tenderCapturado,
                        capturedVenueId = venueCapturado,
                        lineasDelTicket = papel?.copia(subtotal),
                        // vc-r7 #2: la gaveta capturada al confirmar, con el id del servidor (como en `processCashPayment`).
                        cashDrawerSessionId = runCatching { cashDrawerRepository.cajaDelCobroParaElServidor(cajaCapturada, venueCapturado) }.getOrNull()?.takeIf { it.isNotBlank() },
                        cajaDelCobro = cajaQueViaja(venueCapturado, cajaCapturada, cajaDelAparato, manualCapturado, tenderCapturado),
                        rating = ratingCapturado,
                        tarjetaPorConfirmar = tarjetaPorConfirmarDe(generacion, llaveCapturada),
                    )
                    payResult.fold(
                        onSuccess = { result ->
                            result.enOtraCuenta?.let { tableServiceRepository?.avisarAlPlano(it) }
                            // 🔴 Ronda 1b (como I2): otra venta ya está en pantalla. El cobro de ésta SÍ ocurrió: su cajón se registra,
                            // pero su saldo, su recibo y su éxito no se escriben sobre la venta nueva.
                            if (generacion != paymentGeneration) {
                                recordCashSale(total, orderId, manualCapturado, tenderCapturado, venueCapturado, actorCapturado, nombreActorCapturado, llaveCapturada, conApartado = false, cajaDelCobro = cajaDelAparato)
                                liberarLaMesaDeOtraVenta(mesaCapturada, orderId, result) // como iOS: con SU contexto
                                return@fold
                            }
                            lastPaymentId = result.paymentId
                            // 🔴 El saldo que queda lo dice el server. Ver `buildCompletion`.
                            adoptarSaldoDelServer(result.remainingBalanceCents, result.orderPaymentStatus)
                            // accessKey del recibo → QR en pantalla del cliente y recibo
                            // impreso, igual que en tarjeta. Se setea ANTES de imprimir y
                            // de armar el estado Success para que el QR ya esté disponible.
                            result.receiptAccessKey?.let { lastReceiptAccessKey = it }
                            result.receiptUrl?.let { lastReceiptUrl = it }
                            finishAreaTicketPayment()
                            recordCashSale(total, orderId, manualCapturado, tenderCapturado, venueCapturado, actorCapturado, nombreActorCapturado, llaveCapturada, conApartado = false, cajaDelCobro = cajaDelAparato)
                            _state.value = PaymentFlowState.Success(
                                totalAmount = total,
                                method = PaymentMethod.CASH,
                                paymentId = result.paymentId,
                                receiptAccessKey = result.receiptAccessKey,
                                receiptUrl = result.receiptUrl,
                                inventoryWarningMessage = result.inventoryWarningMessage,
                            )
                            autoPrintAfterPayment(PaymentMethod.CASH)
                        },
                        onFailure = { error ->
                            Log.w("💵", "Cash payment recording failed: ${error.message}")
                            // FIX B2: Don't silently show Success on payment failure.
                            // Queue for offline sync if error is transient, otherwise show Error.
                            // 🔴 D2 v7 punto 7: 2xx con lo local fallido = COBRADO, encolado con su llave; nunca un error cancelable.
                            val registrado = error is OrderRepository.CobroRegistradoSinGuardar
                            val isQueueable = OrderRepository.isQueueableError(error) ||
                                (error is OrderRepository.ServerException && OrderRepository.isQueueableHttpCode(error.code))
                            if (registrado || (isQueueable && pedidoCapturado != null && permiteColaCapturada)) {
                                // Codex r14 A5: con el 2xx comprobado, lo que el servidor registró (cajón y pantalla), como el camino normal.
                                val cobrado = (error as? OrderRepository.CobroRegistradoSinGuardar)?.importeCobradoCents ?: total
                                val idEnCola = if (registrado) llaveCapturada.also { cashPaymentRepository.darPorCobrado(it, cobrado) } else cashPaymentRepository.queueCashPayment(
                                    orderRequest = requireNotNull(pedidoCapturado),
                                    amountCents = total - tipCapturado,
                                    tipCents = tipCapturado,
                                    splitType = splitCapturado,
                                    staffId = empleadoCapturado,
                                    customerId = clienteCapturado,
                                    idempotencyKey = llaveCapturada,
                                    cashTenderedCents = null,
                                    changeCents = null,
                                    rating = ratingCapturado,
                                    orderId = orderId,
                                    manualMethod = manualCapturado,
                                    tenderType = tenderCapturado,
                                    venueId = venueCapturado,
                                    cajaDelCobro = cajaCapturada,
                                    cajaDelAparato = cajaDelAparato,
                                    lineasDelTicket = papel?.copia(total - tipCapturado),
                                )
                                recordCashSale(cobrado, orderId, manualCapturado, tenderCapturado, venueCapturado, actorCapturado, nombreActorCapturado, llaveCapturada, conApartado = false, cajaDelCobro = cajaDelAparato)
                                if (generacion != paymentGeneration) return@fold // ronda 1b: otra venta en pantalla
                                if (registrado) finishAreaTicketPayment()
                                _state.value = PaymentFlowState.Success(
                                    totalAmount = cobrado,
                                    method = PaymentMethod.CASH,
                                    isQueued = true,
                                    colaDelCobro = com.avoqado.pos.payment.data.model.ColaDelCobro.Pagos(idEnCola),
                                )
                                autoPrintAfterPayment(PaymentMethod.CASH)
                            } else {
                                if (generacion != paymentGeneration) return@fold // ronda 1b: otra venta en pantalla
                                _state.value = PaymentFlowState.Error(
                                    message = mensajeDelCobroFallido(error),
                                    source = PaymentErrorSource.SERVER,
                                )
                            }
                        },
                    )
                } else {
                    // No orderId — fast payment path. Let caller handle.
                    recordCashSale(total, null, manualCapturado, tenderCapturado, venueCapturado, actorCapturado, nombreActorCapturado, llaveCapturada, conApartado = false, cajaDelCobro = cajaDelAparato)
                    if (generacion != paymentGeneration) return // ronda 1b: otra venta en pantalla (leer la caja suspende)
                    _state.value = PaymentFlowState.Success(
                        totalAmount = total,
                        method = PaymentMethod.CASH,
                        paymentId = lastPaymentId,
                    )
                    autoPrintAfterPayment(PaymentMethod.CASH)
                }
            }
            null -> {
                _state.value = PaymentFlowState.Error(
                    message = "Forma de pago no seleccionada",
                    source = PaymentErrorSource.UNKNOWN,
                )
            }
        }
    }

    fun processCashPayment(cashReceivedCents: Int) {
        if (cerradoPorElTotal) return // D7
        // R4-5 (C5): con la máquina activa, el efectivo a mano, «Personalizado», F5 y «Ya pagó de otra forma» no cobran: el efectivo
        // de esta PC es el de la máquina.
        if (conMaquina()) return
        if (isProcessingPayment || ultimoPagoDeMesa != null ||
            efectivoEnRevision?.let(::sigueElToqueDeEfectivo) == true
        ) return
        // Codex código r2 H1: una venta con su efectivo en duda en la máquina tampoco se cobra en efectivo a mano.
        val caja = maquina?.takeIf { it.revisarSinMaquina }
        val toque = caja?.let { capturarEfectivoAntesDelDisco(cashReceivedCents) }
        if (caja == null || toque == null) {
            siLaVentaNoEsperaALaMaquina { processCashPaymentRevisado(cashReceivedCents) }
            return
        }
        efectivoEnRevision = toque
        viewModelScope.launch {
            try {
                if (caja.ventaBloqueadaEnDisco() || efectivoEnRevision !== toque ||
                    !sigueElToqueDeEfectivo(toque) || conMaquina()
                ) return@launch
                if (!toque.revalidarSaldo()) return@launch
                efectivoEnRevision = null
                processCashPaymentRevisado(toque.recibidoCents, toqueDeEfectivo = toque)
            } finally {
                if (efectivoEnRevision === toque) {
                    efectivoEnRevision = null
                    if (sigueElToqueDeEfectivo(toque)) aplazarCobroHastaLeerLaMesa()
                }
            }
        }
    }

    private fun capturarEfectivoAntesDelDisco(recibidoCents: Int): EfectivoEnRevision? {
        val apertura = aperturaMixta ?: return null
        if (cobroDeMesaSinRed() || intentoDeLaMesaEnCaja != null ||
            manualMethod != null || selectedTender != null || bloquearCobroMixto()
        ) return null
        val foto = capturarParteMixta(createdOrderId, secureStorage.venueId.orEmpty())
        val abiertoSinFoto = foto == null
        if (abiertoSinFoto && (!sinConexionDePagoMixto() || estadoDeLaCuenta.value != null ||
                apertura.continuacion || !esPagoCompleto())
        ) return null
        if (foto != null && currentBaseAmount() != foto.cuenta.faltaCents &&
            (montoDeParte?.esEfectivo != true || parteMixtaInvalida())
        ) return null
        val fase = _state.value
        if (fase !is PaymentFlowState.SelectingPaymentMethod && fase !is PaymentFlowState.CollectingCashAmount) return null
        val propina = currentTipCents
        val total = currentBaseAmount() + propina
        if (recibidoCents < efectivoACobrar(total).first) return null
        val generacion = paymentGeneration
        val contexto = contextoDeLaMesaDelCobro
        val selloDeSesion = secureStorage.generacion
        val revision = tableSession.revisionActual()
        // El primer billete y la propina quedan fijados mientras el disco decide. Aún no es una reserva.
        return EfectivoEnRevision(recibidoCents, total, propina, abiertoSinFoto, {
            secureStorage.generacion == selloDeSesion && apertura.aceptaToquesPendientes &&
                sigueLaAperturaMixta(apertura, generacion, contexto)
        }, { foto == null || revalidarSaldoDelToque(foto, revision) }, fase)
    }

    /**
     * 🔴 DINERO. D7 v19-v21 (r20 #2): el cobro de una venta con premio que todavía no llegó al SERVIDOR (ni se apartó) y cuyo toque
     * [toque] ya no es el último (la cajera salió del cobro): no se crea nada, también si lo cobró por fuera (regla del founder del 7-dic:
     * salir anula todo lo que no llegó al SERVIDOR), y la venta queda abierta y sin pagar; si la pantalla sigue en ella, vuelve a «Elige
     * cómo cobrar». Sin premio sigue como hoy. true = se anuló.
     */
    private fun efectivoConPremioAnulado(toque: Long, venta: Int): Boolean {
        if (toque == generacionDeToques || cartState?.let { it.pendingStampRewardId != null && it.premioAplica } != true) return false
        isProcessingPayment = false
        if (!otraVenta(venta) && _state.value is PaymentFlowState.Processing) {
            _state.value = PaymentFlowState.SelectingPaymentMethod(currentBaseAmount() + currentTipCents)
        }
        return true
    }

    private fun sigueElToqueDeEfectivo(toque: EfectivoEnRevision): Boolean =
        toque.sigueLaApertura() && _state.value === toque.fase

    private fun processCashPaymentRevisado(
        cashReceivedCents: Int,
        ultimoConfirmado: UltimoPagoDeMesa? = null,
        toqueDeEfectivo: EfectivoEnRevision? = null,
    ) {
        if (cerradoPorElTotal) return // D7: una continuación que esperó al disco ya pasó la guarda pública
        if (cancelandoEstaVenta()) return
        if (descartandoApartados) return
        if (comboSinCotizarSale(cartState)) return
        val toqueDelAlta = generacionDeToques // D7 v19 (r20 #2): la continuación conserva el número de su toque
        if (bloquearSinVentas()) return
        if (bloquearCuentaSinRed() || bloquearCobroMixto()) return
        // D7 (r10 #2): «Consultar saldo» vuelve a llamar a `startPaymentFlow` con la función vacía; el alta en vuelo usa la suya.
        val resolverCreacion = onCreacionResuelta
        val anterior = intentoDeLaMesaEnCaja?.takeIf {
            it.llave == paymentIdempotencyKey && it.generacion == paymentGeneration
        }
        if (anterior == null && toqueDeEfectivo == null && aplazarCobroHastaLeerLaMesa()) return
        val totalLegadoSinRed = anterior == null && preparacionDeMesa.value.intento == null &&
            (toqueDeEfectivo?.abiertoSinFoto == true || cobroCompletoSinRedPorRutaLegada())
        val efectivoPuro = manualMethod == null && selectedTender == null
        // El efectivo ya elegido o el saldo conocido sin red también pasan por la revisión.
        val revisaEfectivo = montoDeParte?.elegidoEnPagoMixto == true ||
            sinConexionDePagoMixto() && estadoDeLaCuenta.value?.esRepartible() == true
        if (anterior == null && ultimoConfirmado == null && efectivoPuro && revisaEfectivo &&
            prepararUltimoPagoDeMesa(recibido = cashReceivedCents)
        ) return
        when {
            totalLegadoSinRed -> limpiarMontoDeParte()
            anterior == null -> {
                val cuenta = estadoDeLaCuenta.value?.takeIf { it.esRepartible() }
                if (efectivoPuro && cuenta != null && (montoDeParte?.esEfectivo != true || parteMixtaInvalida())) {
                    // Los presets cobran el saldo completo si alcanza el efectivo pedido, incluso al redondear hacia abajo.
                    if (!sinConexionDePagoMixto()) {
                        val saldoConPropina = cuenta.faltaCents + currentTipCents
                        val monto = if (cubreSaldoEnEfectivoMixto(cashReceivedCents, saldoConPropina)) saldoConPropina else cashReceivedCents
                        if (!prepararParteParaElMedio(monto, llevaPropina = true, esEfectivo = true) {
                                confirmCashPreset(cashReceivedCents)
                            }) return
                    } else if (montoDeParte != null) {
                        volverAlTotalSinConexion()
                        return
                    }
                }
                if (parteMixtaInvalida()) return
                if (esParteMixta(currentBaseAmount()) && apartadosDeEstaVenta.isEmpty() && sinConexionDePagoMixto()) {
                    volverAlTotalSinConexion()
                    _avisoPagoMixto.value = ABONO_SIN_CONEXION
                    return
                }
            }
        }
        if (anterior == null && !totalLegadoSinRed && ultimoConfirmado == null && !sinConexionDePagoMixto() &&
            prepararUltimoPagoDeMesa(recibido = cashReceivedCents.takeIf { efectivoPuro })
        ) return
        val reanudarEfectivo: () -> Unit = reanudar@{
            // D7 v19: la continuación conserva el número del toque; si la cajera salió durante el borrado o el PIN, no cobra.
            if (efectivoConPremioAnulado(toqueDelAlta, ventaEnCurso)) return@reanudar
            if (ultimoConfirmado != null) processCashPaymentRevisado(cashReceivedCents, ultimoConfirmado)
            else if (toqueDeEfectivo == null) processCashPayment(cashReceivedCents)
            else if (toqueDeEfectivo.sigueLaApertura() && !conMaquina()) {
                siLaVentaNoEsperaALaMaquina {
                    if (toqueDeEfectivo.sigueLaApertura() && !conMaquina()) processCashPaymentRevisado(cashReceivedCents, toqueDeEfectivo = toqueDeEfectivo)
                }
            }
        }
        if (primeroDescartarLosPendientes(reanudarEfectivo)) return
        if (detenerSiHayValesSinApartado(cartState)) return
        // D12 (ronda 1): la copia sólo cobra la cuenta que vio. Sin su orden no hay saldo que conciliar (la reserva diría 0 y la cola
        // nada): no se aparta ni se manda nada, y el flujo se cierra.
        if (origenDelCobro == com.avoqado.pos.payment.domain.OrigenDelCobro.CUENTA_ABIERTA_DESDE_LA_COPIA && createdOrderId.isNullOrBlank()) {
            salirDelFlujo()
            return
        }
        if (primeroElPinDeCortesia(reanudarEfectivo)) return
        isProcessingPayment = true
        val permisoCapturado = tomarPermisoDeCortesia()
        // N2: un cobro nuevo deja atrás el «Cancelar» que falló; si no, tras dos fallos de disco «Reintentar» cancelaría la venta
        // y borraría el apartado nuevo.
        cancelacionFallida = false
        pagoDeValesSinRespuesta = null // hz:f32fb920:D1: lo deja atrás un intento nuevo
        apartadoDelIntento = null // lo fija `reservarEfectivo` si este intento aparta
        lastCashTenderedCents = cashReceivedCents
        val cart = cartState
        val venueCapturado = secureStorage.venueId.orEmpty()
        val actorCapturado = secureStorage.userId.orEmpty()
        val nombreActorCapturado = "${secureStorage.userFirstName.orEmpty()} ${secureStorage.userLastName.orEmpty()}"
            .trim().ifEmpty { secureStorage.userEmail ?: "Staff" }
        val manualCapturado = manualMethod.takeIf { toqueDeEfectivo == null }
        val tenderCapturado = selectedTender.takeIf { toqueDeEfectivo == null }
        val tipCapturado = toqueDeEfectivo?.propinaCents ?: currentTipCents
        val splitCapturado = _splitType.value
        val pagoCompletoCapturado = esPagoCompleto()
        val llaveCapturada = sessionIdempotencyKey()
        val ordenCapturada = createdOrderId
        // La llave conserva la ruta aunque la red cambie mientras se escribe o se reintenta.
        val intentoMixto = when {
            anterior != null -> anterior.parteMixta
            totalLegadoSinRed -> null
            else -> capturarParteMixta(ordenCapturada, venueCapturado)
        }
        if (aperturaMixta != null && anterior == null) {
            intentoDeLaMesaEnCaja = IntentoEnCaja(llaveCapturada, paymentGeneration, intentoMixto)
        }
        if (!anotarLlaveDePaquetes(llaveCapturada)) return
        val total = toqueDeEfectivo?.totalCents ?: (currentBaseAmount() + tipCapturado)
        // 🔴 Redondeo de efectivo: UNA decisión por intento, antes de la primera suspensión. `total` sigue siendo la venta exacta; el
        // cajón recibe `total + r`. Sólo efectivo puro que liquida (un abono, «Ya pagó de otra forma» y un tipo del catálogo van exactos).
        val modoDelIntento = modoQueAplica(total - tipCapturado).takeIf { manualCapturado == null && tenderCapturado == null }
        val redondeoCapturado = modoDelIntento?.let { redondearEfectivo(total, it) } ?: 0
        val modoCapturado = modoDelIntento?.name?.takeIf { redondeoCapturado != 0 }
        // La hora de la venta se captura UNA vez, con el pedido: la reserva y la cola la heredan (`createdAtLocal`).
        val pedidoCapturado = cart?.let {
            conTotalQueVioElCliente(buildOrderRequest(it).copy(createdAtLocal = System.currentTimeMillis()), it, cobradoPorFuera(manualCapturado, tenderCapturado))
        }
        // D1: el papel de esta parte, con lo demás capturado y ANTES de la reserva (null si no es parte de una venta dividida).
        val papelCapturado = papelDeLaParte()
        val provisionalCapturada = vaPorLaColaDeMesas(ordenCapturada)
        val valesCapturados = valesDelCobro()
        val permiteColaCapturada = valesCapturados == null && !soloConConexion
        val empleadoCapturado = selectedStaffId()
        val clienteCapturado = attachedCustomerId
        val ratingCapturado = currentRating
        // Misma puerta que en tarjeta: crear la orden tarda, y si el cajero cancela mientras
        // tanto, el efectivo NO se registra contra una venta que él ya dio por cancelada.
        val generacion = paymentGeneration
        // 🔴 Ronda final: la venta y SUS apartados, fotografiados ANTES de la primera suspensión (A1, A3).
        val venta = ventaEnCurso
        // M1 (revisión de la Task 15): y la caja del aparato con que EMPEZÓ, igual que el redondeo (la venta de tarjetas: la de ahora).
        val cajaDelAparatoCapturada = cajaDelAparatoAlConfirmar()
        val anterioresDeEstaVenta = apartadosDeEstaVenta.toList()
        val requiereConexionParaApartar = anterioresDeEstaVenta.isEmpty() && esParteMixta(total - tipCapturado)
        val mesaCapturada = mesaCapturada(venueCapturado)
        // D12: quién abrió el cobro, su revalidación y el saldo que la cuenta debe quedar, ANTES de la primera suspensión (viajan en
        // la reserva, que se escribe antes del POST). Con la copia, el carrito es el saldo de la cuenta: lo esperado tras cobrarlo es 0.
        val origenCapturado = origenDelCobro
        val revalidarCapturado = antesDeRecibirEfectivo
        val alNoPasarCapturado = alNoPasarLaPuerta
        val continuaCapturada = continuaVentaPartida
        val desdeLaCopia = origenCapturado == com.avoqado.pos.payment.domain.OrigenDelCobro.CUENTA_ABIERTA_DESDE_LA_COPIA
        val restanteEsperadoCapturado = if (desdeLaCopia) cart?.let { (it.totalCents - (total - tipCapturado)).coerceAtLeast(0) } else null
        // 🔴 D13 (Codex r4 #1): la foto de la puerta y lo propio de ESTE intento, antes de la primera espera.
        val fotoCapturada = fotoDelCobro
        val propiasCapturadas = anterioresDeEstaVenta + listOfNotNull(llaveCapturada, reservaNoEfectivo)

        when (val result = cashPaymentRepository.processCashPayment(total + redondeoCapturado, cashReceivedCents)) {
            is CashPaymentResult.Success -> {
                viewModelScope.launch(alFallarElEfectivo(generacion)) {
                    if (bloqueoDelSaldoActual()) { isProcessingPayment = false; return@launch }
                    // 🔴 D2 v6 punto 5: mientras el efectivo viaja no hay «Cancelar» (como iOS en `.processing`). También al armar la cuenta de
                    // los vales (hz:afea9bc6:D2): quien salía a media armada ya no veía el cambio correcto si salió por otro total.
                    _state.value = PaymentFlowState.Processing(total, efectivoEnVuelo = true,
                        ultimoPagoDeMesa = ultimoConfirmado)
                    val cajaCapturada = cajaAbiertaAlConfirmar(cajaDelAparatoCapturada)
                    if (efectivoConPremioAnulado(toqueDelAlta, venta)) return@launch // D7 v19 (r20 #2)
                    val preparado = intentoMixto?.preparado
                    if (preparado != null && (preparado.turnoId != cajaCapturada || preparado.operadorId != secureStorage.userId ||
                            generacion != paymentGeneration)) {
                        if (generacion == paymentGeneration) detenerPreparacion("Cambió la caja. Revisa la preparación.")
                        return@launch
                    }
                    // D12 (Codex r1 #4): la caja va con el id del servidor desde el PRIMER envío, traducida UNA vez. Leerla nunca detiene
                    // el cobro: si falla, va sin caja. vc-r7 #2: también en línea (`/pay` y `/fast`): la gaveta del toque, no la que el
                    // SERVIDOR tenga abierta al recibirlo. «Ninguna» no tiene gaveta: no viaja.
                    val cajaParaElServidor = runCatching { cashDrawerRepository.cajaDelCobroParaElServidor(cajaCapturada, venueCapturado) }.getOrNull()?.takeIf { it.isNotBlank() }

                    if (cart != null && valesCapturados != null) {
                        // Corrección del agregado 4: con el billete en la mano, la orden de ESTOS vales se cobra aunque ya haya otra venta.
                        val ordenDeLosVales = materializeAreaTicketCheckout(cart, venta, valesCapturados, venueCapturado) ?: return@launch
                        if (!otraVenta(venta) && generacion != paymentGeneration) {
                            cancelarLoCreadoTrasCancelar(orderId = null)
                            return@launch
                        }
                        // hz:afea9bc6:D2: con otro importe, la MISMA decisión que en Cobrar (importe, ajuste y cambio) con el efectivo en la mano.
                        val enPantalla = !otraVenta(venta)
                        val porFuera = cobradoPorFuera(manualCapturado, tenderCapturado)
                        val debe = importeDeLosVales(ordenDeLosVales, total, tipCapturado, pagoCompletoCapturado, porFuera, enPantalla)
                        val decision = if (debe == total) null else decidirTrasCorreccion(total, debe, cashReceivedCents, modoDelIntento)
                        if (porFuera && enPantalla) {
                            _avisoDePrecio.value = avisoDePagoPorFueraConOtroTotal((ordenDeLosVales.debeCents ?: (total - tipCapturado)) + tipCapturado, total, pagoCompletoCapturado)
                        }
                        if (decision != null && decision.faltanCents > 0) {
                            // No se registra un cobro corto: la cuenta ya existe y el siguiente intento la cobra completa.
                            _avisoDePrecio.value = avisoDeEfectivoCortoPorLaCuenta(cashReceivedCents + decision.faltanCents, cashReceivedCents)
                            isProcessingPayment = false
                            _state.value = PaymentFlowState.SelectingPaymentMethod(debe)
                            return@launch
                        }
                        if (decision != null && decision.diferenciaDeCambioCents != 0) {
                            publicarAvisoDePrecio(decision.amountCents, decision.diferenciaDeCambioCents, decision.cambioCents)
                        }
                        val cobrado = decision?.amountCents ?: total
                        val redondeo = decision?.roundingCents ?: redondeoCapturado
                        if (enPantalla) _state.value = PaymentFlowState.Processing(cobrado, efectivoEnVuelo = true)
                        recordCashPaymentForOrder(
                            generacion = generacion,
                            orderId = ordenDeLosVales.id,
                            total = cobrado,
                            cashReceivedCents = cashReceivedCents,
                            changeCents = decision?.cambioCents ?: result.changeCents,
                            orderRequest = requireNotNull(pedidoCapturado),
                            tipCapturado = tipCapturado,
                            splitCapturado = splitCapturado,
                            llaveCapturada = llaveCapturada,
                            manualCapturado = manualCapturado,
                            tenderCapturado = tenderCapturado,
                            venueCapturado = venueCapturado,
                            actorCapturado = actorCapturado,
                            nombreActorCapturado = nombreActorCapturado,
                            empleadoCapturado = empleadoCapturado,
                            clienteCapturado = clienteCapturado,
                            ratingCapturado = ratingCapturado,
                            provisionalCapturada = provisionalCapturada,
                            permiteColaCapturada = permiteColaCapturada,
                            cajaCapturada = cajaCapturada,
                            conApartado = false, // vales: su cobro no se encola ni se aparta
                            mesaCapturada = mesaCapturada,
                            precioAceptadoEnPantalla = cobrado != total,
                            papel = if (decision == null) papelCapturado else papelDeLaParte(),
                            capturaPrevia = origenCapturado.esCapturaPrevia,
                            cajaParaElServidor = cajaParaElServidor,
                            restanteEsperadoCents = restanteEsperadoCapturado,
                            redondeoCents = redondeo,
                            modoDeRedondeo = modoDelIntento?.name?.takeIf { redondeo != 0 },
                            cajaDelAparato = cajaDelAparatoCapturada,
                        )
                        return@launch
                    }
                    // D12 (Codex r3 H3): la otra caja se revalida en vivo JUSTO ANTES de recibir el efectivo. Con efectivo de esta venta ya
                    // apartado no se vuelve a preguntar: el dinero ya se recibió y se concilia como siempre. Ronda 1: si la revalidación
                    // truena (también un `withTimeout` suyo, que no es la cancelación de este cobro) es un «no se cobra», nunca un error.
                    val negado = revalidarCapturado != null && anterioresDeEstaVenta.isEmpty() && try {
                        revalidarCapturado() != null
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        Log.w("💵", "La revalidación previa falló; no se cobra: ${e.message}")
                        true
                    }
                    if (negado) {
                        if (generacion == paymentGeneration) {
                            isProcessingPayment = false
                            salirDelFlujo()
                        }
                        return@launch
                    }
                    // Antes de apartar nada, y sólo si este efectivo no quedó ya guardado. Con otra venta en pantalla no hay a quién decírselo:
                    // el efectivo que ya se recibió se guarda, como hoy.
                    val rechazo = if (anterioresDeEstaVenta.isEmpty()) rechazoConElCobroAbierto(venueCapturado, mesaCapturada, llaveCapturada) else null
                    if (rechazo != null && generacion == paymentGeneration) {
                        isProcessingPayment = false
                        soltarIntentoQueNoSalio(llaveCapturada)
                        _state.value = LeyendoLaCuenta(Paso.CERRADA, aviso = rechazo)
                        return@launch
                    }
                    // 🔴 Antes de la primera llamada de red (crear la orden o registrar el cobro).
                    // Rediseño r9: con apartado de efectivo puro, la venta en el cajón la anota su salida de `EN_VUELO`, no este intento.
                    // 🔴 D13, la puerta del efectivo: la revisión del otro dinero de la orden y el apartado van bajo el MISMO candado (el de
                    // esa orden), sin nada de por medio. Una revisión antes (en la bandeja) y un apartado después dejaban una rendija (r8).
                    // TODO apartado de una orden que ya existe lo toma, tenga foto o no (Codex r6 #1): uno sin puerta (mesa, partes 2..N)
                    // no se cuela entre la lectura y el apartado de otro que sí la tiene. Una venta nueva no tiene orden: no lo toma.
                    val candado = ordenCapturada?.takeIf { it.isNotBlank() }?.let(com.avoqado.pos.payment.domain.PuertaDelEfectivo::candadoDe)
                    val apartadoDelCobro = conCandado(candado) {
                        val freno = frenoDeLaPuerta(fotoCapturada, ordenCapturada, venueCapturado, total - tipCapturado, propiasCapturadas)
                        if (freno != null) {
                            // Codex r4 #2: sólo si sigue siendo ESTA venta; la bandera y la pantalla de otra que empezó no son de este intento.
                            if (generacion == paymentGeneration) {
                                isProcessingPayment = false
                                if (secureStorage.venueId == venueCapturado && secureStorage.userId == actorCapturado) {
                                    _state.value = PaymentFlowState.Error(message = freno, source = PaymentErrorSource.UNKNOWN)
                                }
                            }
                            return@launch
                        }
                        // D12 · Opción D (merge #199): DESPUÉS de la lectura local de D13 (barata) y bajo el mismo candado, la red: el
                        // permiso de la caja que abrió la cuenta, JUSTO antes de reservar. Con efectivo de esta venta ya apartado no se
                        // vuelve a preguntar.
                        val textoDeLaPuerta = if (anterioresDeEstaVenta.isNotEmpty()) {
                            renovarLlaveDelPermiso(ordenCapturada, llaveCapturada) // C1: «Reintentar» con otra llave
                            null
                        } else try {
                            pasarLaPuerta(venueCapturado, ordenCapturada, llaveCapturada, continuaCapturada, esTarjeta = false, desdeLaCopia = desdeLaCopia)
                        } catch (e: Exception) {
                            currentCoroutineContext().ensureActive()
                            Log.w("💵", "La puerta de la cuenta falló; no se cobra: ${e.message}")
                            com.avoqado.pos.core.data.lan.CuentasEntreCajas.NO_SE_GUARDO
                        }
                        if (textoDeLaPuerta != null) {
                            noSeCobraPorLaPuerta(textoDeLaPuerta, generacion, alNoPasarCapturado)
                            return@launch
                        }
                        try {
                            // Codex r3 #2: la autorización de otra caja se comprueba JUSTO antes del INSERT de la reserva.
                            reservarConPermisoVigente(venueCapturado, ordenCapturada, llaveCapturada, desdeLaCopia, revisar = anterioresDeEstaVenta.isEmpty()) { vigencia ->
                                val validarAntesDeGuardar: (() -> Unit)? = if (requiereConexionParaApartar) {
                                    if (sinConexionDePagoMixto()) throw PagoMixtoSinConexion()
                                    val comprobarConexion = {
                                        vigencia?.invoke()
                                        if (sinConexionDePagoMixto()) throw PagoMixtoSinConexion()
                                    }
                                    comprobarConexion
                                } else vigencia
                                reservarEfectivo(generacion, anterioresDeEstaVenta, cart, total, cashReceivedCents, result.changeCents, tipCapturado, splitCapturado, llaveCapturada, manualCapturado, tenderCapturado, pedidoCapturado, ordenCapturada, empleadoCapturado, clienteCapturado, ratingCapturado, venueCapturado, provisionalCapturada, permiteColaCapturada, cajaCapturada, actorCapturado, nombreActorCapturado, papelCapturado, restanteEsperadoCents = restanteEsperadoCapturado, antesDeGuardar = validarAntesDeGuardar, redondeoCents = redondeoCapturado, modoDeRedondeo = modoCapturado, cajaDelAparato = cajaDelAparatoCapturada, loQueVio = loQueVio(intentoMixto, mesaCapturada?.mesa, ordenCapturada))
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: PagoMixtoSinConexion) {
                            if (generacion == paymentGeneration) {
                                // El bloqueo corre antes del INSERT. Todavía no hay captura que reintentar.
                                intentoDeLaMesaEnCaja = null
                                volverAlTotalSinConexion()
                            }
                            return@launch
                        } catch (e: NoPasoAlGuardar) {
                            noSeCobraPorLaPuerta(e.texto, generacion, alNoPasarCapturado)
                            return@launch
                        } catch (e: Exception) {
                            // Una reserva de otra apertura o identidad no modifica la venta vigente.
                            if (generacion == paymentGeneration && secureStorage.venueId == venueCapturado && secureStorage.userId == actorCapturado) {
                                _state.value = PaymentFlowState.Error(
                                    message = e.message ?: "No se pudo guardar el cobro. Intenta de nuevo antes de recibir el pago.",
                                    source = PaymentErrorSource.UNKNOWN,
                                )
                            }
                            return@launch
                        }
                    }
                    // Con apartado de efectivo puro, su venta la anota la salida de `EN_VUELO`; con CUALQUIER apartado, su orden no se cancela.
                    val apartado = apartadoDelCobro == Apartado.EFECTIVO
                    val reservado = apartadoDelCobro != Apartado.NINGUNO
                    val hasRealProducts = cart?.let(::hasProductItems) ?: false

                    // TABLE_SERVICE: a preset createdOrderId (PAYING table session)
                    // routes cash through the order-based path even though the
                    // seeded cart only carries the "Cuenta Mesa N" amount line.
                    // D2 etapa 2: también la venta rápida DIVIDIDA (su reserva ya es ORDER, `OrderRepository.aceptaCrearOrden`).
                    if (hasRealProducts || ((!ordenCapturada.isNullOrBlank() || creaOrden(pedidoCapturado)) && cart != null)) {
                        // Order-based cash payment: create order once, then reuse it across retries.
                        val orderRequest = requireNotNull(pedidoCapturado)
                        val existingOrderId = ordenCapturada
                        if (!existingOrderId.isNullOrBlank()) {
                            recordCashPaymentForOrder(
                                generacion = generacion,
                                orderId = existingOrderId,
                                total = total,
                                cashReceivedCents = cashReceivedCents,
                                changeCents = result.changeCents,
                                orderRequest = orderRequest,
                                tipCapturado = tipCapturado,
                                splitCapturado = splitCapturado,
                                llaveCapturada = llaveCapturada,
                                manualCapturado = manualCapturado,
                                tenderCapturado = tenderCapturado,
                                venueCapturado = venueCapturado,
                                actorCapturado = actorCapturado,
                                nombreActorCapturado = nombreActorCapturado,
                                empleadoCapturado = empleadoCapturado,
                                clienteCapturado = clienteCapturado,
                                ratingCapturado = ratingCapturado,
                                provisionalCapturada = provisionalCapturada,
                                permiteColaCapturada = permiteColaCapturada,
                                cajaCapturada = cajaCapturada,
                                conApartado = apartado,
                                mesaCapturada = mesaCapturada,
                                papel = papelCapturado,
                                capturaPrevia = origenCapturado.esCapturaPrevia,
                                cajaParaElServidor = cajaParaElServidor,
                                restanteEsperadoCents = restanteEsperadoCapturado,
                                intentoMixto = intentoMixto,
                                redondeoCents = redondeoCapturado,
                                modoDeRedondeo = modoCapturado,
                                cajaDelAparato = cajaDelAparatoCapturada,
                            )
                        } else {
                            val orderExternalId = llaveCapturada
                            // Familia B (rediseño r9): tras leer la caja y guardar el apartado (dos suspensiones), el folio de la
                            // comanda sólo es de ESTA venta si sigue en pantalla.
                            if (!otraVenta(venta)) externalIdDeLaVenta = orderExternalId
                            if (cerradoPorElTotal) return@launch // D7: la orden con premio nace sólo aquí
                            onCreacionIncierta(cart.identidadDeVenta, orderExternalId)
                            if (!otraVenta(venta)) {
                                anotarComboEnviado(cart)
                                if (comboEnviado != null) {
                                    llaveDelAltaConCombo = orderExternalId
                                    venueDelAltaConCombo = venueCapturado
                                    resolverDeLaAltaConCombo = resolverCreacion
                                }
                            }
                            val salioAntes = intentoDeAlta(orderExternalId)
                            val orderResult = if (laCajaEsperaSuApertura(cajaCapturada)) Result.failure(EsperaSuTurno()) else orderRepository.createOrder(
                                orderRequest,
                                staffId = empleadoCapturado,
                                customerId = clienteCapturado,
                                orderType = cart.orderType,
                                externalId = orderExternalId,
                                // 🔴 El premio viaja también en EFECTIVO. Antes este camino
                                // creaba la orden sin él: el cajero tocaba «Aplicar premio» y
                                // el cliente pagaba completo sin que nadie se enterara.
                                stampRewardId = cart.pendingStampRewardId?.takeIf { cart.premioAplica },
                                stampRewardExpectedDiscount = cart.stampRewardCents.takeIf { it > 0 },
                                capturedVenueId = venueCapturado,
                                permisoDeGerente = permisoCapturado,
                                stampRewardVersion = cart.pendingStampReward?.takeIf { cart.premioAplica }?.versionSiEsCombo(),
                                // Fase 2 (S4): con un combo, lo recibido y el MODO del intento aunque su ajuste sea 0 (`modoCapturado`
                                // queda null con ajuste 0, r12 #1). «Ya pagó de otra forma» y un tipo del catálogo: el total, OFF.
                                stampRewardCash = efectivoDelCombo(cart, cashReceivedCents, total, tipCapturado, modoDelIntento,
                                    exacto = manualCapturado != null || tenderCapturado != null),
                                stampRewardSkipParts = cart.partesQueSeSaltan(),
                            )
                            orderResult.fold(
                                onSuccess = { orderResponse ->
                                    // 🔴 Ronda final (A3): la orden es de una venta que ya no está en pantalla. Existe en el servidor
                                    // (lo que ocurrió se conserva), pero nada de ella se escribe en la venta nueva.
                                    // Aquí el billete ya está en la mano: esa orden nunca se cancela (R5, corrección del agregado 4).
                                    // Con apartado, nada más: el de efectivo lo da por cobrado el barrido y el de «Ya pagó de otra forma» lo
                                    // decide una persona (ruling N1). SIN apartado (venta con premio) nada lo haría: se cobra ya, con el
                                    // contexto de esta venta y el total que vio la cajera (el del servidor no se adopta: escribiría en la
                                    // nueva). Si el servidor no aplicó el premio, la orden queda con saldo y la ve el gerente.
                                    if (otraVenta(venta)) {
                                        val ordenDeEstaVenta = orderResponse.data?.id
                                        if (!reservado && !ordenDeEstaVenta.isNullOrBlank()) {
                                            recordCashPaymentForOrder(
                                                generacion = generacion,
                                                orderId = ordenDeEstaVenta,
                                                total = total,
                                                cashReceivedCents = cashReceivedCents,
                                                changeCents = result.changeCents,
                                                orderRequest = orderRequest,
                                                tipCapturado = tipCapturado,
                                                splitCapturado = splitCapturado,
                                                llaveCapturada = llaveCapturada,
                                                manualCapturado = manualCapturado,
                                                tenderCapturado = tenderCapturado,
                                                venueCapturado = venueCapturado,
                                                actorCapturado = actorCapturado,
                                                nombreActorCapturado = nombreActorCapturado,
                                                empleadoCapturado = empleadoCapturado,
                                                clienteCapturado = clienteCapturado,
                                                ratingCapturado = ratingCapturado,
                                                provisionalCapturada = provisionalCapturada,
                                                permiteColaCapturada = permiteColaCapturada,
                                                cajaCapturada = cajaCapturada,
                                                conApartado = false,
                                                mesaCapturada = mesaCapturada,
                                                papel = papelCapturado,
                                                capturaPrevia = origenCapturado.esCapturaPrevia,
                                                cajaParaElServidor = cajaParaElServidor,
                                                restanteEsperadoCents = restanteEsperadoCapturado,
                                                redondeoCents = redondeoCapturado,
                                                modoDeRedondeo = modoCapturado,
                                                cajaDelAparato = cajaDelAparatoCapturada,
                                            )
                                        }
                                        return@fold
                                    }
                                    val orderId = orderResponse.data?.id
                                    if (orderId.isNullOrBlank()) {
                                        _state.value = PaymentFlowState.Error(
                                            message = "No se pudo obtener la orden creada",
                                            source = PaymentErrorSource.SERVER,
                                        )
                                        return@fold
                                    }
                                    resolverCreacion(orderExternalId)
                                    llavesConAltaEnviada -= orderExternalId
                                    createdOrderId = orderId
                                    // Como en la tarjeta: el folio real va en el ticket de esta parte y de las siguientes.
                                    createdOrderNumber = orderResponse.data?.orderNumber
                                    recordarFolio()
                                    ordenCreadaPorEsteFlujo = true
                                    alVolverElAlta(orderResponse)
                                    if (generacion != paymentGeneration) {
                                        cancelarLoCreadoTrasCancelar(orderId)
                                        return@fold
                                    }
                                    // Fix round 1 #2: como en tarjeta, la venta que ya no se cobra con este cuerpo no registra el efectivo.
                                    if (orderResponse.data?.stampReward?.cobrable == false) {
                                        decidirVentaNoCobrable(orderId, generacion)
                                        return@fold
                                    }
                                    // El efectivo ya está en la mano, así que el
                                    // total del server sólo se adopta si el
                                    // dinero recibido alcanza; si no, se cobra el
                                    // estimado (como hasta hoy) en vez de dejar
                                    // al cajero pidiendo centavos de vuelta.
                                    // 🔴 Antes, el precio que decidió el servidor: el estimado sale del carrito corregido.
                                    val porFuera = cobradoPorFuera(manualCapturado, tenderCapturado)
                                    val cambios = cambiosQueCorrigen(orderRequest, orderResponse, porFuera)
                                    val estimado = if (corregirPrecios(cambios, congelar = true)) currentBaseAmount() + tipCapturado else total
                                    val hayAvisoDePrecio = cambios.isNotEmpty() || totalAntesDelRechazoDePrecio != null
                                    val adoptado = adoptarTotalDelServer(orderRequest, orderResponse, estimado)
                                    // 🔴 Decisión «B» del founder (27-nov): UNA función decide importe, ajuste y cambio cuando el SERVIDOR
                                    // corrige el total, con lo que vio la cajera (`total`) y el efectivo en la mano. Con modo null es la regla
                                    // de hoy: el total del servidor si alcanza; si no, el que vio la cajera.
                                    // 🔴 hz:afea9bc6:D8: el SERVIDOR ya no respetó un paquete o 2x1 (o sus productos cambiaron) y el cliente ya pagó por fuera: no hay
                                    // nada que volver a elegir ni cambio que dar. Se registra lo que entró, suba o baje la cuenta, y abajo se dice la diferencia. Como los vales.
                                    val llevaPaquete = orderRequest.items.any { it.promotionRef != null }
                                    val yaEntroConOtroTotal = porFuera && llevaPaquete && adoptado != total
                                    val decision = decidirTrasCorreccion(total, if (yaEntroConOtroTotal) total else adoptado, cashReceivedCents, modoDelIntento)
                                    // 🔴 Con premio no son centavos: el premio no se aplicó (o por menos) y el efectivo recibido no cubre el
                                    // total real NI redondeado (regla 4). NO se registra un cobro corto —dejaría la cuenta debiendo y la caja la
                                    // daría por liquidada—: se vuelve a elegir cómo paga, con el total real y el motivo a la vista. La orden ya
                                    // existe, así que el siguiente intento cobra contra ELLA, sin crear otra. «Faltan» = lo que pedirá el
                                    // siguiente intento (T + r(T) − recibido).
                                    val totalQuePediraCents = cashReceivedCents + decision.faltanCents
                                    if (cart.pendingStampRewardId != null && decision.faltanCents > 0) {
                                        if (hayAvisoDePrecio) publicarAvisoDePrecio(totalNuevoCents = adoptado)
                                        _avisoDelPremio.value = avisoDeEfectivoCortoPorPremio(
                                            orderResponse.data?.stampReward,
                                            totalRealCents = totalQuePediraCents,
                                            recibidoCents = cashReceivedCents,
                                        )
                                        isProcessingPayment = false
                                        _state.value = PaymentFlowState.SelectingPaymentMethod(adoptado)
                                        return@fold
                                    }
                                    // D5: lo mismo con un cupón que cambió de valor entre validarlo y cobrar; la orden ya lo trae.
                                    if (orderRequest.couponCode != null && decision.faltanCents > 0) {
                                        if (hayAvisoDePrecio) publicarAvisoDePrecio(totalNuevoCents = adoptado)
                                        _avisoDelPremio.value = avisoDeEfectivoCortoPorCupon(totalRealCents = totalQuePediraCents, recibidoCents = cashReceivedCents)
                                        isProcessingPayment = false
                                        _state.value = PaymentFlowState.SelectingPaymentMethod(adoptado)
                                        return@fold
                                    }
                                    // hz:afea9bc6:D8: lo mismo con un paquete que subió. Un centavo es redondeo, como en tarjeta.
                                    if (llevaPaquete && adoptado > total + 1 && decision.faltanCents > 0) {
                                        _avisoDePrecio.value = avisoDeEfectivoCortoPorLaCuenta(totalQuePediraCents, cashReceivedCents)
                                        isProcessingPayment = false
                                        _state.value = PaymentFlowState.SelectingPaymentMethod(adoptado)
                                        return@fold
                                    }
                                    val totalFinal = decision.amountCents
                                    if (totalFinal != adoptado) serverTotalOverrideCents = null
                                    val redondeoFinal = decision.roundingCents
                                    val modoFinal = modoDelIntento?.name?.takeIf { redondeoFinal != 0 }
                                    // r10 #3: con el efectivo ya en la mano, el aviso del cambio va en los dos sentidos («Devuelve $X más de
                                    // cambio» o «El cambio correcto es $Y: diste $X de más»). Codex POS r1 #3: lo decide el cambio, no
                                    // `priceChanges` (un cupón o una promoción mueven el total sin mandarlo).
                                    if (hayAvisoDePrecio || decision.diferenciaDeCambioCents != 0) {
                                        publicarAvisoDePrecio(
                                            totalNuevoCents = totalFinal,
                                            cambioDeMasCents = decision.diferenciaDeCambioCents,
                                            cambioCorrectoCents = decision.cambioCents,
                                        )
                                    }
                                    if (yaEntroConOtroTotal) avisoDePagoPorFueraConOtroTotal(adoptado, total, esPagoCompleto())?.let { _avisoDePrecio.value = it }
                                    // 🔴 Codex r10 #1 + agregado 1: el apartado lleva el importe que de verdad se cobra y su orden ANTES de
                                    // mandarlo. Si la app muere o la venta se suelta, el barrido lo da por cobrado (y la cola lo sube) con
                                    // ESTE importe, y su venta en el cajón lleva su orden. Redondeo: con su ajuste y su cambio definitivos, en
                                    // la MISMA escritura.
                                    // D1: el papel se vuelve a tomar: sigue siendo ESTA venta, y el servidor pudo corregir sus precios. La
                                    // reserva lo guarda con el importe nuevo (Codex código r3 #1) y el `/pay` lo manda igual.
                                    val papelNuevo = papelDeLaParte()
                                    // r10 #2: una venta con premio o cupón no se apartó antes de crear su orden; ahora que existe (con el premio o
                                    // el cupón ya validados), su fila se escribe ANTES del `/pay`, para que un cierre de la app no la pierda.
                                    val apartadoTrasCrear = if (!reservado && (cart.pendingStampRewardId != null || orderRequest.couponCode != null)) {
                                        try {
                                            com.avoqado.pos.payment.domain.PuertaDelEfectivo.candadoDe(orderId).withLock {
                                                reservarEfectivo(generacion, anterioresDeEstaVenta, cart, totalFinal, cashReceivedCents, decision.cambioCents, tipCapturado, splitCapturado, llaveCapturada, manualCapturado, tenderCapturado, orderRequest, orderId, empleadoCapturado, clienteCapturado, ratingCapturado, venueCapturado, provisionalCapturada, permiteColaCapturada, cajaCapturada, actorCapturado, nombreActorCapturado, papelNuevo, restanteEsperadoCents = restanteEsperadoCapturado, redondeoCents = redondeoFinal, modoDeRedondeo = modoFinal, trasCrearLaOrden = true, cambioEnsenadoCents = result.changeCents.takeIf { it != decision.cambioCents }, cajaDelAparato = cajaDelAparatoCapturada)
                                            }
                                        } catch (e: kotlinx.coroutines.CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            Log.e("💵", "No se pudo guardar el cobro de la orden nueva $llaveCapturada: ${e.message}")
                                            if (!otraVenta(venta)) {
                                                isProcessingPayment = false
                                                _state.value = PaymentFlowState.Error(
                                                    message = "No se pudo guardar el cobro. Intenta de nuevo antes de recibir el pago.",
                                                    source = PaymentErrorSource.UNKNOWN,
                                                )
                                            }
                                            return@fold
                                        }
                                    } else Apartado.NINGUNO
                                    if (reservado) {
                                        try {
                                            // 🔴 D13 (Codex r8 #1): ligar el apartado a la orden recién nacida la hace aparecer en su cola; va
                                            // bajo el candado de ESA orden, así no se cuela entre la lectura y el apartado de otra pantalla que
                                            // ya la cobra con foto («Pedidos → detalle»).
                                            com.avoqado.pos.payment.domain.PuertaDelEfectivo.candadoDe(orderId).withLock {
                                                cashPaymentRepository.actualizarApartado(
                                                    llaveCapturada, venueCapturado, totalFinal - tipCapturado, orderId,
                                                    lineasDelTicket = papelNuevo?.copia(totalFinal - tipCapturado),
                                                    cashRoundingCents = redondeoFinal,
                                                    cashRoundingMode = modoFinal,
                                                    changeCents = decision.cambioCents.takeIf { it != result.changeCents },
                                                )
                                            }
                                        } catch (e: kotlinx.coroutines.CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            // Como el apartado mismo: sin el importe en disco no sale el POST. El reintento lo vuelve a escribir.
                                            Log.e("💵", "No se pudo guardar el importe nuevo del apartado $llaveCapturada: ${e.message}")
                                            if (!otraVenta(venta)) {
                                                _state.value = PaymentFlowState.Error(
                                                    message = "No se pudo guardar el cobro. Intenta de nuevo antes de recibir el pago.",
                                                    source = PaymentErrorSource.UNKNOWN,
                                                )
                                            }
                                            return@fold
                                        }
                                    }
                                    recordCashPaymentForOrder(
                                        generacion = generacion,
                                        orderId = orderId,
                                        total = totalFinal,
                                        cashReceivedCents = cashReceivedCents,
                                        changeCents = decision.cambioCents,
                                        orderRequest = orderRequest,
                                        tipCapturado = tipCapturado,
                                        splitCapturado = splitCapturado,
                                        llaveCapturada = llaveCapturada,
                                        manualCapturado = manualCapturado,
                                        tenderCapturado = tenderCapturado,
                                        venueCapturado = venueCapturado,
                                        actorCapturado = actorCapturado,
                                        nombreActorCapturado = nombreActorCapturado,
                                        empleadoCapturado = empleadoCapturado,
                                        clienteCapturado = clienteCapturado,
                                        ratingCapturado = ratingCapturado,
                                        provisionalCapturada = provisionalCapturada,
                                        permiteColaCapturada = permiteColaCapturada,
                                        cajaCapturada = cajaCapturada,
                                        conApartado = apartado || apartadoTrasCrear == Apartado.EFECTIVO,
                                        mesaCapturada = mesaCapturada,
                                        papel = papelNuevo,
                                        // Founder 18-oct («A»): con red, el aviso ya se lo dijo al cajero; sin red sí es alerta.
                                        precioAceptadoEnPantalla = cambios.isNotEmpty() && totalFinal != total,
                                        capturaPrevia = origenCapturado.esCapturaPrevia,
                                        cajaParaElServidor = cajaParaElServidor,
                                        restanteEsperadoCents = restanteEsperadoCapturado,
                                        redondeoCents = redondeoFinal,
                                        modoDeRedondeo = modoFinal,
                                        cajaDelAparato = cajaDelAparatoCapturada,
                                    )
                                },
                                onFailure = { error ->
                                    // D14: un 4xx del camino no la resuelve. D7 (r9 #2): lo primero (sólo borra la marca de ESE id).
                                    val sinVenta = altaSinVenta(error, orderExternalId, salioAntes)
                                    if (sinVenta) resolverCreacion(orderExternalId)
                                    if (otraVenta(venta)) return@fold // ronda final (A3): otra venta en pantalla
                                    alFallarElAlta(error, sinVenta)
                                    // Fase 2 (r9 #4): el efectivo no alcanzó para el combo: el SERVIDOR no creó nada; vuelve al carrito con el premio.
                                    if (generacion == paymentGeneration && salirPorRechazoDelCombo(error, cart, llaveEnDuda = !sinVenta)) return@fold
                                    if (generacion == paymentGeneration && ventaConComboCanceladaAlCrear(error)) return@fold
                                    // 🔴 D7: el SERVIDOR no creó la venta (su total no era el que vio el cliente): ni apartado ni registro; el
                                    // cobro se cierra y el CARRITO toma la corrección.
                                    val porFuera = cobradoPorFuera(manualCapturado, tenderCapturado)
                                    val totalCambiado = correccionDelRechazo(error, cart, porFuera)
                                    if (totalCambiado != null) {
                                        // Codex r6 #1: `total` es lo que dijo la hoja («Se registra $110.00») y lo que transfirió el cliente, con su propina.
                                        // D27 (Codex r3 #2): el vale que entra al cajón también lo entregó ya el cliente: no es `porFuera`, pero se dice.
                                        val yaPago = manualCapturado != null || tenderCapturado != null
                                        guardarTotalCambiado(totalCambiado, cart, total.takeIf { yaPago }, tipCapturado)
                                        estrenarLlaveTrasRechazoDeOrden(error)
                                        if (generacion != paymentGeneration) cancelarLoCreadoTrasCancelar(orderId = null) else cerrarCobroPorTotalCambiado()
                                        return@fold
                                    }
                                    if (generacion != paymentGeneration) {
                                        cancelarLoCreadoTrasCancelar(orderId = null)
                                        return@fold
                                    }
                                // 409 de precio: nada se creó ni se cobró. Antes de mirar si es encolable.
                                    val cambios = (error as? OrderRepository.ServerException)?.cambiosDePrecio.orEmpty()
                                    if (cambios.isNotEmpty()) {
                                        volverAElegirTrasCambioDePrecio(error, cambios, totalAntes = total, tipCapturado = tipCapturado)
                                        return@fold
                                    }
                                    // hz:e0b12f00:D2: nada se creó; su apartado se borra y la siguiente vez se pide el PIN, con la MISMA llave.
                                    if (esCortesiaQuePideGerente(error)) {
                                        alPedirCortesiaElServidor(error)
                                        return@fold
                                    }
                                    val isQueueable = OrderRepository.isQueueableError(error) ||
                                        (error is OrderRepository.ServerException && OrderRepository.isQueueableHttpCode(error.code))
                                    if (isQueueable && cart.pendingStampRewardId != null && cart.premioAplica) {
                                        // 🔴 El canje de lealtad es online A PROPÓSITO (regla offline §5, como
                                        // Square): no se encola ni se registra. El cajero reintenta (la misma
                                        // llave deduplica si la creación sí llegó) o quita el premio.
                                        _state.value = PaymentFlowState.Error(
                                            message = MENSAJE_PREMIO_SIN_RED,
                                            source = PaymentErrorSource.NETWORK,
                                        )
                                    } else if (isQueueable && cart.couponCode != null) {
                                        // 🔴 D5: el cupón, igual: necesita validarse, y encolado se subiría como un descuento libre.
                                        _state.value = PaymentFlowState.Error(
                                            message = MENSAJE_CUPON_SIN_RED,
                                            source = PaymentErrorSource.NETWORK,
                                        )
                                    } else if (isQueueable && (cart.pideAprobacionDeGerente || pideAprobacionPorElServidor)) {
                                        // 🔴 D4 (Codex r2 #1): igual que el cupón: sin red este descuento no entra, ni a la cola.
                                        _state.value = PaymentFlowState.Error(
                                            message = DESCUENTO_CON_APROBACION_SIN_RED,
                                            source = PaymentErrorSource.NETWORK,
                                        )
                                    } else if (isQueueable && cortesiaDeProductoConPin(cart)) {
                                        // 🔴 D15 (Codex r1 #1): un producto regalado con el PIN de un gerente tampoco va a la cola.
                                        _state.value = PaymentFlowState.Error(
                                            message = CORTESIA_DE_PRODUCTO_SIN_RED,
                                            source = PaymentErrorSource.NETWORK,
                                        )
                                    } else if (isQueueable) {
                                        val idEnCola = cashPaymentRepository.queueCashPayment(
                                            orderRequest = orderRequest,
                                            amountCents = total - tipCapturado,
                                            tipCents = tipCapturado,
                                            splitType = splitCapturado,
                                            staffId = empleadoCapturado,
                                            customerId = clienteCapturado,
                                            idempotencyKey = llaveCapturada,
                                            cashTenderedCents = cashReceivedCents,
                                            changeCents = result.changeCents,
                                            rating = ratingCapturado,
                                            orderId = null,
                                            orderExternalId = orderExternalId,
                                            manualMethod = manualCapturado,
                                            tenderType = tenderCapturado,
                                            venueId = venueCapturado,
                                            cajaDelCobro = cajaCapturada,
                                            cajaDelAparato = cajaDelAparatoCapturada,
                                            lineasDelTicket = papelCapturado?.copia(total - tipCapturado),
                                            cashRoundingCents = redondeoCapturado,
                                            cashRoundingMode = modoCapturado,
                                        )
                                        // FIX B4: Record cash sale in drawer even on offline queue
                                        recordCashSale(total + redondeoCapturado, null, manualCapturado, tenderCapturado, venueCapturado, actorCapturado, nombreActorCapturado, llaveCapturada, conApartado = apartado, roundingCents = redondeoCapturado, cajaDelCobro = cajaDelAparatoCapturada)
                                        // Codex r9 #5: encolar suspende. Si mientras tanto empezó otra venta, su éxito no se pinta en ella.
                                        if (otraVenta(venta)) return@fold
                                        _state.value = PaymentFlowState.Success(
                                            totalAmount = total + redondeoCapturado,
                                            roundingCents = redondeoCapturado,
                                            method = PaymentMethod.CASH,
                                            changeAmount = result.changeCents,
                                            isQueued = true,
                                            colaDelCobro = com.avoqado.pos.payment.data.model.ColaDelCobro.Pagos(idEnCola),
                                        )
                                        autoPrintAfterPayment(PaymentMethod.CASH, result.changeCents)
                                    } else {
                                        // Non-queueable error (validation, auth, etc.)
                                        // hz:3d4be3d8:D3: con este código no se guardó nada: su apartado se borra ya, o subiría como
                                        // cobrado si la app muere en esta pantalla. Los demás «no» siguen con D2 v7: lo decide la cajera.
                                        if ((error as? OrderRepository.ServerException)?.codigo == DESCUENTO_SIN_COMPROBAR) {
                                            borrarApartadosDeEstaVenta()
                                            if (otraVenta(venta)) return@fold
                                        }
                                        estrenarLlaveTrasRechazoDeOrden(error)
                                        _state.value = errorAlCrearLaOrden(error, conDineroEnMano = true)
                                    }
                                },
                            )
                        }
                    } else {
                        // Fast payment (custom amount, no products)
                        // Send amount WITHOUT tip, tip separately
                        val subtotal = total - tipCapturado
                        // Sólo con carrito: sin él, este camino no encola (lo perdería) y sigue en línea, como hoy.
                        val fastResult = if (cart != null && laCajaEsperaSuApertura(cajaCapturada)) Result.failure(EsperaSuTurno()) else orderRepository.recordFastCashPayment(
                            amount = subtotal,
                            staffId = empleadoCapturado,
                            tip = tipCapturado,
                            splitType = splitCapturado,
                            idempotencyKey = llaveCapturada,
                            manualMethod = manualCapturado,
                            tenderType = tenderCapturado,
                            // 🔴 EL CLIENTE DE LA VENTA. Es el valor CONGELADO al abrir el
                            // cobro (`clienteDelCobro` de CheckoutScreen → startPaymentFlow),
                            // nunca el flujo vivo del carrito. Sin esta línea la venta rápida
                            // nacía anónima aunque el cajero sí lo hubiera elegido.
                            customerId = clienteCapturado,
                            capturedVenueId = venueCapturado,
                            cashRoundingCents = redondeoCapturado,
                            cashRoundingMode = modoCapturado,
                            cajaDelCobro = cajaQueViaja(venueCapturado, cajaCapturada, cajaDelAparatoCapturada, manualCapturado, tenderCapturado),
                            cashDrawerSessionId = cajaParaElServidor,
                            rating = ratingCapturado,
                            referralCode = pedidoCapturado?.referralCode,
                            tarjetaPorConfirmar = tarjetaPorConfirmarDe(generacion, llaveCapturada),
                        )
                        fastResult.fold(
                            onSuccess = { fast ->
                                // 🔴 Ronda 1 (I2): otra venta ya está en pantalla. El cobro de ésta SÍ ocurrió: su cajón se registra,
                                // pero su recibo, su cliente y su éxito no se escriben sobre la venta nueva.
                                if (generacion != paymentGeneration) {
                                    recordCashSale(total + redondeoCapturado, null, manualCapturado, tenderCapturado, venueCapturado, actorCapturado, nombreActorCapturado, llaveCapturada, conApartado = apartado, roundingCents = redondeoCapturado, cajaDelCobro = cajaDelAparatoCapturada)
                                    return@fold
                                }
                                lastPaymentId = fast.paymentId
                                // Recibo → QR en pantalla del cliente y recibo impreso.
                                fast.receiptAccessKey?.let { lastReceiptAccessKey = it }
                                fast.receiptUrl?.let { lastReceiptUrl = it }
                                // 🔴 La pantalla NO puede mentir: si el server no vinculó al
                                // cliente, el recibo no puede seguir enseñándolo puesto. Se
                                // suelta para que vuelva a ofrecer "Agregar cliente" — que es
                                // justo la reasignación, sin volver a cobrar nada.
                                if (fast.customerLinkWarning != null) {
                                    attachedCustomerId = null
                                    _attachedCustomerName.value = null
                                }
                                recordCashSale(total + redondeoCapturado, null, manualCapturado, tenderCapturado, venueCapturado, actorCapturado, nombreActorCapturado, llaveCapturada, conApartado = apartado, roundingCents = redondeoCapturado, cajaDelCobro = cajaDelAparatoCapturada)
                                // 🔴 D16: este camino (cobro rápido en efectivo) NUNCA pasa por
                                // `autoPrintAfterPayment`, así que sin
                                // congelar `lastReceipt` AQUÍ, el primer toque de «Imprimir» en la
                                // pantalla de éxito arma el recibo con la hora de ESE toque — no la
                                // de la venta (revisión de conjunto, I2).
                                lastReceipt = buildReceiptSnapshot(PaymentMethod.CASH, result.changeCents, redondeoCents = redondeoCapturado)
                                abrirCajonSiCorresponde(PaymentMethod.CASH, total + redondeoCapturado)
                                _state.value = PaymentFlowState.Success(
                                    totalAmount = total + redondeoCapturado,
                                    roundingCents = redondeoCapturado,
                                    method = PaymentMethod.CASH,
                                    changeAmount = result.changeCents,
                                    paymentId = fast.paymentId,
                                    receiptAccessKey = fast.receiptAccessKey,
                                    receiptUrl = fast.receiptUrl,
                                    // El server no pudo vincular al cliente: se AVISA (ámbar)
                                    // y el cobro queda como está. Jamás se vuelve a cobrar.
                                    customerLinkWarning = fast.customerLinkWarning,
                                )
                            },
                            onFailure = { error ->
                                // 🔴 D2 v7 punto 7: 2xx con lo local fallido = COBRADO, encolado con su llave; nunca un error cancelable.
                                val registrado = error is OrderRepository.CobroRegistradoSinGuardar
                                val isQueueable = registrado || OrderRepository.isQueueableError(error) ||
                                    (error is OrderRepository.ServerException && OrderRepository.isQueueableHttpCode(error.code))
                                if (isQueueable) {
                                    // FIX B1: Actually queue the fast-cash payment for offline sync
                                    // FIX B4: Also record cash sale in drawer
                                    val idEnCola = if (registrado) {
                                        llaveCapturada.also { cashPaymentRepository.darPorCobrado(it) }
                                    } else if (cart != null) {
                                        cashPaymentRepository.queueCashPayment(
                                            orderRequest = requireNotNull(pedidoCapturado),
                                            amountCents = total - tipCapturado,
                                            tipCents = tipCapturado,
                                            splitType = splitCapturado,
                                            staffId = empleadoCapturado,
                                            customerId = clienteCapturado,
                                            idempotencyKey = llaveCapturada,
                                            cashTenderedCents = cashReceivedCents,
                                            changeCents = result.changeCents,
                                            rating = ratingCapturado,
                                            orderId = null,
                                            manualMethod = manualCapturado,
                                            tenderType = tenderCapturado,
                                            venueId = venueCapturado,
                                            cajaDelCobro = cajaCapturada,
                                            cajaDelAparato = cajaDelAparatoCapturada,
                                            cashRoundingCents = redondeoCapturado,
                                            cashRoundingMode = modoCapturado,
                                        )
                                    } else {
                                        null
                                    }
                                    recordCashSale(total + redondeoCapturado, null, manualCapturado, tenderCapturado, venueCapturado, actorCapturado, nombreActorCapturado, llaveCapturada, conApartado = apartado, roundingCents = redondeoCapturado, cajaDelCobro = cajaDelAparatoCapturada)
                                    if (generacion != paymentGeneration) return@fold // ronda 1 (I2): otra venta en pantalla
                                    // 🔴 Mismo hueco de D16 que arriba, camino encolado: sin esto
                                    // el ticket de una venta rápida que se guardó offline también
                                    // toma la hora de cuando alguien la imprima, no la de la venta.
                                    lastReceipt = buildReceiptSnapshot(PaymentMethod.CASH, result.changeCents, redondeoCents = redondeoCapturado)
                                    abrirCajonSiCorresponde(PaymentMethod.CASH, total + redondeoCapturado)
                                    _state.value = PaymentFlowState.Success(
                                        totalAmount = total + redondeoCapturado,
                                        roundingCents = redondeoCapturado,
                                        method = PaymentMethod.CASH,
                                        changeAmount = result.changeCents,
                                        isQueued = true,
                                        colaDelCobro = idEnCola?.let { com.avoqado.pos.payment.data.model.ColaDelCobro.Pagos(it) },
                                    )
                                } else {
                                    if (generacion != paymentGeneration) return@fold // ronda 1 (I2): otra venta en pantalla
                                    _state.value = PaymentFlowState.Error(
                                        message = error.message ?: "Error al registrar pago",
                                        // hz:f32fb920:D9: un 403 ya se explicó con su ventana; «Reintentar» daría el mismo 403.
                                        source = if (error is OrderRepository.ServerException && error.code == 403) PaymentErrorSource.RECHAZADO else PaymentErrorSource.SERVER,
                                    )
                                }
                            },
                        )
                    }
                }
            }
            is CashPaymentResult.InsufficientFunds -> {
                // Se queda en el cobro para volver a capturar lo recibido. Hay que soltarlo: si no, el siguiente
                // intento de efectivo se ignoraba en silencio y el cobro quedaba atorado (pendiente del 19-oct).
                // iOS hace lo mismo: regresa a pedir el efectivo (`confirmCashPayment`).
                isProcessingPayment = false
            }
        }
    }

    /**
     * B3 (IVA B2b): un rechazo de NEGOCIO del servidor (4xx) se dice tal cual, sin prefijo — p. ej. «Esta cuenta está
     * cancelada, abre una nueva.» —, igual que en iOS. Lo demás conserva el texto de siempre.
     */
    private fun mensajeDelCobroFallido(error: Throwable): String {
        val delServidor = (error as? OrderRepository.ServerException)?.takeIf { it.code in 400..499 }?.message
        if (!delServidor.isNullOrBlank()) return delServidor
        // D39 (D3, 26-nov): la cuenta con canje no guarda el cobro en el aparato; sin respuesta no se sabe si entró, y la llave es la misma.
        val sinRespuesta = OrderRepository.isQueueableError(error) ||
            (error is OrderRepository.ServerException && OrderRepository.isQueueableHttpCode(error.code))
        return if (soloConConexion && sinRespuesta) COBRO_SIN_RESPUESTA_SOLO_CON_RED
        else "No se pudo registrar el pago: ${error.message ?: "error desconocido"}"
    }

    /**
     * 🔴 DINERO. hz:0dc01bdd:D1 (Codex r5 #1): por qué ya no se cobra una cuenta del SERVIDOR que se abrió para cobrar; null = se
     * cobra. Con el cobro abierto pudo volver rechazado un cambio suyo, casi siempre porque otra caja ya la cobró: abrirla ahora la pondría en
     * gris. La que se abrió sin internet recibe su dinero como siempre, y un efectivo que ya está en la cola se termina de registrar.
     */
    private suspend fun rechazoConElCobroAbierto(venueId: String, mesa: MesaCapturada?, llave: String): String? {
        val cuenta = mesa?.mesa?.takeIf { !it.isProvisional } ?: return null
        return try {
            if (syncOutbox.tieneElIntento(llave)) return null
            // Las mismas llaves con que se calculó el saldo: también las cuentas que se juntaron en ésta y aquélla con la que nació.
            val llaves = cuenta.idsDeLaOrden + tableServiceRepository?.llavesEnLaCola(venueId, cuenta.orderId).orEmpty()
            syncOutbox.trabajoSinResolverDeLaOrden(venueId, llaves).takeIf { it.rechazados > 0 }
                ?.let { com.avoqado.pos.tables.presentation.motivoDeRechazo(it.cobroRechazado) }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { // sin leerla no se sabe si la cuenta sigue limpia, y su saldo salió de lo guardado
            Log.w("💳", "No se pudo revisar la cola antes del efectivo: ${e.message}")
            com.avoqado.pos.tables.presentation.MESA_COBROS_SIN_LEER
        }
    }

    /** La llave del último efectivo que se mandó a la cola de mesas: pudo quedar guardado, así que su preparación no se suelta. */
    private var efectivoMandadoALaCola: String? = null

    /** Codex r6 #1: se detuvo ANTES de la cola: ese pago preparado nunca salió. Con su intento guardado, volver a entrar exigía internet. */
    private fun soltarIntentoQueNoSalio(llave: String) {
        val foto = preparacionDeMesa.value
        if (foto.intento?.llave == llave && efectivoMandadoALaCola != llave) guardarPreparacion(foto.copy(intento = null).sinAutorizacion())
    }

    private suspend fun recordCashPaymentForOrder(
        /**
         * 🔴 Ronda 1 (I2): la venta (generación) de este cobro. Si cuando contesta el servidor ya hay OTRA venta en pantalla, el
         * cobro sí ocurrió (su cajón se registra y su llave ya quedó en disco), pero no pinta nada ni toca la venta nueva.
         */
        generacion: Int,
        orderId: String,
        total: Int,
        cashReceivedCents: Int,
        changeCents: Int,
        orderRequest: CreateOrderRequest,
        tipCapturado: Int,
        splitCapturado: String,
        llaveCapturada: String,
        manualCapturado: com.avoqado.pos.payment.domain.ManualPaymentMethod?,
        tenderCapturado: com.avoqado.pos.payment.domain.TenderTypeOption?,
        venueCapturado: String,
        actorCapturado: String,
        nombreActorCapturado: String,
        empleadoCapturado: String,
        clienteCapturado: String?,
        ratingCapturado: Int?,
        provisionalCapturada: Boolean,
        permiteColaCapturada: Boolean,
        /** La caja abierta al confirmar ([cajaAbiertaAlConfirmar]). */
        cajaCapturada: String?,
        /** Rediseño r9: este cobro dejó un apartado de efectivo puro; su venta en el cajón la anota su salida de `EN_VUELO`. */
        conApartado: Boolean,
        /** La mesa de esta venta, fotografiada al empezar el cobro (familia B). */
        mesaCapturada: MesaCapturada?,
        /** El servidor cambió el precio EN LÍNEA y el cajero ya vio el aviso: ese importe no es alerta para el gerente. */
        precioAceptadoEnPantalla: Boolean = false,
        /** D1: el papel de esta parte ([papelDeLaParte]); su copia viaja en el `/pay` y en la cola. Null = no viaja. */
        papel: PapelDelCobro? = null,
        /** El efectivo ya se recibió: el `/pay` va con `isOfflineReplay`. Quien lo llama lo captura antes de la primera suspensión. */
        capturaPrevia: Boolean = origenDelCobro.esCapturaPrevia,
        /** D12 (Codex r1 #4): la caja ya traducida al id del servidor; viaja en el PRIMER envío de una captura previa. */
        cajaParaElServidor: String? = null,
        /** D12: el saldo que la cuenta debe quedar; el MISMO que el de la reserva ([reservarEfectivo]). null = no aplica. */
        restanteEsperadoCents: Int? = null,
        intentoMixto: IntentoDeParteMixta? = null,
        /** Redondeo de efectivo: el ajuste de caja de este intento y su modo (0/null = sin). [total] sigue siendo la venta exacta. */
        redondeoCents: Int = 0,
        modoDeRedondeo: String? = null,
        /** M1: la caja del aparato con que EMPEZÓ esta venta (`cajaDelCobro`), capturada por quien llama. */
        cajaDelAparato: String?,
    ) {
        // Send amount WITHOUT tip, tip separately
        val subtotal = total - tipCapturado
        val etiqueta = tenderCapturado?.name ?: manualCapturado?.label
        val recibido = cashReceivedCents.takeIf { tenderCapturado == null && manualCapturado == null }

        // Offline-first Corte C: mesa abierta SIN red (sesión provisional) —
        // la orden aún no existe en el server, así que el cobro va como intent
        // PAY_CASH al outbox con el UUID local. El reducer lo aplicará DESPUÉS
        // del OPEN_TABLE/ADD_ITEMS del mismo dispositivo (FIFO). Regla
        // "Backgrounded": si el replay lo rechaza, la cuenta queda visible en
        // cuarentena — jamás se pierde una venta en silencio.
        if (provisionalCapturada) {
            val vId = venueCapturado
            if (vId.isNotBlank()) {
                efectivoMandadoALaCola = llaveCapturada
                val idEnCola = syncOutbox.enqueue(
                    vId,
                    com.avoqado.pos.core.data.sync.SyncIntentTypes.PAY_CASH,
                    kotlinx.serialization.json.buildJsonObject {
                        // D5 · B1: la mesa del servidor cobrada por la cola de mesas lleva su id real; la provisional, su UUID local.
                        val porLaCola = mesaCapturada?.mesa?.takeIf { it.cobroSinRed }
                        put(if (porLaCola?.isProvisional == false) "orderId" else "localOrderId", kotlinx.serialization.json.JsonPrimitive(orderId))
                        put("amountCents", kotlinx.serialization.json.JsonPrimitive(subtotal))
                        put("tipCents", kotlinx.serialization.json.JsonPrimitive(tipCapturado))
                        // Sin esto, un cobro con terminal ajena hecho sin red
                        // se reproduciría como EFECTIVO y descuadraría el corte.
                        if (tenderCapturado != null) {
                            put("tenderTypeId", kotlinx.serialization.json.JsonPrimitive(tenderCapturado.id))
                            put("tenderRevision", kotlinx.serialization.json.JsonPrimitive(tenderCapturado.revision))
                        } else manualCapturado?.let { m ->
                            put("method", kotlinx.serialization.json.JsonPrimitive(m.serverMethod))
                            m.externalSource?.let { put("externalSource", kotlinx.serialization.json.JsonPrimitive(it)) }
                        }
                        // 🔴 La caja de la venta (efectivo sin red en el turno correcto): el servidor saca de ahí el turno.
                        cajaCapturada?.let { put("cashDrawerSessionId", kotlinx.serialization.json.JsonPrimitive(it)) }
                        // Varias cajas (hz:de3ca3e4:D1, vc-r1 #8): la caja del APARATO con la que empezó este cobro, en SU intento.
                        cajaDelAparato?.let { put("cajaDelCobro", kotlinx.serialization.json.JsonPrimitive(it)) }
                        // D5 · B2b (piloto): lo que la tablet creía que debía la cuenta ANTES de este cobro. Si el SERVIDOR tiene otro
                        // saldo deja `COBRO_SIN_RED_CON_DIFERENCIA` en la bitácora (no cambia ni rechaza el cobro). La provisional no lo manda,
                        // salvo la que se separó sin red (hz:14c40593:D4): su importe es la parte que se calculó al separarla.
                        porLaCola?.let { loQueVio(intentoMixto, it, orderId) }?.let { vio ->
                            put("expectedBalanceBeforeCents", kotlinx.serialization.json.JsonPrimitive(vio.saldoCents))
                            vio.version?.let { put("versionVista", kotlinx.serialization.json.JsonPrimitive(it)) }
                        }
                        // hz:e37ffebf:D4: las estrellas del cliente viajan con el cobro, como en `/pay`.
                        OrderRepository.calificacionParaElServidor(ratingCapturado)
                            ?.let { put("reviewRating", kotlinx.serialization.json.JsonPrimitive(it)) }
                        // Redondeo de efectivo: el ajuste y su modo viajan en el intento (guardado ANTES de la red); el replay manda éstos.
                        if (redondeoCents != 0 && modoDeRedondeo != null) {
                            put("cashRoundingCents", kotlinx.serialization.json.JsonPrimitive(redondeoCents))
                            put("cashRoundingMode", kotlinx.serialization.json.JsonPrimitive(modoDeRedondeo))
                        }
                    },
                    cashTenderedCents = cashReceivedCents, changeCents = changeCents, splitType = splitCapturado,
                    // 19-oct (mesa sin red retenida): lo que la mesa debía al empezar el cobro, menos lo cobrado. Al confirmarse, si
                    // el servidor (que valora con el precio de HOY) deja otro saldo, el gerente ve DIFERENCIA.
                    restanteEsperadoCents = mesaCapturada?.mesa?.takeIf { it.orderId == orderId }?.let { (it.totalCents - subtotal).coerceAtLeast(0) },
                    // D5 · B0: el id es la llave del cobro. Si el INSERT entró y algo después falló, «Reintentar» reusa la fila (la
                    // cola ignora un id repetido) en vez de encolar un segundo cobro; el servidor deduplica por este id.
                    id = llaveCapturada,
                )
                recordCashSale(total + redondeoCents, orderId, manualCapturado, tenderCapturado, venueCapturado, actorCapturado, nombreActorCapturado, llaveCapturada, conApartado = conApartado, roundingCents = redondeoCents, cajaDelCobro = cajaDelAparato)
                if (generacion != paymentGeneration) return // ronda 1 (I2): otra venta en pantalla
                val exito = PaymentFlowState.Success(
                    totalAmount = total + redondeoCents,
                    roundingCents = redondeoCents,
                    method = PaymentMethod.CASH,
                    changeAmount = changeCents,
                    isQueued = true,
                    colaDelCobro = ColaDelCobro.Outbox(idEnCola),
                )
                if (!publicarParteMixta(exito, tipCapturado, intentoMixto, etiqueta, recibido)) {
                    _state.value = exito
                    autoPrintAfterPayment(PaymentMethod.CASH, changeCents)
                }
                return
            }
        }
        // Sólo si se puede encolar: un cobro que no admite cola (vales por área) sigue en línea, como hoy.
        val payResultDelEnvio = if (permiteColaCapturada && (laCajaEsperaSuApertura(cajaCapturada) || laCuentaTieneCambiosPorSubir(venueCapturado, mesaCapturada))) Result.failure(EsperaSuTurno()) else orderRepository.recordCashPayment(
            orderId = orderId,
            amount = subtotal,
            staffId = empleadoCapturado,
            tip = tipCapturado,
            splitType = splitCapturado,
            idempotencyKey = llaveCapturada,
            manualMethod = manualCapturado,
            tenderType = tenderCapturado,
            capturedVenueId = venueCapturado,
            importeAceptadoCents = subtotal.takeIf { precioAceptadoEnPantalla },
            capturaPrevia = capturaPrevia,
            // D1: la copia del papel de esta parte. Nunca en el intent PAY_CASH de arriba (mesa provisional): queda fuera de la promesa.
            lineasDelTicket = papel?.copia(subtotal),
            cashDrawerSessionId = cajaParaElServidor,
            cashRoundingCents = redondeoCents,
            cashRoundingMode = modoDeRedondeo,
            // hz:52819893:D3: lo que faltaba al leer la cuenta para este pago (como la tarjeta del pago mixto). Si otra caja abonó en
            // medio y ya no cabe, el SERVIDOR no lo recorta ni lo registra (409): abajo se relee la mesa sin abrir el cajón. Sólo el
            // efectivo de siempre (Codex D3 #2): el apartado de un método del negocio no se borra tras un rechazo y quedaría vivo.
            expectedRemainingCents = intentoMixto?.preparado?.saldoBaseEsperadoCents?.takeIf { recibido != null },
            cajaDelCobro = cajaQueViaja(venueCapturado, cajaCapturada, cajaDelAparato, manualCapturado, tenderCapturado),
            rating = ratingCapturado,
            tarjetaPorConfirmar = tarjetaPorConfirmarDe(generacion, llaveCapturada),
        )
        // hz:f32fb920:D1, opción A del founder (7-dic): el REENVÍO de un pago de vales recibió un rechazo (no «sin respuesta»). Ningún
        // tipo de error prueba si el primer envío entró (Codex r4-r6), así que se le pregunta al SERVIDOR por la llave: si lo tiene, la
        // venta sigue por el éxito normal con lo que él registró (importe, propina, redondeo y saldo; Codex r7 #1). Si no lo tiene o no
        // contesta, el rechazo se enseña y el reenvío sigue (un primer envío lento puede guardarse después, r7 #2): «Cancelar» sale.
        // Sólo efectivo puro: `by-key` no ve otros métodos.
        val payResult = payResultDelEnvio.exceptionOrNull()
            ?.takeIf { error ->
                pagoDeValesSinRespuesta?.first == generacion && manualCapturado == null && tenderCapturado == null &&
                    error !is OrderRepository.CobroRegistradoSinGuardar && !OrderRepository.isQueueableError(error) &&
                    !(error is OrderRepository.ServerException && OrderRepository.isQueueableHttpCode(error.code))
            }
            ?.let { orderRepository.pagoDeValesPorLlave(venueCapturado, llaveCapturada, orderId) }
            ?.let { Result.success(it) }
            ?: payResultDelEnvio
        payResult.fold(
            onSuccess = { result ->
                result.enOtraCuenta?.let { tableServiceRepository?.avisarAlPlano(it) }
                // Una segunda caja pudo mover la orden mientras cobrábamos. En
                // ese caso el server recorta SÓLO efectivo de cajón al saldo
                // fresco y devuelve el importe/cambio que de verdad registró.
                // Pantalla, ticket y arqueo deben contar ese resultado; los
                // campos opcionales conservan el fallback para servers viejos.
                // Un payload imposible no puede desbordar Int y convertir una
                // venta positiva en un movimiento negativo. Igual que iOS,
                // ante cualquier inconsistencia conservamos el total local.
                // 🔴 Codex r10 #1: la MISMA función con la que la salida de `EN_VUELO` anota el cajón (no existe dos veces).
                val retenido = OrderRepository.importeCobradoEnEfectivo(
                    result.recordedAmountCents, result.recordedTipCents, total + redondeoCents, cashRetainedCents = result.cashRetainedCents,
                )
                // Redondeo de efectivo: el que registró el SERVIDOR (topado si otra caja abonó a la vez); si no lo dice, el que se mandó.
                val redondeoRegistrado = result.cashRoundingCents ?: redondeoCents.takeIf { retenido == total + redondeoCents } ?: 0
                // 🔴 Ronda 1 (I2): otra venta ya está en pantalla. El cobro de ésta SÍ ocurrió (el servidor lo tiene y su recibo
                // también): se registra su cajón, pero su saldo, su recibo y su éxito no se escriben sobre la venta nueva.
                if (generacion != paymentGeneration) {
                    recordCashSale(retenido, orderId, manualCapturado, tenderCapturado, venueCapturado, actorCapturado, nombreActorCapturado, llaveCapturada, conApartado = conApartado, roundingCents = redondeoRegistrado, cajaDelCobro = cajaDelAparato)
                    if (intentoMixto == null) liberarLaMesaDeOtraVenta(mesaCapturada, orderId, result)
                    return@fold
                }
                lastPaymentId = result.paymentId
                // 🔴 El saldo que queda lo dice el server. Ver `buildCompletion`.
                adoptarSaldoDelServer(result.remainingBalanceCents, result.orderPaymentStatus)
                // 🔴 EL CAMBIO ES LO QUE SALE DEL CAJÓN: recibido − lo que de
                // verdad se cobró. NUNCA `result.authoritativeChangeCents`.
                //
                // Son dos cosas distintas que se llamaban igual, y confundirlas
                // borró el cambio de TODA venta en efectivo con productos (ticket
                // de Testarudo, 10-sep-2026: el cliente dio $550 sobre $544.50 y
                // el recibo imprimió «Recibido: $544.50» sin renglón de cambio):
                //
                //   · aquí        cambio = recibido − cobrado  → lo que se le regresa al cliente
                //   · en el server `changeCents` = lo que sobró del importe ENVIADO
                //     sobre el saldo de la orden. Como le mandamos exactamente el
                //     saldo, en un cobro normal vale SIEMPRE 0.
                //
                // Esta resta subsume el caso que motivó el campo del server (otra
                // caja movió la orden y el server recortó el importe al saldo
                // fresco): al restar sobre el total REALMENTE cobrado, el sobrante
                // recortado ya queda dentro del cambio, sin sumar dos fuentes.
                //
                // Contrato con Rappi 2b (21-oct, Task S2 del SERVIDOR): si la respuesta trae `cashRetainedCents` (lo que se
                // queda en el cajón por este cobro: hoy importe + propina registrados; Rappi le sumará su PAY_IN), el cambio
                // es recibido − eso. Sin él (servidor viejo), la resta de arriba. Sigue sin usarse `changeCents`.
                // Rappi 2b (Codex plan r1 #3): UN total para caja, pantalla de éxito y ticket: lo que se quedó en el cajón
                // (incluye lo cobrado por cuenta de Rappi). En un cobro normal `cashRetainedCents` = importe + propina: igual.
                val finalChange = (cashReceivedCents - retenido).coerceAtLeast(0)
                // Recibo → QR en pantalla del cliente y recibo impreso.
                result.receiptAccessKey?.let { lastReceiptAccessKey = it }
                result.receiptUrl?.let { lastReceiptUrl = it }
                finishAreaTicketPayment()
                recordCashSale(retenido, orderId, manualCapturado, tenderCapturado, venueCapturado, actorCapturado, nombreActorCapturado, llaveCapturada, conApartado = conApartado, roundingCents = redondeoRegistrado, cajaDelCobro = cajaDelAparato)
                val exito = PaymentFlowState.Success(
                    totalAmount = retenido,
                    roundingCents = redondeoRegistrado,
                    method = PaymentMethod.CASH,
                    changeAmount = finalChange,
                    paymentId = result.paymentId,
                    receiptAccessKey = result.receiptAccessKey,
                    receiptUrl = result.receiptUrl,
                    inventoryWarningMessage = result.inventoryWarningMessage,
                )
                val saldoDelPost = if (result.orderPaymentStatus.equals("PAID", ignoreCase = true)) 0
                else result.remainingBalanceCents?.takeIf { it >= 0 }
                if (!publicarParteMixta(exito, result.recordedTipCents ?: tipCapturado, intentoMixto, etiqueta, recibido,
                        saldoDelPost = saldoDelPost,
                        propinaRegistradaCents = result.recordedTipCents,
                        enOtraCuenta = result.enOtraCuenta,
                    )) {
                    _state.value = exito
                    autoPrintAfterPayment(PaymentMethod.CASH, finalChange)
                }
            },
            onFailure = { error ->
                // 🔴 D2 v7 punto 7: 2xx con lo local fallido = COBRADO, encolado con su llave; nunca un error cancelable.
                val registrado = error is OrderRepository.CobroRegistradoSinGuardar
                val isQueueable = OrderRepository.isQueueableError(error) ||
                    (error is OrderRepository.ServerException && OrderRepository.isQueueableHttpCode(error.code))
                if (registrado || (isQueueable && permiteColaCapturada)) {
                    // Codex r14 A5: con el 2xx comprobado, lo que el servidor registró: cajón, pantalla y cambio, como el camino normal.
                    val cobrado = (error as? OrderRepository.CobroRegistradoSinGuardar)?.importeCobradoCents ?: (total + redondeoCents)
                    val cambio = if (registrado) (cashReceivedCents - cobrado).coerceAtLeast(0) else changeCents
                    val idEnCola = if (registrado) llaveCapturada.also { cashPaymentRepository.darPorCobrado(it, cobrado) } else cashPaymentRepository.queueCashPayment(
                        // El pago capturado y el pedido completo son datos distintos.
                        orderRequest = orderRequest,
                        amountCents = total - tipCapturado,
                        tipCents = tipCapturado,
                        splitType = splitCapturado,
                        staffId = empleadoCapturado,
                        customerId = clienteCapturado,
                        idempotencyKey = llaveCapturada,
                        cashTenderedCents = cashReceivedCents,
                        changeCents = changeCents,
                        rating = ratingCapturado,
                        orderId = orderId,
                        manualMethod = manualCapturado,
                        tenderType = tenderCapturado,
                        venueId = venueCapturado,
                        cajaDelCobro = cajaCapturada,
                        cajaDelAparato = cajaDelAparato,
                        lineasDelTicket = papel?.copia(total - tipCapturado),
                        restanteEsperadoCents = restanteEsperadoCents,
                        cashRoundingCents = redondeoCents,
                        cashRoundingMode = modoDeRedondeo,
                    )
                    recordCashSale(cobrado, orderId, manualCapturado, tenderCapturado, venueCapturado, actorCapturado, nombreActorCapturado, llaveCapturada, conApartado = conApartado, roundingCents = redondeoCents, cajaDelCobro = cajaDelAparato)
                    if (generacion != paymentGeneration) return@fold // ronda 1 (I2): otra venta en pantalla
                    if (registrado) finishAreaTicketPayment()
                    val exito = PaymentFlowState.Success(
                        totalAmount = cobrado,
                        roundingCents = redondeoCents,
                        method = PaymentMethod.CASH,
                        changeAmount = cambio,
                        isQueued = true,
                        colaDelCobro = com.avoqado.pos.payment.data.model.ColaDelCobro.Pagos(idEnCola),
                    )
                    if (!publicarParteMixta(exito, tipCapturado, intentoMixto, etiqueta, recibido)) {
                        _state.value = exito
                        autoPrintAfterPayment(PaymentMethod.CASH, cambio)
                    }
                } else {
                    if (generacion != paymentGeneration) return@fold // ronda 1 (I2): otra venta en pantalla
                    // hz:f32fb920:D1: los vales no van a la cola. Sin respuesta no se sabe si el pago entró, y el latido puede olvidar el
                    // apartado (lo ve PAID) mientras la CAJERA lee el aviso: «Reintentar» manda ESTE mismo pago, con su llave y su orden,
                    // sin volver a armar los vales. Si ya había entrado, el SERVIDOR contesta el mismo cobro.
                    if (isQueueable && !permiteColaCapturada && !soloConConexion) {
                        pagoDeValesSinRespuesta = generacion to suspend {
                            recordCashPaymentForOrder(
                                generacion = generacion, orderId = orderId, total = total, cashReceivedCents = cashReceivedCents,
                                changeCents = changeCents, orderRequest = orderRequest, tipCapturado = tipCapturado,
                                splitCapturado = splitCapturado, llaveCapturada = llaveCapturada, manualCapturado = manualCapturado,
                                tenderCapturado = tenderCapturado, venueCapturado = venueCapturado, actorCapturado = actorCapturado,
                                nombreActorCapturado = nombreActorCapturado, empleadoCapturado = empleadoCapturado,
                                clienteCapturado = clienteCapturado, ratingCapturado = ratingCapturado,
                                provisionalCapturada = provisionalCapturada, permiteColaCapturada = permiteColaCapturada,
                                cajaCapturada = cajaCapturada, conApartado = conApartado, mesaCapturada = mesaCapturada,
                                precioAceptadoEnPantalla = precioAceptadoEnPantalla, papel = papel, capturaPrevia = capturaPrevia,
                                cajaParaElServidor = cajaParaElServidor, restanteEsperadoCents = restanteEsperadoCents,
                                intentoMixto = intentoMixto, redondeoCents = redondeoCents, modoDeRedondeo = modoDeRedondeo,
                                cajaDelAparato = cajaDelAparato,
                            )
                        }
                        _state.value = PaymentFlowState.Error(message = COBRO_SIN_RESPUESTA_SOLO_CON_RED, source = PaymentErrorSource.SERVER)
                        return@fold
                    }
                    // A3 (decisión 16): un folio cuya cuenta ya se canceló. El 400 prueba que nada se registró (se decide bajo el
                    // candado de la orden, después de la llave): sus apartados se borran ANTES de enseñar el error, así salir sin
                    // «Cancelar» ya no los da por cobrados. Si el disco falla, siguen del flujo como hoy («Cancelar» reintenta).
                    if (intentoMixto?.preparado != null && error is OrderRepository.ServerException &&
                        error.code in 400..499 && !OrderRepository.isQueueableHttpCode(error.code)
                    ) {
                        // hz:77a30fe8:D8: suspendieron la sucursal y la sesión ya se cerró con este efectivo en camino. No se registró y nadie
                        // puede volver a cobrarlo desde aquí: en vez de borrarse, se suelta y sube desde la otra sucursal con su misma llave.
                        if (error.code == 401 && !intentoMixto.sigueVigente()) {
                            soltarLosApartadosDeEstaVenta()
                            return@fold
                        }
                        val llave = intentoMixto.preparado.llave
                        val otraCaja = otraCajaMovioLaCuenta(error)
                        val yaPagada = otraCaja && error.codigo == null
                        // D6 #3: con «ya está pagada», «otra forma» se retiene con su motivo en vez de quedar para un «Sí se cobró».
                        if (descartar(listOf(llave), porCuentaYaPagada = yaPagada)) {
                            apartadosDeEstaVenta -= llave
                            if (apartadoDelIntento == llave) apartadoDelIntento = null
                            if (intentoMixto.sigueVigente()) {
                                // D3: otra caja abonó o liquidó en medio y no se registró nada: se relee la mesa, como con la tarjeta.
                                val aviso = if (yaPagada) ServerErrorText.CUENTA_YA_PAGADA else mensajeDelCobroFallido(error)
                                detenerPreparacion(aviso)
                                if (otraCaja) releerTrasCambioDeOtraCaja(aviso)
                            }
                        } else if (intentoMixto.sigueVigente()) {
                            _state.value = PaymentFlowState.Error("El pago requiere revisión en Pendientes.", PaymentErrorSource.SERVER)
                        }
                        return@fold
                    }
                    val cuentaCancelada = error is OrderRepository.ServerException && error.code == 400 && error.codigo == CODIGO_CUENTA_CANCELADA
                    // hz:ca384958:D3 (Codex r4, regresión): la venta con combo que la limpieza canceló, también sin apartado de efectivo
                    // (el cierre en $0 del combo): sin DELETE y sólo «Volver al carrito», como el reintento que vuelve por la terminal.
                    if (cuentaCancelada && !conApartado && ventaConCombo) {
                        mostrarVentaConComboCanceladaSola()
                        return@fold
                    }
                    val delFolio = if (conApartado && cuentaCancelada) siLaCuentaSeCancelo?.invoke() else null
                    if (delFolio != null) {
                        val llaves = apartadosDeEstaVenta.toList()
                        val borrados = descartar(llaves)
                        if (borrados) {
                            apartadosDeEstaVenta.removeAll(llaves.toSet())
                            if (apartadoDelIntento in llaves) apartadoDelIntento = null
                        }
                        if (generacion != paymentGeneration) return@fold
                        if (!borrados) {
                            // m3: la reserva sigue viva (del flujo). Nada de «cóbralo como venta normal» todavía: «Reintentar» borra primero.
                            textoDeFolioPorBorrar = delFolio
                            cancelacionFallida = true
                            _cancelFailure.value = com.avoqado.pos.payment.domain.CancelacionDeCobro.NO_SE_PUDO_CANCELAR_EL_COBRO
                            _state.value = PaymentFlowState.Error(
                                message = com.avoqado.pos.payment.domain.CancelacionDeCobro.NO_SE_PUDO_CANCELAR_EL_COBRO,
                                source = PaymentErrorSource.SERVER,
                            )
                            return@fold
                        }
                    }
                    _state.value = PaymentFlowState.Error(
                        message = delFolio ?: mensajeDelCobroFallido(error),
                        source = PaymentErrorSource.SERVER,
                    )
                }
            },
        )
    }

    fun sendReceiptWhatsApp(phone: String?, recipientCustomerId: String? = null) {
        val (paymentId, receiptAccessKey) = ticketEnPantalla()
        if (paymentId.isNullOrBlank() && receiptAccessKey.isNullOrBlank()) {
            _whatsAppResult.value = sinTicketQueMandar()
            return
        }
        // 🔴 Codex r14 B5: el envío de A termina; su resultado y su bandera sólo se publican si A sigue en pantalla.
        val venta = ventaEnCurso
        viewModelScope.launch {
            _whatsAppSending.value = true
            _whatsAppResult.value = null
            val resultado = orderRepository.sendReceiptWhatsApp(
                paymentId = paymentId,
                phone = phone,
                receiptAccessKey = receiptAccessKey,
                recipientCustomerId = recipientCustomerId,
            ).fold(
                onSuccess = { "Ticket enviado por WhatsApp" },
                onFailure = { com.avoqado.pos.payment.domain.textoDeTicketSinEnviar(it) },
            )
            if (otraVenta(venta)) return@launch
            _whatsAppResult.value = resultado
            _whatsAppSending.value = false
        }
    }

    fun sendReceiptEmail(email: String?, recipientCustomerId: String? = null) {
        val (paymentId, receiptAccessKey) = ticketEnPantalla()
        if (paymentId.isNullOrBlank() && receiptAccessKey.isNullOrBlank()) {
            _emailResult.value = sinTicketQueMandar()
            return
        }
        // 🔴 Codex r14 B5: el envío de A termina; su resultado y su bandera sólo se publican si A sigue en pantalla.
        val venta = ventaEnCurso
        viewModelScope.launch {
            _emailSending.value = true
            _emailResult.value = null
            val resultado = orderRepository.sendReceiptEmail(
                paymentId = paymentId,
                email = email,
                receiptAccessKey = receiptAccessKey,
                recipientCustomerId = recipientCustomerId,
            ).fold(
                onSuccess = { "Ticket enviado por correo" },
                onFailure = { com.avoqado.pos.payment.domain.textoDeTicketSinEnviar(it) },
            )
            if (otraVenta(venta)) return@launch
            _emailResult.value = resultado
            _emailSending.value = false
        }
    }

    /** hz:e255fb63:D1: al teléfono o correo de la ficha de ESTA venta, sin verlo. Lee la ficha al tocar: nunca la de la anterior. */
    fun sendReceiptWhatsAppAlCliente() {
        attachedCustomerId?.let { sendReceiptWhatsApp(null, recipientCustomerId = it) }
    }

    fun sendReceiptEmailAlCliente() {
        attachedCustomerId?.let { sendReceiptEmail(null, recipientCustomerId = it) }
    }

    fun retry() {
        if (cerradoPorElTotal) return // D7: tras el 409 de total, «Reintentar» no vuelve a crear; la X sale al carrito
        // D1 (Codex r5 #2): un toque viejo de «Reintentar tarjeta» con «Cancelar venta» ya en curso no abre el selector.
        if (cancelandoEstaVenta()) return
        // Fase 2 (fix round 1 #1, #8): la venta que no se cobra con este cuerpo no reintenta; la que no se pudo leer, se relee.
        val enError = _state.value as? PaymentFlowState.Error
        if (enError?.sinReintentar == true) return
        ventaPorReleer?.takeIf { enError != null }?.let { (id, sinImporte) -> decidirVentaNoCobrable(id, paymentGeneration, sinImporte); return }
        // D9 (hz:ca384958): la cajera pide intentar otra vez ESTA venta: su orden y su efectivo vuelven a tocar la red aunque la última
        // se haya quedado sin respuesta (`RendirseRapido`). Con la misma llave: si la primera sí llegó, el SERVIDOR devuelve la misma orden.
        // D13 (Codex r1 #2): mientras se le pregunta al SERVIDOR, otro toque no hace nada (ni otra pregunta ni otra marca).
        if (preguntaVigente() != null) return
        connectivityMonitor?.pedirReintento(paymentIdempotencyKey)
        // hz:f32fb920:D1: el pago de vales sin respuesta se reenvía tal cual; su apartado pudo olvidarse ya (el latido lo vio PAID).
        // No se gasta al tocar (Codex r4 #1): un 408/429/400 de un intermediario tampoco dice qué pasó con el primer envío, y la misma
        // llave hace inofensivo reenviarlo. Lo dejan atrás otro intento o otra venta (la generación).
        pagoDeValesSinRespuesta?.let { (generacion, reenviar) ->
            if (generacion == paymentGeneration && _state.value is PaymentFlowState.Error) {
                isProcessingPayment = true
                _state.value = PaymentFlowState.Processing(currentBaseAmount() + currentTipCents, efectivoEnVuelo = true)
                viewModelScope.launch(alFallarElEfectivo(generacion)) { reenviar() }
                return
            }
        }
        (_state.value as? LeyendoLaCuenta)?.let { lectura ->
            if (lectura.paso == Paso.REINTENTAR) {
                if (parteCobradaMixta != null) leerSaldoDeLaParteCobrada(lectura.aviso)
                else lecturaMixtaPendiente?.let {
                    // Sin este empujón la cola espera su propio reloj (hasta 60 s) y el toque sólo vuelve a esperar.
                    aperturaMixta?.venueId?.let { venue -> viewModelScope.launch { runCatching { syncOutbox.replayNow(venue) } } }
                    pedirLecturaDelPagoMixto(it.motivo, lectura.cambioCents, it.solicitudAprobada, it.faseAlReconectar, it.aviso)
                }
            }
            return
        }
        // Ronda final (M-1, espejo de iOS): tras «No se pudo cancelar el cobro», «Reintentar» reintenta la CANCELACIÓN.
        if (cancelacionFallida) {
            // A3 (m3): el folio vencido cuya reserva no se pudo borrar: se borra y ENTONCES se dice «cóbralo como venta normal».
            textoDeFolioPorBorrar?.let { texto ->
                viewModelScope.launch {
                    if (descartarApartadosDeEstaVenta()) {
                        textoDeFolioPorBorrar = null
                        _cancelFailure.value = null
                        _state.value = PaymentFlowState.Error(message = texto, source = PaymentErrorSource.SERVER)
                    }
                }
                return
            }
            cancelarVenta()
            return
        }
        if (lecturaMixtaPendiente != null) return
        if (aperturaMixta != null && _state.value is PaymentFlowState.Undetermined) {
            recheckCardCharge()
            return
        }
        // D10: «Reintentar» tocado casi a la vez que «Revisar ese cobro»: la revisión ya tiene la pantalla, y su respuesta regresa a esta venta.
        if (revisaCobroDeOtraVenta()) return
        // La consulta de una llave ya guardada sigue disponible aunque se haya cerrado la entrada a cobros nuevos.
        // Un desenlace sin cargo solamente ofrece terminales: el siguiente envío requiere otro toque.
        // hz:15ec4b14:D11: y la que nadie contestó, porque pudo subir mientras la cajera iba a ver la terminal.
        val pendiente = (undeterminedRequestId ?: dichoSinConfirmar).takeIf { selectedMethod == PaymentMethod.CARD }
        if (pendiente != null) {
            if (!bloquearPorEstadoDelCobroMixto()) reconcileThenOffer(pendiente, currentBaseAmount() + currentTipCents)
            return
        }
        if (bloquearCobroMixto()) return
        when (selectedMethod) {
            // D13 (Codex r2 #3/#4): con tarjeta no se arma la pregunta: volver a pedir la lista de terminales ya le pregunta al SERVIDOR
            // (cualquier respuesta suya apaga la bandera) y sin él la lista dice «Sin conexión…».
            // Codex r3 #1: con la mercancía en $0 por el combo, «Reintentar» vuelve a registrar $0 (sin lista de terminales).
            PaymentMethod.CARD -> if (mercanciaEnCeroPorCombo && selectedTerminalId != null) confirmPayment()
                // D10: pedir otra vez la lista de terminales (o un toque atrasado, con la revisión ya contestada) no borra cómo quedó el otro cobro.
                else if (!aplazarCobroHastaLeerLaMesa()) ofrecerTerminales(
                    currentBaseAmount() + currentTipCents, _avisoDeLoRevisado.value.takeIf { _state.value is PaymentFlowState.SelectingTerminal },
                )
            PaymentMethod.CASH -> {
                // D13 (hz:ca384958): su PIN o su descuento con aprobación no se deciden con la bandera vieja (`primeroElPinDeCortesia`).
                reintentoDeLaVenta = ventaEnCurso to PaymentMethod.CASH
                val tendered = lastCashTenderedCents ?: (currentBaseAmount() + currentTipCents)
                processCashPayment(tendered)
            }
            null -> {
                val total = currentBaseAmount() + currentTipCents
                _state.value = PaymentFlowState.SelectingPaymentMethod(total)
            }
        }
    }

    /**
     * El cobro con tarjeta consta como exitoso: se cierra el flujo como cualquier venta buena.
     *
     * Se usa igual cuando el éxito llega por la respuesta directa de la terminal que cuando se
     * descubre TARDE, re-consultando el estado durable. En ese segundo caso el cajero no ve
     * ningún error: el cobro salió bien, la app sólo se enteró después.
     */
    private suspend fun applyCardCharged(
        charged: TerminalPaymentResult.Success,
        total: Int,
        /** Se descubrió al cancelar: la pantalla lo DICE, porque el cajero creía cancelada la venta. */
        trasCancelar: Boolean = false,
        intentoMixto: IntentoDeParteMixta?,
    ) {
        if (intentoMixto != null && !intentoMixto.sigueVigente()) {
            handleStaleCardResult(charged)
            return
        }
        saldoQueVioLaPantalla = null // hz:bdd815fd:D5: este cobro ya movió lo que falta.
        // D7 (27-oct): la terminal no dice cuánto queda de una venta partida. Se le pregunta al SERVIDOR ANTES de soltar la
        // protección durable del cobro (`reconocerCobro`) y antes de publicar el éxito, que es lo que entrega el resultado
        // al carrito. Si el cajero se fue mientras tanto, el dinero no se pierde: va por el camino del desenlace tardío.
        var avisoDeSaldo: String? = null
        val ordenALeer = createdOrderId
        if (ordenALeer != null && mesaDelCobro == null && !esCobroDeVales() &&
            (continuaVentaPartida || _splitType.value != "FULLPAYMENT")
        ) {
            val generacion = paymentGeneration
            val saldo = leerSaldoTrasTarjeta(ordenALeer)
            if (generacion != paymentGeneration) {
                handleStaleCardResult(charged)
                return
            }
            if (saldo != null) {
                adoptarSaldoDelServer(saldo.remainingCents, saldo.paymentStatus)
            } else {
                saldoSinConfirmar = true
                avisoDeSaldo = AVISO_SALDO_SIN_CONFIRMAR
            }
        }
        undeterminedRequestId = null // el desenlace ya consta
        // H2: ESTE flujo lo aplica como SU pago: la entrada (marcada por la consulta que lo probó) sale de la lista, sin
        // dejar ni pendiente ni «SÍ pasó» sobre su propio cobro. Con copia guardada, su venta la suelta el carrito al retirar la copia
        // (Codex r4 #4); sin copia (Pedidos, pedidos en línea, una venta que no se guardó) no hay nada que volver a cobrar: se suelta ya
        // (Codex r5 #8: si no, sus marcas se juntaban sin salir nunca).
        charged.requestId?.takeIf { it.isNotBlank() }?.let {
            if (cartState?.carritoGuardadoId == null) {
                terminalPaymentService.adoptarCobro(it)
            } else {
                terminalPaymentService.reconocerCobro(it)
                cobrosConTarjetaAplicados += it
            }
        }
        lastPaymentId = charged.paymentId
        lastReceiptAccessKey = charged.receiptAccessKey
        lastReceiptUrl = charged.receiptUrl
        lastCardBrand = charged.cardBrand
        lastCardLastFour = charged.cardLastFour
        finishAreaTicketPayment()
        val exito = PaymentFlowState.Success(
            totalAmount = total,
            method = PaymentMethod.CARD,
            paymentId = charged.paymentId,
            receiptAccessKey = charged.receiptAccessKey,
            receiptUrl = charged.receiptUrl,
            cobroTrasCancelar = trasCancelar,
            avisoDeSaldo = avisoDeSaldo,
        )
        if (!publicarParteMixta(exito, currentTipCents, intentoMixto, tarjeta = charged)) {
            _state.value = exito
            autoPrintAfterPayment(PaymentMethod.CARD)
        }
    }

    /**
     * D7: dos intentos (un tropiezo de red no basta para rendirse) y 5 s en TOTAL como máximo: corre entre «la tarjeta
     * cobró» y «Cobro exitoso» (Codex fase 1 código r1 #2). null = no se pudo confirmar.
     */
    private suspend fun leerSaldoTrasTarjeta(orderId: String): OrderRepository.SaldoDeLaOrden? =
        kotlinx.coroutines.withTimeoutOrNull(5_000) {
            var saldo: OrderRepository.SaldoDeLaOrden? = null
            for (intento in 0 until 2) {
                saldo = orderRepository.saldoDeLaOrden(orderId)
                if (saldo != null) break
                if (intento == 0) kotlinx.coroutines.delay(500)
            }
            saldo
        }

    /**
     * El desenlace de la terminal llegó TARDE, después de que el cajero canceló y la pantalla
     * ya avanzó a otra cosa. Descartarlo es correcto para la NAVEGACIÓN; para el DINERO, no.
     *
     * 🔴 **Cancelar es una PETICIÓN, no una garantía.** Si la tarjeta ya se pasó, la terminal
     * cobra igual y el server reconcilia la fila a COMPLETED. El guard anterior tiraba ese
     * desenlace ENTERO —incluido el cobro exitoso—: el dinero salía y la venta quedaba marcada
     * como impaga. Nadie sabía que ese pago existía, y el cajero cobraba otra vez.
     *
     * Ahora la referencia del cobro se re-arma como pendiente en la lista DURABLE (disco), que
     * es la misma que sobrevive al cambio de pestaña y a la muerte del proceso. Esa misma venta la
     * espera al elegir tarjeta; cualquier otra la ve en el aviso de la selección de terminal, y
     * «Revisar» la abre por la ruta `fromPreviousSale`: informa del cargo viejo SIN pagar la venta nueva.
     */
    private fun handleStaleCardResult(result: TerminalPaymentResult) {
        val (outcomeDelResultado, requestId) = when (result) {
            is TerminalPaymentResult.Success ->
                CardChargeOutcome.Charged(result.paymentId) to result.requestId
            is TerminalPaymentResult.Error ->
                CardChargeOutcome.NotCharged(result.message) to null
            is TerminalPaymentResult.Undetermined ->
                CardChargeOutcome.Undetermined(result.message) to result.requestId
        }
        // 🔴 La cancelación durable pudo resolver ESTE cobro mientras su POST seguía en vuelo. Si
        // ya consta que no se cobró —o si esta pantalla ya aplicó el cobro que sí ocurrió—, el
        // resultado tardío no puede volver a armar la llave: dejaría a la venta siguiente pidiendo
        // resolver un cobro que ya está resuelto. La excepción, y es de dinero: un resultado que
        // trae paymentId ACREDITADO manda sobre el veredicto — ver `staleOutcome`.
        val conocido = requestId?.let { cancelacionDeCobro.desenlaceConocido(it) }
        val outcome = CardChargeDecision.staleOutcome(
            resultado = outcomeDelResultado,
            verdictoNoSeCobro = conocido is com.avoqado.pos.payment.domain.DesenlaceDeCancelacion.NoSeCobro,
            cobroYaAplicadoAEstaVenta =
                conocido is com.avoqado.pos.payment.domain.DesenlaceDeCancelacion.SeCobro &&
                    requestId == cobroAplicadoTrasCancelar,
        )
        // 🔴 Desde el 25-sep hay VARIOS pendientes: el desenlace tardío decide sólo sobre SU cobro y nunca toca la
        // entrada de otro (antes la ranura era una sola y el rezagado se quedaba sin lugar). Sin `requestId` —o en
        // blanco— no hay referencia que consultar: no se arma nada.
        //
        // 🔴 P2 de Codex (20-sep): un ÉXITO tardío de ESTE cobro manda sobre una declaración ya aceptada — si
        // el cobro sí pasó, la afirmación del cajero no puede silenciarlo. Cualquier otro desenlace obsoleto NO
        // repone lo que la declaración soltó.
        val pending = requestId?.takeIf { it.isNotBlank() }
        val enDisco = pending?.let {
            terminalPaymentService.aplicarDesenlaceTardio(it, outcome, aunSiFueDeclarado = outcome is CardChargeOutcome.Charged)
        } ?: true
        if (!enDisco) {
            // Nada se descarta en silencio: si hubo una cancelación registrada, su intención lo vuelve a entregar.
            Log.w("PaymentFlow", "⚠️ El desenlace tardío del cobro $pending no quedó en disco")
        }
        // Esta pantalla ya no gobierna ese cobro: la lista durable manda. Su venta lo espera; las demás lo ven
        // en el aviso (no paga la venta nueva).
        if (pending != null && CardChargeDecision.quedaPendienteTrasDesenlaceTardio(outcome)) {
            Log.w("PaymentFlow", "⚠️ Se canceló, pero el cobro no consta como no cobrado (requestId: $pending)")
        } else {
            Log.d("PaymentFlow", "⏭️ Resultado obsoleto tras cancelar: consta que no se cobró")
        }
    }

    /**
     * Vuelve a preguntarle al server cómo quedó un cobro sin resolver y actúa según el desenlace:
     * cobró → flujo normal; no cobró → recién ahí se ofrece cobrar; sigue sin saberse → la
     * pantalla honesta. **Nunca dispara un cargo.**
     *
     * @param ajeno C1: el cobro que ocupa la terminal («Revisar ese cobro»). Su desenlace no entra a la lista durable de
     *   este aparato: ni por esta consulta ni por un resultado que llegue después de cerrar el flujo.
     */
    private fun reconcileThenOffer(
        requestId: String,
        total: Int,
        encabezado: String? = null,
        automatica: Boolean = false,
        ajeno: Boolean = false,
    ) {
        val enVuelo = consultaEnVuelo
        if (enVuelo != null && enVuelo.generacion == paymentGeneration) {
            // D2 (relevo, 15-oct): el cajero tocó «Volver a consultar» con la automática en vuelo (con WiFi malo dura hasta
            // 35 s). No sale otra consulta: la que va en vuelo pasa a ser SUYA — ve «Consultando…» y su desenlace, también
            // «no se sabe». Si no, el botón parecía muerto.
            if (!automatica && enVuelo.automatica && enVuelo.requestId == requestId) {
                enVuelo.automatica = false
                (_state.value as? PaymentFlowState.Undetermined)?.let { _state.value = it.copy(checking = true) }
            }
            return
        }
        val propia = ConsultaEnVuelo(requestId, paymentGeneration, automatica)
        consultaEnVuelo = propia
        // D4: el apartado de ESTE cobro, por si la sesión se suelta mientras se consulta; si un latido ya la soltó, el que se fotografió
        // al mandarlo (Codex D4 r3 #1: sin él, la relectura no podía ver que otra caja ya la liquidó).
        val apartadoDelCobro = sesionDelCobro?.let { id ->
            areaTicketRepository.session.current()?.takeIf { it.id == id } ?: apartadoDelUltimoEnvio?.takeIf { it.id == id }
        }
        // `encabezado` = se REVISA sin adoptar (`fromPreviousSale`). La pantalla tiene que seguir hablando de ESE cobro:
        // «Volver a consultar» y la declaración lo buscan aquí, porque no es el cobro de esta pantalla.
        val fromPreviousSale = encabezado != null
        val intentoMixto = envioMixtoEnCurso?.takeIf { it.requestId == requestId }?.parte
        if (encabezado != null) cobroEnRevision = CobroEnRevision(requestId, encabezado, ajeno)
        val pendingMessage = conEncabezado(encabezado, CardChargeDecision.UNDETERMINED_MESSAGE)
        // D2: la consulta automática no pinta «Consultando…»: el cajero no tocó nada.
        if (!automatica) {
            _state.value = PaymentFlowState.Undetermined(
                totalAmount = total,
                message = pendingMessage,
                checking = true,
                fromPreviousSale = fromPreviousSale,
            )
        }
        viewModelScope.launch {
            val outcome = try {
                terminalPaymentService.resolveOutcome(requestId, enSegundoPlano = automatica, ajeno = ajeno)
            } finally { if (consultaEnVuelo === propia) consultaEnVuelo = null }
            // Si el cajero la hizo suya a medio camino, se aplica como la del botón.
            val sigueAutomatica = propia.automatica
            if (propia.generacion != paymentGeneration) {
                if (ajeno) {
                    // C1: el flujo que lo revisaba ya se cerró. El cobro ajeno no se vuelve propio por llegar tarde: su
                    // aparato lo cuida y el servidor lo concilia.
                    Log.d("PaymentFlow", "⏭️ Revisión obsoleta del cobro ajeno $requestId: no entra a la lista de este aparato")
                    return@launch
                }
                handleStaleCardResult(if (outcome is TerminalPaymentResult.Success) outcome.copy(requestId = requestId) else outcome)
                return@launch
            }
            // D2: la automática sólo gobierna el «Cobro sin confirmar» QUIETO que la lanzó — una declaración en vuelo
            // (`checking`) manda sobre ella. «No se sabe» conserva la pantalla; sólo una señal acreditada de terminal
            // libre actualiza su presentación, sin reemplazar el motivo de rechazo, salvo el que esa respuesta desmiente.
            //
            // Ronda 2: y sólo si la pantalla sigue hablando de ESE cobro. Una declaración liberada y un cobro nuevo de la
            // venta (otra solicitud) no los gobierna el desenlace tardío de la anterior.
            if (sigueAutomatica) {
                val actual = _state.value
                if (actual !is PaymentFlowState.Undetermined || actual.checking || cobroSinConfirmarEnPantalla() != requestId) {
                    return@launch
                }
                if (outcome is TerminalPaymentResult.Undetermined) {
                    if (outcome.requestId == requestId && !outcome.sinRed) {
                        val libre = actual.terminalLibreVentaEnDuda || outcome.terminalLibreVentaEnDuda
                        _state.value = if (CancelacionDeCobro.motivoCaducado(actual.message, libre)) {
                            actual.copy(
                                message = conEncabezado(encabezado, outcome.message),
                                declaracionRechazada = false,
                                terminalLibreVentaEnDuda = libre,
                            )
                        } else {
                            actual.copy(terminalLibreVentaEnDuda = libre)
                        }
                    }
                    return@launch
                }
            }
            when (outcome) {
                is TerminalPaymentResult.Success -> {
                    undeterminedRequestId = null
                    if (fromPreviousSale && !ajeno && encabezado == SAME_SALE_CHARGE_PREFIX && aperturaMixta != null) {
                        cobroEnRevision = null
                        pedirLecturaDelPagoMixto(LecturaMixta.APROBADO_HEREDADO, solicitudAprobada = requestId)
                    } else if (fromPreviousSale) {
                        // 🔴 Ese cobro NO se adoptó (de otra venta, u otra parte de ésta): confirmarlo NO paga ésta.
                        // Y tampoco arranca ésta: el cajero vino a resolver un pendiente,
                        // no a cobrar. Soltarlo en el primer paso de la venta nueva —con el
                        // aviso desvaneciéndose encima— hacía que el desenlace del cobro
                        // viejo pasara volando mientras la pantalla ya le pedía otra cosa.
                        // Vuelve a donde estaba, con el carrito intacto, y él decide. H2: la entrada queda marcada en
                        // disco hasta que se cierre «Cobro anterior resuelto» (o venza su ventana).
                        resolverCobroAnterior(CancelacionDeCobro.COBRO_ANTERIOR_SI_PASO, cobroQueSiPaso = requestId)
                    } else {
                        applyCardCharged(outcome.copy(requestId = outcome.requestId ?: requestId), total, intentoMixto = intentoMixto)
                    }
                }
                is TerminalPaymentResult.Error -> {
                    // Consta que NO se cobró: aquí sí es seguro ofrecer cobrar de nuevo.
                    undeterminedRequestId = null
                    if (!fromPreviousSale && outcome.cuentaCancelada && ventaConCombo) {
                        // Fase 2 (r15 nota): la lápida REJECTED_ORDER_CANCELLED de la consulta: la venta se canceló sola.
                        mostrarVentaConComboCanceladaSola()
                    } else if (!fromPreviousSale && intentoMixto?.preparado?.llave == requestId) {
                        detenerPreparacion(outcome.message)
                        // Siempre: mientras hubo duda otra caja pudo cobrar, y ese saldo viejo se cobraría en efectivo sin red (hz:736a17d8:D6).
                        releerTrasCambioDeOtraCaja(outcome.message,
                            if (outcome.cuentaCambio || outcome.cuentaNoCobrable) LecturaMixta.SALDO_CAMBIO else LecturaMixta.RECONEXION)
                    } else if (fromPreviousSale) {
                        resolverCobroAnterior(
                            if (outcome.nadieContesto) CardChargeDecision.ANTERIOR_SIN_CONFIRMAR else CancelacionDeCobro.COBRO_ANTERIOR_NO_PASO,
                            sinConfirmar = outcome.nadieContesto,
                        )
                    } else if (releerPagoMixtoPorCambio(outcome)) {
                        return@launch
                    } else if (outcome.cuentaCambio && (apartadoDelCobro != null || esCobroDeVales())) {
                        // hz:bdd815fd:D4 (Codex D53 r3 #1): la respuesta del 412 se perdió y la consulta trajo su lápida. Volver al
                        // selector reintentaba con el importe viejo y sin el texto; se sale igual que con el 412 directo.
                        salirPorCuentaCambiada(outcome.message, apartadoDelCobro)
                    } else if (esRechazoMixto(outcome)) {
                        _state.value = PaymentFlowState.Error(
                            outcome.message, PaymentErrorSource.TERMINAL, volverAMetodosMixtos = true,
                            rechazoDefinitivoUltimoPago = esRechazoDefinitivoDelUltimoPago(outcome, intentoMixto),
                        )
                    } else if (outcome.cuentaCambio) {
                        // hz:1df30f99:D1: se perdió la respuesta del rechazo: se dice igual que si hubiera llegado.
                        _state.value = PaymentFlowState.Error(outcome.message, PaymentErrorSource.TERMINAL, sinReintentar = true)
                    } else if (outcome.nadieContesto && dichoSinConfirmar != requestId) {
                        // hz:15ec4b14:D11: nadie comprobó que no pasó. Se dice ANTES de ofrecer otra terminal; «Reintentar» vuelve a preguntar y las ofrece.
                        dichoSinConfirmar = requestId
                        _state.value = PaymentFlowState.Error(
                            outcome.message, PaymentErrorSource.NO_SE_COBRO, titulo = CardChargeDecision.NADIE_CONTESTO_TITULO,
                        )
                    } else {
                        dichoSinConfirmar = null
                        ofrecerTerminales(total)
                    }
                }
                is TerminalPaymentResult.Undetermined -> {
                    if (!fromPreviousSale) undeterminedRequestId = outcome.requestId
                    // C1 (spec §Sin red; fix rounds 1-4): una revisión que no recibió NINGUNA respuesta lo dice con todas sus
                    // letras. Sólo invita al efectivo si la duda es AJENA a la venta que se quiere cobrar ahora («Revisar
                    // ese cobro» con TERMINAL y un cobro que esta tablet no conoce); la propia, la de ORDER, la del aviso y
                    // la de otra venta de esta tablet (esa venta puede seguir abierta), no.
                    val ajenaAEstaVenta = ajeno && encabezado != null && encabezado != SAME_SALE_CHARGE_PREFIX &&
                        !loConoceEstaTablet(requestId) &&
                        bloqueadorEnPantalla?.let { it.requestId == requestId && it.scope == "TERMINAL" } == true
                    val mensaje = if (outcome.sinRed) textoSinRed(ajenaAEstaVenta) else outcome.message
                    _state.value = PaymentFlowState.Undetermined(
                        totalAmount = total,
                        message = conEncabezado(encabezado, mensaje),
                        checking = false,
                        fromPreviousSale = fromPreviousSale,
                        terminalLibreVentaEnDuda = outcome.terminalLibreVentaEnDuda,
                    )
                }
            }
        }
    }

    /**
     * "Volver a consultar" desde la pantalla de cobro no confirmado. Es la acción SEGURA:
     * sólo pregunta, jamás cobra.
     *
     * @param automatica D2 (mesas40): la pantalla lo pregunta sola cada 5 s — el servidor resuelve hasta ~30 s después y
     *   Android no tiene socket —, por ESTE mismo camino: misma solicitud, mismo desenlace (también `fromPreviousSale`).
     *   Sólo cambia que no pinta «Consultando…» y que consulta en segundo plano; corre sobre «Cobro sin confirmar» quieto
     *   y nunca mueve la pantalla sin una respuesta del servidor que lo acredite.
     */
    fun recheckCardCharge(automatica: Boolean = false) {
        val enPantalla = _state.value as? PaymentFlowState.Undetermined
        if (automatica && (enPantalla == null || enPantalla.checking)) return
        val total = currentBaseAmount() + currentTipCents
        val fromPreviousSale = enPantalla?.fromPreviousSale == true
        // La lista durable manda: si el proceso murió, `undeterminedRequestId` viene vacío
        // pero el cobro de esta venta sigue sin resolverse en disco.
        val pending = cobroSinConfirmarEnPantalla()
        if (pending == null) {
            // Sin solicitud no hay a quién preguntar: la automática no mueve la pantalla por su cuenta.
            // hz:1df30f99:D1: ni un toque tardío, cuando la consulta ya trajo el desenlace: quitaba el cobro aprobado y volvía a ofrecer la terminal.
            if (automatica || enPantalla == null) return
            // Ya no hay nada pendiente que consultar: consta que no hay cargo vivo.
            if (fromPreviousSale) enterInitialState(currentBaseAmount()) else ofrecerTerminales(total)
            return
        }
        // Una revisión conserva su encabezado. Un pendiente de esta orden que ninguna pantalla fijó (lo encontró la lista)
        // no lo mandó este flujo: se revisa, igual que en la puerta de la tarjeta.
        val encabezado = when {
            fromPreviousSale -> cobroEnRevision?.encabezado ?: PREVIOUS_CHARGE_PREFIX
            pending != undeterminedRequestId -> SAME_SALE_CHARGE_PREFIX
            else -> null
        }
        // C1: la revisión de un cobro ajeno lo sigue siendo en la segunda consulta y en la automática.
        val ajeno = fromPreviousSale && cobroEnRevision?.let { it.requestId == pending && it.ajeno } == true
        reconcileThenOffer(pending, total, encabezado, automatica, ajeno)
    }

    /**
     * El cajero revisó la terminal, vio la advertencia del riesgo de doble cobro y aun así
     * decide cobrar otra vez. Es una decisión HUMANA y explícita — nunca un camino automático.
     */
    fun chargeAgainDespiteUndetermined() { /* Only authoritative recovery permits another charge. */ }

    /**
     * Lo que se va a declarar, CONGELADO desde el contexto durable del cobro pendiente — nunca del
     * carrito que el cajero tiene enfrente.
     *
     * 🔴 P1 de la auditoría de Codex (19-sep): con un pendiente de $100 y una venta nueva de $500,
     * el diálogo afirmaba «el cobro de $500 no pasó» mientras la declaración iba sobre el de $100.
     * El cajero FIRMA CON SU NOMBRE esa afirmación; el importe tiene que ser el del cobro que
     * libera. Y si no consta, `montoCentavos` es `null`: el diálogo dice «ese cobro», no uno falso.
     */
    fun objetivoDeLaDeclaracion(): ObjetivoDeLaDeclaracion? {
        val requestId = cobroSinConfirmarEnPantalla() ?: return null
        val contexto = terminalPaymentService.contextoDe(requestId)
        val monto = contexto?.amountCents?.let { it + (contexto.tipCents ?: 0) }
        return ObjetivoDeLaDeclaracion(requestId = requestId, venueId = contexto?.venueId, montoCentavos = monto)
    }

    /**
     * «Ya revisé la terminal: no se cobró». El cajero MIRÓ la pantalla del aparato y lo declara;
     * el servidor libera la venta y la ranura de una sola vez.
     *
     * 🔴 Es la salida que faltaba el 18-sep: Testarudo estuvo 26 minutos sin poder cobrar y sólo
     * se destrabó escribiendo SQL en el Postgres de producción. La protección hizo su trabajo
     * —cero cobros dobles—; lo que no existía era una salida para el cajero.
     *
     * 🔴 Y NO cobra: libera. Quien decide si se vuelve a cobrar es el cajero, en la pantalla
     * siguiente, como hasta hoy.
     */
    fun declararNoCobrado() {
        // El objetivo se congela ANTES de tocar nada: es el mismo que vio el cajero en el diálogo.
        val objetivo = objetivoDeLaDeclaracion() ?: return
        declarar(objetivo, OrigenDeLaDeclaracion.COBRO_SIN_CONFIRMAR)
    }

    /**
     * C2 (22-oct): el camino ÚNICO de «Ya revisé la terminal: no se cobró», venga de «Cobro sin confirmar» o de
     * «Cancelación pendiente». La declaración es la misma —mismo servicio, online-only y nunca encolada—; el [origen]
     * sólo decide qué pantalla espera la respuesta y qué sigue cuando el servidor libera.
     *
     * C4 (22-oct) lo extiende AQUÍ, una sola vez para los dos orígenes:
     * - `SUPERVISOR_AUTHORIZATION_REQUIRED` (el mesero, sin `payments:reconcile-uncharged`) ⇒ se pide el PIN de un gerente
     *   ([pidiendoPinDeGerente]); con él se repite la MISMA declaración ([enviarPinDeGerente]) y su respuesta se aplica por
     *   el mismo `aplicarLaRespuesta`;
     * - `EXECUTION_STILL_ACTIVE` ⇒ el texto honesto [CancelacionDeCobro.TERMINAL_REPORTA_SIN_TERMINAR].
     *
     * No es `suspend` a propósito: el «Consultando…» se pinta en el MISMO toque, antes de lanzar nada, como siempre.
     */
    private fun declarar(objetivo: ObjetivoDeLaDeclaracion, origen: OrigenDeLaDeclaracion) {
        // 🔴 P2 de Codex: si el flujo se reinicia (rotación) mientras la declaración va en vuelo, la
        // respuesta vieja NO puede gobernar la pantalla nueva — ponía `SelectingTerminal` sobre un
        // flujo sin método de pago y el cajero acababa en «Método de pago no seleccionado». Misma
        // guarda que ya usa `reconcileThenOffer`.
        val generacion = paymentGeneration
        val aplicarLaRespuesta: (ResultadoDeDeclaracion) -> Unit = when (origen) {
            OrigenDeLaDeclaracion.COBRO_SIN_CONFIRMAR -> empezarDeclaracionDelCobroSinConfirmar(objetivo)
            OrigenDeLaDeclaracion.CANCELACION_PENDIENTE -> empezarDeclaracionDeLaCancelacion() ?: return
        }

        viewModelScope.launch {
            val r = conTextoHonesto(terminalPaymentService.declararNoCobrado(objetivo.requestId, objetivo.venueId))
            if (generacion != paymentGeneration) return@launch
            // C4: el servidor pide gerente. La declaración NO termina: sigue «en vuelo» (el `checking` de «Cobro sin
            // confirmar», la bandera propia de «Cancelación pendiente») hasta que el gerente teclee o el teclado se cierre.
            if (r is ResultadoDeDeclaracion.Rechazada && r.code == CancelacionDeCobro.CODIGO_PIDE_PIN_DE_GERENTE &&
                pedirPinDeGerente(objetivo, origen, generacion, aplicarLaRespuesta, r)
            ) {
                return@launch
            }
            aplicarLaRespuesta(r)
        }
    }

    /**
     * C4 (P5): `EXECUTION_STILL_ACTIVE` dice la verdad. El texto del servidor («Espera unos segundos y vuelve a consultar»)
     * invita a insistir sobre algo que no cede en segundos. Es la única excepción a «el rechazo viaja tal cual desde el
     * servidor»; el código se conserva.
     */
    private fun conTextoHonesto(r: ResultadoDeDeclaracion): ResultadoDeDeclaracion =
        if (r is ResultadoDeDeclaracion.Rechazada && r.code == CancelacionDeCobro.CODIGO_EJECUCION_AUN_ACTIVA) {
            r.copy(mensaje = CancelacionDeCobro.TERMINAL_REPORTA_SIN_TERMINAR)
        } else {
            r
        }

    /**
     * C4: abre el teclado del PIN de gerente, si la pantalla que declaró sigue ahí. `false` ⇒ no se abre y quien llama
     * aplica el rechazo como siempre (que, con la pantalla ya ida, no repinta nada).
     */
    private fun pedirPinDeGerente(
        objetivo: ObjetivoDeLaDeclaracion,
        origen: OrigenDeLaDeclaracion,
        generacion: Int,
        aplicarLaRespuesta: (ResultadoDeDeclaracion) -> Unit,
        rechazo: ResultadoDeDeclaracion.Rechazada,
    ): Boolean {
        val sigueEnPantalla = when (origen) {
            OrigenDeLaDeclaracion.COBRO_SIN_CONFIRMAR -> _state.value is PaymentFlowState.Undetermined
            OrigenDeLaDeclaracion.CANCELACION_PENDIENTE ->
                _state.value is PaymentFlowState.CancelacionPendiente &&
                    declaracionEnVuelo != null && declaracionEnVuelo == cancelacionObservada
        }
        if (!sigueEnPantalla) return false
        val peticion = PeticionDePinDeGerente(id = ++ultimaPeticionDePin, origen = origen)
        esperaDelPin = EsperaDelPin(peticion, objetivo, generacion, aplicarLaRespuesta, rechazo)
        _pidiendoPinDeGerente.value = peticion
        return true
    }

    /**
     * C4: el gerente tecleó su PIN. Se repite la MISMA declaración con el PIN en el cuerpo, y la respuesta se aplica por el
     * camino único de su origen. Devuelve lo que muestra el teclado:
     * - el PIN no sirvió (otra vez `SUPERVISOR_AUTHORIZATION_REQUIRED`: el servidor contesta igual a un PIN equivocado y al
     *   de alguien sin el permiso) ⇒ [OverrideResult.Insufficient], «Ese PIN no autoriza «confirmar que un cobro no se
     *   realizó»», que es cierto en los dos casos. El teclado se queda;
     * - demasiados intentos (429) ⇒ [OverrideResult.TooManyAttempts]. El teclado se queda;
     * - cualquier otra respuesta (liberada, otro rechazo, sesión renovada, sin red) cierra el teclado y la dice la pantalla.
     *   Sin red se usa el texto de siempre según de quién es la duda (C1), y nada se encola.
     *
     * 🔴 Corre en `viewModelScope`, no en el del teclado: si el teclado se fuera con la declaración viajando, su respuesta
     * se aplica igual (el servidor pudo haber liberado). El PIN no se guarda en ningún lado.
     */
    suspend fun enviarPinDeGerente(pin: String): OverrideResult {
        val espera = esperaDelPin ?: return TECLADO_CERRADO
        espera.envio?.takeIf { it.isActive }?.let { return it.await() }
        val envio = viewModelScope.async {
            val r = terminalPaymentService.declararNoCobrado(espera.objetivo.requestId, espera.objetivo.venueId, supervisorPin = pin)
            alResponderConPin(espera, conTextoHonesto(r))
        }
        espera.envio = envio
        return envio.await()
    }

    private fun alResponderConPin(espera: EsperaDelPin, r: ResultadoDeDeclaracion): OverrideResult {
        espera.envio = null
        // El teclado de ESTA espera ya no está (el flujo se reinició, se salió o la cancelación se resolvió sola): la
        // respuesta no gobierna nada. Misma regla que la generación de `declarar`.
        if (esperaDelPin !== espera || espera.generacion != paymentGeneration) return TECLADO_CERRADO
        if (r is ResultadoDeDeclaracion.Rechazada) {
            when (r.code) {
                CancelacionDeCobro.CODIGO_PIDE_PIN_DE_GERENTE -> return OverrideResult.Insufficient
                CancelacionDeCobro.CODIGO_DEMASIADOS_INTENTOS -> return OverrideResult.TooManyAttempts
            }
        }
        descartarEsperaDelPin()
        espera.aplicarLaRespuesta(r)
        return TECLADO_CERRADO
    }

    /**
     * C4: el teclado se cerró sin PIN. Cerrar = cancelar: la declaración falla como fallaba antes de C4, con el motivo del
     * servidor, y la bandera de la declaración vuelve a falso (el botón no se queda muerto). Con un PIN viajando no hace
     * nada: decide la respuesta del servidor, que pudo haber liberado.
     */
    fun cerrarTecladoDelPin(id: Long) {
        val espera = esperaDelPin?.takeIf { it.peticion.id == id } ?: return
        if (espera.envio?.isActive == true) return
        descartarEsperaDelPin()
        if (espera.generacion != paymentGeneration) return
        espera.aplicarLaRespuesta(espera.rechazo)
    }

    /** C4: el teclado se va sin aplicar nada: el flujo se reinició, se salió o la cancelación se resolvió sola. */
    private fun descartarEsperaDelPin() {
        esperaDelPin = null
        _pidiendoPinDeGerente.value = null
    }

    /**
     * «Cobro sin confirmar»: congela lo que la respuesta necesita, pinta «Consultando…» y devuelve cómo aplicarla.
     * Es la conducta de siempre de [declararNoCobrado], movida tal cual.
     */
    private fun empezarDeclaracionDelCobroSinConfirmar(objetivo: ObjetivoDeLaDeclaracion): (ResultadoDeDeclaracion) -> Unit {
        val requestId = objetivo.requestId
        val total = currentBaseAmount() + currentTipCents
        val fromPreviousSale = (_state.value as? PaymentFlowState.Undetermined)?.fromPreviousSale == true
        // C1 (fix rounds 2-4): ¿la duda que se declara es AJENA a la venta que se quiere cobrar («Revisar ese cobro» con
        // TERMINAL y un cobro que esta tablet no conoce)? Congelado con el objetivo, que es `cobroEnRevision` cuando es
        // revisión. Decide el texto sin red.
        val ajenaAEstaVenta = revisaCobroDeOtraVenta() &&
            cobroEnRevision?.let { it.requestId == requestId && it.ajeno } == true &&
            !loConoceEstaTablet(requestId) &&
            bloqueadorEnPantalla?.let { it.requestId == requestId && it.scope == "TERMINAL" } == true

        // Se conserva el mensaje que ya estaba: `checking` es lo que indica que hay algo en vuelo, y
        // escribir «Cancelando el cobro…» aquí sería falso — no se está cancelando nada.
        val terminalLibreVentaEnDuda = (_state.value as? PaymentFlowState.Undetermined)?.terminalLibreVentaEnDuda == true
        val mensajeActual = (_state.value as? PaymentFlowState.Undetermined)?.message ?: CardChargeDecision.UNDETERMINED_MESSAGE
        _state.value = PaymentFlowState.Undetermined(
            totalAmount = total,
            message = mensajeActual,
            checking = true,
            fromPreviousSale = fromPreviousSale,
            terminalLibreVentaEnDuda = terminalLibreVentaEnDuda,
        )

        return { r ->
            when (r) {
                is ResultadoDeDeclaracion.Liberada -> {
                    undeterminedRequestId = null
                    // El MISMO desenlace que «consta que no se cobró»: el cajero decide si cobra.
                    if (fromPreviousSale) {
                        resolverCobroAnterior(CancelacionDeCobro.DECLARACION_LISTO)
                    } else if (preparacionDeMesa.value.intento?.llave == requestId) {
                        // hz:736a17d8:D6: la tarjeta preparada ya tiene su terminal. Se cierra SU intento y se relee la cuenta, como al reabrir
                        // la mesa; con el intento abierto la caja se quedaba en «Cobrando…», o un abono salía con la llave ya declarada.
                        detenerPreparacion(CancelacionDeCobro.DECLARACION_LISTO)
                        pedirLecturaDelPagoMixto(LecturaMixta.RECONEXION)
                    } else {
                        ofrecerTerminales(total)
                    }
                }
                // El pendiente SE CONSERVA en los dos casos que siguen: nada se resolvió.
                is ResultadoDeDeclaracion.Rechazada ->
                    _state.value = PaymentFlowState.Undetermined(
                        totalAmount = total,
                        message = r.mensaje,
                        checking = false,
                        fromPreviousSale = fromPreviousSale,
                        declaracionRechazada = true,
                        terminalLibreVentaEnDuda = terminalLibreVentaEnDuda,
                    )
                is ResultadoDeDeclaracion.SesionRenovada ->
                    _state.value = PaymentFlowState.Undetermined(
                        totalAmount = total,
                        message = CancelacionDeCobro.DECLARACION_SESION_RENOVADA,
                        terminalLibreVentaEnDuda = terminalLibreVentaEnDuda,
                        checking = false,
                        fromPreviousSale = fromPreviousSale,
                    )
                is ResultadoDeDeclaracion.SinConexion ->
                    _state.value = PaymentFlowState.Undetermined(
                        totalAmount = total,
                        // C1 (O1 y fix round 2): el texto sin red según de quién es la duda. NO se encola: es online-only a
                        // propósito.
                        message = textoSinRed(ajenaAEstaVenta),
                        checking = false,
                        fromPreviousSale = fromPreviousSale,
                    )
            }
        }
    }

    // MARK: - Cancelar la venta (§C.4): el cobro primero, la orden sólo cuando conste

    /**
     * «Cancelar» en el cobro con terminal: **se cancela el COBRO y, sólo cuando conste que no se
     * cobró, la ORDEN — si la creó este mismo flujo**.
     *
     * 🔴 Antes esto mandaba el cancel a la terminal y el DELETE de la orden EN PARALELO. Cuando el
     * DELETE llegaba primero, el servidor contestaba 409 («hay un cobro en curso»), el aviso se
     * perdía en un toast sobre una pantalla que ya se había ido, y la orden quedaba huérfana —
     * medido en producción el 11-sep-2026. Ahora la intención se guarda en DISCO antes de tocar la
     * red y la reproduce [cancelacionDeCobro] hasta que consta el desenlace.
     */
    fun cancelarVenta() {
        val estado = _state.value
        // Fase 2 (v19): la venta cancelada sola no manda el DELETE (un puesto sin orders:cancel-unpaid toparía con el 403).
        if ((estado as? PaymentFlowState.Error)?.soloVolverAlCarrito == true) {
            volverAlCarritoSinCancelar()
            return
        }
        if (cobroProtegidoEnCurso() || descartandoApartados) return
        if (estado is LeyendoLaCuenta) {
            salirDeLaLecturaMixta()
            return
        }
        // Una cancelación ya en curso no se relanza: un doble toque mandaría dos cancel y, peor,
        // dos borrados.
        if (estado is PaymentFlowState.CancelandoCobro || estado is PaymentFlowState.CancelacionPendiente) return
        // 🔴 D2 v7: «Cancelar» es la decisión de la cajera sobre ESTA venta. Primero se borran sus apartados de efectivo y se
        // ESPERA a que quede escrito; si no se pudo, la pantalla lo dice y no se sale.
        if (apartadosDeEstaVenta.isNotEmpty()) {
            val venta = ventaEnCurso
            viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                val borrados = descartarApartadosDeEstaVenta()
                // 🔴 Codex r14 B1: el borrado de A terminó; si mientras tanto empezó otra venta, no se cancela ni se marca ésa.
                if (otraVenta(venta)) return@launch
                if (borrados) cancelarVentaSinApartados()
                // Ronda final (M-1): «Reintentar» de esta pantalla reintenta la cancelación, nunca el cobro.
                else if (!cobroProtegidoEnCurso()) cancelacionFallida = true
            }
            return
        }
        cancelarVentaSinApartados()
    }

    internal fun cancelarUltimoEnTerminal(fase: PaymentFlowState.SentToTerminal) {
        if (_state.value !== fase || fase.ultimoPagoDeMesa == null) return
        cancelarVentaSinApartados(soloSolicitud = true)
    }

    private fun cancelarVentaSinApartados(soloSolicitud: Boolean = false) {
        val estado = _state.value
        if (estado is PaymentFlowState.CancelandoCobro || estado is PaymentFlowState.CancelacionPendiente) return

        val esDeVales = esCobroDeVales()
        // D1: el cobro ya conservado consta cancelado: nunca se vuelve a cancelar. «Volver al carrito», o «Cancelar» tras «Reintentar
        // tarjeta» antes de que salga el cobro nuevo, borran la orden directo.
        val cobro = if (estado is PaymentFlowState.Error && estado.source == PaymentErrorSource.CANCELADO) null
        else objetivoDeCancelacion(estado)?.takeIf { it.requestId != cobroConservado }
        if (soloSolicitud && cobro == null) return
        val orderId = createdOrderId
        // La cuenta de una MESA o la orden de un split que ya existía no las creó este flujo:
        // cancelar su cobro jamás puede borrarlas. Los vales tienen su propia sesión.
        val puedeBorrarLaOrden = ordenCreadaPorEsteFlujo && orderId != null && !esDeVales

        when {
            cobro != null -> {
                val intencion = com.avoqado.pos.payment.data.IntencionDeCancelarCobro(
                    id = cobro.requestId,
                    requestId = cobro.requestId,
                    venueId = cobro.venueId,
                    terminalId = cobro.terminalId,
                    orderId = orderId ?: cobro.orderId,
                    borrarOrden = puedeBorrarLaOrden,
                    actorStaffId = selectedStaffId().takeIf { it.isNotBlank() },
                    operadorId = secureStorage.userId,
                    operadorNombre = secureStorage.userFirstName,
                    montoCents = currentBaseAmount() + currentTipCents,
                    orderNumber = createdOrderNumber,
                    creadaEn = System.currentTimeMillis(),
                    fase = com.avoqado.pos.payment.data.FaseDeCancelacion.PEDIR_CANCEL.name,
                    // D1: sólo el cobro EN VUELO de una venta completa que creó este flujo (el ya conservado no llega aquí).
                    conservarSiCancelAceptado = cobro.enVuelo && puedeBorrarLaOrden &&
                        !soloSolicitud && envioMixtoEnCurso == null && esPagoCompleto(),
                )
                if (!cancelacionDeCobro.registrar(intencion)) return avisarQueNoSeGuardo()
                // Con la intención ya en disco: el cobro en vuelo NO puede concluir nada por su
                // cuenta (un 409/504 después de esto no es «no se cobró»).
                terminalPaymentService.marcarCancelacionPedida(cobro.requestId)
                empezarACancelar(intencion.id)
            }

            estado is PaymentFlowState.Processing && orderId == null && isProcessingPayment -> {
                // La orden se está creando: al volver, `confirmPayment` ve la generación cambiada,
                // NO manda el cobro y registra la cancelación de esa orden recién nacida.
                paymentGeneration++
                isProcessingPayment = false
                _state.value = PaymentFlowState.CancelandoCobro(currentBaseAmount() + currentTipCents)
            }

            puedeBorrarLaOrden -> {
                val intencion = intencionSoloDeOrden(orderId!!)
                if (!cancelacionDeCobro.registrar(intencion)) return avisarQueNoSeGuardo()
                empezarACancelar(intencion.id)
            }

            // D37 (ensayo general F2, D3 12-nov): la lista dijo «Sin conexión… Cobra en efectivo»: «Cancelar» regresa a elegir
            // método con ESTE cobro, donde está el efectivo. Salir del cobro tiraba la lectura al día de una mesa abierta con
            // internet y, sin red, ya no se podía volver a cobrar.
            estado is PaymentFlowState.SelectingTerminal && (estado.sinLista == TARJETA_SIN_RED || estado.sinLista == MENSAJE_PREMIO_SIN_RED) -> {
                selectedMethod = null
                reintentoDeLaVenta = null // D13 (Codex r1 #4): el siguiente toque es un «Cobrar» nuevo, no un «Reintentar»
                _state.value = PaymentFlowState.SelectingPaymentMethod(currentBaseAmount() + currentTipCents)
            }

            else -> {
                // Nada que cancelar en el servidor (salvo la llave de un alta con combo en duda): se sale como siempre. Con
                // vales se suelta su apartado (D1, 20-oct).
                if (!registrarLaLlaveDelAltaEnDuda()) return avisarQueNoSeGuardo()
                paymentGeneration++
                isProcessingPayment = false
                soltarApartadoDeVales()
                salirDelFlujo()
            }
        }
    }

    /** Nombre histórico; hoy TODA cancelación es durable. */
    fun cancel() = cancelarVenta()

    /**
     * «Salir (queda pendiente)»: el cajero se va y NO se borra nada.
     *
     * La llave durable del cobro sigue armada, así que la próxima venta vuelve a preguntar por él;
     * y si había una cancelación registrada, el coordinador la sigue reproduciendo solo.
     */
    fun salirDejandoPendiente() {
        if (ultimoPagoEnCurso()) return
        // D10: la revisión contestó (o el primer toque ya regresó) justo antes de este toque: ya se está en la venta, no se cierra.
        if (_state.value is PaymentFlowState.SelectingTerminal) return
        if (salirRegresaAEstaVenta()) {
            // No se supo cómo quedó, y se dice. La pantalla no repite la línea que ya lo nombre.
            regresarAEstaVenta(cobroEnRevision?.requestId?.let {
                comoQuedo(it, siPaso = terminalPaymentService.contextoDe(it)?.cobrado == true, sinConfirmar = true)
            })
            return
        }
        // D1: nadie se queda para «Reintentar tarjeta»: si la terminal acepta el cancel, se borra como hoy.
        cancelacionObservada?.let(cancelacionDeCobro::olvidarConservar)
        dejarDeObservarLaCancelacion()
        descartarEsperaDelPin()
        val cuenta = estadoDeLaCuenta.value?.takeIf { it.esRepartible() }
        if (cuenta != null && (_state.value is PaymentFlowState.Undetermined || _state.value is PaymentFlowState.CancelacionPendiente)) {
            completionAlSalirMixto = buildCompletion().copy(
                remainingBalanceCents = cuenta.faltaCents, saldoDelServidor = false, saldoConfirmado = false,
            )
        }
        // Fase 2 (r8 #10): el premio combo se queda en la venta sin confirmar; el carrito sale sin él y lo dice.
        if (ventaConCombo) avisoDelComboAlSalir = com.avoqado.pos.pos.data.model.AVISO_PREMIO_EN_LA_VENTA_SIN_CONFIRMAR
        // Un desenlace que llegue tarde ya no gobierna esta pantalla, pero SÍ la llave durable.
        paymentGeneration++
        isProcessingPayment = false
        salirDelFlujo()
    }

    /** «Volver a consultar» desde «Cancelación pendiente»: sólo pregunta, nunca cobra ni borra. */
    fun volverAConsultarCancelacion() {
        val id = cancelacionObservada ?: return
        // C2: una consulta nueva del cajero reemplaza la respuesta de su última declaración.
        (_state.value as? PaymentFlowState.CancelacionPendiente)?.let {
            _state.value = it.copy(checking = true, avisoDeDeclaracion = null)
        }
        cancelacionDeCobro.procesarPorToque(id)
    }

    /**
     * C2 (22-oct): lo que se declararía desde «Cancelación pendiente», CONGELADO de la intención que observa esta pantalla
     * —nunca del carrito—. La pantalla ofrece «Ya revisé la terminal: no se cobró» sólo si no es `null`.
     *
     * - `null` si la intención es SÓLO de la orden (`requestId == null`): no hubo cobro, no hay nada que declarar.
     * - El venue es el de la intención (el del COBRO, no el de la sesión: Codex P2-5 de la etapa 2).
     * - El importe sale del contexto durable del cobro, como en [objetivoDeLaDeclaracion]; si no consta, `null` y el
     *   diálogo dice «ese cobro». No se usa el monto de la intención: es el de la venta al cancelar, y podría no ser el del
     *   cobro (otro intento de la misma orden con otra propina).
     */
    fun objetivoDeLaDeclaracionDeCancelacion(): ObjetivoDeLaDeclaracion? {
        val id = cancelacionObservada ?: return null
        val intencion = cancelacionDeCobro.pendientes.value.firstOrNull { it.id == id } ?: return null
        val requestId = intencion.requestId?.takeIf { it.isNotBlank() } ?: return null
        val contexto = terminalPaymentService.contextoDe(requestId)
        val monto = contexto?.amountCents?.let { it + (contexto.tipCents ?: 0) }
        return ObjetivoDeLaDeclaracion(
            requestId = requestId,
            venueId = intencion.venueId.takeIf { it.isNotBlank() },
            montoCentavos = monto,
        )
    }

    /**
     * C2 (22-oct, P2 de la spec): «Ya revisé la terminal: no se cobró» en «Cancelación pendiente».
     *
     * Amaena, 20-oct: la Nexgo quedó 35 min trabada con un cobro que la tablet había pedido cancelar, y esta pantalla sólo
     * ofrecía consultar o salir. Ahora el cajero declara lo que ve en la terminal por el MISMO camino que «Cobro sin
     * confirmar». Si el servidor libera, el coordinador vuelve a preguntar, ve NOT_CHARGED y recién entonces cancela la
     * orden: el ViewModel nunca la borra por su cuenta.
     */
    fun declararDesdeCancelacion() {
        if (_state.value !is PaymentFlowState.CancelacionPendiente) return
        // Un doble toque no manda dos declaraciones. 🔴 La guarda es la bandera PROPIA de la declaración, nunca el
        // `checking` que también mueve el coordinador: con el diálogo abierto, una consulta suya de fondo tiraba en
        // silencio el «Sí, no se cobró» del cajero (fix 1, I1).
        if (declaracionEnVuelo != null && declaracionEnVuelo == cancelacionObservada) return
        val objetivo = objetivoDeLaDeclaracionDeCancelacion() ?: return
        declarar(objetivo, OrigenDeLaDeclaracion.CANCELACION_PENDIENTE)
    }

    /**
     * «Cancelación pendiente»: marca la declaración en vuelo (bandera PROPIA, no el `checking` del coordinador), borra la
     * respuesta de la declaración anterior y devuelve cómo aplicar la nueva, atada a ESTA intención. `null` si la pantalla
     * ya no es la de la cancelación.
     */
    private fun empezarDeclaracionDeLaCancelacion(): ((ResultadoDeDeclaracion) -> Unit)? {
        val id = cancelacionObservada ?: return null
        val actual = _state.value as? PaymentFlowState.CancelacionPendiente ?: return null
        declaracionEnVuelo = id
        // Fix 1, m2: el motivo de un rechazo anterior no se queda junto a «Consultando…» de un intento que quizá sí libera.
        _state.value = actual.copy(declarando = true, avisoDeDeclaracion = null)
        return { r -> alResponderLaDeclaracionDeLaCancelacion(id, r) }
    }

    private fun alResponderLaDeclaracionDeLaCancelacion(id: String, r: ResultadoDeDeclaracion) {
        if (declaracionEnVuelo == id) declaracionEnVuelo = null
        // Sólo gobierna si la pantalla sigue en ESTA cancelación: el coordinador pudo cerrarla mientras tanto (la terminal
        // confirmó sola), y una respuesta tardía no puede repintar una pantalla que ya se fue.
        if (cancelacionObservada != id) return
        val actual = _state.value as? PaymentFlowState.CancelacionPendiente ?: return
        when (r) {
            // El servidor liberó el cobro. NO se cierra nada aquí: el coordinador consulta YA, ve NOT_CHARGED, cancela la
            // orden (barrera de siempre) y avisa «Cerrada» → `terminarLaCancelacion`. Mientras, sigue «Consultando…». Si
            // una corrida suya ya en vuelo se come este `procesarAhora` y contesta «no consta», la marca la repite (m1).
            is ResultadoDeDeclaracion.Liberada -> {
                liberadaPorDeclaracion = id
                _state.value = actual.copy(declarando = false, checking = true)
                cancelacionDeCobro.procesarPorToque(id)
            }
            // En los tres que siguen la intención SE CONSERVA (nada se resolvió) y la respuesta se ve en la misma pantalla.
            // `checking` no se toca: es del coordinador, que puede seguir consultando.
            is ResultadoDeDeclaracion.Rechazada ->
                _state.value = actual.copy(declarando = false, avisoDeDeclaracion = r.mensaje)
            is ResultadoDeDeclaracion.SesionRenovada ->
                _state.value = actual.copy(declarando = false, avisoDeDeclaracion = CancelacionDeCobro.DECLARACION_SESION_RENOVADA)
            // 🔴 Online-only A PROPÓSITO: no se encola. La duda es de ESTA venta (su propio cobro), así que el texto nunca
            // invita a cobrarla en efectivo (C1, fix round 2).
            is ResultadoDeDeclaracion.SinConexion ->
                _state.value = actual.copy(declarando = false, avisoDeDeclaracion = textoSinRed(ajenaAEstaVenta = false))
        }
    }

    /** El cobro que esta pantalla puede pedir cancelar, con el contexto para poder hacerlo. */
    private data class CobroACancelar(
        val requestId: String,
        val terminalId: String?,
        val venueId: String,
        val orderId: String?,
        /** D1: el cobro sigue en vuelo (no es el último intento de respaldo). */
        val enVuelo: Boolean = false,
    )

    private fun objetivoDeCancelacion(estado: PaymentFlowState): CobroACancelar? {
        if (aperturaMixta != null && estadoDeLaCuenta.value?.esRepartible() == true) {
            return objetivoDeCancelacionMixto(estado)
        }
        // 1) El cobro que sigue vivo en este aparato (POST o re-consulta).
        if (estado is PaymentFlowState.SentToTerminal || estado is PaymentFlowState.Processing) {
            terminalPaymentService.intentoEnVuelo()?.let { enVuelo ->
                val ctx = terminalPaymentService.contextoDe(enVuelo.requestId)
                // hz:f240839f:D15: la que mandó esta venta, o la de su misma cuenta reabierta. La de otra venta no se cancela desde aquí.
                val esDeEstaVenta = enVuelo.requestId == envioDeEstaVenta || ctx?.orderId != null && ctx.orderId == createdOrderId
                if (esDeEstaVenta) return CobroACancelar(enVuelo.requestId, enVuelo.terminalId, enVuelo.venueId, ctx?.orderId, enVuelo = true)
            }
        }
        // 2) Un cobro de ESTE flujo cuyo desenlace no consta, o el último intento que sí llegó a
        //    crearse. Un cobro de una venta ANTERIOR no es de este flujo: no se cancela desde aquí.
        val requestId = when {
            estado is PaymentFlowState.Undetermined && estado.fromPreviousSale -> null
            // hz:f240839f:D15: un importe rápido no tiene orden con qué buscarlo, y el servicio sólo recuerda el último envío.
            estado is PaymentFlowState.SentToTerminal -> cobroPendienteDeEstaVenta() ?: envioDeEstaVenta
            estado is PaymentFlowState.Undetermined -> cobroPendienteDeEstaVenta()
            // Un rechazo de admisión correlacionado ya probó que ese cobro no se creó: no hay a
            // quién preguntarle, y esperar a la terminal dejaría la orden abierta para siempre.
            else -> ultimoIntento?.takeIf { !it.noSeCreo }?.requestId
        } ?: return null
        val ctx = terminalPaymentService.contextoDe(requestId)
        val venueId = ctx?.venueId ?: secureStorage.venueId ?: return null
        return CobroACancelar(
            requestId, ctx?.terminalId ?: selectedTerminalId, venueId, ctx?.orderId, enVuelo = estado is PaymentFlowState.SentToTerminal,
        )
    }

    private fun objetivoDeCancelacionMixto(estado: PaymentFlowState): CobroACancelar? {
        val envio = envioMixtoEnCurso?.takeIf { it.parte.sigueVigente() } ?: return null
        val requestId = envio.requestId ?: return null
        val apertura = envio.parte.apertura
        val esElCobroDeLaPantalla = when (estado) {
            is PaymentFlowState.SentToTerminal, is PaymentFlowState.Processing ->
                terminalPaymentService.intentoEnVuelo()?.requestId == requestId
            is PaymentFlowState.Undetermined -> !estado.fromPreviousSale && undeterminedRequestId == requestId
            is PaymentFlowState.Error -> ultimoIntento?.takeIf { !it.noSeCreo }?.requestId == requestId
            else -> false
        }
        if (!esElCobroDeLaPantalla) return null
        val contexto = terminalPaymentService.contextoDe(requestId)?.takeIf {
            it.requestId == requestId && it.orderId == apertura.orderId && it.venueId == apertura.venueId
        } ?: return null
        return CobroACancelar(requestId, contexto.terminalId, apertura.venueId, apertura.orderId)
    }

    /** Codex r10 #1: una venta con combo sigue cancelándose; al escanear, la caja avisa que el premio puede tardar en volver. */
    fun hayAltaConComboCancelandose(): Boolean = cancelacionDeCobro.hayAltaConComboPendiente()

    /** hz:797e1cc9:D2: las cancelaciones que siguen de fondo. Al terminar una, el premio de esa venta pudo volver: el carrito lo relee. */
    val cancelacionesPendientes get() = cancelacionDeCobro.pendientes

    /**
     * hz:ca384958:D3 (CPAD): la cajera deja un cobro con premio combo cuyo alta salió y no volvió (sin folio). La venta pudo nacer con
     * el combo canjeado, o nacer después con un alta tardío, y nadie la cobraría: la limpieza del SERVIDOR sólo suelta los combos de
     * tarjeta, y tarda 10 min (Codex r7 §2: por eso la tarjeta también pasa por aquí). Se guarda en disco la intención de cerrar esa llave (o cancelar la venta que encuentre) y el coordinador la
     * cumple aunque la app muera después. Fuera de ese caso no hace nada. `false` = no quedó en disco.
     */
    private fun registrarLaLlaveDelAltaEnDuda(): Boolean {
        val llave = llaveDelAltaConCombo?.takeIf {
            comboEnviado != null && !comboSinCanjear && createdOrderId == null && apartadosDeEstaVenta.isEmpty() && it in llavesConAltaEnviada
        } ?: return true
        val intencion = com.avoqado.pos.payment.data.IntencionDeCancelarCobro(
            id = "alta:$llave",
            venueId = venueDelAltaConCombo?.takeIf { it.isNotBlank() } ?: secureStorage.venueId.orEmpty(),
            externalId = llave,
            borrarOrden = true,
            actorStaffId = selectedStaffId().takeIf { it.isNotBlank() },
            operadorId = secureStorage.userId,
            operadorNombre = secureStorage.userFirstName,
            montoCents = currentBaseAmount() + currentTipCents,
            creadaEn = System.currentTimeMillis(),
            fase = com.avoqado.pos.payment.data.FaseDeCancelacion.BUSCAR_POR_LLAVE.name,
        )
        if (!cancelacionDeCobro.registrar(intencion)) return false
        llaveDelAltaConCombo = null
        // Codex r6 §2: con la intención en disco la llave es del coordinador (la cierra, o cancela su venta). Esa venta nació sin folio,
        // sin pago ni apartado y no va a la cola: no puede llevar dinero que un cobro con saldo repetiría. La marca del carrito («Tarjeta
        // de regalo» en gris) ya no protege nada y se borra.
        resolverDeLaAltaConCombo(llave)
        cancelacionDeCobro.procesarAhora(intencion.id)
        return true
    }

    /**
     * Codex r7 §2-§3 y r8 §3: toda salida del cobro que no pasa por «Cancelar» (la X, el cobro anterior resuelto, otra venta que empieza,
     * la pantalla que se destruye, el cierre por el total) entrega la llave en duda: el siguiente «Cobrar» estrena llave y nadie más
     * preguntaría por ésta. Aquí no hay a quién frenar si el disco no guarda: queda en el registro y la limpieza del SERVIDOR.
     */
    private fun entregarLaLlaveDelAltaEnDudaAlSalir() {
        if (!registrarLaLlaveDelAltaEnDuda()) Log.e("PaymentFlow", "⚠️ No se pudo guardar la cancelación del alta en duda")
    }

    private fun intencionSoloDeOrden(orderId: String) = com.avoqado.pos.payment.data.IntencionDeCancelarCobro(
        id = "orden:$orderId",
        requestId = null,
        venueId = secureStorage.venueId.orEmpty(),
        terminalId = null,
        orderId = orderId,
        borrarOrden = true,
        actorStaffId = selectedStaffId().takeIf { it.isNotBlank() },
        operadorId = secureStorage.userId,
        operadorNombre = secureStorage.userFirstName,
        montoCents = currentBaseAmount() + currentTipCents,
        orderNumber = createdOrderNumber,
        creadaEn = System.currentTimeMillis(),
        fase = com.avoqado.pos.payment.data.FaseDeCancelacion.BORRAR_ORDEN.name,
    )

    /**
     * La orden nació DESPUÉS de que el cajero canceló: no se cobra, se cancela.
     *
     * @param orderId `null` = la creación falló, así que no hay nada que cancelar: sólo se sale.
     */
    private fun cancelarLoCreadoTrasCancelar(orderId: String?) {
        if (esCobroDeVales()) {
            soltarApartadoDeVales()
            salirDelFlujo()
            return
        }
        if (orderId == null) {
            if (!registrarLaLlaveDelAltaEnDuda()) return avisarQueNoSeGuardo()
            salirDelFlujo()
            return
        }
        val intencion = intencionSoloDeOrden(orderId)
        if (!cancelacionDeCobro.registrar(intencion)) return avisarQueNoSeGuardo()
        empezarACancelar(intencion.id)
    }

    /**
     * 🔴 N1 (re-revisión de la ronda final): la orden de una venta que ya NO está en pantalla nació después de que empezó otra.
     * Nadie la va a cobrar, así que se cancela por la vía durable (el incidente del 11-sep: la orden huérfana), con SU importe y
     * SU número. Sólo se registra la intención y se pide al coordinador que la procese: no se llama [empezarACancelar] ni se
     * escribe nada en la venta nueva (ni su estado, ni su aviso). Con premio, cancelarla también suelta el premio.
     */
    private fun cancelarLaOrdenDeOtraVenta(
        orderId: String?, orderNumber: String?, montoCents: Int, venueId: String, actor: String, operadorId: String, operadorNombre: String,
    ) {
        val id = orderId?.takeIf { it.isNotBlank() } ?: return
        val intencion = com.avoqado.pos.payment.data.IntencionDeCancelarCobro(
            id = "orden:$id",
            requestId = null,
            venueId = venueId,
            terminalId = null,
            orderId = id,
            borrarOrden = true,
            actorStaffId = actor.takeIf { it.isNotBlank() },
            // hz:7f6c365e:D1: la de quien mandó ESE cobro; en la pantalla ya puede haber otra persona.
            operadorId = operadorId.takeIf { it.isNotBlank() },
            operadorNombre = operadorNombre,
            montoCents = montoCents,
            orderNumber = orderNumber,
            creadaEn = System.currentTimeMillis(),
            fase = com.avoqado.pos.payment.data.FaseDeCancelacion.BORRAR_ORDEN.name,
        )
        if (!cancelacionDeCobro.registrar(intencion)) {
            Log.e("PaymentFlow", "⚠️ No se pudo guardar la cancelación de la orden $id de una venta anterior")
            return
        }
        cancelacionDeCobro.procesarAhora(intencion.id)
    }

    /**
     * 🔴 Familia B (rediseño r9, paridad con iOS): el cobro de la mesa de una venta que ya NO está en pantalla sí ocurrió. Su mesa
     * se libera con el contexto y la época que se capturaron al abrir ESE cobro, revalidados antes y después de la red, sin leer la
     * venta nueva: `clearTable` sólo pasa si el servidor la tiene PAGADA (un abono no la libera) y `finalizar` sólo toca la sesión
     * de ESA orden. Antes la mesa vieja se quedaba sin liberar (la liberación la hacía la pantalla, que ya es de otra venta).
     * Permisos 4e-5 (hz:1c2e2347:D7, Codex r2 #5): si [cobro] dice que la cuenta todavía debe, fue un abono: ni se pide liberar ni se
     * cierra la sesión, con permiso o sin él (sin red, `clearTable` da éxito sin que el servidor opine). `PARTIAL` es un abono aunque
     * la respuesta no traiga cuánto falta.
     */
    private fun liberarLaMesaDeOtraVenta(mesa: MesaCapturada?, orderId: String, cobro: OrderRepository.CashPayResult) {
        if (mesa == null || orderId !in mesa.mesa.idsDeLaOrden) return
        if (cobro.orderPaymentStatus?.uppercase() == "PARTIAL" ||
            (saldoSegunElServer(cobro.remainingBalanceCents, cobro.orderPaymentStatus) ?: 0) > 0) return
        val repo = tableServiceRepository ?: return
        fun vigente() = secureStorage.venueId == mesa.venueId && tableSession.contextoActual() == mesa.contexto
        if (!vigente()) return
        viewModelScope.launch {
            // D87: un rechazo porque OTRA cuenta de la mesa todavía debe no deja viva la sesión de ESTA si el SERVIDOR ya la cobró.
            if (repo.clearTable(mesa.venueId, mesa.mesa.tableId, orderId).isFailure && !repo.cuentaCobradaEnServidor(mesa.venueId, orderId)) {
                Log.d("🍽", "La orden de la mesa ${mesa.mesa.tableNumber} sigue con saldo: su sesión sigue viva")
                return@launch
            }
            if (!vigente()) return@launch
            tableSession.finalizar(mesa.venueId, mesa.mesa.idsDeLaOrden, mesa.contexto)
            runCatching { lanHub?.release(mesa.mesa.tableId) }
            runCatching { repo.refresh(mesa.venueId) }
        }
    }

    /**
     * 🔴 Familia B (rediseño r9): LA guarda de la venta. Cada flujo fotografía `ventaEnCurso` antes de su primera suspensión y la
     * compara con ésta después de cada una: si cambió, no escribe nada en la venta que muestra la pantalla (estado, identidad,
     * apartados, recibo, saldo). Lo que de verdad ocurrió se conserva por su cuenta (servidor, cola, cajón, mesa vieja).
     * `paymentGeneration` sigue siendo otra cosa: «la cajera canceló este intento» (no se manda el cobro).
     */
    private fun otraVenta(venta: Int): Boolean = venta != ventaEnCurso

    private fun empezarACancelar(id: String) {
        val envio = envioMixtoEnCurso?.takeIf { it.requestId == id && it.parte.sigueVigente() }
        cobroConservado = null // D1: esta cancelación decide ya sobre la venta
        paymentGeneration++
        // La cancelación gobierna el desenlace del mismo envío, con su ruta y su saldo originales.
        if (envio != null) envioMixtoEnCurso = envio.copy(parte = envio.parte.copy(generacion = paymentGeneration))
        isProcessingPayment = false
        paymentIdempotencyKey = null
        _state.value = PaymentFlowState.CancelandoCobro(currentBaseAmount() + currentTipCents)
        observarLaCancelacion(id)
        cancelacionDeCobro.procesarPorToque(id)
    }

    /**
     * 🔴 Si la intención no quedó en disco NO sale una sola petición: una cancelación que sólo vive
     * en RAM desaparece con la app y deja la orden abierta con la terminal quizá cobrando. El
     * cajero lo ve y puede volver a intentarlo.
     */
    private fun avisarQueNoSeGuardo() {
        _cancelFailure.value = com.avoqado.pos.payment.domain.CancelacionDeCobro.NO_SE_PUDO_GUARDAR
        Log.e("PaymentFlow", "⚠️ No se pudo guardar la cancelación: no se envía nada")
    }

    private fun observarLaCancelacion(id: String) {
        observadorDeCancelacion?.cancel()
        cancelacionObservada = id
        observadorDeCancelacion = viewModelScope.launch {
            cancelacionDeCobro.estado(id).collect { estado -> alCambiarLaCancelacion(id, estado) }
        }
    }

    private fun dejarDeObservarLaCancelacion() {
        observadorDeCancelacion?.cancel()
        observadorDeCancelacion = null
        cancelacionObservada = null
        declaracionEnVuelo = null
        liberadaPorDeclaracion = null
        // C4: sin cancelación que observar no hay nada que declarar desde ella: su teclado del PIN se va.
        if (esperaDelPin?.peticion?.origen == OrigenDeLaDeclaracion.CANCELACION_PENDIENTE) descartarEsperaDelPin()
    }

    private fun alCambiarLaCancelacion(id: String, estado: com.avoqado.pos.payment.data.EstadoDeCancelacion?) {
        val actual = _state.value
        // Sólo gobierna mientras la pantalla esté en la cancelación. Si el cobro en efectivo
        // aterrizó y la venta quedó pagada, ese hecho manda sobre cualquier aviso posterior.
        if (actual !is PaymentFlowState.CancelandoCobro && actual !is PaymentFlowState.CancelacionPendiente) return
        val total = currentBaseAmount() + currentTipCents
        when (estado) {
            null -> Unit
            is com.avoqado.pos.payment.data.EstadoDeCancelacion.EnCurso ->
                if (actual is PaymentFlowState.CancelacionPendiente) _state.value = actual.copy(checking = true)
            is com.avoqado.pos.payment.data.EstadoDeCancelacion.Pendiente -> {
                // C2 (fix 1, m1): el servidor ya liberó este cobro por la declaración, pero esta corrida consultó antes.
                // Se le pregunta otra vez, UNA sola (la marca se consume: un servidor que nunca diga NOT_CHARGED no hace
                // girar al coordinador), y la pantalla sigue en «Consultando…».
                val repreguntar = liberadaPorDeclaracion == id
                if (repreguntar) liberadaPorDeclaracion = null
                _state.value = PaymentFlowState.CancelacionPendiente(
                    totalAmount = total,
                    sinRed = estado.sinRed,
                    terminalLibre = estado.terminalLibre,
                    checking = repreguntar,
                    // C2: la respuesta a la última declaración del cajero se queda hasta que él consulte o declare otra
                    // vez; una corrida de fondo del coordinador no la borra. F1: salvo «Sin conexión…» si ya tuvo red.
                    avisoDeDeclaracion = (actual as? PaymentFlowState.CancelacionPendiente)?.avisoDeDeclaracion
                        ?.takeUnless { !estado.sinRed && CancelacionDeCobro.motivoCaducado(it, estado.terminalLibre) },
                    declarando = declaracionEnVuelo == id,
                )
                if (repreguntar) cancelacionDeCobro.procesarPorToque(id)
            }
            // Consta que no se cobró: el dinero ya está resuelto. Lo que quede de la orden lo
            // termina el coordinador solo, y el cajero puede seguir vendiendo.
            is com.avoqado.pos.payment.data.EstadoDeCancelacion.NoSeCobroOrdenPendiente -> {
                // Codex r1 #6: la venta sigue viva hasta que el SERVIDOR la cancele: el premio combo quedó en ella sin confirmar.
                avisoDelComboAlSalir = com.avoqado.pos.pos.data.model.AVISO_PREMIO_EN_LA_VENTA_SIN_CONFIRMAR
                terminarLaCancelacion(id)
            }
            is com.avoqado.pos.payment.data.EstadoDeCancelacion.Cerrada -> {
                if (estado.ventaConservada) return conservarLaVenta(id)
                // D9: sólo si la orden que borró es la que creó ESTE cobro (r2 #4: no la de otra venta).
                ordenAnuladaPorEsteFlujo = ordenCreadaPorEsteFlujo && estado.ordenAnulada != null && estado.ordenAnulada == createdOrderId
                terminarLaCancelacion(id)
            }
            is com.avoqado.pos.payment.data.EstadoDeCancelacion.SeCobro -> aplicarElCobroQueSiOcurrio(id)
        }
    }

    /** D1 (hz:34b8fc6d:D1): la terminal aceptó el cancel; la venta y su orden se quedan para «Reintentar tarjeta». */
    private fun conservarLaVenta(requestId: String) {
        dejarDeObservarLaCancelacion()
        cobroConservado = requestId
        if (undeterminedRequestId == requestId) undeterminedRequestId = null
        _state.value = PaymentFlowState.Error(CancelacionDeCobro.TEXTO_CANCELADO_REINTENTAR, PaymentErrorSource.CANCELADO)
    }

    /**
     * D1 (Codex r4 #3, founder 10-dic «a»): la cajera sale con la venta conservada y sin cobro nuevo: su orden se borra como hoy,
     * por la intención durable de sólo-orden.
     */
    private fun borrarLaVentaConservada() {
        cobroConservado ?: return
        cobroConservado = null
        val intencion = intencionSoloDeOrden(createdOrderId ?: return)
        if (cancelacionDeCobro.registrar(intencion)) cancelacionDeCobro.procesarAhora(intencion.id)
        else Log.e("PaymentFlow", "⚠️ No se pudo guardar el borrado de la venta conservada ${intencion.orderId}")
    }

    private fun terminarLaCancelacion(requestId: String? = null) {
        dejarDeObservarLaCancelacion()
        if (requestId != null && preparacionDeMesa.value.intento?.llave == requestId) {
            undeterminedRequestId = null
            val aviso = "El cobro se canceló. Revisa los pagos preparados."
            detenerPreparacion(aviso)
            releerTrasCambioDeOtraCaja(aviso, LecturaMixta.RECONEXION)
            return
        }
        soltarApartadoDeVales()
        salirDelFlujo()
    }

    /**
     * La terminal SÍ cobró el cobro que se pidió cancelar: la venta queda pagada.
     *
     * Se resuelve por el camino de siempre (`resolveOutcome`), que es el que suelta la llave
     * durable y trae el recibo; la pantalla lo DICE, porque el cajero creía cancelada esta venta.
     */
    private fun aplicarElCobroQueSiOcurrio(id: String) {
        val requestId = cancelacionObservada?.takeIf { it == id } ?: id
        dejarDeObservarLaCancelacion()
        val total = currentBaseAmount() + currentTipCents
        // D9 (27-oct): la consulta tarda; si mientras tanto el cajero abrió otra venta, este dinero no puede pagarla. Va por
        // el desenlace tardío (la lista durable), como los demás caminos que comparan la generación.
        val generacion = paymentGeneration
        val intentoMixto = envioMixtoEnCurso?.takeIf { it.requestId == requestId }?.parte
        viewModelScope.launch {
            val outcome = terminalPaymentService.resolveOutcome(requestId)
            if (generacion != paymentGeneration) {
                handleStaleCardResult(outcome)
                return@launch
            }
            when (outcome) {
                is TerminalPaymentResult.Success -> {
                    cobroAplicadoTrasCancelar = requestId
                    cancelacionDeCobro.cobroAplicado(id)
                    applyCardCharged(outcome.copy(requestId = requestId), total, trasCancelar = true, intentoMixto = intentoMixto)
                }
                is TerminalPaymentResult.Undetermined -> {
                    // El cobro consta en el coordinador pero la consulta no pudo confirmarlo:
                    // pantalla honesta, con la llave armada y su "Volver a consultar".
                    undeterminedRequestId = requestId
                    _state.value = PaymentFlowState.Undetermined(
                        totalAmount = total, message = outcome.message, terminalLibreVentaEnDuda = outcome.terminalLibreVentaEnDuda,
                    )
                }
                is TerminalPaymentResult.Error -> terminarLaCancelacion(requestId)
            }
        }
    }

    /**
     * Suelta el apartado de los vales en el servidor, con su orden armada y sin cobrar. Cuando el servidor lo confirma, la
     * sesión local se borra y el carrito saca sus vales (`CartViewModel` observa la sesión): se vuelven a escanear. Sin red no
     * se suelta nada y los vales siguen en el carrito para reintentar. Conservar el apartado con la orden ya armada la dejaba
     * congelada: lo que el cajero agregaba después no entraba al cobro (Codex r1 #1, 20-oct).
     */
    private fun soltarApartadoDeVales() {
        // Regla 9: sólo el apartado de este cobro (las tareas de salida soltaban «el vigente», que pudo ser ya otra venta).
        val id = sesionDelCobro ?: return
        viewModelScope.launch {
            runCatching { areaTicketRepository.cancel(soloSi = id) }
                .onFailure { Log.e("PaymentFlow", "⚠️ No se pudo soltar el apartado de vales: ${it.message}") }
        }
    }

    /**
     * 🔴 DINERO (D1, 20-oct). Un renglón de vale cuyo apartado ya no existe (venció o se soltó) no se cobra: por la ruta de
     * venta normal entraba como importe libre, el dinero entraba y el vale quedaba sin pagar, así que el área no lo entregaba.
     * La ruta se decide por lo que trae el carrito, como iOS (`hasAreaTicketLines`), no sólo por el apartado.
     */
    /** El cajero salió sin cobrar sin pasar por «Cancelar»: una cuenta de vales que armó ESTE cobro se suelta (Codex r4 #6). */
    fun alSalirSinCobrar() {
        soltarLaRevisionDeLaCita()
        entregarLaLlaveDelAltaEnDudaAlSalir() // Codex r8 §3: la X también es salir
        borrarLaVentaConservada() // D1: la X también es salir
        cerrarEntradaDePagoMixto()
        if (areaTicketRepository.session.cobroQueLaArmo == cobroDeValesId) soltarApartadoDeVales()
    }

    fun cerrarEntradaDePagoMixto(apertura: String? = aperturaEnCurso, anular: Boolean = true) {
        if (ultimoPagoEnCurso()) return
        if (apertura != aperturaEnCurso) return
        // D7 v16 (r17 #1): la X, atrás, «Cancelar»: ningún toque pendiente sigue. v22 (r23 #2): «Dividir importe» pasa `anular = false` y
        // anula sólo si el anfitrión de verdad sale del cobro; sin conexión se queda en el cobro y el toque sigue, como hoy.
        if (anular) anularToquesPendientes()
        cerrarAperturaMixta()
    }

    private fun cerrarAperturaMixta() {
        val mixta = aperturaMixta ?: return
        // Deja sin vigencia los toques de cobro de esta pantalla. La reserva y su resultado tienen su propio dueño.
        mixta.aceptaToquesPendientes = false
        registroEnEstaMesa = false
        ultimoPagoDeMesa?.let(::cambiarUltimoPago)
        _ofreceTotalSinRed.value = false
        _avisoDePropina.value = null
    }

    /**
     * 🔴 DINERO (D5, 20-oct). Este cobro es de vales si su carrito trae vales o si continúa la orden de la sesión de vales (su
     * saldo pendiente). Antes bastaba con que hubiera una sesión viva: tras dejar una venta de vales con abono, la venta
     * siguiente de productos normales se cobraba contra la orden vieja, y al terminar olvidaba esa sesión.
     */
    private fun esCobroDeVales(cart: CartState? = cartState): Boolean {
        // 🔴 Pedidos en línea (Ruling 21 #1): la sesión de vales es global (un `@Singleton` en disco) y el cajero puede dejar
        // vales a medias en «Cobrar» e irse a «Más → Pedidos en línea». El cobro de un pedido web nunca es de vales: ni los
        // arma, ni cobra contra su orden, ni los termina, ni los suelta (`sesionDelCobro` queda null). Con NORMAL no cambia nada.
        if (origenDelCobro.esPedidoEnLinea) return false
        val sesion = areaTicketRepository.session.current() ?: return false
        if (cart?.items?.any { it.areaTicketLineId != null } == true) return true
        return sesion.order?.id?.let { it == createdOrderId } == true
    }

    private fun detenerSiHayValesSinApartado(cart: CartState?): Boolean {
        if (cart?.items?.any { it.areaTicketLineId != null } != true) return false
        if (areaTicketRepository.session.current() != null) return false
        _state.value = PaymentFlowState.Error(message = VALES_SIN_APARTADO, source = PaymentErrorSource.SERVER)
        return true
    }

    /**
     * 🔴 hz:bdd815fd:D4 (rediseño tras D53, Codex r1→r3). La cuenta de los vales cambió entre armar el cobro y mandarlo: el SERVIDOR no
     * tocó la terminal. En vez de dejar a la cajera en «Reintentar/Cancelar» (el reintento repetía el 412; «Cancelar» sin red pasaba por
     * «Cancelación pendiente»; la consulta volvía al selector con el importe viejo), se relee el apartado de ESTE cobro (≤ 5 s) y se sale
     * al carrito. Ninguna otra pantalla puede tomar este cobro: la generación sube antes de esperar.
     *
     * Sólo con lo que la relectura CONFIRMA se toca el carrito (Codex D4 r2): con abono, «Saldo pendiente» por lo que falta; pagada por
     * otro cobro, un aviso que lo dice; sin pagos o sin relectura, el carrito queda como estaba y el aviso trae el texto del SERVIDOR (el
     * siguiente «Cobrar» lleva a la salida de siempre: «Cobrar saldo», volver a escanear o el mismo 412; nunca cobra). Un desenlace así
     * que llega después de «Cancelar» sigue como hoy (`handleStaleCardResult`): no se le aplica a ningún carrito (Codex D4 r2 #1 y #3).
     *
     * @param apartado el apartado de este cobro fotografiado antes del envío: se relee aunque un latido ya lo haya soltado (r2 #4).
     */
    /** D4 (Codex r3 #1): el apartado del último envío a la terminal, para que su consulta posterior lo relea aunque la sesión se suelte. */
    private var apartadoDelUltimoEnvio: AreaTicketCheckout? = null

    private fun salirPorCuentaCambiada(textoDelServidor: String, apartado: AreaTicketCheckout?) {
        val orden = createdOrderId
        val venta = cartState?.identidadDeVenta
        val objetivo = apartado ?: sesionDelCobro?.let { id -> areaTicketRepository.session.current()?.takeIf { it.id == id } }
        val venueCapturado = secureStorage.venueId?.takeIf { it.isNotBlank() }
        paymentGeneration++
        isProcessingPayment = false
        _state.value = PaymentFlowState.Loading
        viewModelScope.launch {
            val releida = objetivo?.let {
                kotlinx.coroutines.withTimeoutOrNull(RELEER_VALES_TRAS_CAMBIO_MS) {
                    runCatching { areaTicketRepository.refresh(objetivo = it, negocio = venueCapturado) }
                        .onFailure { e -> Log.w("🎟️", "D4: no se pudo releer los vales tras «la cuenta cambió»: ${e.message}") }
                        .getOrNull()
                }
            }?.takeIf { orden != null && it.order?.id == orden }
            val pagada = releida != null && (releida.status == "PAID" || releida.order?.paymentStatus == "PAID")
            val saldo = if (pagada) 0 else releida?.order?.remainingBalance?.moneyToCents()
            val conAbono = !pagada && releida?.tieneAbono() == true
            Log.w("💳", "D4: la cuenta $orden cambió mientras se cobraba; saldo $saldo, pagada $pagada, con abono $conAbono")
            _cuentaDeValesCambio.value = CuentaDeValesCambio(orden, saldo, textoDelServidor, venta, pagada = pagada, conAbono = conAbono)
            salirDelFlujo()
        }
    }

    private fun salirDelFlujo() {
        soltarLaRevisionDeLaCita()
        // Codex r7 §2 y §3: toda salida del cobro con la llave de un alta con combo en duda se la encarga al coordinador (el siguiente
        // «Cobrar» estrena llave y nadie más preguntaría por ésta). «Cancelar» ya lo hizo antes, y ahí sí frena si el disco no guarda.
        entregarLaLlaveDelAltaEnDudaAlSalir()
        borrarLaVentaConservada() // D1
        // Codex código r3 #5: salir de este cobro cierra su apertura en la máquina: lo que regrese tarde ya no la enciende.
        maquina?.cerrar()
        cerrarAperturaMixta()
        terminarPermiso(cobrado = false)
        _state.value = PaymentFlowState.Loading
        _debeSalir.value = true
    }

    private fun recordarIntentoDeCobro(resultado: TerminalPaymentResult) {
        ultimoIntento = when (resultado) {
            is TerminalPaymentResult.Success -> UltimoIntentoDeCobro(resultado.requestId, noSeCreo = false)
            is TerminalPaymentResult.Undetermined -> UltimoIntentoDeCobro(resultado.requestId, noSeCreo = false)
            is TerminalPaymentResult.Error -> UltimoIntentoDeCobro(resultado.requestId, noSeCreo = resultado.noSeCreo)
        }
    }

    /**
     * 🔴 CINCO de los diez sitios que llaman aquí registran la venta SIN orden
     * (`orderId = null`): es el cobro de MOSTRADOR, que se cobra antes de que exista
     * orden alguna. Son, por flujo:
     *
     *  1. la orden con productos que no se pudo crear y se encoló;
     *  2. el camino de cobro rápido de `processPaymentMethod` ("No orderId — fast
     *     payment path");
     *  3. la orden que falló al crearse dentro de `processCashPayment` y se encoló;
     *  4. el cobro rápido que SÍ pasó en línea;
     *  5. el cobro rápido que falló y se encoló.
     *
     * Se cuentan por FIRMA, no por número de línea (que se mueve con cada edición). La
     * expresión se ancla al principio de la línea a propósito: sin eso el propio
     * comentario que estás leyendo entra en la cuenta y da 5 por el motivo equivocado.
     *
     * ```
     * grep -cE '^ +recordCashSale\(total(, null)?\)$' PaymentFlowViewModel.kt   # → 5 (de 10 sitios)
     * ```
     *
     * Importa porque una fila sin orden no se puede parear por identidad con su cobro
     * encolado: es la que `PendingCashSales` tiene que salvar por MONTO.
     *
     * @param amountCents el total CON propina — el dinero que quedó en el cajón.
     */
    private fun recordCashSale(
        amountCents: Int,
        orderId: String?,
        manualCapturado: com.avoqado.pos.payment.domain.ManualPaymentMethod?,
        tenderCapturado: com.avoqado.pos.payment.domain.TenderTypeOption?,
        venueCapturado: String,
        actorCapturado: String,
        nombreActorCapturado: String,
        /**
         * 🔴 Ronda final (B): la llave del cobro. El movimiento del cajón toma de ella un id DETERMINISTA (nunca dos por una llave).
         */
        llave: String?,
        /**
         * 🔴 Rediseño r9: este cobro dejó un apartado de efectivo PURO. Su venta la anota su salida de `EN_VUELO`, en la misma
         * escritura (`SalidaDelApartado`), sea cual sea la venta en pantalla: aquí no se anota. Sin apartado (canales sin reserva,
         * «Ya pagó de otra forma», tipos del catálogo) el único escritor sigue siendo éste, como hoy.
         */
        conApartado: Boolean,
        /** Redondeo de efectivo: la parte de [amountCents] que es ajuste de caja (con signo); el corte enseña la venta sin ella. */
        roundingCents: Int = 0,
        /** vc-r3-final #6: la caja con que EMPEZÓ el cobro (la congelada, la misma del pago): la venta se anota en ESA gaveta. */
        cajaDelCobro: String?,
    ) {
        if (conApartado) return
        // Todos los callers son registros de efectivo: conservar el medio de ESA captura,
        // antes de cualquier await, y aplicar la misma política del pulso al arqueo.
        if (!CajonDeDinero.debeAbrirse(PaymentMethod.CASH, manualCapturado, tenderCapturado, amountCents)) return
        viewModelScope.launch {
            try {
                // addCashSale returns null gracefully when no drawer is open
                // (normal — not every venue runs one). A thrown exception is a
                // REAL insert failure: the drawer total will drift from recorded
                // sales, so log at error level instead of a silent Log.d.
                cashDrawerRepository.addCashSale(amountCents, orderId, venueCapturado, actorCapturado, nombreActorCapturado, llaveDelCobro = llave, roundingCents = roundingCents, cajaDelCobro = cajaDelCobro)
            } catch (e: Exception) {
                Log.e("💰", "Cash drawer insert FAILED (drawer total will drift): ${e.message}", e)
            }
        }
    }

    /**
     * Cajón de dinero al cobrar en EFECTIVO (conducta estándar de POS), por la impresora de
     * recibos y sólo si tiene «abrir cajón al cobrar» activado. La regla de cuándo vive en
     * [CajonDeDinero]. Nunca rompe el cobro: el dinero ya se registró, un fallo del cajón
     * sólo se loguea. Funciona igual sin red: el pulso sale del aparato.
     */
    private suspend fun abrirCajonDeDinero() {
        runCatching {
            val receiptPrinter = printerService.getDefaultPrinter(
                com.avoqado.pos.printing.data.model.PrinterRole.RECEIPT,
            )
            if (receiptPrinter != null && receiptPrinter.autoOpenCashDrawer) {
                printerService.openCashDrawer(receiptPrinter)
            }
        }.onFailure { Log.w("💰", "No se pudo abrir el cajón en venta de efectivo: ${it.message}") }
    }

    /**
     * El cobro rápido en efectivo (importe tecleado, sin productos) NO pasa por
     * [autoPrintAfterPayment]; sin esta llamada el cajón nunca se abría (Sunmi D3, 2026-09-17).
     */
    private fun abrirCajonSiCorresponde(method: PaymentMethod, montoCents: Int) {
        if (!CajonDeDinero.debeAbrirse(method, manualMethod, selectedTender, montoCents)) return
        viewModelScope.launch { abrirCajonDeDinero() }
    }

    // MARK: - Auto Print

    private fun autoPrintAfterPayment(
        method: PaymentMethod,
        changeCents: Int? = null,
        cajonYaAbierto: Boolean = false,
        reciboDeMesa: ReceiptData? = null,
        /** hz:a5bfa5e4:D6: `false` = sólo el ticket (el cobro con saldo de una venta que ya mandó su comanda). */
        conComanda: Boolean = true,
        /** hz:a5bfa5e4:D6: el `externalId` de la cuenta que nació con este cobro, cuando no lo creó esta caja (el saldo). */
        externalIdDeLaCuenta: String? = null,
    ) {
        val cart = cartState ?: return
        // Se decide AQUÍ, no dentro de la corrutina: `startPaymentFlow` de la venta
        // siguiente limpia `manualMethod`/`selectedTender` y la corrutina podría leerlos ya
        // vacíos — una transferencia abriría el cajón.
        val cobrado = (_state.value as? PaymentFlowState.Success)?.totalAmount ?: (currentBaseAmount() + currentTipCents)
        val abrirCajon = !cajonYaAbierto &&
            CajonDeDinero.debeAbrirse(method, manualMethod, selectedTender, cobrado, enMaquina = cierreDeLaMaquina != null)
        // Etapa 3 del KDS (3.4): se decide AQUÍ, como el cajón — la venta siguiente limpia estos campos. Una venta
        // ENCOLADA todavía no llega al servidor, que es quien arma la comanda de pantalla: sus estaciones «sólo
        // pantalla» salen en papel de respaldo.
        val servidorLaTiene = (_state.value as? PaymentFlowState.Success)?.isQueued != true
        // ¿Este cobro es un ABONO? Lo que queda por cobrar:
        // gana el saldo del servidor cuando llegó (aunque sea 0); si no llegó, el de `buildCompletion` (el cálculo local de la venta
        // partida). `buildCompletion` solo no basta: en un cobro completo ignora el saldo del servidor que dice que aún se debe.
        val esAbono = serverRemainingBalanceCents?.let { it > 0 } ?: (buildCompletion().remainingBalanceCents > 0)
        // hz:fb02e3e1:D7: el SERVIDOR le arma su comanda a la pantalla con el primer pago, salvo en una venta con vales por área, que
        // la arma al liquidar: sólo ahí un abono sigue avisando «No salió» de una estación sólo pantalla.
        val abonoConVales = esAbono && cart.items.any { it.areaTicketLineId != null }
        val origenDelFolio = (externalIdDeLaCuenta ?: externalIdDeLaVenta)?.let { "sale:$it" }
        // hz:a5bfa5e4:D6 (plan B): este cobro deja pagada una venta que nació de un abono con saldo: su comanda y su ticket completo salen
        // ahora, una vez. Un abono más (falta algo) no manda nada.
        val cuentaQueSeLiquida = cuentaNacidaDeSaldo?.takeIf { !esAbono }
        val pagoDeEsteCobro = (_state.value as? PaymentFlowState.Success)?.paymentId
        // 🔴 Codex r10 #3 (familia B): la FOTO de esta venta antes de lanzar el trabajo. La impresión y la comanda esperan
        // (hasta ~1 min con reintentos); si mientras tanto empieza otra venta, siguen con SU recibo, SU orden y SU negocio, nunca
        // con los de la venta nueva, y sus avisos no la pisan.
        val recibo = (reciboDeMesa ?: buildReceiptSnapshot(method, changeCents))?.also { lastReceipt = it }
        val maquinaDelTicket = cierreDeLaMaquina
        // hz:d97109a2:D2 (Codex r1): una venta ya empezada (con un abono: el resto desde «Cobrar» o desde Más › Cuentas) que este cobro
        // deja pagada imprime el ticket de TODA la cuenta, armado
        // con la lectura del SERVIDOR de después de este cobro (no con la de al abrirlo: otra caja pudo abonar, y la propina y los
        // reembolsos los sabe él). Sin esa lectura, o si no cuadra, sale el ticket de este cobro como siempre. Un cobro encolado no se
        // relee. Vale también para la cuenta nacida de un saldo (D6), cuya comanda sigue aparte; una de «Pagar después» ya mandó la suya.
        // La venta de tarjetas de regalo tiene su propio ticket.
        val cuentaPorReleer = (cuentaQueSeLiquida?.detalle?.id ?: createdOrderId?.takeIf { continuaVentaPartida && !cuentaDeTarjetas.value })
            ?.takeIf { reciboDeMesa == null && !esAbono && servidorLaTiene }
        val ordenDeLaComanda = createdOrderId
        // hz:86fd7984:D3: el folio del ticket y de la pantalla de cocina, para que el papel de la comanda traiga el mismo.
        val folioDeLaComanda = createdOrderNumber?.takeIf { it.isNotBlank() }
        val negocioDeLaComanda = secureStorage.venueId
        val venta = ventaEnCurso
        // hz:ffa5d034:D2: la comanda ya no vive en esta pantalla. Queda en disco desde aquí, espera al recibo y al cajón, y sigue
        // insistiendo aunque la cajera salga del cobro. La venta de la máquina de efectivo no lleva comanda en la 1a (recorte R3).
        val papelDelCliente = kotlinx.coroutines.Job()
        if (maquinaDelTicket == null) {
            if (cuentaQueSeLiquida != null) despacharComandaDeLaCuenta(cuentaQueSeLiquida, servidorLaTiene, negocioDeLaComanda, venta, papelDelCliente)
            else if (conComanda) {
                comandaMandada = true
                despacharComanda(cart, servidorLaTiene, origenDelFolio, ordenDeLaComanda, folioDeLaComanda, negocioDeLaComanda, venta, abonoConVales, papelDelCliente)
            }
        }

        viewModelScope.launch {
            if (maquinaDelTicket != null) {
                // C7: el ticket de la máquina es la prueba del cliente (con deuda, su único papel): sale aunque la impresora no tenga
                // la impresión automática. Codex código r3 #11, #12: por EL camino del papel del folio (un original, decidido por lo que
                // la fila dice al imprimir). Sin comanda a cocina ni cajón: la venta de la máquina no lleva comanda en la 1a (recorte R3).
                maquinaDeEfectivo?.imprimirPapelDelFolio(maquinaDelTicket.referenceCC, recibo)
                return@launch
            } else if (cuentaPorReleer != null && recibo != null) {
                // El ticket va en su propio trabajo: la comanda no espera a la relectura (Codex r2 #2), y la relectura arranca antes del
                // cajón para que una impresora del cajón apagada no la retrase (Codex r3 #2). El pulso sale mientras se relee, como en la
                // mesa, que abre el cajón antes de releer.
                launch {
                    val lectura = async { releerReciboFinal(recibo, cuentaPorReleer, negocioDeLaComanda, pagoDeEsteCobro) ?: recibo }
                    reciboFinalEnCamino = recibo to lectura
                    val final = lectura.await()
                    if (final !== recibo && lastReceipt === recibo) {
                        lastReceipt = final
                        // Con un solo pago no hay lista de pagos: la terminal imprime el final (hz:ea7cb746:D2).
                        if (final.pagos != null) reciboFinalYElDeEsteCobro = final to recibo
                    }
                    // Codex r3 #3: si mientras se releía cambiaron de sucursal, el papel saldría con el logo y los datos fiscales de la otra.
                    if (secureStorage.venueId != negocioDeLaComanda) return@launch
                    printerService.autoPrintReceipt(final)
                }
                if (abrirCajon) abrirCajonDeDinero()
            } else {
                recibo?.let { printerService.autoPrintReceipt(it) }
            }

            // El cajón va DESPUÉS del ticket: los dos salen por la misma impresora.
            if (abrirCajon && (cuentaPorReleer == null || recibo == null)) abrirCajonDeDinero()

            // El ticket releído va en su propio trabajo y la comanda no lo espera: por eso se avisa aquí, y no al terminar con él.
            papelDelCliente.complete()
        }.invokeOnCompletion { papelDelCliente.complete() } // también si cerraron la pantalla antes de que saliera el recibo
    }

    /** hz:d97109a2:D2: el ticket de toda la cuenta con la lectura del SERVIDOR de después del cobro (5 s como máximo); null = el de siempre. */
    private suspend fun releerReciboFinal(base: ReceiptData, orderId: String, venueId: String?, pagoDeEsteCobro: String?): ReceiptData? {
        val venue = venueId ?: return null
        // En segundo plano (Codex r2 #3): nadie la pidió, así que un 403 no abre el PIN de gerente; sin respuesta, null.
        val fresca = kotlinx.coroutines.withTimeoutOrNull(5_000) { tableServiceRepository?.cuentaEnSegundoPlano(venue, orderId) }
        return fresca?.let { reciboFinalDeLaCuenta(base, it, pagoDeEsteCobro) }
    }

    /**
     * hz:a5bfa5e4:D6 (plan B): la comanda de una venta de Cobrar que nació de un abono con saldo, al quedar pagada. Sus renglones salen de
     * la cuenta guardada (el carrito de este cobro es sólo «Saldo pendiente»), con la categoría del catálogo del aparato —de donde la saca el
     * carrito— para que rutee a la misma estación. El folio es el que arma el SERVIDOR al liquidar (`sale:giftpay:<llave>`).
     */
    private fun despacharComandaDeLaCuenta(
        cuenta: com.avoqado.pos.giftcards.data.CuentaNacidaDeSaldo,
        servidorLaTiene: Boolean,
        venueId: String?,
        venta: Int,
        despuesDe: kotlinx.coroutines.Job,
    ) {
        val categoriaPorProducto = productsRepository?.products?.value.orEmpty().associate { it.id to it.categoryId }
        val lineas = lineasDeCocinaDeLaCuenta(cuenta.detalle, categoriaPorProducto)
        if (lineas.isEmpty()) return
        // Codex r4 #6: con tiempos, por el mismo camino que el carrito (un tiempo retenido no sale en papel hasta liberarlo).
        mandarACocina(
            etiquetaDelTipoDeOrden(null, cuenta.detalle.orderType).let { com.avoqado.pos.payment.domain.pedidosPorTiempo(lineas, it) ?: pedidoSinTiempos(lineas, it) },
            orderNumber = cuenta.detalle.orderNumber.ifBlank { cuenta.detalle.id.takeLast(4) }, orderId = cuenta.detalle.id, venueId = venueId, servidorLaTiene = servidorLaTiene,
            origenDelFolio = "sale:${cuenta.externalId}", venta = venta, abonoConVales = false, despuesDe = despuesDe,
        )
    }

    /** Sin tiempos: una comanda. Sin estaciones, el ticket completo a TODAS las impresoras de cocina, con sus copias (Codex r5 #5). */
    private fun pedidoSinTiempos(lineas: List<RoutableItem>, tipo: String) = listOf(
        ComandaDispatcher.Pedido(
            lines = lineas, orderType = tipo,
            sinEstaciones = NoStationsFallback.CadaImpresoraDeCocina,
            omitirSinComanda = true, // «No lleva comanda»: es una venta del POS.
        ),
    )

    /**
     * La comanda de una venta de «Cobrar», en el ámbito de la app y con su hoja en disco (hz:ffa5d034:D2).
     *
     * Una comanda que sigue reintentando o que se rindió se DICE, con la estación por nombre y la CAUSA REAL que reportó la impresora.
     * La regla de «de qué venta habla este aviso» vive en UN solo sitio: [aplicarEstadoDeComanda].
     */
    private fun mandarACocina(
        pedidos: List<ComandaDispatcher.Pedido>,
        orderNumber: String,
        orderId: String?,
        venueId: String?,
        servidorLaTiene: Boolean,
        origenDelFolio: String?,
        venta: Int,
        abonoConVales: Boolean,
        despuesDe: kotlinx.coroutines.Job,
    ) {
        comandaDispatcher.despacharEnFondo(
            venueId = venueId,
            orderNumber = orderNumber,
            pedidos = pedidos.map { it.copy(hoja = comandasPendientesStore.hoja()) },
            // «La libreta» (Task 16) — el id REAL de la orden, para que el reporte al servidor no dependa del `orderNumber` truncado.
            orderId = orderId,
            // Etapa 3 del KDS (3.4): la caja decide por estación — ver `KitchenDeliveryPolicy`.
            servidorLaTiene = servidorLaTiene,
            origenDelFolio = origenDelFolio,
            despuesDe = despuesDe,
            // Llega en el hilo del despachador: se decide y se pinta en el de la pantalla, o el «Reintentando…» de esta venta podía caer
            // sobre la siguiente (Codex r2 #8). Con la pantalla cerrada no hay a quién decirle: la hoja ya está en la libreta.
            alCambiarEstado = { estado ->
                if (viewModelScope.isActive) viewModelScope.launch { aplicarEstadoDeComanda(estado, orderNumber, venta, abonoConVales = abonoConVales, negocio = venueId) }
            },
        )
    }

    /**
     * Arma las líneas de la comanda automática post-cobro y la manda ([mandarACocina]). Sólo productos: un importe libre no va a cocina. Ni lo
     * que ya se mandó con una parte anterior de esta venta (hz:fb02e3e1:D6).
     */
    private fun despacharComanda(
        cart: CartState,
        servidorLaTiene: Boolean,
        origenDelFolio: String?,
        /** La orden, el negocio y la venta de ESTA comanda, fotografiados antes de lanzarla (Codex r10 #3). */
        orderId: String?,
        /** El folio del SERVIDOR; null = venta sin red (todavía no tiene) o una respuesta que no lo trajo. */
        folio: String?,
        venueId: String?,
        venta: Int,
        /** Un abono de una venta con vales por área: el servidor aún no arma la comanda de pantalla. */
        abonoConVales: Boolean,
        despuesDe: kotlinx.coroutines.Job,
    ) {
        val realItems = cart.items.filter {
            it.type is CartItemType.ProductItem && !it.locked && it.piezasPorMandar > 0
        }.map { it.copy(quantity = it.piezasPorMandar) }
        if (realItems.isEmpty()) return
        val tipo = etiquetaDelTipoDeOrden(null, cart.orderType) // hz:0dc01bdd:D1: la cocina tiene que saber que se empaca
        val pedidos = com.avoqado.pos.payment.domain.buildCounterCoursePedidos(realItems, tipo) ?: pedidoSinTiempos(
            realItems.map { item ->
                RoutableItem(
                    orderItemId = item.id,
                    productId = (item.type as? CartItemType.ProductItem)?.productId,
                    categoryId = item.categoryId,
                    productName = item.nombreEnCocina,
                    quantity = item.quantity,
                    modifiers = item.selectedModifiers.etiquetasEnCocina(), // D40: con la nota de cada parte
                    notes = item.itemNote,
                    // COMBOS — el nombre viaja con la línea para que cada estación
                    // pueda encabezar SUS productos con el combo al que pertenecen.
                    comboName = item.promotionInstanceId?.let { item.promotionName ?: "Combo" },
                )
            },
            tipo,
        )
        mandarACocina(
            pedidos, orderNumber = folio ?: orderId?.takeLast(4) ?: "Q-${(1000..9999).random()}", orderId = orderId, venueId = venueId,
            servidorLaTiene = servidorLaTiene, origenDelFolio = origenDelFolio, venta = venta, abonoConVales = abonoConVales, despuesDe = despuesDe,
        )
    }

    /**
     * Publica un [EstadoDeComanda] en el aviso, respetando de QUÉ venta habla.
     *
     * 🔴 Un `Salio` tardío de la venta anterior NO puede borrar el aviso —todavía sin
     * resolver— de la venta que el cajero tiene enfrente. Por eso se compara el folio.
     */
    @androidx.annotation.VisibleForTesting
    internal fun aplicarEstadoDeComanda(
        estado: EstadoDeComanda,
        orderNumber: String,
        /** La venta de la comanda (Codex r10 #3). null = no es de una venta en particular. */
        venta: Int? = null,
        /** Un abono de una venta con vales por área: ahí la marca [EstadoDeComanda.NoSalio.pantallaLaRecibe] no calla. */
        abonoConVales: Boolean = false,
        /** La sucursal de la venta: el veredicto puede llegar cuando la caja ya cambió a otra. */
        negocio: String? = null,
    ) {
        // «No lleva comanda» (10-nov): no hacía falta papel. No pinta, no borra el aviso de otra venta, no guarda nada.
        if (estado is EstadoDeComanda.SinComanda) return
        // D2 (founder, 28-oct): un negocio sin ninguna impresora de cocina (una tienda) no tiene comanda que avisar. Una
        // impresora de cocina que FALLA sí se sigue avisando (no trae la marca).
        if (estado is EstadoDeComanda.NoSalio && estado.sinImpresoraDeCocina) return
        // D6 de Flautas (20-nov, opción B): la venta está en el servidor y la estación «sólo pantalla» la toma de ahí; si la
        // pantalla no está conectada lo dice la franja fija. Con un abono de una venta con vales el servidor aún no la arma: se avisa.
        if (!abonoConVales && estado is EstadoDeComanda.NoSalio && estado.pantallaLaRecibe) return
        // 🔴 Familia B: un «Insistiendo» de la comanda de una venta que ya no está en pantalla no se pinta sobre la nueva (describe
        // algo en curso de otra venta). El veredicto final SÍ se dice, con su folio: una comanda que no salió nunca se esconde
        // (P1 #6 de Codex, 7-sep; ver `startPaymentFlow`).
        if (estado is EstadoDeComanda.Insistiendo && venta != null && otraVenta(venta)) return
        if (estado is EstadoDeComanda.Salio) {
            // 🔴 Un `Salio` sólo apaga el «Reintentando» de SU venta, y sólo si nadie lo cambió en medio (`compareAndSet`). Las que no
            // salieron NO se tocan: los tiempos de una venta comparten folio, y que saliera uno no prueba nada de otro (D1, Codex r1 #4;
            // D6 de Flautas, r2 #3). A ésas las suelta su reintento al salir, o una persona.
            val insistiendo = _comandaInsistiendo.value
            if (insistiendo?.orderNumber == orderNumber) _comandaInsistiendo.compareAndSet(insistiendo, null)
        } else if (estado is EstadoDeComanda.NoSalio) {
            // El veredicto final. Con algo que reenviar ya está en la libreta, que es lo que ven TODAS las pantallas y lo que el reloj
            // reintenta solo: la guardó el despachador ([mandarACocina]); guardarla aquí reviviría una ya resuelta. Sin trabajo (todas
            // las estaciones sin impresora) no se puede reimprimir, pero el cajero TIENE que enterarse: espera su turno en el aviso,
            // sin tocar el disco.
            _comandaInsistiendo.value = null
            if (estado.trabajo == null) comandasPendientesStore.avisarSinTrabajo(estado, negocio)
        } else if (estado is EstadoDeComanda.Insistiendo) {
            _comandaInsistiendo.value = estado
        }
    }

    /**
     * Los renglones que imprime el papel de ESTE cobro y lo que su total necesita (bruto, cargo e IVA aparte). Una sola regla para el
     * ticket ([buildReceiptSnapshot]) y para su copia (D1 «fotocopia del ticket», [papelDeLaParte]): la copia ES el papel.
     * @param cobrado lo cobrado sin propina (sólo decide si la mesa separa su cargo).
     */
    private fun papelDelCobro(baseAmount: Int, cobrado: Int): PapelDelCobro {
        val cart = cartState

        fun com.avoqado.pos.pos.data.model.CartItem.toReceiptItem(): ReceiptItem {
            val modifierUnitTotal = selectedModifiers.sumOf { it.priceInCents }
            val effectiveUnitWithModifiers = effectiveUnitPrice + modifierUnitTotal
            return ReceiptItem(
                name = name,
                quantity = quantity,
                unitPrice = effectiveUnitWithModifiers,
                // 🔴 BRUTO, sin el descuento de la línea. El descuento se imprime
                // UNA vez, en su propio renglón junto al subtotal: si además se
                // rebajara aquí, las líneas sumarían menos que el subtotal y el
                // ticket que se lleva el cliente no cuadraría consigo mismo.
                totalPrice = grossPrice,
                modifiers = selectedModifiers.map { it.modifierName }.ifEmpty { null },
                note = itemNote,
                isCortesia = isCortesia,
                weightSummary = weightSummary,
                areaSourceLabel = subtitle.takeIf { locked },
            )
        }

        /**
         * COMBOS — el nombre del combo como renglón y debajo sus componentes sin
         * precio (founder 2026-08-18, patrón Fudo/Square/Toast). La llave es la
         * INSTANCIA: cada combo vendido es su propio renglón con su propio precio.
         * Sin combos en el carrito devuelve exactamente la lista de siempre.
         */
        fun List<com.avoqado.pos.pos.data.model.CartItem>.toReceiptItemsConCombos(): List<ReceiptItem> =
            ComboPrintLines.receipt(
                map { item ->
                    val tag = item.promotionInstanceId?.let { instanceId ->
                        ComboPrintLines.Tag(
                            key = instanceId,
                            name = item.promotionName ?: "Combo",
                        )
                    }
                    tag to item.toReceiptItem()
                },
            )

        val splitTypeValue = _splitType.value
        val ajuste = ajusteDePrecio()
        // hz:b0c28cec:D14: una cuenta abierta SIN red en esta caja (provisional) sólo existe aquí: sus rondas en cola son la
        // cuenta entera, así que el papel lleva sus productos ([CartState.renglonesDelPapel], vacío si no suman al centavo), con
        // combos y modificadores como cualquier venta. Sólo si este cobro se lleva la cuenta completa. Una cuenta del SERVIDOR
        // sigue en «Cuenta Mesa N» (D4 de abajo); con red, el papel sale de la relectura (`conDatosDeLaMesa`).
        // hz:28d26371:D2: lo que falta para lo cobrado son sus cobros por servicio, que van en su renglón. hz:3d4be3d8:D3: y lo que sobra,
        // sus descuentos automáticos, que el papel nombra.
        val cargoSinRed = mesaDelCobro?.serviceChargeCents ?: 0
        val conSusProductos = cuentaSoloDeEstaCaja() && splitTypeValue == "FULLPAYMENT" && splitBaseAmountOverride == null && cart != null &&
            cart.taxCents == 0 && cart.renglonesDelPapel.isNotEmpty() &&
            cart.renglonesDelPapel.sumOf { it.grossPrice } + cargoSinRed == cart.subtotalCents && cobrado == cart.totalCents
        val receiptItems = when {
            cart == null || cart.items.isEmpty() -> listOf(
                ReceiptItem(
                    name = "Venta",
                    quantity = 1,
                    unitPrice = baseAmount,
                    totalPrice = baseAmount,
                ),
            )
            splitTypeValue == "BYPRODUCT" -> {
                val selected = cart.items.filter { splitSelectedItemIds.contains(it.id) }
                (if (selected.isEmpty()) cart.items else selected).toReceiptItemsConCombos()
            }
            splitTypeValue == "EQUALPARTS" || splitTypeValue == "CUSTOMAMOUNT" -> listOf(
                ReceiptItem(
                    name = "Pago parcial",
                    quantity = 1,
                    unitPrice = baseAmount,
                    totalPrice = baseAmount,
                ),
            )
            conSusProductos -> cart.renglonesDelPapel.toReceiptItemsConCombos()
            else -> cart.items.toReceiptItemsConCombos() +
                listOfNotNull(ajuste.takeIf { it != 0 }?.let { ReceiptItem(name = CAMBIO_DE_PRECIO, quantity = 1, unitPrice = it, totalPrice = it) })
        }

        val isFullPayment = splitTypeValue == "FULLPAYMENT"
        // 🔴 Lo cobrado manda (IVA por producto, plan 7a; Codex r1 #3): antes el subtotal y el descuento salían del carrito y
        // el TOTAL del servidor, así que una promoción que el servidor redondeó distinto ($99 contra $98.99) imprimía un papel
        // que no cuadraba. Ahora el descuento es lo que falta del bruto a lo cobrado: absorbe promociones y el premio de
        // cartilla que confirmó el servidor. Un pago parcial imprime sólo lo cobrado (nunca prorratea descuento ni IVA).
        // Sólo la captura de la cuenta garantizada, sin abonos y en cobro completo, separa el cargo.
        // El carrito de mesa trae una línea de importe con el cargo dentro; ningún split lo prorratea.
        //
        // D4 (mesas40, ronda 2 de Codex): los PLATILLOS de la cuenta no se imprimen aquí. Otra caja pudo cambiar la cuenta
        // con el mismo importe (cortesía de un platillo + otro nuevo) y el cobro no devuelve la versión de la cuenta: nada en
        // el aparato prueba que una foto tomada al tocar «Pagar» siga vigente. Sin esa evidencia, «Cuenta Mesa N».
        val cargoDeLaMesa = if (conSusProductos) cargoSinRed else mesaDelCobro
            ?.takeIf { !it.isProvisional && it.orderId == createdOrderId && isFullPayment && splitBaseAmountOverride == null && cart != null &&
                cart.items.singleOrNull()?.let { item -> item.type == com.avoqado.pos.pos.data.model.CartItemType.CustomAmount && item.quantity == 1 } == true &&
                cart.taxCents == 0 && cart.subtotalCents == it.totalCents }
            ?.serviceChargeCents?.takeIf { it > 0 && it <= (cart?.subtotalCents ?: 0) && it <= cobrado } ?: 0
        // hz:d97109a2:D2 (Codex r5 #1): el resto de una venta («Saldo pendiente», sin descuento) del que se cobró MENOS porque otra caja abonó
        // mientras tanto: lo que falta es ese abono, no un «Descuento». El renglón dice lo cobrado.
        if (continuaVentaPartida && isFullPayment && cart != null && cobrado in 1 until cart.subtotalCents && cart.totalCents == cart.subtotalCents &&
            cart.items.singleOrNull()?.type == com.avoqado.pos.pos.data.model.CartItemType.CustomAmount
        ) {
            return PapelDelCobro(receiptItems.map { it.copy(unitPrice = cobrado, totalPrice = cobrado) }, subtotalBruto = cobrado, cargo = 0, impuestoAgregado = 0)
        }
        return PapelDelCobro(
            renglones = if (cargoDeLaMesa > 0 && !conSusProductos) receiptItems.map {
                it.copy(unitPrice = it.unitPrice - cargoDeLaMesa, totalPrice = it.totalPrice - cargoDeLaMesa)
            } else receiptItems,
            subtotalBruto = when {
                cart != null && isFullPayment -> cart.subtotalCents + ajuste
                // D8 (27-oct): lo elegido a precio de lista; el papel imprime su descuento (bruto − cobrado) y cuadra.
                cart != null && splitTypeValue == "BYPRODUCT" -> maxOf(brutoDeLaSeleccion(cart), baseAmount)
                else -> baseAmount
            } - cargoDeLaMesa,
            cargo = cargoDeLaMesa,
            impuestoAgregado = if (cart != null && isFullPayment) cart.taxCents else 0,
        )
    }

    /**
     * D14 (Codex r2 #1): la cuenta de este cobro se abrió sin red aquí y, al armar el papel, el SERVIDOR todavía no la conoce para
     * esta caja: la sesión viva de la MISMA apertura sigue provisional. Si ya llegó su acuse (promovida) otra caja pudo cambiarla y el
     * papel vuelve a «Cuenta Mesa N» (D4). Un acuse perdido no se distingue desde aquí (riesgo aceptado, extremadamente raro).
     */
    private fun cuentaSoloDeEstaCaja(): Boolean {
        val mesa = mesaDelCobro?.takeIf { it.isProvisional } ?: return false
        // Una provisional lleva el id LOCAL; al promoverse cambia al del SERVIDOR y deja de coincidir.
        return tableSession.current()?.takeIf { it.orderId == mesa.orderId }?.isProvisional == true
    }

    /** Lo que [papelDelCobro] imprime. [copia] es el D1: la fotocopia de estos renglones para lo que de verdad se cobra. */
    private class PapelDelCobro(val renglones: List<ReceiptItem>, val subtotalBruto: Int, val cargo: Int, val impuestoAgregado: Int) {
        /** El JSON de `lineasDelTicket` para [cobradoSinPropina] (lo que viaja en ESE `/pay`), o null si no cabe en los topes. */
        fun copia(cobradoSinPropina: Int): String? =
            com.avoqado.pos.printing.data.model.CopiaDelTicket.armar(renglones, subtotalBruto, cobradoSinPropina, cargo, impuestoAgregado)
    }

    /**
     * D1 «fotocopia del ticket» (28-oct): el papel de ESTE cobro si es una parte de una venta dividida, para mandar su copia en
     * `/pay` y guardarla con la fila de la cola. Null = no viaja copia y el ticket de la venta queda como hoy.
     *
     * Es parte: la elegida al dividir (por producto, partes iguales o importe) y todo cobro que CONTINÚA en el mostrador una venta
     * que ya tiene un abono ([continuaVentaPartida]: la última parte también lleva la suya, Codex plan r1 #3). 🔴 No cuentan como
     * «ya tiene abono» la bandeja de pedidos en línea ni «Cuentas abiertas»: también llegan con su orden, pero ahí la cuenta puede
     * no tener ningún pago todavía, y una venta de un solo cobro no manda copia.
     *
     * Se toma con lo demás que el cobro captura ANTES de su primera suspensión: si otra venta empieza mientras viaja, la copia sigue
     * siendo la de ESTA venta.
     */
    private fun papelDeLaParte(): PapelDelCobro? {
        val esParte = _splitType.value in PARTES_DE_UNA_VENTA_DIVIDIDA ||
            (continuaVentaPartida && !origenDelCobro.esPedidoEnLinea && !desdeCuentasDeSaldo)
        if (!esParte) return null
        val base = currentBaseAmount()
        return papelDelCobro(base, cobrado = base)
    }

    /**
     * «Atendió» del papel de este cobro (D4 de mesas40): el mesero dueño de la mesa; si no, el vendedor elegido; si no, la sesión. Lo
     * comparten el ticket ([buildReceiptSnapshot]) y el papel congelado de la máquina (Codex código POS r4 #11).
     */
    private fun atendioDelCobro(cart: CartState?): String? = if (mesaDelCobro != null) {
        mesaDelCobro?.meseroNombre ?: nombreDeLaSesionDelCobro
    } else {
        cart?.selectedStaffName?.takeIf { cart.selectedStaffId.isNotBlank() } ?: nombreDeLaSesionDelCobro
    }

    private fun buildReceiptSnapshot(
        method: PaymentMethod? = null,
        changeCents: Int? = null,
        successState: PaymentFlowState.Success? = _state.value as? PaymentFlowState.Success,
        /**
         * Redondeo de efectivo: el ajuste de ESTE cobro, cuando el recibo se arma ANTES de publicar el éxito (`/fast`, con red y al
         * encolar). null = el del éxito en pantalla (0 si no hay).
         */
        redondeoCents: Int? = null,
    ): ReceiptData? {
        val cart = cartState
        val resolvedMethod = method ?: successState?.method ?: selectedMethod
        val baseAmount = currentBaseAmount()
        // 🔴 Redondeo de efectivo (Codex r3 #6): el TOTAL del papel es la VENTA exacta; lo cobrado de más o de menos va en su renglón
        // «Redondeo», nunca como un descuento (de lo cobrado el papel deducía un descuento falso).
        val redondeo = redondeoCents ?: successState?.roundingCents ?: 0
        val receiptTotal = successState?.saleCents ?: (baseAmount + currentTipCents)
        val delPapel = papelDelCobro(baseAmount, cobrado = receiptTotal - currentTipCents)
        val papel = com.avoqado.pos.printing.data.model.TotalesDelTicket.desdeLoCobrado(
            cobrado = receiptTotal - currentTipCents,
            propina = currentTipCents,
            subtotalBruto = cierreDeLaMaquina?.renglones?.takeIf { resolvedMethod == PaymentMethod.CASH }?.sumOf { it.totalPrice }
                ?: delPapel.subtotalBruto,
            cargo = delPapel.cargo,
            impuestoAgregado = delPapel.impuestoAgregado,
        )
        // C7: la venta de la máquina todavía no tiene folio del SERVIDOR (nace con el cierre): el de la máquina. Codex código r1 #14: y
        // sus renglones son los congelados al empezar (los que cotizó el SERVIDOR), no los del carrito.
        val maquinaDelTicket = cierreDeLaMaquina.takeIf { resolvedMethod == PaymentMethod.CASH }
        val renglones = maquinaDelTicket?.renglones ?: delPapel.renglones
        val resolvedChange = changeCents ?: successState?.changeAmount

        // Folio real del backend; solo si falta cae a los últimos 4 del id (mejor
        // algo que "---", pero lo normal es el folio).
        val folio = maquinaDelTicket?.referenceCC ?: createdOrderNumber?.takeIf { it.isNotBlank() }
            // D14: en una mesa, el folio de su cuenta (el que imprimió la comanda; sin red, el local «86-004»), no el id cortado.
            ?: mesaDelCobro?.takeIf { it.orderId == createdOrderId }?.orderNumber?.takeIf { it.isNotBlank() }
            ?: createdOrderId?.takeLast(4)
            ?: "---"
        // URL del recibo digital para el QR (misma que la pantalla del cliente).
        // La del backend si vino; si no, se arma contra el DASHBOARD — nunca contra
        // la base del API, que es lo que mandaba a la página vieja sin facturación.
        val receiptUrl = com.avoqado.pos.core.data.network.resolveReceiptUrl(
            lastReceiptUrl,
            lastReceiptAccessKey,
        )
        return ReceiptData(
            orderNumber = folio,
            // D4: «Mesa N» en el cobro de una mesa; si no, el cumplimiento del carrito con las etiquetas de la cuenta.
            // Cuenta con nombre: una ficha dice «Juan» (la etiqueta de la sesión); una mesa, «Mesa N».
            orderType = mesaDelCobro?.etiqueta ?: etiquetaDelTipoDeOrden(null, cart?.orderType),
            items = renglones,
            subtotal = papel.subtotal,
            taxAmount = papel.impuesto,
            tipAmount = if (currentTipCents > 0) currentTipCents else null,
            discountAmount = papel.descuento.takeIf { it > 0 },
            // D28: sólo el cobro completo del carrito; una parte o la máquina de efectivo siguen con «Descuento:».
            discounts = cart?.takeIf { _splitType.value == "FULLPAYMENT" && maquinaDelTicket == null }
                ?.let { com.avoqado.pos.printing.data.model.descuentosDelTicket(it, premioEnLaCuenta(it)) },
            total = papel.total,
            serviceChargeAmount = papel.cargo.takeIf { it > 0 },
            paymentMethod = manualMethodLabel ?: when (resolvedMethod) {
                PaymentMethod.CASH -> "Efectivo"
                PaymentMethod.CARD -> "Tarjeta"
                null -> null
            },
            cardLastFour = if (resolvedMethod == PaymentMethod.CARD && manualMethodLabel == null) lastCardLastFour else null,
            cardBrand = if (resolvedMethod == PaymentMethod.CARD && manualMethodLabel == null) lastCardBrand else null,
            venueName = nombreDelNegocioDelCobro,
            // 🔴 «Atendió: X» = el vendedor elegido en «Vendiendo» cuando lo hay, con
            // respaldo a quien inició sesión — `cart.selectedStaffName` YA resuelve esa
            // precedencia (`CartViewModel.defaultCartState`). Sin esto, el bloque `staff`
            // de la receta imprimía vacío en Android aunque el diseñador lo ofreciera y el
            // iPad SÍ lo mostrara para la misma venta (revisión de conjunto, I1).
            //
            // D4 (mesas40, founder 14-oct, precedente Toast/Square): en el cobro de una MESA, «Atendió» = el mesero dueño
            // de la cuenta aunque cobre otra persona (el pago sigue a nombre de quien cobra, `selectedStaffId`). Sin mesero,
            // o en mostrador sin vendedor elegido, la sesión. Nunca el literal «Staff» del carrito sin vendedor.
            cashierName = atendioDelCobro(cart),
            customerName = _attachedCustomerName.value,
            // 🔴 EL BILLETE REAL QUE ENTREGÓ EL CLIENTE, no una resta al revés.
            //
            // Esto deducía el recibido como `total + cambio`, así que con el cambio
            // en 0 imprimía el TOTAL como si fuera lo que el cliente puso sobre el
            // mostrador — el defecto que se vio en el ticket de Testarudo. El dato
            // verdadero ya lo tenía la app desde que el cajero tocó el monto
            // (`processCashPayment`), sólo que nadie lo leía al armar el recibo.
            //
            // Invariante que hace que el ticket cuadre consigo mismo:
            //     Recibido − Cambio = TOTAL
            // porque `finalChange` se calcula como `recibido − total cobrado`, y ese
            // mismo total cobrado es el que viaja en `Success.totalAmount`.
            cashTendered = if (resolvedMethod == PaymentMethod.CASH && manualMethodLabel == null) lastCashTenderedCents else null,
            changeAmount = resolvedChange,
            cashRoundingCents = redondeo.takeIf { resolvedMethod == PaymentMethod.CASH } ?: 0,
            transactionId = lastPaymentId,
            receiptUrl = receiptUrl,
            areaDeliveryCode = lastAreaDeliveryCode,
            cashMachine = maquinaDelTicket?.let {
                com.avoqado.pos.printing.receiptlayout.ReceiptCashMachine(
                    referenceCC = it.referenceCC,
                    owedCents = it.aDeberCents.takeIf { debe -> debe > 0 }?.toLong(),
                    priceToConfirm = it.precioPorConfirmar,
                )
            },
        )
    }

    /**
     * Keep full cart context here. OrderRepository strips non-product lines when building the backend /orders payload, but mixed carts
     * still need full totals locally for payment and offline queue handling. El armador es el de la cotización del combo
     * ([com.avoqado.pos.pos.data.model.pedidoDelAlta], A2) y el combo se colapsa en una línea con promotionRef en `buildOrderItemRequests`.
     */
    private fun buildOrderRequest(cart: CartState): CreateOrderRequest = cart.pedidoDelAlta(
        totalCents = cart.totalCents,
        tip = currentTipCents,
        paymentMethod = selectedMethod?.value ?: "CARD",
        rating = currentRating,
        splitType = _splitType.value,
        descuentoDeCuentaCreaOrden = descuentoDeCuentaCreaOrden(cart),
    )

    /**
     * 🔴 DINERO. Guarda el saldo que el server le puso a la orden tras ESTE
     * cobro. Sólo lo pisa cuando de verdad vino un número: un `null` (server
     * viejo, camino de tarjeta, cobro encolado sin red) deja lo que hubiera y
     * el cliente se queda con su aritmética local.
     */
    private fun adoptarSaldoDelServer(remainingBalanceCents: Int?, orderPaymentStatus: String?) {
        saldoQueVioLaPantalla = null // hz:bdd815fd:D5: este cobro ya registró dinero; lo que falta cambió por él.
        val saldo = saldoSegunElServer(remainingBalanceCents, orderPaymentStatus) ?: return
        serverRemainingBalanceCents = saldo
        Log.d("💵", "Saldo del server tras el cobro: $saldo centavos (estado: $orderPaymentStatus)")
    }

    /** 🔴 DINERO. Lo que le falta a la orden según la respuesta de un cobro; `null` si no lo dice. */
    private fun saldoSegunElServer(remainingBalanceCents: Int?, orderPaymentStatus: String?): Int? {
        // La orden ya está cerrada: no queda nada por cobrar, diga lo que diga
        // el número. Cobrarle más la rechazaría y el cajero quedaría con una
        // venta que no cierra.
        //
        // 🔴 `uppercase()` no es adorno: `orderPaymentStatus` es un String libre y
        // la normalización vive en el extractor, así que un `"paid"` armado por
        // otro camino (cola offline, un mock) haría fallar el guard EN SILENCIO.
        // Esta clase de bug ya se vio 3 veces en el workspace — ver la memoria
        // `serial-case-sensitivity-bug-class`.
        if (orderPaymentStatus?.uppercase() == "PAID") return 0
        val saldo = (remainingBalanceCents ?: return null).coerceAtLeast(0)

        // 🔴 EL MONTO NO DISTINGUE; SÓLO EL ESTADO. El mismo "1 centavo" son dos
        // cosas opuestas, y la aritmética del server lo demuestra:
        //
        //   50.00 − 49.99 = 0.00999999999999801  → PAID     → redondea a 1¢
        //   35.70 − 35.69 = 0.010000000000005116 → PARTIAL  → redondea a 1¢
        //
        // Por eso el perdón del residuo SÓLO aplica con un server VIEJO, que no
        // manda estado y donde no hay forma de distinguirlos. Si el server dijo
        // PARTIAL, ese centavo es deuda REAL: perdonarlo cerraría el carrito
        // dejando la orden abierta, **con el stock sin descontar** — el mismo bug
        // que esta tarea existe para cerrar, a escala de un centavo. Y sería
        // regresión: hoy la aritmética local deja "Saldo pendiente $0.01" y el
        // cajero lo cobra, que es justo lo que cierra la orden.
        val serverViejoSinEstado = orderPaymentStatus == null
        return if (serverViejoSinEstado && saldo <= 1) 0 else saldo
    }

    fun buildCompletion(): PaymentCompletion =
        completionMixta ?: construirCompletion((_state.value as? PaymentFlowState.Success)?.colaDelCobro)

    private fun construirCompletion(cola: ColaDelCobro?): PaymentCompletion {
        ultimoCobroConSaldo?.let { r -> return PaymentCompletion(splitType = "FULLPAYMENT",
            remainingBalanceCents = r.orderRemaining.toString().moneyToCents(), orderId = r.orderId, conSaldo = true) }
        val cart = cartState
        val splitTypeValue = _splitType.value
        if (cart == null) {
            return PaymentCompletion(
                splitType = splitTypeValue,
                remainingBalanceCents = 0,
            )
        }

        return when (splitTypeValue) {
            "BYPRODUCT" -> {
                val validPaidIds = splitSelectedItemIds.intersect(cart.items.map { it.id }.toSet())
                // D10: sin el saldo del SERVIDOR, lo que falta es el saldo local menos esta parte (no los precios de lista).
                val remaining = (cart.totalCents - currentBaseAmount()).coerceAtLeast(0)
                PaymentCompletion(
                    splitType = splitTypeValue,
                    // 🔴 El saldo del server gana; los artículos pagados NO son
                    // suyos —eso lo eligió el cajero— y siguen saliendo de aquí.
                    remainingBalanceCents = serverRemainingBalanceCents ?: remaining,
                    paidItemIds = validPaidIds,
                    orderId = createdOrderId,
                    premioConfirmadoCents = premioConfirmadoCents,
                )
            }
            "EQUALPARTS", "CUSTOMAMOUNT" -> {
                // 🔴 DINERO. Con promoción, lo que vale la venta lo dice el
                // server, no el estimado del carrito. Si el resto se calculara
                // del estimado, la suma de las partes quedaría hasta ±11¢ del
                // total de la orden: el cliente paga otra cosa y la cuenta no
                // cierra. La ÚLTIMA parte absorbe la diferencia.
                //
                // El total del server viene CON la propina de la parte que ya se
                // cobró; el resto se mide sin ella, igual que `currentBaseAmount`.
                val totalDeLaVenta = serverOrderTotalCents
                    ?.let { (it - currentTipCents).coerceAtLeast(0) }
                    ?: cart.totalCents
                val remaining = (totalDeLaVenta - currentBaseAmount()).coerceAtLeast(0)
                val saldo = serverRemainingBalanceCents ?: remaining
                PaymentCompletion(
                    splitType = splitTypeValue,
                    // 🔴 Cuando el server dice cuánto queda, ÉSE gana: es el
                    // único que ve los pagos que este aparato no vio (otra caja,
                    // un link, un abono anterior). La resta local es el respaldo.
                    remainingBalanceCents = saldo,
                    personasQueFaltan = splitNumberOfParts?.minus(1)?.takeIf { splitTypeValue == "EQUALPARTS" && saldo > 0 && it > 0 },
                    orderId = createdOrderId,
                    premioConfirmadoCents = premioConfirmadoCents,
                )
            }
            else -> {
                // 🔴 PAGO COMPLETO: el saldo del server NO manda aquí, A PROPÓSITO.
                // Es el camino de más tráfico del mostrador y preferirlo rompía dos
                // cosas: (1) revierte la decisión deliberada de cobrar el estimado
                // local cuando el efectivo no alcanza para el total del server
                // ("en vez de dejar al cajero pidiendo centavos de vuelta", ver
                // `processCashPayment`), y (2) un residuo desviaría el commit a la
                // rama de saldo pendiente, donde `pendingPackGrant` NO se otorga —
                // un cliente pagaría $500 de membresía y no recibiría un solo
                // crédito, sin forma de recuperarlos.
                //
                // Queda vivo el caso preexistente "pago completo con centavos de
                // diferencia ⇒ orden PARTIAL": no lo introdujo este fix y cambiar
                // lo que el cajero hace todos los días es decisión del founder.
                PaymentCompletion(
                    splitType = splitTypeValue,
                    // D7 (27-oct): la ÚNICA excepción es el resto de una venta YA partida en tienda: ahí no hay paquetes ni
                    // efectivo corto que proteger, y si el SERVIDOR dice que aún se debe (otra caja abonó, la terminal quitó
                    // un descuento), cerrar la venta escondía esa deuda. `adoptarSaldoDelServer` ya pone 0 si quedó PAGADA.
                    remainingBalanceCents = if (continuaVentaPartida) serverRemainingBalanceCents?.coerceAtLeast(0) ?: 0 else 0,
                    orderId = createdOrderId,
                    premioConfirmadoCents = premioConfirmadoCents,
                )
            }
        }.copy(
            carritoGuardadoDelCobro = cart.carritoGuardadoId,
            identidadDeVenta = cart.identidadDeVenta,
            cobrosConTarjeta = cobrosConTarjetaAplicados.toList(),
            parteEnCola = (cola as? ColaDelCobro.Pagos)?.id,
            colaDelCobro = cola,
            saldoDelServidor = serverRemainingBalanceCents != null,
            cambiosDePrecio = cambiosDeEstaVenta,
            descuentoDeCuentaCongelado = cart.descuentoDeCuentaCongelado,
            comandaMandada = comandaMandada,
        )
    }

    /**
     * Entrega el resultado económico una sola vez, en cuanto el pago quedó confirmado.
     * La pantalla de recibo puede permanecer abierta para imprimir o enviar el comprobante,
     * pero cerrar esa pantalla ya no decide si el carrito sigue siendo cobrable.
     */
    fun consumeCompletion(): PaymentCompletion? {
        val estado = _state.value
        if (completionConsumed || estado !is PaymentFlowState.Success &&
            (estado as? LeyendoLaCuenta)?.paso != Paso.CONTINUAR) return null
        completionConsumed = true
        return buildCompletion()
    }

    fun buildPaymentContext(): PaymentContext {
        val cart = cartState ?: return PaymentContext(
            subtotalCents = currentBaseAmount(),
            tipCents = currentTipCents,
            totalCents = currentBaseAmount() + currentTipCents,
            rating = currentRating,
            splitType = _splitType.value,
        )

        val splitTypeValue = _splitType.value
        val baseAmount = currentBaseAmount()
        val visibleItems = visiblePaymentItems(cart)
        val segunElServidor = serverTotalOverrideCents?.let {
            com.avoqado.pos.printing.data.model.TotalesDelTicket.desdeLoCobrado(
                cobrado = baseAmount, propina = currentTipCents, subtotalBruto = brutoConElCambio(cart),
                cargo = 0, impuestoAgregado = cart.taxCents,
            )
        }

        return when (splitTypeValue) {
            // Con el total que dijo el servidor, la misma cuenta que el papel: lo cobrado manda y el descuento (un cupón) es lo que falta.
            "FULLPAYMENT" -> {
                // hz:2d85d6fc:D12: una cuenta se cobra con UN renglón por el saldo, ya sin su descuento: si los productos que se enseñan suman
                // más, esa diferencia es el descuento. Se suma arriba y se resta abajo: lo que se cobra no cambia.
                val yaRebajado = (cart.renglonesParaVer.sumOf { it.lineTotal } - cart.subtotalCents).coerceAtLeast(0)
                PaymentContext(
                    subtotalCents = (segunElServidor?.subtotal ?: cart.subtotalMostradoCents) + yaRebajado,
                    discountCents = (segunElServidor?.descuento ?: (cart.descuentosMostradosCents + premioEnLaCuenta(cart))) + yaRebajado,
                    taxCents = segunElServidor?.impuesto ?: cart.taxCents,
                    tipCents = currentTipCents,
                    totalCents = segunElServidor?.total ?: (cart.totalCents + cart.stampRewardCents - premioEnLaCuenta(cart) + currentTipCents),
                    rating = currentRating,
                    items = visibleItems,
                    splitType = splitTypeValue,
                )
            }
            // D8 (27-oct): renglones a su precio, la línea «Descuento» y lo cobrado cuadran (bruto − cobrado = descuento).
            "BYPRODUCT" -> {
                val bruto = maxOf(brutoDeLaSeleccion(cart), baseAmount)
                PaymentContext(
                    subtotalCents = bruto,
                    discountCents = bruto - baseAmount,
                    taxCents = 0,
                    tipCents = currentTipCents,
                    totalCents = baseAmount + currentTipCents,
                    rating = currentRating,
                    items = visibleItems,
                    splitType = splitTypeValue,
                )
            }
            else -> PaymentContext(
                subtotalCents = baseAmount,
                discountCents = 0,
                taxCents = 0,
                tipCents = currentTipCents,
                totalCents = baseAmount + currentTipCents,
                rating = currentRating,
                items = visibleItems,
                splitType = splitTypeValue,
            )
        }
    }

    private fun currentBaseAmount(): Int {
        // El total del server llega CON propina (se la mandamos al crear la
        // orden); la base es lo que queda al quitársela.
        if (mercanciaEnCeroPorCombo) return 0 // Codex r3 #1
        serverTotalOverrideCents?.let { return (it - currentTipCents).coerceAtLeast(0) }
        return splitBaseAmountOverride
            ?: estadoDeLaCuenta.value?.takeIf { it.admitePagoMixto }?.faltaCents
            ?: cartState?.totalCents ?: 0
    }

    /** Se cobra la cuenta ENTERA, sin dividir: sólo entonces se adopta el total del servidor. */
    private fun esPagoCompleto(): Boolean = _splitType.value == "FULLPAYMENT" && splitBaseAmountOverride == null

    // MARK: - Redondeo de efectivo (27-nov): la venta queda exacta; el ajuste es del cobro en efectivo

    /** El modo del negocio congelado al abrir ESTE cobro ([startPaymentFlow]); null = el SERVIDOR no lo mandó: no se redondea. */
    private var modoDeRedondeoDelCobro: ModoDeRedondeo? = null

    /** Lo lee sin poder tumbar el cobro: un ajuste ilegible es «sin redondeo», como un servidor viejo. */
    private fun leerModoDeRedondeo(): ModoDeRedondeo? = try {
        tpvSettingsRepository.cashRoundingMode.value
    } catch (e: Exception) {
        Log.w("💵", "No se pudo leer el redondeo de efectivo; se cobra exacto: ${e.message}")
        null
    }

    /**
     * r7 #9: ¿este cobro liquida lo que se debe? Sólo entonces el efectivo se redondea (un abono va exacto). Lo decide el VM, nunca la
     * pantalla: el pago completo, o una parte igual al saldo pendiente ANTES de este cobro (el que confirmó el SERVIDOR al abrir, D7, o
     * el del carrito, que tras otra parte ya es «Saldo pendiente»). Mismo $50.26: primer abono de $100.56 ⇒ no; lo que queda ⇒ sí.
     */
    fun liquidaLaCuenta(baseDeLaParteCents: Int): Boolean {
        val cuenta = estadoDeLaCuenta.value?.takeIf { it.esRepartible() }
        if (cuenta != null) return baseDeLaParteCents == cuenta.faltaCents
        return esPagoCompleto() || baseDeLaParteCents == (loQueFaltabaEnPantalla(createdOrderId) ?: cartState?.totalCents)
    }

    /**
     * Tarjeta de sellos fase 2 (hz:ca384958:D3): el `stampRewardCash` de una venta en efectivo con combo, o null sin combo. [totalCents]
     * ya trae la propina. [exacto] = «Ya pagó de otra forma» o un tipo del catálogo: va el total y `OFF`, como manda el SERVIDOR (S4).
     */
    private fun efectivoDelCombo(
        cart: CartState, recibidoCents: Int, totalCents: Int, propinaCents: Int, modo: ModoDeRedondeo?, exacto: Boolean,
    ): com.avoqado.pos.payment.data.EfectivoDelCombo? {
        if (cart.pendingStampReward?.takeIf { cart.premioAplica }?.partes.let { !com.avoqado.pos.loyalty.data.esCombo(it) }) return null
        return if (exacto) com.avoqado.pos.payment.data.EfectivoDelCombo(totalCents, propinaCents, ModoDeRedondeo.OFF.name)
        else com.avoqado.pos.payment.data.EfectivoDelCombo(recibidoCents, propinaCents, modo?.name ?: ModoDeRedondeo.OFF.name)
    }

    /** El modo que aplica a un cobro en efectivo de [baseCents], o null (no liquida, pedido de plataforma, máquina o sin modo). */
    private fun modoQueAplica(baseCents: Int): ModoDeRedondeo? = modoDeRedondeoDelCobro?.takeIf {
        it != ModoDeRedondeo.OFF && !origenDelCobro.esDePlataforma && !conMaquina() && liquidaLaCuenta(baseCents)
    }

    /**
     * Lo que se pide en efectivo por [totalCents] (con propina) y su ajuste `r`, para la pantalla de cobro (chips, F5, «Personalizado» y
     * la línea gris). `r = 0` si no liquida o no hay modo. No mira correcciones del SERVIDOR: ésas las decide [decidirTrasCorreccion].
     */
    fun efectivoACobrar(totalCents: Int): Pair<Int, Int> {
        val r = modoQueAplica(totalCents - currentTipCents)?.let { redondearEfectivo(totalCents, it) } ?: 0
        return (totalCents + r) to r
    }

    /** La línea gris de la fila «Efectivo» («Redondeo +$0.08 · al $0.50 más cercano»), o null sin ajuste. */
    fun lineaDeRedondeo(totalCents: Int): String? {
        val r = efectivoACobrar(totalCents).second
        val modo = modoDeRedondeoDelCobro
        return if (r == 0 || modo == null) null else textoDeRedondeo(r, modo)
    }

    /**
     * Fija el total que se va a cobrar cuando el server acaba de crear la orden
     * y devuelve ese total. Ver `totalACobrarCents` para el porqué y para las
     * cuatro condiciones que tiene que cumplir para adoptarse.
     */
    private fun adoptarTotalDelServer(
        orderRequest: CreateOrderRequest,
        response: CreateOrderResponse,
        estimadoLocal: Int,
    ): Int {
        // 🔴 Premio de cartilla: el carrito ya restó un ESTIMADO; aquí manda lo que el servidor
        // CONFIRMÓ. Va antes que la promoción porque el total del servidor tras el canje no es
        // de fiar todavía (pierde descuento de cuenta y propina). Ver `cobroConPremio`.
        val carrito = cartState
        cambioDeLosCombosCents = 0
        // Fase 2 (r8 #12, r9 #7, r12 #2): con un combo en el cuerpo manda el importe del SERVIDOR (`amountDueCents`, sin propina), también si
        // rechazó el combo (se cobra su saldo sin el premio y se enseña su motivo). La propina va aparte; el override la incluye y
        // `currentBaseAmount()` la resta, así «Reintentar» cobra lo mismo sobre la MISMA venta. Un premio de una parte sigue abajo.
        val premioDelServidor = response.data?.stampReward
        val debe = premioDelServidor?.amountDueCents?.takeIf { it >= 0 }
        if (debe != null && esPagoCompleto() && (comboEnviado != null || premioDelServidor.combo == true)) {
            if (carrito?.pendingStampRewardId != null) {
                _avisoDelPremio.value = cobroConPremio(estimadoLocal, carrito.stampRewardCents, premioDelServidor).aviso
            }
            premioConfirmadoCents = premioDelServidor.discountCents
            serverOrderTotalCents = debe + currentTipCents
            serverTotalOverrideCents = debe + currentTipCents
            cambioDeLosCombosCents = cambioDeLosCombos(response.data)
            return debe + currentTipCents
        }
        // El primer abono de una venta dividida no puede pasar de lo que la venta entera vale ya confirmada POR EL SERVIDOR (ronda 1, C2).
        // Ronda 2, D1: el saldo viene de su respuesta (cupón o promoción) o, ronda 3 E1, del total local ya calculado con el premio que ÉL confirmó.
        fun conTopeDelSaldo(parte: Int, saldoConfirmado: Int?): Int {
            if (esPagoCompleto() || saldoConfirmado == null || parte <= saldoConfirmado) return parte
            serverTotalOverrideCents = saldoConfirmado
            return saldoConfirmado
        }
        // 🔴 D7: el pedido llevaba el total que vio el cliente y el SERVIDOR lo registró (si no, era 409; r29 #1: un SERVIDOR anterior lo
        // ignora y sale como hoy): ese total se cobra. El premio confirmado es el del SERVIDOR; en el dividido, el tope de siempre.
        val totalRevisado = totalRevisadoPorElServidor(orderRequest, response)
        // v33 (r34 #3): un 201 de una venta que mandó su total sin la marca = el SERVIDOR dejó de revisar (volvió a una versión anterior):
        // la caja deja de mandar el precio de los extras desde la siguiente venta.
        if (totalRevisado == null && orderRequest.stampRewardExpectedTotal != null) com.avoqado.pos.pos.data.model.RevisionDelTotal.laHaceElServidor = false
        if (totalRevisado != null) {
            com.avoqado.pos.pos.data.model.RevisionDelTotal.laHaceElServidor = true
            premioConfirmadoCents = response.data?.stampReward?.discountCents ?: 0
            serverOrderTotalCents = totalRevisado + currentTipCents
            return if (esPagoCompleto()) estimadoLocal else conTopeDelSaldo(estimadoLocal, serverOrderTotalCents)
        }
        if (carrito?.pendingStampRewardId != null && carrito.premioAplica) {
            // hz:afea9bc6:D8 (Codex r2 #5): y lo que cambió un paquete que el SERVIDOR ya no respetó. Sale de sus renglones, que el premio no toca.
            val cambioDelPaquete = cambioDeLosCombos(response.data)
            val cobro = cobroConPremio(estimadoLocal + cambioDelPaquete, carrito.stampRewardCents, response.data?.stampReward)
            _avisoDelPremio.value = cobro.aviso
            val confirmado = response.data?.stampReward?.discountCents ?: 0
            premioConfirmadoCents = confirmado
            // Lo que vale la venta ENTERA (con propina, como el total del servidor): contra esto se mide el
            // resto de un pago dividido. `estimadoLocal` es sólo la parte que se cobra ahora.
            serverOrderTotalCents = (carrito.totalCents + cambioDelPaquete + carrito.stampRewardCents - confirmado + currentTipCents).coerceAtLeast(0)
            // En pago dividido la parte la eligió el cajero y se conserva, salvo que pase de lo que la venta entera vale CON EL PREMIO
            // CONFIRMADO por el servidor (`serverOrderTotalCents`, arriba): el primer abono no lo rechaza nadie (la terminal sólo compara
            // contra un abono previo) y la tarjeta cobraría de más. Ronda 3, E1: cobrar de menos una parte es aceptable —el resto sale del
            // saldo que devuelve el servidor—; cobrar de más no. Cubre la terminal y el efectivo (también el que se encola sin red).
            if (!esPagoCompleto()) return conTopeDelSaldo(estimadoLocal, serverOrderTotalCents)
            if (cobro.totalCents != estimadoLocal) {
                serverTotalOverrideCents = cobro.totalCents
                cambioDeLosCombosCents = cambioDelPaquete
                Log.d("🎁", "Premio confirmado: se cobra ${cobro.totalCents} (el carrito estimaba $estimadoLocal)")
            }
            return cobro.totalCents
        }
        // Ronda 1, C2: un premio que se quedó en el carrito SIN viajar (le falta su pieza) no decide el total: sólo su aviso, aparte
        // (si falta la pieza, dice cuál). El total sale de la orden, igual que con un cupón o una promoción, aquí abajo.
        if (carrito?.pendingStampRewardId != null) {
            val sinViajar = carrito.faltanteDelPremio?.let { StampRewardOnOrder(applied = false, reason = "$it.") }
            _avisoDelPremio.value = cobroConPremio(estimadoLocal, 0, sinViajar).aviso
            // Ronda 2, D6: 0 = «no se aplicó»; así el carrito suelta el premio pendiente tras un abono por producto, como antes.
            premioConfirmadoCents = 0
        }
        // D5: con cupón también manda el SERVIDOR: él lo revalida y calcula el monto.
        val laVentaLlevaPromocion = orderRequest.items.any { it.promotionRef != null } || orderRequest.couponCode != null
        // Se GUARDA aunque no se adopte. En pago dividido el importe de ESTA
        // parte lo eligió el cajero y no se toca, pero el RESTO tiene que salir
        // del total real o la suma de las partes no es lo que vale la venta.
        val saldoConfirmado = if (laVentaLlevaPromocion) response.data?.totalCents?.takeIf { it >= 0 } else null
        if (laVentaLlevaPromocion) {
            serverOrderTotalCents = saldoConfirmado
        }
        val total = totalACobrarCents(
            estimadoLocalCents = estimadoLocal,
            orden = response.data,
            esPagoCompleto = esPagoCompleto(),
            laVentaLlevaPromocion = laVentaLlevaPromocion,
        )
        if (total != estimadoLocal) {
            serverTotalOverrideCents = total
            cambioDeLosCombosCents = cambioDeLosCombos(response.data)
            Log.d("🎁", "Total del server $total ≠ estimado del carrito $estimadoLocal — se cobra el del server")
        }
        return conTopeDelSaldo(total, saldoConfirmado)
    }

    /**
     * La base del porcentaje de propina es el TOTAL de la cuenta, con el IVA que ya trae el precio (founder, 18-oct-2026,
     * tras comparar con el mercado: en México la propina se calcula sobre el total, y las terminales de cobro —Mercado
     * Pago, Netpay— sólo ven el total). El 18-sep se había decidido «sin IVA», pero esta función sólo resta el impuesto
     * cobrado APARTE (`cart.taxCents` = `orderTaxPercent`, que hoy nadie fija): con el precio con IVA incluido nunca lo
     * quitó. Se conserva esa resta para el impuesto aparte; no extraer el IVA incluido sin una decisión nueva.
     *
     * Antes esto lo decidia el ajuste `includeTaxInTipBase`, que se retiro por dos razones: era
     * una convencion fiscal de EE.UU. —alla el impuesto se suma aparte y el cliente lo ve; aca el
     * precio en pantalla ya lo incluye, y Fudo, el POS nativo de LatAm, ni siquiera ofrece esa
     * opcion— y se guardaba solo en la memoria del aparato, asi que dos cajas del mismo negocio
     * podian sugerir propinas distintas sin que el dashboard lo viera.
     *
     * 🔴 No volver a ramificar esto por un ajuste sin decidir antes DONDE vive: es dinero del
     * personal, y un ajuste por aparato no puede gobernarlo. Candado en `PaymentFlowViewModelTest`.
     */
    private fun computeTipPercentageBaseAmount(baseAmount: Int): Int {
        if (baseAmount <= 0) return 0
        val cart = cartState ?: return baseAmount
        val taxComponent = estimateTaxComponentForTipBase(cart, baseAmount)
        return (baseAmount - taxComponent).coerceAtLeast(0)
    }

    private fun estimateTaxComponentForTipBase(cart: CartState, baseAmount: Int): Int {
        if (cart.taxCents <= 0 || baseAmount <= 0) return 0
        return when (_splitType.value) {
            "FULLPAYMENT" -> {
                cart.taxCents.coerceAtMost(baseAmount)
            }
            "BYPRODUCT" -> {
                // BYPRODUCT split amount currently comes from selected item totals,
                // which are pre-tax values; avoid subtracting tax twice.
                0
            }
            else -> {
                val cartTotal = cart.totalCents
                if (cartTotal <= 0) return 0
                ((cart.taxCents.toLong() * baseAmount.toLong()) / cartTotal.toLong())
                    .toInt()
                    .coerceAtMost(baseAmount)
            }
        }
    }

    private fun hasProductItems(cart: CartState): Boolean {
        return cart.items.any { it.type is CartItemType.ProductItem }
    }

    /** D5 · B1: la mesa de este cobro va por la cola de mesas (lo prende B2b antes de abrir el cobro). En B1 siempre `false`. */
    fun cobroDeMesaSinRed(): Boolean = mesaDelCobro?.cobroSinRed == true

    /**
     * hz:14c40593:D4 (A12): por qué la mesa ABIERTA sin red no ofrece la terminal, aunque vuelva la red con el cobro abierto: a la terminal le
     * llegaría la llave de aquí y en el SERVIDOR esa orden no existe. Al volver a entrar ya trae su id; mientras siga sin red no, y dice lo de
     * siempre. null = [cobroDeMesaSinRed] ya lo dice.
     */
    fun motivoSinTarjeta(): String? = (if (sinRedEnElCobro.value) TARJETA_SIN_RED else TEXTO_ABIERTA_SIN_RED)
        .takeIf { vaPorLaColaDeMesas(mesaDelCobro?.orderId) && !cobroDeMesaSinRed() }

    /**
     * D15 (28-oct): venta rápida NUEVA (importe sin productos, sin orden creada todavía, sin mesa, sin dividir) que un descuento
     * deja en $0. No hay nada que mandarle a la terminal (el SERVIDOR rechaza un cobro de terminal ≤ 0): sólo efectivo de $0, sin
     * «Ya pagó de otra forma» ni «Dividir importe». Mira la BASE, no base + propina (Codex plan r1 #4). Con orden (un premio que la
     * deja en $0) la tarjeta sigue: ya cierra como efectivo de $0 en `processPaymentMethod`. Espejo de iOS
     * (`PaymentFlowViewModel.ventaRapidaEnCero`, mismo texto).
     *
     * D2: «sin orden» es la de ANTES de cobrar. Ese efectivo de $0 casi siempre va por `/fast`, pero con el cupón o el descuento del
     * cliente ([esVentaRapidaDividida]) crea su orden. Con el del cliente es una cortesía y, sin `orders:comp`, pide antes el PIN de un
     * gerente ([primeroElPinDeCortesia]); el cupón no (lo calcula el SERVIDOR).
     */
    fun ventaRapidaEnCero(): Boolean {
        val cart = cartState ?: return false
        return cart.items.isNotEmpty() && !hasProductItems(cart) && createdOrderId == null && mesaDelCobro == null &&
            esPagoCompleto() && currentBaseAmount() == 0
    }

    /**
     * 🔴 DINERO. ¿La venta de puros importes (sin productos) crea ORDEN en vez de ir por `/fast`? Es la regla con que se guarda su fila de
     * la cola ([OrderRepository.aceptaCrearOrden]), no una copia: hz:6944c202:D1, la copia no miraba el motivo y, al perderse la
     * respuesta, la cola creaba otra cuenta por lo ya cobrado. El nombre viene de su primer caso (cobrar EN PARTES).
     */
    private fun esVentaRapidaDividida(cart: CartState): Boolean = creaOrden(buildOrderRequest(cart))

    /** Con el pedido YA capturado de este cobro: el mismo objeto que decide su fila de la cola. */
    private fun creaOrden(pedido: CreateOrderRequest?): Boolean = pedido != null && OrderRepository.aceptaCrearOrden(pedido)

    /**
     * La venta de puros importes crea su orden por su descuento de cuenta: D6, el que autorizó un gerente (su PIN viaja), o f998c8, el que
     * lleva motivo. `/fast` no lleva ninguno de los dos. Sin «Crear órdenes» el SERVIDOR la rechazaría: sigue por `/fast`, en línea y en la
     * cola. Quien tiene «Aplicar descuentos», sin motivo, también (Codex D6 r4 #7), salvo que el descuento regale la venta entera
     * (hz:nube0000:nab999b1): por `/fast` ese regalo quedaba como un cobro de $0 sin descuento ni quién lo dio. Es sólo efectivo de $0
     * ([ventaRapidaEnCero]), así que la tarjeta no entra aquí. El referido no es un regalo del personal: `/fast` ya lleva su código (hz:f0195707:D2).
     *
     * Con TARJETA el motivo no la crea (hz:6944c202:D1, Codex r1 #1 y #2): la tarjeta no pasa por la cola, así que no hay regla que
     * igualar, y una cuenta creada antes de mandar el cobro a la terminal se queda abierta si se pierde su respuesta y la cajera cancela.
     */
    private fun descuentoDeCuentaCreaOrden(cart: CartState): Boolean =
        (cart.pinDeCuentaVigente || (cart.descuentoDeCuentaRegala && cart.referido == null) ||
            (cart.motivoDeCuentaQueViaja != null && selectedMethod != PaymentMethod.CARD)) &&
            rolesDeSaldo?.hasVenuePermission("orders:create") != false

    /** Esta apertura del cobro: una orden de vales armada sólo se reusa dentro de ella (regla 4, `AreaTicketSession.cobroQueLaArmo`). */
    private var cobroDeValesId: String = java.util.UUID.randomUUID().toString()

    /** Regla 9: el apartado de vales de ESTE cobro (se fija al abrir y al armar). */
    private var sesionDelCobro: String? = null

    /** 🔴 Codex r14 B2: la sesión de vales de ESTE cobro y su llave de materializar, fotografiadas antes de la primera espera. */
    private class ValesDelCobro(val checkout: AreaTicketCheckout, val llave: String, val cobroId: String,
        val ordenQueContinua: String?, val cobroQueLaArmo: String?)

    /**
     * 🔴 D53 (hz:e9ce0be7): lo que debía la orden de los vales cuando ESTE cobro (`cobroDeValesId`) la armó NUEVA, según el SERVIDOR.
     * Viaja como `expectedBalanceBeforeCents` en el envío a la terminal; si un abono entró en medio, el SERVIDOR no cobra (412).
     * Se fija una vez: un reintento del mismo cobro vuelve a materializar con la orden «que continúa» (se salta `tieneAbono()`), y
     * adoptar ese saldo nuevo dejaría pasar el abono. Una continuación (partes 2..N) no lo fija aquí: lo fija `startPaymentFlow` con su
     * «Saldo pendiente» (hz:bdd815fd:D4), y si el SERVIDOR ya dice otro saldo, la caja vuelve al carrito con él ([salirPorCuentaCambiada]).
     */
    private class SaldoAlArmar(val cobroId: String, val orderId: String, val cents: Int)
    private var saldoAlArmarLosVales: SaldoAlArmar? = null

    /** D53: el saldo fijado para la orden a la que va ESTE envío, o null (cualquier otro cobro: el cuerpo sale igual que siempre). */
    private fun saldoEsperadoDeLosVales(orderId: String?): Int? =
        saldoAlArmarLosVales?.takeIf { it.cobroId == cobroDeValesId && it.orderId == orderId }?.cents

    /**
     * La orden que armó ESTE intento y lo que debe según el SERVIDOR (sin propina; null si no consta).
     */
    private class OrdenDeLosVales(val id: String, val debeCents: Int?)

    /**
     * 🔴 DINERO (hz:afea9bc6:D2). El importe de este cobro salió del carrito; la cuenta de los vales, del SERVIDOR. Casi siempre es el mismo:
     * cambia si el dueño retiró el combo o cambió un precio que ya no se respeta. Como en Cobrar ([adoptarTotalDelServer]), el pago
     * completo cobra lo que debe la cuenta (si no, queda debiendo o se cobra de más), y una parte se queda como la eligió el cajero sin
     * pasar de eso. Lo que entró [porFuera] ya entró: se registra completo (Codex r1 #1). Con otra venta [enPantalla], lo que vio la cajera
     * con el cambio que ya dio, como en Cobrar: así cuadra el cajón (Codex r2 #1). [estimado] y lo que devuelve llevan la propina.
     */
    private fun importeDeLosVales(
        orden: OrdenDeLosVales, estimado: Int, propina: Int, pagoCompleto: Boolean, porFuera: Boolean, enPantalla: Boolean,
    ): Int {
        val debe = (orden.debeCents ?: return estimado) + propina
        if (!enPantalla) return estimado
        serverOrderTotalCents = debe
        if (porFuera || estimado == debe || (!pagoCompleto && estimado < debe)) return estimado
        serverTotalOverrideCents = debe
        Log.d("💰", "La cuenta de los vales debe $debe ≠ carrito $estimado — se cobra lo que debe")
        return debe
    }

    /**
     * Lo que se cobra de más o de menos que el carrito porque la cuenta salió por otro total: los vales o, en Cobrar, un combo que el dueño
     * retiró o cambió a media venta (hz:afea9bc6:D4). Va como un renglón «Cambio de precio» en el desglose, la pantalla del cliente y el
     * ticket: así sus renglones suman lo que se cobra (Codex r1 #3). Sin vales sale de los combos, no de restar totales: el premio y el
     * cupón que confirmó el servidor también lo mueven y ya tienen su descuento (Codex r4 #2).
     */
    private fun ajusteDePrecio(): Int {
        val cart = cartState?.takeIf { serverTotalOverrideCents != null && esPagoCompleto() } ?: return 0
        return saldoEsperadoDeLosVales(createdOrderId)?.let { it - cart.totalCents } ?: cambioDeLosCombosCents
    }

    /** Lo que cobró el servidor por cada combo, con sus extras, contra lo que enseñó el carrito. Un servidor que no los detalla: 0, como antes. */
    private fun cambioDeLosCombos(orden: OrderData?): Int = orden?.promotions.orEmpty().sumOf { combo ->
        val cobrados = orden?.items.orEmpty().filter { combo.id != null && it.orderPromotionId == combo.id }.mapNotNull { it.totalCents }
        val vistos = cartState?.items.orEmpty().filter { it.promotionInstanceId != null && it.promotionInstanceId == combo.instanceId }
        if (cobrados.isEmpty() || vistos.isEmpty()) 0 else cobrados.sum() - vistos.sumOf { it.lineBeforeDiscountCents }
    }

    /** Lo que suman los productos con el cambio de precio. Una venta ya cotizada (premio combo) trae ese cambio en su subtotal: no se suma dos veces. */
    private fun brutoConElCambio(cart: CartState): Int = cart.desgloseDelCombo?.subtotalCents ?: (cart.subtotalCents + ajusteDePrecio())

    /**
     * 🔴 DINERO (Codex r7 #1): si el cobro continúa una cuenta, sólo valen los vales con que ABRIÓ. Los que se terminan de restaurar después
     * (la app se reinició y «Pedidos» ganó) no pasaron por [detenerCobroDeLosVales]: armarlos aquí cancelaba la cuenta con el dinero ya
     * recibido. Esa cuenta se cobra por su orden, como desde cualquier otra caja.
     */
    private fun valesDelCobro(): ValesDelCobro? = areaTicketRepository.session.current()
        ?.takeIf { esCobroDeVales() && (createdOrderId == null || it.id == sesionDelCobro) }
        ?.let { ValesDelCobro(it, areaTicketRepository.session.materializeIdempotencyKey(), cobroDeValesId,
            createdOrderId, areaTicketRepository.session.cobroQueLaArmo) }

    private suspend fun materializeAreaTicketCheckout(
        cart: CartState,
        /**
         * 🔴 Codex r9 #5 (familia B): la venta de este cobro, fotografiada antes de la primera suspensión. Si otra venta empezó
         * mientras se materializaba, la orden, el folio y el error de los vales no se escriben en ella.
         */
        venta: Int,
        /** Codex r14 B2: se materializa ESTE checkout, nunca la sesión vigente al volver de esperar (puede ser la de otra venta). */
        vales: ValesDelCobro,
        venue: String,
    ): OrdenDeLosVales? /* la de ESTOS vales (null = no se cobra); corrección del agregado 4: la devuelve aunque ya haya otra venta */ {
        // La orden que este cobro continúa (ya se cobró una parte). Si es la MISMA que arman los vales, lo que falta lo dice el
        // servidor y el carrito ya no lleva todos los vales; si es otra, se compara como cualquier cobro (Codex r7).
        val ordenQueContinua = vales.ordenQueContinua
        // Cancelar conserva esta apertura; abrir otra la cambia: una respuesta de A nunca limpia ni pinta sobre B.
        val cobroCapturado = vales.cobroId
        val generacion = paymentGeneration
        return try {
            val checkout = areaTicketRepository.materialize(
                normalItems = sueltosDeLosVales(cart.items),
                customerName = null,
                note = cart.orderNote,
                cobroId = cobroCapturado,
                objetivo = vales.checkout,
                llave = vales.llave,
                negocio = venue.takeIf { it.isNotBlank() },
                cobroQueLaArmo = vales.cobroQueLaArmo,
                // Sin vales en el carrito (el «Saldo pendiente» de una venta con abono) no hay nada que comparar.
                enPantalla = renglonesDeValeEnPantalla(cart.items).ifEmpty { null },
            )
            if (!otraVenta(venta)) sesionDelCobro = checkout.id
            motivoParaNoCobrarLosVales(checkout, ordenQueContinua)?.let { motivo ->
                if (!otraVenta(venta) && generacion == paymentGeneration) {
                    _state.value = PaymentFlowState.Error(message = motivo, source = PaymentErrorSource.SERVER)
                }
                return null
            }
            val order = checkout.order
            if (order == null) {
                if (!otraVenta(venta) && generacion == paymentGeneration) {
                    _state.value = PaymentFlowState.Error(
                        message = "No se pudo materializar la orden de los vales.",
                        source = PaymentErrorSource.SERVER,
                    )
                }
                null
            } else if (order.id != ordenQueContinua && valesNoCoinciden(cart, checkout, venue)) {
                // No traen los mismos vales: no se cobra (la sesión sigue viva). Releer la sesión suspende: sólo la venta en pantalla sale.
                if (!otraVenta(venta) && generacion == paymentGeneration) {
                    volverALaCuentaConSusVales()
                }
                null
            } else {
                // La orden sólo es de la venta en pantalla si sigue siendo ésta; el cobro de ESTOS vales sigue con su orden igual.
                if (!otraVenta(venta)) {
                    // D53: sólo una orden NUEVA para este cobro (aquí ya consta que no traía abono) fija su saldo; un reintento lo conserva.
                    if (order.id != ordenQueContinua) {
                        saldoAlArmarLosVales = SaldoAlArmar(cobroCapturado, order.id, order.remainingBalance.moneyToCents())
                    }
                    createdOrderId = order.id
                    createdOrderNumber = order.orderNumber
                    lastAreaDeliveryCode = order.areaDeliveryCode
                }
                OrdenDeLosVales(order.id, if (order.id != ordenQueContinua) order.remainingBalance.moneyToCents() else saldoEsperadoDeLosVales(order.id))
            }
        } catch (error: Exception) {
            // Una sesión vencida no es un cobro fallido: no se cobró nada y los vales
            // siguen vivos. Tirar aquí la sesión muerta es lo que permite que el
            // siguiente escaneo abra una nueva; si la dejáramos, la caja se quedaría
            // pulsando Cobrar contra algo que el server ya no acepta.
            if (!otraVenta(venta) && generacion != paymentGeneration) {
                cancelarLoCreadoTrasCancelar(orderId = null)
                return null
            }
            val codigo = (error as? com.avoqado.pos.areatickets.data.AreaTicketException)?.code
            // hz:310453f8:D2: el SERVIDOR no armó la venta, sus vales ya son otros (un cambio se quedó sin respuesta). Con la sesión
            // releída el carrito los toma al volver; sin poder releerla se queda aquí y lo dice.
            val releida = codigo == VALES_CAMBIARON &&
                runCatching { areaTicketRepository.refresh(objetivo = vales.checkout, negocio = venue.takeIf { it.isNotBlank() }) }
                    .getOrNull() != null
            if (releida) {
                if (!otraVenta(venta) && generacion == paymentGeneration) volverALaCuentaConSusVales()
                return null
            }
            // STALE también puede ser una revisión vieja: se relee antes de olvidar un apartado con dinero.
            if (codigo == "CHECKOUT_SESSION_STALE" &&
                areaTicketRepository.session.current()?.id == vales.checkout.id
            ) {
                runCatching { areaTicketRepository.refresh(objetivo = vales.checkout, negocio = venue) }
                if (!otraVenta(venta) && generacion == paymentGeneration) runCatching { areaTicketRepository.restore() }
            }
            if (!otraVenta(venta) && generacion == paymentGeneration) {
                // hz:3d4be3d8:D3 y hz:afea9bc6:D2: sin «Reintentar», y al volver al carrito no se sueltan los vales: la venta no se armó.
                val rechazada = (error as? com.avoqado.pos.areatickets.data.AreaTicketException)?.ventaRechazada == true
                _state.value = PaymentFlowState.Error(
                    message = if (codigo == VALES_CAMBIARON) VALES_CAMBIARON_SIN_RELEER else error.message ?: "No se pudo preparar la venta de vales.",
                    source = if (rechazada) PaymentErrorSource.RECHAZADO else PaymentErrorSource.SERVER,
                    soloVolverAlCarrito = rechazada,
                )
            }
            null
        }
    }

    /** No se cobró nada y nada hay que cancelar: la sesión sigue viva con los vales del servidor, y el carrito los toma al volver. */
    private fun volverALaCuentaConSusVales() {
        paymentGeneration++
        isProcessingPayment = false
        _valesNoCoincidian.value = true
        salirDelFlujo()
    }

    /**
     * 🔴 DINERO. El importe de este cobro salió del carrito; la orden, de la sesión de vales del servidor. Si no traen los
     * mismos vales (una respuesta perdida al escanear, o la pantalla que se fue a media consulta), se cobraría otra cosa, y en
     * pago completo el resto ni se pediría (pendientes del 19-oct, Codex r5 y r6). iOS no lo necesita: allá el importe sale de
     * la orden materializada. Antes de detener se relee la sesión: la copia del aparato puede ser vieja, y con un abono ya
     * hecho la venta sigue por el saldo del servidor, como siempre (el carrito ya no lleva todos los vales).
     */
    private suspend fun valesNoCoinciden(cart: CartState, checkout: AreaTicketCheckout, venue: String): Boolean {
        if (cobraLosValesDeLaSesion(cart.items, checkout)) return false
        // Codex r14 B2: se relee ESE checkout, no la sesión vigente.
        val alDia = areaTicketRepository.refresh(objetivo = checkout, negocio = venue.takeIf { it.isNotBlank() }) ?: return true
        // Con un abono la venta sigue por el saldo del SERVIDOR sólo si el carrito ES ese saldo (no trae vales). Si trae vales, su
        // importe salió de ellos: un abono que apareció entre armar la venta y releerla (lo registró otro) detiene el cobro, y al
        // volver a cobrar sale «cobra su saldo pendiente» (Codex r1 #3 y r4 #1, hz:nube0000:nabcea1a).
        if ((alDia.order?.paidAmount?.moneyToCents() ?: 0) > 0) return cart.items.any { it.areaTicketLineId != null }
        return !cobraLosValesDeLaSesion(cart.items, alDia)
    }

    /**
     * Regla 9 (Codex r6 #5): termina el apartado de ESTE cobro, nunca el vigente (si un latido ya cerró este y el cajero abrió
     * otra venta antes de que llegara la respuesta del pago, borraba la otra). Un pago completo con saldo según el servidor
     * no se da por terminado: se relee y la venta sigue en el aviso «Cobrar saldo».
     */
    private fun finishAreaTicketPayment() {
        val id = sesionDelCobro ?: return
        if (_splitType.value == "FULLPAYMENT" && (serverRemainingBalanceCents ?: 0) <= 0) {
            areaTicketRepository.session.clearIf(id)
        } else {
            // Quedó saldo: la copia del apartado lo sabe desde AQUÍ, aunque el carrito ya sea otra venta (la pantalla no lo
            // marca entonces) y aunque falle la relectura: así el aviso «Cobrar saldo» sale con el saldo real (Codex r7 #1).
            val saldo = serverRemainingBalanceCents
            val orden = areaTicketRepository.session.current()?.takeIf { it.id == id }?.order?.id
            if (orden != null && saldo != null && saldo > 0) areaTicketRepository.session.marcarConAbono(orden, saldo)
            viewModelScope.launch {
                if (areaTicketRepository.session.current()?.id != id) return@launch
                runCatching { areaTicketRepository.refresh() }
                    .onFailure { Log.e("🎟️", "No se pudo refrescar el saldo de la sesión: ${it.message}") }
            }
        }
    }

    private fun visiblePaymentItems(cart: CartState): List<PaymentItem> {
        // D4: un pedido en línea se cobra con un renglón por el saldo, pero la cajera ve sus productos (cuadran con el saldo).
        if (_splitType.value == "FULLPAYMENT" && cart.renglonesParaVer.isNotEmpty()) return cart.renglonesParaVer
        val sourceItems = when (_splitType.value) {
            "BYPRODUCT" -> {
                val selected = cart.items.filter { splitSelectedItemIds.contains(it.id) }
                if (selected.isEmpty()) cart.items else selected
            }
            else -> cart.items
        }

        return sourceItems.map { item ->
            val modifierNames = item.selectedModifiers.map { it.modifierName }
            PaymentItem(
                name = item.name,
                quantity = item.quantity,
                unitPrice = item.effectiveUnitPrice + item.selectedModifiers.sumOf { it.priceInCents },
                // BRUTO, igual que en el ticket: esta lista se pinta JUNTO al
                // desglose (Subtotal / Descuento) en la pantalla de cobro. Con la
                // línea rebajada, los renglones sumaban menos que el subtotal y
                // parecía que el descuento se aplicaba dos veces.
                lineTotal = item.grossPrice,
                modifiers = modifierNames,
                note = item.itemNote,
                isCortesia = item.isCortesia,
                weightSummary = item.weightSummary,
                combo = item.promotionInstanceId?.let { com.avoqado.pos.printing.data.model.ComboPrintLines.Tag(it, item.promotionName ?: "Combo") },
            )
        } + listOfNotNull(ajusteDePrecio().takeIf { it != 0 }?.let { PaymentItem(CAMBIO_DE_PRECIO, 0, it, it) })
    }

    /** D4: lo elegido más todas las piezas de sus combos (`promotionInstanceId`): un combo se paga completo o no se paga. */
    private fun conCombosCompletos(items: List<CartItem>, elegidos: Set<String>): Set<String> {
        if (elegidos.isEmpty()) return elegidos
        val combos = items.filter { it.id in elegidos }.mapNotNull { it.promotionInstanceId }.toSet()
        if (combos.isEmpty()) return elegidos
        return elegidos + items.filter { it.promotionInstanceId in combos }.map { it.id }
    }

    /**
     * D10: lo que vale cada renglón para repartir: su neto (precio − su descuento propio) y, si es el producto gratis del
     * premio (el más caro, como el SERVIDOR), menos el premio entero — el SERVIDOR lo pone sólo en ese renglón.
     */
    private fun pesosPorRenglon(cart: CartState): Map<String, Long> {
        val premioDirigido = cart.pendingStampReward?.takeIf { cart.premioAplica && it.tipo?.uppercase() == "FREE_PRODUCT" }
            ?.let { cart.stampRewardCents } ?: 0
        val premiado = if (premioDirigido > 0) com.avoqado.pos.loyalty.data.renglonDelProductoGratis(cart.items)?.first else null
        return cart.items.associate { it.id to (it.totalPrice - if (it.id == premiado) premioDirigido else 0).coerceAtLeast(0).toLong() }
    }

    private fun parteDeLaSeleccion(cart: CartState): com.avoqado.pos.payment.domain.ParteProporcional {
        val pesos = pesosPorRenglon(cart)
        return com.avoqado.pos.payment.domain.parteProporcional(
            pesosElegidos = pesos.filterKeys { it in splitSelectedItemIds }.values.sum(),
            pesosRestantes = pesos.values.sum(),
            saldoCents = cart.totalCents,
        )
    }

    /** D8: el precio de lista (sin ningún descuento) de lo elegido en una parte «por producto». */
    private fun brutoDeLaSeleccion(cart: CartState): Int =
        cart.items.filter { splitSelectedItemIds.contains(it.id) }.sumOf { it.grossPrice }

    private fun resolveSplitBaseAmount(cart: CartState): Int? {
        return when (_splitType.value) {
            // D10 (27-oct, founder «A»): su parte proporcional del saldo, no el precio de lista de sus renglones.
            "BYPRODUCT" -> parteDeLaSeleccion(cart).cents
            "EQUALPARTS" -> {
                val parts = (splitNumberOfParts ?: 1).coerceAtLeast(1)
                (cart.totalCents + parts - 1) / parts
            }
            "CUSTOMAMOUNT" -> {
                (splitCustomAmountCents ?: cart.totalCents).coerceIn(0, cart.totalCents)
            }
            else -> null
        }
    }

    // MARK: - Sellos tardíos: el colector de «Cobro exitoso» (va AL FINAL a propósito)

    /**
     * Sellos tardíos: al llegar a «Cobro exitoso» con el cliente que venía del CARRITO se pregunta si la venta sumó
     * sello. Un solo punto de entrada para los ~10 caminos que terminan en Success.
     * 🔴 Este `init` va DESPUÉS de todas las propiedades de la clase (revisión final, Minor #4): Kotlin inicializa en el
     * orden en que se declara y `viewModelScope` colecta de inmediato (`Main.immediate`); [alLlegarAExito] lee
     * propiedades que antes se declaraban más abajo (`_splitType`, vía `buildCompletion()`). No lo subas.
     */
    init {
        viewModelScope.launch {
            _state.collect { estado -> if (estado is PaymentFlowState.Success) alLlegarAExito(estado) }
        }
    }

    companion object {
        /** hz:e0b12f00:D2: el permiso de cortesía, el mismo que pide el SERVIDOR (`orders:comp`). */
        private const val PERMISO_DE_CORTESIA = "orders:comp"
        /** D4: el que aprueba un % o fijo con «Requiere aprobación» («Aplicar descuentos en TPV»). */
        private const val PERMISO_DE_APROBACION = "tpv-orders:discount"

        /** hz:539f3754:D1: la reserva ya dice otras personas y el carrito no se ajustó. No es «se cobra en otra cuenta». */
        private const val LA_CITA_CAMBIO_DE_PERSONAS = "RESERVATION_PARTY_SIZE_CHANGED"

        /** hz:62375354:D2: los «no» del SERVIDOR que dicen que la cita se cobra en otra cuenta o que falta marcar su llegada. */
        private val CODIGOS_DE_CITA_YA_COBRADA =
            setOf(
                "RESERVATION_ORDER_EXISTS",
                "RESERVATION_ORDER_MERGED",
                "RESERVATION_PREPAYMENT_NEEDS_CHECK_IN",
                "DEPOSIT_ALREADY_SETTLED", // hz:0e9fdf20:D1: ya dijeron que su cita se cobró en la caja
                LA_CITA_CAMBIO_DE_PERSONAS,
            )
        /** hz:0fd37c8c:D1: el «no» dice que la cita se cobra en otra cuenta (no sólo que cambió de personas). También para «Pagar después». */
        internal fun seCobraEnOtraCuenta(codigo: String?): Boolean = codigo != LA_CITA_CAMBIO_DE_PERSONAS && codigo in CODIGOS_DE_CITA_YA_COBRADA

        /** Rechazo que dice algo de la cita (otra cuenta o cambio de personas). Otro rechazo (catálogo, precios) no dice nada de ella. */
        internal fun esRechazoDeLaCita(codigo: String?): Boolean = codigo in CODIGOS_DE_CITA_YA_COBRADA
        private const val NO_QUEDO_REGISTRADO = "Si ya recibiste el dinero, no quedó registrado."

        /** Encargo 1afe04: el nombre del ajuste en el teclado del encargado («Descuento: Ajuste de precio»). */
        private const val AJUSTE_DE_PRECIO = "Ajuste de precio"

        /** D15: por qué una venta en $0 es sólo efectivo. Mismo texto que iOS (`PaymentFlowViewModel.TEXTO_VENTA_EN_CERO`). */
        const val TEXTO_VENTA_EN_CERO = "Venta en \$0: no hay nada que cobrar con tarjeta."
        /** D5 · B1: por qué la mesa cobrada por la cola de mesas es sólo efectivo (la prende B2b). */
        const val TEXTO_MESA_SIN_RED = "Sin internet: se cobra con lo que sabe este aparato y se sube solo. Sólo efectivo."
        const val TEXTO_ABIERTA_SIN_RED = "La cuenta se abrió sin internet. Para cobrar con tarjeta, sal del cobro y vuelve a entrar."

        /** Sobrevive a la muerte del proceso junto con el resto del SavedStateHandle. */
        private const val KEY_UNDETERMINED_REQUEST = "undeterminedChargeRequestId"

        /** El 400 del SERVIDOR a un cobro nuevo en vivo sobre una cuenta cancelada (regla del founder del 3-oct; A3). */
        private const val CODIGO_CUENTA_CANCELADA = "ORDER_CANCELLED_NO_NEW_CHARGE"
        /** Codex D3 #1: el intento de la mesa quedó sin su fila tras un rechazo (la app murió entre las dos escrituras). */
        private const val PAGO_ANTERIOR_NO_REGISTRADO = "El pago anterior no se registró. Revisa la cuenta antes de cobrar."

        /**
         * Codex D3 #3: el SERVIDOR no registró este cobro porque otra caja ya liquidó la cuenta («Order is already paid», 400 sin código,
         * D59) o la cambió (409 `ORDER_BALANCE_CHANGED`, D3). En los dos hay que releer la mesa.
         */
        private fun otraCajaMovioLaCuenta(error: OrderRepository.ServerException): Boolean =
            error.codigo == CardChargeDecision.CODIGO_CUENTA_CAMBIO ||
                (error.code == 400 && error.message.equals("Order is already paid", ignoreCase = true))

        /** D1: los `splitType` de la parte elegida al dividir; su cobro manda la copia del papel ([papelDeLaParte]). */
        private val PARTES_DE_UNA_VENTA_DIVIDIDA = setOf("BYPRODUCT", "EQUALPARTS", "CUSTOMAMOUNT")
        /** hz:0e17ea18:D2: lo que otro registró de la cuenta desde que este mesero preparó sus pagos. */
        internal fun textoDePagosDeOtros(cents: Int): String =
            "Mientras tanto se cobraron ${formatMoneyFromCents(cents)} de esta cuenta. Revisa que no sea uno de estos pagos."
        internal const val PAGO_MIXTO_SIN_CONEXION = "Sin conexión: cobra el total con una sola forma de pago"
        internal const val PAGO_LISTO_SIN_CONEXION = "Sin conexión: toca «Finalizar cobro» y se guarda en este aparato."
        internal const val ABONO_SIN_CONEXION = "Se perdió la conexión. El abono no se registró."

        /** Sellos tardíos: si la lealtad de la venta aún se procesa (PENDING), se vuelve a preguntar UNA vez, a los 2 s. */
        internal const val REINTENTO_DEL_SELLO_MS = 2_000L

        /**
         * Encabezado de la pantalla de un cobro sin confirmar de OTRA venta, la que abre «Revisar» desde el aviso (25-sep:
         * ese cobro ya no frena la tarjeta). «Otra venta», el mismo vocabulario que el aviso que lleva hasta ahí.
         */
        private const val PREVIOUS_CHARGE_PREFIX = "Quedó un cobro sin confirmar de otra venta."

        /**
         * Encabezado de la misma pantalla cuando el cobro es de ESTA orden pero no se adoptó (otra parte de una cuenta
         * dividida, o sin importe registrado). Decir «de otra venta» ahí sería falso.
         */
        private const val SAME_SALE_CHARGE_PREFIX = "Quedó un cobro sin confirmar de esta venta."

        /** D10: en «Seleccionar terminal», al regresar de revisar un cobro que no pasó. */
        private const val OTRO_COBRO_NO_SE_REALIZO = "El otro cobro no se realizó. Ya puedes cobrar esta venta."

        /**
         * El texto de una revisión se COMPONE del encabezado y del mensaje del momento: antes era una copia literal
         * y, al anteponerse a un desenlace que ya traía esa misma instrucción, el cajero la leía dos veces seguidas.
         */
        private fun conEncabezado(encabezado: String?, mensaje: String): String =
            encabezado?.let { "$it $mensaje" } ?: mensaje

        /**
         * C1 (spec §Sin red; fix rounds 2 y 3, controlador 22-oct): una revisión o una declaración que no se pudo hacer sin
         * red. «Puedes cobrar en efectivo» sólo es verdad si la duda es AJENA a la venta que el cajero quiere cobrar ahora
         * («Revisar ese cobro» con TERMINAL). En cualquier otra —su cobro propio, uno de su orden que no adoptó, «Revisar
         * ese cobro» con `ORDER`, o «Revisar» desde el aviso, cuya venta puede seguir abierta— no se invita al efectivo
         * (D10, sin decidir).
         */
        private fun textoSinRed(ajenaAEstaVenta: Boolean): String =
            if (ajenaAEstaVenta) CancelacionDeCobro.SIN_CONEXION_REVISION else CancelacionDeCobro.SIN_CONEXION_REVISION_ESTA_VENTA

        /**
         * C4: lo que recibe el teclado del PIN cuando la pantalla ya lo cerró. `Granted` es lo único con lo que
         * `ManagerOverrideSheet` borra el PIN tecleado; aquí no hay token: el PIN fue en el cuerpo de la declaración.
         */
        private val TECLADO_CERRADO = OverrideResult.Granted(token = "", authorizedByName = "")

        /** El aviso de un cobro de otra venta se calla a los 10 min desde el cobro: una duda y, desde el 26-sep, un «SÍ pasó». */
        const val VENTANA_AVISO_MS = 10L * 60 * 1000

        const val TARJETA_SIN_RED =
            "Sin conexión: el cobro con tarjeta necesita internet. Cobra en efectivo o espera a que vuelva la red."

        private const val SI_ES_ESTA_VENTA = "Si es esta misma venta, no la cobres otra vez."

        /**
         * «Quedó un cobro de $X sin confirmar hace N min en otra venta. Si es esta misma venta, no la cobres otra vez.»
         * iOS usa el MISMO texto. Sin importe o sin antigüedad conocidos no se inventa ninguno: nunca «$0.00».
         * [deEstaVenta] (hz:15ec4b14:D11): el carrito es el mismo; se dice qué revisar.
         */
        fun textoCobroSinConfirmar(totalCentavos: Long?, desdeMillis: Long?, ahoraMillis: Long, deEstaVenta: Boolean = false): String {
            val cobro = importe(totalCentavos)?.let { "un cobro de $it" } ?: "un cobro"
            val hace = desdeMillis?.let { " ${antiguedad(ahoraMillis - it)}" }.orEmpty()
            if (deEstaVenta) return "Quedó $cobro de esta venta sin confirmar$hace. Si la terminal dice que se aprobó, no la cobres otra vez."
            return "Quedó $cobro sin confirmar$hace en otra venta. $SI_ES_ESTA_VENTA"
        }

        /** «El cobro de $X de otra venta SÍ pasó. Si es esta misma venta, no la cobres otra vez.» — mismo texto en iOS. */
        fun textoCobroQueSiPaso(totalCentavos: Long?, deEstaVenta: Boolean = false): String {
            val cobro = importe(totalCentavos)?.let { "El cobro de $it" } ?: "El cobro"
            if (deEstaVenta) return "$cobro de esta venta SÍ pasó. No la cobres otra vez."
            return "$cobro de otra venta SÍ pasó. $SI_ES_ESTA_VENTA"
        }

        /** Un importe que no consta —o un cero, que un cobro con tarjeta no puede tener— no se imprime. */
        private fun importe(centavos: Long?): String? = centavos?.takeIf { it > 0 }?.let { formatMoney(it / 100.0) }

        /** Como en la TPV: «hace unos segundos» (< 1 min), «hace N min» (< 60) y «hace N h». Nunca negativa. */
        private fun antiguedad(millis: Long): String {
            val minutos = millis.coerceAtLeast(0) / 60_000
            return when {
                minutos < 1 -> "hace unos segundos"
                minutos < 60 -> "hace $minutos min"
                else -> "hace ${minutos / 60} h"
            }
        }
    }
}

internal const val SIN_TERMINALES_CONECTADAS = "No hay terminales conectadas"

/** D68 #12: «No hay terminales conectadas» (en gris) sólo si la sonda lo supo y el aparato SIGUE con red. PURA. */
internal fun terminalesNoConectadasCon(
    disponibilidad: PaymentFlowViewModel.TerminalAvailability,
    enLinea: Boolean,
): Boolean = disponibilidad == PaymentFlowViewModel.TerminalAvailability.NONE && enLinea
