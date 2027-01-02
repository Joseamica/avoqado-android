package com.avoqado.pos.tables.presentation

import com.avoqado.pos.tables.data.categoriaDelCatalogo
import com.avoqado.pos.pos.domain.etiquetaEnCocina
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.cashdrawer.data.codigoDeNegocio
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.CargaDeFondo
import com.avoqado.pos.core.data.network.SesionCambiada
import com.avoqado.pos.core.data.network.sinConfirmarTrasAutorizar
import com.avoqado.pos.core.data.sync.AlPedirLaCuenta
import com.avoqado.pos.core.data.sync.TipoElegido
import com.avoqado.pos.core.data.sync.TipoVisto
import com.avoqado.pos.core.data.sync.tipoDelPedido
import com.avoqado.pos.core.data.local.database.AvoqadoDatabase
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.core.domain.PinAtado
import com.avoqado.pos.core.domain.pinAtado
import com.avoqado.pos.core.domain.printing.CAMBIO_LA_NOTA
import com.avoqado.pos.core.domain.printing.LetreroDeCocina
import com.avoqado.pos.core.domain.printing.NOTA_SIN_CONFIRMAR
import com.avoqado.pos.core.domain.printing.RENGLON_DE_NOTA
import com.avoqado.pos.core.domain.printing.lineasDeNota
import com.avoqado.pos.core.domain.printing.notaParaCocina
import com.avoqado.pos.core.domain.printing.textoDeNotaCambiada
import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea
import com.avoqado.pos.payment.data.EfectivoDelPedido
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.presentation.PaymentCompletion
import com.avoqado.pos.payment.presentation.SplitConfig
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CambioDePrecio
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.checkout.CapturaDePeso
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.data.model.avisoDeCambioDePrecio
import com.avoqado.pos.pos.domain.PonAutomaticos
import com.avoqado.pos.pos.domain.mas
import com.avoqado.pos.pos.domain.seJuntaCon
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.printing.data.model.ComboPrintLines
import com.avoqado.pos.printing.data.model.ReceiptItem
import com.avoqado.pos.printing.presentation.hayEnQueSacarRespaldo
import com.avoqado.pos.printing.routing.KitchenDeliveryPolicy
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.PrintRoutingMapper
import com.avoqado.pos.printing.routing.RoutableItem
import com.avoqado.pos.tables.data.AddOrderItemRequest
import com.avoqado.pos.tables.data.GrupoDecidido
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.RondaConLlave
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.gesto
import com.avoqado.pos.tables.domain.LlavesDeMesa
import com.avoqado.pos.tables.domain.TextosDeMesaConPin
import com.avoqado.pos.tables.domain.etiqueta
import com.avoqado.pos.tables.domain.soloLaCuenta
import com.avoqado.pos.tables.data.paraLaCuenta
import com.avoqado.pos.tables.domain.etiquetaDeMesa
import com.avoqado.pos.tables.domain.parteDe
import com.avoqado.pos.tables.domain.sinAjustes
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import kotlin.math.round

/**
 * TABLE_SERVICE (PRO) — state for the dedicated table screen (TableOrderScreen).
 *
 * Square's check model, two halves:
 * - SENT (server truth): the open order fetched via getOrderDetail — items
 *   grouped by course with their send time (createdAt == fire moment).
 * - PENDING (local only): lines picked from the grid, each tagged with the
 *   course selected at add time. They only exist on the server after "Enviar".
 *
 * The quick-sale register knows nothing about any of this — table ordering
 * lives here; paying still rides the proven PAYING seam through the register.
 */
/**
 * Qué se cobra: lo que el server ya conoce MÁS lo que salió por el outbox sin red.
 * `sessionTotalCents` es sólo el último recurso — vale 0 en las mesas provisionales,
 * y confiar en él dejaba el botón "Pagar" muerto sin internet (bug 2026-07-27).
 */
internal fun payableCents(fromCheckCents: Int, queuedCents: Int, sessionTotalCents: Int): Int =
    (fromCheckCents + queuedCents).takeIf { it > 0 } ?: sessionTotalCents


/** Renglones de la precuenta, igual desde la cuenta y desde el plano. Lleva la nota del artículo como el ticket del cobro:
 *  en la D3 (19-oct) la precuenta salía sin «Nota: sin aceite» porque los dos caminos la olvidaban. */
internal fun renglonesDePreCuenta(items: List<OrderDetailItem>): List<ReceiptItem> = items.map {
    fun cents(v: Double) = round(v * 100).toInt()
    ReceiptItem(
        name = it.productName ?: "Producto",
        quantity = it.quantity,
        unitPrice = cents(it.unitPrice),
        totalPrice = cents(it.total),
        modifiers = it.modifiers.map { modifier -> modifier.name }.ifEmpty { null },
        note = it.notes?.takeIf { nota -> nota.isNotBlank() },
        // I4 (revisión de conjunto): sin esto, un artículo de cortesía imprimía su precio en la precuenta de Android
        // mientras iOS ya imprimía «CORTESÍA» para la MISMA cuenta.
        isCortesia = it.isCortesia,
        // hz:ea7cb746:D2: lo vendido por peso dice sus kilos, como en el ticket del mostrador (`CartItem.weightSummary`).
        weightSummary = it.weightQuantity?.let { kg -> com.avoqado.pos.pos.data.model.resumenDelPeso(kg, it.unitPrice) },
    )
}

/** El combo de cada renglón de la cuenta, en su mismo orden; null = producto suelto, o un combo que la cuenta no nombra. */
internal fun combosDeLosRenglones(items: List<OrderDetailItem>, combos: List<com.avoqado.pos.payment.data.model.OrderPromotionData>): List<ComboPrintLines.Tag?> {
    val nombres = combos.mapNotNull { p -> p.id?.let { it to (p.name?.takeIf(String::isNotBlank) ?: "Combo") } }.toMap()
    return items.map { i -> i.orderPromotionId?.let { id -> nombres[id]?.let { ComboPrintLines.Tag(id, it) } } }
}

/** hz:eee2741e:D2: esos renglones en el PAPEL, con cada combo como en el ticket del cobro: su nombre y su precio, y sus piezas sin precio. */
internal fun renglonesDelPapel(cuenta: OrderDetail): List<ReceiptItem> =
    ComboPrintLines.receipt(combosDeLosRenglones(cuenta.items, cuenta.promotions).zip(renglonesDePreCuenta(cuenta.items)))

/** Cuenta de esta orden, sin escrituras en vuelo ni trabajo local por resolver. */
internal fun motivoParaNoImprimirPreCuenta(hayImpresora: Boolean, cheque: OrderDetail?, orderId: String,
    chequeAlDia: Boolean, enVuelo: Boolean, trabajo: TrabajoSinResolver?): String? = when {
    !hayImpresora -> "No hay impresora de tickets en esta caja. Agrégala en Más › Impresoras y cajón."
    cheque == null || cheque.id != orderId -> PRE_CUENTA_SIN_LEER
    trabajo == null -> "No se pudo revisar si esta mesa tiene cambios sin sincronizar. Intenta de nuevo."
    trabajo.intents > 0 -> avisoDePreCuentaConCambios(trabajo)
    enVuelo -> "La cuenta se está actualizando. Intenta en un momento."
    !chequeAlDia -> "La cuenta no se pudo actualizar: la precuenta sale cuando vuelva la conexión."
    cheque.status in setOf("CANCELLED", "COMPLETED", "DELETED") -> "Esta cuenta ya está finalizada. No se imprime la precuenta."
    cheque.preBillBalance == null && cheque.payments.any { it.status == "COMPLETED" } ->
        "Esta cuenta tiene abonos y no se pudo revisar el saldo del servidor. Conéctate y reabre la cuenta antes de imprimir la precuenta."
    else -> null
}

/**
 * El saldo de una cuenta leída del servidor: el `preBillBalance`; sin él, la suma a mano, que con abonos se equivoca (resta la
 * propina, cuenta devoluciones) y por eso sale sin confirmar: la pantalla dice «Saldo por confirmar» (Codex r1). La cuenta
 * ([TableOrderViewModel.saldoDeMesa]) y la hoja del plano (D25, `TablesViewModel.leerSaldoDeLaHoja`) lo leen de aquí. PURA.
 */
internal fun saldoDelCheque(check: OrderDetail): TableOrderViewModel.SaldoDeMesa =
    check.preBillBalance?.let { TableOrderViewModel.SaldoDeMesa(it.orderTotalCents, it.totalPaidCents, it.remainingBalanceCents) } ?: run {
        val paid = check.payments.filter { it.status == "COMPLETED" }.sumOf { it.amount + it.tipAmount }
        TableOrderViewModel.SaldoDeMesa(round(check.total * 100).toInt(), round(paid * 100).toInt(), round((check.total - paid) * 100).toInt(),
            confirmado = !check.importePorConfirmar && check.payments.none { it.status == "COMPLETED" })
    }

/**
 * D8 (hz:3642d917:D8): «Pagar» de una mesa sin el saldo confirmado. UN solo texto, cierto pase lo que pase (sin WiFi, servidor mudo,
 * error del servidor, lectura todavía en vuelo): dice qué revisar y qué hacer, sin afirmar la causa ni prometer el cobro. Lo que se
 * descartó, para que nadie lo vuelva a poner (Codex r1–r4):
 *  - «Sin conexión»: obligaba a recordar cómo falló la última lectura, y ese recuerdo se quedaba viejo.
 *  - «cóbrala en la terminal»: con un abono guardado en ESTE aparato y sin subir, la terminal cobraría la cuenta completa.
 *  - «se cobra en cuanto se confirme»: al confirmarse hay que tocar «Pagar» otra vez, y otra caja pudo haberla cobrado.
 *  - quitar el aviso al leer la cuenta: con un abono todavía sin subir dejaba la pantalla callada con un saldo que no lo incluye.
 *  - nombrar el botón («toca «Pagar»»): el mismo aviso sale al dividir «En partes iguales», que también pasa por `preparePagar`.
 */
internal const val MESA_SALDO_SIN_CONFIRMAR =
    "No se pudo confirmar el saldo de esta cuenta con el servidor. Revisa que haya internet y vuelve a intentarlo."

internal fun motivoParaNoCobrarLaMesa(provisional: Boolean, cheque: OrderDetail?, orderId: String,
    chequeAlDia: Boolean, enVuelo: Boolean, vioCambios: Boolean, trabajo: TrabajoSinResolver?, enLinea: Boolean = true): String? = when {
    trabajo == null -> "No se pudo revisar si esta mesa tiene cambios sin sincronizar. Intenta de nuevo."
    // También la provisional espera una mutación en vuelo: el ajuste aún podría no estar persistido en el outbox.
    enVuelo -> "La cuenta se está actualizando. Intenta en un momento."
    trabajo.rechazados > 0 -> motivoDeRechazo(trabajo.cobroRechazado)
    // hz:14c40593:D4 y hz:28d26371:D2: separar, deshacer y un cobro por servicio no la detienen aquí: `saldoDeMesaProvisional` ya dijo cuánto debe, y es más estricto.
    provisional -> if (trabajo.tipos.all { it in setOf("OPEN_TABLE", "ADD_ITEMS", "PAY_CASH", "SPLIT_ORDER", "MERGE_ORDERS", "APPLY_SERVICE_CHARGE") }) null else CAMBIOS_SIN_SINCRONIZAR
    // hz:0dc01bdd:D1: sin internet, lo que sólo cambia el tipo ([TrabajoSinResolver.tipos] no lo trae) no mueve lo que se debe ni detiene el efectivo.
    trabajo.intents > 0 && (enLinea || trabajo.tipos.isNotEmpty()) -> CAMBIOS_SIN_SINCRONIZAR
    // D59: el SERVIDOR ya la marcó pagada (la cobraron en la terminal con esta pantalla abierta): «Pagar $0.00» no se ofrece.
    cheque?.id == orderId && cheque.paymentStatus.equals("PAID", ignoreCase = true) -> MESA_YA_PAGADA
    // Sin lectura fresca del servidor no se sabe si cambió: se dice lo cierto (no se pudo confirmar), no «cambió».
    !chequeAlDia && (cheque?.id == orderId || vioCambios) -> MESA_SALDO_SIN_CONFIRMAR
    else -> null
}

/**
 * D45 (12-nov): con la cuenta al día, «Pagar» de una mesa del SERVIDOR leía sólo el cheque y la cola de MESAS. Un abono que ESTE aparato
 * guardó en la cola de COBROS (su POST no llegó) todavía no está en el cheque, y se cobraba el total. La regla es la de la bandeja
 * (`CashPaymentRepository.efectivoDelPedido`): en cola o por revisar, no se cobra; sin poder leerla, tampoco (falla cerrado). Y si los
 * cobros de la cuenta en esa cola cambiaron desde que se pidió la cuenta (uno nuevo, o uno que subió: su [firma]), esa lectura puede no
 * traerlo y no se usa para cobrar: se vuelve a leer (Codex r1 #1: un cobro que nace y sube DURANTE la lectura). PURA.
 */
internal fun motivoPorCobroEnColaDeCobros(efectivo: com.avoqado.pos.payment.data.EfectivoDelPedido?, firma: Set<String>?,
    firmaDeLaLectura: Set<String>?): String? = when {
    efectivo == null || firma == null -> MESA_COBROS_SIN_LEER
    efectivo == com.avoqado.pos.payment.data.EfectivoDelPedido.POR_REVISAR -> MESA_COBRO_POR_REVISAR
    efectivo == com.avoqado.pos.payment.data.EfectivoDelPedido.EN_COLA -> MESA_COBRO_SIN_SINCRONIZAR
    // Sin lectura propia de la cuenta (el respaldo del plano) no hay lectura que comparar.
    firmaDeLaLectura != null && firma != firmaDeLaLectura -> CUENTA_SE_ACTUALIZA
    else -> null
}

/** D45: la firma de una lectura cuya cola de COBROS no se pudo leer: nunca coincide con una firma leída (se vuelve a leer). */
internal const val FIRMA_SIN_LEER = "sin-leer"

/** Por qué no se cobra una cuenta sin artículos a la vista. D3 (11-nov, ensayo 27): sin leer la cuenta al día, este aparato no
 *  sabe qué tiene (la abrió otro y se fue la red); «no tiene cargos» hizo recapturar y el SERVIDOR sumó las dos rondas. */
internal fun motivoSinArticulos(cuentaCompletaAqui: Boolean, cargando: Boolean): String = when {
    cuentaCompletaAqui -> "Esta cuenta todavía no tiene cargos. Agrega productos y envíalos antes de cobrar."
    cargando -> "La cuenta se está actualizando. Intenta en un momento."
    else -> CUENTA_SIN_LEER_COBRAR
}

/** Codex r1: no se manda a cobrar «en el aparato donde se tomó la orden»: con una ronda en su cola tampoco puede (27b). */
internal const val CUENTA_SIN_LEER =
    "La cuenta todavía no se puede leer del servidor, así que este aparato no ve lo que ya tiene. No vuelvas a capturar lo que ya se pidió"
internal const val CUENTA_SIN_LEER_ESPERA = CUENTA_SIN_LEER + ": espera a que vuelva la conexión."
internal const val CUENTA_SIN_LEER_COBRAR = CUENTA_SIN_LEER + ": cóbrala cuando vuelva la conexión."
internal const val PRE_CUENTA_SIN_LEER = "La cuenta todavía no se puede leer del servidor. Sin conexión no se imprime la precuenta."


private const val IMPORTE_RONDA_FUERA_DE_LIMITE = "El importe de esta ronda excede el límite de la cuenta. Ajusta la ronda antes de enviarla."

/** El botón «Cortesía en la cuenta» en `botonEnCurso`, seguido de su cuenta (los demás van con el id de su cobro o descuento). */
private const val CORTESIA_DE_LA_CUENTA = "cortesia-de-la-cuenta"

/** hz:9520ac8a:D2 (Codex r4 #1): mientras un cupón se valida, no sale otro descuento de la misma cuenta. */
internal const val CUPON_VALIDANDOSE = "Espera a que termine de validarse el cupón."
/** hz:9520ac8a:D2 (Codex r6 #2): con el cobro ya preparado el importe está fijado; el cupón va antes de cobrar. */
internal const val CUPON_CON_COBRO_ABIERTO = "Esta cuenta se está cobrando: aplica el cupón antes de cobrar."
/** hz:9520ac8a:D2 (Codex r4 #3): un efectivo rechazado o por revisar no se arregla esperando: lo resuelve un gerente. */
internal const val CUPON_CON_EFECTIVO_POR_REVISAR =
    "Esta cuenta tiene un cobro en efectivo por revisar: un gerente lo resuelve en Operaciones por revisar antes de aplicar el cupón."
/** hz:9520ac8a:D2 (Codex r1 #3): el cupón no se adelanta a lo que este aparato todavía no sube de la cuenta. */
internal const val CUPON_CON_CAMBIOS_POR_SUBIR =
    "Esta cuenta tiene cambios guardados en el aparato que todavía no suben. Aplica el cupón cuando terminen de subir."

/** D4 (hz:f34960c5:D4): un descuento que pide la aprobación de un gerente no se aplica sin red (no hay PIN ni se encola). */
internal const val DESCUENTO_CON_APROBACION_SIN_RED_MESA =
    "Sin conexión: este descuento necesita internet para que lo apruebe un gerente. Aplícalo cuando vuelva la red."

/** 7133e3: sin `discounts:apply` el manual pide el PIN del gerente y no se encola: sin red no hay PIN. */
internal const val DESCUENTO_MANUAL_CON_PIN_SIN_RED_MESA =
    "Sin conexión: este descuento necesita internet para que lo autorice un gerente. Aplícalo cuando vuelva la red."

/** 7133e3: quedó en la cola del aparato (la mesa ya lo dio); el SERVIDOR lo aplica al volver la conexión. */
internal const val DESCUENTO_MANUAL_GUARDADO_SIN_RED =
    "Sin conexión: el descuento quedó guardado en el aparato y se aplica al volver la conexión."

/**
 * 7133e3: con PIN y la red cayó a media llamada: no se sabe si llegó. La cuenta se relee; antes de darlo otra vez, que se revise.
 * D13-B del SERVIDOR (Codex r7 #2): una cortesía sin tope no sale en «Aplicados»: deja los productos en $0.00 «Cortesía · <nombre>»; con tope sí sale.
 */
internal const val DESCUENTO_MANUAL_SIN_RESPUESTA =
    "Sin conexión: no supimos si el descuento se aplicó. Al volver la red revisa «Aplicados» y los productos " +
        "(una cortesía de toda la cuenta los deja en $0.00) antes de darlo otra vez."

/** «Anular producto» (Codex r1 #9): la red cayó a media llamada; no se sabe si se anuló. La cuenta se relee al volver la señal. */
internal const val ANULAR_SIN_CONFIRMAR =
    "Sin conexión: no supimos si el producto se canceló. Revisa la cuenta al volver la red antes de cancelarlo otra vez."

/**
 * «Anular producto», decisión 2 = A (founder por delegación, 20-nov): sin internet, «Volver a imprimir» no saca una ronda que el
 * SERVIDOR ya confirmó (otra caja pudo anular algo de ella en ese minuto, y eso no vuelve a cocina). La pantalla lo dice.
 */
internal const val REIMPRIMIR_RONDA_SIN_CONEXION =
    "Sin conexión: lo que ya se envió no se puede reimprimir porque otra caja pudo cambiarlo; se podrá al volver el internet."

/** Codex r6 #4: el SERVIDOR confirmó la ronda mientras salía otra hoja; se saca con la cuenta al día, no con lo que tenía el aparato. */
internal const val REIMPRIMIR_RONDA_RECIEN_CONFIRMADA =
    "Esta ronda se acaba de confirmar: vuelve a tocar «Volver a imprimir» para sacarla con la cuenta al día."

/** Codex r8 #1/#3: con internet, una ronda en la cola que la cuenta aún no trae está por llegar: sale de la cuenta, no del aparato. */
internal const val REIMPRIMIR_RONDA_POR_LLEGAR =
    "Una ronda de esta caja todavía no tiene confirmación del servidor: salió lo que la cuenta ya trae; lo demás sale al reimprimir cuando se confirme."

/** 7133e3: el valor como lo guarda el SERVIDOR (2 decimales, mitad hacia arriba). */
internal fun valorDelManual(value: Double): Double =
    java.math.BigDecimal(value.toString()).setScale(2, java.math.RoundingMode.HALF_UP).toDouble()

/** hz:39c8d06e:D1: cada cuánto la cuenta abierta pregunta si otro aparato la cambió (lo mismo que el plano de Mesas). */
internal const val VIGIA_DE_OTROS_APARATOS_MS = 10_000L

/** hz:fa553db3:D1: topes del aviso al cobrar: leer el aparato (y, aparte, lo de cocina que ya viene en camino) y guardar. Vencidos, el cobro sigue. */
private const val ESPERA_SIN_LIBERAR_MS = 1_000L
private const val ESPERA_LIBERAR_MS = 2_000L
private const val LIBERAR_NO_SE_PUDO = "No se pudo liberar."
private const val LIBERAR_INCOMPLETO = "Una parte no se pudo liberar desde aquí. Avisa al mesero de la mesa."

/** hz:39c8d06e:D1: la misma cuenta, y el SERVIDOR la tiene distinta de la que se ve (total, descuentos, renglones, pagos…). */
internal fun cuentaCambioEnOtroAparato(vista: OrderDetail?, fresca: OrderDetail?): Boolean =
    vista != null && fresca != null && vista.id == fresca.id && vista != fresca

/** hz:815d3a29:D2: por qué esta cuenta ya no se cobra ni recibe productos: se juntó con otra o se canceló. Null = ninguna de las dos. PURA. */
internal fun motivoDeCuentaCancelada(cuenta: OrderDetail?): String? = when {
    cuenta?.juntadaCon != null -> com.avoqado.pos.payment.domain.CancelacionDeCobro.CUENTA_JUNTADA
    cuenta?.status == "CANCELLED" || cuenta?.status == "DELETED" -> com.avoqado.pos.payment.domain.CancelacionDeCobro.CUENTA_CANCELADA
    else -> null
}

/** No changes to Cart formulas: reject nonrepresentable intermediates before reading its Int total. */
internal fun valorRondaSinRedComprobado(items: List<CartItem>): Int = items.fold(0) { total, item ->
    val line = if (item.isCortesia) 0 else {
        val mods = item.selectedModifiers.fold(0) { sum, modifier -> Math.addExact(sum, modifier.priceInCents) }
        Math.multiplyExact(Math.addExact(item.effectiveUnitPrice, mods), item.quantity)
        item.totalPrice.also { if (it < 0) throw ArithmeticException() }
    }
    Math.addExact(total, line)
}

@HiltViewModel
class TableOrderViewModel @Inject constructor(
    private val repository: TableServiceRepository,
    val tableSession: TableSession,
    private val printConfigRepository: PrintConfigRepository,
    private val comandaPrinter: ComandaPrinter,
    private val printerService: PrinterService,
    private val secureStorage: SecureStorage,
    private val syncOutbox: com.avoqado.pos.core.data.sync.SyncOutbox,
    private val productsRepository: com.avoqado.pos.pos.data.ProductsRepository,
    private val connectivityMonitor: com.avoqado.pos.core.util.ConnectivityMonitor,
    /** "Marcar entrada/salida" (Acciones) reusa el reloj checador tal cual. */
    val timeEntryRepository: com.avoqado.pos.timeclock.data.TimeEntryRepository,
    /** Etapa 3 del KDS (3.4): las rondas imprimen por el MISMO despachador del mostrador (reintento, aviso, respaldo). */
    private val comandaDispatcher: com.avoqado.pos.core.domain.printing.ComandaDispatcher,
    /** La comanda de una ronda que no salió queda aquí, como la del mostrador: el reloj la reintenta sola. */
    private val comandasPendientesStore: com.avoqado.pos.printing.data.ComandasPendientesStore,
    private val serviceCoursesRepository: com.avoqado.pos.tables.data.ServiceCoursesRepository? = null,
    private val draftStore: com.avoqado.pos.tables.data.TableRoundDraftStore? = null,
    /** D5 · B2b: el interruptor del piloto `MESAS_SIN_RED` (lo concede Avoqado; falla cerrado). Sin él, todo como antes. */
    private val planManager: com.avoqado.pos.core.domain.PlanManager? = null,
    /** D5 · B2b: la foto limpia de cada mesa del servidor, en disco, y sus puntos de paso. */
    private val fotos: com.avoqado.pos.core.data.sync.FotosDeMesas? = null,
    /** D5 · B2b: los cobros de la cuenta que esperan en OTRA cola (cobros, tarjeta, saldo de regalo). */
    private val cobrosLocales: com.avoqado.pos.giftcards.data.CobrosLocalesDeLaCuenta? = null,
    /** D45: el efectivo de la cuenta en la cola de COBROS de este aparato, con la regla de la bandeja (`efectivoDelPedido`). */
    private val efectivoEnColaDeCobros: com.avoqado.pos.payment.data.CashPaymentRepository? = null,
    private val paymentSyncService: PaymentSyncService? = null,
    private val database: AvoqadoDatabase? = null,
    /**
     * hz:52819893:D7: los cambios por entregar que anotó el cobro (MESAS → PAGAR). Hilt y Guice inyectan siempre el singleton; el
     * default (uno propio) es para las pruebas que arman el VM a mano.
     */
    private val avisosDeCambio: com.avoqado.pos.payment.presentation.AvisosDeCambioDeMesa =
        com.avoqado.pos.payment.presentation.AvisosDeCambioDeMesa(),
    /** hz:fa553db3:D1: lo que falta liberar en cocina, para avisarlo al cobrar. */
    private val preparacion: com.avoqado.pos.kds.data.KitchenPreparationRepository? = null,
    /** Permisos 4e-5 (hz:1c2e2347:D7): el interruptor «PIN de gerente» y su teclado. Sin ellos está apagado. */
    private val ajustes: com.avoqado.pos.tpvsettings.data.TpvSettingsRepository? = null,
    private val coordinador: com.avoqado.pos.core.data.network.ManagerOverrideCoordinator? = null,
    /** hz:3d4be3d8:D3: el descuento automático de cada producto al agregarlo, el mismo de Cobrar. Sin él, precio completo. */
    private val ponAutomaticos: PonAutomaticos? = null,
    /** hz:e255fb63:D1: «Abrir cajón» sin una venta. */
    private val cajonSinVenta: com.avoqado.pos.cashdrawer.sinventa.CajonSinVenta? = null,
) : ViewModel() {

    /** D61: el cobro de la mesa vive aquí y no en la pantalla: sobrevive a girar el aparato (ver [CobroDeLaMesa]). */
    internal val cobroDeLaMesa = CobroDeLaMesa()

    /**
     * hz:52819893:D7: el cambio que el cobro dejó sin «Listo» en ESTA cuenta (sucursal + orden, la misma llave del cobro). La cuenta
     * enseña el mismo aviso y, mientras esté, «Dividir la cuenta» espera: sus partes iguales cobraban el resto con un recibo sin el
     * aviso. Se relee con cada cambio del aviso (anotar, «Listo», relevo) y de la cuenta abierta. Sólo memoria: sale igual sin red.
     */
    val cambiosPorEntregar: StateFlow<List<com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CambioDeMesa>> =
        combine(avisosDeCambio.version, tableSession.active) { _, activa ->
            val v = venueId
            if (v == null || activa == null) emptyList() else avisosDeCambio.leer(v, activa.orderId)
        }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, emptyList())

    /** «Listo» en la cuenta: quita sólo los que estaban a la vista, como el «Listo» del cobro (`entenderCambiosDeMesa`). */
    fun entregarCambios(entregados: List<com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CambioDeMesa>) {
        val v = venueId ?: return
        val orden = tableSession.current()?.orderId ?: return
        avisosDeCambio.quitar(v, orden, entregados.map { it.paymentId }.toSet())
    }

    /** Json para serializar payloads de intents (mismas opciones que la red). */
    private val wireJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    /** A not-yet-sent line: the cart item + the course it will fire under. */
    @kotlinx.serialization.Serializable
    data class PendingLine(
        val item: CartItem,
        val course: String?,
        val seat: Int? = null,
        /**
         * Sólo en líneas enviadas SIN red: el `sync:<intentId>:<idx>` que el
         * reducer le va a poner a esta fila al aplicar el ADD_ITEMS. Es el
         * único identificador que existe antes de sincronizar, y es lo que
         * permite separar un cheque que todavía no tiene ids de server.
         */
        val externalId: String? = null,
    ) {
        /** El tiempo con que esta línea queda en la cuenta del SERVIDOR (`buildTableRoundRequests`): el mismo de `OrderDetailItem.course`. */
        val tiempoEnLaCuenta: String? get() = item.serviceCourse.let { if (it == null) course else it.legacyCourse }
    }

    /** Floor snapshot — the header reads covers/openedAt for the active table. */
    val floorTables: StateFlow<List<com.avoqado.pos.tables.data.DiningTable>> = repository.tables

    /** hz:14c40593:D4: la cuenta a la vista = [chequeLeido] sin lo que ya se separó. Todo lo que se enseña y se cobra sale de aquí. */
    private val _check = MutableStateFlow<OrderDetail?>(null)
    val check: StateFlow<OrderDetail?> = _check.asStateFlow()
    /** La cuenta como se leyó: la única que se guarda en disco (sin lo separado, un rechazo perdería esos productos). */
    private var chequeLeido: OrderDetail? = null
    /** Lo que se fue de esta cuenta y de cuál la separó ESTE aparato (`TableRoundDraftStore.Snapshot`). La barra se entera sola. */
    private var separados by mutableStateOf<Map<String, Set<String>>>(emptyMap())
    private var separadaAqui by mutableStateOf<String?>(null)
    /** De qué cuenta salió ésta. Recién leída manda el SERVIDOR (null = ya no se puede deshacer); si no, lo que guardó este aparato. */
    internal val separadaDe: String? get() = _check.value.let { leida ->
        leida?.separadaDe?.orderId ?: separadaAqui.takeIf { leida == null || chequeLeidoEn?.second != leida.id }
    }
    private val idos: Set<String> get() = separados.values.flatten().toSet()
    /** ESTE aparato separó algo de esta cuenta, o la separó de otra. */
    private val tieneSeparacion: Boolean get() = separadaAqui != null || separados.isNotEmpty()
    private fun ponerCheque(leido: OrderDetail?) {
        chequeLeido = leido
        _check.value = leido?.let { com.avoqado.pos.tables.domain.laCuentaALaVista(it, idos) }
    }
    private fun ponerSeparados(nuevos: Map<String, Set<String>>) {
        if (nuevos == separados) return
        separados = nuevos
        ponerCheque(chequeLeido)
        _queued.value = rondasALaVista()
    }
    /** Las rondas «Por sincronizar» de esta cuenta, en su orden y sin lo que ya se separó. La que «Enviar» está guardando es SUYA (D16). */
    private fun rondasALaVista(): List<PendingLine> {
        val separadas = idos
        return draftRounds.entries.filter { it.key != rondaEnVuelo }.sortedBy { draftDates[it.key] ?: 0L }
            .flatMap { com.avoqado.pos.tables.data.stampTableRoundLines(it.value, it.key) }.filterNot { it.externalId in separadas }
    }

    /**
     * Propiedad de mesa ("Solo el propietario puede modificar sus mesas"):
     * el cheque es de OTRO mesero, el switch del venue está encendido y yo no
     * tengo 'tables:manage-all' → la pantalla se pinta read-only. El server
     * refuerza la regla de todos modos (403 TABLE_OWNED_BY_OTHER).
     */
    val readOnlyCheck: StateFlow<Boolean> =
        combine(_check, repository.ownership) { check, ownership ->
            ownership.isLockedForMe(check?.waiter?.id)
        }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, false)

    /**
     * ¿Ni siquiera puedo COBRARLA?
     *
     * 🔴 Distinto de [readOnlyCheck] a propósito: el server exime la ruta de cobro
     * de la propiedad de mesa con `tables:pay-any`, así que el CAJERO liquida el
     * cheque de un mesero sin poder editarlo. Mientras "Pagar" colgó de
     * [readOnlyCheck], la app le negaba su trabajo literal y el gate del cliente
     * era lo ÚNICO que bloqueaba (el server ya decía que sí).
     */
    val readOnlyForPayment: StateFlow<Boolean> =
        combine(_check, repository.ownership) { check, ownership ->
            ownership.isLockedForPayment(check?.waiter?.id)
        }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, false)

    /** Nombre del dueño para el banner "Mesa de {mesero} — solo lectura". */
    val lockOwnerName: StateFlow<String?> =
        combine(_check, repository.ownership) { check, ownership ->
            if (ownership.isLockedForMe(check?.waiter?.id)) check?.waiter?.name else null
        }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, null)

    /** Permisos 4e-5 (hz:1c2e2347:D7): el PIN del gerente en la cuenta abierta. */
    private val pin = pinAtado(coordinador, ajustes, secureStorage, connectivityMonitor)

    /** El gerente está tecleando para dejar cobrar esta cuenta: mientras tanto, otro «Cobrar» no abre otro teclado. */
    private var pidiendoCobroAjeno: Job? = null

    /**
     * «Cobrar» en la mesa de otro mesero ([readOnlyForPayment]): un gerente pone su PIN, uno por cuenta mientras siga en la mesa. El
     * cobro sale igual que siempre, sin token: el SERVIDOR ya lo anotó para todos los pagos de esta cuenta y esta persona. Aquí queda
     * [CobroDeLaMesa.ajenaAutorizada], y abre el cobro la pantalla viva ([usarCobroAutorizado]). Con «PIN de gerente» apagado, el aviso
     * de siempre.
     */
    fun autorizarCobroAjeno() {
        // Lo que devolvió el SERVIDOR: su id (el de la sesión puede ser el local) y lo que falta por cobrar (sin lo que está sin mandar).
        val cuenta = _check.value ?: return
        val mesa = tableSession.current() ?: run { showBlockedReason(CUENTA_CERRADA); return }
        if (pidiendoCobroAjeno?.isActive == true) return
        val dueno = cuenta.waiter?.name ?: "otro mesero"
        if (!pin.prendido()) { showError("Mesa de $dueno — pídele que la cobre él"); return }
        val llave = LlavesDeMesa.cobrarAjena(cuenta.id)
        val contexto = TextosDeMesaConPin.cobrarAjena(mesa, dueno, saldoDelCheque(cuenta).porPagarCents)
        val sello = pin.sello()
        pidiendoCobroAjeno = viewModelScope.launch {
            when (pin.autorizar(llave, "tables:pay-any", tienePermiso = false, contexto)) {
                is PinAtado.Envio.ConPin -> {
                    pin.olvidar(llave) // el token no viaja: lo que vale mientras siga en la mesa es la marca de abajo
                    cobroDeLaMesa.ajenaAutorizada = CobroAutorizado(cuenta.id, sello)
                    cobroDeLaMesa.abrirConElPin = true
                }
                PinAtado.Envio.SinRed -> showSinRed(TextosPedidosEnLinea.PIN_SIN_RED)
                PinAtado.Envio.SinPin, PinAtado.Envio.NoMandar -> {} // sin permiso nunca es SinPin; canceló: nada
            }
        }
    }

    /** ¿Un gerente ya dejó cobrar la cuenta que está abierta, a la persona que está en la caja? */
    internal fun cobroAjenoAutorizado(): Boolean {
        val marca = cobroDeLaMesa.ajenaAutorizada ?: return false
        return marca.sello == pin.sello() && _check.value?.id == marca.orderId &&
            tableSession.current()?.let { marca.orderId in it.idsDeLaOrden } == true
    }

    /** El PIN acaba de regresar: `true` una sola vez, y sólo si todavía vale; si no, el cobro no se abre ni ahora ni después. */
    internal fun usarCobroAutorizado(): Boolean {
        if (!cobroDeLaMesa.abrirConElPin) return false
        cobroDeLaMesa.abrirConElPin = false
        return cobroAjenoAutorizado()
    }

    /** Se abrió otra cuenta o la pantalla se fue (girar no es irse): el teclado se retira y el siguiente «Cobrar» pide otro PIN. */
    internal fun olvidarCobroAutorizado() {
        pidiendoCobroAjeno?.cancel()
        cobroDeLaMesa.ajenaAutorizada = null
        cobroDeLaMesa.abrirConElPin = false
    }

    private val _isLoadingCheck = MutableStateFlow(false)
    /** D19 (Codex r4): cuándo empezó la lectura en vuelo (ms monotónicos), para que «Pagar» no la espere más de [ESPERA_DE_LA_RELECTURA_MS]. */
    private var lecturaEnVueloDesdeMs = 0L
    /** Reloj monotónico en ms que SÍ cuenta el sueño profundo (Codex r6: `nanoTime` no lo cuenta); las pruebas lo adelantan. */
    internal var relojMs: () -> Long = { android.os.SystemClock.elapsedRealtime() }
    val isLoadingCheck: StateFlow<Boolean> = _isLoadingCheck.asStateFlow()

    private val _pending = MutableStateFlow<List<PendingLine>>(emptyList())
    val pending: StateFlow<List<PendingLine>> = _pending.asStateFlow()
    private var draftScope: Pair<String, String>? = null
    private var draftRounds: Map<String, List<PendingLine>> = emptyMap()
    private var draftDates: Map<String, Long> = emptyMap()
    private var draftRecoveryFailed = false
    /**
     * D16 (Codex r0-r3, misma familia: dos escritores de la misma ronda): la ronda que «Enviar» está guardando. Mientras viaja, su
     * único dueño es «Enviar»: una recarga del borrador (acuse de la apertura) no la recupera ni le quita sus productos a la pantalla.
     */
    private var rondaEnVuelo: String? = null
    /** D55: los renglones que «Enviar» capturó. Mientras se envía son de esa ronda (D16) y su desenlace los quita por id. */
    private var renglonesEnVuelo: Set<String> = emptySet()
    private var grupoAlEnviar: String? = null
    /**
     * 🔴 DINERO (hz:2eb4740a:D14). «Enviar» y elegir, cambiar o quitar al cliente van de uno en uno en cada cuenta, en el orden en que se tocaron:
     * cruzados, el SERVIDOR guardaba la ronda con el precio de un cliente y la cuenta a nombre de otro. El turno se suelta en cuanto se sabe
     * qué pasó: recargar el plano no lo detiene. Por cuenta, con la llave con que nació aquí: su acuse le cambia el id.
     */
    private val turnos = mutableMapOf<String, Mutex>()
    private fun turnoDe(s: TableSession.Active) = turnos.getOrPut(s.localOrderId ?: s.orderId) { Mutex() }
    private fun soltarTurno(s: TableSession.Active, quien: Any) = turnoDe(s).let { if (it.holdsLock(quien)) it.unlock(quien) }
    /** hz:2eb4740a:D14: la cuenta cuyo cliente se eligió, cambió o quitó aquí y sigue por subir: su lectura todavía trae el de antes. */
    private var clientePorSubirDe by mutableStateOf<String?>(null)
    val clientePorSubir: Boolean get() = clientePorSubirDe?.let { it in tableSession.current()?.idsDeLaOrden.orEmpty() } == true
    private fun vaEnLaRonda(lineItemId: String) = _isSending.value && lineItemId in renglonesEnVuelo
    /** D55: lo que ya se está mandando no se quita ni se cambia (se perdería o la ronda iría distinta de lo que se ve); lo dice. */
    private fun renglonEnVuelo(ids: Collection<String>): Boolean =
        ids.any(::vaEnLaRonda).also { if (it) showBlockedReason(RENGLON_EN_VUELO) }
    private var checkLoadGeneration = 0L

    private val contextoDeSesion = tableSession.contextoActual()
    private val venueDeSesion = secureStorage.venueId
    private var generacion = 0L
    private var mutacionesEnVuelo = 0
    private var chequeLeidoEn: Pair<String, String>? = null
    /** hz:15ec4b14:D25: cuándo se le pidió al SERVIDOR la última lectura que sí contestó, sea [loadCheck] o la revisión de cada 10 s. */
    private var cuentaVistaEnMs = 0L
    private val cuentaAlDiaAqui: Boolean get() = tableSession.contextoActual() == contextoDeSesion && venueId == venueDeSesion && _chequeAlDia.value && chequeLeidoEn == venueId?.let { it to tableSession.current()?.orderId }
    private val _chequeAlDia = MutableStateFlow(false)
    internal val chequeAlDia: StateFlow<Boolean> = _chequeAlDia.asStateFlow()
    internal val hayMutacionEnVuelo: Boolean get() = mutacionesEnVuelo > 0 || _isSending.value
    internal val vioCambios: Boolean get() = generacion > 0 || tableSession.current()?.requiereLecturaServidor == true
    /** Lo que se ve aquí es TODA la cuenta: abierta sin red en este aparato (con su saldo local) o leída al día del servidor. */
    internal val cuentaCompletaAqui: Boolean get() =
        tableSession.current()?.let { if (it.isProvisional) it.saldoSinRedConocido else cuentaAlDiaAqui } == true
    private var trabajoParaSaldo by mutableStateOf<Triple<String, Set<String>, TrabajoSinResolver>?>(null)

    private fun marcarCambio() {
        generacion++
        _chequeAlDia.value = false
        trabajoParaSaldo = null
        saldoSinRedDelServidor = null
    }

    private suspend fun <T> mutar(bloque: suspend () -> T): T {
        val orderId = tableSession.current()?.orderId
        val vId = venueId
        marcarCambio()
        mutacionesEnVuelo++
        try { return bloque() }
        finally {
            mutacionesEnVuelo--
            marcarCambio()
            // Una pantalla ya cerrada (su descuento terminó después) no relee la cuenta de la que está abierta.
            if (viewModelScope.isActive && venueId == vId && tableSession.current()?.orderId == orderId) loadCheck()
        }
    }

    private fun bloqueoDeSaldo(vId: String, session: TableSession.Active, source: String? = null, revisarSaldo: Boolean = true): String? {
        if (vId != venueId || vId != venueDeSesion || tableSession.contextoActual() != contextoDeSesion || tableSession.current()?.orderId != session.orderId)
            return "La cuenta cambió. Vuelve a abrirla."
        return if (revisarSaldo && (session.idsDeLaOrden + listOfNotNull(source)).any {
            com.avoqado.pos.giftcards.domain.SolicitudesDeTarjeta.cuentaTrabada(secureStorage.giftCardRequestsJson, vId, it)
        }) com.avoqado.pos.giftcards.domain.TextosDeTarjetas.COMPROBANDO_COBRO else null
    }
    /**
     * [pasaConDinero] (hz:14c40593:D14): con dinero de la cuenta sin subir desde este aparato, ningún cambio se manda ni se encola: el SERVIDOR
     * todavía no conoce ese pago y aceptaría encima de lo ya cobrado lo que con él rechaza. Sólo pasa lo que él deja con un pago, o lo que ya
     * miró las colas con su propia guarda. Sólo mira dinero: ni estar sin internet ni una ronda por subir lo frenan.
     */
    private suspend fun <T> mutarCuenta(vId: String, session: TableSession.Active, source: String? = null,
        revisarSaldo: Boolean = true, pasaConCupon: Boolean = false, pasaConDinero: Boolean = !revisarSaldo, bloque: suspend () -> Result<T>): Result<T> {
        // Primero, porque lee del disco: de aquí a mandar ya no se suspende nada.
        val dinero = if (pasaConDinero) null else avisoDeDineroSinSubir(vId, session)
        bloqueoDeSaldo(vId, session, source, revisarSaldo)?.let { return Result.failure(IllegalStateException(it)) }
        // Esa lectura deja pasar otro toque: con «Pagar» ya abierto, su importe no se cambia debajo.
        if (!pasaConDinero && tableSession.current()?.mode != session.mode) return Result.failure(IllegalStateException(CUENTA_SE_ACTUALIZA))
        if (dinero != null) {
            mostrarAvisoDeColas(vId, session, dinero) // se queda en la cuenta hasta que suba
            return Result.failure(DineroSinSubir(dinero))
        }
        // hz:9520ac8a:D2 (Codex r5 #1): mientras un cupón se valida, ningún cambio que BAJE la cuenta sale de esta pantalla (cortesía de
        // un renglón, separar, mover, descuentos…): todos pasan por aquí. Pasan el propio cupón y la ronda (Codex r6 #1): la ronda ya se
        // guardó en la cola antes de llegar aquí y sólo SUBE la cuenta; frenarla la mandaba por la cola como envío incierto.
        if (_aplicandoCupon.value && !pasaConCupon) return Result.failure(IllegalStateException(CUPON_VALIDANDOSE))
        return bloque()
    }

    /** D45: la firma de los cobros de la cuenta en la cola de COBROS justo ANTES de pedir la última cuenta leída (null = no se leyó la cuenta). */
    private var firmaDeCobrosDeLaLectura: Set<String>? = null

    /**
     * D45: los cobros de la cuenta (todas sus llaves) en la cola de COBROS de ESTE aparato: su estado con la regla de la bandeja y su firma
     * (cada llave y si ya subió). Primero el estado y DESPUÉS la firma: uno que sube entre las dos lecturas cambia la firma (se relee),
     * nunca la deja igual. null = no se pudo leer.
     *
     * hz:2218efb2:D3: también con el id con que ESTE aparato abrió la mesa sin internet ([llavesDeLaCuenta], de disco): al reabrirla desde el
     * plano, o con la app recién abierta, la sesión ya no lo recuerda y «Pagar» la cobraba otra vez sin decirlo.
     */
    private suspend fun cobrosEnColaDeCobros(s: TableSession.Active, ids: Set<String> = idsEnLaCola(s)): Pair<EfectivoDelPedido, Set<String>>? {
        val cola = efectivoEnColaDeCobros ?: return com.avoqado.pos.payment.data.EfectivoDelPedido.NINGUNO to emptySet()
        return try {
            val todos = venueId?.let { ids + llavesDeLaCuenta(draftStore, tableSession, it, s.orderId, discoParaFusionar) } ?: ids
            val estados = todos.map { cola.efectivoDelPedido(it) }
            val cobros = todos.flatMap { cola.cobrosDelPedido(it, venueId) }
            when {
                EfectivoDelPedido.POR_REVISAR in estados -> EfectivoDelPedido.POR_REVISAR
                EfectivoDelPedido.EN_COLA in estados || cobros.any { !it.confirmado } -> EfectivoDelPedido.EN_COLA
                else -> EfectivoDelPedido.NINGUNO
            } to cobros.map { "${it.llave}:${it.confirmado}" }.toSet()
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
    }

    private suspend fun avisoDelEfectivoDelOutbox(venueId: String, ids: Set<String>): String = try {
        val revision = syncOutbox.filasSinResolverDeLaOrden(venueId, ids).any {
            it.tipo == SyncIntentTypes.PAY_CASH && (it.requiereRevision || it.estado == SyncIntentEntity.STATUS_REJECTED)
        }
        if (revision) MESA_COBRO_POR_REVISAR else MESA_COBRO_SIN_SINCRONIZAR
    } catch (e: CancellationException) { throw e } catch (_: Exception) { MESA_COBROS_SIN_LEER }

    private suspend fun avisoDeColasDeLaMesa(vId: String?, s: TableSession.Active, trabajo: TrabajoSinResolver?,
        efectivo: EfectivoDelPedido?): String? {
        val avisoOutbox = if (vId != null && trabajo?.tipos?.contains(SyncIntentTypes.PAY_CASH) == true) {
            avisoDelEfectivoDelOutbox(vId, idsEnLaCola(s))
        } else null
        return when {
            avisoOutbox == MESA_COBRO_POR_REVISAR || efectivo == EfectivoDelPedido.POR_REVISAR -> MESA_COBRO_POR_REVISAR
            efectivo == null -> MESA_COBROS_SIN_LEER
            avisoOutbox != null -> avisoOutbox
            efectivo == EfectivoDelPedido.EN_COLA -> MESA_COBRO_SIN_SINCRONIZAR
            else -> null
        }
    }

    /** ¿Este aparato tiene dinero de la cuenta sin subir, en cualquiera de sus dos colas? `null` = no, y se pudo leer. */
    private suspend fun avisoDeDineroSinSubir(vId: String, s: TableSession.Active): String? {
        val trabajo = leerTrabajo(s) ?: return MESA_COBROS_SIN_LEER
        return avisoDeColasDeLaMesa(vId, s, trabajo, cobrosEnColaDeCobros(s)?.first)
    }

    /** Lo frenó [mutarCuenta]. Sin mensaje: cada acción dice su «No se pudo…» (quien eligió el motivo no debe creer que se hizo), con [aviso] debajo. */
    private class DineroSinSubir(val aviso: String) : IllegalStateException()
    private val Throwable.dineroSinSubir: String? get() = (this as? DineroSinSubir)?.aviso

    /**
     * hz:b7db38c8:D2: los ids con que la COLA nombra lo de esta cuenta: los suyos y los de las cuentas que se juntaron en ella, las haya
     * unido esta tablet u otra caja. Una ronda que el SERVIDOR rechazó de la cuenta unida falta en ésta: sin ellos, «Pagar» la cobraba sin
     * esos productos y sin avisar. Y, hz:14c40593:D4, la llave con que nació la que se separó: leída con su folio antes de que suba su
     * separación, lo que ya se cobró aquí sigue en la cola con esa llave. Sólo para PREGUNTARLE a la cola, nunca para cerrar ni promover
     * la sesión.
     */
    private fun idsEnLaCola(s: TableSession.Active, detalle: OrderDetail? = _check.value): Set<String> =
        s.idsDeLaOrden + detalle?.takeIf { it.id == s.orderId }?.otrasLlaves.orEmpty()

    /** D62: dónde se lee el borrador al revisar la cuenta que se fusiona (las pruebas lo corren en su propio hilo). */
    internal var discoParaFusionar: kotlin.coroutines.CoroutineContext = kotlinx.coroutines.Dispatchers.IO

    private suspend fun leerTrabajo(s: TableSession.Active): TrabajoSinResolver? {
        val vId = venueId ?: return null
        val epoch = generacion
        val result = try { syncOutbox.trabajoSinResolverDeLaOrden(vId, idsEnLaCola(s)) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { null }
        if (tableSession.contextoActual() == contextoDeSesion && venueId == vId && tableSession.current()?.orderId == s.orderId && generacion == epoch) {
            trabajoParaSaldo = result?.let { Triple(vId, s.idsDeLaOrden, it) }
        }
        return result
    }

    /**
     * D5 · B2a: el saldo de la mesa abierta SIN internet leído de disco (rondas del borrador cuya fila sigue en la cola − su
     * efectivo en la cola). Es el número con el que se cobra, se reinicie o no la app: el de memoria ya no decide. Si se pudo
     * asegurar y nada cambió mientras se leía (misma cuenta, misma revisión, ninguna ronda mandándose), también queda en la
     * sesión para que la pantalla diga lo mismo que se va a cobrar.
     */
    private suspend fun asegurarSaldoSinRed(): SaldoSinRed {
        val s = tableSession.current()?.takeIf { it.isProvisional } ?: return SaldoSinRed.EnGris(CUENTA_SE_ACTUALIZA)
        val vId = venueId ?: return SaldoSinRed.EnGris(SALDO_NO_RECUPERADO)
        // Una ronda que se está mandando todavía no cuadra entre borrador, cola y memoria.
        if (hayMutacionEnVuelo) return SaldoSinRed.EnGris(CUENTA_SE_ACTUALIZA)
        val revision = tableSession.revisionActual()
        val epoch = generacion
        val saldo = leerSaldoDeDisco(vId, s)
        if (saldo !is SaldoSinRed.Conocido) {
            // hz:14c40593:D4: con 10 % de descuento, «Mesa 4 - 2» + Cerveza decía «Pagar $228.70» (lo sumado en memoria); el SERVIDOR cobra $227.70.
            if (tieneSeparacion && !hayMutacionEnVuelo && generacion == epoch && venueId == vId && tableSession.current() == s)
                tableSession.marcarSaldoDesconocido(vId, s.idsDeLaOrden, contextoDeSesion)
            return saldo
        }
        if (hayMutacionEnVuelo || generacion != epoch || venueId != vId || tableSession.contextoActual() != contextoDeSesion ||
            !tableSession.rehidratarSaldoSinRed(vId, s, revision, saldo.rondasCents, saldo.cargosCents)) return SaldoSinRed.EnGris(CUENTA_SE_ACTUALIZA)
        trabajoParaSaldo = null // la pantalla se entera sola cuando se vuelva a leer la cola
        return saldo
    }

    private val asegurandoSaldo = Mutex()

    /**
     * [asegurarSaldoSinRed], de una en una (hz:14c40593:D4): la pantalla lo lee al abrir la cuenta y, si «Pagar» o «Separar» se tocaban en
     * ese instante, la que terminaba primero invalidaba la otra: «se está actualizando», o una separación sin importes.
     */
    private suspend fun saldoSinRedDeDisco(): SaldoSinRed = asegurandoSaldo.withLock { asegurarSaldoSinRed() }

    /**
     * Sólo lee (no guarda): borrador ↔ cola de una mesa provisional o, hz:14c40593:D4, de una cuenta del SERVIDOR con una separación en la
     * cola. Promovida al id del servidor (B2b) ⇒ gris.
     */
    private suspend fun leerSaldoDeDisco(vId: String, s: TableSession.Active): SaldoSinRed {
        val store = draftStore ?: return SaldoSinRed.EnGris(SALDO_NO_RECUPERADO)
        return try {
            val (canonical, snapshot) = store.loadResolved(vId, s.orderId)
            if (canonical != s.orderId) return SaldoSinRed.EnGris(SALDO_NO_RECUPERADO)
            val ids = idsEnLaCola(s)
            val filas = syncOutbox.filasSinResolverDeLaOrden(vId, ids)
            // Con un pago del que esa cola no sabe, lo que decía la separación ya no es lo que falta.
            val otroPago = if (filas.none { it.tipo == "SPLIT_ORDER" }) null
                else if (cobroEnOtraCola(vId, ids)) CAMBIOS_SIN_SINCRONIZAR else snapshot.cachedCheck?.let(::motivoCerradaOConAbonos)
            // Codex b2a-r1 #1: el acuse de la apertura guarda la promoción en disco ANTES de avisar; si llegó mientras se leía, ya es B2b.
            if (!sinPromoverEnDisco(vId, s)) return SaldoSinRed.EnGris(SALDO_NO_RECUPERADO)
            otroPago?.let { SaldoSinRed.EnGris(it) } ?: saldoDeMesaProvisional(snapshot.rounds.mapValues { (_, lines) -> lines.map { it.item } },
                filas, s.idsDeLaOrden, loQueSuman(renglonesDeLaCuenta()))
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { SaldoSinRed.EnGris(SALDO_NO_RECUPERADO) }
    }

    /** ¿Un cobro de la cuenta espera en otra cola que no sea la de Mesas (cobros, tarjeta, tarjeta de regalo)? Sin poder saberlo, sí. */
    private suspend fun cobroEnOtraCola(vId: String, ids: Set<String>): Boolean =
        cobrosLocales?.let { c -> ids.any { c.hayPendiente(vId, it, incluirColaDeMesas = false) } } ?: true

    /** Lo que [renglones] de esta cuenta suman si se cobran aparte (su parte); null si de alguno no se sabe. */
    private fun loQueSuman(renglones: List<OrderDetailItem>): Int? {
        val cuenta = _check.value ?: OrderDetail("")
        return renglones.sumOf { cuenta.parteDe(it) ?: return null }
    }

    /** La cuenta sigue con su id local en disco (el acuse de su apertura no la ha promovido). Síncrono: sin suspensión. */
    private fun sinPromoverEnDisco(vId: String, s: TableSession.Active): Boolean =
        try { draftStore?.loadResolved(vId, s.orderId)?.first == s.orderId } catch (_: Exception) { false }

    // MARK: - D5 · B2b (piloto `MESAS_SIN_RED`): la mesa del SERVIDOR cobrada sin internet en la tablet que la tomó

    /** El interruptor del piloto. Apagado (lo normal), ni fotos, ni saldo sin red, ni textos nuevos: todo como antes. */
    internal val pilotoSinRed: Boolean get() = fotos != null && planManager?.concedidaPorAvoqado(CODIGO_PILOTO_SIN_RED) == true

    /** `restoreDraft` re-encolando rondas del borrador: el saldo sin red espera (gris) y no se toma foto. */
    private var recuperandoBorrador = 0

    /** El saldo sin red de una [cuenta] del SERVIDOR. hz:14c40593:D4: [porSeparacion] = lo dice su separación en la cola, no el piloto. */
    private class SaldoLeido(val cuenta: Pair<String, String>, val saldo: SaldoSinRed, val porSeparacion: Boolean)

    /** El último saldo sin red de la mesa del servidor, para que la pantalla diga lo mismo que se va a cobrar. */
    private var saldoSinRedDelServidor by mutableStateOf<SaldoLeido?>(null)

    /** El saldo sin red que manda en la pantalla (ver [leidoVigente]). */
    private fun saldoSinRedVigente(s: TableSession.Active): SaldoSinRed.Conocido? = estadoSinRedVigente(s) as? SaldoSinRed.Conocido

    /** El último saldo sin red calculado (conocido o gris), si manda en la pantalla. */
    private fun estadoSinRedVigente(s: TableSession.Active): SaldoSinRed? = leidoVigente(s)?.saldo

    /**
     * Con el piloto, sólo en una mesa del servidor que no se pudo leer al día. Con algo separado que todavía no sube, también al día
     * (hz:14c40593:D4): el SERVIDOR aún no lo sabe, y al volver la red el botón diría $247.50 y cobraría $158.40.
     */
    private fun leidoVigente(s: TableSession.Active): SaldoLeido? =
        // Codex b2b-r3 (F2): con el piloto apagado, la pantalla vuelve a decir lo de hoy aunque ya hubiera un saldo calculado.
        saldoSinRedDelServidor?.takeIf { !s.isProvisional && it.cuenta == (venueId to s.orderId) &&
            (if (it.porSeparacion) separados.isNotEmpty() || !cuentaAlDiaAqui else !cuentaAlDiaAqui && pilotoSinRed) }

    /** El saldo sin red de una cuenta del SERVIDOR: el de su separación o, con el piloto, el de su foto. null = manda lo de siempre. */
    private suspend fun leerSaldoSinRed(vId: String, s: TableSession.Active): SaldoLeido? {
        val porSeparacion = saldoPorSeparacion(vId, s)
        // Codex b2b-r3 (F2): si el piloto se apagó mientras se leía, el camino de hoy (el motivo de siempre, sin `cobroSinRed`).
        val saldo = porSeparacion ?: (if (pilotoSinRed) leerSaldoDelServidorSinRed(vId, s) else null)?.takeIf { pilotoSinRed } ?: return null
        return SaldoLeido(vId to s.orderId, saldo, porSeparacion != null)
    }

    /** hz:14c40593:D4: lo que debe una cuenta del SERVIDOR con una separación suya en la cola; null = no la tiene. */
    private suspend fun saldoPorSeparacion(vId: String, s: TableSession.Active): SaldoSinRed? {
        val enCamino = separacionesEnCamino(vId, s)
        return when {
            enCamino.isNullOrEmpty() && separados.isEmpty() -> null
            enCamino == null -> SaldoSinRed.EnGris(SALDO_NO_RECUPERADO)
            // Ya subió y la cuenta no se ha vuelto a leer: lo que enseña es de antes.
            enCamino.isEmpty() -> SaldoSinRed.EnGris(MESA_SALDO_SIN_CONFIRMAR)
            else -> leerSaldoDeDisco(vId, s)
        }
    }

    /** Foto + rondas posteriores − efectivo posterior, leído de disco (foto, borrador y colas). Lo que no se asegura, en gris. */
    private suspend fun leerSaldoDelServidorSinRed(vId: String, s: TableSession.Active): SaldoSinRed {
        val fotos = fotos ?: return SaldoSinRed.EnGris(SIN_CUENTA_COMPLETA)
        val store = draftStore ?: return SaldoSinRed.EnGris(SALDO_NO_RECUPERADO)
        return try {
            val (canonical, snapshot) = store.loadResolved(vId, s.orderId)
            if (canonical != s.orderId) return SaldoSinRed.EnGris(SALDO_NO_RECUPERADO)
            val foto = fotos.foto(vId, s.orderId)
            // hz:b7db38c8:D2 (Codex r3 #2): una foto de antes de actualizar no dice qué cuentas se juntaron. Si a esta tablet le rechazaron
            // algo que nadie ha revisado, podría ser de ellas: sin internet no se cobra a ciegas.
            if (foto != null && foto.detalle.cuentasUnidas == null && syncOutbox.hayCambiosDeCuentaRechazados(vId)) return SaldoSinRed.EnGris(SALDO_NO_RECUPERADO)
            val ids = idsEnLaCola(s, foto?.detalle)
            val filas = syncOutbox.filasDeLaOrdenDesde(vId, ids, foto?.seq ?: Long.MAX_VALUE)
            // Sólo aquí se excluye la cola de mesas: su efectivo ya lo cuenta la fórmula (acuerdo (b): el saldo de regalo no).
            // hz:2218efb2:D3: también con el id con que esta tablet abrió la mesa, que tras reiniciar sólo está en disco.
            val fueraDeLaCola = cobroEnOtraCola(vId, ids + snapshot.originalOrderIdsQ16.orEmpty())
            saldoDeMesaDelServidor(foto, snapshot.rounds.mapValues { (_, lines) -> lines.map { it.item } }, filas, recuperandoBorrador > 0,
                snapshot.tomadaAqui, snapshot.cachedCheck, fueraDeLaCola)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { SaldoSinRed.EnGris(SALDO_NO_RECUPERADO) }
    }

    /** Recalcula el saldo sin red para la pantalla (en una mesa del servidor con el piloto o con algo separado sin subir). */
    private suspend fun refrescarSaldoSinRed() {
        val s = tableSession.current()?.takeIf { !it.isProvisional } ?: return
        val vId = venueId ?: return
        val epoch = generacion
        val leido = leerSaldoSinRed(vId, s)
        if (generacion == epoch && venueId == vId && tableSession.current()?.orderId == s.orderId) saldoSinRedDelServidor = leido
    }

    /** La lectura de la cuenta que puede volverse foto: se registra ANTES del GET (r4 #1) con la secuencia de la cola. */
    private class PedidoDeFoto(val lectura: com.avoqado.pos.core.data.sync.FotosDeMesas.Lectura, val seq: Long, val limpiaAlPedir: Boolean)

    /** (a) nada de la orden pendiente en ninguna cola ni en recuperación; (b) nada escribiéndose desde esta pantalla. */
    private suspend fun nadaPendiente(vId: String, s: TableSession.Active, detalle: OrderDetail? = _check.value): Boolean {
        val cobros = cobrosLocales ?: return false
        val ids = idsEnLaCola(s, detalle)
        return recuperandoBorrador == 0 && !hayMutacionEnVuelo &&
            syncOutbox.trabajoSinResolverDeLaOrden(vId, ids).intents == 0 && ids.none { cobros.hayPendiente(vId, it) }
    }

    private suspend fun pedirFoto(vId: String, s: TableSession.Active): PedidoDeFoto? {
        val fotos = fotos ?: return null
        val lectura = fotos.empezarLectura(s.idsDeLaOrden + s.tableId, vId)
        return try { PedidoDeFoto(lectura, syncOutbox.secuenciaActual(), nadaPendiente(vId, s)) }
        catch (e: kotlinx.coroutines.CancellationException) { fotos.terminarLectura(lectura); throw e }
        catch (_: Exception) { fotos.terminarLectura(lectura); null }
    }

    /** Al recibir: una cuenta no simple (c) borra la foto; si no, nace sólo con (a), (b), sin cobro abierto y si esta tablet la tomó. */
    private suspend fun tomarFoto(vId: String, s: TableSession.Active, detail: OrderDetail, pedido: PedidoDeFoto, sigueVigente: () -> Boolean) {
        val fotos = fotos ?: return
        try {
            if (motivoCuentaNoSimple(detail) != null) { fotos.invalidar(vId, s.orderId); return }
            if (!pedido.limpiaAlPedir || !nadaPendiente(vId, s, detail) || !sigueVigente()) return
            val snapshot = draftStore?.loadResolved(vId, s.orderId)?.takeIf { it.first == s.orderId }?.second ?: return
            if (!snapshot.tomadaAqui || tableSession.current()?.mode != TableSession.Mode.ORDERING) return
            val llaves = snapshot.rounds.keys + detail.items.mapNotNull { it.externalId?.split(":")?.takeIf { p -> p.size >= 3 && p[0] == "sync" }?.get(1) }
            val tomada = fotos.crearSi(com.avoqado.pos.core.data.sync.FotoDeMesa(vId, s.orderId, listOfNotNull(s.localOrderId), s.tableId, detail,
                pedido.seq, llaves.toList(), System.currentTimeMillis()), pedido.lectura)
            android.util.Log.d("📸 TableOrder", if (tomada) "Foto tomada de ${s.orderId} (seq ${pedido.seq})" else "Sin foto de ${s.orderId}: algo la ensució")
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        // Sin foto la mesa queda en gris sin internet: nunca se inventa un saldo.
        catch (e: Exception) { android.util.Log.w("🍽️ TableOrder", "No se pudo guardar la cuenta para cobrarla sin internet: ${e.message}") }
    }

    internal suspend fun motivoDePreCuentaAhora(): String? {
        val s = tableSession.current() ?: return PRE_CUENTA_SIN_LEER
        val vId = venueId
        val epoch = generacion
        val read = checkLoadGeneration
        val trabajo = leerTrabajo(s)
        if (tableSession.contextoActual() != contextoDeSesion || venueId != vId || tableSession.current() != s || generacion != epoch || checkLoadGeneration != read) {
            return "La cuenta se está actualizando. Intenta en un momento."
        }
        return motivoParaNoImprimirPreCuenta(printerService.getDefaultPrinter(PrinterRole.RECEIPT) != null,
            _check.value, s.orderId, cuentaAlDiaAqui, hayMutacionEnVuelo, trabajo)
    }

    private var pendingLines: List<PendingLine>
        get() = _pending.value
        set(value) { guardarPendientes(value) }

    /** Con su [grupo] en la misma escritura (hz:2eb4740a:D14): un cierre en medio no deja uno sin lo otro. `false` = el disco no dejó, y nada cambió. */
    private fun guardarPendientes(lineas: List<PendingLine>, grupo: GrupoDecidido? = null): Boolean =
        try { persistDraft(lineas, grupo = grupo); _pending.value = lineas; true }
        catch (_: Exception) { showError("No se pudo guardar la cuenta en este aparato", "Libera espacio e intenta de nuevo."); false }

    /** hz:2eb4740a:D14: (cuenta, con el grupo de qué cliente se decidió lo que falta por enviar). Se guarda con esos renglones: reabrir no decide de nuevo. */
    private var decididoPara by mutableStateOf<Pair<String, GrupoDecidido>?>(null)
    private val decidido: GrupoDecidido
        get() = decididoPara?.takeIf { it.first in tableSession.current()?.idsDeLaOrden.orEmpty() }?.second ?: GrupoDecidido()

    /** El grupo del cliente de esta cuenta, con el que entra lo nuevo. */
    val grupoDeLaCuenta: String? get() = decidido.grupoId

    /**
     * 🔴 DINERO (hz:2eb4740a:D14). La única puerta por la que lo que falta por enviar se vuelve a decidir, y sólo si el grupo es OTRO. Lo que ya
     * va en la ronda en vuelo no se toca: ya viaja con su precio, y el SERVIDOR sólo mueve lo que YA tiene cuando cambia el cliente. Un cambio
     * hecho aquí espera a la ronda ([turnos]); el de otro aparato puede llegar en medio, y entonces [finishDraftRound] decide lo que regresa.
     */
    private fun seguirAlGrupo(nuevo: GrupoDecidido) {
        val antes = decidido
        val orderId = tableSession.current()?.orderId ?: return
        if (nuevo == antes) return
        val lineas = if (nuevo.grupoId == antes.grupoId) _pending.value
            else _pending.value.map { if (vaEnLaRonda(it.item.id)) it else it.conElGrupo(nuevo.grupoId) }
        if (guardarPendientes(lineas, nuevo)) decididoPara = orderId to nuevo
    }

    private fun PendingLine.conElGrupo(grupoId: String?) = copy(item = ponAutomaticos?.alCambiarDeCliente(item, grupoId) ?: item)

    /**
     * Offline-first: rondas ya "enviadas" SIN red — impresas en cocina y
     * encoladas al outbox, esperando ack del replay ("Por sincronizar").
     */
    private val _queued = MutableStateFlow<List<PendingLine>>(emptyList())
    val queued: StateFlow<List<PendingLine>> = _queued.asStateFlow()

    /**
     * hz:a3cf9914:D15: los descuentos de la lista que ESTA cuenta tiene en la cola (fila → descuento): su renglón dice «Se aplicará al
     * sincronizar» y no se vuelve a tocar. Sale de la cola guardada, así que sigue ahí si se cerró la app; null = todavía no se lee.
     */
    private val _descuentosEnLaCola = MutableStateFlow<Map<String, String>?>(null)
    val descuentosEnLaCola: StateFlow<Map<String, String>?> = _descuentosEnLaCola.asStateFlow()
    private var cuentaDeLosDescuentos: String? = null
    /** Filas que ya no esperan (rechazadas, o confirmadas y con la cuenta ya releída): una lectura del disco que empezó antes no las revive. */
    private var descuentosSueltos = emptySet<String>()

    /**
     * Agrega lo que trae la cola guardada; nunca suelta: entre el acuse y la relectura la pantalla todavía enseña la cuenta sin el descuento,
     * y un toque más lo volvería a dar. Si la cola no se puede leer se queda lo que había (el envío la revisa otra vez).
     */
    private suspend fun leerDescuentosEnLaCola(vId: String, s: TableSession.Active) {
        val enLaCola = try { syncOutbox.descuentosEnLaCola(vId, idsEnLaCola(s)) }
        catch (e: CancellationException) { throw e } catch (_: Exception) { emptyMap() }
        if (s.orderId in tableSession.current()?.idsDeLaOrden.orEmpty())
            _descuentosEnLaCola.value = _descuentosEnLaCola.value.orEmpty() + (enLaCola - descuentosSueltos)
    }

    /**
     * hz:14c40593:D4: lo de [orden] en la cola y si tiene pagos preparados, leídos con ella: con esto se pinta «Separar» en gris. [deLasDos]:
     * también lo de la cuenta de la que salió, para «Deshacer separación» (null = no salió de ninguna, o no se pudo leer).
     */
    private class AlLeerla(val orden: String, val colas: EnLasColas, val preparados: Boolean, val deLasDos: EnLasColas?)
    private var alLeerla by mutableStateOf<AlLeerla?>(null)

    private var lecturasDeLoQueFrena = 0

    /** Se lanza varias veces seguidas: vale la última que EMPEZÓ, y sólo si es de la cuenta a la vista. */
    private suspend fun leerLoQueFrenaSeparar(vId: String, alPedirla: TableSession.Active) {
        val s = tableSession.current()?.takeIf { alPedirla.orderId in it.idsDeLaOrden } ?: return
        val esta = ++lecturasDeLoQueFrena
        val leido = AlLeerla(s.orderId, loSuyoEnLasColas(vId, s), hayPagosPreparados(vId, s.orderId), separadaDe?.let { enLasColas(vId, s, it) })
        if (esta == lecturasDeLoQueFrena) alLeerla = leido
    }

    /** Las filas y el efectivo de la cuenta, con todas sus llaves. La cola que no se puede leer no frena: al separar, el toque lo dice; al cancelar, decide el SERVIDOR. */
    private suspend fun loSuyoEnLasColas(vId: String, s: TableSession.Active): EnLasColas {
        val filas = try { syncOutbox.filasSinResolverDeLaOrden(vId, idsEnLaCola(s)) }
        catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
        return EnLasColas(filas, cobrosEnColaDeCobros(s)?.first ?: EfectivoDelPedido.NINGUNO)
    }

    /** Por qué «Separar en otra cuenta» y «Por producto» van en gris, con lo que ya se sabe. Al tocar se revisa otra vez, y todo. */
    internal val motivoParaNoSeparar: String? get() = alLeerla.let { leido ->
        val suyo = leido?.takeIf { it.orden == tableSession.current()?.orderId }
        motivoParaNoSeparar(_pending.value.isNotEmpty() || _isSending.value, suyo?.preparados == true, cambiosPorEntregar.value.isNotEmpty(),
            _check.value, suyo?.colas ?: EnLasColas(emptyList()))
    }

    /** H57: por qué «Cancelar cuenta» va en gris (al confirmar se lee otra vez). Al subir la cuenta cambia de id: vale lo leído con cualquiera. */
    internal val motivoParaNoCancelar: String? get() = motivoParaNoCancelar(loLeidoDeLasColas)
    /** H73: lo mismo para «Fusionar cuentas», que junta la otra en ésta. */
    internal val motivoParaNoFusionar: String? get() = motivoParaNoRecibirOtra(loLeidoDeLasColas)
    private val loLeidoDeLasColas: EnLasColas? get() = alLeerla?.takeIf { it.orden in tableSession.current()?.idsDeLaOrden.orEmpty() }?.colas

    /** Por qué «Deshacer separación» va en gris, igual que [motivoParaNoSeparar]. */
    internal val motivoParaNoDeshacer: String? get() {
        val s = tableSession.current() ?: return null
        val suyo = alLeerla?.takeIf { it.orden == s.orderId }
        return frenoParaDeshacer(s, suyo?.preparados == true, suyo?.deLasDos ?: EnLasColas(emptyList()), sinLeer = suyo?.deLasDos == null)
    }

    private fun frenoParaDeshacer(s: TableSession.Active, pagosPreparados: Boolean, colas: EnLasColas?, sinLeer: Boolean = false): String? =
        motivoParaNoDeshacer(_pending.value.isNotEmpty() || _isSending.value, pagosPreparados, cambiosPorEntregar.value.isNotEmpty(),
            _check.value?.separadaDe?.noSePuedeDeshacer, idsEnLaCola(s), colas, hayRed = hayConexionParaPagar || sinLeer)

    private fun soltarDescuentos(filas: Set<String>) {
        descuentosSueltos += filas
        _descuentosEnLaCola.value = _descuentosEnLaCola.value?.minus(filas)
    }

    /** Pendientes de sincronizar del outbox (badge global de la pantalla). */
    val outboxPending: StateFlow<Int> = syncOutbox.pendingCount
    /** hz:d8f737a3:D1: «Marcar resuelta» no manda acuse; la pantalla avisa cuando cambia lo rechazado. */
    val outboxRechazados: StateFlow<Int> get() = syncOutbox.rejectedCount

    init {
        // Offline-first: cuando el replay confirma intents de ESTA sesión, el
        // server ya absorbió las rondas — vaciamos "Por sincronizar" y
        // recargamos el cheque (server reconciliation). La promoción de la
        // sesión provisional la hace TableSyncCoordinator.
        viewModelScope.launch {
            syncOutbox.acks.collect { ack ->
                val ackEpoch = ack.contextoDeSesion ?: contextoDeSesion
                if (tableSession.contextoActual() != contextoDeSesion || ackEpoch != contextoDeSesion || venueId != venueDeSesion) return@collect
                val vId = venueId ?: return@collect
                val session = tableSession.current() ?: return@collect
                ponerAlDiaElAvisoDeLaCola() // hz:d8f737a3:D1: un rechazo puede llegar sin resultado
                if (ack.status == "REJECTED") {
                    soltarDescuentos(setOf(ack.id)) // se puede volver a dar
                    // hz:14c40593:D4: llega sin resultado. Si fue la separación de esta cuenta, lo que se había ido regresa a la vista.
                    // hz:0dc01bdd:D1: el tipo rechazado deja de valer, y lo que se debía también (casi siempre, otra caja la cobró).
                    if (ack.tipo == "UPDATE_DETAILS" && (ack.cuentas.isEmpty() || ack.cuentas.any { it in llavesDeSuTipo(session) }) || ack.tipo == "MERGE_ORDERS" || ack.tipo == "SPLIT_ORDER" && (separados.isNotEmpty() || separadaAqui != null)) loadCheck()
                    else viewModelScope.launch { leerLoQueFrenaSeparar(vId, session) } // lo rechazado ya no se espera para separar
                }
                // hz:fa553db3:D1: lo de cocina es del producto, no de la cuenta (como en TableSyncCoordinator): releerla por eso tumbaba el
                // cobro que «Liberar y cobrar» estaba abriendo.
                if (ack.tipo == com.avoqado.pos.core.data.sync.SyncIntentTypes.KDS_ITEM_PROGRESS ||
                    ack.tipo == com.avoqado.pos.core.data.sync.SyncIntentTypes.KDS_TICKET_MARK) return@collect
                val result = ack.result ?: return@collect
                val ackOrder = result["orderId"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                val localRef = result["localOrderId"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                val nacida = com.avoqado.pos.core.data.sync.cuentaNacida(result)
                val nacioEsta = nacida != null && (nacida.local in session.idsDeLaOrden || nacida.real in session.idsDeLaOrden)
                if (nacioEsta || ackOrder in session.idsDeLaOrden || localRef in session.idsDeLaOrden) {
                    marcarCambio()
                    if (ack.errorCode == com.avoqado.pos.core.data.sync.SyncOutbox.LOCAL_DRAFT_RECOVERY_FAILED) {
                        draftRecoveryFailed = true
                        showError("No se pudo recuperar la cuenta guardada", "No se borró. Reabre la cuenta para intentarlo de nuevo.")
                        return@collect
                    }
                    if (!ack.isAcked) return@collect
                    rondasConfirmadas += ack.id
                    if (ack.tipo != com.avoqado.pos.core.data.sync.SyncIntentTypes.PAY_CASH) cuentaAparteDelAcuse(ack.id, result, session)
                    if (nacida != null) {
                        tableSession.promoteProvisional(vId, nacida.local, nacida.real, nacida.folio, nacida.version, ackEpoch)
                        if (tableSession.contextoActual() != contextoDeSesion || venueId != vId) return@collect
                        if (nacioEsta) restoreDraft(vId, tableSession.current() ?: session, force = true)
                    }
                    aplicarPreciosCobrados(ack.id, cambiosDePrecioDelAcuse(result))
                    // The ack triggers a refresh; only matching lines in the full check retire the local amount.
                    loadCheck()
                    // 27c (11-nov): «cambios sin sincronizar» se quedaba junto a «Pagar $90.00» ya sincronizado. Se quita ESE aviso
                    // (no otro, Codex r2) cuando ESTA cuenta ya no tiene nada en la cola (la fila se guarda antes del acuse).
                    if (_blockedNotice.value?.startsWith("Esta mesa tiene cambios sin sincronizar") == true &&
                        tableSession.current()?.let { leerTrabajo(it) }?.intents == 0) invalidateBlockedNotice()
                }
            }
        }
    }

    init {
        // D19 + D17 (16-nov): con la pantalla de la mesa abierta, una caída del internet no hacía releer la cuenta: seguía «al día» y
        // «Pagar» tomaba el camino con internet (cola de COBROS: sin aviso del cobro de más ni mesa libre). Con el piloto, cuando cambia
        // «alguien contesta» (red del aparato y el ping o la salud, `sinRespuesta`: sólo un fallo de transporte, nunca un 5xx de otra
        // pantalla, Codex r3 #1) la vuelve a pedir. Eso sólo DISPARA la lectura; decide su respuesta (`bandera-de-conexion-vieja-no-decide-
        // el-texto`): sin respuesta deja de estar al día y «Pagar» va por la cola de mesas, como al salir y volver a entrar; con respuesta
        // (la red que volvió) vuelve a estar al día. Sin piloto no se relee: bloquearía el efectivo de hoy.
        if (fotos != null) viewModelScope.launch {
            combine(connectivityMonitor.isConnected, connectivityMonitor.sinRespuesta) { red, nadie -> red && !nadie }
                .distinctUntilChanged().drop(1).collect {
                    val s = tableSession.current()
                    if (pilotoSinRed && s != null && !s.isProvisional && s.mode == TableSession.Mode.ORDERING && !hayMutacionEnVuelo &&
                        tableSession.contextoActual() == contextoDeSesion && venueId == venueDeSesion) loadCheck()
                }
        }
    }

    /** Selected course slot (null = "Inmediato"). New grid picks land here. */
    private val _selectedCourse = MutableStateFlow<String?>(null)
    val selectedCourse: StateFlow<String?> = _selectedCourse.asStateFlow()

    /** "Más platos": extra slots beyond the base list ("Plato 5", "Plato 6"...). */
    private val _extraCourses = MutableStateFlow<List<String>>(emptyList())
    val extraCourses: StateFlow<List<String>> = _extraCourses.asStateFlow()

    val availableCourses: StateFlow<List<com.avoqado.pos.pos.data.model.ServiceCourseSnapshot>> = serviceCoursesRepository?.courses
        ?: MutableStateFlow(com.avoqado.pos.pos.data.model.ServiceCourseSnapshot.DEFAULTS)
    val courseNotice: StateFlow<String?> = serviceCoursesRepository?.notice ?: MutableStateFlow(null)
    private fun selectedSnapshot() = availableCourses.value.firstOrNull { it.label == _selectedCourse.value }
        ?: availableCourses.value.firstOrNull { it.kind == "IMMEDIATE" && _selectedCourse.value == null }

    fun refreshServiceCourses() {
        val id = venueId ?: return
        viewModelScope.launch { serviceCoursesRepository?.refresh(id) }
    }

    fun addPromotion(promotion: com.avoqado.pos.pos.data.model.Promotion, selections: Map<String, String>, times: Map<String, com.avoqado.pos.pos.data.model.ServiceCourseSnapshot>,
        extras: Map<String, List<com.avoqado.pos.pos.data.model.SelectedModifier>> = emptyMap(),
        piezasConExtras: Set<String> = emptySet(),
    ): Boolean {
        if (cuentaCerrada()) return false
        if (readOnlyCheck.value || _isSending.value) return false
        val chosen = com.avoqado.pos.pos.presentation.promotions.opcionesElegidas(promotion, selections) ?: return false
        if (chosen.any { times[it.grupo.id] == null }) return false
        val importes = com.avoqado.pos.pos.presentation.promotions.importesDePromocion(promotion, chosen)
        val instance = java.util.UUID.randomUUID().toString()
        val agregadoEn = java.time.Instant.now().toString()
        val lines = chosen.mapIndexed { index, selection ->
            val snapshot = times.getValue(selection.grupo.id)
            val product = productsRepository.products.value.firstOrNull { it.id == selection.opcion.productId }
            PendingLine(CartItem(
                type = CartItemType.ProductItem(selection.opcion.productId), name = selection.opcion.productName.ifBlank { promotion.name },
                subtitle = "${promotion.name} · ${snapshot.label}", quantity = selection.opcion.quantity.coerceAtLeast(1),
                unitPrice = com.avoqado.pos.pos.presentation.promotions.unitarioDePromocion(importes[index], selection.opcion.quantity.coerceAtLeast(1)),
                importeDelCombo = importes[index],
                categoryId = product?.let { categoriaDelCatalogo(it) }, imageUrl = product?.imageUrl,
                selectedModifiers = if (selection.grupo.id in piezasConExtras) extras[selection.grupo.id].orEmpty() else emptyList(), comboConExtras = selection.grupo.id in piezasConExtras,
                promotionInstanceId = instance, promotionId = promotion.id, promotionName = promotion.name,
                promotionGroupId = selection.grupo.id, promotionOptionId = selection.opcion.id, promotionAddedAt = agregadoEn, serviceCourse = snapshot,
            ), course = snapshot.legacyCourse)
        }
        pendingLines = _pending.value + lines
        _selectedCourse.value = lines.firstOrNull()?.course
        return lines.all { added -> _pending.value.any { it.item.id == added.item.id } }
    }

    private val _hideSent = MutableStateFlow(false)
    val hideSent: StateFlow<Boolean> = _hideSent.asStateFlow()

    private val _isSending = MutableStateFlow(false)
    val isSending: StateFlow<Boolean> = _isSending.asStateFlow()

    private val _actionMessage = MutableStateFlow<String?>(null)
    val actionMessage: StateFlow<String?> = _actionMessage.asStateFlow()

    /** hz:dcc82294:D6: lo que esta mesa dice de [TableSession.avisos]. */
    private val lector = com.avoqado.pos.tables.data.LectorDeAvisos(tableSession.avisos)
    val numeroDelMensaje: StateFlow<Int> get() = lector.numero

    /** «La cuenta cambió: revisa los puntos.» tras un 409 del candado de la oferta; null = nada que avisar. Va antes de los `init`: [decirLoPendiente]
     *  corre al nacer la pantalla. */
    private val _avisoDelCanje = MutableStateFlow<String?>(null)
    private val lectorDeLaVentana = com.avoqado.pos.tables.data.LectorDeAvisos(tableSession.avisos)
    val avisoDelCanje: StateFlow<String?> = _avisoDelCanje.asStateFlow()

    /** Lo que falta por leer de ESTA cuenta: se tocó antes de salir y volver a entrar, o se tapó con otro mensaje o con otra cuenta. */
    private fun decirLoPendiente() {
        if (_actionMessage.value != null || tableSession.contextoActual() != contextoDeSesion || venueId != venueDeSesion) return
        if (_avisoDelCanje.value != null) return // «Recompensas» lo está diciendo ([cerrarRecompensas])
        val ids = tableSession.current()?.idsDeLaOrden ?: return
        val falta = lector.pendiente { it.venueId == venueDeSesion && it.orderId in ids } ?: return
        poner(falta.texto, error = falta.esRechazo, sinRed = !falta.esRechazo, dice = falta.avisos)
    }

    /** La pantalla vuelve a verse: lo que decía ya se leyó en otra, o ya subió (hz:dcc82294:D6). */
    private fun quitarLoQueSobra() { if (lector.yaSobra()) { borrarMensaje(); decirLoPendiente() } }

    /** El mensaje de la pantalla. [dice] = los avisos que se leen en él: los del gesto que habla, si habla uno. */
    private fun poner(texto: String, error: Boolean = false, sinRed: Boolean = false, hint: String? = null,
        dice: Set<com.avoqado.pos.tables.data.AvisosDeMesa.Aviso> = lector.mios()) {
        lector.seDice(dice)
        _actionMessage.value = texto
        _actionIsError.value = error
        _mensajeSinRed.value = texto.takeIf { sinRed }
        _actionHint.value = hint
    }

    /**
     * «Café bajó de precio: ahora cuesta $15.00.»: lo que el SERVIDOR cobró distinto de lo que mostró la tableta. Va aparte de
     * [actionMessage] porque llega solo: espera a que se quite el que se está leyendo, y dos rondas confirmadas juntas se suman.
     */
    private val _avisoDePrecio = MutableStateFlow<String?>(null)
    val avisoDePrecio: StateFlow<String?> = _avisoDePrecio.asStateFlow()
    fun descartarAvisoDePrecio() { _avisoDePrecio.value = null }

    private val venueId: String? get() = secureStorage.venueId

    companion object {
        /** D5 · B2b: el código del piloto «mesas sin red» (espejo EXACTO de la `Feature` del SERVIDOR). */
        const val CODIGO_PILOTO_SIN_RED = com.avoqado.pos.core.data.sync.FotosDeMesas.CODIGO_PILOTO

        /** D19 (Codex r4): lo más que «Pagar» espera a una relectura en vuelo antes de cobrar con lo que sabe la tablet. */
        internal const val ESPERA_DE_LA_RELECTURA_MS = 15_000L

        /** hz:14c40593:D4: lo más que «Separar y cobrar» espera a que suba lo que la cuenta ya tenía en la cola. */
        internal const val ESPERA_PARA_SUBIR_MS = 10_000L

        /** Base slots, always visible in the pending card (Square-style). */
        val BASE_COURSES: List<String?> = listOf(null, "Aperitivos", "Principales", "Postres")

        /** La ronda se guardó, pero el aparato no tiene red; la impresión se confirma aparte. */
        const val MENSAJE_RONDA_SIN_CONEXION = "Sin conexión — ronda guardada; se sincronizará sola"

        /** hz:14c40593:D4: hay red, pero la separación de esta cuenta todavía no sube y la ronda va detrás de ella. El mismo texto que la TPV. */
        const val MENSAJE_RONDA_TRAS_SEPARAR = "Ronda guardada: sale en cuanto suba la separación."

        /**
         * El aparato SÍ tiene red, pero el server respondió algo que no confirma ni descarta la ronda
         * (409 por CAS perdido, cualquier 5xx, o un error que no es HTTP) — `addItemsToOrder` no es
         * transaccional y pudo dejar filas escritas (Task 7 review, 2026-09-28). Nunca "Sin conexión"
         * aquí: sería decirle al mesero algo que no está pasando.
         */
        const val MENSAJE_RONDA_INCIERTA = "No se pudo confirmar la ronda — se guardó; se reintentará sola"

        /** El 400 «Cannot add items to a paid order» (QA 3.4, Sunmi D3): otro aparato ya cobró la mesa. */
        const val MENSAJE_RONDA_CUENTA_COBRADA = "Esta cuenta ya se cobró en otro aparato. La ronda no se envió."

        /** D16: la ronda YA está en la cola, pero la mesa cambió a media escritura (su saldo queda en gris). Nunca «intenta de nuevo». */
        const val RONDA_GUARDADA_MESA_CAMBIO = "Ronda guardada, pero la mesa cambió mientras se guardaba. Revisa la cuenta antes de cobrar."

        /** D55: un renglón que «Enviar» ya está mandando no se quita ni se cambia hasta que termine (D16: sólo «Enviar» decide). */
        const val RENGLON_EN_VUELO = "Ya se está enviando a cocina. Espera a que termine para cambiarlo."

        /** hz:61702e3d:D4: «Pagar» gris con productos por enviar. Se va solo cuando ya no queda nada por enviar. */
        const val PRIMERO_ENVIA_PARA_COBRAR = "Primero envía los productos a cocina. Toca «Enviar» y después podrás cobrar."

        /** hz:61702e3d:D4: «Pagar» gris mientras «Enviar» va en camino (red lenta). Se va solo al terminar el envío. No promete el cobro:
         *  la ronda puede rechazarse o quedar en la cola (Codex r1 #3). */
        const val PAGAR_EN_VUELO = "Ya se está enviando a cocina. Espera a que termine para cobrar."

        /** D16: la ronda no entró a la cola y el disco no dejó deshacerla: sigue en el borrador y se manda sola al reabrir. */
        const val RONDA_SE_RECUPERA_AL_REABRIR = "No se pudo terminar de guardar la ronda. No la vuelvas a enviar: se manda sola al reabrir la cuenta."

        /** Presupuesto corto de la ronda EN LÍNEA (spec 2026-09-27 §5, H2): el mismo que la ruta del dinero. */
        const val PRESUPUESTO_RONDA_MS = 15_000L

        /** Leer la versión fresca de la cuenta tras un 409. */
        const val PRESUPUESTO_VERSION_MS = 5_000L

        /**
         * nac50984 (0199df): la ronda sin red cayó en otra cuenta. hz:cf2c4372:D1: el SERVIDOR también la manda ahí cuando otra caja juntó
         * o separó la cuenta (no sólo cuando la cobró): el aviso no dice el porqué.
         */
        fun textoDeCuentaAparte(folio: String?): String =
            "La ronda quedó en " + (folio?.takeIf { it.isNotBlank() }?.let { "la cuenta #$it" } ?: "otra cuenta") + ". Ábrela desde el plano."

        /** hz:cf2c4372:D1: el SERVIDOR confirmó la ronda, pero la cuenta leída después ya no la trae (otra caja la juntó, separó o anuló). */
        const val RONDA_EN_OTRA_CUENTA = "La ronda ya está guardada, pero ya no está en esta cuenta: otra caja la movió o la anuló."

        fun mensajeComandaNoSalio(estaciones: List<String>): String = "No salió la comanda de: ${estaciones.joinToString(", ")}"

        const val PISTA_COMANDA_REINTENTO = "Se vuelve a intentar sola cuando la impresora responda."
        const val PISTA_COMANDA_SIN_IMPRESORA = com.avoqado.pos.printing.data.ReintentoDeComanda.CAUSA_SIN_IMPRESORA

        /** Qué pasa con la comanda que no salió: se vuelve a imprimir, le llega sola a su pantalla (hz:74e85c6b:D2) o falta una impresora. */
        fun pistaDeComanda(estado: com.avoqado.pos.printing.data.EstadoDeComanda.NoSalio): String = when {
            estado.trabajo != null -> PISTA_COMANDA_REINTENTO
            estado.causa == com.avoqado.pos.printing.data.ReintentoDeComanda.CAUSA_SU_PANTALLA -> com.avoqado.pos.printing.data.ReintentoDeComanda.CAUSA_SU_PANTALLA
            else -> PISTA_COMANDA_SIN_IMPRESORA
        }

        /**
         * D16 (2.ª pasada con aparatos, B9): «No salió la comanda de: …» pide una acción (avisar a cocina); en los 2.2 s de un aviso
         * cualquiera no da tiempo de leerlo. El de la comanda se queda 60 s (se cierra antes tocando fuera); los demás, como siempre.
         */
        fun duracionDelAvisoDeError(pista: String?, mensaje: String = ""): Long = when {
            pista == PISTA_COMANDA_REINTENTO || com.avoqado.pos.printing.data.ReintentoDeComanda.faltaImpresora(pista) -> AVISO_DE_COMANDA_MS
            // hz:d8f737a3:D3 (visto en la SAMSUNG): un rechazo largo del SERVIDOR (p. ej. «Esta cuenta ya recibió un pago… Cóbrala a su
            // nombre…», ~190 letras) no se alcanza a leer en 2.2 s. Ni en 5 s el de la cuenta con un abono (163 letras, hz:15ec4b14:D12).
            mensaje.length > AVISO_LARGO_LETRAS -> maxOf(AVISO_DE_DESCUENTOS_QUITADOS_MS, tiempoDeLeer(mensaje))
            else -> 2_200L
        }
        /** 70: «La cuenta cambió mientras se autorizaba. Revísala y pide el PIN otra vez.» tiene 73 y en 2.2 s no se leía (hz:1c2e2347:D7). */
        const val AVISO_LARGO_LETRAS = 50 // hz:dcc82294:D6: «Mesa 4: No se pudo asignar la cuenta: La cuenta ya está pagada» tiene 62
        const val AVISO_DE_COMANDA_MS = 60_000L

        /**
         * hz:d8f737a3:D3 (visto en la SAMSUNG): el aviso de lo que quitó el cambio de clienta es una frase con el nombre del descuento;
         * en el 1.6 s de siempre no se alcanza a leer. Ése se queda 5 s; los demás éxitos, como siempre.
         */
        fun duracionDelAvisoDeExito(mensaje: String): Long =
            if (com.avoqado.pos.tables.domain.esAvisoDeDescuentosQuitados(mensaje)) AVISO_DE_DESCUENTOS_QUITADOS_MS else 1_600L
        const val AVISO_DE_DESCUENTOS_QUITADOS_MS = 5_000L

        /**
         * hz:bddf63f4:D1: el aviso del producto que marcaba 0 y el de la ronda que el mesero acaba de mandar no le quitan la pistola a la
         * cuenta. Los demás (la comanda que no salió, un rechazo) se leen antes de seguir, como siempre (Codex r10).
         */
        fun dejaSeguirLaPistola(mensaje: String): Boolean = mensaje.startsWith("⚠️ \"") && mensaje.endsWith(AVISO_DE_AGOTADO) ||
            mensaje.startsWith(RONDA_ENVIADA) || mensaje.startsWith(COMANDA_REGISTRADA) || mensaje == MENSAJE_RONDA_SIN_CONEXION ||
            mensaje == MENSAJE_RONDA_TRAS_SEPARAR
        const val AVISO_DE_AGOTADO = "marcaba 0 — se agregó, revisa tus existencias"
        const val RONDA_ENVIADA = "Ronda enviada a cocina — "
        const val COMANDA_REGISTRADA = "Comanda registrada — "
        const val ESPERA_DEL_TIPO_MS = 3_000L
    }

    // MARK: - Check (server truth)

    private var draftRouting: Map<String, com.avoqado.pos.printing.routing.PrintConfig> = emptyMap()
    private fun persistDraft(lines: List<PendingLine> = _pending.value, rounds: Map<String, List<PendingLine>> = draftRounds, detail: OrderDetail? = null,
        routing: Map<String, com.avoqado.pos.printing.routing.PrintConfig> = emptyMap(), tomadaAqui: Boolean = false, tipo: TipoVisto? = null,
        grupo: GrupoDecidido? = null) { // [detail]: recién leída
        check(!draftRecoveryFailed) { "No se pudo recuperar la cuenta guardada" }
        val scope = draftScope ?: return
        val snapshot = draftStore?.save(scope.first, scope.second, lines, rounds,
            detail ?: chequeLeido?.takeIf { it.id == scope.second }, preparationRouting = routing, tomadaAqui = tomadaAqui, tipoVisto = tipo, grupo = grupo)
        draftDates = snapshot?.createdAtLocal ?: emptyMap()
        draftRouting = snapshot?.preparationRouting ?: emptyMap()
    }
    /**
     * @param confirmadasAntesDeLeer hz:cf2c4372:D1: las rondas que el SERVIDOR confirmó ANTES de pedir [detail], sólo cuando [detail] es
     * una lectura fresca de ESTA cuenta (`loadCheck`). Con la cuenta guardada en disco va vacía: esa foto puede ser de antes del ACK.
     */
    private fun reconcileDraftRounds(detail: OrderDetail, confirmadasAntesDeLeer: Set<String> = emptySet()) {
        val acknowledged = detail.items.mapNotNull { it.externalId }.toSet()
        val separadas = idos // hz:14c40593:D4: se fueron a la cuenta que este aparato separó: no las movió otra caja
        var avisarOtraCuenta = false
        var fallaDelDisco = false
        draftRounds.toMap().forEach { (key, lines) ->
            if (lines.isEmpty()) return@forEach
            val llaves = com.avoqado.pos.tables.data.stampTableRoundLines(lines, key).map { it.externalId }
            // hz:cf2c4372:D1: confirmada por el SERVIDOR antes de una lectura fresca de esta cuenta que no la trae entera: otra caja la
            // juntó, separó o anuló, y el ACK no nombró dónde quedó. Está guardada una sola vez allá; aquí ya no se suma ni se reenvía.
            val enOtraCuenta = key in confirmadasAntesDeLeer && !llaves.all { it in acknowledged }
            if (llaves.all { it in acknowledged } || enOtraCuenta) {
                recordarLoRetenido(key, lines, detail)
                val quitada = finishDraftRound(key)
                _queued.value = _queued.value.filterNot { it.externalId?.startsWith("sync:$key:") == true }
                if (!quitada) fallaDelDisco = true
                else if (enOtraCuenta && llaves.none { it in acknowledged || it in separadas }) avisarOtraCuenta = true
            }
        }
        // Codex r1 #2 y r2 #1: si el disco no dejó quitar alguna ronda, se queda el aviso de ese fallo.
        if (avisarOtraCuenta && !fallaDelDisco) showMessage(RONDA_EN_OTRA_CUENTA)
    }
    private suspend fun stageDraftRound(vId: String, orderId: String, key: String, lines: List<PendingLine>) {
        val config = if (draftStore != null && lines.any { it.item.serviceCourse?.preparationVersion == 1 })
            com.avoqado.pos.tables.data.compactRoundPreparationConfig(lines, printConfigRepository.savedConfig(vId)) else null
        check(secureStorage.venueId == vId && tableSession.current()?.orderId == orderId) { "Cambió la sucursal o la cuenta" }
        if (draftScope == null) draftScope = vId to orderId
        val next = draftRounds + (key to lines)
        // D5 · B2b: esta tablet le manda una ronda ⇒ es la que la tomó (sólo ella la cobra sin internet).
        persistDraft(rounds = next, routing = config?.let { mapOf(key to it) }.orEmpty(), tomadaAqui = true)
        draftRounds = next
    }
    /** @return `false` si el disco no dejó quitar la ronda: sigue en el borrador y se encola con SU llave al reabrir. */
    private fun finishDraftRound(key: String, keepPending: Boolean = false): Boolean {
        val lines = draftRounds[key].orEmpty()
        val ids = lines.map { it.item.id }.toSet()
        val next = when {
            !keepPending -> _pending.value.filterNot { it.item.id in ids }
            // hz:2eb4740a:D14: cambió el cliente mientras viajaba: lo que regresa se decide con el de ahora.
            grupoDeLaCuenta != grupoAlEnviar -> _pending.value.map { if (it.item.id in ids) it.conElGrupo(grupoDeLaCuenta) else it }
            else -> _pending.value
        }
        return try {
            persistDraft(next, draftRounds - key)
            draftRounds = draftRounds - key; _pending.value = next
            true
        } catch (_: Exception) {
            // D16: la ronda sigue guardada, así que sus renglones no pueden quedar también «por enviar» (otro «Enviar» la duplicaría).
            sacarDePendientes(lines)
            showError("No se pudo actualizar la cuenta guardada", "Se recuperará con la misma llave al reabrir.")
            false
        }
    }

    /**
     * D16 (`hz:e5ee98bc:D16`): los renglones de una ronda que ya está en la cola o en el servidor dejan de estar «por enviar», aunque
     * el disco falle: el disco ya los tiene en su ronda desde [stageDraftRound], y otro «Enviar» los mandaría con otra llave.
     */
    private fun sacarDePendientes(lines: List<PendingLine>) {
        val ids = lines.map { it.item.id }.toSet()
        _pending.value = _pending.value.filterNot { it.item.id in ids }
    }

    /**
     * D16: ¿la ronda va a subir? Se le pregunta a la cola tras un error o una cancelación, sin cancelarse. Sí, si su fila está viva
     * (o ni eso se puede leer: reintentar con otra llave sería la ronda doble, y el borrador la encola con SU llave al reabrir). No, si
     * no hay fila o el SERVIDOR ya la rechazó (una fila rechazada nunca sube): entonces se deshace y el mesero puede volver a enviar.
     * Nadie más escribe esta ronda mientras viaja ([rondaEnVuelo]), así que la respuesta no cambia antes de actuar.
     */
    private suspend fun rondaVaASubir(key: String): Boolean = withContext(NonCancellable) {
        try { syncOutbox.observarEstado(key).first().let { it != null && it != com.avoqado.pos.core.data.local.database.SyncIntentEntity.STATUS_REJECTED } }
        catch (_: Exception) { true }
    }

    /** D16: se cerró la pantalla a media escritura. Si la ronda va a subir su comanda sale igual; si no, vuelve a «por enviar». */
    private suspend fun alCancelarLaRonda(vId: String, session: TableSession.Active, lines: List<PendingLine>, key: String) =
        withContext(NonCancellable) {
            if (rondaVaASubir(key)) printRoundComandas(vId, session, lines, refreshFloor = false, servidorLaTiene = false, roundKey = key)
            else finishDraftRound(key, keepPending = true)
        }
    private fun restoreDraft(vId: String, session: TableSession.Active, force: Boolean = false) {
        var scope = vId to session.orderId
        if (draftStore == null) return
        // hz:14c40593:D4: lo separado lo guarda el repositorio (junto con la cuenta nueva); la pantalla lo recoge al volver a leer.
        if (!force && draftScope == scope) return ponerSeparados(runCatching { draftStore?.load(vId, session.orderId)?.separados }.getOrNull() ?: separados)
        try {
            val (canonicalId, snapshot) = draftStore.loadResolved(vId, session.orderId)
            if (canonicalId != session.orderId) {
                tableSession.promoteProvisional(session.orderId, canonicalId, snapshot.cachedCheck?.orderNumber, snapshot.cachedCheck?.version ?: session.version)
                scope = vId to canonicalId
            }
            val restoredSession = tableSession.current() ?: session
            draftRecoveryFailed = false
            draftScope = scope; draftRounds = snapshot.rounds; draftDates = snapshot.createdAtLocal
            draftRouting = snapshot.preparationRouting
            separados = snapshot.separados; separadaAqui = snapshot.separadaDe
            tipoVisto = snapshot.tipoVisto?.let { canonicalId to it }
            decididoPara = canonicalId to (snapshot.grupo ?: GrupoDecidido())
            ponerCheque(snapshot.cachedCheck?.takeIf { it.id == canonicalId })
            // D16: la ronda que «Enviar» está guardando es SUYA (ver [rondaEnVuelo]): sus productos siguen en pantalla hasta su desenlace,
            // ni se pinta «Por sincronizar» ni se recupera aquí. Su desenlace la encola o la deshace.
            val enVuelo = rondaEnVuelo?.takeIf { it in snapshot.rounds }
            val idsEnVuelo = enVuelo?.let { k -> snapshot.rounds.getValue(k).map { it.item.id }.toSet() }.orEmpty()
            _pending.value = _pending.value.filter { it.item.id in idsEnVuelo } + snapshot.pending
            chequeLeido?.let { reconcileDraftRounds(it) }
            val ordered = draftRounds.entries.filter { it.key != enVuelo }.sortedBy { snapshot.createdAtLocal[it.key] ?: 0L }
            _queued.value = rondasALaVista()
            // D5 · B2b (r4 #3): mientras se re-encola el borrador, el saldo sin red queda en gris y no se toma foto.
            recuperandoBorrador++
            viewModelScope.launch {
                val confirmadasAlReabrir = mutableSetOf<String>()
                try { for ((key, lines) in ordered) {
                    if (draftScope != scope || venueId != vId) break
                    try {
                        when (syncOutbox.observarEstado(key).first()) {
                            // Retire the draft only after its lines are present in the check (or a fresh read after this ACK lacks them).
                            "ACKED" -> { rondasConfirmadas += key; confirmadasAlReabrir += key }
                            "REJECTED" -> showError("Una ronda guardada necesita revisión", "Abre la cola de sincronización para ver el motivo.")
                            "HELD" -> syncOutbox.soltar(vId, key)
                            null -> {
                                // D29 (Codex r1): el gerente pudo marcarla resuelta después de leer el borrador. El descarte la saca
                                // del disco ANTES de borrar su fila: sin fila y fuera del borrador en disco, ya no se vuelve a encolar.
                                if (draftStore.load(vId, scope.second).rounds[key] == null) continue
                                val requests = com.avoqado.pos.tables.data.buildTableRoundRequests(lines.map { it.item }, lines.associate { it.item.id to it.course }, lines.associate { it.item.id to it.seat })
                                syncOutbox.enqueue(vId, com.avoqado.pos.core.data.sync.SyncIntentTypes.ADD_ITEMS,
                                    payloadDeRonda(restoredSession, RondaConLlave.conLlaves(requests, key)), id = key, createdAtLocal = draftDates[key])
                            }
                            else -> Unit
                        }
                    } catch (_: Exception) { showError("No se pudo recuperar la cuenta guardada", "No se borró. Reabre la cuenta para intentarlo de nuevo.") }
                } } finally { recuperandoBorrador-- }
                // hz:cf2c4372:D1 (Codex r1 #1): la lectura que abrió la mesa se pidió antes de saber que esta ronda ya estaba confirmada, así
                // que no la puede retirar. Una lectura nueva sí (si su cuenta ya no la trae, quedó en otra). Sólo si alguna sigue en el
                // borrador (Codex r2 #2: si ya salió, releer sólo movería la revisión de la cuenta con «Pagar» abierto).
                if (confirmadasAlReabrir.any { it in draftRounds } && draftScope == scope && venueId == vId && tableSession.current()?.orderId == scope.second) loadCheck()
            }
        } catch (_: Exception) { draftRecoveryFailed = true; showError("No se pudo recuperar la cuenta guardada", "No se borró. Reabre la cuenta para intentarlo de nuevo.") }
    }

    /** hz:14c40593:D4: la última lectura de la cuenta que pidió [loadCheck], también la del disco: quien va a cobrar la espera. */
    private var leyendoLaCuenta: Job? = null

    /** Espera la lectura en camino, y la que la reemplace. A lo más [ESPERA_DE_LA_RELECTURA_MS]. */
    private suspend fun esperarLaLectura() = withTimeoutOrNull(ESPERA_DE_LA_RELECTURA_MS) {
        do { val esta = leyendoLaCuenta; esta?.join() } while (esta !== leyendoLaCuenta)
    }

    fun loadCheck() {
        if (tableSession.contextoActual() != contextoDeSesion || venueId != venueDeSesion) return
        var session = tableSession.current() ?: return
        val generation = ++checkLoadGeneration
        val generacionAlSalir = generacion
        _chequeAlDia.value = false
        // El saldo de puntos es de la cuenta que se está releyendo: se olvida y cualquier lectura en vuelo (de esta u otra cuenta) se
        // descarta; al llegar la cuenta al día se lee el suyo (Codex android r7 #3 y #6).
        olvidarLealtad()
        // Un GET nuevo todavía no acredita el cargo anterior, incluso si falla la lectura o el disco.
        tableSession.cambiar { it.copy(serviceChargeCents = 0) }
        venueId?.let { restoreDraft(it, session) }
        if (cuentaDeLosDescuentos !in session.idsDeLaOrden) _descuentosEnLaCola.value = null // los de otra cuenta no dicen nada de ésta
        cuentaDeLosDescuentos = session.orderId
        venueId?.let { v -> val s = session; viewModelScope.launch { leerTipos(v, s); leerDescuentosEnLaCola(v, s); leerLoQueFrenaSeparar(v, s); seguirAlGrupoDeLaCola(v, s) } } // en paralelo: la cuenta no espera al disco
        if (draftRecoveryFailed) { _chequeAlDia.value = false; _isLoadingCheck.value = false; return }
        session = tableSession.current() ?: return
        // Sesión provisional (mesa abierta offline): la orden aún no existe en
        // el server — no hay cheque que cargar ni error que mostrar. El panel
        // vive de pending + queued hasta que el ack promueva la sesión.
        if (session.isProvisional) {
            _chequeAlDia.value = false
            // hz:14c40593:D4: la que se separó sin red trae sus productos guardados; los de otra cuenta no se quedan a la vista.
            if (chequeLeido?.id != session.orderId) ponerCheque(null)
            leyendoLaCuenta = viewModelScope.launch { saldoSinRedDeDisco(); leerTrabajo(session) }
            _isLoadingCheck.value = false
            return
        }
        val vId = venueId ?: return
        leyendoLaCuenta = viewModelScope.launch {
            // Codex r5: lecturas encimadas (una conexión que va y viene) no renuevan la espera: cuenta desde que empezó a cargar.
            if (!_isLoadingCheck.value) lecturaEnVueloDesdeMs = relojMs()
            _isLoadingCheck.value = true
            // D45: cómo estaban los cobros de la cuenta en la cola de COBROS al pedirla; si cambian después, esta lectura no sirve para cobrar.
            val firmaAlLeer = cobrosEnColaDeCobros(session)?.second
            // D5 · B2b: con el piloto, la lectura se registra antes del GET (sin cobro abierto) y puede volverse foto limpia.
            val pedido = if (pilotoSinRed && session.mode == TableSession.Mode.ORDERING) pedirFoto(vId, session) else null
            val confirmadasAlPedir = rondasConfirmadas // las que se confirmen con esta lectura en camino no las acredita ella
            val separandose = if (separados.isEmpty()) null else separacionesEnCamino(vId, session)
            val alPedir = alPedirLaCuenta(vId)
            val pedidaEnMs = relojMs()
            try { repository.getOrderDetail(vId, session.orderId).fold(
                onSuccess = { detail ->
                    if (tableSession.contextoActual() != contextoDeSesion || generation != checkLoadGeneration || generacionAlSalir != generacion || hayMutacionEnVuelo || venueId != vId || tableSession.current()?.orderId != session.orderId || detail.id != session.orderId) return@fold
                    try { persistDraft(detail = detail) }
                    catch (_: Exception) {
                        draftRecoveryFailed = true
                        showError("No se pudo guardar la cuenta en este aparato", "Libera espacio y reabre la cuenta antes de cobrar.")
                        return@fold
                    }
                    ponerCheque(detail)
                    // Sólo la cuenta leída dice con qué otras llaves están sus cosas en la cola.
                    if (detail.otrasLlaves.isNotEmpty()) viewModelScope.launch { leerLoQueFrenaSeparar(vId, session) }
                    chequeLeidoEn = vId to detail.id; cuentaVistaEnMs = pedidaEnMs
                    firmaDeCobrosDeLaLectura = firmaAlLeer ?: setOf(FIRMA_SIN_LEER)
                    _chequeAlDia.value = true
                    viewModelScope.launch { anotarElTipo(vId, session, detail, alPedir) } // hz:0dc01bdd:D1: después, y sin que nada de aquí lo espere
                    // Si algo cambió la cuenta o se volvió a pedir mientras se lee la cola, esta lectura ya no dice de quién es: la que sigue, sí.
                    if (alPedir != null) viewModelScope.launch {
                        seguirAlGrupoLeido(vId, session, detail, alPedir) { generation == checkLoadGeneration && generacionAlSalir == generacion }
                    }
                    // hz:6e59ff68:D3: sólo las rondas de ESTA cuenta (su borrador); la lectura de otra no dice nada de lo que ésta trae.
                    tableSession.rondasYaLeidas += confirmadasAlPedir.filter { it in draftRounds }
                    // Ya se leyó: «no se puede leer la cuenta» dejó de ser cierto (Codex r2 #3).
                    if (_blockedNotice.value?.startsWith(CUENTA_SIN_LEER) == true) invalidateBlockedNotice()
                    // hz:14c40593:D4 y hz:815d3a29:D2: otro aparato la juntó o la canceló (o la canceló éste y se perdió la respuesta): la
                    // pantalla lo dice. Un abono ya cobrado que llega tarde la reabre: entonces deja de decirlo.
                    val cancelada = motivoDeCuentaCancelada(detail)
                    if (cancelada != null) showBlockedReason(cancelada)
                    else if (_blockedNotice.value == com.avoqado.pos.payment.domain.CancelacionDeCobro.CUENTA_CANCELADA) invalidateBlockedNotice()
                    reconcileDraftRounds(detail, confirmadasAlPedir)
                    separandose?.let { soltarSeparados(vId, detail.id, it) }
                    // Toda acción del panel incrementa Order.version en el server;
                    // sin refrescarla, el siguiente Enviar da 409 (auditoría).
                    detail.version?.let { tableSession.updateVersion(it) }
                    soltarDescuentos(confirmadasAlPedir) // ya vienen en esta lectura; lo que se confirme después, con la suya
                    guardarPreparacionParaSinRed(vId, detail)
                    ponerAlDiaElAvisoSinLiberar()
                    if (pedido != null) tomarFoto(vId, session, detail, pedido) {
                        tableSession.contextoActual() == contextoDeSesion && generation == checkLoadGeneration && generacionAlSalir == generacion &&
                            venueId == vId && tableSession.current()?.orderId == session.orderId
                    // También con el cobro abierto o el piloto apagado: una cuenta que ya no es simple no deja foto (c). Sin fotos, no-op.
                    } else if (motivoCuentaNoSimple(detail) != null) fotos?.invalidar(vId, session.orderId)
                },
                onFailure = { e ->
                    if (tableSession.contextoActual() != contextoDeSesion || generation != checkLoadGeneration || generacionAlSalir != generacion || venueId != vId || tableSession.current()?.orderId != session.orderId) return@fold
                    _chequeAlDia.value = false
                    // 🔴 Sin red NO es un error: es el estado normal del local
                    // en un apagón. Avisarlo aquí hacía que el mesero viera
                    // "No se pudo actualizar la cuenta" CADA vez que entraba a
                    // una mesa, con la cuenta perfectamente bien. Ese ruido
                    // entrena a ignorar los avisos, y el día que salga uno de
                    // verdad también lo van a ignorar. El banner naranja de
                    // arriba ya comunica que no hay conexión.
                    if (!isNetworkError(e)) {
                        showError("No se pudo actualizar la cuenta")
                    }
                },
            ) } finally { pedido?.let { fotos?.terminarLectura(it.lectura) } }
            // D5 · B2b: sin la cuenta al día, la pantalla dice el saldo con el que se cobraría sin internet. hz:14c40593:D4: también con algo
            // separado sin subir, y una vez más cuando ya subió: si la red se va otra vez, el importe de antes no regresa al botón.
            if (generation == checkLoadGeneration && (!_chequeAlDia.value || separados.isNotEmpty() || saldoSinRedDelServidor?.porSeparacion == true))
                refrescarSaldoSinRed()
            if (generation != checkLoadGeneration) return@launch
            // hz:14c40593:D4 (H51): ya subió y «Pagar» dice cuánto es: «falta confirmar su importe» dejó de ser cierto (sólo ESE aviso).
            if (_blockedNotice.value == SEPARADA_POR_CONFIRMAR && saldoDeMesaConocido) invalidateBlockedNotice()
            _isLoadingCheck.value = false
            if (tableSession.contextoActual() != contextoDeSesion) return@launch
            // El saldo de puntos depende de la clienta de la cuenta: sólo se lee con la cuenta al día. Con la cuenta vieja (la lectura
            // falló) se leería el saldo de una clienta que otra caja pudo quitar (Codex android r6 #2).
            if (cuentaAlDiaAqui) loadLoyalty()
        }
    }

    /** hz:14c40593:D4: las cuentas que salieron de ésta y cuya separación sigue en la cola (un rechazo no cuenta); null = no se pudo leer. */
    private suspend fun separacionesEnCamino(vId: String, s: TableSession.Active): Set<String>? = try {
        val ids = idsEnLaCola(s)
        // La separación con la que nació ESTA cuenta no se llevó nada de ella.
        syncOutbox.filasSinResolverDeLaOrden(vId, ids)
            .filter { it.estado != com.avoqado.pos.core.data.local.database.SyncIntentEntity.STATUS_REJECTED }.mapNotNull { it.cuentaSeparada }.toSet() - ids
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    /** La cuenta recién leída manda: sólo sigue fuera lo de las separaciones [enCamino]. Así regresa lo de una que se rechazó. */
    private fun soltarSeparados(vId: String, orderId: String, enCamino: Set<String>) {
        fun quedan(todos: Map<String, Set<String>>) = todos.filterKeys { it in enCamino }
        if (quedan(separados) == separados) return
        runCatching { draftStore?.cambiarSeparados(vId, orderId, ::quedan) } // si el disco no deja, la siguiente lectura lo repite
        ponerSeparados(quedan(separados))
    }

    /** La cuenta y sus productos por tiempo cuya preparación ya se pidió guardar. */
    private var preparacionPedida: Pair<String, List<Pair<String, Int>>>? = null
    private var bajandoPreparacion: Job? = null

    /**
     * hz:9a3fa1e1:D1: lo mandado con internet (aquí o en otra caja) también se puede liberar si después se cae la red. Una petición aparte
     * al abrir la mesa y cada vez que cambian esos productos, nunca por sondeo; si falla, se repite con la siguiente lectura. Salir de la
     * mesa no la corta: el mesero manda y se va.
     */
    private fun guardarPreparacionParaSinRed(vId: String, detail: OrderDetail) {
        val productos = detail.items.filter { it.serviceCourse?.preparationVersion == 1 }.map { it.id to it.quantity }
        val pedida = detail.id to productos
        // El SERVIDOR arma la comanda después de guardar la ronda y antes de confirmarla: sólo lo que se pide ya confirmada la trae seguro.
        val confirmadas = recienMandado.filter { (ronda, filas) -> ronda in rondasConfirmadas && filas.any { it.orderId == detail.id } }.keys
        if (productos.isEmpty() || pedida == preparacionPedida && confirmadas.isEmpty()) return
        preparacionPedida = pedida
        bajandoPreparacion = viewModelScope.launch { withContext(NonCancellable) {
            when (serviceCoursesRepository?.guardarPreparacion(vId, detail.id)) {
                true -> recienMandado = recienMandado - confirmadas
                false -> if (preparacionPedida == pedida) preparacionPedida = null
                null -> Unit
            }
        } }
    }

    /**
     * hz:fa553db3:D1: por ronda, lo que esta tablet mandó y la cuenta ya trae, mientras baja su preparación: la ronda ya salió del borrador
     * y nadie más sabía que falta liberarlo. Sólo memoria: al reabrir la mesa la preparación se vuelve a pedir.
     */
    private var recienMandado: Map<String, List<com.avoqado.pos.kds.domain.PreparationLine>> = emptyMap()

    private fun recordarLoRetenido(key: String, lines: List<PendingLine>, detail: OrderDetail) {
        val config = draftRouting[key] ?: return // sólo la guardan las rondas con tiempos
        recienMandado = recienMandado + (key to runCatching {
            com.avoqado.pos.tables.data.seedTableRoundPreparation(lines, key, detail.id, detail.orderNumber, config)
        }.getOrDefault(emptyList()))
    }

    // MARK: - Cambios de otro aparato (hz:39c8d06e:D1)

    private var vigiaDeOtrosAparatos: Job? = null

    /**
     * hz:39c8d06e:D1 (visto en la D3, 9-dic): con la cuenta abierta, otra caja (la TPV) le puso un descuento y «Pagar $109.50» se
     * quedó así: nada releía la cuenta mientras la pantalla seguía abierta. Cada 10 s, con la pantalla al frente, se pide la cuenta en
     * segundo plano y, sólo si el SERVIDOR la tiene distinta de la que se ve, se relee con [loadCheck] (sin parpadeo cuando nada cambió).
     * Mismas guardas que la relectura al volver la red: nada en vuelo, ni provisional, ni con el cobro abierto (el cobro relee solo).
     */
    fun vigilarCambiosDeOtrosAparatos() {
        quitarLoQueSobra()
        if (vigiaDeOtrosAparatos?.isActive == true) return
        vigiaDeOtrosAparatos = viewModelScope.launch {
            while (isActive) {
                kotlinx.coroutines.delay(VIGIA_DE_OTROS_APARATOS_MS)
                revisarCambiosDeOtroAparato()
                releerLoRetenido()
            }
        }
    }

    fun dejarDeVigilarOtrosAparatos() {
        vigiaDeOtrosAparatos?.cancel()
        vigiaDeOtrosAparatos = null
    }

    private fun puedeReleerSola(s: TableSession.Active?): Boolean =
        s != null && !s.isProvisional && s.mode == TableSession.Mode.ORDERING && !hayMutacionEnVuelo && !_isLoadingCheck.value &&
            !cobroDeLaMesa.abierto && preparandoCobro == 0 && !draftRecoveryFailed &&
            tableSession.contextoActual() == contextoDeSesion && venueId == venueDeSesion

    internal suspend fun revisarCambiosDeOtroAparato() {
        val s = tableSession.current()
        if (!puedeReleerSola(s)) return
        val vId = venueId ?: return
        val vista = chequeLeido
        val alDia = _chequeAlDia.value
        val pedidaEnMs = relojMs()
        val fresca = repository.cuentaEnSegundoPlano(vId, s!!.orderId) ?: return
        // Revisión r1 #1: también si la cuenta no está al día (se abrió sin red o con la copia del aparato) y el SERVIDOR ya contesta:
        // sin esto, al volver la red «Pagar» decía «La cuenta se actualiza…» hasta el segundo toque.
        val releer = !alDia || vista == null || cuentaCambioEnOtroAparato(vista, fresca)
        // Lo de la pantalla pudo cambiar mientras se preguntaba (una ronda propia, otra lectura): sólo se relee si nada se movió.
        if (releer && fresca.id == s.orderId && chequeLeido === vista && tableSession.current()?.orderId == s.orderId &&
            puedeReleerSola(tableSession.current())) loadCheck()
        if (!releer && fresca.id == s.orderId && chequeLeido === vista) cuentaVistaEnMs = pedidaEnMs // sigue igual: vale como leída
    }

    fun toggleHideSent() {
        _hideSent.value = !_hideSent.value
    }

    // MARK: - Pending (local round being built)

    fun selectCourse(course: String?) {
        _selectedCourse.value = course
    }

    /** "Más platos": adds the next numbered slot and selects it. */
    fun addExtraCourse() {
        showMessage("Configura los tiempos de esta sucursal en el dashboard, en Configuración › Tiempos de servicio.")
    }

    /** B3 (visto 1): la cuenta de esta pantalla ya se cerró (su cobro subió y se liberó), se juntó o se canceló: no acepta nada más y lo dice. */
    private fun cuentaCerrada(): Boolean {
        showBlockedReason(if (tableSession.current() == null) CUENTA_CERRADA else motivoDeCuentaCancelada(_check.value) ?: return false)
        return true
    }

    /** Grid tap without modifiers. Dedupe is COURSE-aware: the same product on
     *  two courses must stay two lines (they fire at different moments). */
    fun addProduct(product: Product, automatico: AutomaticoDelRenglon? = ponAutomaticos?.para(product, grupoDeLaCuenta)) {
        if (product.soldByWeight) return pedirPeso(product) // hz:a9657299:D1: nunca entra sin sus kilos
        invalidateBlockedNotice()
        if (cuentaCerrada()) return
        // Agotado AVISA, nunca bloquea (Square-parity 2026-08-12): el stock
        // queda en negativo como señal de descuadre.
        if (product.isOutOfStock) {
            avisarAgotado(product)
        }
        val nueva = renglonDe(product, automatico)
        val existing = _pending.value.firstOrNull { line ->
            // D55: sumarle al renglón que ya va en la ronda en vuelo perdía la unidad (el desenlace lo quita por id).
            !vaEnLaRonda(line.item.id) && line.course == nueva.course && line.item.serviceCourse == nueva.item.serviceCourse &&
                // Lo mismo que en Cobrar: otro precio, una nota («sin aceite») u otro descuento automático van en su renglón.
                line.item.seJuntaCon(nueva.item)
        }
        pendingLines = if (existing != null) {
            _pending.value.map { line -> if (line === existing) line.copy(item = line.item.mas(nueva.item)) else line }
        } else {
            _pending.value + nueva
        }
    }

    /** Como en Cobrar: el que se pide al enseñar un precio es el que entra, aunque la hora empiece o termine en medio (hz:3d4be3d8:D3). */
    fun automaticoDe(product: Product): AutomaticoDelRenglon? = ponAutomaticos?.para(product, grupoDeLaCuenta)

    /** Detail-panel add (modifiers/notes/cortesía). Always its own line. */
    fun addProductWithModifiers(
        product: Product,
        quantity: Int,
        modifiers: List<SelectedModifier>,
        note: String?,
        isCortesia: Boolean = false,
        cortesiaReason: String? = null,
        automatico: AutomaticoDelRenglon? = ponAutomaticos?.para(product, grupoDeLaCuenta),
    ) {
        if (product.soldByWeight) return pedirPeso(product) // el peso manda sobre los extras, como en Cobrar
        if (cuentaCerrada()) return
        // Ver addProduct: agotado avisa, nunca bloquea.
        if (product.isOutOfStock) {
            avisarAgotado(product)
        }
        pendingLines = _pending.value + PendingLine(
            item = CartItem(
                type = CartItemType.ProductItem(product.id),
                name = product.name,
                unitPrice = product.priceInCents,
                quantity = quantity,
                imageUrl = product.imageUrl,
                colorHex = product.color,
                categoryId = categoriaDelCatalogo(product),
                selectedModifiers = modifiers,
                itemNote = note,
                isCortesia = isCortesia,
                cortesiaReason = cortesiaReason,
                serviceCourse = selectedSnapshot(),
                catalogAt = product.catalogAt,
                automatico = automatico,
                agregadoEn = horaDeAgregar(automatico),
            ),
            course = _selectedCourse.value,
        )
    }

    // MARK: - Venta por kilo (hz:a9657299:D1)

    /** Una pieza por kilo que espera su peso: un toque del catálogo o, con [repetida], un renglón de «Repetir» al que sólo le falta pesarse. */
    data class PiezaPorPesar(
        val captura: CapturaDePeso,
        val orderId: String,
        val repetida: PendingLine? = null,
        /** «Pieza 2 de 3» de la fila de «Repetir». */
        val numero: Int = 1,
        val de: Int = 1,
        /** Los kilos que se acaban de agregar en esta fila: esa pieza puede seguir en el plato. */
        val kgYaAgregados: Double? = null,
    )

    private val _porPesar = MutableStateFlow<List<PiezaPorPesar>>(emptyList())
    private var aperturaDePeso = 0L
    private var kgYaAgregados: Double? = null

    /** Lo que falta pesar, en orden: la primera es la ventana «Peso» abierta. Sólo lo de la cuenta y la persona de esta pantalla. */
    val porPesar: StateFlow<List<PiezaPorPesar>> = combine(_porPesar, tableSession.active) { _, _ -> porPesarAhora() }
        .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, emptyList())

    /** Lo mismo, leído al instante: [porPesar] es para pintar y puede ir un paso atrás. */
    private fun porPesarAhora(): List<PiezaPorPesar> = if (tableSession.contextoActual() != contextoDeSesion) emptyList()
        else _porPesar.value.filter { it.orderId in tableSession.current()?.idsDeLaOrden.orEmpty() }

    private fun piezaPorPesar(product: Product, orderId: String, repetida: PendingLine? = null) =
        PiezaPorPesar(CapturaDePeso(product, ++aperturaDePeso), orderId, repetida)

    /** Un toque en un producto por kilo: abre la ventana «Peso». Con una ya abierta (toque doble), se queda la primera. */
    fun pedirPeso(product: Product) {
        invalidateBlockedNotice()
        if (cuentaCerrada() || porPesarAhora().isNotEmpty()) return
        _porPesar.value = listOf(piezaPorPesar(product, tableSession.current()?.orderId ?: return))
    }

    /**
     * «Agregar» de la ventana [apertura], con el descuento automático que enseñó. La ventana se cierra después con [cerrarPesada]; una que ya
     * no es la primera no agrega.
     */
    fun agregarPesada(
        apertura: Long,
        weightKg: Double,
        automatico: AutomaticoDelRenglon? = porPesarAhora().firstOrNull()?.let { ponAutomaticos?.para(it.captura.product, grupoDeLaCuenta) },
    ) {
        val pieza = porPesarAhora().firstOrNull()?.takeIf { it.captura.apertura == apertura } ?: return
        if (_isSending.value) {
            // No entra en la ronda que ya viaja: se pide otra vez, con una captura nueva.
            _porPesar.value = listOf(pieza.copy(captura = CapturaDePeso(pieza.captura.product, ++aperturaDePeso))) + porPesarAhora().drop(1)
            showError("La ronda se está enviando. Pesa otra vez «${pieza.captura.product.name}» en un momento.")
            return
        }
        kgYaAgregados = weightKg
        agregarConKilos(pieza.captura.product, weightKg, pieza.repetida ?: renglonDe(pieza.captura.product), automatico)
    }

    /** Se cerró la ventana [apertura] (agregó, o la X la saltó): sigue la siguiente. */
    fun cerrarPesada(apertura: Long) {
        val fila = porPesarAhora()
        if (fila.firstOrNull()?.captura?.apertura != apertura) return
        _porPesar.value = fila.drop(1).mapIndexed { i, pieza -> if (i == 0) pieza.copy(kgYaAgregados = kgYaAgregados) else pieza }
    }

    /** Cada pesada es SIEMPRE un renglón nuevo, como en Cobrar: `quantity` 1, `unitPrice` por kilo y el importe lo da [CartItem.totalPrice]. */
    fun addProductByWeight(product: Product, weightKg: Double) = agregarConKilos(product, weightKg, renglonDe(product), ponAutomaticos?.para(product, grupoDeLaCuenta))

    private fun agregarConKilos(product: Product, weightKg: Double, renglon: PendingLine, automatico: AutomaticoDelRenglon?) {
        // A 3 decimales y sólo lo que acepta el SERVIDOR (0.001–99.999 kg).
        val kg = com.avoqado.pos.pos.data.model.parseWeightKg(com.avoqado.pos.pos.data.model.formatWeightKg(weightKg)) ?: return
        if (cuentaCerrada()) return
        if (product.isOutOfStock) avisarAgotado(product)
        // «Repetir» pudo quedarse en fila: el automático es el que enseñó su ventana, no el de cuando se repitió.
        pendingLines = _pending.value + renglon.copy(item = renglon.item.copy(id = java.util.UUID.randomUUID().toString(), quantity = 1, weightKg = kg,
            automatico = automatico, agregadoEn = horaDeAgregar(automatico)))
    }

    /** hz:2eb4740a:D14: cuándo se agrega, lleve o no descuento: con esa hora se decide otra vez si cambia el cliente. */
    private fun horaDeAgregar(automatico: AutomaticoDelRenglon?): String? = automatico?.agregadoEn ?: ponAutomaticos?.horaDeAgregar()

    private fun renglonDe(product: Product, automatico: AutomaticoDelRenglon? = ponAutomaticos?.para(product, grupoDeLaCuenta)) = PendingLine(
        item = CartItem(
            type = CartItemType.ProductItem(product.id),
            name = product.name,
            unitPrice = product.priceInCents,
            imageUrl = product.imageUrl,
            colorHex = product.color,
            categoryId = categoriaDelCatalogo(product),
            serviceCourse = selectedSnapshot(),
            catalogAt = product.catalogAt,
            automatico = automatico,
            agregadoEn = horaDeAgregar(automatico),
        ),
        course = _selectedCourse.value,
    )

    /** Un renglón por kilo al que le faltan sus kilos (borrador de una app vieja). Sin el producto en el catálogo no se sabe: pasa. */
    private fun leFaltaElPeso(item: CartItem): Boolean = item.weightKg == null && item.promotionInstanceId == null &&
        (item.type as? CartItemType.ProductItem)?.let { productsRepository.getProduct(it.productId)?.soldByWeight } == true

    /** Asiento de una línea pendiente: cicla — → A1 → ... → Amax → —. */
    fun cyclePendingSeat(lineItemId: String, maxSeats: Int) {
        if (renglonEnVuelo(listOf(lineItemId))) return
        pendingLines = _pending.value.map { line ->
            if (line.item.id != lineItemId) line
            else {
                val next = when (val cur = line.seat) {
                    null -> 1
                    else -> if (cur >= maxSeats) null else cur + 1
                }
                line.copy(seat = next)
            }
        }
    }

    /** Nota de una línea pendiente («sin aceite»). Se guarda en el borrador del aparato antes de pintarse. */
    fun updatePendingNote(lineItemId: String, note: String?) {
        // Mientras se envía, la ronda ya quedó capturada: una nota nueva se vería pero no viajaría (Codex, 13-oct).
        if (_isSending.value) return
        val limpia = note?.trim()?.takeIf { it.isNotEmpty() }
        pendingLines = _pending.value.map { line ->
            // Un componente de combo viaja como paquete (`promotionRef`) y su nota no llega al servidor: no se anota.
            if (line.item.id == lineItemId && line.item.promotionInstanceId == null) line.copy(item = line.item.copy(itemNote = limpia)) else line
        }
    }

    fun removePending(lineItemId: String) {
        val instance = _pending.value.firstOrNull { it.item.id == lineItemId }?.item?.promotionInstanceId
        val (fuera, quedan) = _pending.value.partition { it.item.id == lineItemId || instance != null && it.item.promotionInstanceId == instance }
        if (renglonEnVuelo(fuera.map { it.item.id })) return
        pendingLines = quedan
    }

    /** "Borrar nuevos artículos" (Acciones): drops every unsent line. */
    fun clearPending() {
        // D55: lo que se está mandando lo decide «Enviar»; se borra sólo lo demás y se dice qué quedó (Codex r1 #1).
        val (enVuelo, nuevos) = _pending.value.partition { vaEnLaRonda(it.item.id) }
        pendingLines = enVuelo
        if (nuevos.isNotEmpty() || enVuelo.isEmpty()) showMessage("Productos sin enviar borrados")
        if (enVuelo.isNotEmpty()) showBlockedReason(RENGLON_EN_VUELO)
    }

    /** Criterios de "Ordenar carrito" (Square). */
    enum class CartSort(val label: String) {
        ASIENTO("Por asiento"),
        NOMBRE("Por nombre"),
        PRECIO("Por precio"),
    }

    /** "Ordenar carrito": reordena SOLO las líneas pendientes. Lo ya enviado
     *  vive en el server ordenado por hora de envío y no se toca. */
    fun sortPending(mode: CartSort) {
        pendingLines = when (mode) {
            CartSort.ASIENTO -> _pending.value.sortedWith(
                compareBy({ it.seat ?: Int.MAX_VALUE }, { it.item.name.lowercase() }),
            )
            CartSort.NOMBRE -> _pending.value.sortedBy { it.item.name.lowercase() }
            CartSort.PRECIO -> _pending.value.sortedByDescending { it.item.unitPrice }
        }
        showMessage("Carrito ordenado — ${mode.label.lowercase()}")
    }

    /** ¿Hay impresora de recibos? Square deshabilita "Caja abierta" sin caja. */
    val hasCashDrawer: Boolean
        get() = printerService.getDefaultPrinter(PrinterRole.RECEIPT) != null

    /**
     * Por qué NO se puede imprimir la precuenta ahora, o null si sí se puede.
     *
     * El botón se habilitaba sólo por el subtotal, así que sin impresora
     * configurada se veía activo y el toque no hacía nada visible (el aviso
     * salía por Toast, que en la Sunmi queda DETRÁS de la pantalla del
     * cliente). Un botón que se ve disponible y no responde parece app rota.
     */
    val printPreBillBlockedReason: String?
        get() = when {
            printerService.getDefaultPrinter(PrinterRole.RECEIPT) == null ->
                "No hay impresora de tickets en esta caja. Agrégala en Más › Impresoras y cajón."
            _check.value?.id != tableSession.current()?.orderId || _check.value == null ->
                PRE_CUENTA_SIN_LEER
            hayMutacionEnVuelo -> "La cuenta se está actualizando. Intenta en un momento."
            !cuentaAlDiaAqui -> PRE_CUENTA_SIN_CONEXION
            _check.value?.status in setOf("CANCELLED", "COMPLETED", "DELETED") ->
                "Esta cuenta ya está finalizada. No se imprime la precuenta."
            _check.value?.preBillBalance == null && _check.value?.payments?.any { it.status == "COMPLETED" } == true ->
                "Esta cuenta tiene abonos y no se pudo revisar el saldo del servidor. Conéctate y reabre la cuenta antes de imprimir la precuenta."
            else -> null
        }

    /** «Acciones › Abrir cajón»: sin una venta, así que pide su permiso y deja registro ([cajonSinVenta]). */
    fun openCashDrawer() {
        val printer = printerService.getDefaultPrinter(PrinterRole.RECEIPT) ?: run {
            showMessage("No hay impresora de tickets en esta caja. Agrégala en Más › Impresoras y cajón.")
            return
        }
        viewModelScope.launch {
            cajonSinVenta?.abrir(printer)?.let { if (it.error) showError(it.texto) else showMessage(it.texto) }
        }
    }

    /** "Importe personalizado" (Acciones): a free-amount line on the selected
     *  course — the server accepts it in the same round (customName +
     *  customUnitPriceCents, no productId). */
    fun addCustomAmount(name: String, amountCents: Int) {
        invalidateBlockedNotice()
        if (cuentaCerrada()) return
        if (amountCents <= 0) return
        pendingLines = _pending.value + PendingLine(
            item = CartItem(
                type = CartItemType.CustomAmount,
                name = name.ifBlank { "Importe personalizado" },
                serviceCourse = selectedSnapshot(),
                unitPrice = amountCents,
            ),
            course = _selectedCourse.value,
        )
    }

    /** hz:3d4be3d8:D3: «Quitar» el descuento automático de un renglón sin enviar; ya no vuelve solo. */
    fun quitarAutomatico(lineItemId: String) = marcarAutomatico(lineItemId, quitado = true)
    /** «Volver a poner»: el mismo que ya tenía, aunque su hora haya pasado. */
    fun volverAPonerAutomatico(lineItemId: String) = marcarAutomatico(lineItemId, quitado = false)
    private fun marcarAutomatico(lineItemId: String, quitado: Boolean) {
        if (renglonEnVuelo(listOf(lineItemId))) return
        pendingLines = _pending.value.map { if (it.item.id == lineItemId) it.copy(item = it.item.copy(automaticoQuitado = quitado)) else it }
    }

    val pendingCount: Int get() = _pending.value.sumOf { it.item.quantity }
    val pendingTotalCents: Int get() = _pending.value.sumOf { it.item.totalPrice }

    // MARK: - Enviar (fire the round)

    /**
     * Sends ALL pending lines in ONE atomic round (each with its own course —
     * the server accepts course per line), then prints one comanda batch per
     * course. Success → session cleared, caller returns to the floor plan
     * (Square drops the waiter back on the plano after firing).
     *
     * 🔴 El aviso lo publica el ViewModel con el estilo del desenlace (QA 3.4): la pantalla pintaba TODO desenlace con
     * `showMessage`, así que un rechazo definitivo («cuenta ya cobrada») salía con palomita verde.
     */
    fun sendRound(alTerminar: (Boolean, String) -> Unit = { _, _ -> }) {
        val onDone: (Boolean, String) -> Unit = { ok, texto ->
            if (ok) showMessage(texto) else showError(texto)
            alTerminar(ok, texto)
        }
        val session = tableSession.current() ?: run { onDone(false, "No hay mesa activa"); return }
        val vId = venueId ?: return
        if (_isSending.value) return
        // hz:815d3a29:D2: el SERVIDOR la rechazaría; se dice antes de guardar o encolar nada, y lo que no se ha enviado se queda.
        motivoDeCuentaCancelada(_check.value)?.let { showBlockedReason(it); alTerminar(false, it); return }
        // D24: la categoría decide la estación; un renglón que nació sin ella (catálogo aún sin el producto, borrador viejo)
        // la toma del catálogo AQUÍ, una sola vez: la comanda, el borrador, «Servicio y entregas» y la reimpresión usan la misma
        // (Codex r2: completarla después al imprimir hacía que papel y pantalla eligieran estaciones distintas).
        val lines = _pending.value.map(::conCategoriaDelCatalogo)
        if (lines.isEmpty()) {
            onDone(false, "Agrega productos para enviar")
            return
        }
        // hz:a9657299:D1: el SERVIDOR rechazaría la ronda ENTERA; se detiene aquí, sin mandar ni encolar nada, y dice cuál pesar.
        lines.filter { leFaltaElPeso(it.item) }.map { "«${it.item.name}»" }.distinct().takeIf { it.isNotEmpty() }?.let { sinPeso ->
            onDone(false, "Falta el peso de ${sinPeso.joinToString(", ")}. " +
                if (sinPeso.size == 1) "Quita ese producto y agrégalo otra vez para pesarlo." else "Quita esos productos y agrégalos otra vez para pesarlos.")
            return
        }

        if (session.isProvisional) {
            try {
                check(session.valorRondasSinRedCents >= 0)
                Math.addExact(session.valorRondasSinRedCents, valorRondaSinRedComprobado(lines.map { it.item }))
            } catch (_: ArithmeticException) { onDone(false, IMPORTE_RONDA_FUERA_DE_LIMITE); return }
              catch (_: IllegalStateException) { onDone(false, IMPORTE_RONDA_FUERA_DE_LIMITE); return }
        }
        val tocados = lines.map { it.item.id }.toSet()
        renglonesEnVuelo = emptySet() // mientras espera su turno, un cambio de cliente todavía los decide
        _isSending.value = true
        viewModelScope.launch {
            val roundKey = java.util.UUID.randomUUID().toString()
            // Se cerró la pantalla mientras esperaba: lo que ya se mandó no se pierde ni espera más. Sale por la cola, como está decidido.
            val leToco = try { turnoDe(session).lock(roundKey); true } catch (_: CancellationException) { false }
            suspend fun enviar() = enviarAlTocarle(vId, session.alDia(tableSession.current()), tocados, roundKey, porLaCola = !leToco, onDone, alTerminar)
            try { if (leToco) enviar() else withContext(NonCancellable) { enviar() } }
            finally {
                soltarTurno(session, roundKey)
                if (rondaEnVuelo == roundKey) rondaEnVuelo = null
                // hz:61702e3d:D3 (Codex r2 #1): lo que la cola dijo de ESTA ronda mientras viajaba (p. ej. ya resuelta) se aplica ahora.
                // Codex r3 #1 / r4: sólo si la ronda sigue pintada en la cuenta a la vista (si el mesero cambió de cuenta, no se relee
                // la otra). No por el id del borrador: el folio que el SERVIDOR le da a una mesa abierta sin red lo cambia.
                if (_queued.value.any { rondaDe(it.externalId) == roundKey })
                    estadosDeRondas?.takeIf { roundKey in it }?.let { aplicarEstadosDeRondas(it) }
            }
        }
    }

    /** Ya le tocó a la ronda (hz:2eb4740a:D14): de lo que había al tocar «Enviar» ([tocados]) va lo que sigue por enviar, como quedó y no como estaba. */
    private suspend fun enviarAlTocarle(vId: String, session: TableSession.Active, tocados: Set<String>, roundKey: String,
        porLaCola: Boolean, onDone: (Boolean, String) -> Unit, alTerminar: (Boolean, String) -> Unit) {
        bloqueoDeSaldo(vId, session, revisarSaldo = false)?.let { _isSending.value = false; onDone(false, it); return }
        val lines = _pending.value.filter { it.item.id in tocados }.map(::conCategoriaDelCatalogo)
        if (lines.isEmpty()) { _isSending.value = false; return } // los quitó mientras esperaba
        renglonesEnVuelo = lines.map { it.item.id }.toSet()
        grupoAlEnviar = grupoDeLaCuenta
        // A5 (D5 · B2a, Codex b2a-r3 #2): ya cobrada aquí sin internet —leído de disco, no de memoria—, una ronda más la rechazaría
        // el SERVIDOR por cuenta pagada. Si el disco no lo puede asegurar (gris), se manda como hoy.
        if (session.isProvisional && (leerSaldoDeDisco(vId, session) as? SaldoSinRed.Conocido)?.let { it.hayCobro && it.porPagarCents <= 0 } == true) {
            _isSending.value = false; showBlockedReason(CUENTA_COBRADA_AQUI); alTerminar(false, CUENTA_COBRADA_AQUI); return
        }
        val requests = try {
            com.avoqado.pos.tables.data.buildTableRoundRequests(lines.map { it.item }, lines.associate { it.item.id to it.course }, lines.associate { it.item.id to it.seat })
        } catch (e: IllegalArgumentException) {
            _isSending.value = false
            onDone(false, e.message ?: "No se pudo preparar el combo")
            return
        }
        rondaEnVuelo = roundKey
        enviarRondaGuardada(vId, session, lines, requests, roundKey, porLaCola || session.isProvisional, onDone)
    }

    /** El cuerpo de [sendRound] desde que la ronda se guarda en el borrador; [rondaEnVuelo] es suya mientras corre. */
    private suspend fun enviarRondaGuardada(vId: String, session: TableSession.Active, lines: List<PendingLine>,
        requests: List<AddOrderItemRequest>, roundKey: String, porLaCola: Boolean, onDone: (Boolean, String) -> Unit) {
        try {
            if (session.isProvisional && tieneSeparacion) repository.importePorSincronizar(vId, session.orderId)
            withContext(NonCancellable) { stageDraftRound(vId, session.orderId, roundKey, lines) } // ya le tocó: cerrar la pantalla no la deja a medias
        }
        catch (_: Exception) { _isSending.value = false; onDone(false, "No se pudo guardar la ronda — intenta de nuevo"); return }
        // Offline-first Corte B: una sesión PROVISIONAL (mesa abierta sin
        // red) nunca toca el server directo — su orden aún no existe allá.
        if (porLaCola) {
            // Offline-first: la ronda se escribe como intent ADD_ITEMS (write-ahead) y se marca «Por sincronizar». El reducer le
            // pone a cada renglón `sync:<intentId>:<idx>`.
            try {
                syncOutbox.enqueue(vId, com.avoqado.pos.core.data.sync.SyncIntentTypes.ADD_ITEMS,
                    payloadDeRonda(session, RondaConLlave.conLlaves(requests, roundKey)), id = roundKey, createdAtLocal = draftDates[roundKey])
            } catch (e: CancellationException) { alCancelarLaRonda(vId, session, lines, roundKey); throw e }
            catch (_: Exception) {
                // D16: sólo vuelve a «por enviar» si la cola dice que no va a subir; si va a subir, es una ronda encolada más.
                if (!rondaVaASubir(roundKey)) {
                    // D5 · B2a (Codex b2a-r1 #2): el saldo en memoria ya no se asegura; el siguiente «Pagar» lo rearma de disco.
                    tableSession.marcarSaldoDesconocido(vId, session.idsDeLaOrden, contextoDeSesion)
                    val deshecha = finishDraftRound(roundKey, keepPending = true); _isSending.value = false
                    onDone(false, if (deshecha) "No se pudo guardar la ronda sin conexión — intenta de nuevo" else RONDA_SE_RECUPERA_AL_REABRIR)
                    return
                }
            }
            marcarRondaEncolada(vId, session, lines, roundKey, onDone)
            return
        }

        // Etapa 3 del KDS (spec §5): cada renglón lleva su llave y la red de seguridad se escribe RETENIDA antes de
        // la red. Si la respuesta se pierde, el replay lleva las MISMAS llaves y el servidor deduplica.
        val conLlaves = RondaConLlave.conLlaves(requests, roundKey)
        // Task 7 review (2026-09-28): `addItemsToOrder` no es transaccional y hace el CAS de versión AL FINAL
        // — un 409 (perdió el CAS) o un 5xx a medio POST pueden dejar filas YA escritas. Se necesita saber cuál
        // fue el último error para decidir el mensaje del desenlace `Encolada` (¿de verdad no hay red, o SÍ hay
        // red pero no se pudo confirmar?).
        var ultimoErrorEnLinea: Throwable? = null
        val desenlace = try {
            RondaConLlave.enviar(
                guardarRetenido = {
                    bloqueoDeSaldo(vId, session, revisarSaldo = false)?.let { throw IllegalStateException(it) }
                    withContext(NonCancellable) { // igual (hz:2eb4740a:D14): la fila queda escrita y la ronda sale
                        syncOutbox.enqueue(
                            vId,
                            com.avoqado.pos.core.data.sync.SyncIntentTypes.ADD_ITEMS,
                            payloadDeRonda(session, conLlaves),
                            id = roundKey,
                            retenido = true,
                            createdAtLocal = draftDates[roundKey],
                        )
                    }
                },
                enLinea = {
                    enviarRondaEnLinea(vId, session, conLlaves).onFailure { ultimoErrorEnLinea = it }
                },
                soltar = { syncOutbox.soltar(vId, roundKey) },
                descartar = { syncOutbox.descartar(vId, roundKey) },
                esErrorDeRed = { !esRechazoDefinitivoDeRonda(it) },
            )
        } catch (e: CancellationException) { alCancelarLaRonda(vId, session, lines, roundKey); throw e } // D16 (Codex r0 #2)
        soltarTurno(session, roundKey)
        when (desenlace) {
            is RondaConLlave.Desenlace.Enviada -> {
                // Saved — hand control back IMMEDIATELY; printing and the floor refresh are slow network hops.
                tableSession.updateVersion(desenlace.valor.version)
                rondasConfirmadas += roundKey
                _queued.value += com.avoqado.pos.tables.data.stampTableRoundLines(lines, roundKey)
                sacarDePendientes(lines) // D16: ya está en el servidor, aunque el disco no deje guardar
                aplicarPreciosCobrados(roundKey, desenlace.valor.priceChanges)
                _isSending.value = false
                onDone(true, if (lines.any { it.item.serviceCourse?.preparationVersion == 1 })
                    "$COMANDA_REGISTRADA${session.etiqueta}" else "$RONDA_ENVIADA${session.etiqueta}")
                loadCheck()
                printRoundComandas(vId, session, lines, refreshFloor = true, servidorLaTiene = true, roundKey = roundKey)
            }
            RondaConLlave.Desenlace.Encolada -> {
                // La MISMA red de seguridad quedó suelta en la cola (misma llave); el replay la reproduce y el
                // reducer deduplica por (orderId, externalId). El mensaje SÍ importa: "Sin conexión" sólo si de
                // verdad no hay red — un 409/5xx con red viva es un caso distinto (ver constantes arriba).
                val motivo = ultimoErrorEnLinea.let { e -> when {
                    e is TableServiceRepository.PorLaCola -> MENSAJE_RONDA_TRAS_SEPARAR
                    e == null || isNetworkError(e) -> MENSAJE_RONDA_SIN_CONEXION
                    else -> MENSAJE_RONDA_INCIERTA
                } }
                marcarRondaEncolada(vId, session, lines, roundKey, onDone, motivo)
            }
            is RondaConLlave.Desenlace.Rechazada -> {
                finishDraftRound(roundKey, keepPending = true)
                _isSending.value = false
                repository.refresh(vId)
                onDone(false, textoDeRondaRechazada(desenlace.error))
            }
            is RondaConLlave.Desenlace.NoSeGuardo -> {
                // D16: si la fila quedó (no se pudo borrar), al arrancar se suelta y sube: es una ronda encolada, no un reintento. Se
                // suelta ANTES de preguntar (Codex r3 #1): de la respuesta a la comanda ya no hay espera.
                withContext(NonCancellable) { runCatching { syncOutbox.soltar(vId, roundKey) } } // sin fila no hace nada
                if (rondaVaASubir(roundKey)) {
                    marcarRondaEncolada(vId, session, lines, roundKey, onDone, MENSAJE_RONDA_INCIERTA)
                } else {
                    val deshecha = finishDraftRound(roundKey, keepPending = true)
                    _isSending.value = false
                    onDone(false, if (deshecha) "No se pudo guardar la ronda — intenta de nuevo" else RONDA_SE_RECUPERA_AL_REABRIR)
                }
            }
        }
    }

    /** El server no da código para «cuenta pagada», sólo el texto; el cuerpo se lee UNA vez. */
    private fun textoDeRondaRechazada(e: Throwable): String {
        val delServer = (e as? retrofit2.HttpException)?.let { com.avoqado.pos.core.data.network.ServerErrorText.serverMessageFrom(it) }
        if (delServer?.contains("paid order", ignoreCase = true) == true) return MENSAJE_RONDA_CUENTA_COBRADA
        return com.avoqado.pos.core.data.network.ServerErrorText.humanize(delServer, "No se pudo enviar la ronda")
    }

    /** Red caída/timeout — nunca un rechazo de negocio del server. */
    private fun isNetworkError(e: Throwable): Boolean = when (e) {
        is java.io.IOException -> true
        is retrofit2.HttpException -> e.code() in 502..504
        else -> false
    }

    /**
     * La ronda EN LÍNEA con presupuesto corto (spec 2026-09-27 §5, H2 — antes esperaba el timeout del cliente, 30 s, y
     * retenía la cola del aparato todo ese rato) y UN reintento con la versión FRESCA si perdió el CAS (409). Las MISMAS
     * llaves: lo que el primer intento alcanzó a escribir se deduplica por `(orderId, externalId)`.
     *
     * 🔴 El caso que lo pidió (crónica 3.3): otro aparato ya COBRÓ la mesa. `addItemsToOrder` revisa la versión ANTES
     * que el pago, así que el primer intento recibe 409; con la versión fresca recibe el 400 «cuenta pagada», que es
     * rechazo definitivo: la ronda se descarta y NO se manda papel a la cocina. Si leer la versión falla, se regresa el
     * 409 original y la ronda se suelta como hasta hoy.
     */
    private suspend fun enviarRondaEnLinea(
        vId: String,
        session: TableSession.Active,
        conLlaves: List<AddOrderItemRequest>,
    ): Result<com.avoqado.pos.tables.data.UpdatedOrder> {
        val primero = conPresupuesto(PRESUPUESTO_RONDA_MS) { mutarCuenta(vId, session, revisarSaldo = false, pasaConCupon = true) { mutar { repository.addRound(vId, session.orderId, conLlaves, session.version)  }} }
        val error = primero.exceptionOrNull()
        if (error !is retrofit2.HttpException || error.code() != 409) return primero
        val fresca = conPresupuesto(PRESUPUESTO_VERSION_MS) { repository.getOrderDetail(vId, session.orderId) }
            .getOrNull()?.version ?: return primero
        return conPresupuesto(PRESUPUESTO_RONDA_MS) { mutarCuenta(vId, session, revisarSaldo = false, pasaConCupon = true) { mutar { repository.addRound(vId, session.orderId, conLlaves, fresca)  }} }
    }

    /**
     * Un tope es un fallo de RED (`SocketTimeoutException`): la ronda se suelta y el mesero lee «Sin conexión».
     * ponytail: sólo el tope TOTAL (la spec dice 5 s conectar / 15 s total); una conexión colgada ya se corta a los 15 s.
     * Separar el de conexión pide un cliente OkHttp propio para rondas — sólo si se mide que 15 s es lento.
     */
    private suspend fun <T> conPresupuesto(ms: Long, llamada: suspend () -> Result<T>): Result<T> =
        withTimeoutOrNull(ms) { llamada() }
            ?: Result.failure(java.net.SocketTimeoutException("La ronda no respondió en ${ms / 1_000} s"))

    /**
     * Rechazo DEFINITIVO de una ronda: el server dijo que NO y reintentar la MISMA versión no lo va a
     * cambiar, así que hay que descartar la red de seguridad y avisarle al mesero YA (Task 7 review,
     * 2026-09-28). Todo lo demás — un 409 (perdió el CAS de versión, pero `addItemsToOrder` no es
     * transaccional y puede haber dejado filas escritas), cualquier 5xx, o un error que no es HTTP —
     * NO es definitivo: la ronda pudo entrar a medias, así que se suelta y el reducer deduplica por
     * (orderId, externalId) sobre la versión que encuentre al reproducirla.
     */
    private fun esRechazoDefinitivoDeRonda(e: Throwable): Boolean =
        e is retrofit2.HttpException && e.code() in setOf(400, 403, 404, 422)

    /**
     * Acciones ONLINE-ONLY a propósito (quitar descuento/cargo YA aplicado,
     * cortesía de UN item ya enviado, canje de lealtad): sin red se avisa
     * amable ANTES de intentar — nada de errores crudos. Se "rehabilitan"
     * solas: el check es al tocar.
     *
     * Dividir y fusionar NO están en esta lista: sí funcionan sin red (ver el
     * comentario de [separar] / [mergeFrom] más abajo y los intents
     * SPLIT_ORDER / MERGE_ORDERS). No les agregues un requireOnline.
     */
    /** Conectividad, para que la UI distinga "espera" de "te falta un paso". */
    val isConnected: StateFlow<Boolean> = connectivityMonitor.isConnected

    /** ¿El servidor contesta? Con WiFi conectado pero sin internet, `isConnected` sigue en true y sólo esto cambia. */
    val isServerReachable: StateFlow<Boolean> get() = connectivityMonitor.isServerReachable

    /**
     * Un botón gris que no explica por qué está gris es el peor estado posible
     * para un mesero: toca, no pasa nada, y no sabe si está roto. Esto le da
     * la razón en su idioma.
     */
    private val _blockedNotice = MutableStateFlow<String?>(null)
    private var vigilanciaDeColas: Job? = null

    /**
     * Aviso de "por qué está gris este botón". PERSISTE hasta que el mesero lo
     * cierra o hace otra cosa — a diferencia de un Toast, que se evapora en 3
     * segundos y en plena comida nadie alcanza a leer.
     */
    val blockedNotice: StateFlow<String?> = _blockedNotice.asStateFlow()

    init {
        // D55 (Codex r1 #2): «Ya se está enviando…» describe el envío; al terminar deja de ser cierto y se quita (sólo ESE aviso).
        viewModelScope.launch {
            _isSending.collect { if (!it && (_blockedNotice.value == RENGLON_EN_VUELO || _blockedNotice.value == PAGAR_EN_VUELO)) invalidateBlockedNotice() }
        }
        // hz:61702e3d:D4: «Toca «Enviar»…» deja de ser cierto en cuanto no queda nada por enviar (envío terminado o borrado).
        viewModelScope.launch { _pending.collect { if (it.isEmpty() && _blockedNotice.value == PRIMERO_ENVIA_PARA_COBRAR) invalidateBlockedNotice() } }
        // hz:52819893:D7 (Codex D7 r2 #2): igual con «Primero entrega el cambio…» al irse el aviso («Listo», relevo, vencido).
        viewModelScope.launch {
            cambiosPorEntregar.collect { if (it.isEmpty() && _blockedNotice.value == PRIMERO_ENTREGA_EL_CAMBIO) invalidateBlockedNotice() }
        }
    }

    /**
     * Aviso para el mesero: sale por el Snackbar de la pantalla.
     *
     * Existe para que las vistas dejen de llamar a `Toast.makeText` por su cuenta.
     * El Toast lo dibuja el sistema FUERA de la app: no respeta el tema, otra
     * ventana se lo puede comer, y en una Sunmi con pantalla de cliente no hay
     * garantía de en cuál de las dos aparece. Ya pasó con "Imprimir corte", cuyo
     * aviso nadie vio nunca.
     */
    /** hz:bddf63f4:D1 (Codex r11 #2 y r13 #2): la cuenta guarda UN aviso; el «marcaba 0» de un disparo sólo reemplaza a otro de la lista
     * (los que dejan seguir a la pistola). Uno que se lee («No salió la comanda», «Se quitó el descuento…») se queda; el producto entra igual. */
    private fun avisarAgotado(product: Product) {
        val actual = _actionMessage.value
        if (actual != null && (_actionIsError.value || !dejaSeguirLaPistola(actual))) return
        showMessage("⚠️ \"${product.name}\" $AVISO_DE_AGOTADO")
    }

    fun showMessage(text: String) = poner(text)

    /**
     * Un FALLO se ve como fallo: círculo rojo, no un aviso gris igual al de
     * "Descuento aplicado". Antes todo salía por el mismo canal neutro, así que
     * un rechazo del server tenía exactamente el mismo peso visual que un éxito.
     *
     * @param hint qué HACER al respecto. El motivo solo dice qué pasó; el mesero
     *   con fila necesita saber su siguiente movimiento, no un diagnóstico.
     */
    /** Ola 6 (WARN-1 del aparato): el resultado de una acción de la cuenta; un rechazo se pinta como fallo, nunca con la palomita. */
    fun mostrarResultado(ok: Boolean, msg: String) = when {
        !ok -> showError(msg)
        // Ola 8: lo encolado no es un éxito todavía: gris, como lo de sin red.
        msg == com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR -> showSinRed(msg)
        else -> showMessage(msg)
    }

    /** hz:95925cb6:D2 y D12: sólo un 2xx del SERVIDOR dice [hecho]; lo que quedó en la cola, el aviso gris. */
    private fun avisarAplicado(aplicado: com.avoqado.pos.tables.data.Aplicado, hecho: String) = mostrarResultado(
        true, if (aplicado == com.avoqado.pos.tables.data.Aplicado.AHORA) hecho else com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR)

    fun showError(text: String, hint: String? = null,
        /**
         * hz:a3cf9914:D28: el fallo de la operación. Si se mandó con el PIN del gerente y perdió la respuesta, no se sabe si el SERVIDOR
         * lo hizo: aviso gris y la cuenta se relee. Lo decide cada resultado, sin bandera.
         */
        causa: Throwable? = null) {
        if (causa?.sinConfirmarTrasAutorizar() == true) {
            showSinRed(com.avoqado.pos.tables.domain.NO_SE_PUDO_CONFIRMAR)
            loadCheck()
            return
        }
        poner(text, error = true, hint = hint ?: causa?.dineroSinSubir)
    }

    /**
     * D14 (hz:87f4b879:D14): «Sin conexión… necesita internet» NO es un fallo (regla «todo funciona sin red»): se dice en gris con el
     * wifi, nunca con el círculo rojo de [showError] ni con la palomita de [showMessage].
     */
    fun showSinRed(text: String) = poner(text, sinRed = true)

    private val _actionIsError = MutableStateFlow(false)
    val actionIsError: StateFlow<Boolean> = _actionIsError.asStateFlow()

    /**
     * D14: el texto del último aviso de «Sin conexión» ([showSinRed]). El aviso en pantalla va en gris con el wifi sólo mientras
     * [actionMessage] sea ESE texto (Codex r2 #2): muchos éxitos escriben [actionMessage] directo y no deben heredar el gris.
     */
    private val _mensajeSinRed = MutableStateFlow<String?>(null)
    val mensajeSinRed: StateFlow<String?> = _mensajeSinRed.asStateFlow()

    private val _actionHint = MutableStateFlow<String?>(null)
    val actionHint: StateFlow<String?> = _actionHint.asStateFlow()

    init { // después de declarar todo lo que pinta [poner]
        viewModelScope.launch { tableSession.avisos.cambios.collect { decirLoPendiente() } }
        viewModelScope.launch { com.avoqado.pos.onlineorders.data.VentanaALaVista.aLaVista.collect { if (it) quitarLoQueSobra() } } // WINDOWS
    }

    fun showBlockedReason(motivo: String) {
        // hz:61702e3d:D4 (Codex r1 #1): la pantalla manda el texto de su último dibujo; un toque que cae entre el fin del envío y el
        // repintado traería uno viejo. El de «Pagar» gris se decide aquí, con el estado de este momento.
        val aviso = if (motivo == PAGAR_EN_VUELO || motivo == PRIMERO_ENVIA_PARA_COBRAR) motivoDePagarSinEnviar() ?: return else motivo
        pararAvisoDeColas()
        _blockedNotice.value = aviso
        avisoDeRecompensas = false
        ponerAlDiaElAvisoDeLaCola() // la cola pudo cambiar entre leerla y escribir el aviso
        if (aviso == com.avoqado.pos.payment.domain.CancelacionDeCobro.CUENTA_CANCELADA) primeroElDineroSinSubir(aviso)
    }

    /**
     * 🔴 DINERO (hz:815d3a29:D2, auditoría r1 #1): «abre una nueva» invitaría a cobrar otra vez un abono que este aparato ya recibió y el
     * SERVIDOR todavía no conoce. Si alguna de las dos colas guarda uno de esta cuenta, se dice eso, con su acceso a «Revisar».
     */
    private fun primeroElDineroSinSubir(aviso: String) {
        val vId = venueId ?: return
        val session = tableSession.current() ?: return
        viewModelScope.launch {
            val dinero = avisoDeDineroSinSubir(vId, session) ?: return@launch
            if (_blockedNotice.value == aviso && venueId == vId && tableSession.current()?.orderId == session.orderId) mostrarAvisoDeColas(vId, session, dinero)
        }
    }

    private fun motivoDePagarSinEnviar(): String? = when {
        _isSending.value -> PAGAR_EN_VUELO
        _pending.value.isNotEmpty() -> PRIMERO_ENVIA_PARA_COBRAR
        else -> null
    }

    /**
     * hz:d8f737a3:D1: los avisos que salen de la cola de ESTA mesa se vuelven a calcular con ella: nunca mandan a esperar algo
     * rechazado ni se quedan después de que el gerente lo resolvió. Otros avisos no se tocan.
     */
    private var lecturaDelAviso: kotlinx.coroutines.Job? = null
    fun ponerAlDiaElAvisoDeLaCola() {
        val aviso = _blockedNotice.value ?: return
        val deRechazo = aviso == MESA_CAMBIO_RECHAZADO || aviso == PRE_CUENTA_CON_RECHAZO
        val preCuenta = aviso == PRE_CUENTA_CON_PENDIENTES || aviso == PRE_CUENTA_SIN_CONEXION || aviso == PRE_CUENTA_SIN_LEER ||
            aviso == PRE_CUENTA_CON_RECHAZO
        if (!deRechazo && !preCuenta && aviso != CAMBIOS_SIN_SINCRONIZAR && aviso != CUENTA_SIN_LEER_COBRAR) return
        val cuenta = tableSession.current() ?: return
        lecturaDelAviso?.cancel() // una lectura vieja no le gana a la nueva
        lecturaDelAviso = viewModelScope.launch {
            val trabajo = leerTrabajo(cuenta) ?: return@launch
            // La lectura pudo terminar ya en otra cuenta con el mismo texto.
            if (_blockedNotice.value != aviso || tableSession.current()?.orderId != cuenta.orderId) return@launch
            _blockedNotice.value = when {
                trabajo.rechazados > 0 -> if (preCuenta) avisoDePreCuentaConCambios(trabajo) else motivoDeRechazo(trabajo.cobroRechazado)
                !deRechazo -> aviso
                trabajo.intents > 0 -> if (preCuenta) PRE_CUENTA_CON_PENDIENTES else CAMBIOS_SIN_SINCRONIZAR
                else -> null
            }
        }
    }

    /**
     * hz:61702e3d:D3: las rondas «por sincronizar» de ESTA cuenta que el SERVIDOR rechazó. Nunca van a sincronizar: la pantalla
     * las pinta como rechazadas (las resuelve un gerente) en vez de con el relojito.
     */
    private val _rondasRechazadas = MutableStateFlow<Set<String>>(emptySet())
    val rondasRechazadas: StateFlow<Set<String>> = _rondasRechazadas.asStateFlow()

    /**
     * hz:61702e3d:D3: lo que la cola dice de cada ronda pintada «por sincronizar» (llave → estado; `null` = ya no tiene fila). La
     * rechazada se marca. La que un gerente marcó resuelta («Marcar resuelta» la saca del borrador en disco ANTES que su fila, D29, y
     * no manda acuse) se quita y se relee la cuenta, en vez de esperar a que el mesero salga al plano. Una ronda sin fila pero todavía
     * en el borrador (la app no alcanzó a encolarla), en vuelo o ya confirmada no se quita.
     */
    private var estadosDeRondas: Map<String, String?>? = null
    private fun aplicarEstadosDeRondas(estados: Map<String, String?>) {
        estadosDeRondas = estados
        _rondasRechazadas.value = estados.filterValues { it == com.avoqado.pos.core.data.local.database.SyncIntentEntity.STATUS_REJECTED }.keys
        val sinFila = estados.filter { (llave, estado) -> estado == null && llave != rondaEnVuelo && llave !in rondasConfirmadas }.keys
        if (sinFila.isEmpty()) return
        val scope = draftScope ?: return
        val enDisco = try { draftStore?.load(scope.first, scope.second)?.rounds?.keys ?: return } catch (_: Exception) { return }
        val resueltas = sinFila - enDisco
        if (resueltas.isEmpty()) return
        // Codex r1 #5 / r2 #3: sin la ronda, el saldo guardado puede ser viejo (otra caja pudo cambiar la cuenta): «por confirmar»
        // hasta que llegue la relectura, no «Pagar $X» con el número de antes.
        tableSession.current()?.let { s -> venueId?.let { v -> tableSession.marcarSaldoDesconocido(v, s.idsDeLaOrden, contextoDeSesion) } }
        saldoSinRedDelServidor = null // Codex r3 #2: con el piloto sin red, el saldo guardado en memoria también incluía la ronda
        draftRounds = draftRounds - resueltas
        _queued.value = _queued.value.filterNot { rondaDe(it.externalId) in resueltas }
        loadCheck()
    }

    init { // va DESPUÉS de declarar `_rondasRechazadas`: viewModelScope arranca la observación en el acto
        // hz:61702e3d:D3 (Codex r1 #1 y #2): cada ronda pintada «por sincronizar» se OBSERVA en la cola: Room avisa cada cambio de su
        // fila (el rechazo, «Marcar resuelta»), sin depender de un acuse, del contador de rechazos ni de que «Guardar» haya terminado.
        viewModelScope.launch {
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            _queued.map { lineas -> lineas.mapNotNull { rondaDe(it.externalId) }.distinct() }
                .distinctUntilChanged()
                .flatMapLatest { llaves ->
                    if (llaves.isEmpty()) kotlinx.coroutines.flow.flowOf(emptyMap())
                    else combine(llaves.map { llave -> syncOutbox.observarEstado(llave).map { llave to it } }) { it.toMap() }
                }
                // Codex r2 #2: si Room falla una vez, se vuelve a observar en 2 s (no se apaga para toda la pantalla).
                .retryWhen { causa, _ -> if (causa is CancellationException) false else { kotlinx.coroutines.delay(2_000); true } }
                .collect { aplicarEstadosDeRondas(it) }
        }
    }

    fun dismissBlockedNotice() {
        invalidateBlockedNotice()
    }

    /** El aviso en pantalla lo dejó el botón gris de «Recompensas» (se marca aquí, no comparando textos: Codex android r6 #5). */
    private var avisoDeRecompensas = false

    fun mostrarAvisoDeRecompensas(motivo: String) {
        pararAvisoDeColas()
        _blockedNotice.value = motivo
        avisoDeRecompensas = true
    }

    /**
     * El aviso que dejó un toque al botón gris de «Recompensas» describe un estado: si su motivo cambia (volvió la red, llegó el
     * saldo), dice el nuevo, o se va si ya se puede canjear. Vive en el VM: se renueva aunque la pantalla se recree. El aviso de otro
     * botón no se toca (Codex android r5 #2, r6 #5).
     */
    fun renovarAvisoDeRecompensas(motivoNuevo: String?) {
        if (!avisoDeRecompensas || _blockedNotice.value == null) return
        _blockedNotice.value = motivoNuevo
        if (motivoNuevo == null) avisoDeRecompensas = false
    }

    /**
     * El aviso describe un ESTADO ("esta cuenta no tiene cargos"). En cuanto el
     * mesero cambia ese estado —agrega un artículo, envía la ronda, se cambia de
     * cuenta— deja de ser cierto y pasa a mentir.
     *
     * 🔴 Visto el 2026-08-09: el aviso de un toque anterior seguía en pantalla
     * junto a una cuenta con una Corona de $45 y el botón "Pagar $45.00". El
     * comentario de arriba ya decía que debía irse "cuando el mesero hace otra
     * cosa"; eso nunca se programó.
     */
    private fun invalidateBlockedNotice() {
        pararAvisoDeColas()
        _blockedNotice.value = null
        avisoDeRecompensas = false
    }

    private fun pararAvisoDeColas() {
        vigilanciaDeColas?.cancel()
        vigilanciaDeColas = null
    }

    private fun mostrarAvisoDeColas(vId: String, s: TableSession.Active, motivo: String) {
        showBlockedReason(motivo)
        val cambios = database?.invalidationTracker?.createFlow("pending_payments", "pos_sync_intents") ?: return
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            // Un retenido puede seguir en PENDING, sin acuse ni cambio de recuento.
            combine(cambios, tableSession.active) { _, actual -> actual }.collectLatest { actual ->
                if (actual == null || actual.tableId != s.tableId || actual.idsDeLaOrden.none { it in s.idsDeLaOrden } ||
                    venueId != vId || tableSession.contextoActual() != contextoDeSesion) {
                    invalidateBlockedNotice()
                    return@collectLatest
                }
                val aviso = avisoDeDineroSinSubir(vId, actual)
                if (!currentCoroutineContext().isActive || tableSession.current() != actual || venueId != vId ||
                    tableSession.contextoActual() != contextoDeSesion) return@collectLatest
                if (aviso == null) releerTrasSubirElPago(vId, actual) else _blockedNotice.value = aviso
            }
        }
        vigilanciaDeColas = job
        job.start()
    }

    private fun releerTrasSubirElPago(vId: String, session: TableSession.Active) {
        invalidateBlockedNotice()
        tableSession.marcarSaldoDesconocido(vId, session.idsDeLaOrden, contextoDeSesion)
        marcarCambio()
        loadCheck()
    }

    private fun requireOnline(accion: String): Boolean {
        if (connectivityMonitor.isConnected.value) return true
        showSinRed("Sin conexión — $accion necesita internet; se habilita al volver la señal")
        return false
    }

    // Separar y fusionar YA no exigen que el cheque exista en el server: las
    // líneas enviadas sin red se referencian por su externalId y el cheque
    // provisional por su localOrderId, así que el reducer resuelve ambos. Por
    // eso aquí no hay guard: ver separar / mergeFrom.

    /** El payload del intent ADD_ITEMS (mismas opciones de JSON que la red). */
    private fun payloadDeRonda(session: TableSession.Active, requests: List<AddOrderItemRequest>) =
        kotlinx.serialization.json.buildJsonObject {
            if (session.isProvisional) {
                put("localOrderId", kotlinx.serialization.json.JsonPrimitive(session.orderId))
            } else {
                put("orderId", kotlinx.serialization.json.JsonPrimitive(session.orderId))
            }
            put(
                "items",
                wireJson.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(AddOrderItemRequest.serializer()), requests),
            )
        }

    /**
     * La ronda quedó en la cola: «Por sincronizar», comanda por LAN y stock local, como siempre. El mensaje lo
     * decide el llamador (Task 7 review, 2026-09-28) — puede ser genuinamente "sin red" (mesa provisional, o
     * fallo de red real) o "no se pudo confirmar" (409/5xx con red viva, ver [MENSAJE_RONDA_INCIERTA]).
     *
     * 🔴 D16 (`hz:e5ee98bc:D16`): la fila YA está en la cola, así que nada de aquí devuelve sus renglones a «por enviar» (otro
     * «Enviar» estrenaría llave y el SERVIDOR sumaría la ronda dos veces). Si la mesa cambió mientras se guardaba, sólo se cuida el
     * dinero: no se suma en memoria y el saldo queda en gris (se rearma de disco al cobrar).
     */
    private suspend fun marcarRondaEncolada(
        vId: String,
        session: TableSession.Active,
        lines: List<PendingLine>,
        intentId: String,
        onDone: (Boolean, String) -> Unit,
        mensaje: String = MENSAJE_RONDA_SIN_CONEXION,
    ) {
        sacarDePendientes(lines)
        // Otra sesión de la app (otro usuario o sucursal): ni dinero ni pantalla ni papel; el borrador la conserva.
        if (tableSession.contextoActual() != contextoDeSesion || venueId != vId) {
            tableSession.marcarSaldoDesconocido(vId, session.idsDeLaOrden, contextoDeSesion)
            _isSending.value = false
            onDone(false, RONDA_GUARDADA_MESA_CAMBIO)
            return
        }
        // Antes de cualquier espera (Codex r0 #2): si la pantalla se cierra después, la comanda ya salió.
        printRoundComandas(vId, session, lines, refreshFloor = false, servidorLaTiene = false, roundKey = intentId)
        marcarCambio()
        // Enqueue suspended: never add money to a session that changed meanwhile.
        var mesaCambio = tableSession.current() != session
        // hz:14c40593:D4: en una cuenta separada la ronda no siempre vale su precio (descuento, servicio): cuánto debe lo dice el disco, abajo.
        val porDisco = session.isProvisional && tieneSeparacion
        if (!mesaCambio && session.isProvisional && !porDisco) {
            tableSession.sumarRondaSinRed(valorRondaSinRedComprobado(lines.map { it.item }))
            // Sumar reemplaza Active: la cerca después de Room compara el estado POST-suma.
            val sessionDespuesDeSumar = tableSession.current() ?: session
            leerTrabajo(sessionDespuesDeSumar)
            mesaCambio = tableSession.contextoActual() != contextoDeSesion || venueId != vId || tableSession.current() != sessionDespuesDeSumar
        }
        if (mesaCambio || porDisco) tableSession.marcarSaldoDesconocido(vId, session.idsDeLaOrden, contextoDeSesion)
        // Espejo EXACTO de la llave de cada renglón: es lo que deja separar el cheque antes de que sincronice. Sólo en ESTA cuenta
        // y sin repetir lo que una recarga del borrador ya pintó.
        if (tableSession.current()?.idsDeLaOrden?.any { it in session.idsDeLaOrden } == true && !rondasEnCuentaAparte.containsKey(intentId)) {
            val yaPintados = _queued.value.mapNotNull { it.externalId }.toSet()
            // Del borrador: el SERVIDOR pudo confirmarla a otro precio mientras se leía el disco, y ahí ya está corregida (Codex r2 #3).
            val vigentes = draftRounds[intentId] ?: lines
            _queued.value = _queued.value + com.avoqado.pos.tables.data.stampTableRoundLines(vigentes, intentId).filterNot { it.externalId in yaPintados }
        }
        _isSending.value = false
        // Codex r5: la ronda que el SERVIDOR ya puso en una cuenta aparte dice dónde quedó, aunque la apertura sin red se haya promovido
        // mientras tanto (eso cuenta como «la mesa cambió»; el saldo ya quedó en gris arriba).
        val enCuentaAparte = rondasEnCuentaAparte[intentId]
        if (enCuentaAparte != null) onDone(true, textoDeCuentaAparte(enCuentaAparte))
        else if (mesaCambio) onDone(false, RONDA_GUARDADA_MESA_CAMBIO)
        else onDone(true, mensaje)
        // D5 · B2b: la ronda quedó en la cola; con el piloto, «Pagar $X» ya la cuenta (foto + esta ronda).
        if (!session.isProvisional) refrescarSaldoSinRed()
        // hz:28d26371:D2: también sin nada separado. Con un 10 % en la cola, la ronda sube el cobro y lo sumado en memoria se queda corto.
        else if (porDisco || !mesaCambio) { saldoSinRedDeDisco(); tableSession.current()?.let { leerTrabajo(it) } }
        tableSession.current()?.let { leerLoQueFrenaSeparar(vId, it) } // la ronda ya cuenta para «Deshacer separación»
        // Corte E: la venta offline descuenta el stock local aproximado. Si falla, la ronda sigue guardada (D16).
        try {
            productsRepository.applyLocalSale(
                lines.mapNotNull { line ->
                    (line.item.type as? CartItemType.ProductItem)?.let { it.productId to line.item.quantity }
                },
            )
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { android.util.Log.w("🍽️ TableOrder", "No se pudo descontar el stock local de la ronda: ${e.message}") }
    }

    /**
     * Comandas por curso, por el MISMO despachador del mostrador (spec 2026-09-27 §5): refresca la config con tope de
     * 1.5 s, rutea, decide por estación (`KitchenDeliveryPolicy`) e INSISTE si la impresora no contesta, con aviso.
     * Funciona con o sin internet: la config usa su cache si el refresh falla.
     *
     * 🔴 SIN guard por estaciones (offline-first §4.1a): el motor es fail-open ("SIN ESTACIÓN") y la impresora KITCHEN
     * local recibe lo no ruteado. En este dominio el fail-safe jamás puede ser no imprimir.
     *
     * 🔴 NO en `viewModelScope`: esta pantalla muere cuando el mesero regresa al plano, casi siempre justo después de
     * mandar la ronda. `despacharEnFondo` corre en el ámbito del despachador (vive con la app): el reintento sigue y una
     * comanda que no sale se guarda y se avisa aunque la mesa ya esté cerrada.
     *
     * @param servidorLaTiene `true` si la ronda llegó EN LÍNEA (el servidor arma su comanda de pantalla); `false` si
     *   quedó en la cola (las estaciones «sólo pantalla» salen en papel de respaldo).
     * @param roundKey la llave de la ronda: `round:<roundKey>` es su folio en el servidor.
     */
    private fun printRoundComandas(
        vId: String,
        session: TableSession.Active,
        lines: List<PendingLine>,
        refreshFloor: Boolean,
        servidorLaTiene: Boolean,
        roundKey: String,
    ) {
        if (refreshFloor) viewModelScope.launch { repository.refresh(vId) }
        val ruteo = draftRouting[roundKey]
        haciaCocina {
            // Comandas route catalog products only — custom amounts ride to the check but never to kitchen. One batch per course so
            // each ticket reads "Mesa 8 · Aperitivos" (el mismo armado que «Volver a imprimir»).
            val letrero = letreroDeCocina(session)
            val pedidos = com.avoqado.pos.tables.data.pedidosDeLaRonda(lines, roundKey, session.tableNumber, ruteo, etiqueta = letrero.etiqueta.orEmpty(), nota = letrero.nota)
            if (pedidos.isEmpty()) return@haciaCocina
            comandaDispatcher.despacharEnFondo(
                venueId = vId,
                orderNumber = session.orderNumber,
                pedidos = pedidos.map { it.copy(hoja = comandasPendientesStore.hoja(nota = letrero.nota)) }, // una hoja por tiempo, en disco antes de imprimir
                // «La libreta» con el id REAL de la orden; una mesa provisional todavía no lo tiene.
                orderId = session.orderId.takeUnless { session.isProvisional },
                servidorLaTiene = servidorLaTiene,
                origenDelFolio = "round:$roundKey",
                alCambiarEstado = { avisarComandaDeRonda(it) },
            )
        }
    }

    /** Empieza en el acto, y si la hoja espera su letrero ([letreroDeCocina]), salirse de la mesa no la corta. */
    private fun haciaCocina(hoja: suspend () -> Unit) {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { hoja() } }
    }

    /**
     * La comanda de una ronda que no salió se DICE en la mesa, nunca en silencio, y si hay qué reenviar ya está en el
     * almacén de comandas pendientes (`ComandasPendientesStore.Hoja`): el reloj de `ReplayDeComandasPendientes` la vuelve a mandar en cuanto la
     * impresora conteste y Cobrar muestra el aviso con «Volver a imprimir». Mismo trato que la venta de mostrador.
     */
    private fun avisarComandaDeRonda(estado: com.avoqado.pos.printing.data.EstadoDeComanda) {
        if (estado !is com.avoqado.pos.printing.data.EstadoDeComanda.NoSalio) return
        // D6 de Flautas (20-nov): la ronda llegó EN LÍNEA (el servidor le armó su comanda de pantalla) y lo único sin papel es
        // una estación «sólo pantalla» sin impresora: la pantalla ya la tiene. Avisar en cada ronda era falso; la franja de la
        // racha dice fijo si la pantalla no se alcanza por el WiFi. (La marca D2 de «negocio sin cocina» NO calla la mesa:
        // Codex r1 #4, una caja sin la config descargada la pondría y perdería un aviso real.)
        if (estado.pantallaLaRecibe) return
        decirQueNoSalio(estado)
    }

    /** Sólo el aviso en la mesa: la hoja ya la guardó el despachador (guardarla otra vez reviviría una que alguien acaba de resolver). */
    private fun decirQueNoSalio(estado: com.avoqado.pos.printing.data.EstadoDeComanda.NoSalio) {
        // m-1 (Task 9 review, ronda 1): `showError` escribe tres StateFlow por separado y no es atómico;
        // `despacharEnFondo` llama esto desde `Dispatchers.Default`, así que sin saltar a Main un
        // showMessage/showError concurrente del hilo principal podía mezclarse a medias (el texto de esta
        // comanda con el `isError` de otro aviso). El guardado de arriba se queda FUERA del `launch`: tiene que
        // escribirse aunque la pantalla ya no exista; el aviso en pantalla, en cambio, es un no-op inofensivo en
        // ese caso — lo que importa ya quedó en el almacén, que es lo que lee Cobrar.
        //
        // Ronda 2 (revisión de suite completa): el guard `viewModelScope.isActive` es el arreglo de RAÍZ, no un
        // parche de prueba. Con la pantalla ya cerrada (`viewModelScope` cancelado), `.launch{}` de todos modos
        // intenta despachar hacia `Dispatchers.Main` antes de notar la cancelación — en un dispositivo real eso
        // es gratis (el Main real de Android nunca "falta"), pero en la suite de pruebas el Main del harness
        // puede estar entre tests (reseteado por un `MainDispatcherRule` que ya terminó) cuando este despacho de
        // fondo por fin llega, y el intento revienta con una excepción FATAL de la maquinaria de corrutinas que
        // ninguna de las dos partes puede atrapar — se reporta, sin relación, contra el SIGUIENTE test que
        // arranque (`UncaughtExceptionsBeforeTest`, visto en la suite completa: 1001156 →
        // run-avoqado-android.DQXu57). Comprobar `isActive` ANTES de intentar el `launch` evita el despacho
        // entero cuando ya no hay nadie mirando — ni un StateFlow que nadie lee ni una corrutina que arriesgue
        // tocar Main. No es un caso nuevo para el mesero: la pantalla YA se fue, así que no hay diferencia
        // observable con lanzar y que se cancele sola.
        if (viewModelScope.isActive) {
            viewModelScope.launch {
                showError(mensajeComandaNoSalio(estado.estaciones), pistaDeComanda(estado))
            }
        }
    }

    // MARK: - Sent-item actions

    /** "Dar de cortesía" on an already-sent line. */
    fun compSentItem(itemId: String, reason: String) {
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        bloqueoDeSaldo(vId, session)?.let { showBlockedReason(it); return }
        if (!requireOnline("la cortesía de un producto enviado")) return
        viewModelScope.gesto {
            mutarCuenta(vId, session) { mutar { repository.compItem(vId, session.orderId, itemId, reason)  }}.fold(
                onSuccess = {
                    showMessage("Producto de cortesía — $reason")
                    repository.refresh(vId)
                },
                onFailure = { e ->
                    showError(com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "No se pudo dar de cortesía"), causa = e)
                },
            )
        }
    }

    /**
     * «Anular producto» (Flautas, 20-nov): quita UN renglón ya enviado de la cuenta. Mismas puertas que la cortesía: sin red no se
     * encola (dice «Sin conexión»), un cobro con saldo en curso lo frena y, sin `orders:void`, el SERVIDOR pide el PIN del gerente.
     */
    fun voidSentItem(itemId: String, reason: String) {
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        bloqueoDeSaldo(vId, session)?.let { showBlockedReason(it); return }
        if (!requireOnline("cancelar un producto enviado")) return
        val vista = _check.value?.takeIf { it.id in session.idsDeLaOrden }
        viewModelScope.gesto {
            mutarCuenta(vId, session) { mutar { repository.voidItemDeLaMesa(vId, session.orderId, itemId, reason, vista) } }.fold(
                onSuccess = { version ->
                    // La versión que devolvió el SERVIDOR: sin ella, el siguiente Enviar daría 409 hasta releer la cuenta.
                    if (version != null && tableSession.contextoActual() == contextoDeSesion && tableSession.current()?.orderId == session.orderId)
                        tableSession.updateVersion(version)
                    showMessage("Producto cancelado — $reason")
                    repository.refresh(vId)
                },
                onFailure = { e ->
                    // Codex r1 #9: sin respuesta (WiFi sin salida, corte a medias) no se sabe si el SERVIDOR lo anuló: se dice así, en
                    // gris, y la relectura de `mutar` enseña la cuenta real en cuanto vuelva la señal. Nunca «no se anuló» a ciegas.
                    // Codex r4 #5: un 502–504 del intermediario tampoco dice si el SERVIDOR lo anuló (igual que al enviar una ronda).
                    if (com.avoqado.pos.core.data.network.ServerErrorText.isOffline(e) || isNetworkError(e)) showSinRed(ANULAR_SIN_CONFIRMAR)
                    else showError(com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "No se pudo cancelar el producto"), hint = e.dineroSinSubir)
                },
            )
        }
    }

    /** El mensaje se quitó. [mensaje] y [numero] = el que se estaba enseñando: si ya llegó otro encima, ése se queda (hz:dcc82294:D6, auditoría r3 #5). */
    fun consumeActionMessage(mensaje: String? = null, numero: Int = lector.numero.value) {
        if (numero != lector.numero.value || (mensaje != null && mensaje != _actionMessage.value)) return
        lector.seLeyo()
        borrarMensaje()
        decirLoPendiente()
    }

    /** Lo quita sin que se haya leído: lo que decía sigue pendiente. */
    private fun borrarMensaje() {
        lector.seDice(emptySet())
        _actionMessage.value = null
        _mensajeSinRed.value = null
    }

    /** "Mover" — moves the check to another table. The session's table context
     *  goes stale, so on success the caller exits to the floor plan. */
    fun moveTable(targetTableId: String, onDone: (Boolean, String) -> Unit) {
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        viewModelScope.gesto {
            mutarCuenta(vId, session, revisarSaldo = false) { mutar { repository.moveOrder(vId, session.orderId, targetTableId)  }}.fold(
                onSuccess = { aplicado ->
                    // hz:dcc82294:D6: lo que quedó en la cola se dice sin releer el plano, que con el SERVIDOR mudo tarda hasta 30 s más: quien
                    // salía en ese rato no se enteraba. El plano se relee solo al entrar. Igual al dividir por puesto y al cancelar.
                    if (aplicado == com.avoqado.pos.tables.data.Aplicado.AHORA) repository.refresh(vId)
                    tableSession.finalizar(vId, session.idsDeLaOrden, contextoDeSesion)
                    // D19: sólo un 2xx es «movida»; sin red quedó en la cola. Esta pantalla se cierra: el plano lo dice completo.
                    if (aplicado != com.avoqado.pos.tables.data.Aplicado.AHORA) {
                        onDone(true, com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR)
                        return@fold
                    }
                    val target = repository.tables.value.firstOrNull { it.id == targetTableId }
                    onDone(true, "Cuenta movida a ${etiquetaDeMesa(target?.number ?: "")}".trim())
                },
                onFailure = { e ->
                    if (e.sinConfirmarTrasAutorizar()) showError(com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "No se pudo mover la cuenta"), causa = e)
                    else onDone(false, com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "No se pudo mover la cuenta"))
                },
            )
        }
    }

    /** "Asignar" — reassigns the check to another waiter (stays on screen). */
    fun assignWaiter(staffId: String, staffName: String) {
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        viewModelScope.gesto {
            mutarCuenta(vId, session, revisarSaldo = false) { mutar { repository.assignOrder(vId, session.orderId, staffId)  }}.fold(
                onSuccess = { aplicado ->
                    // D24: sólo un 2xx es «asignada»; sin red quedó en la cola (aviso gris). La pantalla no se cierra.
                    avisarAplicado(aplicado, "Cuenta asignada a $staffName")
                    repository.refresh(vId) // después de decirlo (hz:dcc82294:D6)
                },
                onFailure = { e -> showError(com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "No se pudo asignar la cuenta"), causa = e) },
            )
        }
    }

    /**
     * "Cortesía en la cuenta" — comps EVERY line with one reason. [loQueVe]: los renglones que se veían al ABRIR la ventana del motivo; si
     * queda en la cola, cubre ésos y no lo que otra caja agregue después (hz:1c2e2347:D7).
     */
    fun compWholeCheck(reason: String, loQueVe: List<String> = renglonesALaVista()) {
        // hz:9520ac8a:D2 (Codex r4 #1, cambio de planteamiento): mientras un cupón se valida, ningún otro descuento sale de esta cuenta:
        // así el cupón nunca se cruza con un cambio que empezó después de revisar la cola.
        if (_aplicandoCupon.value) { showError(CUPON_VALIDANDOSE); return }
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        bloqueoDeSaldo(vId, session)?.let { showBlockedReason(it); return }
        // Con otro cambio en camino, [unSoloEnvio] lo ignoraría callado y el motivo ya elegido se perdería: se dice. La marca lleva la cuenta:
        // el mismo botón en OTRA, mientras la primera se relee, no es un doble toque.
        val marca = "$CORTESIA_DE_LA_CUENTA:${session.orderId}"
        if (_botonEnCurso.value.let { it != null && it != marca }) { showBlockedReason(CUENTA_SE_ACTUALIZA); return }
        unSoloEnvio(marca) {
            conPermisoOPin(vId, session, "orders:comp", com.avoqado.pos.core.domain.RoleManager(secureStorage).canCompOrders,
                hecho = "Cuenta de cortesía — $reason", siNo = "No se pudo dar la cortesía",
                pedido = { cuenta -> cuenta.version?.let { version ->
                    val centavos = round(cuenta.total * 100).toInt()
                    PedidoConPin(LlavesDeMesa.cortesia(cuenta.id, version, centavos), TextosDeMesaConPin.darCortesia(centavos),
                        yaNoHaceFalta = TextosDeMesaConPin.SIN_PRODUCTOS_POR_REGALAR.takeIf { cuenta.items.all { it.isCortesia } }) { token, sello ->
                        mutarCuenta(vId, session, pasaConDinero = true) { mutar { repository.cortesiaEnLinea(vId, cuenta.id, reason, version, centavos, token, sello) } }
                    }
                } },
            ) {
                mutarCuenta(vId, session) { mutar { repository.compWholeOrder(vId, session.orderId, reason, loQueVe) } }.fold(
                    onSuccess = { aplicado ->
                        // hz:95925cb6:D2: sólo un 2xx es «de cortesía»; sin red quedó en la cola (aviso gris).
                        avisarAplicado(aplicado, "Cuenta de cortesía — $reason")
                        viewModelScope.launch { repository.refresh(vId) } // el plano no detiene los demás botones de la cuenta
                    },
                    onFailure = { e ->
                        showError(com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "No se pudo dar la cortesía"), causa = e)
                    },
                )
            }
        }
    }

    // MARK: - Con el PIN de un gerente (permisos 4e-5, hz:1c2e2347:D7)

    /**
     * Lo que autoriza un gerente, armado con UNA lectura del SERVIDOR: la [llave] de su PIN, lo que lee en el teclado y la petición con
     * esos mismos números. [yaNoHaceFalta] = la cuenta ya está así: se dice, sin teclado.
     */
    private class PedidoConPin(val llave: String, val contexto: String, val yaNoHaceFalta: String? = null,
        val enviar: suspend (token: String, sello: Long) -> Result<Unit>)

    /**
     * «Cortesía en la cuenta» y el cobro por servicio. Con el permiso, o con «PIN de gerente» apagado, corre [sinPin]: lo de siempre, con su
     * cola. Si no, un gerente autoriza lo que dice la última lectura ([pedido]; nunca lo que está sin mandar en la pantalla) y sale SÓLO en
     * línea. El PIN se guarda hasta que el SERVIDOR contesta: con la respuesta perdida, el mismo toque repite con el mismo y no se hace dos
     * veces. Va dentro de [unSoloEnvio].
     */
    private suspend fun conPermisoOPin(vId: String, session: TableSession.Active, permiso: String, tienePermiso: Boolean,
        hecho: String, siNo: String, pedido: (OrderDetail) -> PedidoConPin?, sinPin: suspend () -> Unit) {
        val libre = tienePermiso || !pin.prendido()
        val sello = pin.sello()
        fun sigueAqui() = pin.sello() == sello && bloqueoDeSaldo(vId, session, revisarSaldo = false) == null
        fun leido() = _check.value?.takeIf { it.id == session.orderId }?.let(pedido)
        suspend fun nadaPendiente(): Boolean {
            if (_aplicandoCupon.value) { showError(CUPON_VALIDANDOSE); return false }
            // Con red, lo que falta por subir es la apertura de la cuenta.
            val sinRed = if (connectivityMonitor.isConnected.value) TextosDeMesaConPin.CAMBIOS_SIN_SUBIR else TextosPedidosEnLinea.PIN_SIN_RED
            return cuentaSinPendientes(vId, session, AvisosDePendientes(sinRed, TextosDeMesaConPin.CAMBIOS_SIN_SUBIR,
                conCobro = CUENTA_SE_ACTUALIZA, TextosDeMesaConPin.EFECTIVO_POR_REVISAR))
        }

        if (!libre) {
            if (!nadaPendiente()) return
            if (leido() == null) { borrarMensaje(); loadCheck(); esperarLaRelectura() }
        }
        val visto = leido()
        if (visto == null) {
            // Si la relectura falló, [loadCheck] ya dijo por qué.
            if (libre) sinPin() else if (_actionMessage.value == null) showError(CUENTA_SE_ACTUALIZA)
            return
        }
        if (!libre && visto.yaNoHaceFalta != null) { showError(visto.yaNoHaceFalta); return }
        val token = when (val envio = pin.autorizar(visto.llave, permiso, libre, visto.contexto)) {
            is PinAtado.Envio.ConPin -> envio.token
            PinAtado.Envio.SinPin -> { sinPin(); return }
            PinAtado.Envio.SinRed -> { showSinRed(TextosPedidosEnLinea.PIN_SIN_RED); return }
            PinAtado.Envio.NoMandar -> return
        }

        // Con el teclado abierto todo pudo cambiar: se revisa otra vez y la llave se arma con la última lectura. De aquí a `mutar` ya no se
        // suspende nada.
        if (sigueAqui() && !nadaPendiente()) return
        if (!sigueAqui()) { pin.olvidar(visto.llave); return }
        val ahora = leido()
        if (ahora == null || ahora.llave != visto.llave) { pin.olvidar(visto.llave); showError(TextosDeMesaConPin.CUENTA_CAMBIO); return }
        val error = ahora.enviar(token, sello).exceptionOrNull()

        // También un 200 puede volver ya con otra persona o con otra cuenta en la pantalla: aquí no se dice nada. Lo que no se pudo o no se
        // supo queda en el aviso de la cuenta (hz:4df35876:D1).
        if (error is SesionCambiada || pin.sello() != sello) { pin.olvidarTodo(); return }
        val aqui = sigueAqui()
        if (error == null) {
            pin.olvidar(visto.llave)
            if (!aqui) return
            showMessage(hecho)
            viewModelScope.launch { repository.refresh(vId) } // el plano no detiene la hoja
            return
        }
        // Sólo un «no» del SERVIDOR es definitivo. La red, un 401, un 429, un 5xx o lo que contesta un intermediario no dicen si entró.
        val http = error as? retrofit2.HttpException
        // hz:4df35876:D1: con uno igual todavía en camino, éste ni salió: se dice. Su PIN queda para cuando aquél termine.
        if (error.message.let { it == com.avoqado.pos.tables.domain.CAMBIO_EN_CAMINO || it == com.avoqado.pos.tables.domain.CARGO_EN_CAMINO }) {
            if (aqui) showError(error.message.orEmpty())
            return
        }
        if (http == null || http.code() !in 400..499 || http.code() == 401 || OrderRepository.esTransitorio(http)) {
            if (aqui) showSinRed(com.avoqado.pos.tables.domain.NO_SE_PUDO_CONFIRMAR)
            return
        }
        pin.olvidar(visto.llave)
        if (!aqui) return
        val cuerpo = http.response()?.errorBody()?.source()?.peek()?.readUtf8() // `peek`: el renglón que sigue lo vuelve a leer para sacar su texto
        showError(com.avoqado.pos.core.data.network.ServerErrorText.humanize(http, siNo))
        // Lo autorizado ya no es lo que hay: `mutar` ya relee la cuenta; falta el catálogo (el dueño pudo cambiar el cobro).
        if (http.code() == 403 && cuerpo?.let(::codigoDeNegocio) == OnlineOrdersRepository.AUTORIZACION_NO_SIRVE) loadServiceCharges()?.join()
    }

    /**
     * hz:0dc01bdd:D1: el tipo de pedido de la cuenta es el último que se eligió aquí y que su última lectura todavía no trae; si no hay, el de
     * la lectura ([tipoDelPedido]). Lo elegido vive en la cola, escrito antes de tocar la red; esto es su copia, para contestar sin esperar al
     * disco: (cuenta, lo elegido para ella).
     */
    private var tiposElegidos by mutableStateOf<Pair<String, EscritoAqui>?>(null)
    /** hz:15ec4b14:D25: la nota de la cuenta se decide igual que el tipo, con las mismas lecturas. */
    private class EscritoAqui(val tipos: List<TipoElegido>, val notas: List<TipoElegido>)
    /**
     * hz:0dc01bdd:D3 (Codex r1 #4): la cuenta abierta sin red nace «En el local» y no hay nada que leerle, pero sólo se dice cuando la cola ya
     * contestó que nada lo cambió: antes, «Guardar» le quitaría el «Recoger» que ya traía. Va al final: todo lo demás le gana.
     */
    private var naceEnElLocal by mutableStateOf<String?>(null)
    /** (cuenta, lo leído). Sin él, el tipo de la cuenta guardada y todo lo elegido aquí le gana. */
    private var tipoVisto by mutableStateOf<Pair<String, TipoVisto>?>(null)
    /** Cuándo se pidió la lectura que trajo [tipoVisto]; 0 = la guardada. */
    private var tipoPedidoEn = 0L
    private val leyendoTipos = Mutex()
    /**
     * El tipo (o la nota: [tipo] null) que «Guardar» todavía está escribiendo en la cola. La pastilla ya lo enseña; lo que sale a cocina espera a
     * [termino].
     */
    private class GuardandoTipo(val cuenta: String, val tipo: String?) { val termino = CompletableDeferred<Unit>() }
    private var guardandoTipo by mutableStateOf<GuardandoTipo?>(null)

    /** Las llaves de ESTA cuenta, también con la que nació si se separó sin internet. Las que se juntaron en ella no: traían su propio tipo. */
    private fun llavesDeSuTipo(s: TableSession.Active, leida: OrderDetail? = chequeLeido): Set<String> =
        s.idsDeLaOrden + listOfNotNull(leida?.takeIf { it.id == s.orderId }?.separadaDe?.newLocalOrderId)

    /** Pone al día la copia y la devuelve; null = la cola no se pudo leer. */
    private suspend fun leerTipos(vId: String, s: TableSession.Active, leida: OrderDetail? = chequeLeido): EscritoAqui? = leyendoTipos.withLock {
        val elegidos = try { llavesDeSuTipo(s, leida).let { EscritoAqui(syncOutbox.tiposElegidos(vId, it), syncOutbox.notasEscritas(vId, it)) } } catch (e: CancellationException) { throw e } catch (_: Exception) { return@withLock null }
        if (venueId == vId && tableSession.current()?.idsDeLaOrden.orEmpty().any { it in s.idsDeLaOrden }) {
            tiposElegidos = s.orderId to elegidos
        }
        if (elegidos.tipos.isEmpty() && s.isProvisional && !draftRecoveryFailed) naceEnElLocal = s.orderId
        elegidos
    }

    private suspend fun alPedirLaCuenta(vId: String): AlPedirLaCuenta? =
        try { syncOutbox.alPedirLaCuenta(vId) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    /**
     * La cuenta se leyó (al abrirla o al reimprimir): qué tipo trae y hasta qué fila. Nunca toca la cuenta ni si está al
     * día: eso ya lo decidió quien la leyó. Si la cola no se puede leer, vale la marca de antes.
     */
    private suspend fun anotarElTipo(vId: String, s: TableSession.Active, leida: OrderDetail, alPedir: AlPedirLaCuenta?): TipoVisto {
        val elegidos = leerTipos(vId, s, leida)
        val antes = vistoEn(s, leida)
        if (alPedir != null && alPedir.pedidaEn < tipoPedidoEn && tipoVisto?.first == leida.id) return antes // ya llegó una más nueva (Codex r11)
        val visto = TipoVisto(leida.orderType, elegidos?.let { alPedir?.leidaHasta(it.tipos) } ?: antes.hasta,
            leida.specialRequests, elegidos?.let { alPedir?.leidaHasta(it.notas) } ?: antes.notaHasta)
        if (venueId == vId && tableSession.current()?.orderId == leida.id) {
            tipoVisto = leida.id to visto
            tipoPedidoEn = alPedir?.pedidaEn ?: tipoPedidoEn
            if (draftScope == vId to leida.id) runCatching { persistDraft(tipo = visto) }
        }
        return visto
    }

    /** hz:2eb4740a:D14: los grupos de los clientes que se eligieron aquí («» = sin grupo), como [leerTipos]. Aparte: lo que sale a cocina no los espera. */
    private suspend fun leerGrupos(vId: String, s: TableSession.Active, leida: OrderDetail? = chequeLeido): List<TipoElegido>? =
        try { syncOutbox.gruposElegidos(vId, llavesDeSuTipo(s, leida)).also { grupos ->
            if (venueId == vId && s.orderId in tableSession.current()?.idsDeLaOrden.orEmpty()) clientePorSubirDe = s.orderId.takeIf { grupos.any { !it.confirmado } }
        } } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    /** Manda el cliente que se eligió aquí mientras la lectura no lo traiga; si no, el de la lectura. */
    private suspend fun seguirAlGrupoLeido(vId: String, s: TableSession.Active, leida: OrderDetail, alPedir: AlPedirLaCuenta, sigueVigente: () -> Boolean) {
        val grupos = leerGrupos(vId, s, leida) ?: return
        if (!sigueVigente() || venueId != vId || tableSession.current()?.orderId != leida.id) return
        val porLlegar = tipoDelPedido(grupos, alPedir.leidaHasta(grupos), null)
        // Un SERVIDOR anterior no dice el grupo: lo decidido se queda.
        if (porLlegar == null && leida.customerGroup == com.avoqado.pos.loyalty.data.FichaDelEscaneo.SIN_LEER) return
        seguirAlGrupo(GrupoDecidido(if (porLlegar != null) porLlegar.ifEmpty { null } else leida.grupoId, grupos.maxOfOrNull { it.seq } ?: 0L))
    }

    /** Lo que se eligió sin internet y la pantalla no alcanzó a ver: se salió de la mesa, o la app se cerró, antes de quedar en la cola. */
    private suspend fun seguirAlGrupoDeLaCola(vId: String, s: TableSession.Active) {
        val grupos = leerGrupos(vId, s) ?: return
        if (venueId != vId || s.orderId !in tableSession.current()?.idsDeLaOrden.orEmpty()) return
        grupos.lastOrNull { it.seq > decidido.hasta }?.let { seguirAlGrupo(decidido.copy(grupoId = it.tipo.ifEmpty { null }, hasta = it.seq)) }
    }

    private fun vistoEn(s: TableSession.Active, leida: OrderDetail?): TipoVisto = tipoVisto?.takeIf { it.first in s.idsDeLaOrden }?.second
        ?: TipoVisto(leida?.takeIf { it.id in s.idsDeLaOrden }?.orderType, 0)

    private fun tipoDe(s: TableSession.Active, leida: OrderDetail? = _check.value): String? =
        guardandoTipo?.takeIf { it.cuenta in s.idsDeLaOrden }?.tipo ?: tipoEscrito(s, vistoEn(s, leida))

    /** El tipo sin lo que «Guardar» todavía no escribe, según la copia en memoria. */
    private fun tipoEscrito(s: TableSession.Active, visto: TipoVisto): String? =
        tipoDelPedido(tiposElegidos?.takeIf { it.first in s.idsDeLaOrden }?.second?.tipos.orEmpty(), visto.hasta, visto.tipo)
            ?: "DINE_IN".takeIf { naceEnElLocal in s.idsDeLaOrden }

    /** hz:0dc01bdd:D5: se descifra en cada lectura: la pantalla lo recuerda. */
    val vendeComida: Boolean get() = !giroSinComida(secureStorage.venueType)

    /**
     * null = todavía no se sabe: al abrir, la cuenta guardada puede traer uno viejo y lo elegido después sigue sin leerse de la cola (Codex r2
     * de D3, #3). [leida]: la cuenta que la pantalla está observando, para que se repinte con ella.
     */
    internal fun tipoDeLaCuenta(leida: OrderDetail? = _check.value): String? = tableSession.current()?.takeIf(::tiposLeidos)?.let { tipoDe(it, leida) }
    private fun tiposLeidos(s: TableSession.Active) = tiposElegidos?.first in s.idsDeLaOrden

    /** hz:0dc01bdd:D3 (Codex, código r1 #2): ya pagada, su tipo no se cambia. El aviso va encima: el de «Pagar» no se ve en el menú del teléfono. */
    internal fun puedeCambiarElTipo(): Boolean = (motivoCobradaAqui == null).also { if (!it) showError("La cuenta ya se pagó: el tipo de pedido ya no se cambia.") }

    /** La última lectura de [letreroDeCocina]. No es hija de la pantalla (la hoja sale aunque el MESERO se vaya): quien apaga la app la espera aparte. */
    internal var leyendoParaCocina: Job? = null
        private set

    /**
     * hz:0dc01bdd:D1 y hz:15ec4b14:D25: la ÚNICA puerta por la que salen a cocina el tipo y la nota de la cuenta (ronda, «¡MARCHAR!», liberar,
     * urgente y reimprimir): «Mesa 5 · Para llevar» y «alérgico a la nuez», en papel y en pantalla. [mesa]: cómo se llama hoy. Dice lo que
     * quedó escrito en este aparato: espera el «Guardar» en camino y lee la cola en ese momento; la copia en memoria es para la pastilla. Con tope:
     * una comanda nunca se queda atorada por su letrero. [leida] y [visto] son de cuando se tocó: al esperar, la mesa a la vista puede ser otra.
     */
    internal suspend fun letreroDeCocina(s: TableSession.Active, mesa: String = s.etiqueta, leida: OrderDetail? = _check.value): LetreroDeCocina =
        letreroDeCocina(s, mesa, leida, vistoEn(s, leida))

    private suspend fun letreroDeCocina(s: TableSession.Active, mesa: String, leida: OrderDetail?, visto: TipoVisto): LetreroDeCocina {
        val vId = venueId
        // Aparte: una lectura trabada en el disco no se corta, así que el tope sólo sirve si nadie la espera a ella (Codex r6 #4).
        val leyendo = viewModelScope.async(NonCancellable) {
            while (true) (guardandoTipo?.takeIf { it.cuenta in s.idsDeLaOrden } ?: break).termino.await()
            vId?.let { leerTipos(it, s, leida) }
        }
        leyendoParaCocina = leyendo
        val elegidos = withTimeoutOrNull(ESPERA_DEL_TIPO_MS) { leyendo.await() } ?: return LetreroDeCocina(
            etiquetaConTipo(mesa, tipoEscrito(s, visto)), notaDe(s, leida, visto)) // el disco no contestó: lo último que se supo
        return LetreroDeCocina(etiquetaConTipo(mesa, tipoDelPedido(elegidos.tipos, visto.hasta, visto.tipo)), notaDe(s, leida, visto, elegidos.notas))
    }

    /** hz:15ec4b14:D25: la nota de la cuenta: la última que se escribió aquí y su lectura todavía no trae; si no, la leída. `null` = sin nota. */
    private fun notaDe(s: TableSession.Active, leida: OrderDetail?, visto: TipoVisto,
        notas: List<TipoElegido> = tiposElegidos?.takeIf { it.first in s.idsDeLaOrden }?.second?.notas.orEmpty()): String? {
        val (nota, hasta) = com.avoqado.pos.tables.data.notaVista(visto, leida?.takeIf { it.id in s.idsDeLaOrden })
        return notaParaCocina(tipoDelPedido(notas, hasta, nota))
    }

    /** La que enseña «Nombre y notas», también la que sigue por subir. */
    internal fun notaDeLaCuenta(): String = tableSession.current()?.let { notaDe(it, _check.value, vistoEn(it, _check.value)) }.orEmpty()

    /**
     * Detalles del cheque (nombre/notas/comensales/cliente/tipo de pedido). null = sin cambio. [notes] sólo si de verdad cambió: con algo ya en
     * cocina, sale su hoja «CAMBIÓ LA NOTA» ([avisarLaNotaACocina]).
     */
    fun updateDetails(name: String? = null, notes: String? = null, covers: Int? = null, customerId: String? = null, orderType: String? = null,
        customerGroupId: String? = null) {
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        if (orderType != null && !puedeCambiarElTipo()) return // la pudieron cobrar en otra caja con la ventana abierta
        // hz:14c40593:D14: al cambiar los comensales, el SERVIDOR pone o quita el cobro por servicio que va solo. Lo demás no toca el dinero.
        val cambianComensales = covers != null && covers != _check.value?.covers
        val soloElTipo = orderType != null && name == null && notes == null && covers == null && customerId == null
        // hz:0dc01bdd:D1. Se escriben en orden: esperar a la última espera también a las anteriores, y su tipo no se deja de enseñar.
        val eligiendo = if (orderType == null && notes == null) null else GuardandoTipo(session.orderId,
            orderType ?: guardandoTipo?.takeIf { it.cuenta in session.idsDeLaOrden }?.tipo).also { guardandoTipo = it }
        fun yaEscrito() { if (guardandoTipo === eligiendo) guardandoTipo = null; eligiendo?.termino?.complete(Unit) }
        // Antes de `mutar`, que la deja «por releer». Con la cuenta leída hace poco, no con «hay internet»: esa señal no dice si ESTA cuenta se puede leer
        // (SERVIDOR caído que contesta 503, tableta que durmió). Dos vueltas de la revisión de cada 10 s.
        val seVeTodo = session.isProvisional || cuentaAlDiaAqui && relojMs() - cuentaVistaEnMs < 2 * VIGIA_DE_OTROS_APARATOS_MS
        suspend fun avisar(rechazada: Boolean = false) = runCatching { avisarLaNotaACocina(vId, session, seVeTodo, rechazada) }.onFailure { android.util.Log.e("🍽️ TableOrder", "No se pudo avisar la nota a cocina: ${it.message}", it) }
        var avisada = false
        var otroGrupo = false
        fun enEstaCuenta() = venueId == vId && session.orderId in tableSession.current()?.idsDeLaOrden.orEmpty()
        val turno = Any()
        suspend fun guardar() = repository.updateOrderDetails(
            vId, session.orderId,
            com.avoqado.pos.tables.data.OrderDetailsRequest(name = name, notes = notes, covers = covers, customerId = customerId, orderType = orderType),
            // En cuanto queda escrita, sin esperar al SERVIDOR: con la red lenta, la cocina se entera a tiempo de una alergia.
            // Un tropiezo con el papel nunca puede tirar la nota ya escrita.
            alGuardarse = {
                leerTipos(vId, session); yaEscrito()
                if (notes != null) { avisar(); avisada = true }
            },
            customerGroupId = customerGroupId,
            esperarTurno = if (customerGroupId == null) null else suspend { turnoDe(session).lock(turno) },
        ).also {
            // hz:2eb4740a:D14: hasta aquí se decide lo que falta por enviar: ya lo aceptó el SERVIDOR, o quedó en la cola. Si lo rechazó, nada se movió.
            // Se decide ANTES de leer el disco: mientras se lee puede contestar el siguiente cambio de cliente, y ése es el que vale.
            if (customerGroupId != null && it.isSuccess && enEstaCuenta()) {
                val nuevo = decidido.copy(grupoId = customerGroupId.ifEmpty { null })
                otroGrupo = nuevo.grupoId != grupoDeLaCuenta
                seguirAlGrupo(nuevo)
                soltarTurno(session, turno)
                val hasta = leerGrupos(vId, session)?.maxOfOrNull { g -> g.seq } ?: 0L
                // Sin espacio no se decidió: su fila de la cola se queda sin tomar, para decidirlo al volver a abrir la mesa.
                if (hasta > decidido.hasta && grupoDeLaCuenta == nuevo.grupoId && enEstaCuenta()) seguirAlGrupo(decidido.copy(hasta = hasta))
            }
            // El SERVIDOR ya contestó, lo haya aceptado o no: se vuelve a leer cuánto se debe, como con cualquier cambio.
            if (soloElTipo && it.getOrNull()?.aplicado != com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR && viewModelScope.isActive && venueId == vId && tableSession.current()?.orderId == session.orderId) {
                marcarCambio(); loadCheck()
            }
            if (orderType != null || notes != null) leerTipos(vId, session)
            // Codex r1: el SERVIDOR no la aceptó y la cocina ya la leyó («SE QUITÓ LA NOTA»): sale otra hoja con la que vale.
            if (avisada && it.isFailure) avisar(rechazada = true)
        }
        viewModelScope.gesto {
            val resultado = try { mutarCuenta(vId, session, revisarSaldo = false, pasaConDinero = !cambianComensales) {
                // Mientras está por subir, el tipo no mueve lo que se debe: la cuenta leída sigue sirviendo para cobrar sin internet (Codex r7). «Pagar»
                // sí espera a que salga: `hayAlgoEnElAire`.
                if (soloElTipo) guardar() else mutar { guardar() }
            } } finally { yaEscrito(); soltarTurno(session, turno) }
            resultado.fold(
                onSuccess = { guardado ->
                    // hz:d8f737a3:D3: el aviso sale en cuanto el SERVIDOR contesta (antes de recargar el plano) y sólo en la cuenta que
                    // se cambió. Lo que se quitó lo dice el SERVIDOR (D1): nunca se adivina comparando lecturas. Lo encolado sin red no es
                    // un éxito todavía (Ola 8): aviso gris; su resultado llega con la cola.
                    if (tableSession.current()?.orderId == session.orderId) {
                        if (guardado.aplicado != com.avoqado.pos.tables.data.Aplicado.AHORA) {
                            showSinRed(if (otroGrupo && renglonesDeLaCuenta().isNotEmpty()) com.avoqado.pos.tables.domain.LO_ENVIADO_IGUAL_AL_SINCRONIZAR
                                else com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR)
                        } else {
                            showMessage(listOfNotNull(com.avoqado.pos.tables.domain.avisoDeDescuentosQuitados(guardado.descuentosQuitados),
                                com.avoqado.pos.tables.domain.avisoDeLoEnviadoIgual(guardado.seQuedoIgual)).joinToString("\n").ifEmpty { "Cuenta actualizada" })
                        }
                    } // si no, hz:dcc82294:D6: se dice al volver a esa cuenta, o en el plano
                    repository.refresh(vId)
                },
                onFailure = { e ->
                    showError(com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "No se pudo actualizar la cuenta"), causa = e)
                },
            )
        }
    }

    /**
     * Aplica un descuento de catálogo (ORDER) al cheque.
     *
     * D4 (hz:f34960c5:D4): uno que pide la aprobación de un gerente ([pideAprobacion]) necesita internet para todos: sin red no se
     * encola ni dice «Descuento aplicado». En línea, sin el permiso, el SERVIDOR contesta 403 `overridable` y el teclado del PIN se
     * abre solo; sólo un 2xx dice «Descuento aplicado».
     */
    /** f998c8: el switch y la lista de motivos del negocio (guardados con los ajustes: sirven sin red). */
    val motivosDeDescuento: com.avoqado.pos.pos.domain.MotivosDeDescuento
        get() = com.avoqado.pos.pos.domain.MotivosDeDescuento(secureStorage.discountReasonRequired, secureStorage.discountReasons)

    /**
     * hz:a3cf9914:D15: los renglones que se ven AHORA: lo que una cortesía dada sin internet puede regalar. También los de la ronda que
     * dice «Enviando…»: el mesero ya la mandó, y si se rinde entra a la cola con esas mismas llaves, antes que la cortesía.
     */
    fun renglonesALaVista(): List<String> = splittableItems.value.map { it.id } + rondaEnVuelo?.let { ronda ->
        com.avoqado.pos.tables.data.stampTableRoundLines(draftRounds[ronda].orEmpty(), ronda).mapNotNull { it.externalId }
    }.orEmpty()

    fun applyDiscount(discountId: String, pideAprobacion: Boolean = false, motivo: com.avoqado.pos.pos.domain.MotivoElegido? = null,
        /** Los que se veían al TOCAR: con «Pedir motivo», los de antes del diálogo. */
        loQueVe: List<String> = renglonesALaVista()) {
        // hz:9520ac8a:D2 (Codex r4 #1, cambio de planteamiento): mientras un cupón se valida, ningún otro descuento sale de esta cuenta:
        // así el cupón nunca se cruza con un cambio que empezó después de revisar la cola.
        if (_aplicandoCupon.value) { showError(CUPON_VALIDANDOSE); return }
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        bloqueoDeSaldo(vId, session)?.let { showBlockedReason(it); return }
        if (pideAprobacion && !connectivityMonitor.isConnected.value) {
            showSinRed(DESCUENTO_CON_APROBACION_SIN_RED_MESA)
            return
        }
        // D6 (hz:1d10e3f9:D6): sin «Aplicar descuentos» lo autoriza un gerente con su PIN (el SERVIDOR contesta 403 `overridable` y
        // el teclado sale solo), como el manual de la mesa: sin red, o en una cuenta abierta sin red, no hay PIN y no se encola.
        val conGerente = !pideAprobacion && !com.avoqado.pos.core.domain.RoleManager(secureStorage).canApplyDiscounts
        if (conGerente && (!connectivityMonitor.isConnected.value || session.isProvisional)) {
            showSinRed(DESCUENTO_MANUAL_CON_PIN_SIN_RED_MESA)
            return
        }
        val sinCola = pideAprobacion || conGerente
        // hz:39c8d06e:D2: un toque, un envío, y «Aplicando…» mientras el SERVIDOR contesta (colgado, tarda más de un minuto en rendirse).
        unSoloEnvio(discountId) {
            mutarCuenta(vId, session) { mutar { repository.applyOrderDiscount(vId, session.orderId, discountId, sinCola, motivo, loQueVe) }}.fold(
                onSuccess = { aplicado ->
                    avisarAplicado(aplicado, "Descuento aplicado")
                    viewModelScope.launch { repository.refresh(vId) } // el plano no detiene la hoja
                    // «Aplicando…» no se suelta hasta que su renglón ya diga que espera.
                    if (aplicado == com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR) tableSession.current()?.let { leerDescuentosEnLaCola(vId, it) }
                },
                onFailure = { e ->
                    if (pideAprobacion && repository.esFalloDeRed(e)) showSinRed(DESCUENTO_CON_APROBACION_SIN_RED_MESA)
                    else if (conGerente && repository.esFalloDeRed(e)) showSinRed(DESCUENTO_MANUAL_SIN_RESPUESTA)
                    else showError(com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "No se pudo aplicar el descuento"), causa = e)
                },
            )
        }
    }

    /**
     * hz:9520ac8a:D2: el cupón que dio la clienta, por su código (el descuento con cupón ya no sale en la lista). Sólo en línea, como
     * «Cupones» de Cobrar: sin red, o en una cuenta abierta sin red (todavía no existe en el SERVIDOR), lo dice antes de tocar la red y no
     * se encola. Los rechazos (vencido, compra mínima, ya está en la cuenta, la cuenta tiene un abono…) los escribe el SERVIDOR en español.
     * `mutar` relee la cuenta al final en todos los casos: si se perdió la respuesta, el cupón que sí entró se ve.
     */
    fun applyCoupon(codigo: String) {
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        val limpio = codigo.trim()
        if (limpio.isEmpty()) { showError("Escribe el código del cupón"); return }
        // Codex r2 #5: ni con otro cupón validándose: el segundo se mediría contra una cuenta que ya no es.
        if (_aplicandoCupon.value) { showError(CUPON_CON_CAMBIOS_POR_SUBIR); return }
        _aplicandoCupon.value = true
        viewModelScope.gesto {
            try {
                if (!cuentaSinPendientes(vId, session, AvisosDePendientes(com.avoqado.pos.pos.data.CUPON_SIN_RED_AL_VALIDAR,
                        CUPON_CON_CAMBIOS_POR_SUBIR, CUPON_CON_COBRO_ABIERTO, CUPON_CON_EFECTIVO_POR_REVISAR))) return@gesto
                val resultado = mutarCuenta(vId, session, pasaConCupon = true, pasaConDinero = true) {
                    mutar { repository.applyOrderCoupon(vId, session.orderId, limpio) }
                }
                // Codex r7 #2: el freno se suelta en cuanto contesta el SERVIDOR (la cuenta ya se releyó en `mutar`); el refresco del
                // plano de abajo ya no detiene «Pagar» si tarda.
                _aplicandoCupon.value = false
                resultado.fold(
                    onSuccess = { showMessage("Cupón aplicado"); repository.refresh(vId) },
                    onFailure = { e ->
                        if (repository.esFalloDeRed(e)) showSinRed(com.avoqado.pos.pos.data.CUPON_SIN_RED_AL_VALIDAR)
                        else showError(com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "No se pudo aplicar el cupón"))
                    },
                )
            } finally {
                _aplicandoCupon.value = false
            }
        }
    }

    /** Los avisos de [cuentaSinPendientes], con las palabras de quien pregunta. [sinRed] sale en gris: esperar la red no es un fallo. */
    private class AvisosDePendientes(val sinRed: String, val porSubir: String, val conCobro: String, val porRevisar: String)

    /**
     * ¿Se puede mandar algo directo al SERVIDOR sin adelantarse a nada de esta cuenta? Lo preguntan el cupón y, con el PIN de un gerente, la
     * cortesía y el cobro por servicio ([conPermisoOPin]). `false` = no, y ya lo dijo con [avisos].
     */
    private suspend fun cuentaSinPendientes(vId: String, session: TableSession.Active, avisos: AvisosDePendientes): Boolean {
        bloqueoDeSaldo(vId, session)?.let { showBlockedReason(it); return false }
        if (!connectivityMonitor.isConnected.value || session.isProvisional) { showSinRed(avisos.sinRed); return false }
        // Codex r2 #1: ni con otro cambio de la cuenta en camino (un descuento que todavía no llega ni a la cola).
        if (hayMutacionEnVuelo) { showError(avisos.porSubir); return false }
        // Codex r6 #2: ni con el cobro de esta cuenta preparándose o abierto (su importe ya está fijado).
        if (preparandoCobro > 0 || cobroDeLaMesa.abierto) { showError(avisos.conCobro); return false }
        // Codex r1 #3: va directo al SERVIDOR; si este aparato todavía tiene cambios o cobros de esta cuenta por subir (una ronda, un
        // descuento, un efectivo), se adelantaría a ellos y se mediría contra una cuenta que ya no es. Espera a que suban.
        // Codex r2 #2: una fila ya RECHAZADA no va a subir ni cambia la cuenta: no lo frena (la cuarentena se atiende aparte).
        // Codex r3 #2: salvo un EFECTIVO (rechazado o por revisar): ese dinero ya se recibió y no se le cambia la cuenta encima.
        val filas = try {
            syncOutbox.filasSinResolverDeLaOrden(vId, idsEnLaCola(session))
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        // Codex r4 #3: un efectivo rechazado o por revisar no se arregla esperando: lo resuelve un gerente.
        val efectivoPorRevisar = filas?.any {
            it.tipo == SyncIntentTypes.PAY_CASH && (it.estado == SyncIntentEntity.STATUS_REJECTED || it.requiereRevision)
        } == true
        val porSubir = filas == null || filas.any { it.estado != SyncIntentEntity.STATUS_REJECTED || it.tipo == SyncIntentTypes.PAY_CASH || it.requiereRevision }
        // Codex r3 #3: las lecturas de arriba suspenden; si mientras tanto salió otro cambio de la cuenta, se vuelve a revisar
        // justo antes de enviar (de aquí a `mutar` no hay otra suspensión).
        val cobros = cobrosEnColaDeCobros(session)?.first
        if (efectivoPorRevisar || cobros == EfectivoDelPedido.POR_REVISAR) { showError(avisos.porRevisar); return false }
        val cobrosPorSubir = cobros != EfectivoDelPedido.NINGUNO
        if (porSubir || cobrosPorSubir || hayMutacionEnVuelo) { showError(avisos.porSubir); return false }
        return true
    }

    /** Codex r2 #5: mientras el cupón se valida, «Descuentos» dice «Validando cupón…» y no deja mandar otro. */
    private val _aplicandoCupon = MutableStateFlow(false)
    val aplicandoCupon: StateFlow<Boolean> = _aplicandoCupon.asStateFlow()

    /**
     * Encargo 7133e3 (hz:0555ee15:D2): «Descuento manual» (% o fijo) de la cuenta de MESAS, con los candados de MOSTRADOR:
     * `discounts:apply` (sin él, el PIN de un gerente), el motivo si el negocio lo pide (lo elige la pantalla antes), y el tope contra
     * lo que la cuenta debe (lo aplica el SERVIDOR). Dejar la cuenta en $0 es una cortesía y pide su permiso (como la TPV).
     *
     * Sin red: quien no necesita PIN lo da y queda en la cola (sube solo, con la misma llave); quien lo necesita ve que hace falta
     * internet y no se encola.
     */
    fun applyManualDiscount(type: String, value: Double, name: String, motivo: com.avoqado.pos.pos.domain.MotivoElegido? = null) {
        // hz:9520ac8a:D2 (Codex r4 #1, cambio de planteamiento): mientras un cupón se valida, ningún otro descuento sale de esta cuenta:
        // así el cupón nunca se cruza con un cambio que empezó después de revisar la cola.
        if (_aplicandoCupon.value) { showError(CUPON_VALIDANDOSE); return }
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        bloqueoDeSaldo(vId, session)?.let { showBlockedReason(it); return }
        if (type != "PERCENTAGE" && type != "FIXED_AMOUNT") return
        if (!value.isFinite()) { showError("El descuento debe ser mayor a cero"); return }
        // Codex r3 #4: lo TECLEADO no pasa de 100 (100.004 % no se redondea a 100 %).
        if (type == "PERCENTAGE" && value > 100) { showError("El porcentaje no puede ser mayor a 100"); return }
        val valor = valorDelManual(value)
        if (valor <= 0) { showError("El descuento debe ser mayor a cero"); return }
        // Rediseño tras Codex r4 (la misma familia en r2, r3 y r4): la caja ya NO calcula si el manual deja la cuenta en $0. Eso lo decide
        // el SERVIDOR con su importe y bajo su candado: en línea, sin permiso de cortesía contesta 403 y el `ForbiddenInterceptor` pide el
        // PIN; sin red, un regalo sin permiso queda «por revisar» al subir (igual que una cortesía del catálogo dada sin red, D1).
        val sinPin = com.avoqado.pos.core.domain.RoleManager(secureStorage).canApplyDiscounts
        if (!sinPin && (!connectivityMonitor.isConnected.value || session.isProvisional)) {
            showSinRed(DESCUENTO_MANUAL_CON_PIN_SIN_RED_MESA)
            return
        }
        val nombre = name.trim()
        // Rediseño tras Codex r5 (la familia de r2–r5 era la memoria de llaves ENTRE toques): una llave NUEVA por toque, compartida
        // sólo entre su POST y su copia en la cola. Si el POST llegó y se perdió la respuesta, la cola sube la misma llave y el SERVIDOR
        // no lo duplica (D21). Dos toques son dos descuentos, como en MOSTRADOR; un «no supimos» relee la cuenta para que se vea si llegó.
        val llave = java.util.UUID.randomUUID().toString()
        viewModelScope.gesto {
            mutarCuenta(vId, session) {
                mutar {
                    repository.applyManualOrderDiscount(
                        vId,
                        session.orderId,
                        com.avoqado.pos.tables.data.DescuentoManualDeMesa(type, valor, nombre, llave),
                        motivo,
                        encolarSinRed = sinPin,
                        provisional = session.isProvisional,
                    )
                }
            }.fold(
                onSuccess = { desenlace ->
                    if (desenlace == com.avoqado.pos.tables.data.DesenlaceDelManual.GUARDADO_SIN_RED) showSinRed(DESCUENTO_MANUAL_GUARDADO_SIN_RED)
                    else showMessage("Descuento aplicado")
                    repository.refresh(vId)
                },
                onFailure = { e ->
                    // Con PIN no se encola: si fue la red, no se sabe si llegó. `mutar` ya relee la cuenta: si llegó, se ve en «Aplicados».
                    if (repository.esFalloDeRed(e)) showSinRed(DESCUENTO_MANUAL_SIN_RESPUESTA)
                    else showError(com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "No se pudo aplicar el descuento"), hint = e.dineroSinSubir)
                },
            )
        }
    }

    /** «Quitar» un descuento de la cuenta se ve con el permiso o con «PIN de gerente» (el 403 abre su teclado); si no, se esconde (14-dic). */
    internal fun seVeQuitarDescuento(): Boolean = com.avoqado.pos.core.domain.RoleManager(secureStorage).run {
        visibilityOf(canRemoveOrderDiscounts, pin.prendido()) != com.avoqado.pos.core.domain.ActionVisibility.HIDDEN
    }

    /** Quita un descuento aplicado del cheque. */
    fun removeDiscount(orderDiscountId: String) {
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        bloqueoDeSaldo(vId, session)?.let { showBlockedReason(it); return }
        if (!requireOnline("quitar un descuento aplicado")) return
        if (orderDiscountId in _botonesQuitados.value) return
        unSoloEnvio(orderDiscountId) {
            // Con un abono el SERVIDOR lo deja quitar, pero ya cobrada completa aquí quedaba un resto que el cliente no debe (hz:14c40593:D14).
            mutarCuenta(vId, session) { mutar { repository.removeOrderDiscount(vId, session.orderId, orderDiscountId)  }}.fold(
                onSuccess = {
                    _botonesQuitados.value += orderDiscountId
                    showMessage("Descuento quitado")
                    viewModelScope.launch { repository.refresh(vId) } // el plano no detiene la hoja
                },
                onFailure = { e -> showError(com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "No se pudo quitar el descuento"), hint = e.dineroSinSubir) },
            )
        }
    }

    /** "Dividir la cuenta": same PAYING hand-off as Pagar, but the register
     *  auto-opens the split sheet on arrival. */
    /**
     * 🔴 DINERO (hz:08ce1314:D1). Dividir con pagos preparados cobraba a una persona y dejaba su preparado listo para cobrarse otra vez;
     * retirarlo borraba el de otra que quizá ya pagó en otra terminal. No conviven: el mesero los registra o los quita primero.
     */
    internal fun puedeDividirEnPartes(): Boolean {
        val vId = venueId ?: return true
        val orden = tableSession.current()?.orderId ?: return true
        val preparados = hayPagosPreparados(vId, orden)
        if (preparados) showBlockedReason(MESA_CON_PAGOS_PREPARADOS)
        return !preparados
    }

    private fun hayPagosPreparados(vId: String, orden: String): Boolean =
        runCatching { secureStorage.leerPreparacionDeMesa(vId, orden)?.pagos?.isNotEmpty() == true }.getOrDefault(false)

    suspend fun preparePagar(openSplit: Boolean): Boolean {
        val ok = preparePagar()
        if (ok && openSplit) {
            tableSession.cambiar { it.copy(openSplitOnArrival = true) }
        }
        return ok
    }

    // MARK: - Menús por horario

    private val _menus = MutableStateFlow<List<com.avoqado.pos.tables.data.VenueMenu>>(emptyList())
    val menus: StateFlow<List<com.avoqado.pos.tables.data.VenueMenu>> = _menus.asStateFlow()

    /** Menú elegido para la cuadrícula. Null = catálogo completo. */
    private val _selectedMenuId = MutableStateFlow<String?>(null)
    val selectedMenuId: StateFlow<String?> = _selectedMenuId.asStateFlow()

    /** «Todo ▸» o «Todos los productos»: la mesa ve todo el catálogo. Vive en la mesa; no se persiste. */
    private val _verTodo = MutableStateFlow(false)
    val verTodo: StateFlow<Boolean> = _verTodo.asStateFlow()

    /** «Todo ▸» de la cuadrícula: suelta también el menú elegido (si no, con un menú de las mismas categorías no pasaría nada). */
    fun verTodoElCatalogo() {
        _verTodo.value = true
        _selectedMenuId.value = null
    }

    /** Carga los menús y preselecciona el que aplica AHORA (lo decide el server con la zona horaria del venue, no la del
     *  dispositivo). [visibleMenuIds] = filtro del aparato; el modelo no lee los ajustes, la pantalla se lo pasa. */
    fun loadMenus(visibleMenuIds: List<String>? = null, enFondo: Boolean = false) {
        val vId = venueId ?: return
        viewModelScope.launch {
            repository.getMenus(vId, enFondo).onSuccess { payload ->
                _menus.value = payload.menus
                val propios = com.avoqado.pos.pos.presentation.product.MenuDelAparato.menusDelAparato(payload.menus, visibleMenuIds)
                // Un menú elegido que ya no viene (apagado, borrado, ya no es del aparato) se suelta.
                if (_selectedMenuId.value != null && propios.none { it.id == _selectedMenuId.value }) _selectedMenuId.value = null
                // Sin elección y sin «ver todo»: preselecciona el que aplica ahora (sólo si tiene horario propio).
                if (_selectedMenuId.value == null && !_verTodo.value) {
                    _selectedMenuId.value = com.avoqado.pos.pos.presentation.product.MenuDelAparato
                        .menuPreseleccionado(payload.menus, payload.activeMenuId, visibleMenuIds)
                }
            }
        }
    }

    fun selectMenu(menuId: String?) {
        _selectedMenuId.value = menuId
        _verTodo.value = menuId == null
        showMessage(menuId?.let { id ->
            _menus.value.firstOrNull { it.id == id }?.let { "Menú: ${it.name}" }
        } ?: "Catálogo completo")
    }

    // MARK: - Cobros por servicio

    private val _serviceCharges = MutableStateFlow<List<com.avoqado.pos.tables.data.ServiceChargeOption>>(emptyList())
    val serviceCharges: StateFlow<List<com.avoqado.pos.tables.data.ServiceChargeOption>> = _serviceCharges.asStateFlow()

    /** hz:28d26371:D2: ¿ya se sabe qué cobros hay? null = se está leyendo; false = no se pudo y aquí no hay lista guardada. */
    private val _cobrosLeidos = MutableStateFlow<Boolean?>(null)
    val cobrosLeidos: StateFlow<Boolean?> = _cobrosLeidos.asStateFlow()

    /** [enFondo]: al abrir la mesa, para que la lista ya esté en el aparato si luego se cae la red. */
    fun loadServiceCharges(enFondo: Boolean = false): Job? {
        val vId = venueId ?: return null
        return viewModelScope.launch {
            // Primero la guardada: con el SERVIDOR colgado, la ventana decía «No hay más cobros» hasta que vencía la espera.
            if (_serviceCharges.value.isEmpty()) {
                _cobrosLeidos.value = null
                repository.cobrosGuardados(vId)?.takeIf { it.isNotEmpty() }?.let { _serviceCharges.value = it }
            }
            repository.getServiceCharges(vId, enFondo).onSuccess { _serviceCharges.value = it; _cobrosLeidos.value = true }
                .onFailure { _cobrosLeidos.value = _serviceCharges.value.isNotEmpty() }
        }
    }

    /** hz:28d26371:D2: los que se pusieron sin internet y todavía no suben: la cuenta ya los suma, y no se ofrecen otra vez. */
    internal val cobrosPorSincronizar: List<com.avoqado.pos.tables.data.ServiceChargeOption> get() =
        loLeidoDeLasColas?.enCamino.orEmpty().filter { it.tipo == SyncIntentTypes.APPLY_SERVICE_CHARGE }.mapNotNull { it.cobro }.distinctBy { it.id }

    /** hz:26a49023:D2 y D5: el botón de una hoja (cargo que se pone o se quita, descuento que se quita) que sigue en camino; mientras, no sale otro. */
    private val _botonEnCurso = MutableStateFlow<String?>(null)
    val botonEnCurso: StateFlow<String?> = _botonEnCurso.asStateFlow()

    /** Los que el SERVIDOR ya confirmó quitados: si la cuenta no se pudo releer, su fila vieja (cargo o descuento) no ofrece «Quitar» otra vez. */
    private val _botonesQuitados get() = tableSession.botonesQuitados
    val botonesQuitados: StateFlow<Set<String>> get() = tableSession.botonesQuitados

    /**
     * Con la red lenta, dos toques mandaban dos veces. Se suelta cuando la cuenta ya se releyó: antes, la hoja todavía enseña la fila
     * como estaba y un toque más lo volvería a mandar.
     */
    private fun unSoloEnvio(botonId: String, cambio: suspend () -> Unit) {
        if (_botonEnCurso.value != null) return
        _botonEnCurso.value = botonId
        viewModelScope.gesto {
            try {
                cambio()
                esperarLaRelectura()
            } finally {
                _botonEnCurso.value = null
            }
        }
    }

    private suspend fun esperarLaRelectura() {
        kotlinx.coroutines.yield() // deja arrancar la relectura que pidió `mutar`
        _isLoadingCheck.first { !it }
    }

    /** Aplica un cobro por servicio: SUMA al total del cheque. */
    fun applyServiceCharge(serviceChargeId: String) {
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        bloqueoDeSaldo(vId, session)?.let { showBlockedReason(it); return }
        // hz:28d26371:D2: en una mesa abierta sin internet nadie más lo revisa antes de cobrarlo; el SERVIDOR lo rechazaría ya pagado.
        if (session.isProvisional && !pin.prendido() && !com.avoqado.pos.core.domain.RoleManager(secureStorage).canApplyServiceCharge) {
            showError("No tienes permiso para aplicar cobros por servicio.")
            return
        }
        val marca = "$serviceChargeId:${session.orderId}" // con su cuenta, como la cortesía
        if (_botonEnCurso.value.let { it != null && it != marca }) { showBlockedReason(CUENTA_SE_ACTUALIZA); return }
        val visto = _serviceCharges.value.firstOrNull { it.id == serviceChargeId }
        unSoloEnvio(marca) {
            conPermisoOPin(vId, session, "orders:update", com.avoqado.pos.core.domain.RoleManager(secureStorage).canApplyServiceCharge,
                hecho = "Cobro por servicio aplicado", siNo = "No se pudo aplicar el cobro",
                pedido = { cuenta -> _serviceCharges.value.firstOrNull { it.id == serviceChargeId }?.let { cargo ->
                    val centavos = cargo.importeSobre(cuenta)
                    PedidoConPin(LlavesDeMesa.cargo(cuenta.id, serviceChargeId, centavos), TextosDeMesaConPin.ponerCargo(cargo, centavos)) { token, sello ->
                        mutarCuenta(vId, session, pasaConDinero = true) { mutar { repository.cargoEnLinea(vId, cuenta.id, serviceChargeId, centavos, token, sello) } }
                    }
                } },
            ) {
                mutarCuenta(vId, session) { mutar { repository.applyServiceCharge(vId, session.orderId, serviceChargeId, visto) }}.fold(
                    onSuccess = { aplicado ->
                        avisarAplicado(aplicado, "Cobro por servicio aplicado")
                        viewModelScope.launch { repository.refresh(vId) } // el plano no detiene la hoja
                    },
                    onFailure = { e -> showError(com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "No se pudo aplicar el cobro"), causa = e) },
                )
            }
        }
    }

    fun removeServiceCharge(orderServiceChargeId: String) {
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        bloqueoDeSaldo(vId, session)?.let { showBlockedReason(it); return }
        if (!requireOnline("quitar un cargo aplicado")) return
        if (orderServiceChargeId in _botonesQuitados.value) return
        unSoloEnvio(orderServiceChargeId) {
            mutarCuenta(vId, session) { mutar { repository.removeServiceCharge(vId, session.orderId, orderServiceChargeId)  }}.fold(
                onSuccess = {
                    _botonesQuitados.value += orderServiceChargeId
                    showMessage("Cobro por servicio quitado")
                    viewModelScope.launch { repository.refresh(vId) }
                },
                onFailure = { e -> showError(com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "No se pudo quitar el cobro"), hint = e.dineroSinSubir) },
            )
        }
    }

    /**
     * hz:28d26371:D2: quita uno que sigue «Por sincronizar», si no ha salido de aquí ([SyncOutbox.quitarCargoSinMandar]). El permiso se mira
     * en el aparato porque el SERVIDOR nunca se entera.
     */
    fun quitarCobroPorSincronizar(serviceChargeId: String) {
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        if (!com.avoqado.pos.core.domain.RoleManager(secureStorage).canApplyServiceCharge) {
            showError("No tienes permiso para quitar cobros por servicio.")
            return
        }
        unSoloEnvio("$QUITAR_POR_SINCRONIZAR$serviceChargeId:${session.orderId}") {
            mutarCuenta(vId, session) { mutar { runCatching {
                val suyas = syncOutbox.filasSinResolverDeLaOrden(vId, session.idsDeLaOrden)
                    .filter { it.tipo == SyncIntentTypes.APPLY_SERVICE_CHARGE && it.cobro?.id == serviceChargeId }
                tableSession.current()?.isProvisional == true && suyas.isNotEmpty() && suyas.all { syncOutbox.quitarCargoSinMandar(vId, it.id) }
            } } }.fold(
                // Los dos salen encima de la ventana de cobros; el aviso fijo de la cuenta queda detrás.
                onSuccess = { quitado ->
                    if (quitado) showMessage("Cobro por servicio quitado") else showSinRed("Se está sincronizando: quítalo cuando vuelva la conexión.")
                },
                onFailure = { e -> showError("No se pudo quitar el cobro", causa = e) },
            )
        }
    }

    // MARK: - Recompensas (lealtad)

    private val _lectura = MutableStateFlow<com.avoqado.pos.tables.data.LealtadLeida?>(null)

    /**
     * La lectura del saldo que vale AHORA: la de la cuenta que se ve (orden, clienta y versión) y sólo con esa cuenta al día. Mientras
     * la cuenta se recarga (una mutación, un acuse, tocar «Recompensas») o si no se pudo leer, no se ofrece nada (Codex android r6 #2).
     */
    private val lecturaVigente: StateFlow<com.avoqado.pos.tables.data.LealtadLeida?> =
        combine(_lectura, _check, _chequeAlDia) { leida, cuenta, alDia -> if (alDia) leida.paraLaCuenta(cuenta) else null }
            .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, null)

    /** El saldo que se puede ofrecer (ver [lecturaVigente]). */
    val loyalty: StateFlow<com.avoqado.pos.tables.data.CustomerLoyalty?> =
        lecturaVigente.map { it?.lealtad }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, null)

    /** Por qué falló ESA lectura (null = no falló o todavía no hay). Decide el motivo del botón gris: sin red no es «agrega el cliente». */
    val loyaltyFallo: StateFlow<com.avoqado.pos.core.data.network.FalloDeLectura?> =
        lecturaVigente.map { it?.fallo }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, null)

    /**
     * Al tocar «Recompensas» y al volver la red (el WiFi, o sólo el servidor): el saldo pudo gastarse y la clienta de la cuenta pudo
     * cambiar en otra caja. Se olvida el saldo (y cualquier lectura pendiente) y se relee la cuenta primero; al llegar al día, `loadCheck`
     * relee el saldo de la clienta que tiene ahora. El diálogo sólo pinta esa lectura fresca (Codex android r3 #2, r4 #1, r5 #1, r6 #1).
     * Una cuenta abierta sin red en este aparato (provisional) todavía no existe en el servidor: no tiene saldo que leer.
     */
    fun releerRecompensas() {
        // Una lectura que pide la persona vuelve a permitir la relectura por «máximo $0»: la clienta pudo cambiar otra vez con la misma
        // versión de la cuenta («Detalles» no la sube) (Codex android r8 #2).
        releidaPorMaximoCero = null
        releer()
    }

    private fun releer() {
        val session = tableSession.current() ?: return
        olvidarLealtad()
        if (!session.isProvisional) loadCheck()
    }

    private fun olvidarLealtad() {
        lecturaDeLealtad++
        _lectura.value = null
    }

    /** La cuenta (orden, clienta, versión) que ya se volvió a leer por un «máximo $0» que la contradecía: una sola vez por cuenta. */
    private var releidaPorMaximoCero: Triple<String, String, Int?>? = null

    /** La lectura del saldo más nueva: una respuesta vieja (la que se colgó sin red) no pisa a la que llegó después. */
    private var lecturaDeLealtad = 0

    /** Carga el saldo del cliente adjunto al cheque (null si no hay cliente). */
    fun loadLoyalty() {
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        val cuenta = _check.value
        val customerId = cuenta?.customerId
        val lectura = ++lecturaDeLealtad
        // Mientras llega la lectura nueva no se ofrece la vieja, ni su fallo: cada lectura es la única que vale (Codex android r6 #4,
        // r7 #3). La pantalla dice «Leyendo los puntos del cliente…».
        _lectura.value = null
        if (cuenta == null || customerId.isNullOrBlank()) return
        val llave = Triple(session.orderId, customerId, cuenta.version)
        viewModelScope.launch {
            val leido = repository.getCustomerLoyalty(vId, customerId, session.orderId)
            if (lectura != lecturaDeLealtad) return@launch
            leido.fold(
                onSuccess = {
                    // Sólo si la respuesta es de la cuenta y la clienta que se ven: una respuesta de otra cuenta nunca relee esta
                    // (Codex android r7 #6; `loadCheck` además sube `lecturaDeLealtad` al empezar).
                    val esDeLaQueSeVe = tableSession.current()?.orderId == session.orderId && _check.value?.customerId == customerId
                    if (esDeLaQueSeVe && com.avoqado.pos.tables.data.maximoCeroContradiceLaCuenta(it, cuenta) && releidaPorMaximoCero != llave) {
                        releidaPorMaximoCero = llave
                        releer()
                        return@launch
                    }
                    // Etiquetado con la cuenta que se pidió: si para entonces se ve otra, no se ofrece (Codex android r4 #1).
                    _lectura.value = com.avoqado.pos.tables.data.LealtadLeida(session.orderId, customerId, cuenta.version, it)
                },
                onFailure = {
                    _lectura.value = com.avoqado.pos.tables.data.LealtadLeida(
                        session.orderId, customerId, cuenta.version, null, com.avoqado.pos.core.data.network.FalloDeLectura.de(it),
                    )
                },
            )
        }
    }

    /** El diálogo de Recompensas (vive aquí: un 409 lo reabre aunque la pantalla se recree). */
    private val _recompensasAbiertas = MutableStateFlow(false)
    val recompensasAbiertas: StateFlow<Boolean> = _recompensasAbiertas.asStateFlow()

    /** Tocar «Recompensas»: abre el diálogo, que sólo pinta la lectura fresca de cuenta → saldo (Codex android r6 #1). */
    fun abrirRecompensas() {
        _avisoDelCanje.value = null
        _recompensasAbiertas.value = true
        releerRecompensas()
    }

    fun cerrarRecompensas() {
        _recompensasAbiertas.value = false
        if (_avisoDelCanje.value == null) return
        _avisoDelCanje.value = null
        lectorDeLaVentana.seLeyo()
        decirLoPendiente()
    }

    /**
     * Canjea puntos como descuento del cheque. El server quema los puntos y
     * aplica el descuento en UNA transacción; quitar ese descuento después
     * devuelve los puntos solo.
     *
     * Candado de la oferta (D18, 12-nov): manda [montoMostrado], lo que dice el diálogo, y el SERVIDOR sólo canjea exactamente eso. Con
     * un 409 `LOYALTY_OFFER_CHANGED` no canjea solo: la recarga que hace `mutar` al terminar relee cuenta → saldo y el diálogo se reabre
     * con la oferta nueva y «La cuenta cambió». El «aplicada» dice lo que aplicó el SERVIDOR, nunca lo pedido.
     */
    fun redeemPoints(points: Int, montoMostrado: Double) {
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        bloqueoDeSaldo(vId, session)?.let { showBlockedReason(it); return }
        if (!requireOnline("canjear puntos")) return
        val customerId = _check.value?.customerId ?: return
        // Sin la lectura de ESTA cuenta (acaba de cambiar en otro aparato) no hay oferta: la ventana ya dice «Leyendo los puntos del cliente…». La
        // versión es lo que impide canjear dos veces sobre la misma cuenta: sin ella no se manda.
        val version = _lectura.value.paraLaCuenta(_check.value)?.version ?: return
        cerrarRecompensas()
        viewModelScope.gesto {
            mutarCuenta(vId, session) { mutar { repository.redeemLoyaltyPointsDeLaMesa(vId, session.orderId, customerId, points, montoMostrado, version) } }.fold(
                onSuccess = { aplicado ->
                    // `showMessage`, no `_actionMessage`: un rechazo anterior dejaba el éxito pintado como error (Codex android r8 #3).
                    showMessage(
                        "Recompensa aplicada — ${aplicado.pointsRedeemed} puntos por " +
                            com.avoqado.pos.core.util.formatMoney(aplicado.discountAmount),
                    )
                    // El saldo nuevo lo relee la recarga de la cuenta que hace `mutar` al terminar (con la versión nueva).
                    repository.refresh(vId)
                },
                onFailure = { e ->
                    if (e is com.avoqado.pos.tables.data.CanjeRechazado && e.ofertaCambio) {
                        if (lector.diceAlgo) borrarMensaje() // la ventana lo va a tapar: se dice al cerrarla
                        _avisoDelCanje.value = "La cuenta cambió: revisa los puntos."
                        _recompensasAbiertas.value = true
                        lectorDeLaVentana.seDice(lectorDeLaVentana.mios()) // si la mesa se está cerrando y no se alcanza a leer, lo dice el plano
                    } else {
                        showError(com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "No se pudo canjear los puntos"), hint = e.dineroSinSubir)
                    }
                },
            )
        }
    }

    // MARK: - nac50984 (encargo 0199df): la ronda tardía que el SERVIDOR puso en una cuenta aparte

    /**
     * El ACK de `ADD_ITEMS` de `aplicarRondaTardia` (SERVIDOR #471) trae `orderId` = la cuenta pedida (ya cobrada) y `cuentaAparte` = donde
     * SÍ quedó la ronda. Antes la pantalla releía la cuenta cobrada, nunca encontraba esos renglones y la ronda se quedaba «por
     * sincronizar» hasta salir y volver a entrar. Ahora la ronda sale de «por sincronizar» (el SERVIDOR la confirmó; la cola ya la sacó
     * del borrador en disco) y se dice dónde quedó. La pantalla NO cambia de cuenta sola (Codex r1 #1b y r2 #1-#2: con otra ronda todavía
     * en la cola, o con la cuenta movida a otra mesa, el cambio automático dejaba cobrar una cuenta incompleta o abrirla bajo otra mesa):
     * la cuenta aparte se abre desde el plano, como hoy al volver a entrar.
     */
    /**
     * Codex r3 #2 y r4 #2: rondas (llave → folio, "" si no vino) que el SERVIDOR ya confirmó en una cuenta aparte. Si «Enviar» termina
     * después, no se vuelven a pintar y su aviso es éste, no «se sincronizará sola».
     */
    private val rondasEnCuentaAparte = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * Lo que el SERVIDOR cobró distinto de lo que mostró la tableta: se dice, y pasa al borrador —de donde sale el saldo con que se cobra
     * sin internet— y a la cuenta que se ve. Primero el disco: si no deja, las dos se quedan como estaban hasta releer la cuenta, y nunca se
     * ve un precio y se cobra otro.
     */
    private fun aplicarPreciosCobrados(roundKey: String, cambios: List<CambioDePrecio>) {
        if (cambios.isEmpty()) return
        _avisoDePrecio.value = listOfNotNull(_avisoDePrecio.value, avisoDeCambioDePrecio(cambios)).joinToString("\n")
        draftRounds[roundKey]?.let { ronda ->
            val sellada = com.avoqado.pos.tables.data.stampTableRoundLines(ronda, roundKey)
            val corregidas = draftRounds + (roundKey to com.avoqado.pos.tables.data.conPreciosCobrados(sellada, cambios))
            try { persistDraft(rounds = corregidas) } catch (_: Exception) { return }
            draftRounds = corregidas
        }
        _queued.value = com.avoqado.pos.tables.data.conPreciosCobrados(_queued.value, cambios)
    }

    private fun cambiosDePrecioDelAcuse(result: kotlinx.serialization.json.JsonObject): List<CambioDePrecio> = runCatching {
        wireJson.decodeFromJsonElement(kotlinx.serialization.builtins.ListSerializer(CambioDePrecio.serializer()), result.getValue("priceChanges"))
    }.getOrDefault(emptyList())

    private fun cuentaAparteDelAcuse(llave: String, result: kotlinx.serialization.json.JsonObject, session: TableSession.Active) {
        val aparte = result["cuentaAparte"] as? kotlinx.serialization.json.JsonObject ?: return
        val id = (aparte["orderId"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() } ?: return
        if (id in session.idsDeLaOrden) return
        // Es una ronda de ESTE aparato (su cola) sobre ESTA cuenta (lo revisa quien llama). Codex r4 #2: no se exige verla en el borrador
        // ni pintada: el ACK de apertura pudo releer el borrador ya sin ella, y «Enviar» puede no haberla pintado todavía.
        val folio = (aparte["orderNumber"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        rondasEnCuentaAparte[llave] = folio
        if (llave in draftRounds) finishDraftRound(llave)
        _queued.value = _queued.value.filterNot { it.externalId?.startsWith("sync:$llave:") == true }
        showMessage(textoDeCuentaAparte(folio))
    }

    /**
     * Multi-cheque: cambia la sesión a OTRA cuenta abierta de la MISMA mesa sin
     * salir de la pantalla. Devuelve la sesión nueva para que la pantalla
     * actualice su snapshot (colectar la sesión causaba double-pop).
     */
    fun switchToCheck(check: com.avoqado.pos.tables.data.OpenCheckSummary): TableSession.Active? {
        if (tableSession.contextoActual() != contextoDeSesion || venueId != venueDeSesion) return null
        // 🔴 DINERO (hz:f240839f:D18): mientras se cobra, la cuenta es ésa; cambiarla cobraba la otra o dejaba el cobro esperando.
        if (hayMutacionEnVuelo || seEstaCobrando) { showBlockedReason(CUENTA_SE_ACTUALIZA); return null }
        val scopedVenue = venueId ?: return null
        val current = tableSession.current() ?: return null
        val mismaCuenta = current.orderId == check.id
        val candidate = current.copy(
            orderId = check.id,
            orderNumber = check.orderNumber,
            version = check.version,
            totalCents = round(check.total * 100).toInt(),
            // Nunca arrastrar PAYING al otro cheque: cobrar es por-cuenta.
            mode = TableSession.Mode.ORDERING,
            isProvisional = check.isProvisional,
            localOrderId = if (mismaCuenta) current.localOrderId else null,
            valorRondasSinRedCents = if (mismaCuenta) current.valorRondasSinRedCents else 0,
            openSplitOnArrival = mismaCuenta && current.openSplitOnArrival,
            saldoSinRedConocido = mismaCuenta && current.saldoSinRedConocido,
            requiereLecturaServidor = mismaCuenta && current.requiereLecturaServidor,
            // D4 (ronda 2 de Codex): el mesero es de CADA cuenta; el de la anterior nunca pasa a la otra.
            meseroNombre = if (mismaCuenta) current.meseroNombre else check.waiterName?.takeIf { it.isNotBlank() },
            // Cuenta con nombre: cada cuenta de la ficha trae el suyo.
            nombreDeCuenta = if (mismaCuenta) current.nombreDeCuenta else check.name,
        )
        if (!mismaCuenta && !tableSession.estacionar(scopedVenue, current)) return null
        val next = if (mismaCuenta) candidate.takeIf {
            tableSession.startIfCurrent(it, current, scopedVenue, contextoDeSesion, tableSession.entradasActuales())
        } ?: return null else tableSession.abrirDesdePiso(scopedVenue, candidate) ?: return null
        cambioDeCuenta.value = null // uno anterior que la pantalla no ha recogido la regresaría a esa cuenta (hz:f240839f:D18)
        clearPending()
        _porPesar.value = emptyList()
        // Los productos de la otra cuenta no se quedan en pantalla mientras carga ésta: «¡MARCHAR!» los mandaba con el folio de ésta.
        if (!mismaCuenta) {
            ponerCheque(null)
            olvidarCobroAutorizado()
        }
        borrarMensaje()
        _avisoDePrecio.value = null
        invalidateBlockedNotice()
        loadCheck()
        decirLoPendiente()
        return next
    }

    /**
     * Las cuentas que ofrece «Fusionar cuentas»: todas las abiertas del plano menos ÉSTA, reconocida por todos sus ids (el de la sesión, el
     * local y el del servidor al que la cola ya la ligó, [TableServiceRepository.idVigente]), de los dos lados. Una ficha se abre siempre
     * por la cola: su sesión sigue con el id local mientras el plano ya trae el del servidor, y salía en su propia lista (400 «consigo
     * misma», 29-nov). Lee disco.
     */
    suspend fun cuentasParaFusionar(): List<Pair<com.avoqado.pos.tables.data.DiningTable, com.avoqado.pos.tables.data.OpenCheckSummary>> {
        val todas = floorTables.value.sortedWith(com.avoqado.pos.tables.domain.FloorLayoutBuilder.ordenNatural())
            .flatMap { t -> t.openOrders.map { t to it } }
        val ids = tableSession.current()?.idsDeLaOrden.orEmpty()
        val vId = venueId ?: return todas.filter { (_, cuenta) -> cuenta.id !in ids }
        return kotlinx.coroutines.withContext(discoParaFusionar) {
            val deEsta = ids + ids.map { repository.idVigente(vId, it) }
            todas.filter { (_, cuenta) -> cuenta.id !in deEsta && repository.idVigente(vId, cuenta.id) !in deEsta }
        }
    }

    /**
     * "Fusionar cuentas": vuelca OTRA cuenta abierta en la actual. El server
     * rechaza si el origen trae descuentos/recompensas (su monto se calculó
     * sobre esa cuenta) — el mensaje se muestra tal cual al mesero.
     */
    fun mergeFrom(sourceOrderId: String,
        /** Ola 5 (r9 #2): la mesa o ficha donde el selector mostró esa cuenta (p. ej. la mesa 2); sin ella, la de esta cuenta. */
        sourceTableId: String? = null, onDone: (Boolean, String) -> Unit) {
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        viewModelScope.gesto { fusionar(vId, session, sourceOrderId, sourceTableId, deshacer = false, onDone) }
    }

    private suspend fun fusionar(vId: String, session: TableSession.Active, sourceOrderId: String, sourceTableId: String?,
        /** hz:14c40593:D4: no junta dos cuentas: regresa lo que se separó de ésta ([deshacerSeparacion]). */
        deshacer: Boolean, onDone: (Boolean, String) -> Unit) {
        bloqueoDeSaldo(vId, session, sourceOrderId)?.let { onDone(false, it); return }
        // D62: un cobro del ORIGEN en la cola de COBROS se queda con la llave del origen; fusionado, «Pagar» del destino no lo ve.
        motivoParaFusionar(efectivoDeLaCuentaEnColaDeCobros(efectivoEnColaDeCobros, draftStore, tableSession, vId, sourceOrderId,
            discoParaFusionar))?.let { onDone(false, it); return }
        // H73: ni a ésta con su efectivo por subir. «Deshacer separación» ya revisó las dos cuentas ([frenoParaDeshacer]).
        if (!deshacer) motivoParaNoRecibirOtra(loSuyoEnLasColas(vId, session))?.let { onDone(false, it); return }
        // Ola 4: el SERVIDOR une sólo si esta cuenta y la elegida siguen donde estaban (si no, 409 `ORDER_MOVED`).
        val esperado = com.avoqado.pos.tables.data.EsperadoDeUnir(com.avoqado.pos.tables.data.EsperadoDeAnular(session.tableId),
            listOf(com.avoqado.pos.tables.data.OrigenEsperado(sourceOrderId, sourceTableId ?: session.tableId)))
        mutarCuenta(vId, session, sourceOrderId, pasaConDinero = true) { mutar { repository.mergeOrders(vId, session.orderId, sourceOrderId, esperado, deshacer)  }}.fold(
            onSuccess = { aplicado ->
                tableSession.finalizar(vId, setOf(sourceOrderId), contextoDeSesion)
                if (!deshacer) tableSession.marcarSaldoDesconocido(vId, session.idsDeLaOrden, contextoDeSesion) // deshecha, lo dice el disco
                // Ola 8 (r12 #3): sólo un 2xx es «fusionadas»; lo encolado (con o sin red) se aplicará al sincronizar.
                onDone(true, if (aplicado != com.avoqado.pos.tables.data.Aplicado.AHORA) com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR
                    else if (deshacer) "Separación deshecha" else "Cuentas fusionadas")
                repository.refresh(vId) // después de decirlo (hz:dcc82294:D6) y en este mismo trabajo: [juntarConLaOriginal] lee el plano ya releído
            },
            // El MOTIVO lo pone el server ("La cuenta origen ya tiene pagos;
            // no se puede fusionar"): sin humanize, Retrofit entregaba
            // "HTTP 400" y el mesero se quedaba sin saber qué hacer.
            onFailure = { e ->
                val texto = com.avoqado.pos.core.data.network.ServerErrorText.humanizeCancelacionDeCuenta(e,
                    if (deshacer) "No se pudo deshacer la separación" else "No se pudo fusionar")
                // D28: lo que se mandó con el PIN y perdió la respuesta lo dice la hoja en gris (no «no se pudo»).
                if (e.sinConfirmarTrasAutorizar()) showError(texto, causa = e) else onDone(false, texto)
                // Ola 5 (r9 #2): el plano también se refresca en el fallo (con 409 `ORDER_MOVED` la cuenta ya está en otro lado).
                repository.refresh(vId)
            },
        )
    }

    /**
     * «Deshacer separación» (hz:14c40593:D4): pasa a la cuenta de la que salió ésta y ahí regresa lo suyo. Todo se revisa al tocar, ANTES de
     * cambiar de cuenta: un freno no deja nada en la cola ni borra lo que no se ha enviado.
     */
    fun deshacerSeparacion(): Job = viewModelScope.gesto {
        if (separando) return@gesto // dos toques son un deshacer
        separando = true
        _deshaciendo.value = true
        try {
            val vId = venueId ?: return@gesto
            val s = tableSession.current() ?: return@gesto
            val de = separadaDe ?: return@gesto
            val colas = enLasColas(vId, s, de)
            val original = tarjetaEnElPlano(vId, s, de)
            // Desde aquí sin esperas: nadie agrega nada entre la revisión y el cambio de cuenta.
            val motivo = bloqueoDeSaldo(vId, s, de) ?: frenoParaDeshacer(s, hayPagosPreparados(vId, s.orderId), colas)
                ?: CUENTA_SE_ACTUALIZA.takeIf { algoEmpezado }
            if (motivo != null || original == null) return@gesto showBlockedReason(motivo ?: YA_NO_ESTA_EN_LA_MESA)
            juntarConLaOriginal(vId, s, original, deshacer = true)
        } finally { separando = false; _deshaciendo.value = false }
    }

    /** Deshaciendo AHORA, como [isReprinting]: con la red lenta pasan segundos y la pantalla no decía nada (visto en la tableta). */
    private val _deshaciendo = MutableStateFlow(false)
    val deshaciendo: StateFlow<Boolean> = _deshaciendo.asStateFlow()

    /** Hay algo a medias en la cuenta a la vista: cambiar de cuenta lo borraría o lo dejaría atrás. */
    private val algoEmpezado: Boolean get() =
        _pending.value.isNotEmpty() || _isSending.value || hayMutacionEnVuelo || seEstaCobrando

    /**
     * Pasa a la [original] y ahí junta la separada [s]. Si no se pudo, por lo que sea, regresa a la separada (la que todavía debe) y el motivo
     * se lee ahí. Sólo se queda en la original si la separada ya no está (otra tablet la deshizo) o si aquí ya se empezó otra cosa.
     */
    private suspend fun juntarConLaOriginal(vId: String, s: TableSession.Active, original: com.avoqado.pos.tables.data.OpenCheckSummary, deshacer: Boolean) {
        _cambiaraDeCuenta.value = true
        try { pasarYJuntar(vId, s, original, deshacer) } finally { _cambiaraDeCuenta.value = false }
    }

    /**
     * 🔴 DINERO (hz:f240839f:D18): la caja puede regresar SOLA a la otra cuenta ([juntarConLaOriginal]). Mientras, «Pagar» y «Dividir» no se tocan:
     * el toque dado en una cuenta cobraba la otra.
     */
    private val _cambiaraDeCuenta = MutableStateFlow(false)
    internal val cambiaraDeCuenta: StateFlow<Boolean> = _cambiaraDeCuenta.asStateFlow()

    private suspend fun pasarYJuntar(vId: String, s: TableSession.Active, original: com.avoqado.pos.tables.data.OpenCheckSummary, deshacer: Boolean) {
        cambioDeCuenta.value = CambioDeCuenta(switchToCheck(original) ?: return, cobrar = false)
        var fallo: String? = null
        fusionar(vId, tableSession.current() ?: return, s.orderId, s.tableId, deshacer) { ok, msg ->
            // Ya juntas no regresa a ninguna: «Pagar» no espera a que se relea el plano.
            if (ok) { _cambiaraDeCuenta.value = false; mostrarResultado(true, msg) } else fallo = msg
        }
        val motivo = fallo ?: return
        val regreso = tarjetaEnElPlano(vId, s, s.orderId)
            ?.takeIf { !algoEmpezado && original.id in tableSession.current()?.idsDeLaOrden.orEmpty() }?.let(::switchToCheck)
        regreso?.let { cambioDeCuenta.value = CambioDeCuenta(it, cobrar = false) }
        // Después de regresar: [switchToCheck] borra el aviso.
        if (regreso != null && motivo == com.avoqado.pos.tables.domain.LA_CUENTA_CAMBIO_DESPUES) {
            noSePuedeDeshacer.value = original.id
            lector.dichos() // lo dice la ventana
        } else showError(motivo)
    }

    /** La cuenta a la que ya no regresa la separada, porque algo cambió después: la pantalla lo dice y ofrece «Fusionar cuentas». */
    internal val noSePuedeDeshacer = MutableStateFlow<String?>(null)

    fun fusionarLaQueCambio() {
        val laOriginal = noSePuedeDeshacer.value ?: return
        noSePuedeDeshacer.value = null
        viewModelScope.gesto {
            val vId = venueId ?: return@gesto
            val s = tableSession.current() ?: return@gesto
            val original = tarjetaEnElPlano(vId, s, laOriginal)
            if (original == null || algoEmpezado) return@gesto showBlockedReason(if (original == null) YA_NO_ESTA_EN_LA_MESA else CUENTA_SE_ACTUALIZA)
            juntarConLaOriginal(vId, s, original, deshacer = false)
        }
    }

    /** ¿Cuántos asientos distintos tienen artículos? Habilita "Dividir por puesto". */
    val seatsWithItems: Int
        get() = _check.value?.items?.mapNotNull { it.seat }?.distinct()?.size ?: 0

    /**
     * "Dividir por puesto": el server arma un cheque por asiento en UNA
     * transacción. Al terminar se sale al plano: la cuenta original cambió y
     * las nuevas viven como cheques hermanos de la misma mesa.
     */
    fun splitBySeat(onDone: (Boolean, String) -> Unit) {
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        bloqueoDeSaldo(vId, session)?.let { onDone(false, it); return }
        // Un id local por asiento con artículos: sin red, cada cheque creado
        // necesita el suyo para que un cobro posterior aterrice en el correcto.
        val seats = (_check.value?.items ?: emptyList()).mapNotNull { it.seat }.distinct().sorted()
        viewModelScope.gesto {
            frenoParaSeparar(enLasColas(vId, session))?.let { onDone(false, it); return@gesto }
            mutarCuenta(vId, session, pasaConDinero = true) { mutar { repository.splitOrderBySeat(vId, session.orderId, seats)  }}.fold(
                onSuccess = { aplicado ->
                    val ahora = aplicado == com.avoqado.pos.tables.data.Aplicado.AHORA
                    if (ahora) repository.refresh(vId) // hz:dcc82294:D6: como en [moveTable]
                    tableSession.finalizar(vId, session.idsDeLaOrden, contextoDeSesion)
                    onDone(true, if (ahora) "Cuenta dividida por puesto"
                        else com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR)
                },
                onFailure = { e ->
                    val motivo = com.avoqado.pos.core.data.network.ServerErrorText.humanizeCancelacionDeCuenta(e, "No se pudo dividir por puesto")
                    if (e.sinConfirmarTrasAutorizar()) showError(motivo, causa = e) else onDone(false, motivo)
                },
            )
        }
    }

    /** Multi-cheque: separa artículos ya enviados en una cuenta NUEVA de la
     *  misma mesa (Square's separate checks). La sesión sigue en la original. */
    /**
     * Lo que se puede separar: las líneas del cheque (ids reales del server) MÁS
     * las enviadas sin red, identificadas por su externalId. Sin esto una mesa
     * abierta offline no tenía NADA que separar — el cheque del server todavía
     * no existe.
     */
    val splittableItems: StateFlow<List<OrderDetailItem>> =
        combine(_check, _queued) { check, queued -> check?.items.orEmpty() + queued.mapNotNull(::comoRenglon) }
            .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, emptyList())

    private fun comoRenglon(line: PendingLine): OrderDetailItem? = line.externalId?.let { llave ->
        // Con sus extras (hz:2eb4740a:D14): su precio ya va en el total. Sin el tiempo de cocina, que decide qué se marcha, como siempre.
        com.avoqado.pos.tables.data.comoRenglonDeLaCuenta(line)
            .copy(id = llave, total = line.item.totalPrice / 100.0, course = line.course, seat = line.seat, serviceCourse = null)
    }

    /** Lo mismo que [splittableItems], leído en este instante: el flujo se entera un paso después. */
    private fun renglonesDeLaCuenta(): List<OrderDetailItem> = _check.value?.items.orEmpty() + _queued.value.mapNotNull(::comoRenglon)

    /**
     * hz:14c40593:D4: cuánto se lleva la cuenta nueva y cuánto deja, según lo que se ve ANTES de tocar la red. Sólo si en este momento la
     * cuenta se podía cobrar aquí, no tiene ningún pago y sus productos suman su saldo. Si no, null: se separa igual y las dos esperan
     * la conexión. No calcula descuentos: suma las partes que mandó el SERVIDOR.
     */
    private suspend fun importesAlSeparar(vId: String, s: TableSession.Active, seVan: List<OrderDetailItem>): com.avoqado.pos.tables.data.ImportesAlSeparar? {
        if (hayMutacionEnVuelo) return null
        val saldo = (if (s.isProvisional) saldoSinRedDeDisco() else saldoPorSeparacion(vId, s) ?: saldoAlDia(vId, s) ?: leerSaldoSinRed(vId, s)?.saldo)
            as? SaldoSinRed.Conocido
        val importe = loQueSuman(seVan) ?: return null
        val resto = loQueSuman(renglonesDeLaCuenta().filterNot { r -> seVan.any { it.id == r.id } }) ?: return null
        if (saldo == null || saldo.hayCobro || saldo.rondasCents != importe + resto) return null
        return com.avoqado.pos.tables.data.ImportesAlSeparar(importe, resto, (_check.value ?: OrderDetail(s.orderId)).sinAjustes())
    }

    /** H53: ¿lo que se separe ahora saldrá con su importe? Lo decide [importesAlSeparar], y no depende de qué productos se elijan. */
    internal suspend fun loSeparadoSeCobraAqui(): Boolean {
        val vId = venueId ?: return false
        return importesAlSeparar(vId, tableSession.current() ?: return false, emptyList()) != null
    }

    /** Lo que «Pagar» cobraría en línea: la cuenta recién leída, sin pagos y sin nada suyo esperando en ninguna cola. Si no, null. */
    private suspend fun saldoAlDia(vId: String, s: TableSession.Active): SaldoSinRed? = try {
        val cobros = cobrosEnColaDeCobros(s)
        if (leerTrabajo(s)?.intents != 0 || cobroEnOtraCola(vId, idsEnLaCola(s)) ||
            motivoPorCobroEnColaDeCobros(cobros?.first, cobros?.second, firmaDeCobrosDeLaLectura) != null) null
        else _check.value?.takeIf { cuentaAlDiaAqui && motivoCerradaOConAbonos(it) == null }?.let(::saldoDelCheque)
            ?.let { SaldoSinRed.Conocido(it.porPagarCents, 0, hayCobro = false) }
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    /** Todo lo que espera en las colas a nombre de la cuenta y, si se pide, de la [original] de la que salió; null = alguna no se pudo leer. */
    private suspend fun enLasColas(vId: String, s: TableSession.Active, original: String? = null): EnLasColas? = try {
        val ids = idsEnLaCola(s) + original?.let { llavesDeLaCuenta(draftStore, tableSession, vId, it, discoParaFusionar) }.orEmpty()
        cobrosEnColaDeCobros(s, ids)?.let { (efectivo, _) ->
            EnLasColas(syncOutbox.filasSinResolverDeLaOrden(vId, ids), efectivo,
                conTarjeta = ids.any { cobrosLocales?.hayPendiente(vId, it, incluirColaDeMesas = false) == true })
        }
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    /** Lo que frena separar o dividir en este instante. Se pregunta al tocar, ANTES de tocar la red o la cola. */
    private fun frenoParaSeparar(colas: EnLasColas?): String? {
        val s = tableSession.current() ?: return CUENTA_CERRADA
        return motivoParaNoSeparar(_pending.value.isNotEmpty() || _isSending.value, hayPagosPreparados(venueId.orEmpty(), s.orderId),
            cambiosPorEntregar.value.isNotEmpty(), _check.value, colas)
            // Un cobro abierto o preparándose, u otro cambio en camino, ya cuentan con la cuenta como está.
            ?: CUENTA_SE_ACTUALIZA.takeIf { hayMutacionEnVuelo || cobroDeLaMesa.abierto || preparandoCobro > 0 }
    }

    /**
     * hz:14c40593:D4: con red, lo que la cuenta tiene en la cola sube antes de separarla: así la separación sale directa. Pasado
     * [ESPERA_PARA_SUBIR_MS] sigue subiendo solo y la separación se forma detrás.
     * @return el motivo si la terminal está cobrando la cuenta: por la cola el SERVIDOR sólo contesta «espera», y aquí nadie lo vería.
     */
    private suspend fun subirAntesDeSeparar(vId: String, filas: Set<String>): String? {
        var cobrandose = false
        val oyendo = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            syncOutbox.acks.collect {
                if (it.id in filas && it.errorCode == com.avoqado.pos.payment.domain.CancelacionDeCobro.ORDER_CANCEL_BLOCKED_BY_TERMINAL_CHARGE) cobrandose = true
            }
        }
        val subiendo = viewModelScope.launch { runCatching { syncOutbox.replayNow(vId) } }
        try {
            withTimeoutOrNull(ESPERA_PARA_SUBIR_MS) { subiendo.join() }
            kotlinx.coroutines.yield() // que [oyendo] y la pantalla atiendan lo último que contestó
        } finally { oyendo.cancel() }
        return com.avoqado.pos.payment.domain.CancelacionDeCobro.COBRO_EN_CURSO_BLOQUEA_CUENTA.takeIf { cobrandose }
    }

    /**
     * hz:14c40593:D4: separa [itemIds] en una cuenta nueva de la misma mesa y se queda en ésta. Si falla, el error dice por qué y no quedó
     * nada separado ni en la cola.
     */
    internal suspend fun separar(itemIds: List<String>): Result<CuentaRecienSeparada> {
        fun no(motivo: String) = Result.failure<CuentaRecienSeparada>(IllegalStateException(motivo))
        val vId = venueId ?: return no(CUENTA_CERRADA)
        var session = tableSession.current() ?: return no(CUENTA_CERRADA)
        bloqueoDeSaldo(vId, session)?.let { return no(it) }
        val colas = enLasColas(vId, session)
        frenoParaSeparar(colas)?.let { return no(it) }
        if (hayConexionParaPagar && colas?.enCamino?.isNotEmpty() == true) {
            subirAntesDeSeparar(vId, colas.enCamino.map { it.id }.toSet())?.let { return no(it) }
            // Si subió su apertura, es la misma cuenta con el id del SERVIDOR.
            session = tableSession.current()?.takeIf { s -> s.idsDeLaOrden.any { it in session.idsDeLaOrden } } ?: return no("La cuenta cambió. Vuelve a abrirla.")
            var quedan = enLasColas(vId, session)
            if (quedan?.enCamino?.isEmpty() == true) {
                loadCheck() // lo elegido con la llave de su ronda ya tiene su id del SERVIDOR
                esperarLaLectura()
                quedan = enLasColas(vId, session)
            }
            frenoParaSeparar(quedan)?.let { return no(it) }
        }
        val renglones = renglonesDeLaCuenta().filter { it.id in itemIds || it.externalId in itemIds }
        // Otro aparato se llevó o anuló algo de lo elegido: nunca se separa menos de lo que decía el botón.
        if (renglones.size != itemIds.toSet().size) return no(CUENTA_SE_ACTUALIZA)
        // La llave de la cuenta nueva nace aquí: es la misma si sale directa o si la reenvía la cola.
        val nueva = java.util.UUID.randomUUID().toString()
        val importes = importesAlSeparar(vId, session, renglones)
        return mutarCuenta(vId, session, pasaConDinero = true) { mutar { repository.splitOrder(vId, session.orderId, renglones, nueva, importes)  }}
            .onSuccess { olvidarPropinaSinCobrar(vId, session.orderId) }
            .map { CuentaRecienSeparada(it, nueva, renglones.size) }
    }

    /** hz:14c40593:D4 (H47, H76): [orden] ya es de otro tamaño. */
    private fun olvidarPropinaSinCobrar(vId: String, orden: String) {
        secureStorage.olvidarPropinaSinCobrar(vId, orden)
    }

    /** hz:14c40593:D13: la propina que se eligió en «Pagar» para toda la cuenta y todavía no se cobra; 0 si hay pagos preparados (cuentan con ella). */
    internal fun propinaSinCobrar(): Int {
        val vId = venueId ?: return 0
        val orden = tableSession.current()?.orderId ?: return 0
        return runCatching { secureStorage.leerPreparacionDeMesa(vId, orden)?.takeIf { it.pagos.isEmpty() }?.propinaPendienteCents }.getOrNull() ?: 0
    }

    /**
     * hz:14c40593:D13: al dividir el cobro cada persona pone la suya. Antes la pagaba completa la última. Y quien ya pagó en «Pagar» es otra
     * persona (hz:2ff61ccf:D3). ponytail: olvida los de todas las mesas; a quien esté a media cuenta en otra, el % le sale de lo que falta.
     */
    internal fun olvidarPropinaAlDividir() {
        tableSession.pagosDeLaMismaPersona = emptySet()
        olvidarPropinaSinCobrar(venueId ?: return, tableSession.current()?.orderId ?: return)
    }

    internal class CuentaRecienSeparada(val separada: com.avoqado.pos.tables.data.Separada, val llave: String, val productos: Int)

    /** hz:14c40593:D4: a qué cuenta pasó la pantalla y si abre su cobro. Lo recoge la pantalla viva y lo quita. */
    internal val cambioDeCuenta = MutableStateFlow<CambioDeCuenta?>(null)
    private var separando = false

    /**
     * «Separar y cobrar» (hz:14c40593:D4): separa, pasa a la cuenta nueva y, ya leída, le pide a la pantalla abrir su cobro. [alTerminar]: la
     * hoja espera abierta y se cierra con null; con un motivo, no se separó nada y ahí se lee.
     */
    fun separarYCobrar(itemIds: List<String>, alTerminar: (motivo: String?) -> Unit) {
        // Dos toques son una separación, también si al girar el aparato se abrió otra hoja.
        if (separando) return alTerminar(CUENTA_SE_ACTUALIZA)
        separando = true
        viewModelScope.launch {
            try {
                separar(itemIds).onSuccess { cobrarLaNueva(it); alTerminar(null) }.onFailure { e ->
                    val motivo = com.avoqado.pos.core.data.network.ServerErrorText.humanizeCancelacionDeCuenta(e, "No se pudo separar la cuenta")
                    // Autorizado con el PIN y sin respuesta: no se sabe si se separó. La hoja se cierra y la cuenta se relee.
                    if (e.sinConfirmarTrasAutorizar()) { showError(motivo, causa = e); alTerminar(null) } else alTerminar(motivo)
                }
            } finally { separando = false }
        }
    }

    private suspend fun cobrarLaNueva(hecha: CuentaRecienSeparada) {
        val vId = venueId ?: return
        val directa = hecha.separada.aplicado == com.avoqado.pos.tables.data.Aplicado.AHORA
        // La que nació en la cola ya está en el plano; a la directa la trae el SERVIDOR, y con ella su nombre («Mesa 4 - 2»).
        val plano = if (directa) viewModelScope.launch { repository.refresh(vId) } else null
        // Lo que se agregó mientras tanto (la pistola) se borraría al cambiar de cuenta: entonces se queda en ésta.
        val sesion = if (_pending.value.isEmpty()) tarjetaDeLaNueva(vId, hecha)?.let(::switchToCheck) else null
        if (sesion == null) return avisarAplicado(hecha.separada.aplicado,
            "Cuenta separada — ${com.avoqado.pos.core.util.Plurales.articulos(hecha.productos)} a la cuenta nueva")
        cambioDeCuenta.value = CambioDeCuenta(sesion, cobrar = false)
        withTimeoutOrNull(ESPERA_DE_LA_RELECTURA_MS) { plano?.join() }
        esperarLaLectura()
        // Si no se pudo leer, el cobro mismo dice por qué y la cuenta nueva se queda abierta.
        val sigue = tableSession.current()?.takeIf { s -> s.idsDeLaOrden.any { it in sesion.idsDeLaOrden } } ?: return
        if (!cobroDeLaMesa.abierto && preparandoCobro == 0) cambioDeCuenta.value = CambioDeCuenta(sigue, cobrar = true)
    }

    private suspend fun tarjetaDeLaNueva(vId: String, hecha: CuentaRecienSeparada): com.avoqado.pos.tables.data.OpenCheckSummary? {
        val actual = tableSession.current() ?: return null
        hecha.separada.creada?.let {
            return com.avoqado.pos.tables.data.OpenCheckSummary(it.id, it.orderNumber, total = it.total, version = it.version,
                waiterName = actual.meseroNombre, name = actual.nombreDeCuenta.takeIf { actual.esFicha })
        }
        return tarjetaEnElPlano(vId, actual, hecha.llave)
    }

    /** Otra cuenta de la mesa de [s], como está en el plano. Si volvió la red en este instante, ya subió y viene con su id del SERVIDOR. */
    private suspend fun tarjetaEnElPlano(vId: String, s: TableSession.Active, id: String): com.avoqado.pos.tables.data.OpenCheckSummary? {
        val vigente = withContext(discoParaFusionar) { repository.idVigente(vId, id) }
        return floorTables.value.firstOrNull { it.id == s.tableId }?.openOrders?.firstOrNull { it.id == vigente || it.id == id }
    }

    /** "Anular cuenta" — cancels the check; success means the table is free. */
    fun regresoDeSaldoConfirmado(orderId: String) {
        val vId = venueId ?: return
        val session = tableSession.current() ?: return
        if (vId != venueDeSesion || tableSession.contextoActual() != contextoDeSesion || session.orderId != orderId) return
        tableSession.finalizar(vId, session.idsDeLaOrden, contextoDeSesion)
        viewModelScope.launch { repository.refresh(vId) }
    }

    fun anularCuenta(reason: String, onDone: (Boolean, String) -> Unit) {
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        bloqueoDeSaldo(vId, session)?.let { onDone(false, it); return }
        val cuentas = repository.tables.value.firstOrNull { it.id == session.tableId }?.openOrders.orEmpty()
        viewModelScope.gesto {
            // H57: el efectivo pudo entrar a la cola después de pintar el botón: se lee otra vez, como desde el plano (H59).
            motivoParaNoCancelar(loSuyoEnLasColas(vId, session))?.let { onDone(false, it); return@gesto }
            // Ola 4: el SERVIDOR anula sólo si la cuenta sigue en esta mesa o ficha (si no, 409 `ORDER_MOVED`).
            // Ola 8 (r12 #1): ya no se libera la mesa aparte: el SERVIDOR la libera dentro de la anulación.
            mutarCuenta(vId, session, pasaConDinero = true) { mutar { repository.cancelOrder(vId, session.orderId, reason,
                com.avoqado.pos.tables.data.EsperadoDeAnular(session.tableId))  }}.fold(
                onSuccess = { aplicado ->
                    if (aplicado == com.avoqado.pos.tables.data.Aplicado.AHORA) repository.refresh(vId) // hz:dcc82294:D6: como en [moveTable]
                    tableSession.finalizar(vId, session.idsDeLaOrden, contextoDeSesion)
                    // Ola 8 (r12 #3): sólo un 2xx es «anulada»; lo encolado se aplicará al sincronizar. Ola 9 (r13 #3): esta pantalla se
                    // cierra; el plano al que regresa lo dice completo.
                    onDone(true, if (aplicado == com.avoqado.pos.tables.data.Aplicado.AHORA)
                        com.avoqado.pos.tables.domain.avisoDeCuentaCancelada(session.etiqueta, cuentas, session.idsDeLaOrden)
                        else com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR)
                },
                onFailure = { e ->
                    val texto = com.avoqado.pos.core.data.network.ServerErrorText.humanizeCancelacionDeCuenta(e, "No se pudo cancelar la cuenta")
                    // D28: lo que se mandó con el PIN y perdió la respuesta lo dice la hoja en gris (no «no se pudo»).
                    if (e.sinConfirmarTrasAutorizar()) showError(texto, causa = e) else onDone(false, texto)
                    repository.refresh(vId) // después de decirlo (hz:dcc82294:D6)
                },
            )
        }
    }

    /** "Volver a imprimir pedido" (Acciones): re-fires the comandas for the
     *  ALREADY-SENT items, grouped by course — for when the kitchen lost a
     *  ticket. Uses the check's real lines (productId + modifiers). */

    /**
     * El fallo de una impresora, en palabras de mesero.
     *
     * 🔴 `ServerErrorText` traduce errores del SERVER; una impresora habla otro
     * idioma. Sin esto el aviso decía "Error de conexión: failed to connect to
     * /10.0.2.2 (port 9100) from /192.168.100.217 (port 50942) after 10000ms" —
     * cierto, inútil, y encima en inglés. Lo que hace falta es qué revisar.
     */
    private fun motivoImpresora(raw: String?): String = when {
        raw == null -> "Revisa que la impresora esté encendida y en la misma red."
        // Ya viene en palabras de cajero (la búsqueda de la impresora movida): se dice tal cual.
        com.avoqado.pos.printing.data.ImpresoraMovida.esAvisoParaCajero(raw) -> raw
        raw.contains("failed to connect", ignoreCase = true) ||
            raw.contains("No responde", ignoreCase = true) ||
            raw.contains("Error de conexión", ignoreCase = true) ||
            raw.contains("timeout", ignoreCase = true) ||
            raw.contains("ETIMEDOUT", ignoreCase = true) ->
            "La impresora no responde. Revisa que esté encendida y conectada a la misma red del local."
        raw.contains("ECONNREFUSED", ignoreCase = true) ->
            "La impresora rechazó la conexión. Verifica su dirección IP en Más → Impresoras."
        raw.contains("No conectada", ignoreCase = true) ||
            raw.contains("NotConnected", ignoreCase = true) ->
            "La impresora está desconectada. Enciéndela y vuelve a intentar."
        raw.contains("papel", ignoreCase = true) || raw.contains("paper", ignoreCase = true) ->
            "Revisa el papel de la impresora."
        else -> "Revisa que la impresora esté encendida y en la misma red."
    }

    /** na13e014: la llave de la ronda de un renglón enviado sin red (`sync:<ronda>:<i>`), o `null` si no es de la cola. */
    private fun rondaDe(externalId: String?): String? =
        externalId?.takeIf { it.startsWith("sync:") }?.split(':')?.getOrNull(1)

    /** na13e014: ¿el SERVIDOR ya rechazó esa ronda? Si no se puede leer, no se da por rechazada (se reimprime, como lo pidió). */
    private suspend fun rondaRechazada(llave: String): Boolean =
        runCatching { syncOutbox.observarEstado(llave).first() }.getOrNull() ==
            com.avoqado.pos.core.data.local.database.SyncIntentEntity.STATUS_REJECTED

    /** Codex r4 #1: ¿el SERVIDOR ya confirmó esa ronda (en esta vida del VM o en la cola)? Si no se puede leer, no. */
    private suspend fun rondaConfirmada(llave: String): Boolean = llave in rondasConfirmadas ||
        runCatching { syncOutbox.observarEstado(llave).first() }.getOrNull() ==
            com.avoqado.pos.core.data.local.database.SyncIntentEntity.STATUS_ACKED

    /** La reimpresión tarda (timeout de impresora ~10 s): la pantalla lo dice. */
    private val _isReprinting = MutableStateFlow(false)
    val isReprinting: StateFlow<Boolean> = _isReprinting.asStateFlow()

    fun reprintComandas() {
        if (_isReprinting.value) return
        val alTocar = tableSession.current() ?: return
        val vId = venueId ?: return
        // Como el papel de su primer envío: un tiempo moderno retenido (STANDARD) no sale en papel hasta marcharlo.
        fun retenida(line: PendingLine) = line.item.serviceCourse?.preparationVersion == 1 && line.item.serviceCourse?.kind == "STANDARD"
        if (_check.value?.items?.none { it.productId != null } != false &&
            _queued.value.none { it.item.type is CartItemType.ProductItem && !retenida(it) }) {
            showMessage("No hay productos enviados para reimprimir")
            return
        }
        // Lee antes de imprimir: si en eso entra otra persona y esta pantalla se cierra, la hoja sale igual, de la mesa que se tocó, y un
        // 403 de estas lecturas no le abre el PIN a quien entró (hz:7f6c365e:D4).
        viewModelScope.launch { withContext(NonCancellable + CargaDeFondo.enElContexto) {
            _isReprinting.value = true
            printConfigRepository.refresh(vId)
            // «Anular producto», decisión 2 = A (founder por delegación, 20-nov) y Codex r4–r7: lo que el SERVIDOR ya tiene sale SÓLO de
            // la cuenta leída AHORA (5 s), nunca de la copia en pantalla ni de la cola: otra caja pudo anular algo en ese minuto. Sin esa
            // lectura (sin internet) lo ya enviado no sale y la pantalla lo dice; puede faltar una copia hasta que vuelva el internet.
            // La sesión se lee después del refresco de impresoras: la mesa abierta sin red pudo volverse real mientras (Codex r7 #4).
            val session = alTocar.alDia(tableSession.current())
            // Codex r9 #2: qué rondas de la cola estaban SIN confirmar ANTES de leer la cuenta. Si el acuse llega mientras se lee, la
            // lectura pudo no traerla todavía: sigue contando como «por llegar» (no «No hay artículos»).
            val pendientesAntes = _queued.value.mapNotNull { rondaDe(it.externalId) }.distinct()
                .filter { !rondaRechazada(it) && !rondaConfirmada(it) }.toSet()
            val alPedir = alPedirLaCuenta(vId)
            val fresca = if (session.isProvisional) null else
                conPresupuesto(PRESUPUESTO_VERSION_MS) { repository.getOrderDetail(vId, session.orderId) }.getOrNull()
                    ?.takeIf { it.id == session.orderId }
            // hz:0dc01bdd:D1: el tipo sí se queda; la cuenta no, como siempre: cambiarla aquí hacía que otra lectura en camino se tirara (Codex r10).
            val visto = fresca?.let { anotarElTipo(vId, session, it, alPedir) } ?: vistoEn(session, _check.value)
            // La cuenta sale como siempre salió de la cuenta en pantalla (todos sus renglones). Codex r9 #6: filtrar lo STANDARD dejaba fuera
            // un tiempo ya liberado (el renglón conserva STANDARD); que la reimpresión retenga lo no liberado es deuda previa a D7.
            val deLaCuentaAlDia = fresca?.items?.filter { it.productId != null }.orEmpty()
            val llavesDeLaCuentaAlDia = fresca?.items?.mapNotNull { it.externalId }?.toSet().orEmpty()
            val candidatasEnCola = _queued.value.filter { line ->
                line.item.type is CartItemType.ProductItem && !retenida(line) && line.externalId !in llavesDeLaCuentaAlDia
            }
            val pendientesEnCola = candidatasEnCola.filter { line -> rondaDe(line.externalId)?.let { !rondaRechazada(it) && !rondaConfirmada(it) } ?: true }
            // Codex r8 #1 y #3: CON la cuenta leída, nada sale de la cola. Lo que la cuenta no trae está por llegar (sale en la siguiente
            // reimpresión, de la cuenta) o ya no existe (otra caja lo anuló): imprimirlo de lo guardado en el aparato podía mandar a cocina
            // algo anulado (respuesta perdida + anulación). SIN la cuenta (sin internet), la ronda que nadie confirmó sale de lo guardado,
            // como su primer papel (na13e014, 17-nov: la mesa sin red tiene que poder reimprimir lo que mandó).
            val enCola = if (fresca != null) emptyList() else pendientesEnCola
            val rondaPorLlegar = fresca != null && (pendientesEnCola.isNotEmpty() ||
                candidatasEnCola.any { line -> rondaDe(line.externalId)?.let { it in pendientesAntes && !rondaRechazada(it) } == true })
            // ¿Quedó fuera algo ya enviado por no poder leer la cuenta? (la cuenta en pantalla, o una ronda confirmada que no trae)
            val loEnviadoSinLeer = fresca == null && (
                _check.value?.items?.any { it.productId != null } == true ||
                    candidatasEnCola.any { line -> rondaDe(line.externalId)?.let { !rondaRechazada(it) && rondaConfirmada(it) } == true }
                )
            val confirmadasSinConexion = if (loEnviadoSinLeer) 1 else 0
            // Codex r7 #6 y r8 #4: si otra caja movió la cuenta, la comanda dice la mesa donde está ahora. Con la cuenta leída (hay internet)
            // se relee el plano (3 s) antes de buscarla; si no aparece, la de la sesión.
            if (fresca != null && venueId == vId) withTimeoutOrNull(3_000L) { runCatching { repository.refresh(vId) } }
            // Las impresoras de abajo son las de la sucursal abierta: si abrieron otra mientras se leía, la hoja no sale ahí. Sin ninguna
            // abierta (cerraron la sesión) sale igual.
            if (venueId.let { it != null && it != vId }) { _isReprinting.value = false; return@withContext }
            // Cuenta con nombre: en una ficha, la etiqueta de SU cuenta («Juan»); en una mesa, «Mesa N» como siempre.
            val mesaAhora = repository.tables.value.firstOrNull { mesa ->
                mesa.currentOrder?.id == session.orderId || mesa.openOrders.any { it.id == session.orderId }
            }?.let { mesa -> mesa.openOrders.firstOrNull { it.id == session.orderId }?.let { mesa.soloLaCuenta(it) } ?: mesa }
                ?.etiqueta ?: session.etiqueta
            val deCocina = letreroDeCocina(session, mesaAhora, fresca ?: _check.value, visto) // el mismo en todas sus hojas
            val letrero = deCocina.etiqueta.orEmpty()
            val encabezado = lineasDeNota(deCocina.nota).ifEmpty { null }
            if (deLaCuentaAlDia.isEmpty() && enCola.isEmpty()) {
                _isReprinting.value = false
                when {
                    confirmadasSinConexion > 0 -> showSinRed(REIMPRIMIR_RONDA_SIN_CONEXION)
                    rondaPorLlegar -> showMessage(REIMPRIMIR_RONDA_POR_LLEGAR)
                    else -> showMessage("No hay productos enviados para reimprimir")
                }
                return@withContext
            }
            val config = printConfigRepository.getCurrentConfig()
            // Sin estaciones NO se aborta: el motor de ruteo es fail-open (los
            // items caen en un ticket "SIN ESTACIÓN") y ComandaPrinter usa la
            // impresora KITCHEN local. Abortar aquí dejaba a un local sin
            // estaciones configuradas sin poder reimprimir NADA.
            if (!config.stations.any { it.active } && printerService.getDefaultPrinter(PrinterRole.KITCHEN) == null) {
                _isReprinting.value = false
                // Codex r9 #5: el aviso de lo ya enviado que no sale (sin internet) va también aquí.
                val nota = if (confirmadasSinConexion > 0) " $REIMPRIMIR_RONDA_SIN_CONEXION" else ""
                showError(
                    "No hay ninguna impresora de cocina configurada",
                    "Agrega una en Más → Impresoras y asígnale el rol de Cocina.$nota",
                )
                return@withContext
            }
            // 🔴 El resultado se MIRA. Esta es una acción manual: el mesero la
            // pidió y está esperando el papel. Cantar "reimpresas" sin haber
            // impreso nada lo manda a la cocina a buscar una comanda que no
            // existe — y a echarle la culpa a la cocina.
            var intentadas = 0
            var impresas = 0
            var sinImpresora = 0
            var ultimoError: String? = null
            var sinComanda = 0
            var rechazadas = 0 // na13e014 (Codex r4): renglones de una ronda que el SERVIDOR rechazó mientras se reimprimía
            var confirmadasAMedias = 0 // Codex r6 #4: hojas de una ronda que el SERVIDOR confirmó mientras se reimprimía
            var hojasConCopiaFaltante = 0 // Codex r9 #4: hojas de las que salió una copia y faltó otra
            try {
                val deLaCuenta = deLaCuentaAlDia.groupBy { it.course }.map { (course, courseItems) ->
                    course to courseItems.map { item ->
                        RoutableItem(
                            orderItemId = item.id,
                            productId = item.productId,
                            // D18: la línea de la cuenta no trae la categoría; sale del catálogo guardado, como en la
                            // primera impresión (el carrito la toma de `product.categoryId`).
                            categoryId = item.productId?.let { productsRepository.getProduct(it)?.let { categoriaDelCatalogo(it) } },
                            productName = com.avoqado.pos.pos.data.model.nombreConPeso(item.productName ?: "Producto", item.weightQuantity),
                            quantity = item.quantity,
                            modifiers = item.modifiers.map { etiquetaEnCocina(it.name, it.notes) }, // D40
                            notes = item.notes,
                        )
                    }
                }
                // Por RONDA y tiempo, como salió su primer papel (Codex r5): dos rondas con el mismo platillo no se juntan en un renglón,
                // así el rechazo de una nunca se lleva el renglón válido de la otra.
                val deLaCola = enCola.groupBy { rondaDe(it.externalId) to com.avoqado.pos.tables.data.kitchenCourseLabel(it.item.serviceCourse, it.course) }
                    .map { (llave, lines) -> llave.second to lines.map { com.avoqado.pos.tables.data.renglonDeCocinaDeRonda(it) } }
                (deLaCuenta + deLaCola).forEach { (course, delGrupo) ->
                    val deLaColaEnGrupo = delGrupo.any { rondaDe(it.externalId) != null }
                    val ruteo = PrintRoutingMapper.rutear(delGrupo, config, omitirSinComanda = true)
                    sinComanda += ruteo.omitidasSinComanda
                    // Lo de la cuenta sale como siempre (todas sus hojas juntas). Lo de una ronda en cola, hoja por hoja (Codex r3 R2 y
                    // r4 #2): el rechazo de su ronda se pregunta justo antes de CADA hoja; la anterior pudo tardar.
                    val tandas = if (deLaColaEnGrupo) {
                        com.avoqado.pos.printing.data.enCadaImpresoraDeCocina(ruteo.plans, config, printerService).map { listOf(it) }
                    } else {
                        listOf(ruteo.plans)
                    }
                    // El grupo de la cola es de UNA ronda: antes de cada hoja se pregunta si el SERVIDOR ya la rechazó.
                    val rondaDelGrupo = if (deLaColaEnGrupo) delGrupo.firstNotNullOfOrNull { rondaDe(it.externalId) } else null
                    for (tanda in tandas) {
                        if (rondaDelGrupo != null && rondaRechazada(rondaDelGrupo)) { rechazadas++; continue }
                        // Codex r6 #4: si el acuse llegó mientras salía la hoja anterior, otra caja pudo anular algo de esta ronda: no
                        // sale de lo que tenía el aparato (decisión 2).
                        if (rondaDelGrupo != null && rondaConfirmada(rondaDelGrupo)) { confirmadasAMedias++; continue }
                        val planes = tanda
                        if (planes.isEmpty()) continue
                        val tipo = letrero + (course?.let { " · $it" } ?: "") + " · REIMPRESIÓN"
                        if (rondaDelGrupo == null) {
                            val r = comandaPrinter.printComandas(plans = planes, config = config, orderNumber = session.orderNumber, orderType = tipo, encabezado = encabezado)
                            intentadas += r.attempted
                            impresas += r.printed
                            sinImpresora += r.skippedNoPrinter
                            r.lastError?.let { ultimoError = it }
                            continue
                        }
                        // Codex r7 #3: la hoja de una ronda en cola sale COPIA POR COPIA, preguntando antes de cada una si el SERVIDOR ya la
                        // confirmó o rechazó (una estación de 2 copias mandaba las dos en una sola llamada).
                        val plan = planes.single()
                        val copias = (plan.stationId?.let { id -> config.stations.firstOrNull { it.id == id } }?.copies ?: 1).coerceAtLeast(1)
                        var salioUna = false
                        var faltoUna = false // Codex r8 #5: una copia que no salió hace incompleta la hoja (no «Comanda reimpresa»)
                        for (copia in 1..copias) {
                            if (copia > 1 && rondaRechazada(rondaDelGrupo)) { rechazadas++; break }
                            if (copia > 1 && rondaConfirmada(rondaDelGrupo)) { confirmadasAMedias++; break }
                            val r = comandaPrinter.printComandas(plans = planes, config = config, orderNumber = session.orderNumber,
                                orderType = tipo, copiasPendientes = mapOf(plan.stationId to 1), encabezado = encabezado)
                            sinImpresora += r.skippedNoPrinter
                            r.lastError?.let { ultimoError = it }
                            if (r.printed == 0) {
                                if (!salioUna) intentadas += r.attempted else faltoUna = true
                                break
                            }
                            salioUna = true
                        }
                        if (salioUna) { intentadas++; if (!faltoUna) impresas++ else hojasConCopiaFaltante++ }
                    }
                }
            } finally {
                _isReprinting.value = false
            }

            // Lo que no salió por la decisión 2 se dice junto al resultado, en llano (regla sin red: «degrada y lo DICE»).
            val avisoDeRonda = when {
                confirmadasSinConexion > 0 -> REIMPRIMIR_RONDA_SIN_CONEXION
                confirmadasAMedias > 0 -> REIMPRIMIR_RONDA_RECIEN_CONFIRMADA
                rondaPorLlegar -> REIMPRIMIR_RONDA_POR_LLEGAR
                else -> null
            }
            // Codex r8 #6: con un error de impresora, el aviso de lo que no salió por la decisión 2 va en la indicación (no se pierde).
            fun conAviso(indicacion: String) = if (avisoDeRonda != null) "$indicacion $avisoDeRonda" else indicacion
            when {
                // Codex r9 #4: salió una copia y faltó otra: se dice (cocina ya tiene una; no hace falta repetir la hoja entera).
                hojasConCopiaFaltante > 0 && impresas + hojasConCopiaFaltante == intentadas ->
                    showError(
                        "Salió la comanda, pero faltó una de sus copias",
                        conAviso(if (ultimoError != null) motivoImpresora(ultimoError) else "Revisa la impresora de esa estación."),
                    )
                intentadas == 0 && sinImpresora == 0 && avisoDeRonda != null ->
                    if (confirmadasSinConexion > 0) showSinRed(avisoDeRonda) else showMessage(avisoDeRonda)
                impresas > 0 && impresas == intentadas && avisoDeRonda != null -> {
                    val hecho = if (impresas == 1) "Comanda reimpresa" else "$impresas comandas reimpresas"
                    if (confirmadasSinConexion > 0) showSinRed("$hecho. $avisoDeRonda") else showMessage("$hecho. $avisoDeRonda")
                }
                // Codex r4: todo lo que quedaba era de una ronda que el SERVIDOR rechazó a media reimpresión. No es la impresora.
                intentadas == 0 && sinImpresora == 0 && rechazadas > 0 ->
                    showMessage("No hay productos enviados para reimprimir")
                // «No lleva comanda»: todo lo enviado es de estaciones sin comanda. No es un error.
                intentadas == 0 && sinImpresora == 0 && sinComanda > 0 ->
                    showMessage(com.avoqado.pos.printing.data.EstadoDeComanda.SinComanda.MENSAJE)
                impresas > 0 && impresas == intentadas ->
                    showMessage(if (impresas == 1) "Comanda reimpresa" else "$impresas comandas reimpresas")
                impresas > 0 ->
                    showError(
                        "Sólo se reimprimieron $impresas de $intentadas comandas",
                        conAviso(if (ultimoError != null) motivoImpresora(ultimoError) else "Revisa las impresoras de las estaciones que faltaron."),
                    )
                sinImpresora > 0 && ultimoError == null ->
                    showError(
                        "No se reimprimió: no hay impresora para esas estaciones",
                        conAviso("Configúralas en Más → Impresoras, o asígnale una impresora de cocina a la sucursal."),
                    )
                else ->
                    showError(
                        "No se pudo reimprimir la comanda",
                        conAviso(motivoImpresora(ultimoError)),
                    )
            }
        } }
    }

    /**
     * "¡MARCHAR!" del menú por tiempo (Square): imprime la comanda de ese tiempo con el sello ¡MARCHAR!. No toca el SERVIDOR.
     *
     * hz:d97109a2:D4: va por el despachador de las rondas (founder, 20-nov: liberar un tiempo se trata «igual que el primer
     * envío»). Antes se imprimía aquí una sola vez, se tiraba el resultado y siempre salía «¡Marchando…!», aunque la impresora
     * estuviera apagada; y regresar al plano cancelaba el papel.
     */
    fun marcharCourse(course: String?) {
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        // Lo que se libera por producto en «Ver preparación y liberar» ([seLiberaPorProducto]) nunca se marcha.
        val deLaCuenta = _check.value?.items?.filter {
            it.course == course && it.productId != null && it.quantity > 0 && it.serviceCourse?.preparationVersion != 1 } ?: emptyList()
        val enCola = porSincronizarDelTiempo(course).filter { it.item.serviceCourse?.preparationVersion != 1 }
        if (deLaCuenta.isEmpty() && enCola.isEmpty()) {
            showMessage("No hay productos en ese tiempo")
            return
        }
        val courseItems = deLaCuenta.map { item ->
            RoutableItem(
                orderItemId = llaveEnCocina(item.id, item.externalId),
                productId = item.productId,
                categoryId = item.productId?.let { productsRepository.getProduct(it)?.let { categoriaDelCatalogo(it) } }, // D18, como reimprimir
                productName = com.avoqado.pos.pos.data.model.nombreConPeso(item.productName ?: "Producto", item.weightQuantity),
                quantity = item.quantity,
                modifiers = item.modifiers.map { etiquetaEnCocina(it.name, it.notes) }, // D40
                notes = item.notes,
            )
        } + enCola.map { line ->
            com.avoqado.pos.tables.data.renglonDeCocinaDeRonda(conCategoriaDelCatalogo(line)).copy(orderItemId = llaveEnCocina(line.item.id, line.externalId))
        }
        val tiempo = course ?: "Inmediato"
        // Otro toque manda otra vez el tiempo completo, como siempre, y la hoja lo dice con su hora: la caja no puede saber qué vio la
        // cocina, y un platillo repetido se nota; uno que no salió, no (founder, 15-dic; `direccion.md` de la tarjeta).
        val turno = comandasPendientesStore.tomarMarcha(
            com.avoqado.pos.printing.data.TrabajoPendiente.llavesDeMarcha(tiempo, courseItems.map { it.orderItemId }),
        ) ?: run {
            showMessage("$tiempo ya se está mandando a cocina")
            return
        }
        val negrita = com.avoqado.pos.printing.data.model.MARCA_NEGRITA_ENCABEZADO
        val hora = com.avoqado.pos.core.util.VenueTimeZone.at(java.time.Instant.now()).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
        haciaCocina { val letrero = letreroDeCocina(session); comandaDispatcher.despacharEnFondo(
            venueId = vId,
            orderNumber = session.orderNumber,
            pedidos = listOf(
                com.avoqado.pos.core.domain.printing.ComandaDispatcher.Pedido(
                    lines = courseItems,
                    orderType = "${letrero.etiqueta} · ¡MARCHAR $tiempo!",
                    nota = letrero.nota,
                    omitirSinComanda = true,
                    encabezado = listOf("${negrita}TIEMPO COMPLETO · $hora"),
                    hoja = comandasPendientesStore.hoja(titulo = "TIEMPO COMPLETO", marcha = tiempo, nota = letrero.nota),
                ),
            ),
            orderId = session.orderId.takeUnless { session.isProvisional },
            alCambiarEstado = { estado ->
                // Ya hay respuesta: otro toque vuelve a servir aunque el reporte al SERVIDOR siga en camino (hasta 5 s sin internet).
                if (estado !is com.avoqado.pos.printing.data.EstadoDeComanda.Insistiendo) comandasPendientesStore.soltarMarcha(turno)
                avisarMarcha(session, tiempo, estado)
            },
        ).invokeOnCompletion { comandasPendientesStore.soltarMarcha(turno) } }
    }

    /**
     * hz:15ec4b14:D25: la nota cambió con algo ya en cocina: una hoja corta por estación, «Mesa 5 · CAMBIÓ LA NOTA» y la nota en grande, sin repetir
     * los platillos. Es una hoja más de las de «¡MARCHAR!»: sale con y sin internet y vive con la app. La última que lee la cocina es la vigente: la
     * nueva ocupa el lugar de la pendiente ([com.avoqado.pos.printing.data.ComandasPendientesStore.apartar]) y espera a la que se esté imprimiendo.
     *
     * La pantalla de cocina la lee sola del SERVIDOR, pero lo que salió en papel de RESPALDO ya no lo enseña: una estación «sólo pantalla» recibe
     * la hoja donde sale ese respaldo. Sin en qué sacarlo tampoco hubo papel que corregir.
     *
     * [seVeTodo] = false: este aparato no ha leído la cuenta hace poco y no sabe qué mandó otra caja. Va a cada estación que lleva
     * comanda: más vale una hoja de más que una alergia sin avisar (auditoría del código, r4 a r6).
     *
     * [rechazada]: el SERVIDOR no aceptó la que la cocina ya leyó. La que vale es la suya, que pudo cambiarla otra caja: no la que se veía aquí
     * (Codex, código r2). Si no contesta, la hoja pide preguntar.
     */
    private fun avisarLaNotaACocina(vId: String, session: TableSession.Active, seVeTodo: Boolean, rechazada: Boolean = false) {
        val vigente = printConfigRepository.getCurrentConfig()
        fun enviado(productId: String?, categoryId: String?) =
            RoutableItem(orderItemId = RENGLON_DE_NOTA + session.orderId, productId = productId, categoryId = categoryId, productName = "", quantity = 1)
        val enCocina = _check.value?.items.orEmpty().filter { it.productId != null && it.quantity > 0 }.map { item ->
            enviado(item.productId, item.productId?.let { productsRepository.getProduct(it)?.let { categoriaDelCatalogo(it) } })
        } + porSincronizar().map { conCategoriaDelCatalogo(it).item }.map { enviado((it.type as? CartItemType.ProductItem)?.productId, it.categoryId) } +
            if (seVeTodo) emptyList() else vigente.productOverrides.map { enviado(it.productId, null) } + vigente.categoryRouting.map { enviado(null, it.categoryId) } + enviado(null, null)
        if (enCocina.isEmpty()) return
        val soloPantalla = vigente.stations.filter(KitchenDeliveryPolicy::esSoloPantalla).map { it.id }.toSet()
        val hayRespaldo = soloPantalla.isEmpty() || hayEnQueSacarRespaldo(printerService.savedPrinters.value, vigente)
        val config = KitchenDeliveryPolicy.conRespaldo(vigente, soloPantalla)
        haciaCocina {
            val letrero = letreroDeCocina(session).let { l ->
                if (rechazada) l.copy(nota = repository.notaDelServidor(vId, session.orderId).let { if (it == null) NOTA_SIN_CONFIRMAR else it.texto }) else l
            }
            // Con todos sus ids: la que quedó pendiente antes de que la cuenta subiera es de la misma cuenta.
            val cuentas = session.idsDeLaOrden + runCatching { llavesDeLaCuenta(draftStore, tableSession, vId, session.orderId, discoParaFusionar) }.getOrDefault(emptySet())
            // Un renglón por estación, limpio: sin extras, combo ni tiempo; el producto sólo dice a dónde va.
            val renglones = enCocina.distinctBy { r -> PrintRoutingMapper.rutear(listOf(r), config, omitirSinComanda = true).plans.map { it.stationId } }
                .filter { r -> PrintRoutingMapper.rutear(listOf(r), config, omitirSinComanda = true).plans.any { hayRespaldo || it.stationId !in soloPantalla } }
                .map { it.copy(productName = com.avoqado.pos.printing.data.model.MARCA_SIN_CANTIDAD + textoDeNotaCambiada(letrero.nota)) }
                .flatMap { r -> cuentas.map { r.copy(orderItemId = RENGLON_DE_NOTA + it) } } // el ruteo los junta en uno
            if (renglones.isEmpty()) return@haciaCocina
            val hoja = comandasPendientesStore.hoja(marcha = CAMBIO_LA_NOTA,
                enTurno = com.avoqado.pos.printing.data.TrabajoPendiente.llavesDeMarcha(CAMBIO_LA_NOTA, cuentas.map { RENGLON_DE_NOTA + it }))
            comandaDispatcher.despacharEnFondo(
                venueId = vId,
                orderNumber = session.orderNumber,
                pedidos = listOf(com.avoqado.pos.core.domain.printing.ComandaDispatcher.Pedido(
                    lines = renglones, orderType = "${letrero.etiqueta} · $CAMBIO_LA_NOTA", configCongelada = config, omitirSinComanda = true,
                    hoja = hoja)),
                orderId = session.orderId.takeUnless { session.isProvisional },
                alCambiarEstado = { if (it is com.avoqado.pos.printing.data.EstadoDeComanda.NoSalio && !it.sinImpresoraDeCocina) decirQueNoSalio(it) },
            ).invokeOnCompletion { hoja.soltarTurno() }
        }
    }

    /** «¡Marchando!» sólo cuando el papel salió. Lo que no salió se avisa igual que la comanda de una ronda. */
    private fun avisarMarcha(
        cuenta: TableSession.Active,
        tiempo: String,
        estado: com.avoqado.pos.printing.data.EstadoDeComanda,
    ) {
        if (estado is com.avoqado.pos.printing.data.EstadoDeComanda.NoSalio && !estado.sinImpresoraDeCocina) {
            decirQueNoSalio(estado)
            return
        }
        // Llega en el hilo del despachador y la mesa pudo cerrarse: mismo cuidado que [avisarComandaDeRonda].
        if (!viewModelScope.isActive) return
        viewModelScope.launch {
            // Ya se ve otra cuenta de la mesa: «¡Marchando!» de ésta parecería de aquélla.
            if (tableSession.current()?.let { cuenta.orderId !in it.idsDeLaOrden } == true) return@launch
            when (estado) {
                is com.avoqado.pos.printing.data.EstadoDeComanda.Salio ->
                    showMessage("¡Marchando $tiempo!")
                is com.avoqado.pos.printing.data.EstadoDeComanda.SinComanda ->
                    showMessage(com.avoqado.pos.printing.data.EstadoDeComanda.SinComanda.MENSAJE)
                // Sólo al empezar a insistir: repetirlo en cada intento reabriría el aviso que el mesero ya cerró.
                is com.avoqado.pos.printing.data.EstadoDeComanda.Insistiendo -> if (estado.intento == 2) {
                    showError("Todavía no sale la comanda de: ${estado.estaciones.joinToString(", ")}", PISTA_COMANDA_REINTENTO)
                }
                is com.avoqado.pos.printing.data.EstadoDeComanda.NoSalio -> showError(
                    "No hay ninguna impresora de cocina configurada",
                    "Agrega una en Más → Impresoras y asígnale el rol de Cocina.",
                )
            }
        }
    }

    /** D24: el renglón sin categoría la toma del catálogo guardado (plana o anidada); si el catálogo no la trae, se queda igual. */
    private fun conCategoriaDelCatalogo(line: PendingLine): PendingLine {
        if (line.item.categoryId != null) return line
        val productId = (line.item.type as? CartItemType.ProductItem)?.productId ?: return line
        val categoria = productsRepository.getProduct(productId)?.let { categoriaDelCatalogo(it) } ?: return line
        return line.copy(item = line.item.copy(categoryId = categoria))
    }

    /** Cómo se reconoce un renglón marchado: por la llave de su ronda, que no cambia al sincronizar (el id sí: el del carrito ≠ el del SERVIDOR). */
    private fun llaveEnCocina(id: String, externalId: String?): String = externalId?.takeIf { rondaDe(it) != null } ?: id

    /**
     * hz:ffa5d034:D4: los platillos de ese tiempo que ya se mandaron a cocina y siguen «Por sincronizar» en ESTA cuenta. Fuera:
     * - lo de una ronda que el SERVIDOR rechazó;
     * - lo que la cuenta ya trae, o que ya no trae recién leída aunque su ronda se confirmó (otra caja lo anuló);
     * - lo de otra cuenta, si el borrador de ésta no se pudo leer y en memoria sigue el de la anterior.
     */
    internal fun porSincronizarDelTiempo(course: String?): List<PendingLine> = porSincronizar().filter { it.tiempoEnLaCuenta == course }

    /** Lo mismo, de todos los tiempos. */
    private fun porSincronizar(): List<PendingLine> {
        if (draftScope?.second !in tableSession.current()?.idsDeLaOrden.orEmpty()) return emptyList()
        val enLaCuenta = _check.value?.items?.mapNotNull { it.externalId }?.toSet().orEmpty()
        return _queued.value.filter { line ->
            val ronda = rondaDe(line.externalId)
            line.item.type is CartItemType.ProductItem && line.item.quantity > 0 &&
                line.externalId !in enLaCuenta &&
                ronda !in _rondasRechazadas.value && ronda !in tableSession.rondasYaLeidas && !(cuentaAlDiaAqui && ronda in rondasConfirmadas)
        }
    }

    /** ¿Ese tiempo se libera por producto ([PreparationServiceScreen]) y no con «¡MARCHAR!»? También el que sigue por sincronizar (hz:f9598584:D1). */
    internal fun seLiberaPorProducto(course: String?): Boolean =
        _check.value?.items?.any { it.course == course && it.serviceCourse?.preparationVersion == 1 } == true ||
            porSincronizarDelTiempo(course).any { it.item.serviceCourse?.preparationVersion == 1 }

    /** Codex r1 #2: en el mismo tiempo puede haber platillos de antes, que no salen en la hoja de liberar: ésos conservan su «¡MARCHAR!». */
    internal fun hayPorMarchar(course: String?): Boolean =
        _check.value?.items?.any { it.course == course && it.productId != null && it.quantity > 0 && it.serviceCourse?.preparationVersion != 1 } == true ||
            porSincronizarDelTiempo(course).any { it.item.serviceCourse?.preparationVersion != 1 }

    /** "Repetir" del menú por tiempo (Square): duplica los artículos ya
     *  enviados de ese curso como líneas PENDIENTES (nueva ronda). */
    fun repeatCourse(course: String?) {
        if (cuentaCerrada()) return
        val courseItems = _check.value?.items?.filter { it.course == course && it.productId != null }.orEmpty() +
            porSincronizarDelTiempo(course).map { com.avoqado.pos.tables.data.comoRenglonDeLaCuenta(it) }
        if (courseItems.isEmpty()) {
            showMessage("No hay productos en ese tiempo")
            return
        }
        // hz:a9657299:D1: lo que se vende por kilo no se copia con los kilos de antes: cada pieza se pesa otra vez, una tras otra.
        val (porKilo, porPieza) = courseItems.partition { item ->
            item.productId?.let(productsRepository::getProduct)?.soldByWeight ?: (item.weightQuantity != null)
        }
        fun copiar(items: List<OrderDetailItem>) =
            com.avoqado.pos.tables.data.buildRepeatedTableLines(items, productsRepository::getProduct)
                .map { // el de ahora, no el de la ronda vieja
                    val automatico = ponAutomaticos?.para(it, grupoDeLaCuenta)
                    PendingLine(it.copy(automatico = automatico, agregadoEn = horaDeAgregar(automatico)), course)
                }
        val (copies, porPesarOtraVez) = try { copiar(porPieza) to copiar(porKilo) }
        catch (e: IllegalArgumentException) { showError(e.message ?: "Elige el paquete completo desde Combos"); return }
        val orderId = tableSession.current()?.orderId ?: return
        pendingLines = _pending.value + copies
        _selectedCourse.value = course
        kgYaAgregados = null
        val fila = porPesarAhora() + porPesarOtraVez.flatMap { linea ->
            val productId = (linea.item.type as CartItemType.ProductItem).productId
            val producto = productsRepository.getProduct(productId)
                ?: Product(id = productId, name = linea.item.name, priceValue = linea.item.unitPrice / 100.0, soldByWeight = true)
            List(linea.item.quantity) { piezaPorPesar(producto, orderId, linea) }
        }
        _porPesar.value = fila.mapIndexed { i, pieza -> pieza.copy(numero = i + 1, de = fila.size) }
        if (copies.isEmpty()) return
        showMessage(copies.sumOf { it.item.quantity }.let { n -> "${com.avoqado.pos.core.util.Plurales.articulos(n)} ${if (n == 1) "repetido" else "repetidos"} en ${course ?: "Inmediato"}" })
    }

    /** GET sólo para el documento: no acredita el cheque, el draft ni el saldo de cobro. */
    private suspend fun prepararPreCuenta(): OrderDetail? {
        fun reject(reason: String): OrderDetail? { showBlockedReason(reason); return null }
        val session = tableSession.current() ?: return reject(PRE_CUENTA_SIN_LEER)
        val vId = venueId ?: return reject("La cuenta se está actualizando. Intenta en un momento.")
        val epoch = generacion
        val read = checkLoadGeneration
        val revisionAlSalir = tableSession.revisionParaPreCuenta(vId, setOf(session.orderId))
        val ids = tableSession.idsParaPreCuenta(vId, session.orderId)
        fun vigente() = tableSession.contextoActual() == contextoDeSesion && venueId == venueDeSesion && venueId == vId &&
            tableSession.current() == session && generacion == epoch && checkLoadGeneration == read && !hayMutacionEnVuelo &&
            tableSession.revisionParaPreCuenta(vId, ids) == revisionAlSalir
        if (!vigente()) return reject("La cuenta se está actualizando. Intenta en un momento.")
        if (session.isProvisional || revisionAlSalir == null) return reject("Abre esta cuenta para revisar el saldo antes de imprimir la precuenta.")
        if (draftRecoveryFailed) return reject("No se pudo recuperar el saldo completo de esta cuenta. Conéctate y reabre la cuenta antes de imprimir la precuenta; tus productos siguen guardados.")
        val workBefore = try { syncOutbox.trabajoSinResolverDeLaOrden(vId, ids) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
        if (!vigente()) return reject("La cuenta se está actualizando. Intenta en un momento.")
        if (workBefore == null) return reject("No se pudo revisar si esta mesa tiene cambios sin sincronizar. Intenta de nuevo.")
        if (workBefore.intents > 0) return reject(avisoDePreCuentaConCambios(workBefore))
        val detail = repository.getOrderDetail(vId, session.orderId).getOrNull()
        if (detail == null || detail.id != session.orderId) return reject("La cuenta no se pudo leer del servidor: la precuenta sale cuando vuelva la conexión.")
        val work = try { syncOutbox.trabajoSinResolverDeLaOrden(vId, ids + detail.otrasLlaves) } // hz:b7db38c8:D2
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
        if (!vigente()) return reject("La cuenta se está actualizando. Intenta en un momento.")
        motivoParaNoImprimirPreCuenta(true, detail, session.orderId, true, false, work)?.let { return reject(it) }
        return detail
    }

    /** Pre-cuenta on the RECEIPT printer, from its own fresh server read. */
    fun printPreBill() {
        val session = tableSession.current() ?: return
        val printer = printerService.getDefaultPrinter(PrinterRole.RECEIPT) ?: run {
            showBlockedReason("No hay impresora de tickets en esta caja. Agrégala en Más › Impresoras y cajón.")
            return
        }
        viewModelScope.launch {
            val order = prepararPreCuenta() ?: return@launch
            if (tableSession.current() != session) return@launch
            try {
                fun cents(v: Double) = round(v * 100).toInt()
                val subtotal = cents(order.subtotal)
                val balance = order.preBillBalance
                val receipt = ReceiptData(
                    orderNumber = order.orderNumber,
                    orderType = "${session.etiqueta} - PRECUENTA",
                    items = renglonesDelPapel(order),
                    subtotal = subtotal,
                    taxAmount = cents(order.addedTaxAmount),
                    discountAmount = cents(order.discountAmount).coerceIn(0, subtotal.coerceAtLeast(0)).takeIf { it > 0 },
                    discounts = com.avoqado.pos.printing.data.model.descuentosDelTicket(order),
                    total = balance?.orderTotalCents ?: cents(order.total),
                    tipAmount = balance?.tipAmountCents?.takeIf { it > 0 },
                    serviceChargeAmount = cents(order.serviceChargeAmount).takeIf { it > 0 },
                    venueName = secureStorage.venueName ?: "Avoqado",
                    cashierName = null,
                    isPreBill = true,
                    paidAmount = balance?.totalPaidCents,
                    remainingAmount = balance?.remainingBalanceCents,
                )
                printerService.printReceipt(receipt, printer)
                showMessage("Precuenta impresa")
            } catch (e: Exception) {
                showError("No se pudo imprimir: ${com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "desconocido")}")
            }
        }
    }

    // MARK: - Pagar / salir

    /**
     * Flips the session to PAYING with the FRESH check total (the floor
     * snapshot could be stale if another device added items), so the register's
     * PAYING seam seeds and charges exactly what's owed. Returns false when
     * there's nothing to charge.
     */
    /**
     * Saldo del servidor o saldo provisional compartido; las filas de la UI no se suman al cheque.
     *
     * 🔴 Existe porque el botón "Pagar" se habilitaba con este total pero
     * preparePagar() leía `session.totalCents`, que en una mesa PROVISIONAL
     * nace en 0 y nunca se actualiza. Resultado: el botón decía "Pagar $119.00",
     * el mesero tocaba y NO PASABA NADA — sin red no se podía cobrar una mesa.
     * Encontrado en la Sunmi T3 Pro el 2026-07-28.
     */
    // Codex r3 del total de la mesa (19-oct, raíz de la familia): con rondas pintadas que la cuenta todavía no muestra, el número sólo
    // se afirma tras una lectura al día (`loadCheck` la baja al empezar). Y una ronda enviada EN LÍNEA cuenta como confirmada (como iOS).
    // Una ronda guardada sin red en una mesa del servidor todavía no está en su saldo: «Pagar $0.00» mentía (QA 2.24, 14-oct).
    // Cuenta que el servidor la haya CONFIRMADO, no que siga pintada: un renglón separado a otra cuenta deja la tarjeta
    // (la ronda sólo se retira cuando todos sus renglones están en ESTA cuenta) sin ocultar el saldo (auditoría Codex).
    internal val saldoDeMesaConocido: Boolean get() = tableSession.contextoActual() == contextoDeSesion && venueId == venueDeSesion && tableSession.current()?.let { if (it.isProvisional) it.saldoSinRedConocido else saldoSinRedVigente(it) != null ||
        // hz:14c40593:D4: con algo separado que no ha subido, lo leído del servidor no es lo que debe: o lo dice el disco, o no se enseña.
        separados.isEmpty() && leidoVigente(it)?.porSeparacion != true &&
        (!it.requiereLecturaServidor || cuentaAlDiaAqui) && !hayRondaSinConfirmar() && (_queued.value.isEmpty() || cuentaAlDiaAqui) } == true

    /** Llaves de ronda (ADD_ITEMS) que el servidor ya confirmó en esta vida del VM o al reabrir. Estado observable (como
     *  trabajoParaSaldo): la confirmación al reabrir llega DESPUÉS de pintar y la pantalla tiene que enterarse sola. */
    private var rondasConfirmadas by mutableStateOf(emptySet<String>())
    private fun hayRondaSinConfirmar(): Boolean =
        _queued.value.any { linea -> rondasConfirmadas.none { llave -> linea.externalId?.startsWith("sync:$llave:") == true } }

    /** Lo que la pantalla dibuja: la cuenta, lo ya pagado y lo que falta (founder, 19-oct: como «Ya pagado»/«Por pagar» de la
     *  precuenta en papel). `porPagarCents` ES el saldo que se cobra: `payableTotalCents` lo lee de aquí, por las mismas ramas. */
    data class SaldoDeMesa(val totalCents: Int, val pagadoCents: Int, val porPagarCents: Int, val confirmado: Boolean = true,
        /** hz:28d26371:D2: de [totalCents], los cobros por servicio de una mesa sin red, que todavía no tiene cheque que los diga. */
        val cargosCents: Int = 0) {
        /** Lo que se dibuja con lo sin mandar encima. Un sobrepago cubre primero lo sin mandar: el servidor deja el restante en 0
         *  y sumarle lo sin mandar haría que Total − Ya pagado ≠ Por pagar (Codex r1, 19-oct). */
        fun conSinMandar(sinMandarCents: Int) = copy(
            totalCents = totalCents + sinMandarCents,
            porPagarCents = (porPagarCents + sinMandarCents - (pagadoCents - totalCents).coerceAtLeast(0)).coerceAtLeast(0),
        )
        companion object { fun soloSaldo(cents: Int) = SaldoDeMesa(cents, 0, cents) }
    }

    val saldoDeMesa: SaldoDeMesa
        get() {
            val session = tableSession.current()
            val fromCheck = _check.value?.takeIf { it.id == session?.orderId }?.let(::saldoDelCheque) ?: SaldoDeMesa.soloSaldo(0)
            // D5 · B2b (piloto): sin la cuenta al día, la mesa del servidor se ve con el saldo con el que se cobraría sin internet.
            session?.let { saldoSinRedVigente(it) }?.let { return SaldoDeMesa(it.rondasCents, it.cobradoCents, it.porPagarCents) }
            if (session?.isProvisional == true) {
                // Se lee ANTES de salir: así la pantalla se entera sola cuando el saldo se rearma de disco (B2a).
                val work = trabajoParaSaldo?.takeIf { it.first == venueId && it.second == session.idsDeLaOrden }?.third
                if (!session.saldoSinRedConocido) return SaldoDeMesa.soloSaldo(0)
                // Antes de leer disco se conserva el último saldo conocido; el toque siempre vuelve a consultar.
                return work?.let {
                    SaldoDeMesa(session.valorRondasSinRedCents, it.cobradoEnColaCents,
                        Math.subtractExact(session.valorRondasSinRedCents, it.cobradoEnColaCents).coerceAtLeast(0), cargosCents = session.cargosSinRedCents)
                } ?: SaldoDeMesa.soloSaldo(session.totalCents)
            }
            return if (_check.value?.id == session?.orderId) fromCheck else SaldoDeMesa.soloSaldo(if (!vioCambios) session?.totalCents ?: 0 else 0)
        }

    val payableTotalCents: Int get() = saldoDeMesa.porPagarCents

    /** 9b (`hz:e5ee98bc:D13`): la mesa abierta sin internet ya se cobró aquí y su efectivo espera en la cola: no se ofrece «Pagar». */
    internal val cuentaCobradaAqui: Boolean get() = motivoCobradaAqui != null

    /**
     * El aviso del botón «Ya pagada» al ABRIR la pantalla: la misma verdad que usa el toque (B3 C1). B2a: el disco. B2b: foto + lo
     * propio cubre la cuenta; o, sin foto, hay efectivo propio de la orden en la cola (el toque diría lo mismo y no deja cobrar).
     */
    internal val motivoCobradaAqui: String? get() = tableSession.current()?.let { s ->
        when {
            // D59 (Codex r2): la cuenta del servidor ya viene pagada (la cobraron en la terminal): el botón dice «Ya pagada».
            _check.value?.let { it.id == s.orderId && it.paymentStatus.equals("PAID", ignoreCase = true) } == true -> MESA_YA_PAGADA
            s.isProvisional && saldoDeMesaConocido && saldoDeMesa.porPagarCents <= 0 &&
                trabajoParaSaldo?.takeIf { it.first == venueId && it.second == s.idsDeLaOrden }?.third?.tipos
                    ?.contains(com.avoqado.pos.core.data.sync.SyncIntentTypes.PAY_CASH) == true -> CUENTA_COBRADA_AQUI
            // D5 · B2b: la mesa del servidor cobrada aquí sin internet, con su efectivo en la cola.
            saldoSinRedVigente(s)?.let { it.hayCobro && it.porPagarCents <= 0 } == true -> CUENTA_COBRADA_AQUI
            estadoSinRedVigente(s) == SaldoSinRed.EnGris(COBRO_AQUI_SIN_SUBIR) -> COBRO_AQUI_SIN_SUBIR
            else -> null
        }
    }

    /** hz:14c40593:D4: una separación de esta cuenta, o la que la creó, todavía no sube: la barra de la mesa lo dice. */
    internal val separacionPorSincronizar: Boolean get() =
        tableSession.current()?.let { if (it.isProvisional) tieneSeparacion else leidoVigente(it)?.porSeparacion == true } == true

    /**
     * A3 (ensayo del 16-nov, `hz:033d44ca:D9`): por qué «Pagar» sigue en gris cuando aquí no se ve ningún cargo. Con el piloto, si la
     * cuenta no se pudo leer y la tomó otra tablet (su saldo sin red está en gris por eso), se dice: esa tablet SÍ la puede cobrar sin
     * internet. Lo demás, el aviso de siempre ([motivoSinArticulos]). Sólo cambia el texto: el botón sigue en gris igual.
     */
    internal fun motivoParaNoPagarSinCargos(cargando: Boolean): String {
        val s = tableSession.current()
        if (s != null && !cuentaCompletaAqui && !cargando && estadoSinRedVigente(s) == SaldoSinRed.EnGris(TOMADA_EN_OTRA_TABLET) &&
            otraTabletLeAgrego(s)) return TOMADA_EN_OTRA_TABLET
        return motivoSinArticulos(cuentaCompletaAqui, cargando)
    }

    /**
     * Codex r1 #3: `tomadaAqui` se prende al MANDAR una ronda, no al abrir la mesa. Si esta tablet la abrió y todavía no le mandó nada,
     * el saldo sin red también dice «la tomó otra tablet», y sería falso. Sólo se dice con prueba de que otra le agregó algo: el plano
     * la trae con importe, o la última cuenta leída de ESTA orden tiene renglones. Sin prueba, el aviso de que no vio la cuenta completa.
     */
    private fun otraTabletLeAgrego(s: TableSession.Active): Boolean =
        s.totalCents > 0 || _check.value?.takeIf { it.id == s.orderId }?.items?.isNotEmpty() == true

    /** El motivo gris del saldo sin red, sin afirmar «otra tablet» sin prueba ([otraTabletLeAgrego]). */
    private fun motivoGrisHonesto(s: TableSession.Active, motivo: String): String =
        if (motivo == TOMADA_EN_OTRA_TABLET && !otraTabletLeAgrego(s)) SIN_CUENTA_COMPLETA else motivo

    private val hayConexionParaPagar: Boolean
        get() = connectivityMonitor.isConnected.value && !connectivityMonitor.sinRespuesta.value

    internal fun registrarAbonoLegacy(completion: PaymentCompletion) {
        val vId = venueId ?: return
        val entradas = tableSession.entradasActuales()
        val s = tableSession.current() ?: return
        if (vId != venueDeSesion || tableSession.contextoActual() != contextoDeSesion ||
            completion.orderId !in s.idsDeLaOrden || completion.saldoConfirmado != null || completion.remainingBalanceCents <= 0) return
        val releer = !s.isProvisional && completion.parteEnCola == null && completion.colaDelCobro == null
        if (!tableSession.startIfCurrent(s.copy(totalCents = completion.remainingBalanceCents, serviceChargeCents = 0,
                requiereLecturaServidor = releer || s.requiereLecturaServidor), s, vId, contextoDeSesion, entradas)) return
        // hz:14c40593:D4 (A12): su tarjeta en el plano, si el cobro fue por la cola de mesas (con red manda el saldo del SERVIDOR). El cobro ya
        // está guardado: si el disco no deja, al volver la red lo corrige el SERVIDOR.
        if (s.isProvisional || s.cobroSinRed) viewModelScope.launch {
            val falta = completion.remainingBalanceCents
            val saldo = com.avoqado.pos.tables.data.SaldoDeLaCuenta(s.totalCents / 100.0, (s.totalCents - falta) / 100.0, falta / 100.0)
            runCatching { repository.importePorSincronizar(vId, completion.orderId.orEmpty(), saldo) }
        }
        if (releer) {
            fotos?.invalidar(vId, s.orderId)
            marcarCambio()
        }
    }

    internal fun cerrarCobroDeMesa() {
        cobroDeLaMesa.abierto = false
        cobroDeLaMesa.dividiendo = false
        cobroDeLaMesa.reparto = SplitConfig()
        cobroDeLaMesa.ultimoPago = null
        cobroDeLaMesa.olvidarDecisionSinCobro()
        if (venueId != venueDeSesion || tableSession.contextoActual() != contextoDeSesion) return
        tableSession.cambiar { it.copy(mode = TableSession.Mode.ORDERING) }
        loadCheck()
    }

    /**
     * hz:9520ac8a:D2 (Codex r6 #2, decisión del 9-dic: «lo que sea mejor y no dé problemas después»): el cobro no arranca mientras un
     * cupón se valida (fijaría el importe de antes del cupón, p. ej. 2 × $50 con la cuenta ya en $80), y el cupón no sale mientras el
     * cobro se prepara o está abierto ([applyCoupon]). Espera de ≈1 s para el MESERO; ningún importe viejo llega a la terminal.
     */
    suspend fun preparePagar(saldoConfirmadoCents: Int? = null): Boolean {
        if (_aplicandoCupon.value) { showBlockedReason(CUPON_VALIDANDOSE); return false }
        // hz:4df35876:D1: lo que se tocó antes de salir y volver a entrar puede bajar la cuenta: como si la pantalla no se hubiera cerrado.
        if (venueId?.let { v -> tableSession.current()?.let { repository.hayAlgoEnElAire(v, it.idsDeLaOrden) } } == true) {
            showBlockedReason(CUENTA_SE_ACTUALIZA)
            return false
        }
        preparandoCobro++
        try {
            return prepararElCobro(saldoConfirmadoCents)
        } finally {
            preparandoCobro--
        }
    }

    // MARK: - hz:fa553db3:D1 · cobrar con un tiempo sin liberar

    private var releyendoLoRetenido: Job? = null

    private fun llevaTiempos(): Boolean = _check.value?.items?.any { it.serviceCourse.seRetiene() } == true ||
        _queued.value.any { it.item.serviceCourse.seRetiene() }

    /**
     * [guardarPreparacionParaSinRed] sólo baja la preparación cuando cambian los productos. Con el vigía de 10 s, y sólo mientras este
     * aparato crea que queda algo retenido, se vuelve a bajar: la cocina u otra caja pudo liberarlo. Y si esa bajada falló, se repite:
     * sin ella este aparato no sabe qué falta liberar. «Pagar» no la espera ([avisarSinLiberar] dice la única excepción).
     */
    internal fun releerLoRetenido() {
        val cocina = preparacion ?: return
        val vId = venueId ?: return
        val s = tableSession.current()?.takeIf { puedeReleerSola(it) } ?: return
        if (releyendoLoRetenido?.isActive == true || !hayConexionParaPagar || !llevaTiempos()) return
        if (preparacionPedida == null) _check.value?.takeIf { it.id == s.orderId }?.let { return guardarPreparacionParaSinRed(vId, it) }
        releyendoLoRetenido = viewModelScope.launch {
            val queda = try { cocina.sinLiberarEnElAparato(vId, s.orderId).isNotEmpty() }
                catch (e: CancellationException) { throw e } catch (_: Exception) { false }
            if (queda) cocina.guardarParaSinRed(vId, s.orderId)
        }
    }

    /**
     * Antes de cobrar: si queda algo «En espera de liberar», abre el aviso y contesta `true` (el cobro espera lo que elija la cajera).
     * Sólo lee el aparato y a lo más [ESPERA_SIN_LIBERAR_MS]; si no se puede leer, `false`: se cobra como siempre. Sin nada a la vista y con la
     * cuenta recién llegada (la mandó otra tablet, lo de cocina viene detrás), le da ese mismo tiempo a que llegue.
     */
    internal suspend fun avisarSinLiberar(paraDividir: Boolean = false): Boolean {
        preparandoCobro++
        try { return quedaSinLiberar(paraDividir) } finally { preparandoCobro-- }
    }

    private suspend fun quedaSinLiberar(paraDividir: Boolean): Boolean {
        var aviso = leerSinLiberar(paraDividir) ?: return false
        val enCamino = bajandoPreparacion?.takeIf { it.isActive && aviso.filas.isEmpty() && llevaTiempos() }
        if (enCamino != null) {
            withTimeoutOrNull(ESPERA_SIN_LIBERAR_MS) { enCamino.join() }
            aviso = leerSinLiberar(paraDividir) ?: return false
        }
        if (cobroDeLaMesa.yaDecidio(aviso.llaves)) return false
        cobroDeLaMesa.avisoSinLiberar = aviso
        ponerAlDiaElAvisoSinLiberar()
        return true
    }

    /** @return lo que falta liberar ahora (sin [AvisoSinLiberar.filas], nada); `null` si no se pudo leer. */
    private suspend fun leerSinLiberar(paraDividir: Boolean): AvisoSinLiberar? {
        val cocina = preparacion ?: return null
        val vId = venueId ?: return null
        val s = tableSession.current() ?: return null
        // Sin tiempos en la cuenta (o si otra caja anuló el último) no falta nada, y no se lee.
        if (!llevaTiempos()) return AvisoSinLiberar(emptyList(), puedeLiberar = false, paraDividir = paraDividir)
        val retenidas = try { withTimeoutOrNull(ESPERA_SIN_LIBERAR_MS) {
            cocina.sinLiberarEnElAparato(vId, s.orderId) { recienMandado.values.flatten().filter { it.orderId == s.orderId } }
        } } catch (e: CancellationException) { throw e } catch (_: Exception) { null } ?: return null
        if (venueId != vId || tableSession.current()?.orderId != s.orderId) return null
        // Lo guardado puede ser de antes de que otra caja anulara o cambiara un producto: sólo cuenta lo que la cuenta todavía trae, y lo que
        // sigue por subir.
        val items = _check.value?.takeIf { it.id == s.orderId }?.items
        val filas = if (items == null) retenidas else retenidas.filter { f -> when {
            f.orderItemId != null -> items.any { it.id == f.orderItemId }
            f.draftRoundKey == null && f.externalId != null -> items.any { it.externalId == f.externalId && it.quantity == f.quantity }
            else -> true
        } }
        // La mesa de otro mesero se puede cobrar (`tables:pay-any`), pero el SERVIDOR no acepta liberar en ella.
        val puede = cocina.can(com.avoqado.pos.kds.domain.PreparationAction.RELEASE) && !readOnlyCheck.value
        val hayQueLiberar = gruposParaLiberar(filas).isNotEmpty()
        return AvisoSinLiberar(filas, puedeLiberar = puede && hayQueLiberar, paraDividir = paraDividir,
            // Quien sí puede liberar lee por qué todavía no (p. ej. su ronda apenas se confirma), no que le avise a otro mesero.
            error = if (puede && !hayQueLiberar) filas.firstNotNullOfOrNull { it.unavailableReason } else null)
    }

    /**
     * Mientras la ventana diga por qué no se libera (la ronda se confirma, el aparato no lo pudo guardar) se vuelve a leer: al enseñarlo y
     * al llegar la cuenta, hasta que dos lecturas digan lo mismo. Así no se queda en gris con un motivo que ya pasó.
     * @param fallo lo que falló al guardar: se sigue diciendo, y se puede intentar otra vez.
     */
    private fun ponerAlDiaElAvisoSinLiberar(fallo: String? = null) {
        val abierto = cobroDeLaMesa.avisoSinLiberar?.takeIf { !it.liberando && it.error != null } ?: return
        viewModelScope.launch {
            val nuevo = leerSinLiberar(abierto.paraDividir)?.let { it.copy(error = it.error ?: fallo) } ?: return@launch
            if (cobroDeLaMesa.avisoSinLiberar !== abierto || nuevo == abierto) return@launch
            // Si ya no falta nada (otra caja lo liberó o lo anuló), se cierra.
            cobroDeLaMesa.avisoSinLiberar = nuevo.takeIf { it.filas.isNotEmpty() }
            ponerAlDiaElAvisoSinLiberar(fallo)
        }
    }

    /** «Cobrar sin liberar». @return el aviso decidido, para seguir con el cobro; `null` si ya no había aviso (doble toque). */
    internal fun cobrarSinLiberar(): AvisoSinLiberar? {
        val aviso = cobroDeLaMesa.avisoSinLiberar?.takeIf { !it.liberando } ?: return null
        cobroDeLaMesa.avisoSinLiberar = null
        cobroDeLaMesa.decidir(aviso.llaves)
        return aviso
    }

    /**
     * «Liberar y cobrar»: la liberación queda en la cola de este aparato ANTES de abrir el cobro (si la app muere después, sale igual al
     * volver) y no se espera al SERVIDOR: si la rechaza, el cobro sigue. Si ni el aparato la pudo guardar, el aviso lo dice y deja intentar
     * otra vez o «Cobrar sin liberar»; si tarda más de [ESPERA_LIBERAR_MS], el cobro sigue y se termina de guardar aparte. @return el aviso
     * decidido, para seguir con el cobro; `null` si no hay que seguir.
     */
    internal suspend fun liberarYCobrar(): AvisoSinLiberar? {
        val aviso = cobroDeLaMesa.avisoSinLiberar?.takeIf { it.puedeLiberar && !it.liberando } ?: return null
        cobroDeLaMesa.avisoSinLiberar = aviso.copy(liberando = true)
        var error: String? = null
        var contestadas = aviso.llaves // si el disco no contesta a tiempo; si contesta, sólo lo que de verdad salió
        try {
            val mesa = tableSession.current()
            // Girar el aparato o salir de la mesa no la corta a la mitad.
            val guardando = viewModelScope.async(NonCancellable) {
                val letrero = mesa?.let { letreroDeCocina(it) } // aquí dentro: también espera al disco (Codex r6 #3)
                // Con la ventana abierta la ronda se pudo confirmar u otra caja liberar: de lo que la ventana enseñó, sale lo que falta AHORA.
                // Lo que otra caja mandó mientras tanto no se libera sin enseñarlo: al seguir con el cobro sale su aviso.
                val filas = leerSinLiberar(aviso.paraDividir)?.filas?.filter { it.urgencyProductKey in aviso.llaves } ?: aviso.filas
                guardarLiberacion(filas, letrero).also { contestadas = filas.map { it.urgencyProductKey }.toSet() }
            }
            error = withTimeoutOrNull(ESPERA_LIBERAR_MS) { guardando.await() }
        } finally {
            cobroDeLaMesa.avisoSinLiberar = error?.let { aviso.copy(puedeLiberar = false, error = it) }
        }
        if (error != null) { ponerAlDiaElAvisoSinLiberar(error); return null }
        cobroDeLaMesa.decidir(contestadas)
        return aviso
    }

    /** [letrero]: lo que dice la hoja «LIBERAR» de la cocina. @return por qué algo se quedó sin liberar, o `null`. */
    private suspend fun guardarLiberacion(filas: List<com.avoqado.pos.kds.domain.PreparationLine>, letrero: LetreroDeCocina?): String? {
        val cocina = preparacion ?: return null
        val vId = venueId ?: return LIBERAR_NO_SE_PUDO
        val grupos = gruposParaLiberar(filas)
        var error: String? = if (grupos.sumOf { it.size } == filas.size) null else filas.firstNotNullOfOrNull { it.unavailableReason } ?: LIBERAR_INCOMPLETO
        for (grupo in grupos) {
            try { cocina.act(vId, grupo, com.avoqado.pos.kds.domain.PreparationAction.RELEASE, grupo.first().preparation.HELD, letrero = letrero) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = com.avoqado.pos.kds.presentation.textoDeCocina(e, LIBERAR_NO_SE_PUDO) }
        }
        return error
    }

    /** Cobros de esta cuenta preparándose ahora ([avisarSinLiberar], [preparePagar]): el cupón no sale ni se cambia de cuenta mientras tanto. */
    private var preparandoCobro = 0
    /**
     * 🔴 DINERO (hz:f240839f:D18): el toque es de la cuenta que la pantalla enseña. Si la activa ya es otra y la pantalla aún no se entera, o está
     * por cambiar sola ([cambiaraDeCuenta]), no se cobra ni se divide. Sin cuenta activa, sigue: [preparePagar] dice por qué.
     */
    fun esLaCuentaALaVista(vista: TableSession.Active?): Boolean {
        val activa = tableSession.current() ?: return true
        if (!_cambiaraDeCuenta.value && (vista == null || activa.idsDeLaOrden.any { it in vista.idsDeLaOrden })) return true
        showBlockedReason(CUENTA_SE_ACTUALIZA)
        return false
    }

    /** Del toque en «Pagar» o «En partes iguales» a que se cierra el cobro: preparándose, su aviso, «Dividir importe» y el cobro mismo. */
    private val seEstaCobrando get() = cobroDeLaMesa.run { preparandoCobro > 0 || avisoSinLiberar != null || dividiendo || abierto }

    private suspend fun prepararElCobro(saldoConfirmadoCents: Int?): Boolean {
        // B3 (visto 1): la cuenta ya se cerró (su cobro y su liberación subieron) con la pantalla abierta: se dice, no se calla.
        if (cuentaCerrada()) return false
        if (tableSession.contextoActual() != contextoDeSesion || venueId != venueDeSesion) {
            showBlockedReason("Esta cuenta ya no es la que está abierta en este aparato: vuelve a abrir la mesa para cobrarla.")
            return false
        }
        if (draftRecoveryFailed) { showBlockedReason(SALDO_NO_RECUPERADO); return false }
        // D5 · B2a: una mesa abierta sin internet se cobra SIEMPRE con el número de disco (borrador ↔ cola), se haya reiniciado
        // o no la app. El de memoria ya no decide (Codex b2a-r2: un camino que cambia la cola sin avisar lo dejaba viejo).
        val saldoProvisional = if (tableSession.current()?.isProvisional == true) saldoSinRedDeDisco() else null
        if (saldoProvisional is SaldoSinRed.EnGris && !hayConexionParaPagar) {
            showBlockedReason(saldoProvisional.motivo)
            return false
        }
        val deDisco = saldoProvisional as? SaldoSinRed.Conocido
        val session = tableSession.current() ?: return false
        if (session.isProvisional != (saldoProvisional != null)) { showBlockedReason(CUENTA_SE_ACTUALIZA); return false }
        val vId = venueId
        val epoch = generacion
        val read = checkLoadGeneration
        val enLinea = hayConexionParaPagar
        val trabajo = leerTrabajo(session)
        val cobrosEnCola = if (session.isProvisional && !enLinea) null else cobrosEnColaDeCobros(session)
        val aviso = if (enLinea) avisoDeColasDeLaMesa(vId, session, trabajo, cobrosEnCola?.first) else null
        if (tableSession.contextoActual() != contextoDeSesion || venueId != vId || tableSession.current() != session ||
            generacion != epoch || checkLoadGeneration != read || hayConexionParaPagar != enLinea) {
            showBlockedReason(if (tableSession.current() == null) CUENTA_CERRADA else CUENTA_SE_ACTUALIZA)
            return false
        }
        if (enLinea) {
            if (aviso != null) {
                if (vId != null) mostrarAvisoDeColas(vId, session, aviso) else showBlockedReason(aviso)
                if (aviso == MESA_COBRO_SIN_SINCRONIZAR) paymentSyncService?.syncNow()
                if (saldoConfirmadoCents == null && !session.isProvisional && !hayMutacionEnVuelo) loadCheck()
                return false
            }
            // La fila puede haber cambiado antes de que Room avise; ningún toque abre con el saldo que la excluía.
            if (vId != null && vigilanciaDeColas?.isActive == true) {
                releerTrasSubirElPago(vId, session)
                return false
            }
        }
        if (saldoProvisional is SaldoSinRed.EnGris) { showBlockedReason(saldoProvisional.motivo); return false }
        if (saldoConfirmadoCents != null && (session.isProvisional || !enLinea || saldoConfirmadoCents <= 0)) {
            showBlockedReason(CUENTA_SE_ACTUALIZA)
            return false
        }
        // D5 · B2b: con el piloto, la mesa del servidor que no se puede cobrar en línea se cobra con su saldo sin red (o dice por qué no).
        val motivo = motivoParaNoCobrarLaMesa(session.isProvisional, _check.value, session.orderId, cuentaAlDiaAqui || saldoConfirmadoCents != null,
            hayMutacionEnVuelo, vioCambios, trabajo, enLinea || pilotoSinRed) // el piloto cobra con su foto, no con el importe del plano (Codex r7 #4)
        // D59: pagada en el servidor no se cobra ni con el saldo sin red (su texto diría «cobrada aquí, falta subirla»).
        if (motivo != null && (motivo == MESA_YA_PAGADA || saldoConfirmadoCents != null)) { showBlockedReason(motivo); return false }
        var sinRed: SaldoSinRed.Conocido? = null
        // D19 (Codex r3 #2): con la cuenta del servidor releyéndose, «no al día» todavía no es «sin red»: el camino sin red no se fija
        // antes de que conteste esa lectura (si contesta bien, el cobro de siempre; si no, éste). Sólo si esta pantalla ya la había leído:
        // al entrar sin red (nunca leída) el piloto cobra como siempre, sin esperar a que venza la petición. Y a lo más
        // [ESPERA_DE_LA_RELECTURA_MS] (Codex r4): la petición no tiene plazo total, y un cuerpo que gotea no puede trabar el efectivo.
        if (motivo != null && (pilotoSinRed || "SPLIT_ORDER" in trabajo?.tipos.orEmpty()) && !session.isProvisional && _isLoadingCheck.value &&
            chequeLeidoEn == venueId?.let { it to session.orderId } && relojMs() - lecturaEnVueloDesdeMs < ESPERA_DE_LA_RELECTURA_MS) {
            showBlockedReason(CUENTA_SE_ACTUALIZA)
            return false
        }
        if (motivo != null) {
            val leido = if (!session.isProvisional && trabajo != null && !hayMutacionEnVuelo && vId != null) leerSaldoSinRed(vId, session) else null
            val saldo = leido?.saldo
            // La decisión pegada a la acción: de aquí a `ponerACobrar` ya no hay suspensión.
            val vigente = tableSession.contextoActual() == contextoDeSesion && venueId == vId && tableSession.current() == session &&
                generacion == epoch && checkLoadGeneration == read && !hayMutacionEnVuelo
            if (leido != null && vigente) saldoSinRedDelServidor = leido
            sinRed = (saldo as? SaldoSinRed.Conocido)?.takeIf { vigente && !(it.hayCobro && it.porPagarCents <= 0) }
            // B3 C7: una cuenta en $0 (cortesía total) sin internet no se cierra aquí: dice su razón, como los demás grises.
            if (sinRed != null && sinRed.porPagarCents <= 0) { showBlockedReason(CUENTA_EN_CERO_SIN_RED); return false }
            if (sinRed == null) {
                // hz:14c40593:D14: sin internet la cola de COBROS también se leyó. Si ya guarda dinero de esta cuenta, se dice eso (como con
                // internet, y se quita solo al subir) y no «no se pudo confirmar el saldo»: la CAJERA no sabía que ya se había cobrado. Con el
                // saldo conocido o con un cambio rechazado manda lo de abajo.
                val porLaCola = if (saldo is SaldoSinRed.Conocido || trabajo?.rechazados != 0) null else when (cobrosEnCola?.first) {
                    EfectivoDelPedido.POR_REVISAR -> MESA_COBRO_POR_REVISAR
                    EfectivoDelPedido.EN_COLA -> MESA_COBRO_SIN_SINCRONIZAR
                    else -> null
                }
                if (porLaCola != null && vId != null) mostrarAvisoDeColas(vId, session, porLaCola) else showBlockedReason(when {
                    tableSession.current() == null -> CUENTA_CERRADA
                    saldo == null || trabajo?.rechazados != 0 -> motivo
                    saldo is SaldoSinRed.EnGris -> motivoGrisHonesto(session, saldo.motivo)
                    !vigente -> CUENTA_SE_ACTUALIZA
                    else -> CUENTA_COBRADA_AQUI
                })
                // «Vuelve a intentarlo» tiene que ser cierto: sin saldo fresco, el toque vuelve a pedir la cuenta.
                if (!session.isProvisional && !cuentaAlDiaAqui && !hayMutacionEnVuelo) loadCheck()
                return false
            }
        }
        // D45: con la cuenta al día (no la del piloto), un cobro de esta cuenta en la cola de COBROS todavía no está en ella.
        if (saldoConfirmadoCents == null && motivo == null && !session.isProvisional) motivoPorCobroEnColaDeCobros(cobrosEnCola?.first, cobrosEnCola?.second,
            firmaDeCobrosDeLaLectura)?.let { texto ->
            showBlockedReason(texto)
            if (!hayMutacionEnVuelo) loadCheck()
            return false
        }
        if (session.isProvisional && session.valorRondasSinRedCents < 0) {
            showBlockedReason(IMPORTE_RONDA_FUERA_DE_LIMITE)
            return false
        }
        // 9b (`hz:e5ee98bc:D13`): su efectivo ya está en la cola y no falta nada. Otro «Pagar» (la «cortesía» de $0 de abajo) lo
        // rechazaba el SERVIDOR al subir («Order is already paid») y dejaba una operación por revisar de una cortesía que no hubo.
        if (deDisco != null && deDisco.hayCobro && deDisco.porPagarCents <= 0) {
            showBlockedReason(CUENTA_COBRADA_AQUI)
            return false
        }
        // Codex b2a-r3 #1: la decisión pegada a la acción. Si el acuse de la apertura la promovió en disco durante `leerTrabajo`, ya
        // es B2b. De aquí a `ponerACobrar` no hay suspensión.
        if (deDisco != null && (vId == null || !sinPromoverEnDisco(vId, session))) {
            showBlockedReason(SALDO_NO_RECUPERADO)
            return false
        }
        val checkDeLaSesion = _check.value?.takeIf { it.id == session.orderId }
        // La provisional cobra lo de disco; la del servidor, el saldo que ya leyó leerTrabajo (CTA y cobro, la misma fuente). Sin
        // red y con el piloto (B2b), la foto + lo propio posterior.
        val totalCents = saldoConfirmadoCents ?: deDisco?.porPagarCents ?: sinRed?.porPagarCents ?: payableTotalCents
        // Sólo el cheque leído aquí, sin abonos, acredita separar su cargo; nunca el respaldo del plano.
        val cargoDeLaCuenta = checkDeLaSesion
            ?.takeIf { saldoConfirmadoCents == null && !session.isProvisional && cuentaAlDiaAqui && it.payments.none { p -> p.status == "COMPLETED" } }
            ?.let { round(it.serviceChargeAmount * 100) }
            ?.takeIf { it.isFinite() && it >= 0 && it <= totalCents.toDouble() }?.toInt()
            // hz:28d26371:D2: una mesa sin red no tiene cheque; sus cobros por servicio los dice el disco.
            // Con un abono también: así el ticket del resto no se confunde con la cuenta entera (abono = cobro).
            ?: deDisco?.cargosCents ?: 0
        // D4 (mesas40): «Atendió» del ticket = el mesero dueño de la cuenta. Ronda 2 de Codex: si hay detalle de ESTA cuenta,
        // manda él, también cuando dice que no tiene mesero (asignación quitada); el nombre guardado sólo si falta el detalle.
        val meseroDeLaCuenta = if (checkDeLaSesion != null) checkDeLaSesion.waiter?.name?.takeIf { it.isNotBlank() } else session.meseroNombre
        // hz:14c40593:D4 (A10): la de la lectura de la que sale [totalCents]. El saldo que dijo la respuesta de un pago no viene de ella.
        val versionVista = checkDeLaSesion?.version.takeIf { saldoConfirmadoCents == null }
        // hz:14c40593:D4: una cuenta separada sin red también es sólo efectivo y manda cuánto creía este aparato que debía.
        val porLaCola = sinRed != null || session.isProvisional && tieneSeparacion
        // H71: de dónde salió [sinRed] (se guardó arriba, sin suspensión en medio).
        val porSeparacion = sinRed != null && saldoSinRedDelServidor?.porSeparacion == true

        // 🔴 DINERO (hz:f240839f:D18): su efectivo puede subir y cerrarla en otro hilo desde que se revisó arriba. Se compara al escribir:
        // `start` a secas revivía la cuenta cerrada y el cobro abría.
        fun ponerACobrar(cobrando: TableSession.Active): Boolean {
            if (vId != null && tableSession.startIfCurrent(cobrando, session, vId, contextoDeSesion, tableSession.entradasActuales())) return true
            showBlockedReason(if (tableSession.current() == null) CUENTA_CERRADA else CUENTA_SE_ACTUALIZA)
            return false
        }

        if (totalCents <= 0) {
            val articulos = (checkDeLaSesion?.items?.sumOf { it.quantity } ?: 0) +
                _queued.value.sumOf { it.item.quantity }
            val totalDelCheque = checkDeLaSesion?.let { round(it.total * 100).toInt() } ?: 0
            when {
                // 🔴 Ninguno de estos tres dice ya "no tiene cargos" a lo bruto.
                // Ese texto era falso en DOS de los tres casos, y el mesero se
                // quedaba sin saber qué hacer.
                articulos <= 0 -> showBlockedReason(motivoParaNoPagarSinCargos(_isLoadingCheck.value))
                totalDelCheque > 0 ->
                    // Tiene cargos y su total NO es 0: el saldo llegó a 0 porque
                    // YA se pagó. Ofrecer "Pagar" aquí termina en un rechazo del
                    // server ("Order is already paid") que no explica nada.
                    // D68 #6: si el SERVIDOR ya liberó la mesa (el plano la trae libre), no se pide liberarla otra vez.
                    showBlockedReason(textoDeCuentaYaPagada(floorTables.value.firstOrNull { it.id == session.tableId }, session.isProvisional))
                else -> {
                    // Cortesía al 100% (o descuento que se come el total): SÍ se
                    // cobra, y cobrar $0 es justo lo que la cierra. Anularla no
                    // es equivalente: el producto salió del almacén y la
                    // cortesía tiene que quedar registrada como venta en $0.
                    return ponerACobrar(session.copy(mode = TableSession.Mode.PAYING, totalCents = 0, serviceChargeCents = 0,
                        meseroNombre = meseroDeLaCuenta, cobroSinRed = porLaCola, versionVista = versionVista))
                }
            }
            return false
        }

        // D5 · B1/B2b: `cobroSinRed` se prende AQUÍ, antes de abrir el cobro: su efectivo va por la cola de mesas con `orderId`.
        return ponerACobrar(session.copy(mode = TableSession.Mode.PAYING, totalCents = totalCents, serviceChargeCents = cargoDeLaCuenta,
            meseroNombre = meseroDeLaCuenta, cobroSinRed = porLaCola, versionVista = versionVista, cobroPorSeparacion = porSeparacion))
    }

    /** Leaves the screen back to the floor plan. Pending lines die with it —
     *  the caller confirms with the user first when any exist. */
    fun exitToFloor(): Boolean {
        if (hayMutacionEnVuelo) { showBlockedReason("La cuenta se está actualizando. Intenta en un momento."); return false }
        // B3 (visto 1): si la cuenta ya se cerró (acuse de su cobro y de su liberación), no hay nada que estacionar: «atrás» funciona.
        val current = tableSession.current() ?: run { pendingLines = emptyList(); return true }
        val scopedVenue = venueDeSesion ?: return false
        if (venueId != scopedVenue || tableSession.contextoActual() != contextoDeSesion || !tableSession.estacionar(scopedVenue, current)) return false
        pendingLines = emptyList()
        return true
    }
}
