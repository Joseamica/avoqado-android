package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.core.domain.PlanTier
import com.avoqado.pos.giftcards.domain.aFoto
import com.avoqado.pos.giftcards.domain.aCartState
import com.avoqado.pos.loyalty.data.versionSiEsCombo
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.areatickets.data.tieneAbono
import com.avoqado.pos.areatickets.data.AreaTicketCheckout
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.areatickets.data.moneyToCents
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.PasadaConSello
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.util.formatMoney

import com.avoqado.pos.payment.data.DesenlacePagarDespues
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.pos.data.ActiveCartState
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.soloVendedores
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.StaffMember
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.AutorizacionDeCuenta
import com.avoqado.pos.pos.data.model.CambioDePrecio
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.DescuentoCongelado
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.aplicarCambiosDePrecio
import com.avoqado.pos.pos.data.model.avisoDeCambioDePrecio
import com.avoqado.pos.pos.data.model.avisoDeCategoriaDesactivada
import com.avoqado.pos.pos.data.model.parecidoACodigo
import com.avoqado.pos.pos.data.model.coincidenciasDeLaLectura
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.data.model.Promotion
import com.avoqado.pos.pos.data.model.SavedCart
import com.avoqado.pos.pos.data.model.SavedCartItem
import com.avoqado.pos.pos.data.model.conDescuento
import com.avoqado.pos.pos.data.model.SavedModifier
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.data.model.buildOrderItemRequests
import com.avoqado.pos.pos.data.model.pedidoDelAlta
import com.avoqado.pos.pos.domain.agregarOJuntar
import com.avoqado.pos.pos.presentation.product.variantes.Familia
import com.avoqado.pos.pos.presentation.product.variantes.ResultadoDeBusqueda
import com.avoqado.pos.pos.presentation.product.variantes.buscarEnCatalogo
import com.avoqado.pos.pos.presentation.product.variantes.familiasDe
import com.avoqado.pos.pos.presentation.promotions.importesDePromocion
import com.avoqado.pos.pos.presentation.promotions.opcionesElegidas
import com.avoqado.pos.pos.presentation.promotions.unitarioDePromocion
import com.avoqado.pos.referrals.domain.model.ReferidoDeLaVenta
import com.avoqado.pos.referrals.domain.model.ValidationResult as ReferralValidationResult
import com.avoqado.pos.referrals.domain.usecase.ValidateReferralUseCase
import com.avoqado.pos.referrals.presentation.ReferralCaptureUiState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject
import com.avoqado.pos.core.util.aCentavos

/** D14: la misma etiqueta coincide con dos productos según cómo esté configurada la pistola. */
fun avisoDeCodigoDoble(delAparato: String, enIngles: String) =
    "La etiqueta «$enIngles» (o «$delAparato», según cómo esté configurada la pistola) coincide con más de un producto del " +
        "catálogo. Agrega el producto a mano o corrige los códigos en el catálogo."

sealed interface ScannedBarcodeResult {
    data class GiftCardFound(val prueba: com.avoqado.pos.giftcards.data.PruebaDeTarjeta) : ScannedBarcodeResult
    data class ProductFound(val product: Product) : ScannedBarcodeResult
    data class WeightedProductFound(val product: Product, val weightKg: Double) : ScannedBarcodeResult
    data class AreaTicketsAdded(val ticketCount: Int) : ScannedBarcodeResult
    /**
     * El código escaneado era la tarjeta digital de un cliente, no mercancía.
     *
     * 🔴 Va como un caso MÁS de este mismo `sealed interface` y no como una pantalla
     * aparte: así el cajero apunta con el mismo botón de siempre y el sistema decide
     * qué leyó. Obligarlo a elegir antes "voy a escanear una tarjeta" es fricción en
     * el momento de más prisa del mostrador.
     */
    data class CustomerCardFound(val card: com.avoqado.pos.loyalty.data.WalletScanResponse) : ScannedBarcodeResult
    /** D53: tenía forma de tarjeta digital y no se pudo leer. Dice por qué y nunca ofrece crear producto. */
    data class TarjetaDeClienteSinLeer(val motivo: com.avoqado.pos.loyalty.data.TarjetaSinLeer) : ScannedBarcodeResult
    /** D14: la etiqueta puede ser dos productos del catálogo según cómo esté configurada la pistola: no se agrega ninguno. */
    data class CodigoDoble(val aviso: String) : ScannedBarcodeResult
    /** D8 (hz:ca384958): la MISMA tarjeta del cliente se volvió a escanear mientras se leía; la primera lectura la aplica. */
    data object YaSeEstaLeyendo : ScannedBarcodeResult
    data class Unknown(val code: String) : ScannedBarcodeResult
    data class Error(val message: String) : ScannedBarcodeResult
}

/**
 * Lo que encontró la búsqueda Y el texto que lo produjo. Se calcula fuera del hilo principal, así que puede ir un paso atrás del
 * campo: ni «Sin resultados» (y «Crear producto») ni la lista se enseñan salvo que estos resultados sean de lo escrito ahora. Sin
 * lo primero salía un destello de «Sin resultados» en la primera tecla (ronda de arreglo 1 de T4, #2); sin lo segundo quedaban
 * visibles y TOCABLES los de la consulta anterior (Codex P2-3: se vendía «Gorra» con «AG-1» escrito).
 */
data class Busqueda(
    val texto: String = "",
    val resultados: List<ResultadoDeBusqueda> = emptyList(),
    /** hz:d5513640:D1: sin resultados, lo que sí existe pero su categoría está desactivada. Sin decirlo, la CAJERA creaba el producto otra vez. */
    val apagado: Product? = null,
) {
    fun resultadosPara(query: String): List<ResultadoDeBusqueda> = if (query.isBlank() || texto != query) emptyList() else resultados
    fun sinResultadosPara(query: String): Boolean = query.isNotBlank() && texto == query && resultados.isEmpty()
}

/** Lo que quedó tras cobrar una de «Partes iguales»: cuántas personas faltan y cuánto se debía entonces. */
data class RestoDeLaDivision(val personas: Int, val saldoCents: Int)

data class CartState(
    val items: List<CartItem> = emptyList(),
    /**
     * Premio de cartilla que el cajero marcó tras escanear la tarjeta del cliente.
     *
     * 🔴 Viaja DENTRO del carrito y no como parámetro de navegación a propósito: así
     * llega solo hasta la creación de la orden, que es donde el servidor lo aplica. Y
     * se limpia con el carrito, así que no puede arrastrarse a la venta siguiente —
     * que sería regalar un premio dos veces.
     *
     * 🔴 DINERO. Como en Square y Toast, el premio es un descuento de la cuenta ANTES de
     * cobrar: [totalCents] ya lo resta ([stampRewardCents], un estimado). Lo que manda al
     * cobrar es lo que el servidor confirma — ver `totalACobrarCents`.
     */
    val pendingStampReward: com.avoqado.pos.loyalty.data.PremioPorAplicar? = null,
    /**
     * Rumbo A (hz:ca384958:D3), A1: la cotización del premio combo que contestó el SERVIDOR, con las entradas con que se pidió. Sólo
     * cuenta mientras sea vigente ([cotizacionVigente]); nunca se copia a los campos que el armador manda (`pedidoDelAlta`).
     */
    val cotizacionDelCombo: com.avoqado.pos.loyalty.data.CotizacionDelCombo? = null,
    val orderDiscount: Discount? = null,
    /**
     * Encargo f998c8: el motivo (y comentario) que eligió la caja para [orderDiscount]. Se suelta al cambiar o quitar el descuento
     * ([CartViewModel.applyOrderDiscount]); viaja como `orderDiscountReason`/`orderDiscountReasonComment`.
     */
    val orderDiscountReason: String? = null,
    val orderDiscountReasonComment: String? = null,
    val orderNote: String? = null,
    val orderTaxPercent: Int? = null,
    /** Cumplimiento (Square): DINE_IN | TAKEOUT | DELIVERY | PICKUP. La venta
     *  rápida siempre fue "En tienda" en la UI — ahora el dato lo respeta. */
    val orderType: String = "DINE_IN",
    val selectedStaffId: String = "",
    val selectedStaffName: String = "Staff",
    /** Set when the cart was seeded from a walk-in class reservation; flows
     *  through to the order so the sale links back to the reservation. */
    val reservationId: String? = null,
    /**
     * hz:539f3754:D1: el producto de esa clase y con cuántas personas se armó el carrito. Viajan al SERVIDOR: si la reserva ya dice
     * otras personas y el carrito no se ajustó, no se cobra. Nulos en carritos viejos (no se revisa, como antes).
     */
    val productoDeLaCita: String? = null,
    val personasDeLaCita: Int? = null,
    val carritoGuardadoId: String? = null,
    val vinoDeCarritoGuardado: Boolean = false,
    val creacionIncierta: String? = null,
    /** Identidad de la venta en memoria; guardar una copia no la cambia. */
    val identidadDeVenta: String = UUID.randomUUID().toString(),
    /** Máquina de efectivo (Codex código r1 #2): la de la copia restaurada ([SavedCart.llaveDeLaMaquina]); null = [identidadDeVenta]. */
    val llaveDeLaMaquina: String? = null,
    /**
     * 🔴 DINERO. Máquina de efectivo (Codex código POS r7 #1, regla pegajosa): esta venta mandó alguna vez un cobro con tarjeta a la
     * terminal. Nace al mandarlo ([CartViewModel.marcarIntentoConTarjeta]), viaja con la copia guardada y con la foto, y nunca vence: la
     * máquina no la cobra (esa tarjeta pudo aprobarse tarde, también pasados los 10 min del aviso).
     */
    val intentoConTarjeta: Boolean = false,
    /**
     * 🔴 DINERO. Máquina de efectivo (Codex código POS r8 #2): este carrito nació vacío en esta caja ([CartViewModel] lo crea así al empezar
     * cada venta) y todo lo que tiene se tecleó aquí. Por omisión NO: cualquier otro camino que arma un carrito —una copia guardada, «Venta por
     * recuperar», la foto de un rechazo de saldo, una mesa, una cuenta, el formato de una versión anterior— es «restaurado» y la máquina no lo
     * cobra (su tarjeta pudo salir con otra versión). No viaja en la copia guardada ni en la foto: al volver, nunca es nuevo.
     */
    val nacioEnEstaCaja: Boolean = false,
    /**
     * 🔴 DINERO. «Se cobra el precio que vio el cliente» (17-oct): el descuento de CUENTA que viajó en la orden cuyo servidor
     * corrigió precios. Mientras el carrito siga siendo esa venta ([DescuentoCongelado.vigentePara]), [orderDiscountCents] usa
     * este monto en vez de recalcular el %: así el carrito cobra lo mismo que la orden. Sólo nace de [conPreciosDelServidor] con
     * cambios; se suelta al poner o quitar [orderDiscount] y al empezar otra venta; una edición de líneas lo deja sin efecto.
     */
    val descuentoDeCuentaCongelado: DescuentoCongelado? = null,
    /**
     * 🔴 «Pagar después» (27-oct, R2-2): la llave (`externalId`) de ESTA venta. Nace al primer toque y se reusa en todo
     * intento de la misma venta: si uno anterior sí creó la cuenta, el servidor devuelve ésa en vez de crear otra.
     */
    val llavePagarDespues: String? = null,
    /**
     * D4 (28-oct): lo que enseña «Ver productos» en vez de [items], SÓLO en pantalla. Un cobro de una cuenta que ya existe
     * (pedido en línea) cobra con UN renglón de importe por el saldo; aquí van sus productos de verdad para que la cajera vea
     * qué entrega. Nunca entra al dinero, a la orden ni al ticket.
     */
    val renglonesParaVer: List<com.avoqado.pos.payment.data.model.PaymentItem> = emptyList(),
    /** hz:2d85d6fc:D17: con qué nombre lee el cliente lo que [renglonesParaVer] suman de más que lo cobrado. Sólo pantalla, como ellos. */
    val descuentosParaVer: List<com.avoqado.pos.printing.receiptlayout.ReceiptDiscount> = emptyList(),
    /**
     * hz:b0c28cec:D14: los renglones que imprime el TICKET de una cuenta de Mesas abierta SIN red en esta caja (sólo existe aquí: sus
     * rondas en cola son la cuenta entera). Vacío en todo lo demás, y entonces el ticket imprime [items]. Nunca entra al dinero ni a
     * la orden: el cobro sigue siendo el renglón de importe de [items]. Lo llena sólo `renglonesDelPapelSinRed`.
     */
    val renglonesDelPapel: List<com.avoqado.pos.pos.data.model.CartItem> = emptyList(),
    /**
     * hz:a029cb6b:D28: los descuentos de una cuenta de Mesas, con su nombre, para el ticket de su cobro ([orderDiscount] los trae juntos en
     * uno). `null` = venta de mostrador: salen del carrito. Nunca entra al dinero.
     */
    val descuentosDelPapel: List<com.avoqado.pos.printing.receiptlayout.ReceiptDiscount>? = null,
    /**
     * 🔴 DINERO (D2). El PIN del gerente para el descuento del cliente, atado a cliente, descuento y tope. Sin permiso propio, la
     * venta con el descuento del cliente sólo se crea con éste ([puedeCrearOrdenConDescuentoDelCliente]). Muere con la venta.
     */
    val autorizacionDelDescuento: com.avoqado.pos.pos.data.model.AutorizacionDelDescuento? = null,
    /** D2: clientes (por id) a los que en ESTA venta se les quitó su descuento («Quitar» u otro descuento encima): no vuelve solo. */
    val descuentosDeClienteQuitados: Set<String> = emptySet(),
    /**
     * 🔴 DINERO (D6, hz:1d10e3f9:D6). El PIN del gerente que pidió al TOCAR un descuento de cuenta quien no tiene «Aplicar
     * descuentos»: atado a ESE descuento ([AutorizacionDeCuenta.etiqueta]), sin monto. Viaja en el cuerpo de la venta, que lo reclama.
     * No se guarda con el carrito (Codex r3 #2): un carrito restaurado frena el cobro hasta volver a ponerlo. Muere con la venta.
     */
    val autorizacionDeCuenta: AutorizacionDeCuenta? = null,
    /**
     * D21 (Codex r2 #1, r3 #1 y #2): sube en cada cambio que borra un PIN de cuenta ya puesto (otro cliente o ninguno, o el carrito
     * se queda sin productos). El PIN que llega con otra generación ya no es de esta venta: no se pone.
     */
    val generacionDelPinDeCuenta: Int = 0,
    /** hz:08ce1314:D1: si el último cobro de esta venta fue una de «Partes iguales», las personas que faltan y lo que quedó debiéndose. */
    val restoDeLaDivision: RestoDeLaDivision? = null,
    /**
     * hz:f0195707:D2: el referido validado de esta venta. Su código viaja en la creación de la orden, aunque otro descuento haya
     * reemplazado al suyo (founder, 18-ago: «capturar siempre»). Se va con la clienta, con el código y con la venta.
     */
    val referido: ReferidoDeLaVenta? = null,
    /**
     * hz:4683c57c:D1: la cuenta de vales venció y sus vales salieron solos de esta venta: lo que lee la cajera. Se queda hasta «Entendido» (puede
     * no haber nadie enfrente) y se va con la venta.
     */
    val valesVencidos: String? = null,
) {
    /** Las de la hoja «Dividir»: sólo si se debe exactamente lo que quedó. Si la venta cambió, se vuelve a preguntar (founder, 16-dic). */
    val personasQueFaltan: Int? get() = restoDeLaDivision?.takeIf { it.saldoCents == totalCents }?.personas

    /** La venta para la máquina de efectivo (Codex código r1 #2): sobrevive a «Restaurar» la copia guardada. */
    val llaveParaLaMaquina: String get() = llaveDeLaMaquina ?: identidadDeVenta

    /** D2: el descuento de cuenta es el que el negocio le asignó al cliente ([DESCUENTO_DEL_CLIENTE_SOURCE]). */
    val descuentoEsDelCliente: Boolean get() = orderDiscount?.source == DESCUENTO_DEL_CLIENTE_SOURCE

    /**
     * 🔴 DINERO (D2, spec punto 18). ¿Esta venta puede crearse con el descuento del cliente que trae? Sin él, siempre. Con él: con
     * `discounts:apply` ([conPermiso]), o con el PIN de un gerente del MISMO cliente ([clienteId]) y descuento cuyo tope alcanza el
     * monto de ahora. Lo revisan las tres entradas (cobro, «Pagar después», saldo de tarjeta); el SERVIDOR vuelve a decidirlo.
     */
    fun puedeCrearOrdenConDescuentoDelCliente(clienteId: String?, conPermiso: Boolean): Boolean {
        if (!descuentoEsDelCliente || conPermiso) return true
        val autorizacion = autorizacionDelDescuento ?: return false
        return autorizacion.customerId == clienteId && autorizacion.discountId == orderDiscount?.id &&
            orderDiscountCents <= autorizacion.topeCents
    }

    /** D2: el `discountId` del descuento del cliente que viaja con la venta (con monto); null si la venta no lo lleva. */
    val descuentoDelClienteQueViaja: String? get() = orderDiscount?.id?.takeIf { descuentoEsDelCliente && orderDiscountCents > 0 }

    /**
     * D4 (hz:f34960c5:D4): la venta lleva un descuento que pide la aprobación de un gerente (de cuenta, cupón o renglón). Sin
     * «Aplicar descuentos en TPV», el PIN se pide al COBRAR, antes de crear la venta y de apartar el efectivo; sin red no se cobra
     * con él. El SERVIDOR lo vuelve a revisar.
     */
    val pideAprobacionDeGerente: Boolean
        get() = (orderDiscount?.pideAprobacion == true && orderDiscountCents > 0) ||
            items.any { it.itemDiscountPideAprobacion && !it.itemDiscountId.isNullOrBlank() && !it.isCortesia } ||
            llevaAjusteDePrecio

    /**
     * Encargo 1afe04 (founder «A», 15-nov, como Toast): un producto con «Ajuste de precio» que viaja al SERVIDOR (lo mismo que
     * `adjustedUnitPrice`: [buildOrderItemRequests]). Pide lo mismo que un descuento con aprobación: «Aplicar descuentos en TPV» o
     * el PIN del encargado al cobrar, y sin red no se cobra.
     */
    val llevaAjusteDePrecio: Boolean
        get() = items.any { it.priceAdjustment != null } && buildOrderItemRequests(items).any { it.adjustedUnitPrice != null }

    /**
     * D4: el id del descuento de CUENTA del catálogo. Viaja como etiqueta junto al importe (`discount`, que no cambia) para que el
     * SERVIDOR revise con SU catálogo si pide aprobación y guarde quién la dio. Codex r2 #2: también cuando la foto del carrito dice
     * que no la pide (el catálogo pudo cambiar después): manda el SERVIDOR. No para cupón (el servidor lo busca por su código),
     * referido, descuento del cliente, cortesía ni manual (traen `source` o un id que no es del catálogo).
     */
    val descuentoDeCatalogoQueViaja: String?
        get() = orderDiscount?.takeIf {
            it.couponCode == null && it.source == null && orderDiscountCents > 0 && (it.pideAprobacion || ID_DEL_CATALOGO.matches(it.id))
        }?.id

    /**
     * D2: el token del PIN de ESE descuento, si lo hay. Va en el cuerpo de la venta, nunca en el encabezado ni en la llave.
     * D6: o el del descuento de cuenta, si es de ESTE descuento y sigue vigente.
     */
    val autorizacionQueViaja: String?
        get() = autorizacionDelDescuento?.takeIf { it.discountId == descuentoDelClienteQueViaja }?.token
            ?: autorizacionDeCuenta?.takeIf { pinDeCuentaVigente }?.token

    /**
     * D6 (hz:1d10e3f9:D6): el descuento de CUENTA que se pone con «Aplicar descuentos» (`discounts:apply`) o el PIN de un gerente al
     * tocarlo: el del catálogo y el manual. No el cupón (D5), el referido ni el del cliente (traen `source`), ni el que pide aprobación
     * (D4), ni la cortesía de toda la cuenta (la juzga «Cortesía» al cobrar, Codex r3 #5).
     */
    val descuentoDeCuentaLibre: Boolean
        get() = orderDiscount?.let {
            it.couponCode == null && it.source == null && !it.pideAprobacion && !it.id.startsWith(CORTESIA_DE_CUENTA_PREFIJO)
        } == true && orderDiscountCents > 0

    /** D6: la etiqueta de la llave del PIN, la misma que lee el SERVIDOR: el id del catálogo que viaja o `manual`. */
    val etiquetaDeCuenta: String get() = descuentoDeCatalogoQueViaja ?: "manual"

    /**
     * D6: el PIN que trae el carrito es de ESTE descuento y tiene menos de 6 días (el SERVIDOR lo vence a los 7). D21: y de ESTE carrito
     * con ESTE valor (el SERVIDOR sólo lo gasta así).
     */
    val pinDeCuentaVigente: Boolean
        get() = descuentoDeCuentaLibre && autorizacionDeCuenta?.let {
            it.etiqueta == etiquetaDeCuenta && it.venta == identidadDeVenta && it.valor == orderDiscount?.let(::valorDelPinDeCuenta) &&
                System.currentTimeMillis() - it.emitidoEnMs < com.avoqado.pos.pos.data.model.PIN_DE_CUENTA_VIGENCIA_MS
        } == true

    /** D21: el carrito que pidió el PIN que viaja; va en el cuerpo (`ventaDelDescuento`) sólo junto a ese PIN. */
    val ventaDelDescuentoQueViaja: String? get() = autorizacionDeCuenta?.takeIf { pinDeCuentaVigente }?.venta

    /**
     * Las líneas que quedan tras quitar renglones. Si no queda ninguna, se sueltan la reserva (la clase sembrada) y, D21 (Codex plan
     * r1 #3 y r2 #2), el PIN del descuento de cuenta: el siguiente CLIENTE no hereda la aprobación del gerente.
     */
    /** hz:539f3754:D1: la clase sembrada liga la venta a su reserva y recuerda con cuántas personas se armó. */
    fun conLaCita(reservationId: String, seed: com.avoqado.pos.pos.data.ClassCheckoutSeed.Seed): CartState =
        copy(reservationId = reservationId, productoDeLaCita = seed.productId, personasDeLaCita = seed.quantity)

    private val renglonesDeLaCita: List<CartItem>
        get() = productoDeLaCita?.let { p -> items.filter { (it.type as? CartItemType.ProductItem)?.productId == p } }.orEmpty()

    /** hz:539f3754:D1: los lugares de la clase que trae hoy el carrito (la suma de sus renglones con el producto de la reserva). */
    val lugaresDeLaCita: Int get() = renglonesDeLaCita.sumOf { it.quantity }

    /**
     * hz:0e9fdf20:D1: lo que la venta trae además de los lugares que se inscribieron; vacío, es nada más su clase. Todo, si lleva más lugares
     * que inscritos o si no se sabe cuál es su producto (carritos viejos).
     */
    val fueraDeLaCita: List<CartItem>
        get() = if (lugaresDeLaCita > (personasDeLaCita ?: 0)) items else items - renglonesDeLaCita.toSet()

    /**
     * hz:539f3754:D1: las personas que viajan al SERVIDOR (revisión y alta). Null si la clase va dentro de un combo (Codex plan r1 #4):
     * el combo viaja como UNA promoción y el SERVIDOR no podría contar sus lugares como el carrito; ahí no se revisa, como antes.
     */
    val personasQueViajan: Int?
        get() = personasDeLaCita?.takeIf { !reservationId.isNullOrBlank() && renglonesDeLaCita.none { it.promotionInstanceId != null } }

    fun conRenglones(restantes: List<CartItem>): CartState {
        // hz:0fd37c8c:D1 (Codex r1 #1): sin el renglón de la clase la venta deja de ser de la cita. Ligada a la reserva, su llegada
        // reusaría esta cuenta (cobrada o por cobrar) y la clase nunca se cobraría. Carritos viejos sin `productoDeLaCita`: como antes.
        val sinLaCita = restantes.isEmpty() ||
            productoDeLaCita?.let { p -> restantes.none { (it.type as? CartItemType.ProductItem)?.productId == p } } == true
        return copy(
            items = restantes,
            reservationId = if (sinLaCita) null else reservationId,
            productoDeLaCita = if (sinLaCita) null else productoDeLaCita,
            personasDeLaCita = if (sinLaCita) null else personasDeLaCita,
            autorizacionDeCuenta = if (restantes.isEmpty()) null else autorizacionDeCuenta,
            generacionDelPinDeCuenta = generacionDelPinDeCuenta + if (restantes.isEmpty() && items.isNotEmpty()) 1 else 0,
        )
    }

    /**
     * 🔴 DINERO (D6). Sin «Aplicar descuentos» ([conPermiso] false) y sin un PIN vigente de ESTE descuento (carrito restaurado, otra
     * sesión), la venta no sale: Cobrar, «Pagar después» y el saldo se frenan con [DESCUENTO_DE_CUENTA_PIDE_GERENTE]. No hay segundo PIN.
     */
    fun descuentoDeCuentaPideGerente(conPermiso: Boolean): Boolean = descuentoDeCuentaLibre && !conPermiso && !pinDeCuentaVigente

    /**
     * 🔴 DINERO. Las líneas con el precio que decidió el servidor ([aplicarCambiosDePrecio]). Con [cambios] vacío devuelve el
     * MISMO estado: no corrige ni congela nada.
     * - [congelar] (un 201: la orden YA existe con el descuento que viajó): si había descuento de cuenta, queda fijo en el monto
     *   de ANTES de corregir —el que mandó [orderDiscountCents]; con uno congelado vigente es ese mismo, que se vuelve a sellar—
     *   con las huellas de las líneas ya corregidas.
     * - Sin [congelar] (un 409: no se creó nada): el reintento lleva lo que calcule el carrito y el servidor conserva eso. Un %
     *   sigue siendo %: congelar el 10 % de $100 que sube a $125 cobraría $115 en vez de $112.50, y una cortesía cobraría $25.
     */
    fun conPreciosDelServidor(cambios: List<CambioDePrecio>, congelar: Boolean = true): CartState {
        if (cambios.isEmpty()) return this
        val queViajo = orderDiscountCents
        val corregidas = aplicarCambiosDePrecio(items, cambios)
        return copy(
            items = corregidas,
            descuentoDeCuentaCongelado = DescuentoCongelado.de(queViajo, corregidas).takeIf { congelar && queViajo > 0 },
        )
    }

    val itemCount: Int get() = items.sumOf { it.quantity }

    /**
     * 🔴 BRUTO — precio de lista, sin rebajar. El descuento se muestra en su
     * propio renglón ([discountCents]) para que el cliente LO VEA, en pantalla y
     * en el ticket impreso (decisión del founder, 2026-08-17).
     *
     * También es lo que hace el server: guarda `subtotal` bruto y `discountAmount`
     * aparte (`order.mobile.service.ts`). Con el subtotal ya rebajado, el papel y
     * el sistema decían números distintos aunque el total coincidiera, y quien
     * conciliara tropezaba.
     *
     * 🔴 El TOTAL no cambia con esto: es el MISMO dinero, desglosado.
     */
    val subtotalCents: Int get() = items.sumOf { it.grossPrice }

    /** Suma de los descuentos por línea (artículo). Se pinta dentro de [discountCents]. */
    val itemDiscountCents: Int get() = items.sumOf { it.itemDiscountCents }

    /** Lo que de verdad se debe antes de aplicar un descuento de ORDEN. */
    private val netoTrasDescuentosDeLineaCents: Int get() = (subtotalCents - itemDiscountCents).coerceAtLeast(0)

    /** Contra lo que el SERVIDOR mide el cupón: la misma base que su monto ([orderDiscountCents]). */
    val baseDelCuponCents: Int get() = netoTrasDescuentosDeLineaCents

    /** El cupón de la venta (D5). Es online a propósito, como el premio: una venta con cupón no entra a ninguna cola sin red. */
    val couponCode: String? get() = orderDiscount?.couponCode?.takeIf { it.isNotBlank() }

    /**
     * hz:e0b12f00:D2: el «Descuento de la cuenta» deja en $0 lo que queda de los productos (la MISMA base del SERVIDOR: lo que queda tras
     * los descuentos de línea y las cortesías). Es una cortesía: pide `orders:comp` o el PIN de un gerente ANTES de mandar la venta. La
     * propina no cuenta, y un cupón tampoco (lo calcula el servidor). El servidor vuelve a decidirlo con su importe.
     */
    val descuentoDeCuentaRegala: Boolean
        get() = couponCode == null && orderDiscountCents > 0 && baseDelCuponCents > 0 && orderDiscountCents >= baseDelCuponCents

    /**
     * D15 (hz:87f4b879:D15): la venta regala un PRODUCTO ([CartItem.regalaElProducto]). Como [descuentoDeCuentaRegala], pide
     * `orders:comp` o el PIN de un gerente ANTES de mandar la venta; el SERVIDOR lo vuelve a revisar.
     */
    val regalaUnProducto: Boolean get() = items.any { it.regalaElProducto }

    val taxableSubtotalCents: Int get() = items.filter { it.type is CartItemType.ProductItem }.sumOf { it.totalPrice }

    /**
     * 🔴 El descuento de ORDEN pega sobre lo que QUEDA tras los de línea, no sobre
     * el bruto. Sobre el bruto regalaría de más en cada venta que combine los dos,
     * y además es lo que hace el server: `orderLevelDiscount` se topa contra
     * `subtotal - itemDiscountTotal`.
     *
     * Con el descuento congelado vigente ([descuentoDeCuentaCongelado]) es el monto que viajó, con el mismo tope. El renglón del
     * descuento ([orderDiscountDisplay]) sale de aquí: lo que ve el cajero es lo que se cobra. Android tiene UN descuento de
     * cuenta, así que no hay reparto entre renglones (iOS sí lo reparte).
     */
    val orderDiscountCents: Int
        get() {
            val descuento = orderDiscount ?: return 0
            // 🔴 DINERO (Codex r2 #1, hz:nube0000:nabcea1a). La venta de vales del SERVIDOR no lleva descuento de cuenta (`materialize`
            // no lo manda). Con vales ya no se pone ninguno (`applyOrderDiscount`, D2, `replaceAreaTicketLines` lo limpia), pero el
            // referido sí entraba: la caja cobraba de menos y la venta quedaba debiendo.
            if (items.any { it.locked }) return 0
            descuentoDeCuentaCongelado?.takeIf { it.vigentePara(items) }
                ?.let { return it.cents.coerceAtMost(netoTrasDescuentosDeLineaCents) }
            // 🔴 DINERO (D19): bajo su «Compra mínima» el descuento duerme: no rebaja, no viaja (etiqueta, PIN) y vuelve solo al llegar.
            if (faltaParaElMinimoCents(descuento) > 0) return 0
            return descuento.calculateDiscount(netoTrasDescuentosDeLineaCents)
        }

    /**
     * D19: cuánto le falta a la venta de ahora para la «Compra mínima» de [descuento] (0 si no tiene o ya llega). La base es la del
     * SERVIDOR y la TPV: lo que queda de los productos tras sus rebajas de renglón y cortesías, en centavos.
     */
    fun faltaParaElMinimoCents(descuento: Discount): Long {
        val minimo = descuento.minPurchaseAmount?.takeIf { it > 0 } ?: return 0L
        // Codex r3 #6: en Long; un mínimo de $25,000,000 no cabe en un Int y quedaba en 0.
        val minimoCents = java.math.BigDecimal.valueOf(minimo).movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).toLong()
        return (minimoCents - netoTrasDescuentosDeLineaCents).coerceAtLeast(0L)
    }

    /** D19: lo que le falta al descuento de cuenta puesto (0 sin descuento, si ya llega, o si manda el congelado de una orden ya creada). */
    val faltaParaElMinimoDeCuentaCents: Long
        get() {
            val descuento = orderDiscount ?: return 0L
            if (items.any { it.locked } || descuentoDeCuentaCongelado?.vigentePara(items) == true) return 0L
            return faltaParaElMinimoCents(descuento)
        }

    /** D19: puesto pero sin llegar a su mínimo: rebaja $0, no viaja y no cuenta como descuento para vales, «Por producto» ni el PIN. */
    val descuentoDeCuentaDormido: Boolean get() = faltaParaElMinimoDeCuentaCents > 0

    /**
     * D19 (Codex r1 #5 y r7 #5): una venta que vuelve de la app de antes («Recuperar venta», una foto sin [FotoDeLaVenta.minimoConocido])
     * trae el descuento sin su «Compra mínima». Sólo al RESTAURAR esa foto, y sólo LLENA el mínimo que falta: nunca toca una venta abierta
     * (D13: el mínimo nuevo del panel cuenta para la venta siguiente; Codex r7 #1 y r8 #2) ni el descuento del cliente, que comparte el id
     * del catálogo pero no tiene mínimo (Codex r2 #6). «Carritos guardados» es otra regla, de antes: toma el descuento VIVO entero
     * ([descuentoDeCuentaRestaurado]).
     */
    fun conMinimoDelCatalogo(catalogo: List<Discount>): CartState {
        val puesto = orderDiscount?.takeIf { it.minPurchaseAmount == null && !descuentoEsDelCliente } ?: return this
        val minimo = catalogo.firstOrNull { it.id == puesto.id }?.minPurchaseAmount ?: return this
        return copy(orderDiscount = puesto.copy(minPurchaseAmount = minimo))
    }

    /**
     * 🔴 DINERO (D19, ajuste r7 del 6-dic). El mínimo se mide sólo ANTES del primer cobro. Desde que la venta tiene un abono, el descuento
     * queda como se cobró y ya no hay mínimo que medir: si aplicaba, sigue aplicado en lo que falta aunque lo que falta quede bajo el
     * mínimo (cada producto paga su parte, como Square al dividir por artículo; antes «Por producto» lo colapsaba en «Saldo pendiente»,
     * Codex r7 #3); si dormía, sale de la venta con su motivo: no rebajó lo cobrado y no puede despertar con lo que falta (subir una
     * cantidad, quitar una cortesía; Codex r8 #3).
     */
    fun conMinimoYaMedido(): CartState {
        val descuento = orderDiscount?.takeIf { it.minPurchaseAmount != null } ?: return this
        return if (descuentoDeCuentaDormido) copy(orderDiscount = null, orderDiscountReason = null, orderDiscountReasonComment = null)
        else copy(orderDiscount = descuento.copy(minPurchaseAmount = null))
    }

    /** Lo que se pinta como "Descuento": línea + orden, juntos. */
    val discountCents: Int get() = itemDiscountCents + orderDiscountCents

    /**
     * Sólo prorratea el descuento de ORDEN: [taxableSubtotalCents] ya viene NETO de
     * los descuentos por línea, así que meterlos otra vez los contaría dos veces y
     * bajaría el impuesto de más.
     */
    val taxableDiscountCents: Int
        get() = if (netoTrasDescuentosDeLineaCents <= 0 || orderDiscountCents <= 0 || taxableSubtotalCents <= 0) {
            0
        } else {
            ((orderDiscountCents.toDouble() * taxableSubtotalCents.toDouble()) / netoTrasDescuentosDeLineaCents.toDouble())
                .toInt()
                .coerceAtMost(taxableSubtotalCents)
        }
    val taxableAmountAfterDiscountCents: Int
        get() = (taxableSubtotalCents - taxableDiscountCents).coerceAtLeast(0)
    val taxCents: Int
        get() {
            val percent = orderTaxPercent ?: return 0
            if (percent <= 0 || taxableAmountAfterDiscountCents <= 0) return 0
            return ((taxableAmountAfterDiscountCents * percent) / 100.0).toInt()
        }
    val pendingStampRewardId: String? get() = pendingStampReward?.id

    /**
     * Cuánto baja la cuenta el premio pendiente — ESTIMADO con la regla del servidor, sobre la
     * cuenta ya descontada. No va en [discountCents]: ese viaja al servidor como `discount`, y
     * el premio lo canjea el servidor por su cuenta (mandarlo en los dos lo restaría dos veces).
     */
    val stampRewardCents: Int
        get() = if (premioEsCombo) desgloseDelCombo?.rewardCents ?: 0 else pendingStampReward?.takeIf { premioAplica }?.let {
            com.avoqado.pos.loyalty.data.premioEstimadoCents(it, items, baseDelPremioCents)
        } ?: 0

    /** A2: las entradas con que el SERVIDOR valora el combo de esta venta; una vez por estado, y sólo con combo. */
    val huellaDeLaCotizacion: String? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (premioEsCombo) com.avoqado.pos.loyalty.data.huellaDelCombo(this) else null
    }

    /** A1: la cotización que vale para la venta de AHORA (misma venta, mismo premio y mismas entradas), o null. */
    val cotizacionVigente: com.avoqado.pos.loyalty.data.CotizacionDelCombo?
        get() = cotizacionDelCombo?.takeIf {
            premioEsCombo && it.venta == identidadDeVenta && it.rewardId == pendingStampReward?.id && it.huella == huellaDeLaCotizacion
        }

    /**
     * 🔴 DINERO. A1: el dinero del combo que manda en el carrito, la pantalla del cliente y el cobro (el del combo completo, o el de «Usar
     * sin …» aceptado); null = todavía no se sabe (sin cotizar, sin respuesta, no aplica o faltan partes sin decidir).
     */
    val desgloseDelCombo: com.avoqado.pos.loyalty.data.DesgloseDelCombo?
        get() = cotizacionVigente?.takeIf { comboQueAplica }?.desglose

    /** El combo va en la venta y su importe todavía no lo dijo el SERVIDOR: «Cobrar» lo cotiza primero (A3). */
    val comboSinCotizar: Boolean get() = comboQueAplica && desgloseDelCombo == null

    /** A3: el carrito de una versión anterior (un producto sin la hora del catálogo): el combo no se cotiza hasta volver a agregarlo. */
    val carritoDeVersionAnterior: Boolean
        get() = items.any { it.type is CartItemType.ProductItem && it.promotionInstanceId == null && it.catalogAt == null }

    /**
     * Codex rumbo A r2 #7: con la cotización se PINTAN los cuatro números del SERVIDOR tal cual (`desglose`): su subtotal, sus otros
     * descuentos, el premio y el total. Nunca un descuento por resta (una promoción que el SERVIDOR valoró distinto salía como
     * «Descuento»). Sin cotización, los de la caja. Nada de esto viaja: `discount` sigue siendo [orderDiscountCents].
     */
    val subtotalMostradoCents: Int get() = desgloseDelCombo?.subtotalCents ?: subtotalCents

    /** Los otros descuentos del SERVIDOR en sus dos renglones: el de productos (el de la caja, sin pasarse) y el resto, el de la cuenta. */
    val descuentoDeProductosMostradoCents: Int
        get() = desgloseDelCombo?.let { minOf(itemDiscountCents, it.otrosDescuentosCents) } ?: itemDiscountCents
    val descuentoDeCuentaMostradoCents: Int
        get() = desgloseDelCombo?.let { it.otrosDescuentosCents - descuentoDeProductosMostradoCents } ?: orderDiscountCents
    val descuentosMostradosCents: Int get() = descuentoDeProductosMostradoCents + descuentoDeCuentaMostradoCents

    /** La cuenta ya descontada (subtotal − descuentos de línea, de cuenta y cupón) sobre la que se estima el premio y se ata su corrección. */
    val baseDelPremioCents: Int get() = (subtotalCents - discountCents).coerceAtLeast(0)

    /**
     * Tarjeta de sellos fase 1: lo que la caja SABE que le falta a la cuenta para usar el premio («Agrega Cafés para usar el
     * premio»). null = nada que agregar, o la caja no puede afirmarlo (entonces el premio viaja y decide el SERVIDOR).
     */
    val faltanteDelPremio: String?
        get() = pendingStampReward?.let { com.avoqado.pos.loyalty.data.queFaltaAlPremio(it, items, baseDelPremioCents) }

    /**
     * 🔴 El premio sólo se canjea en una venta que CREA orden con productos (`confirmPayment` /
     * `processCashPayment`). El cobro rápido («Otro importe»), la cuenta de mesa y los vales no lo
     * llevan: restarlo ahí regalaría el descuento sin gastar el premio. Y sin la pieza que regala ([faltanteDelPremio]) tampoco: el
     * servidor lo rechazaría, así que ni se resta ni viaja y la venta se cobra completa.
     */
    val premioAplica: Boolean
        get() = items.any { it.type is CartItemType.ProductItem } && items.none { it.locked } && faltanteDelPremio == null
    val stampRewardDisplay: String get() = formatCents(stampRewardCents)

    /** Fase 2 (hz:ca384958:D3): la venta lleva un premio combo (más de una parte). Se usa sólo al cobrar y en un solo pago. */
    val premioEsCombo: Boolean get() = com.avoqado.pos.loyalty.data.esCombo(pendingStampReward?.partes)

    /** Un combo que se va a canjear al cobrar: con él no hay división, pago mixto ni abono de saldo (un solo pago). */
    val comboQueAplica: Boolean get() = premioEsCombo && premioAplica

    /** «Pagar después» y «Usar puntos» (r5 #5): la venta sin el premio combo (se usa al cobrar) y con su total sin él. */
    fun sinCombo(): CartState = if (premioEsCombo) copy(pendingStampReward = null, cotizacionDelCombo = null) else this

    /** La respuesta vigente del SERVIDOR que dice «no aplica» (le faltan partes, o un «no» del canje) y la cajera aún no decide. */
    val comboPorDecidir: com.avoqado.pos.loyalty.data.RespuestaDeCotizacion?
        get() = cotizacionVigente?.takeIf { comboQueAplica && it.desglose == null }?.respuesta

    /** Con «Usar sin …» aceptado, «sin Limonada» bajo la etiqueta del premio. */
    val textoSinPartes: String?
        get() = cotizacionVigente?.takeIf { it.usarSinAceptado }?.respuesta?.let { r ->
            "sin " + com.avoqado.pos.loyalty.data.unirNombres(r.faltantes.map { it.nombre })
        }

    /** Codex rumbo A r2 #7: con el combo COMPLETO cotizado, «Gratis: Gel y Limonada» bajo la etiqueta (lo que el SERVIDOR confirmó, `regala`). */
    val textoDelRegalo: String?
        get() = cotizacionVigente?.takeIf { comboQueAplica && !it.usarSinAceptado && it.respuesta?.aplica == true }?.respuesta
            ?.regala?.map { it.producto }?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() }
            ?.let { "Gratis: " + com.avoqado.pos.loyalty.data.unirNombres(it) }

    /** «Usar sin Limonada», sólo si el SERVIDOR lo ofrece en la respuesta vigente (`usarSin`). */
    val usarSinEtiqueta: String?
        get() = comboPorDecidir?.takeIf { it.usarSin != null }?.let { r ->
            "Usar sin " + com.avoqado.pos.loyalty.data.unirNombres(r.faltantes.map { it.nombre })
        }

    /** Las partes de PRODUCTO que faltan según el SERVIDOR, para «Agregar {producto}» (nunca con vales: ahí el premio no se usa). */
    val partesQueFaltan: List<com.avoqado.pos.loyalty.data.ParteDelPremio>
        get() = comboPorDecidir?.faltantes.orEmpty().mapNotNull { f ->
            f.productId?.let { com.avoqado.pos.loyalty.data.ParteDelPremio(tipo = "PRODUCTO", productId = it, nombre = f.nombre) }
        }

    /** A5: con «Usar sin …» aceptado, las partes que viajan como `stampRewardSkipParts`. */
    fun partesQueSeSaltan(): List<com.avoqado.pos.loyalty.data.ParteQueSeSalta>? =
        cotizacionVigente?.takeIf { comboQueAplica }?.partesQueSeSaltan

    /** Con la cotización del combo, su total (A1); sin ella, el de la caja, y con un combo sin cotizar, sin el premio. */
    val totalCents: Int
        get() = desgloseDelCombo?.totalCents ?: (subtotalCents - discountCents - stampRewardCents + taxCents).coerceAtLeast(0)
    val isEmpty: Boolean get() = items.isEmpty()

    /**
     * D10 (27-oct, founder «Sí, gris en esos casos»): por qué «Por producto» sale en gris, o null si se puede. En estas dos
     * ventas la tablet no puede saber el reparto exacto del SERVIDOR (Codex D10 r2): una promoción guarda sus piezas
     * redondeadas, y el producto gratis empatado lo desempata el SERVIDOR por un id que aquí no existe todavía.
     */
    val razonSinPorProducto: String?
        get() = when {
            items.any { it.promotionInstanceId != null } &&
                (orderDiscount != null || descuentoDeCuentaCongelado != null || (pendingStampReward != null && premioAplica)) ->
                POR_PRODUCTO_CON_PROMOCION
            // Codex D10 r3: con «producto gratis» el SERVIDOR pone el regalo ENTERO en un renglón que la tablet no puede
            // seguir con certeza (empates por un id que aquí no existe, precios que el SERVIDOR corrige, y tras la primera
            // parte el premio ya sólo es un monto). Siempre en gris, no sólo con empate.
            pendingStampReward?.takeIf { premioAplica && it.tipo?.uppercase() == "FREE_PRODUCT" } != null -> POR_PRODUCTO_PREMIO_EMPATADO
            else -> null
        }

    val subtotalDisplay: String get() = formatCents(subtotalCents)
    val discountDisplay: String get() = formatCents(descuentosMostradosCents)
    /** Los dos descuentos por separado: se pintan en renglones distintos, con su
     *  propio nombre, para no atribuirle a uno el monto del otro. */
    val itemDiscountDisplay: String get() = formatCents(descuentoDeProductosMostradoCents)
    val orderDiscountDisplay: String get() = formatCents(descuentoDeCuentaMostradoCents)
    val taxDisplay: String get() = formatCents(taxCents)
    val totalDisplay: String get() = formatCents(totalCents)
}

private fun formatCents(cents: Int): String {
    return formatMoney(cents / 100.0)
}

/**
 * El renglón del carrito de un renglón de vale ([CartViewModel.replaceAreaTicketLines]). Lo usan también las pruebas del cobro.
 *
 * 🔴 DINERO (hz:nube0000:nabcea1a, 18-nov). `line.total` es el BRUTO y el descuento del vale viene aparte en `discountAmount`, como
 * en la venta del SERVIDOR (neto = `total − discountAmount`). El renglón queda bruto y lleva su descuento como la foto de un descuento
 * de renglón (`FIXED_AMOUNT`), así Subtotal · Descuento · Total y lo que se cobra son los del SERVIDOR. Sin `itemDiscountId`: no pide
 * motivo ni PIN, no es cortesía y no viaja (los renglones del vale no se mandan al armar la venta). Un SERVIDOR que no manda el
 * descuento deja "0.00": el renglón entra como antes.
 */
internal fun renglonDelVale(ticket: com.avoqado.pos.areatickets.data.AreaTicket, line: com.avoqado.pos.areatickets.data.AreaTicketLine): CartItem {
    val descuentoCents = line.discountAmount.moneyToCents().coerceAtLeast(0)
    // El subtítulo no cambia: el descuento se ve como el de cualquier producto (fila «Descuentos por artículo» y, en la segunda
    // pantalla, «Descuento del vale −$X» en su renglón). En el subtítulo se cortaba y en el papel salía «?» (Codex r2 #3, r3 #1-#2).
    val detail = buildList {
        add("${ticket.fulfillmentArea.name} · Vale ${ticket.code}")
        line.weightKg?.let { add("$it kg") }
        // El SERVIDOR manda «10.000»: así se leía en la cuenta y en el papel, y ya no son siempre las que emitió el área.
        val piezas = line.quantity.toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString() ?: line.quantity
        if (piezas != "1" && line.weightKg == null) add("Cantidad $piezas")
    }.joinToString(" · ")
    return CartItem(
        id = "area-ticket:${ticket.id}:${line.id}",
        type = CartItemType.CustomAmount,
        name = line.productNameSnapshot,
        subtitle = detail,
        unitPrice = line.total.moneyToCents(),
        quantity = 1,
        areaTicketId = ticket.id,
        areaTicketLineId = line.id,
        areaTicketCode = ticket.code,
        piezasDelVale = line.issuedQuantity?.let { emitidas ->
            com.avoqado.pos.pos.data.model.PiezasDelVale(
                vivas = line.quantity.toDoubleOrNull()?.toInt() ?: 1,
                emitidas = emitidas.toDoubleOrNull()?.toInt() ?: 1,
                centavosPorPieza = line.pieceTotal?.moneyToCents(),
            )
        },
        locked = true,
        itemDiscountType = "FIXED_AMOUNT".takeIf { descuentoCents > 0 },
        itemDiscountValue = (descuentoCents / 100.0).takeIf { descuentoCents > 0 },
        itemDiscountName = "Descuento del vale".takeIf { descuentoCents > 0 },
    )
}

internal const val AVISO_CARRITO_SIN_IMPUESTO =
    "Este carrito guardado sumaba impuesto aparte. Ya no se suma: el precio ya incluye el IVA."

sealed interface Restauracion {
    data object Hecha : Restauracion
    data class PideConfirmacion(val cobroIniciadoEn: Long) : Restauracion
    /** D5: este carrito trae una venta con una parte ya cobrada; restaurar otro la vaciaría. [motivo] es lo que lee la cajera. */
    data class BloqueadaPorAbono(val motivo: String) : Restauracion
    /** 27-oct (Codex): la copia está ligada a una cuenta de «Pagar después» viva; venderla otra vez la duplicaría. */
    data object YaDejadaParaDespues : Restauracion
    /** D9: con el cobro abierto no se sustituye la venta que se cobra. */
    data object CobroAbierto : Restauracion
    /** hz:83064746:D5: un cobro con tarjeta de este carrito, que salió a las [en], SÍ pasó. Ni confirmando. */
    data class YaCobrado(val en: Long) : Restauracion
}

/** hz:83064746:D5: el cobro con tarjeta de este carrito, que salió a las [en], sí pasó (aprobado tarde). */
fun textoYaCobrado(en: Long): String =
    "Este carrito ya se cobró con tarjeta el ${horaDelCobro(en)}. Búscalo en Ventas. Si falta cobrar una parte, cóbrala en Más › Cuentas."

/** hz:83064746:D5: lo mismo, con la venta en pantalla: la salida para lo que se agregó después es vaciar y empezar otra venta. */
fun textoVentaYaCobrada(en: Long): String = "Esta venta ya se cobró con tarjeta el ${horaDelCobro(en)}. Búscala en Ventas y, si falta " +
    "una parte, cóbrala en Más › Cuentas. Si agregaste productos después, vacía el carrito y vuelve a ponerlos."

fun horaDelCobro(en: Long): String = java.text.SimpleDateFormat("d 'de' MMMM 'a las' HH:mm", java.util.Locale("es", "MX")).format(java.util.Date(en))

/** Mismo texto en iOS (`AreaTicketCartError.noPagarDespues`). */
const val VALES_NO_PAGAR_DESPUES = "Los vales se cobran en la caja: no se pueden dejar para pagar después."

/** D4 (20-oct). Mismo texto en iOS (`AreaTicketCartError.ventaAMedias`). */
const val VALE_CON_VENTA_A_MEDIAS = "Termina de cobrar el saldo pendiente de esta venta antes de escanear un vale."

// Rediseño r7 (21-oct). Mismos textos en iOS.
const val VALES_ABONO_CAMBIADA = "Esta venta de vales ya tiene un abono: cobra sólo su saldo pendiente. Quita lo que agregaste."
const val VALES_SOLTAR_ANTERIOR = "No se pudo soltar la venta de vales anterior. Revisa la conexión y vuelve a escanear el vale."
const val VALES_SALDO_CON_OTRA_VENTA = "Termina, guarda o vacía la venta del carrito para cobrar el saldo pendiente."
const val VALES_SALDO_YA_COBRADO = "Esa venta de vales ya se terminó de cobrar."

/** J5 (vales-ciclo, 26-oct): el cajero empezó otra venta mientras se consultaba el vale. Mismo texto en iOS. */
const val VALES_VENTA_CAMBIO_AL_LEER = "La venta cambió mientras se leía el vale: vuelve a escanearlo."

/** Tablero D3 (Codex r9): guardar o diferir una venta a medias se llevaba su saldo a otra venta. Mismo texto en iOS. */
const val VENTA_A_MEDIAS_NO_SE_GUARDA =
    "Esta venta ya tiene un cobro parcial: cobra primero su saldo pendiente. No se puede guardar ni dejar para pagar después."

/** hz:f240839f:D14 (Codex r1 #3): el total ya no cabe en la caja, que enseñaría otro más chico que el que Avoqado registra. */
const val IMPORTE_MUY_GRANDE = "El importe es demasiado grande. Revisa la cantidad."

const val IMPORTE_DE_UNA_MESA =
    "Ese importe es la cuenta de una mesa: cóbrala en «Mesas». Si no es de una mesa, quítalo y agrégalo con una nota que no empiece con «Cuenta»."

/** hz:e218a244:D1: lo que ve quien entra con su PIN cuando la persona anterior dejó una venta a medias en «Cobrar». */
fun ventaGuardadaAlCambiarDePersona(total: String, sucursal: String? = null) =
    "La venta de $total que estaba en «Cobrar» quedó en «Carritos guardados»" +
        // hz:77a30fe8:D8: tras un cierre forzado se puede entrar a otra sucursal, o a ésta suspendida, y ahí no se ve.
        (sucursal?.let { " de $it. La verás cuando entres a esa sucursal y pueda vender." } ?: ".")

const val VENTA_NO_SE_GUARDO_EN_EL_APARATO = "El aparato no pudo guardarla en su memoria: vuelve a capturarla."

fun ventaNoGuardadaAlCambiarDePersona(total: String, motivo: String) =
    "La venta de $total que estaba en «Cobrar» no se pudo guardar. $motivo"

/** Lo que el cajero ve al terminar «Pagar después». */
sealed interface ResultadoPagarDespues {
    data object Creada : ResultadoPagarDespues
    /** Ámbar, nunca rojo: quedó guardada sin red, o la cuenta existe por otro importe. */
    data class Aviso(val texto: String) : ResultadoPagarDespues
    /** No se dejó para después: la venta volvió al carrito (o a «Carritos guardados»). */
    data class Error(val texto: String) : ResultadoPagarDespues
}

/** La venta que se está mandando: lo que enseña «Guardando la cuenta…» con el carrito ya vacío. */
data class EnvioPagarDespues(val cliente: String, val totalCents: Int, val deUsarPuntos: Boolean = false)

// «Pagar después» sin red (27-oct). Mismos textos en iOS.
const val GUARDANDO_LA_CUENTA = "Guardando la cuenta…"

/** D9: lo que la cajera tocó con el cobro abierto no entra a la venta que se cobra. */
const val AVISO_COBRO_ABIERTO = "Se abrió el cobro: eso no entró a la venta. Para cambiarla, cancela el cobro."
const val PAGAR_DESPUES_CUPON_SIN_RED = "Sin conexión: el cupón necesita internet. Quita el cupón o espera la conexión para dejar esta cuenta abierta."
const val PAGAR_DESPUES_PREMIO_SIN_RED = "Sin conexión: el premio de sellos necesita internet. Quita el premio o espera la red."
const val PAQUETES_NO_PAGAR_DESPUES = "Los paquetes se cobran en el momento: no se pueden dejar para pagar después."
const val MEMBRESIA_SIN_PERMISO_DE_VENDER = "Tu puesto no puede vender membresías: quítala del carrito o pide a quien pueda que la cobre."
const val TITULO_MEMBRESIA_SIN_PERMISO = "Sin permiso para vender membresías"
/** hz:e0b12f00:D2: el «Descuento de la cuenta» deja los productos en $0 y quien cobra no puede dar cortesías. */
const val CORTESIA_NO_PAGAR_DESPUES =
    "Este descuento deja la cuenta en \$0: es una cortesía. Cóbrala para que un gerente la autorice con su PIN, o quita el descuento."
/** D4: el id de una fila del catálogo (cuid v1 del SERVIDOR). Los descuentos que arma la caja llevan prefijo (`manual_`, `cortesia_`…). */
private val ID_DEL_CATALOGO = Regex("^c[a-z0-9]{24}$")

/** D6: quien no tiene «Aplicar descuentos» toca un descuento de cuenta sin red: el gerente no puede autorizarlo. */
const val DESCUENTO_DE_CUENTA_SIN_RED =
    "Sin conexión: este descuento necesita internet para que lo autorice un gerente. Aplícalo cuando vuelva la red."

/** D6: lo mismo con el PIN de gerente apagado en el negocio, o un puesto sin «Crear órdenes». */
const val DESCUENTO_DE_CUENTA_SIN_PERMISO =
    "Tu puesto no puede aplicar descuentos. Pide a alguien con el permiso «Aplicar descuentos» que lo aplique con su sesión."

/** D6: cobrar, «Pagar después» o el saldo con un descuento de cuenta sin el permiso ni un PIN vigente (carrito restaurado, otra sesión). */
const val DESCUENTO_DE_CUENTA_PIDE_GERENTE =
    "Este descuento lo autoriza un gerente. Quítalo y vuelve a ponerlo para pedir su PIN."

/**
 * D21 (r2 #1, r3 #1 y #2): la venta cambió mientras el gerente tecleaba su PIN (otro cliente, sin cliente, o se quedó sin
 * productos): el PIN no se pone. Lo decide [CartState.generacionDelPinDeCuenta].
 */
const val DESCUENTO_DE_CUENTA_CAMBIO_LA_VENTA =
    "La venta cambió mientras el gerente autorizaba. Vuelve a tocar el descuento para pedir su PIN."

/** D4: «Pagar después» con un descuento que pide aprobación, sin el permiso. */
const val APROBACION_NO_PAGAR_DESPUES =
    "Este descuento necesita la aprobación de un gerente. Cobra la venta para que la autorice con su PIN, o quita el descuento."
fun pagarDespuesGuardadaSinRed(cliente: String) = "Sin conexión: la cuenta de $cliente quedó guardada en el aparato y se sube sola."
fun pagarDespuesOtroImporte(cliente: String, registradoCents: Int, esperadoCents: Int) =
    "La cuenta de $cliente quedó por ${com.avoqado.pos.core.util.formatMoneyFromCents(registradoCents)}, " +
        "no por ${com.avoqado.pos.core.util.formatMoneyFromCents(esperadoCents)}. Revísala en el panel."
fun pagarDespuesACarritosGuardados(cliente: String) = "La venta de $cliente no se pudo dejar para después: quedó en Carritos guardados."
const val YA_SE_DEJO_PARA_PAGAR_DESPUES = "Esta venta ya se dejó para pagar después."
const val PAGAR_DESPUES_EN_CURSO = "Se está dejando esta venta para pagar después: espera a que termine."
fun pagarDespuesNiGuardada(cliente: String) =
    "La venta de $cliente no se pudo dejar para después ni guardar: quedó en Pendientes por revisar."
const val PAGAR_DESPUES_NO_SE_GUARDO = "No se pudo guardar la cuenta en el aparato. Intenta de nuevo."

/** Tablero D3 (21-oct). Mismo texto en iOS. */
const val VENTA_A_MEDIAS_CAMBIADA =
    "Esta venta ya tiene un cobro parcial: cobra primero su saldo pendiente. Quita lo que agregaste y véndelo aparte."

/**
 * hz:427d8cf9:D1. Con una parte ya cobrada, la orden del SERVIDOR ya lleva sus precios y su descuento: moverlos aquí le decía un
 * total al cliente y dejaba el resto pendiente. Tampoco se quitan: subían el total y trababan el siguiente cobro.
 */
const val PRECIO_CON_PARTE_COBRADA =
    "Esta venta ya tiene un cobro parcial: sus precios y descuentos ya no cambian. Cobra su saldo pendiente."

/** hz:427d8cf9:D4: quitar o bajar lo que falta vaciaba el carrito y la orden se quedaba debiendo sin nadie que la cobrara. */
const val LO_QUE_FALTA_NO_SE_QUITA =
    "Esta venta ya tiene un cobro parcial: lo que falta por cobrar no se quita, sólo lo que agregaste después. Cobra su saldo pendiente."

/** hz:427d8cf9:D4: abrir un carrito guardado encima soltaba la venta a medio cobrar. */
const val VENTA_A_MEDIAS_NO_SE_REEMPLAZA =
    "Esta venta ya tiene un cobro parcial: cobra primero su saldo pendiente y después restaura el carrito guardado."

/** hz:427d8cf9:D4: la mesa que llega a «Cobrar» con otra venta a medio cobrar en el carrito. Sirve también si la mesa ya se pagó. */
const val MESA_CON_VENTA_A_MEDIAS =
    "Esta venta ya tiene un cobro parcial: cobra primero su saldo pendiente. La cuenta de la mesa no cambió: revísala después en «Mesas»."

/**
 * hz:427d8cf9:D4: lo que dice «¿Vaciar carrito?» de una venta a medio cobrar. 🔴 «Cuentas» enseña esa venta pero no la cobra
 * (`puedeCobrarseDesdeLaLista`: con un pago normal ya registrado no ofrece «Cobrar»). Si un día la cobra, este texto cambia.
 * Con el cobro detenido ([CartViewModel.mensajeDeParteEnEspera]) no manda a cobrar: ahí no se puede.
 */
fun vaciarVentaAMedias(faltaCents: Int, cobroDetenido: Boolean = false): String =
    "Esta venta ya tiene un cobro parcial y faltan ${com.avoqado.pos.core.util.formatMoneyFromCents(faltaCents)}. Si la vacías, quedará " +
        "debiendo en Más › Cuentas y desde ahí no podrás cobrar lo que falta." +
        if (cobroDetenido) "" else " Cobra primero su saldo pendiente."

// D1 (26-oct, founder «B»): dividir en tienda pide conexión; una parte guardada sin red hace esperar al resto. Mismos textos en iOS.
/** D10: «Por producto» en gris — promoción + descuento de toda la cuenta (o premio). */
const val POR_PRODUCTO_CON_PROMOCION =
    "Esta venta tiene una promoción y un descuento de toda la cuenta: divídela por monto o en partes iguales."

/** D10: «Por producto» en gris — la venta lleva un premio de «producto gratis». */
const val POR_PRODUCTO_PREMIO_EMPATADO =
    "Esta venta lleva un producto gratis del premio de sellos: divídela por monto o en partes iguales."

const val DIVIDIR_SIN_CONEXION =
    "Dividir necesita conexión con Avoqado. Cobra todo junto o espera a que vuelva la conexión."
const val PARTE_SIN_RED_SUBIENDO =
    "La primera parte de esta venta se guardó sin conexión. El resto se cobra en esta misma venta en cuanto se suba."
const val PARTE_SIN_RED_POR_REVISAR =
    "La primera parte de esta venta se guardó sin conexión y quedó por revisar. Revísala en «Operaciones por revisar»: " +
        "el resto se cobra en esta misma venta cuando se resuelva."
const val PARTE_SIN_RED_YA_NO_ESTA =
    "La primera parte de esta venta ya no está en este aparato: el resto se cobra como venta aparte."
const val PARTE_SIN_RED_VENTA_PAGADA =
    "Al subir la primera parte, esta venta quedó pagada: no queda saldo por cobrar."
const val PARTE_SIN_RED_PAGADA_CON_ALGO_MAS =
    "Al subir la primera parte, esa venta quedó pagada. Lo que hay en el carrito se cobra como venta aparte."

/** El título del aviso ámbar del carrito: el de vales sólo para vales (D1 reusa el mismo aviso). */
fun tituloDelAviso(aviso: String): String = when {
    aviso == PAGAR_DESPUES_EN_CURSO -> "Pagar después"
    aviso == DIVIDIR_SIN_CONEXION -> "Sin conexión"
    aviso == VENTA_A_MEDIAS_CAMBIADA || aviso == LO_QUE_FALTA_NO_SE_QUITA || aviso == MESA_CON_VENTA_A_MEDIAS ||
        aviso.startsWith("La primera parte de esta venta") ||
        aviso.startsWith("Al subir la primera parte") -> "Venta a medio cobrar"
    else -> "Venta de vales"
}

fun parteSinRedSaldoDistinto(carritoCents: Int, servidorCents: Int): String =
    "Al subir la primera parte, Avoqado dice que esta venta debe ${com.avoqado.pos.core.util.formatMoneyFromCents(servidorCents)} " +
        "y el carrito dice ${com.avoqado.pos.core.util.formatMoneyFromCents(carritoCents)}. Revísala en «Ventas» antes de cobrar; " +
        "si vacías el carrito, el resto se cobra como venta aparte."

/** Regla 10: una venta de vales con abono que el carrito no trae. Lo pinta el aviso fijo «Cobrar saldo». */
data class SaldoDeVales(val orderId: String, val saldoCents: Int)

// MARK: - D2 · el descuento del cliente (spec 2026-11-11, «Bloque C v3»)

/**
 * La marca (`Discount.source`) del descuento de cuenta que el negocio le asignó al cliente. Es la hermana de
 * `REFERRAL_NEW_CUSTOMER` (el referido): cambiar o quitar al cliente quita sólo lo que lleva esta marca.
 */
const val DESCUENTO_DEL_CLIENTE_SOURCE = "DESCUENTO_DEL_CLIENTE"

/** El descuento del referido: nunca vuelve al restaurar un carrito sin validarse en vivo. */
internal const val REFERRAL_DISCOUNT_SOURCE = "REFERRAL_NEW_CUSTOMER"

/**
 * Al restaurar un carrito, el descuento de CUENTA. D13: el del catálogo VIVO (tipo, valor, tope y mínimo) manda sobre la foto
 * guardada. D19 (Codex r3 #5): el del CLIENTE no toma el mínimo del catálogo (como en [CartState.conMinimoDelCatalogo]). Un referido no vuelve. Sin catálogo cargado, se queda lo guardado.
 * 🔴 DINERO. D14 (Codex r1 #1): restaurar nunca convierte en cortesía lo que no lo era; ése se queda como lo puso la CAJERA (founder, 8-dic, como
 * Square: docs/audit/2026-12-08-d2-descuento-con-cupon-pos/promesa.md). El carrito de $450 volvía en $0.00 sin que nadie lo eligiera (visto en la
 * D3). Ya no pide aprobación: el SERVIDOR lee el catálogo de hoy, y una cortesía no la pide (r2 #2).
 */
internal fun descuentoDeCuentaRestaurado(guardado: Discount?, catalogoVivo: Map<String, Discount>): Discount? =
    guardado?.takeIf { it.source != REFERRAL_DISCOUNT_SOURCE }?.let { g ->
        catalogoVivo[g.id]?.let { vivo ->
            if (vivo.esCortesia && !g.esCortesia) return@let g.copy(requiresApproval = false)
            vivo.copy(
                source = g.source,
                minPurchaseAmount = if (g.source == DESCUENTO_DEL_CLIENTE_SOURCE) g.minPurchaseAmount else vivo.minPurchaseAmount,
            )
        } ?: g
    }

/** hz:9520ac8a:D4 · B: el permiso con que el SERVIDOR manda la ficha al escanear (el mismo de «Clientes»). */
const val PERMISO_VER_CLIENTES = "customers:read"

/** hz:9520ac8a:D4 · B: lo que dice el aviso cuando la tarjeta se leyó sin su ficha. */
fun textoFichaSinLeer(nombre: String?): String =
    "No se pudo consultar el descuento de ${nombreParaElDescuento(nombre)}. Para ponerlo, toca su nombre arriba del carrito › «Cambiar cliente» y elígelo otra vez."

/** El permiso que pide el descuento del cliente (y su PIN). */
const val PERMISO_DESCUENTO_DEL_CLIENTE = "discounts:apply"

/** `<Nombre>` de los textos: el del cliente, o «este cliente» si no se sabe. */
private fun nombreParaElDescuento(nombre: String?): String = nombre?.trim()?.takeIf { it.isNotEmpty() } ?: "este cliente"

/** El 403 del SERVIDOR, y lo que dicen las tres entradas al frenar una venta sin permiso ni PIN suficiente. */
fun textoNoPuedeAplicarDescuentoDelCliente(nombre: String?): String =
    "Tu puesto no puede aplicar el descuento de ${nombreParaElDescuento(nombre)}. Pide autorización o quítalo."

/** `10 %`, `12.5 %` (sin ceros de más) o `$50.00`, como en la TPV. */
internal fun textoDelValor(d: com.avoqado.pos.customers.data.model.DescuentoDelCliente): String =
    if (d.type.uppercase() == "PERCENTAGE") {
        java.math.BigDecimal.valueOf(d.value).stripTrailingZeros().toPlainString() + " %"
    } else {
        formatMoney(d.value)
    }

/** El descuento del cliente como descuento de la cuenta, con su marca. */
internal fun com.avoqado.pos.customers.data.model.DescuentoDelCliente.comoDescuentoDeCuenta(): Discount = Discount(
    id = discountId,
    name = name,
    value = value,
    type = type,
    scope = "ORDER",
    source = DESCUENTO_DEL_CLIENTE_SOURCE,
    maxDiscountAmount = maxDiscountAmount,
)

/**
 * D2: lo que el descuento del cliente le quita a la cuenta al ponerse con «Usar el de…» o con el PIN: el otro descuento de cuenta y el
 * premio, como se dicen en los avisos («Manual 5 %», «el premio «Café gratis»»). null = nada.
 */
internal fun CartState.loQueReemplazaElDelCliente(): List<String>? = listOfNotNull(
    orderDiscount?.takeUnless { descuentoEsDelCliente }?.let { "«${it.name}»" },
    pendingStampReward?.let { "el premio «${it.etiqueta}»" },
).takeIf { it.isNotEmpty() }

/** D2: lo que descontaría [d] (el descuento del cliente) en esta cuenta; el de ahora si ya está puesto (con su monto congelado). */
/**
 * 🔴 DINERO (D21, hz:a3cf9914:D21). El valor del descuento de cuenta en la llave del PIN: `p<diezmilésimas de %>` hacia ARRIBA (el
 * manual admite más decimales que el catálogo: el límite del SERVIDOR nunca queda bajo lo que cobra la caja, Codex plan r2 #1) o
 * `m<centavos>` con el mismo redondeo de [Discount.calculateDiscount]. Lee [Discount.valorEfectivo], lo mismo que rebaja el carrito: con
 * el `value` guardado, el PIN de una cortesía en 0 no cubría nada y el SERVIDOR rechazaba la venta siempre (hz:a3cf9914:D14).
 */
internal fun valorDelPinDeCuenta(d: Discount): String {
    val valor = java.math.BigDecimal.valueOf(d.valorEfectivo)
    return when (d.discountType) {
        com.avoqado.pos.pos.data.model.DiscountType.PERCENTAGE ->
            "p" + valor.multiply(java.math.BigDecimal(10000)).setScale(0, java.math.RoundingMode.CEILING).toPlainString()
        com.avoqado.pos.pos.data.model.DiscountType.FIXED ->
            "m" + valor.multiply(java.math.BigDecimal(100)).setScale(0, java.math.RoundingMode.HALF_UP).toPlainString()
    }
}

/** D21 r1 #2: lo que el GERENTE autoriza, legible aunque el carrito esté vacío («12.5 %», «$15.00»); [Discount.displayValue] trunca el %. */
internal fun valorLegibleDelPinDeCuenta(d: Discount): String = when (d.discountType) {
    com.avoqado.pos.pos.data.model.DiscountType.PERCENTAGE ->
        java.math.BigDecimal.valueOf(d.valorEfectivo).stripTrailingZeros().toPlainString() + " %"
    com.avoqado.pos.pos.data.model.DiscountType.FIXED ->
        // D21 r2 #2: sin pasar por centavos en Int (un monto enorme se desbordaba y el GERENTE leía otro).
        formatMoney(java.math.BigDecimal.valueOf(d.value).setScale(2, java.math.RoundingMode.HALF_UP).toDouble())
}

internal fun CartState.montoDelDescuentoDelCliente(d: Discount): Int =
    if (descuentoEsDelCliente) orderDiscountCents else copy(orderDiscount = d, descuentoDeCuentaCongelado = null).orderDiscountCents

/**
 * D2: por qué el descuento del cliente no está (o no alcanza) en la cuenta. Se pinta en el carrito bajo los descuentos; [boton]
 * dispara [accion]. null en el carrito = nada que decir.
 */
data class AvisoDescuentoDelCliente(val texto: String, val accion: Accion? = null, val boton: String? = null) {
    enum class Accion { PEDIR_AUTORIZACION, USAR_EL_DEL_CLIENTE }

    companion object {
        fun pedirAutorizacion(texto: String, conBoton: Boolean) =
            AvisoDescuentoDelCliente(texto, Accion.PEDIR_AUTORIZACION.takeIf { conBoton }, "Pedir autorización".takeIf { conBoton })
    }
}

/**
 * D2: el aviso que toca, de puro estado (sin red sólo cuenta si [sinRedAlPedir]: el último «Pedir autorización» no salió).
 * - Puesto: con permiso nada; sin PIN válido de ESTE cliente, el texto del 403 (un carrito restaurado por otra sesión); con PIN
 *   cuyo tope ya no alcanza, «subió a $X».
 * - Sin poner (y no quitado): combo ⇒ no se pone solo; con permiso o PIN ⇒ «Usar el de <Nombre>»; sin ellos ⇒ PIN (con otro
 *   descuento o premio también: el cambio se hace hasta que el gerente autoriza). Mesas: ni se pone ni se avisa (fase 3).
 */
internal fun avisoDelDescuentoDelCliente(
    estado: CartState,
    cliente: CartViewModel.SelectedCustomer?,
    conPermiso: Boolean,
    pinPrendido: Boolean,
    sinRedAlPedir: Boolean,
): AvisoDescuentoDelCliente? {
    val nombre = nombreParaElDescuento(cliente?.name)
    val sinRed = AvisoDescuentoDelCliente.pedirAutorizacion(
        "Sin conexión: pedir la autorización del descuento de $nombre necesita internet.", conBoton = true,
    )
    if (estado.descuentoEsDelCliente) {
        if (estado.puedeCrearOrdenConDescuentoDelCliente(cliente?.id, conPermiso)) return null
        if (sinRedAlPedir) return sinRed
        val autorizacion = estado.autorizacionDelDescuento
            ?.takeIf { it.customerId == cliente?.id && it.discountId == estado.orderDiscount?.id }
        val texto = if (autorizacion == null) {
            textoNoPuedeAplicarDescuentoDelCliente(cliente?.name)
        } else {
            "El descuento de $nombre subió a ${formatCents(estado.orderDiscountCents)}: pide autorización otra vez."
        }
        return AvisoDescuentoDelCliente.pedirAutorizacion(texto, conBoton = pinPrendido)
    }
    val d = cliente?.descuentoDelCliente ?: return null
    if (cliente.id in estado.descuentosDeClienteQuitados || estado.items.any { it.locked }) return null
    val valor = textoDelValor(d)
    val autorizado = estado.autorizacionDelDescuento?.let { it.customerId == cliente.id && it.discountId == d.discountId } == true
    return when {
        estado.items.any { it.isPromotionLine } ->
            AvisoDescuentoDelCliente("Con combos en la cuenta el descuento de $nombre no se pone solo.")
        // Lo puede poner el puesto (o el PIN que ya trae): con otro descuento o premio en la cuenta, se ofrece cambiarlo; sin
        // nada que lo bloquee es sólo el respaldo (se pone solo), y nunca se queda la cajera sin saber que el cliente tiene uno.
        conPermiso || autorizado -> AvisoDescuentoDelCliente(
            "$nombre tiene $valor de descuento.", AvisoDescuentoDelCliente.Accion.USAR_EL_DEL_CLIENTE, "Usar el de $nombre",
        )
        sinRedAlPedir -> sinRed
        // Sin monto (carrito vacío) no hay nada que autorizar todavía: el botón sale con el primer artículo. Si con el PIN se va a
        // quitar otro descuento o el premio, se dice ANTES de pedirlo.
        else -> AvisoDescuentoDelCliente.pedirAutorizacion(
            "$nombre tiene $valor de descuento. Tu puesto no puede aplicarlo" +
                (estado.loQueReemplazaElDelCliente()?.let { "; con la autorización se quita ${it.joinToString(" y ")}." } ?: "."),
            conBoton = pinPrendido && estado.montoDelDescuentoDelCliente(d.comoDescuentoDeCuenta()) > 0,
        )
    }
}

@HiltViewModel
class CartViewModel @Inject constructor(
    val productsRepository: ProductsRepository,
    val discountsRepository: DiscountsRepository,
    private val savedCartsRepository: SavedCartsRepository,
    private val authRepository: AuthRepository,
    private val secureStorage: SecureStorage,
    private val activeCartState: ActiveCartState,
    private val orderRepository: OrderRepository,
    private val staffRepository: StaffRepository,
    private val classCheckoutSeed: ClassCheckoutSeed,
    private val validateReferralUseCase: ValidateReferralUseCase,
    private val planManager: PlanManager,
    private val tableSession: com.avoqado.pos.tables.data.TableSession,
    private val customerDisplay: com.avoqado.pos.customerdisplay.CustomerDisplayState,
    private val areaTicketRepository: AreaTicketRepository,
    private val walletScanRepository: com.avoqado.pos.loyalty.data.WalletScanRepository,
    /**
     * Lector de pistola (USB/Bluetooth). Lleva default para que las pruebas que construyen
     * este ViewModel a mano no tengan que conocerlo: Hilt inyecta siempre el singleton real
     * (el que alimenta `MainActivity`), y la app nunca usa el default.
     */
    private val lectorHidBus: com.avoqado.pos.pos.data.LectorHidBus = com.avoqado.pos.pos.data.LectorHidBus(),
    private val serviceCoursesRepository: com.avoqado.pos.tables.data.ServiceCoursesRepository? = null,
    /** D1 (26-oct): la parte de una venta dividida que se guardó sin red. Default para las pruebas que no la usan. */
    private val cashPaymentRepository: com.avoqado.pos.payment.data.CashPaymentRepository? = null,
    /** D1 (26-oct): «Dividir» en tienda pide conexión con Avoqado. Sin monitor (pruebas) se da por conectado. */
    private val connectivityMonitor: com.avoqado.pos.core.util.ConnectivityMonitor? = null,
    /** «Pagar después» sin red (27-oct). Default para las pruebas que no la usan; sin ella no se difiere. */
    private val payLaterQueue: com.avoqado.pos.payment.data.PayLaterQueue? = null,
    /** D4 (5-nov): la obligación de entregar un paquete vendido, en disco antes de cobrar. Default para las pruebas que no la usan. */
    private val pendingGrantQueue: com.avoqado.pos.customers.data.PendingGrantQueue? = null,
    /** D2: el PIN del gerente para el descuento del cliente. Default para las pruebas que no lo usan; sin él no se ofrece el PIN. */
    private val managerOverrideCoordinator: com.avoqado.pos.core.data.network.ManagerOverrideCoordinator? = null,
    /**
     * na5c51e4: el PIN de gerente vigente (el que también trae el refresco suave). Default para las pruebas que no lo usan;
     * sin él se lee lo guardado, como antes.
     */
    private val tpvSettingsRepository: com.avoqado.pos.tpvsettings.data.TpvSettingsRepository? = null,
    /** D39 (atajo «Usar puntos»): el saldo del cliente antes de crear la cuenta. Default para las pruebas que no lo usan. */
    private val tableServiceRepository: com.avoqado.pos.tables.data.TableServiceRepository? = null,
    /** D39 (atajo): la cuenta que se abre en Más › Pedidos con «Recompensas». Default para las pruebas que no lo usan. */
    private val puertaDeRecompensas: PuertaDeRecompensas? = null,
    /** hz:83064746:D5: a quién preguntarle por un cobro con tarjeta en duda. Default para las pruebas que no lo usan. */
    private val terminalPaymentService: com.avoqado.pos.payment.data.TerminalPaymentService? = null,
    /** hz:3d4be3d8:D3: el descuento que la caja pone sola al agregar. Default para las pruebas que no lo usan. */
    private val ponAutomaticos: com.avoqado.pos.pos.domain.PonAutomaticos? = null,
) : ViewModel() {

    /**
     * De quién es esta pantalla. Al entrar otra persona se pinta una nueva, pero ésta sigue viva por dentro: con el servidor sin contestar, lo
     * que «Cobrar» pide en fila salía después, con la sesión de quien entró, y a la de cocina le abría el PIN de gerente («Para ver al
     * equipo») sin haber tocado nada (hz:7f6c365e:D3). Lo que le falte por pedir ya no se pide.
     */
    private val persona = secureStorage.userId

    /** Con qué sesión pide esta pantalla, o `null` si ya entró otra persona. El sello se lee ANTES: si entra justo después, la petición no sale con la suya. */
    private fun sesionDeEstaPantalla(): PasadaConSello? = PasadaConSello(secureStorage.generacion).takeIf { secureStorage.userId == persona }

    private suspend fun pedirDescuentos() { withContext(sesionDeEstaPantalla() ?: return) { discountsRepository.fetchDiscounts() } }

    /**
     * Rumbo A (hz:ca384958:D3): toda escritura del carrito pasa por [sinUsarSinVencido]: «Usar sin …» aceptado se BORRA en cuanto la venta
     * cambia y no revive si vuelve a como estaba. Antes, cada renglón de producto sin categoría la toma del catálogo ([conCategoriaDelCatalogo]).
     */
    private val _cartState = MutableStateFlow(defaultCartState()).normalizado { it.conCategoriaDelCatalogo(productsRepository.products.value) }
    val cartState: StateFlow<CartState> = _cartState.asStateFlow()

    /**
     * Códigos que llegan del lector de pistola. La pantalla los mete por el MISMO camino
     * que un escaneo de cámara ([resolveScannedBarcode]): producto, vale, báscula o la
     * tarjeta del cliente — el lector sirve para todo lo que la cámara ya leía.
     */
    val codigosEscaneados: kotlinx.coroutines.flow.SharedFlow<com.avoqado.pos.pos.data.CodigoLeido>
        get() = lectorHidBus.leidos

    /** La misma puerta que `MainActivity.dispatchKeyEvent`, para una hoja (otra ventana) abierta sobre el cobro. */
    fun procesarTecla(evento: android.view.KeyEvent): Boolean = lectorHidBus.procesar(evento)

    /**
     * Cuántas veces el cobro APLICÓ un código leído: la hoja de tallas abierta antes de ese momento se cierra para no tapar lo
     * que abrió (D6, Codex r2). Es un contador y no un aviso suelto: la hoja compara con el que había al tocar la familia, así
     * que un cierre que llega entre el toque y el momento en que la hoja empieza a escuchar no se pierde (Codex r4 #1).
     */
    private val _cierresDeHojas = MutableStateFlow(0)
    val cierresDeHojas: StateFlow<Int> = _cierresDeHojas.asStateFlow()
    fun cerrarHojas() { _cierresDeHojas.update { it + 1 } }

    /**
     * 🔴 DINERO. El CARRITO —no la pantalla— sabe si hay un cobro abierto y cuántos códigos leídos se están consultando.
     * Vive aquí porque la pantalla se recrea (cambiar de pestaña) y con ella se perdía: un vale lento podía entrar después
     * de abrir el cobro, sin cobrarse (pendientes del 19-oct, Codex r1 #2 a r4 #1). Con el cobro abierto, lo leído no toca
     * el carrito ([resolveScannedBarcode]); mientras haya consultas, el cobro no se abre (`CheckoutScreen.proceedToPayment`).
     */
    @Volatile var cobroAbierto: Boolean = false
        private set(value) {
            field = value
            // Bloqueo de pantalla (hz:5e806e4b): con el cobro abierto (la entrada común del botón y de F12) la caja no está en reposo.
            com.avoqado.pos.bloqueo.PantallaDelPos.cobroAbierto.value = value
        }
    fun abrirCobro() {
        cobroAbierto = true
        // D9 (Codex r4 #1): abrir otro cobro (otra orden que pudo quedar viva) acaba con el PIN por pedir de la venta anulada.
        carritoAlSoltarPin = null
    }

    /** Un carrito que se va con el cobro abierto no deja la caja «sin reposo» para siempre (bloqueo de pantalla, hz:5e806e4b). */
    /** hz:e218a244:D1 (Codex r6 #2): un carrito cuya pantalla ya se fue no frena «Cambiar usuario». */
    @Volatile private var cerrado = false

    override fun onCleared() {
        cerrado = true
        if (cobroAbierto) com.avoqado.pos.bloqueo.PantallaDelPos.cobroAbierto.value = false
        super.onCleared()
    }

    /**
     * hz:e218a244:D1 (full-testing en la SAMSUNG): lo que impide soltar esta venta ANTES de que alguien teclee su PIN en «Cambiar
     * usuario». Un cobro parcial no se puede guardar y, tras el relevo, quien entra no tiene de dónde cobrar su saldo: se frena aquí
     * con el mismo texto del botón «Guardar carrito». null = se puede cambiar (lo demás se guarda solo al entrar otra persona).
     */
    fun motivoParaNoCambiarDePersona(): String? {
        if (cerrado || _cartState.value.isEmpty) return null
        val porLaVenta = bloqueoDeEntrega()
            ?: com.avoqado.pos.payment.presentation.VALES_CON_ABONO.takeIf { vaciarBloqueadoPorAbono() }
            ?: VENTA_A_MEDIAS_NO_SE_GUARDA.takeIf { hayVentaAMedias() }
        // hz:427d8cf9:D4: la venta a medio cobrar se dice también con el cobro del resto abierto: «Cerrar sesión» y la sucursal frenan con ese motivo.
        if (porLaVenta != VENTA_A_MEDIAS_NO_SE_GUARDA && cobroLoImpide(avisar = false)) {
            return "Termina el cobro en curso antes de cambiar de usuario."
        }
        return porLaVenta ?: PAGAR_DESPUES_EN_CURSO.takeIf { _pagarDespuesEnCurso.value != null }
    }

    /** ¿Se perdería algo si se va la pantalla de «Cobrar»? (hz:d4b40380:D1) */
    fun hayVentaEnCobrar(): Boolean = !cerrado && (cobroAbierto || !_cartState.value.isEmpty)

    /**
     * hz:e218a244:D1: la pantalla se rehace para los permisos de quien entra con su PIN, lo que destruye este carrito; también con la
     * MISMA persona si cambiaron sus permisos o el plan (hz:d4b40380:D1). La venta a medias se guarda antes en «Carritos
     * guardados» (como Shopify POS Pro; Odoo la conserva), con la misma copia y las mismas protecciones que el botón «Guardar carrito»
     * (la tarjeta en duda de hz:83064746:D5 incluida). Lo que ese botón no deja guardar (cobro parcial, vales con abono…) se dice.
     */
    fun guardarAlEntrarOtraPersona(): String? {
        val venta = _cartState.value
        if (venta.isEmpty) return null
        val total = venta.totalDisplay
        // hz:77a30fe8:D8: sin sucursal, la sesión se cerró sola: quien tiene varias puede volver a entrar a otra, así que se dice cuál es.
        val sucursal = if (secureStorage.venueId != null) null
        else secureStorage.venuesList.takeIf { it.size > 1 }?.firstOrNull { it.id == sucursalDeLaVenta }?.name
        if (saveCurrentCart()) return ventaGuardadaAlCambiarDePersona(total, sucursal)
        return ventaNoGuardadaAlCambiarDePersona(
            total,
            "Tenía un cobro en curso: revisa en «Ventas»${sucursal?.let { " de $it" }.orEmpty()} si se cobró antes de volver a capturarla."
                .takeIf { cobroLoImpide(avisar = false) }
                ?: bloqueoDeEntrega()
                ?: com.avoqado.pos.payment.presentation.VALES_CON_ABONO.takeIf { vaciarBloqueadoPorAbono() }
                ?: VENTA_A_MEDIAS_NO_SE_GUARDA.takeIf { hayVentaAMedias() }
                ?: "Se estaba dejando para pagar después: revisa en «Cuentas» si quedó.".takeIf { _pagarDespuesEnCurso.value != null }
                // Los renglones de vale no se guardan: el vale sigue apartado y se vuelve a escanear.
                ?: "Trae vales: vuelve a escanearlos.".takeIf { venta.items.any { it.locked } }
                // Lo único que queda es el disco del aparato (Codex r1 #3 y r2 #3).
                ?: VENTA_NO_SE_GUARDO_EN_EL_APARATO,
        )
    }

    /**
     * 🔴 DINERO (D9). Con el cobro abierto, la venta que se cobra (su foto) no cambia por nada que no sea el propio cobro: un
     * toque que termina tarde, una ventana que quedó abierta, el PIN o el referido que llegan tarde, la clase de «Inscribir y
     * cobrar». Cada entrada de la cajera y cada resultado tardío lo consulta AL PRINCIPIO, antes de cualquier efecto (disco,
     * red, colas): o pasa todo o no pasa nada. Antes cada camino de la pantalla traía su barrera y siempre faltaba otro (D8).
     * Mapa de entradas: docs/audit/2026-11-18-carrito-con-cobro-abierto/promesa.md.
     */
    private fun cobroLoImpide(avisar: Boolean = true): Boolean {
        if (!cobroAbierto || escribeElCobro.get() > 0) return false
        if (avisar) _avisoDelCobroAbierto.value = AVISO_COBRO_ABIERTO
        return true
    }

    /**
     * 🔴 DINERO (hz:427d8cf9:D1). Con una parte ya cobrada, la orden del SERVIDOR lleva sus precios y su descuento, y nadie se los vuelve a
     * decir: un 10 % puesto aquí cobraba $180 de un saldo de $200 y la venta quedaba debiendo $20. El precio de lo que falta ya no se
     * mueve, ni para abajo ni para arriba (quitarlo trababa el siguiente cobro). Un carrito vacío no tiene precio que cuidar: al pagar
     * todo «Por producto» la venta termina y ningún descuento, ni el de la clienta ni el puesto a mano, pasa a la siguiente
     * (hz:427d8cf9:D3).
     */
    internal fun precioYaDecidido(): Boolean = hayVentaAMedias() && !_cartState.value.isEmpty

    /** Lo consulta todo lo que la cajera toca y mueve el precio, junto a [cobroLoImpide]. true = no se hace, y se dice por qué. */
    private fun parteCobradaLoImpide(avisar: Boolean = true): Boolean {
        if (!precioYaDecidido() || escribeElCobro.get() > 0) return false
        if (avisar) _avisoDeDescuento.value = PRECIO_CON_PARTE_COBRADA
        return true
    }

    /**
     * Lo que escribe el propio cobro (aplicar lo cobrado, «Saldo pendiente», vaciar al terminar, recuperar la foto, traer los
     * vales del servidor) llama por dentro a entradas con candado. La marca es POR HILO: un toque de la cajera que corre en otro
     * hilo a la vez no se cuela por ella.
     */
    private val escribeElCobro = ThreadLocal.withInitial { 0 }
    private inline fun <T> delCobro(bloque: () -> T): T {
        escribeElCobro.set(escribeElCobro.get() + 1)
        try { return bloque() } finally { escribeElCobro.set(escribeElCobro.get() - 1) }
    }

    /** Para lo que la pantalla decide sin pasar por el carrito (la división de «Dividir»): con el cobro abierto, avisa y dice que no. */
    fun avisarSiElCobroEstaAbierto(): Boolean = cobroLoImpide()

    /**
     * El «vaciarVenta» del cobro con saldo de tarjeta de regalo: sí vacía con el cobro abierto. hz:a029cb6b:D26: termina la venta, así
     * que también suelta a la clienta (si no se cobró, [restaurarFotoDelCobro] la regresa con su foto); si no, la siguiente era suya.
     */
    fun vaciarDesdeElCobro() = delCobro { finalizarVenta() }

    /** Se pinta ENCIMA del cobro: la cajera tocó algo que ya no entró a la venta que se cobra. */
    private val _avisoDelCobroAbierto = MutableStateFlow<String?>(null)
    val avisoDelCobroAbierto: StateFlow<String?> = _avisoDelCobroAbierto.asStateFlow()
    fun consumeAvisoDelCobroAbierto() { _avisoDelCobroAbierto.value = null }

    /**
     * Cierra el cobro. [correccion] = lo que dejó un 409 `ORDER_TOTAL_CHANGED` (D7, hz:ca384958:D7; `PaymentFlowViewModel.tomarTotalCambiado`):
     * sin default, así que toda salida del cobro la pasa. Se toma SÓLO si el cobro seguía abierto (con él abierto el carrito no pudo
     * cambiar) y antes de volver a pintar la pantalla del cliente; con el cobro ya cerrado se descarta (la cajera pudo cambiar la venta).
     */
    fun cerrarCobro(
        correccion: com.avoqado.pos.pos.data.model.TotalCambiadoDelCobro?,
        /**
         * Fase 2 (hz:ca384958:D3): «quitar salvo prueba» (`PaymentFlowViewModel.tomarPremioTrasSalir`). SIN default, como [correccion]:
         * toda salida del cobro lo pasa. Se aplica DESPUÉS de cerrar (con el cobro abierto el premio no se cambia) y sólo a SU venta.
         */
        premioTrasSalir: com.avoqado.pos.pos.data.model.PremioTrasSalir?,
    ) {
        val estabaAbierto = cobroAbierto
        if (estabaAbierto && correccion != null) delCobro {
            // Todo 409 del combo (también el «no» de S4 a un «Usar sin …» que ya no hace falta) deja el premio y «Cobrar» cotiza otra vez.
            val s = _cartState.value
            if (s.premioEsCombo) aplicarTotalCambiadoDelCombo(correccion) else aplicarTotalCambiado(correccion)
            // Dirección B (hz:ca384958:D3): el cliente ya pagó por fuera y el SERVIDOR no creó nada: se dice que ese pago no quedó registrado.
            val pagado = correccion.pagadoPorFueraCents
            if (pagado != null && s.identidadDeVenta == correccion.identidadDeVenta) _avisoDelTotal.update { aviso ->
                listOfNotNull(aviso?.takeIf { it != com.avoqado.pos.loyalty.data.COMBO_TOTAL_CAMBIO },
                    com.avoqado.pos.pos.data.model.avisoDePagoPorFueraSinRegistrar(pagado, correccion.propinaPorFueraCents)).joinToString("\n")
            }
        }
        cobroAbierto = false
        soltarVentaYaCobrada()   // sus vales se soltaron con el cobro abierto (hz:15ec4b14:D11)
        premioTrasSalir?.let { tras ->
            val s = _cartState.value
            if (s.identidadDeVenta == tras.identidadDeVenta && s.pendingStampReward?.id == tras.premioId) {
                if (tras.quitar) {
                    _cartState.update { if (it.pendingStampReward?.id == tras.premioId) it.copy(pendingStampReward = null) else it }
                    ponerDescuentoDelClienteSiToca()
                }
                _avisoDelPremio.value = tras.aviso
            }
        }
        // Rumbo A (A5): un «no» del SERVIDOR (premio de vuelta al carrito, o el total cambiado de D7) vence la cotización del combo.
        if (premioTrasSalir != null || correccion != null) _cartState.update { it.copy(cotizacionDelCombo = null) }
        _avisoDelCobroAbierto.value = null   // decía «cancela el cobro»: ya no aplica (Codex r2 #11)
        vendedoresPorAplicar?.let { vendedoresPorAplicar = null; aplicarVendedores(it) }
        if (cocinaPorAplicar) { cocinaPorAplicar = false; freezePreparationForPendingProducts() }
        // Mientras estuvo abierto, el carrito vivo no se pintaba en la pantalla del cliente (Codex r5 #7: la venta de tarjetas).
        if (estabaAbierto) refreshCustomerDisplay()
        // D4: lo que la venta intentó cobrar ya no está en pantalla: desde ahora lo decide su evidencia (también su duda).
        pendingGrantQueue?.soltarVenta()
    }
    /** Flujo (no un contador suelto) para que «Pagar después» pueda ESPERAR a que lleguen antes de separar la venta (R3-2). */
    private val consultasDeCodigo = MutableStateFlow(0)
    val hayConsultasDeCodigo: Boolean get() = consultasDeCodigo.value > 0

    /**
     * D8 (hz:ca384958): las tarjetas de cliente que se están leyendo ahora, cada una con la venta y el cliente que tenía al escanearla
     * (la pantalla sólo aplica la lectura si el cliente sigue siendo ése). Mientras haya una, el carrito dice «Buscando cliente…».
     */
    private val _tarjetasEnLectura = MutableStateFlow<Set<TarjetaEnLectura>>(emptySet())
    val tarjetasEnLectura: StateFlow<Set<TarjetaEnLectura>> = _tarjetasEnLectura.asStateFlow()
    /** D8: una lectura en curso: la tarjeta, el cliente de la venta al escanearla y la venta. */
    data class TarjetaEnLectura(val tarjeta: String, val clienteId: String?, val venta: String)

    private val _staffOptions = MutableStateFlow<List<StaffMember>>(emptyList())
    val staffOptions: StateFlow<List<StaffMember>> = _staffOptions.asStateFlow()

    private var turnoDelEquipo = 0
    private val _isStaffLoading = MutableStateFlow(false)
    val isStaffLoading: StateFlow<Boolean> = _isStaffLoading.asStateFlow()

    // Aviso NO bloqueante al agregar un producto que marca 0 o menos: la venta
    // procede y el inventario quedará en negativo (señal de descuadre). La UI lo
    // pinta como toast ámbar y lo consume con consumeStockWarning().
    private val _stockWarning = MutableStateFlow<String?>(null)
    val stockWarning: StateFlow<String?> = _stockWarning.asStateFlow()

    fun consumeStockWarning() {
        _stockWarning.value = null
    }

    // D13 (IVA por producto, plan 7a): aviso ámbar al restaurar un carrito guardado que sumaba impuesto aparte. Se pinta
    // como `stockWarning` y se consume con consumeAvisoDelCarrito(). Espejo de `avisoDelCarrito` en iOS.
    private val _avisoDelCarrito = MutableStateFlow<String?>(null)
    val avisoDelCarrito: StateFlow<String?> = _avisoDelCarrito.asStateFlow()

    fun consumeAvisoDelCarrito() {
        _avisoDelCarrito.value = null
    }

    private fun avisarSiAgotado(product: Product) {
        if (product.isOutOfStock) {
            _stockWarning.value = "\"${product.name}\" marcaba 0 en inventario. Se agregó a la venta: revisa tus existencias."
        }
    }

    private val _staffError = MutableStateFlow<String?>(null)
    val staffError: StateFlow<String?> = _staffError.asStateFlow()

    // MARK: - Split de mostrador: la venta que quedó a medio cobrar

    /**
     * 🔴 DINERO. Vínculo entre el carrito ACTUAL y la orden que ya está abierta
     * porque una parte de esta misma venta ya se cobró.
     *
     * Vive aquí, y no en el flujo de pago, por una razón concreta: el carrito
     * ES la venta. Al morir el carrito muere el vínculo, así que el id no puede
     * sobrevivir a la venta que lo creó — que es el único riesgo real de todo
     * esto (un id de más cobra la venta NUEVA contra la orden vieja).
     *
     * @param itemIds  qué renglones venían de esa venta.
     * @param totalCents  cuánto valía el carrito al quedar el saldo.
     */
    private data class PendingSplitOrder(
        /** null mientras espera a que suba su parte guardada sin red ([parteEnCola]). */
        val orderId: String?,
        val itemIds: Set<String>,
        val totalCents: Int,
        /** Foto exacta de los renglones y del descuento de cuenta al quedar el saldo (regla 11: venta de vales con abono). */
        val renglones: List<CartItem> = emptyList(),
        val descuentoDeCuenta: Discount? = null,
        /** D1: la llave en `pending_payments` de la parte que se guardó sin red; mientras no suba, el resto no se cobra. */
        val parteEnCola: String? = null,
        /** D1: nació de una parte sin red ⇒ el carrito tiene que seguir EXACTO (un descuento lo abarataría, Codex r2 #5). */
        val exacta: Boolean = false,
    )

    private val _pendingSplitOrder = MutableStateFlow<PendingSplitOrder?>(null)

    /**
     * 🔴 DINERO. La orden contra la que corre el cobro que está ABIERTO ahora
     * mismo. Se congela al abrir el cobro ([resolvePendingSplitOrderForCharge])
     * y se suelta al cerrarlo ([releaseChargingOrder]).
     *
     * **Vive en el ViewModel para sobrevivir a que se recree la Activity.** Antes
     * era un `remember` de la pantalla y bastaba **girar la tablet** —o cambiar
     * tamaño de fuente, tema, idioma— para perderlo: `MainActivity` no declara
     * `configChanges`, la pantalla de cobro sí revive (`rememberSaveable`) pero
     * el vínculo no, y la parte 2 volvía a crear una SEGUNDA orden. El bug
     * original, entero, en una tablet de mostrador que alguien gira.
     *
     * 🔴 Es una propiedad simple **a propósito, no un StateFlow**: se lee durante
     * la composición y NO debe reaccionar sola. Congelarlo es el punto — si
     * cambiara a media venta, `PaymentFlowScreen` reiniciaría su `LaunchedEffect`
     * y borraría la pantalla de recibo. Cada cambio real va acompañado de una
     * escritura a `showPaymentFlow`, que es lo que recompone.
     *
     * 🔴 Por esa misma razón **`clearCart()` NO lo toca**, aunque sí borre el
     * vínculo durable de abajo: el checkout llama a `clearCart()` DENTRO de
     * `onPaymentCommitted`, con el recibo todavía en pantalla. Soltarlo ahí
     * cambiaba el valor a media venta y reiniciaba el cobro encima del recibo —
     * lo cazó su propio test. No hace falta: [resolvePendingSplitOrderForCharge]
     * lo reescribe SIEMPRE (id o null) antes de cada cobro, así que nunca se lee
     * uno viejo.
     */
    var chargingAgainstOrderId: String? = null
        private set

    /** Se cerró el flujo de cobro (terminó, se canceló, o se resolvió otro). */
    fun releaseChargingOrder() {
        chargingAgainstOrderId = null
    }

    // MARK: - Membresías capturadas al abrir el cobro

    /** Las membresías que este cobro tiene que otorgar, y a quién. [venta] es su fila en `PendingGrantQueue`. */
    data class PendingPackGrant(val customerId: String, val packIds: List<String>, val venta: String? = null)

    /**
     * 🔴 DINERO. Membresías (credit packs) que el carrito llevaba al abrirse el
     * cobro, junto con el cliente que las recibe. Se congelan aquí y se entregan
     * cuando el pago se confirma.
     *
     * **Vive en el ViewModel por la MISMA razón que [chargingAgainstOrderId]:
     * para sobrevivir a que se recree la Activity.** Era un `remember` pelón de
     * `CheckoutScreen`, dos líneas más arriba del vínculo de orden y con el mismo
     * defecto — pero éste cuesta dinero de verdad: el cliente compra "Membresía
     * 10 clases $500", el cajero toca Cobrar, **gira la tablet** (o Android entra
     * en modo oscuro al anochecer, o cambia el tamaño de fuente), la Activity se
     * recrea, `showPaymentFlow` revive porque es `rememberSaveable` y esto volvía
     * a null. Se cobraban los $500, `grantPacks` no se llamaba nunca y
     * `clearCart()` borraba la evidencia: cliente sin una sola clase.
     *
     * Igual que el vínculo de orden, **`clearCart()` no lo toca**: se reescribe
     * SIEMPRE al abrir el cobro ([capturePendingPackGrant]), así que nunca se
     * puede leer uno viejo.
     *
     * 🔴 Y si el PROCESO muere, esta variable se va con él: la obligación completa vive en disco ([PendingGrantQueue], D4), escrita
     * antes de cobrar. Esta copia sólo dice qué venta confirmar.
     */
    var pendingPackGrant: PendingPackGrant? = null
        private set

    /**
     * Congela las membresías del carrito al abrir el cobro y las deja en disco ANTES de cobrar. Escribe siempre —
     * con `null` cuando no hay cliente o no hay packs— para que una venta nunca
     * herede la captura de la anterior.
     *
     * Una pieza por cada una cobrada: la línea se cobra por su cantidad.
     *
     * @return false = el disco no aceptó y el cobro no debe abrirse: se cobraría algo que nadie sabría entregar si la app muere.
     */
    fun capturePendingPackGrant(customerId: String?, cart: CartState, customerName: String? = null): Boolean {
        val id = customerId?.trim()?.takeIf { it.isNotEmpty() }
        val lineas = if (id == null) {
            emptyList()
        } else {
            cart.items.flatMap { item ->
                val pack = item.type as? CartItemType.CreditPack ?: return@flatMap emptyList()
                (1..item.quantity).map { n ->
                    com.avoqado.pos.customers.data.LineaDePaquete("${item.id}#$n", pack.packId, item.name, item.unitPrice, pack.saleProof)
                }
            }
        }
        pendingPackGrant = if (id == null || lineas.isEmpty()) null else PendingPackGrant(id, lineas.map { it.packId }, cart.identidadDeVenta)
        return pendingGrantQueue?.armar(cart.identidadDeVenta, lineas, id, customerName) ?: true
    }

    /**
     * Entrega las membresías UNA sola vez: devolver y limpiar en el mismo acto,
     * para que un segundo commit del mismo cobro no las otorgue por duplicado. El cobro ya consta: su fila pasa a por entregar.
     */
    fun consumePendingPackGrant(): PendingPackGrant? {
        val grant = pendingPackGrant
        pendingPackGrant = null
        grant?.venta?.let { pendingGrantQueue?.marcarCobrada(it) }
        return grant
    }

    /**
     * Marca el carrito TAL COMO ESTÁ AHORA como la continuación de [orderId].
     * Se llama desde el checkout justo después de dejar el saldo en el carrito
     * (o de quitar los artículos ya cobrados, en el split por artículos).
     *
     * `null` o vacío borra el vínculo — es la forma explícita de cerrar la venta.
     */
    fun markPendingSplitOrder(orderId: String?) {
        val id = orderId?.trim()?.takeIf { it.isNotEmpty() }
        if (id == null) {
            _pendingSplitOrder.value = null
            return
        }
        val cart = _cartState.value
        _pendingSplitOrder.value = PendingSplitOrder(
            orderId = id,
            itemIds = cart.items.map { it.id }.toSet(),
            totalCents = cart.totalCents,
            renglones = cart.items,
            descuentoDeCuenta = cart.orderDiscount,
        )
        // Si es la orden de la sesión de vales, ya tiene un abono aunque su copia no lo diga: que no vuelva a proyectarse
        // aunque luego se vacíe el carrito (D3, Codex r1). El saldo es lo que quedó en el carrito (regla 10).
        areaTicketRepository.session.marcarConAbono(id, saldoCents = cart.totalCents)
        Log.d("🛒", "Split de mostrador a medias: la venta sigue contra la orden $id")
    }

    /** La venta de vales con abono vigente, si hay una (su orden ya armada). */
    private fun ventaDeValesConAbono(): AreaTicketCheckout? =
        areaTicketRepository.session.current()?.takeIf { it.tieneAbono() && it.order != null }

    /**
     * 🔴 DINERO (regla 10). El carrito trae la venta de vales con abono: continúa su orden y conserva sus renglones tal como
     * quedaron. Si salió por cualquier puerta (cambiar usuario, reimprimir, reemplazar el carrito…), no la trae y el aviso
     * fijo «Cobrar saldo» la ofrece de nuevo.
     */
    private fun traeLaVentaDeVales(venta: AreaTicketCheckout, cart: CartState = _cartState.value): Boolean {
        val pendiente = _pendingSplitOrder.value ?: return false
        if (pendiente.orderId != venta.order?.id) return false
        return pendiente.renglones.all { foto -> cart.items.any { it == foto } }
    }

    /**
     * 🔴 D5 (20-oct). El carrito trae una venta de vales que ya tiene un abono: «Vaciar» no se deja. El servidor no la
     * cancela (409), así que vaciar sólo escondía la venta y el abono quedaba en la caja sin venta que lo explique. El
     * mercado tampoco lo deja (Toast, Clover); la salida es cobrar el saldo o devolver el abono. Si el carrito ya no la trae,
     * vaciar se deja: la venta sigue a salvo en el aviso «Cobrar saldo».
     */
    fun vaciarBloqueadoPorAbono(): Boolean = ventaDeValesConAbono()?.let(::traeLaVentaDeVales) == true

    /**
     * 🔴 DINERO (regla 11, Codex r6 #1 y #2). La venta de vales con abono sólo se cobra por su saldo: si el carrito la trae
     * con algo agregado, otro descuento o un renglón cambiado, el cobro no se abre (y el vínculo NO se rompe: romperlo apagaba
     * todos los candados de D5). Devuelve `true` y avisa cuando hay que detenerse.
     */
    fun detenerCobroDeVentaCambiada(): Boolean {
        val pendiente = _pendingSplitOrder.value ?: return false
        val cart = _cartState.value
        val venta = ventaDeValesConAbono()?.takeIf { it.order?.id == pendiente.orderId }
        if (venta != null) {
            val igual = cart.items == pendiente.renglones && cart.orderDiscount == pendiente.descuentoDeCuenta
            if (igual) return false
            _avisoDeVales.value = VALES_ABONO_CAMBIADA
            return true
        }
        // 🔴 Tablero D3 (21-oct, founder «arréglalo de una vez»): una venta normal a medio cobrar con algo agregado se cobraba
        // como venta NUEVA llevándose adentro su «Saldo pendiente» (o sus renglones sin cobrar): el cliente pagaba el saldo y la
        // orden vieja seguía debiéndolo. Ahora no se abre el cobro: primero su saldo, lo nuevo aparte (como vales, regla 11).
        if (!carritoCambioDesde(pendiente, cart)) return false
        _avisoDeVales.value = VENTA_A_MEDIAS_CAMBIADA
        return true
    }

    /** El carrito continúa una venta cobrada a medias (tiene saldo en su orden). */
    fun hayVentaAMedias(): Boolean = _pendingSplitOrder.value != null

    /** Lo que le falta a la venta a medio cobrar, sin contar lo que se agregó después; null = no hay una. */
    fun faltaPorCobrarCents(): Int? = _pendingSplitOrder.value?.let { venta ->
        // La parte sin red ya subió y Avoqado dice que debe otra cantidad: vale la suya.
        (_estadoDeParte.value as? com.avoqado.pos.payment.data.EstadoDeParte.SaldoDistinto)?.saldoCents?.takeIf { venta.parteEnCola != null }
            ?: venta.totalCents
    }

    /**
     * Hay un renglón que la orden no tiene, uno que lleva MÁS que en su foto, o el carrito creció en dinero (`addProduct`
     * FUSIONA: misma línea, cantidad 2). Mirar sólo el total no basta: quitar C y llevar otra B deja B×2 al mismo precio
     * contra una orden con B+C (Codex iOS código r1 #2, 28-oct).
     */
    private fun carritoCambioDesde(pendiente: PendingSplitOrder, cart: CartState): Boolean =
        // Exacta: renglones, descuento Y total (quitar al cliente quita su premio y sube el total sin tocar renglones, Codex r2 #1).
        if (pendiente.exacta) cart.items != pendiente.renglones || cart.orderDiscount != pendiente.descuentoDeCuenta ||
            cart.totalCents != pendiente.totalCents
        // hz:427d8cf9:D1: y si BAJÓ sin quitar mercancía (otro descuento, una cortesía, un precio a mano): se cobraría menos que el saldo.
        else cart.totalCents > pendiente.totalCents || cart.orderDiscount != pendiente.descuentoDeCuenta || cart.items.any { item ->
            val foto = pendiente.renglones.firstOrNull { it.id == item.id }
            item.id !in pendiente.itemIds ||
                (foto != null && (item.quantity > foto.quantity || item.grossPrice > foto.grossPrice ||
                    (item.quantity == foto.quantity && item.totalPrice < foto.totalPrice)))
        }

    // MARK: - D1: la parte que se guardó sin red (founder «B», 26-oct)

    private var observadorDeParte: kotlinx.coroutines.Job? = null
    private val _estadoDeParte = MutableStateFlow<com.avoqado.pos.payment.data.EstadoDeParte?>(null)

    /**
     * 🔴 DINERO (D1). La parte de una venta dividida se cobró en efectivo y se guardó SIN RED: todavía no tiene orden en el
     * servidor. El carrito queda con su saldo ligado a ESA parte y no se cobra hasta que suba; al subir, el vínculo pasa a la
     * orden que le dio el servidor (con la foto de ahora) y el resto se cobra contra ella, como cualquier parte 2. Antes el
     * resto salía como venta rápida suelta: dos registros y el inventario sin bajar.
     */
    fun esperarParteEnCola(colaId: String) {
        val repo = cashPaymentRepository ?: return
        val cart = _cartState.value
        _pendingSplitOrder.value = PendingSplitOrder(
            orderId = null,
            itemIds = cart.items.map { it.id }.toSet(),
            totalCents = cart.totalCents,
            renglones = cart.items,
            descuentoDeCuenta = cart.orderDiscount,
            parteEnCola = colaId,
            exacta = true,
        )
        _estadoDeParte.value = com.avoqado.pos.payment.data.EstadoDeParte.Subiendo
        observadorDeParte?.cancel()
        observadorDeParte = viewModelScope.launch {
            repo.observarParte(colaId).collect { estado ->
                // El carrito ya es otra venta (se vació, se cobró, se cambió de venta): se deja de mirar.
                val vigente = _pendingSplitOrder.value?.takeIf { it.parteEnCola == colaId }
                if (vigente == null) {
                    _estadoDeParte.value = null
                    observadorDeParte?.cancel()
                    return@collect
                }
                when (estado) {
                    is com.avoqado.pos.payment.data.EstadoDeParte.Subida -> adoptarOrdenDeLaParte(vigente, estado)
                    com.avoqado.pos.payment.data.EstadoDeParte.SinOrden -> {
                        // Venta sin productos: el servidor la cerró con lo cobrado; el resto es un cobro rápido, como antes.
                        _pendingSplitOrder.value = null
                        _estadoDeParte.value = null
                    }
                    com.avoqado.pos.payment.data.EstadoDeParte.NoEsta -> {
                        _pendingSplitOrder.value = null
                        _estadoDeParte.value = null
                        _avisoDeVales.value = PARTE_SIN_RED_YA_NO_ESTA
                    }
                    else -> _estadoDeParte.value = estado
                }
            }
        }
    }

    /**
     * La parte subió. Sólo se sigue SOLA cuando el servidor y el carrito dicen lo mismo; nada se ajusta ni se borra solo
     * (Codex D1 código r1 #2-#6: ajustar el saldo, vaciar el carrito o soltar al cliente en automático cobraba de más, borraba
     * mercancía agregada o dejaba pegado al cliente).
     */
    private fun adoptarOrdenDeLaParte(vigente: PendingSplitOrder, subida: com.avoqado.pos.payment.data.EstadoDeParte.Subida) = delCobro {
        // D9 (Codex r1 #1): es el desenlace del cobro que guardó la parte; llega en otra corrutina, quizá con su recibo abierto.
        vigente.parteEnCola?.let(::limpiarCreacionIncierta)
        observadorDeParte?.cancel()
        val cart = _cartState.value
        val sinCambios = !carritoCambioDesde(vigente, cart)
        val saldo = subida.saldoCents
        when {
            // Ya quedó pagada al subir: con el carrito como estaba, la venta termina (como cualquier cobro completo); si se
            // le agregó algo, eso es otra venta y se queda en el carrito.
            subida.pagada || (saldo != null && saldo <= 0) -> {
                _pendingSplitOrder.value = null
                _estadoDeParte.value = null
                if (sinCambios) finalizarVenta()
                _avisoDeVales.value = if (sinCambios) PARTE_SIN_RED_VENTA_PAGADA else PARTE_SIN_RED_PAGADA_CON_ALGO_MAS
            }
            // El servidor dice lo mismo que el carrito (un centavo de tolerancia): el resto se cobra contra esa orden.
            saldo == null || kotlin.math.abs(saldo - vigente.totalCents) <= 1 -> {
                _pendingSplitOrder.value = vigente.copy(orderId = subida.orderId, parteEnCola = null)
                _estadoDeParte.value = null
            }
            // Debe otra cosa: no se cobra solo. El cajero lo ve y decide (vaciar ⇒ el resto es otra venta).
            else -> {
                _pendingSplitOrder.value = vigente.copy(orderId = subida.orderId)
                _estadoDeParte.value = com.avoqado.pos.payment.data.EstadoDeParte.SaldoDistinto(subida.orderId, saldo)
            }
        }
        Log.d("🛒", "D1: la parte sin red subió (orden ${subida.orderId}, saldo $saldo, pagada ${subida.pagada})")
    }

    /**
     * D1: el mensaje que ve el cajero al tocar Cobrar mientras la parte guardada sin red no sube. null = se puede cobrar.
     * «Por revisar» no se arregla esperando: lo resuelve un gerente (Codex r2 #6).
     */
    fun mensajeDeParteEnEspera(): String? {
        val pendiente = _pendingSplitOrder.value ?: return null
        if (pendiente.parteEnCola == null) return null
        return when (val estado = _estadoDeParte.value) {
            com.avoqado.pos.payment.data.EstadoDeParte.PorRevisar -> PARTE_SIN_RED_POR_REVISAR
            is com.avoqado.pos.payment.data.EstadoDeParte.SaldoDistinto -> parteSinRedSaldoDistinto(pendiente.totalCents, estado.saldoCents)
            else -> PARTE_SIN_RED_SUBIENDO
        }
    }

    /** D1: el cobro no se abre mientras la parte guardada sin red no sube; lo dice el aviso. true = detenerse. */
    fun detenerCobroPorParteEnEspera(): Boolean {
        val mensaje = mensajeDeParteEnEspera() ?: return false
        _avisoDeVales.value = mensaje
        return true
    }

    /** D1: «Dividir» en tienda sin conexión no abre la hoja; lo dice el aviso. true = detenerse. */
    fun detenerDividirSinConexion(): Boolean {
        if (hayConexionConAvoqado()) return false
        _avisoDeVales.value = DIVIDIR_SIN_CONEXION
        return true
    }

    /** D1: «Dividir» en tienda pide conexión con Avoqado (founder «B»). Sin monitor (pruebas) se da por conectado. */
    fun hayConexionConAvoqado(): Boolean =
        connectivityMonitor?.let { it.isConnected.value && it.isServerReachable.value } ?: true

    /** La misma pregunta, para volver a leer en cuanto cambia (los sellos del cliente al regresar la red). */
    val conexionConAvoqado: kotlinx.coroutines.flow.Flow<Boolean> =
        connectivityMonitor?.let { combine(it.isConnected, it.isServerReachable) { red, servidor -> red && servidor } }
            ?: kotlinx.coroutines.flow.flowOf(true)

    /** Aviso de vales (rojo, no el de impuesto): un candado de D5 o del rediseño r7 que el cajero tiene que leer. */
    private val _avisoDeVales = MutableStateFlow<String?>(null)
    val avisoDeVales: StateFlow<String?> = _avisoDeVales.asStateFlow()

    fun consumeAvisoDeVales() {
        _avisoDeVales.value = null
    }

    fun consumeValesVencidos() = _cartState.update { it.copy(valesVencidos = null) }

    /** Regla 10: la venta de vales con abono que el carrito no trae (el aviso fijo «Cobrar saldo»), o `null`. */
    val saldoDeVales: StateFlow<SaldoDeVales?> by lazy {
        kotlinx.coroutines.flow.combine(
            areaTicketRepository.session.checkout,
            _pendingSplitOrder,
            _cartState,
        ) { sesion, _, cart ->
            val venta = sesion?.takeIf { it.tieneAbono() } ?: return@combine null
            val orden = venta.order ?: return@combine null
            if (traeLaVentaDeVales(venta, cart)) return@combine null
            val saldo = orden.remainingBalance.moneyToCents().takeIf { it > 0 }
                ?: (orden.total.moneyToCents() - orden.paidAmount.moneyToCents()).coerceAtLeast(0)
            SaldoDeVales(orderId = orden.id, saldoCents = saldo)
        }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, null)
    }

    /**
     * Regla 10. «Cobrar saldo»: relee la venta (si hay red) y, con el carrito vacío, la siembra como «Saldo pendiente» que
     * continúa su orden. Con otra venta en el carrito pide terminarla primero; nunca la mezcla ni la borra.
     */
    fun cobrarSaldoDeVales() {
        if (cobroLoImpide()) return
        viewModelScope.launch {
            if (!_cartState.value.isEmpty) {
                _avisoDeVales.value = VALES_SALDO_CON_OTRA_VENTA
                return@launch
            }
            // F3 (vales-ciclo, Codex r3): la venta y el negocio de ESTE toque. Si mientras se relee el cajero agrega algo y vacía, el
            // carrito vuelve a estar vacío pero ya es otra venta: el saldo no se siembra en ella (el aviso sigue para tocarlo otra vez).
            val ventaAlTocar = _cartState.value.identidadDeVenta
            val negocioAlTocar = secureStorage.venueId
            val releida = runCatching { areaTicketRepository.refresh() }.getOrNull()
            if (releida != null && releida.status == "PAID") {
                _avisoDeVales.value = VALES_SALDO_YA_COBRADO
                return@launch
            }
            val venta = ventaDeValesConAbono() ?: return@launch
            val orden = venta.order ?: return@launch
            if (!_cartState.value.isEmpty) {
                _avisoDeVales.value = VALES_SALDO_CON_OTRA_VENTA
                return@launch
            }
            if (_cartState.value.identidadDeVenta != ventaAlTocar || secureStorage.venueId != negocioAlTocar) return@launch
            val saldo = orden.remainingBalance.moneyToCents().takeIf { it > 0 }
                ?: (orden.total.moneyToCents() - orden.paidAmount.moneyToCents()).coerceAtLeast(0)
            if (saldo <= 0) return@launch
            // D9 (Codex r1 #2): el renglón y el vínculo van juntos o no va ninguno.
            if (cobroLoImpide()) return@launch
            addCustomAmount(name = "Saldo pendiente", amountCents = saldo)
            markPendingSplitOrder(orden.id)
        }
    }

    /**
     * 🔴 DINERO (hz:bdd815fd:D4). El cobro con tarjeta de esta venta de vales se detuvo sin cobrar: la cuenta cambió mientras se cobraba
     * (alguien abonó en el panel u otra caja) y el SERVIDOR no tocó la terminal. El carrito queda con lo que de verdad falta,
     * [saldoCents] según el SERVIDOR, como «Saldo pendiente» ligado a [orderId] (igual que tras cobrar una parte), y el siguiente
     * «Cobrar» cobra eso. Sólo si sigue siendo la venta [venta] y el saldo es > 0; si no, no toca nada y la salida es el aviso fijo
     * «Cobrar saldo». No suelta el apartado de vales: es la misma venta y ya tiene un abono (el servidor lo negaría). Sólo se llama
     * cuando la relectura del SERVIDOR confirmó ese abono.
     *
     * @return true si el carrito quedó con el saldo.
     */
    fun ponerSaldoTrasCuentaCambiada(orderId: String?, saldoCents: Int?, venta: String?): Boolean = delCobro {
        val orden = orderId?.trim()?.takeIf { it.isNotEmpty() } ?: return@delCobro false
        val saldo = saldoCents?.takeIf { it > 0 } ?: return@delCobro false
        val actual = _cartState.value
        if (venta == null || actual.identidadDeVenta != venta) return@delCobro false
        if (bloqueoDeEntrega() != null || pagarDespuesTomoLaFoto) return@delCobro false
        // Codex D4 r3 #2: la venta tiene que seguir viva en la copia de la sesión. Si un latido ya la soltó (otra caja la liquidó, se
        // canceló o venció) mientras la relectura venía en camino, su saldo ya no vale: el carrito no se toca.
        if (areaTicketRepository.session.current()?.order?.id != orden) return@delCobro false
        vaciarCarrito(soltarApartado = false)
        // La misma venta: conserva su identidad y su copia guardada (Codex D4 r2 #5: sin `carritoGuardadoId`, al cobrar el saldo la
        // copia no se retiraba y se podía restaurar y cobrar otra vez).
        _cartState.update {
            it.copy(identidadDeVenta = actual.identidadDeVenta, creacionIncierta = actual.creacionIncierta,
                vinoDeCarritoGuardado = actual.vinoDeCarritoGuardado, carritoGuardadoId = actual.carritoGuardadoId,
                llaveDeLaMaquina = actual.llaveDeLaMaquina, intentoConTarjeta = actual.intentoConTarjeta,
                nacioEnEstaCaja = actual.nacioEnEstaCaja)
        }
        addCustomAmount(name = "Saldo pendiente", amountCents = saldo)
        markPendingSplitOrder(orden)
        Log.d("🛒", "D4: la cuenta $orden cambió a media tarjeta; el carrito queda con su saldo $saldo")
        true
    }

    /**
     * Resuelve —y si hace falta ROMPE— la continuidad, justo antes de cobrar, y
     * **congela** el resultado en [chargingAgainstOrderId] para que el cobro
     * abierto sobreviva a que se recree la Activity (girar la tablet).
     *
     * Se valida contra el carrito REAL en este momento y no en cada toque, para
     * que un producto agregado por error y quitado enseguida no mate la venta.
     *
     * 🔴 El vínculo sólo vale si el carrito sigue siendo lo que la orden ya
     * tiene registrado: sin renglones nuevos y sin haber crecido en dinero. Ojo
     * con lo segundo: `addProduct` FUSIONA en la línea existente, así que
     * mirar sólo los ids dejaría pasar una cantidad que subió de 1 a 2 y
     * cobraríamos dos artículos contra una orden que sólo tiene uno.
     *
     * 🔴 Tablero D3 (21-oct): el vínculo ya NO se rompe. Romperlo cobraba lo agregado como venta nueva llevándose el saldo
     * de la vieja, que seguía debiéndolo. La pantalla no abre el cobro ([detenerCobroDeVentaCambiada]); si algo llegara
     * aquí con el carrito cambiado, el cobro no continúa ninguna orden y el vínculo sigue para cuando se quite lo agregado.
     */
    fun resolvePendingSplitOrderForCharge(): String? {
        val pending = _pendingSplitOrder.value
        // D1: mientras su parte sin red no sube (o el saldo no cuadró), no hay orden que continuar (Codex r2 #2).
        if (pending == null || pending.parteEnCola != null) {
            chargingAgainstOrderId = null
            return null
        }
        if (!carritoCambioDesde(pending, _cartState.value)) {
            chargingAgainstOrderId = pending.orderId
            return pending.orderId
        }
        chargingAgainstOrderId = null
        Log.w("🛒", "Split de mostrador: el carrito cambió; el cobro no se abre y el vínculo con ${pending.orderId} sigue")
        return null
    }

    // MARK: - Referral capture (Plan 5B)

    /**
     * Plan gate (REFERRAL_PROGRAM, Pro): when false the cart's referral
     * section renders a compact teaser instead of the capture input.
     * Fail-open when the plan is unknown.
     */
    val referralPlanAllowed: Boolean
        get() = planManager.hasFeature("REFERRAL_PROGRAM")

    /** El plan que trae los referidos, con el nombre que manda el servidor. */
    val referralPlanLabel: String
        get() = planManager.requiredTierLabel("REFERRAL_PROGRAM") ?: "Pro"
    val referralPlanTier: PlanTier?
        get() = planManager.requiredTier("REFERRAL_PROGRAM")

    /**
     * Cliente atado a la venta: el `id` es lo que viaja al server, `name` lo que se pinta. D2: [descuentoDelCliente] es el que el
     * negocio le asignó, tal como llegó en el cliente que se eligió (nunca se vuelve a buscar en la memoria de clientes). Igual
     * [grupoId], su grupo (hz:2eb4740a:D14).
     */
    data class SelectedCustomer(
        val id: String,
        val name: String,
        val descuentoDelCliente: com.avoqado.pos.customers.data.model.DescuentoDelCliente? = null,
        val grupoId: String? = null,
    )

    /**
     * 🔴 El cliente de esta venta. Vive en el ViewModel —y no en un `remember` de
     * `CheckoutScreen`— **para sobrevivir a que se recree la Activity**, por la
     * MISMA razón que [chargingAgainstOrderId] y [pendingPackGrant]: girar la
     * tablet, que Android entre en modo oscuro al anochecer, o un cambio de
     * idioma/tamaño de fuente recrean `MainActivity` (no declara `configChanges`)
     * y un `remember` pelón vuelve a null. El carrito sobrevive, el cliente no: la
     * orden nacía SIN cliente y se perdían lealtad, CFDI e historial de esa
     * persona. Tercer caso del mismo patrón en esta pantalla.
     *
     * Ojo: el bug NO era sólo que la copia frágil se leyera al armar la orden.
     * La pantalla espejaba su `remember` hacia acá con un `LaunchedEffect`, así que
     * al recrearse **también borraba esta copia** (`setSelectedCustomer(null)`)
     * antes de que nadie la leyera. Por eso ya no hay espejo: hay una sola copia,
     * ésta, y la pantalla la lee con `collectAsState()`.
     *
     * Guarda también el NOMBRE porque si no la pantalla diría "Agregar cliente"
     * mientras la venta sí lleva cliente — igual de confuso que perderlo. Es exacto
     * lo que hace iOS, que nunca tuvo este bug: `CartViewModel.attachedCustomerId`
     * + `customerName`, los dos en el carrito.
     *
     * 🔴 A diferencia de los otros dos, éste SÍ es un `StateFlow`: la pantalla lo
     * pinta (encabezado del carrito, créditos del cliente) y tiene que recomponerse
     * cuando el cajero elige a alguien.
     */
    private val _selectedCustomer = MutableStateFlow<SelectedCustomer?>(null)
    val selectedCustomer: StateFlow<SelectedCustomer?> = _selectedCustomer.asStateFlow()

    /**
     * D2: lo que el aviso del descuento del cliente no puede leer del carrito. [sinRedAlPedir]: el último «Pedir autorización» no
     * salió por falta de red (se limpia al volver a pedir o al cambiar de cliente; con la red de vuelta ya no se dice).
     * [revision]: sube cuando el cobro se frenó, para releer el permiso (otra persona pudo entrar con su PIN sin tocar el carrito).
     */
    private data class EventosDelAviso(val sinRedAlPedir: Boolean = false, val revision: Int = 0)
    private val _eventosDelAviso = MutableStateFlow(EventosDelAviso())

    /** D2: el aviso del descuento del cliente, siempre derivado del carrito, el cliente, la red y la mesa (nunca se queda viejo). */
    val avisoDescuentoDelCliente: StateFlow<AvisoDescuentoDelCliente?> =
        combine(
            _cartState, _selectedCustomer, _eventosDelAviso, conexionConAvoqado,
            // Cobrar una mesa es la fase 3, y una venta a medio cobrar ya decidió su descuento al crear su orden: ahí no se dice nada.
            // Una mesa PIDIENDO no cuenta: el mostrador sigue vendiendo con la mesa abierta (y la ronda no usa este carrito).
            combine(tableSession.active, _pendingSplitOrder) { mesa, aMedias ->
                mesa?.mode == com.avoqado.pos.tables.data.TableSession.Mode.PAYING || aMedias != null
            },
        ) { estado, cliente, eventos, conectado, fueraDelMostrador ->
            // Casi toda venta no trae descuento del cliente: no se leen los permisos (cifrados) en cada tecla.
            if (fueraDelMostrador || (cliente?.descuentoDelCliente == null && !estado.descuentoEsDelCliente)) {
                null
            } else {
                avisoDelDescuentoDelCliente(estado, cliente, puedeAplicarDescuentos(), pinPrendido(), eventos.sinRedAlPedir && !conectado)
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** D2: lo que se dijo al quitar el descuento del cliente por otro, o al frenar el cobro (toast ámbar «Descuento del cliente»). */
    private val _avisoDeDescuento = MutableStateFlow<String?>(null)
    val avisoDeDescuento: StateFlow<String?> = _avisoDeDescuento.asStateFlow()

    fun consumeAvisoDeDescuento() {
        _avisoDeDescuento.value = null
    }

    /**
     * 🔴 El premio de cartilla no quedó como lo anunció el carrito al diferir la venta («pagar
     * después»): la cuenta abierta quedó por otro monto. null = nada que decir.
     */
    private val _avisoDelPremio = MutableStateFlow<String?>(null)
    val avisoDelPremio: StateFlow<String?> = _avisoDelPremio.asStateFlow()

    /** D7: «Revisa el total», tras un 409 `ORDER_TOTAL_CHANGED` que el carrito ya tomó. Se queda hasta «Entendido». */
    private val _avisoDelTotal = MutableStateFlow<String?>(null)
    val avisoDelTotal: StateFlow<String?> = _avisoDelTotal.asStateFlow()
    fun descartarAvisoDelTotal() { _avisoDelTotal.value = null }

    /**
     * 🔴 DINERO. D7 v27 (hz:ca384958:D7, «1 · candado»): el SERVIDOR no creó la venta porque no podía registrar lo que vio el cliente. El
     * carrito toma lo que dijo que cambió (precios, también de extras, y la definición de cada descuento de renglón), recalcula con su regla
     * de siempre (la cuenta en % sola) y avisa; el siguiente «Cobrar» vuelve a mandar su total y el SERVIDOR lo registra tal cual. El premio
     * sale de la venta (como si la cajera lo quitara: no se gastó) si el SERVIDOR dijo que ya no aplica, o si no hubo nada que tomar: el
     * mismo «Cobrar» daría el mismo 409 una y otra vez. Otra venta en pantalla: nada.
     */
    private fun aplicarTotalCambiado(c: com.avoqado.pos.pos.data.model.TotalCambiadoDelCobro) {
        val antes = _cartState.value
        if (antes.identidadDeVenta != c.identidadDeVenta) return
        val conPrecios = antes.conPreciosDelServidor(c.total.cambiosDePrecio, congelar = false)
        val (items, descuentosCambiados) = com.avoqado.pos.pos.data.model.conDescuentosVigentes(conPrecios.items, c.total.descuentos)
        _cartState.value = conPrecios.copy(items = items)
        // v29 («1 · candado» tal cual): el premio sólo sale si el SERVIDOR dice que no aplica (el mismo toque de la cajera: D2 devuelve el
        // descuento del cliente, si toca; si no se pudo, el aviso no lo dice). Si aplica con OTRO monto, se queda con el del SERVIDOR para
        // ESTA cuenta (la huella: cualquier edición lo suelta) y el siguiente «Cobrar» manda el total que lo incluye. El 409 de precio de una
        // venta sin el total (`premioCents` null) no lo toca, como en la v21.
        val premio = antes.pendingStampReward
        val delPremio = when {
            premio == null -> null
            !c.total.premioAplicado ->
                (com.avoqado.pos.payment.data.model.textoFijoDelRechazoDelPremio(c.total.codigoDelPremio)
                    ?: c.total.motivoDelPremio?.let { "El premio no se aplicó: $it" } ?: "El premio ya no aplica.")
                    .takeIf { setPendingStampReward(null) }
            // v31 (r32 #1): el monto del 409 se calculó con la cuenta que viajó; sólo vale si el 409 no movió nada. Si movió precios o
            // descuentos, el carrito vuelve a estimar con su regla (como la v21) y el siguiente «Cobrar» se revisa con esa cuenta.
            else -> c.total.premioCents?.takeIf { items == antes.items && it != _cartState.value.stampRewardCents }?.let { cents ->
                val ahora = _cartState.value
                val huella = com.avoqado.pos.loyalty.data.huellaDeLaCuenta(ahora.items, ahora.baseDelPremioCents)
                _cartState.value = ahora.copy(pendingStampReward = premio.copy(montoDelServidor = com.avoqado.pos.loyalty.data.MontoDelServidor(cents, huella)))
                com.avoqado.pos.pos.data.model.avisoDelPremioCambiado(cents)
            }
        }
        val despues = _cartState.value
        // v30 (r31 #3): nada que tomar del 409 de total ⇒ el SERVIDOR calcula distinto algo que el 409 no trae: se dice la salida.
        val sinSalida = c.total.premioCents != null && delPremio == null && despues == antes
        refreshProducts()
        _avisoDelTotal.value = com.avoqado.pos.pos.data.model.avisoDelTotalNuevo(
            c.total.cambiosDePrecio, descuentosCambiados, delPremio ?: com.avoqado.pos.pos.data.model.AVISO_SIN_NADA_QUE_TOMAR.takeIf { sinSalida },
            antes.totalCents, despues.totalCents,
        )
    }

    /**
     * 🔴 DINERO. Rumbo A (Codex rumbo A r1 #1): el 409 de total de una venta con combo. El total lo dice la cotización, no la regla del
     * carrito: se toman los precios y descuentos que nombró, el premio se queda y la cotización se vence (`cerrarCobro`), así que el
     * siguiente «Cobrar» cotiza otra vez. Nunca «Quita el premio…»: con un combo, volver a cotizar ES la salida.
     */
    private fun aplicarTotalCambiadoDelCombo(c: com.avoqado.pos.pos.data.model.TotalCambiadoDelCobro) {
        val antes = _cartState.value
        if (antes.identidadDeVenta != c.identidadDeVenta) return
        val conPrecios = antes.conPreciosDelServidor(c.total.cambiosDePrecio, congelar = false)
        _cartState.value = conPrecios.copy(items = com.avoqado.pos.pos.data.model.conDescuentosVigentes(conPrecios.items, c.total.descuentos).first)
        refreshProducts()
        val precios = c.total.cambiosDePrecio.filter { it.displayedUnitPriceCents != it.unitPriceCents }
        _avisoDelTotal.value = if (precios.isEmpty()) com.avoqado.pos.loyalty.data.COMBO_TOTAL_CAMBIO
        else com.avoqado.pos.pos.data.model.avisoDeCambioDePrecio(precios)
    }

    fun descartarAvisoDelPremio() {
        _avisoDelPremio.value = null
    }


    private val _referralCode = MutableStateFlow("")
    val referralCode: StateFlow<String> = _referralCode.asStateFlow()

    private val _referralValidation = MutableStateFlow<ReferralCaptureUiState>(ReferralCaptureUiState.Idle)
    val referralValidation: StateFlow<ReferralCaptureUiState> = _referralValidation.asStateFlow()

    /** Sólo la última validación pedida cuenta. */
    private var validacionDelReferido = 0

    init {
        // 🔴 DINERO (D1, 20-oct). Los renglones de vale son la copia del apartado del servidor: cuando el apartado se suelta
        // («Cancelar» en el cobro, vencido o pagado), salen del carrito. Si se quedaban, el siguiente cobro los vendía como
        // importe libre y el vale quedaba sin pagar. Sólo la transición vivo → nada: al abrir no hay apartado todavía.
        var habiaApartado = false
        areaTicketRepository.session.checkout
            .onEach { apartado ->
                if (habiaApartado && apartado == null) {
                    val vencio = areaTicketRepository.session.terminoVencida
                    _cartState.update { state ->
                        val aviso = if (vencio) avisoDeValesVencidos(state.items)?.let { conLoDeLaTarjeta(it) } else null
                        state.conRenglones(state.items.filter { it.areaTicketId == null }) // el anterior que nadie leyó también se queda
                            .copy(valesVencidos = listOfNotNull(state.valesVencidos, aviso).joinToString("\n\n").ifEmpty { null })
                    }
                    soltarVentaYaCobrada()
                    // D2: sin vales, el descuento del cliente que bloqueaban vuelve a ponerse solo (si no se quitó).
                    ponerDescuentoDelClienteSiToca()
                }
                habiaApartado = apartado != null
            }
            .launchIn(viewModelScope)
        serviceCoursesRepository?.let { repository -> viewModelScope.launch {
            repository.courses.collect { freezePreparationForPendingProducts() }
        } }
        // hz:ca384958:D3 (Codex r6 #4): un renglón que llegó antes que su producto al catálogo toma su categoría al cargar el catálogo.
        // Con el cobro abierto no se toca la venta: la siguiente escritura del carrito la completa.
        productsRepository.products.onEach { if (!cobroLoImpide(avisar = false)) _cartState.update { it } }.launchIn(viewModelScope)
        // Clear cart when venue changes (like iOS)
        viewModelScope.launch {
            authRepository.venueSwitched.collect {
                // 🔴 `finalizarVenta()`, no `clearCart()`: el cliente es de ESTE local.
                // Dejarlo puesto hacía que la primera orden del local B naciera con un
                // `customerId` del local A — un id de OTRO tenant dentro de la orden.
                Log.d("🛒", "Venue switched — clearing cart")
                delCobro { finalizarVenta() }   // D9 (Codex r2 #9): el cambio de sucursal termina la venta aunque quedara la marca
                refreshCustomerDisplay()        // D9 (Codex r3 #8): aunque la marca del cobro tape el espejo del carrito
                fetchStaff()
            }
        }

        // Bloqueo de pantalla (hz:5e806e4b): un carrito con abono no es reposo; tras cobrar «Por producto» no trae «Saldo pendiente» (hz:427d8cf9:D4).
        viewModelScope.launch {
            combine(_cartState, _pendingSplitOrder) { state, aMedias -> aMedias != null || state.items.any { it.name == "Saldo pendiente" } }
                .collect { com.avoqado.pos.bloqueo.PantallaDelPos.carritoConAbono.value = it }
        }

        // Keep ActiveCartState in sync so other screens can check if cart has items
        viewModelScope.launch {
            _cartState.collect { state ->
                activeCartState.update(state.itemCount, state.totalDisplay)
                // Espejo a la pantalla del cliente (POS de doble pantalla): el
                // cliente ve su carrito en vivo mientras el cajero teclea.
                // No-op en equipos de una sola pantalla.
                // D9: con el cobro abierto la pantalla es del cobro (propina, calificación): una actualización del sistema en el
                // carrito vivo no la tapa. Al cerrarlo, la pantalla de cobro llama a `refreshCustomerDisplay()`.
                if (!cobroAbierto) customerDisplay.showCart(state)
            }
        }
    }

    /**
     * Re-sincroniza la pantalla del cliente con el carrito ACTUAL. Se llama al
     * cerrar el pago: si el carrito quedó vacío vuelve al logo del negocio, si
     * quedó saldo muestra ese carrito. Sin esto "Gracias" se quedaba pegado —
     * el StateFlow del carrito deduplica y no re-emite un vacío que ya era vacío.
     */
    fun refreshCustomerDisplay() {
        customerDisplay.showCart(_cartState.value)
    }

    /**
     * hz:2eb4740a:D8: la caja regresa a «Cobrar». Si la pantalla del cliente quedó en la marca o en el «Gracias» (venía de «Mesas»), enseña
     * otra vez la venta que quedó a medias: el carrito no cambió, así que nadie más la pinta. El cobro y la sugerencia pintan lo suyo.
     */
    fun alVolverACobrar() {
        val c = customerDisplay.content.value
        val quedoSuelta = c is com.avoqado.pos.customerdisplay.CustomerContent.Idle || c is com.avoqado.pos.customerdisplay.CustomerContent.Done
        // Si su tarjeta se aprobó tarde, esa venta ya está pagada: el cliente no la vuelve a ver por cobrar.
        if (!cobroAbierto && quedoSuelta && yaCobradoConTarjeta() == null) refreshCustomerDisplay()
    }

    /** El catálogo completo, para buscar por id o por código. Lo que se OFRECE es [enVenta]. */
    val products = productsRepository.products

    /** Lo que se ofrece en la cuadrícula, el buscador y los atajos: sin lo de una categoría desactivada (hz:d5513640:D1). */
    val enVenta: StateFlow<List<Product>> = productsRepository.products
        .map { todos -> todos.filter { it.categoriaEncendida } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), productsRepository.products.value.filter { it.categoriaEncendida })
    val categories: StateFlow<List<ProductCategory>> = productsRepository.categories
        .map { todas -> todas.filter { it.active != false } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), productsRepository.categories.value.filter { it.active != false })
    val isLoading = productsRepository.isLoading
    val savedCarts = savedCartsRepository.deLaSucursal

    private val _selectedCategoryId = MutableStateFlow<String?>(null)
    val selectedCategoryId: StateFlow<String?> = _selectedCategoryId.asStateFlow()

    val filteredProducts: StateFlow<List<Product>> = combine(
        productsRepository.products,
        _selectedCategoryId,
    ) { products, categoryId ->
        if (categoryId == null) products
        else products.filter { it.categoryId == categoryId }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    /** Seam de pruebas: dónde se calculan las familias y la búsqueda. En producción, fuera del hilo principal. Molde: `TerminalPaymentService.io`. */
    @androidx.annotation.VisibleForTesting
    internal var calculoDeCatalogo: CoroutineDispatcher = Dispatchers.Default

    /**
     * Variantes (spec 2026-10-14 §11): las familias VÁLIDAS del catálogo completo, una vez por cambio del catálogo y fuera del hilo
     * principal (Codex 6, meta 5,000 variantes). La cuadrícula y la búsqueda las colocan en O(n); el catálogo sigue PLANO (el
     * escáner, promociones y merma buscan por id ahí).
     */
    val familias: StateFlow<Map<String, Familia>> = enVenta
        .map { withContext(calculoDeCatalogo) { familiasDe(it) } }
        // Valor inicial = lo ya cargado: cada mesa y el cobro crean un ViewModel nuevo y el primer cuadro no puede pintar las variantes sueltas.
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), familiasDe(enVenta.value))

    /**
     * Q6: por nombre sale la familia (una vez); sólo por código (SKU, barcode, GTIN), la variante. La lógica vive en `Familias.kt`.
     * Se calcula fuera del hilo principal (5,000 variantes por tecla) y por eso lleva el texto que la produjo: la vista decide
     * «Sin resultados» sólo con los resultados de lo que está escrito AHORA (ver [Busqueda]).
     */
    val busqueda: StateFlow<Busqueda> = combine(
        enVenta,
        familias,
        _searchQuery,
    ) { ps, fs, q ->
        withContext(calculoDeCatalogo) {
            val resultados = buscarEnCatalogo(ps, fs, q)
            val apagado = if (resultados.isEmpty()) buscarEnCatalogo(products.value.filterNot { it.categoriaEncendida }, emptyMap(), q).firstOrNull() else null
            Busqueda(q, resultados, (apagado as? ResultadoDeBusqueda.DeProducto)?.producto)
        }
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), Busqueda())

    val searchResults: StateFlow<List<ResultadoDeBusqueda>> = busqueda
        .map { it.resultados }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * hz:23ae0a89:D3: el nombre de la sucursal donde se está vendiendo, sólo para quien tiene varias (con una no hay nada que distinguir).
     * Se vuelve a leer al cambiar de persona o de sucursal: un nombre viejo aquí sería peor que ninguno.
     */
    val sucursal: kotlinx.coroutines.flow.Flow<String?> by lazy {
        secureStorage.generacionDeSesion.map {
            secureStorage.venuesList.takeIf { it.size > 1 }?.firstOrNull { it.id == secureStorage.venueId }?.name
        }
    }

    init {
        loadData()
    }

    private fun loadData() {
        viewModelScope.launch {
            productsRepository.fetchProducts()
            pedirDescuentos()
            fetchStaff()
        }
    }

    private fun defaultCartState(): CartState {
        val (id, nombre) = vendedorDeLaSesion()
        return CartState(
            selectedStaffId = id,
            selectedStaffName = nombre,
            nacioEnEstaCaja = true,   // Codex código POS r8 #2: la ÚNICA venta nueva; todo lo demás es «restaurado»
        )
    }

    /** Quien vende en una venta nueva: el elegido en esta sucursal o, si no hay, quien entró. */
    private fun vendedorDeLaSesion(): Pair<String, String> {
        val (id, nombre) = quienEntro()
        return (secureStorage.selectedStaffIdForCurrentVenue ?: id) to (secureStorage.selectedStaffNameForCurrentVenue ?: nombre)
    }

    private fun quienEntro(): Pair<String, String> {
        val loggedInStaffName = listOfNotNull(secureStorage.userFirstName, secureStorage.userLastName)
            .joinToString(" ")
            .trim()
            .ifEmpty { secureStorage.userEmail ?: "Staff" }
        return secureStorage.userId.orEmpty() to loggedInStaffName
    }

    fun fetchStaff() {
        val sesion = sesionDeEstaPantalla() ?: return
        val turno = ++turnoDelEquipo
        viewModelScope.launch(sesion) {
            _isStaffLoading.value = true
            _staffError.value = null
            val respuesta = staffRepository.getActiveStaff()
            if (turno != turnoDelEquipo) return@launch // ya se pidió otra: una lista vieja no le quita la venta a quien se eligió con la nueva
            respuesta.fold(
                onSuccess = { todos ->
                    // Vendedor = roles con la perilla "aparece como vendedor"
                    // prendida (default todos; el venue apaga p.ej. "Investor"
                    // desde el editor de roles). Las pantallas de reservas
                    // siguen usando la lista completa.
                    val staff = todos.soloVendedores()
                    _staffOptions.value = staff
                    // D9 (Codex r3 #1, #2): con el cobro abierto la venta no cambia —vaciarla perdía el «Saldo pendiente» de un
                    // abono y un nombre nuevo frenaba el saldo de regalo—; se aplica al cerrarlo. El disco sí se limpia ya, para
                    // que la venta siguiente no herede al vendedor dado de baja.
                    if (cobroAbierto) {
                        vendedoresPorAplicar = todos
                        val guardado = _cartState.value.selectedStaffId
                        if (guardado.isNotBlank() && staff.none { it.id == guardado }) secureStorage.clearSelectedStaffForCurrentVenue()
                        return@fold
                    }
                    aplicarVendedores(todos)
                },
                onFailure = { error ->
                    _staffError.value = error.message ?: "No se pudo cargar el personal"
                },
            )
            _isStaffLoading.value = false
        }
    }

    /**
     * Lo que la recarga del equipo hace con la venta en pantalla. 🔴 DINERO: nunca la vacía; sigue con sus productos, su cliente, su
     * folio y su saldo. Vaciarla hacía capturar todo otra vez (hz:7f6c365e:D5) y, con un abono, cobrar la compra completa en un folio
     * nuevo: $40 en A + $100 en B por una compra de $100 (hz:248b195b:D7, CartSplitContinuidadTest).
     */
    private fun aplicarVendedores(equipo: List<StaffMember>) {
        val venta = _cartState.value
        // Un equipo vacío no prueba una baja: la dueña de la organización entra a una sucursal sin equipo y la lista le llega vacía.
        if (venta.selectedStaffId.isBlank() || equipo.isEmpty()) return
        val vende = equipo.firstOrNull { it.id == venta.selectedStaffId }
        if (vende != null && vende.showAsSeller != false) {
            if (vende.fullName != venta.selectedStaffName) selectStaff(vende.id, vende.fullName)
            return
        }
        secureStorage.clearSelectedStaffForCurrentVenue() // la venta siguiente ya no nace a su nombre
        // El dueño apagó «Aparece como vendedor» para su puesto, pero sigue en el equipo: lo ya acordado se respeta y el cambio vale para
        // la venta siguiente (founder, 28-dic: docs/agentes/catalogo-de-mecanismos.md, «Regla general»).
        if (vende != null && !venta.isEmpty) return
        // Dado de baja: el SERVIDOR rechaza una venta nueva a su nombre (founder, 21-nov, D13). Sigue a nombre de quien entró.
        val (id, nombre) = quienEntro()
        _cartState.update { it.copy(selectedStaffId = id, selectedStaffName = nombre) }
    }

    private var vendedoresPorAplicar: List<StaffMember>? = null
    private var cocinaPorAplicar = false

    fun selectStaff(staffId: String, staffName: String) {
        if (cobroLoImpide()) return
        val normalizedStaffName = staffName.ifBlank { "Staff" }
        secureStorage.saveSelectedStaffForCurrentVenue(staffId, normalizedStaffName)
        _cartState.update { state ->
            state.copy(
                selectedStaffId = staffId,
                selectedStaffName = normalizedStaffName,
            )
        }
    }

    /** Cuántas veces se recargó el catálogo con el ⟳: la cuadrícula vuelve a pedir los paquetes (D15) y «Cobrar», las promociones (D11). */
    private val _recargasDelCatalogo = MutableStateFlow(0)
    val recargasDelCatalogo: StateFlow<Int> = _recargasDelCatalogo.asStateFlow()

    /**
     * El ⟳ de «Cobrar»: productos Y descuentos. Sólo con los productos, un descuento creado en el panel no salía en la ficha
     * del producto («Este artículo no tiene descuentos propios») hasta reabrir la app (30-nov; hz:30fbc2d6:D1).
     */
    fun refreshProducts() {
        _recargasDelCatalogo.update { it + 1 }
        viewModelScope.launch {
            productsRepository.fetchProducts()
            pedirDescuentos()
        }
    }

    fun selectCategory(categoryId: String?) {
        _selectedCategoryId.value = categoryId
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    // MARK: - Walk-in class seed

    /**
     * Consumes a pending walk-in class seed (set by ClassSessionDetailViewModel)
     * and drops the class product into the current sale — mirroring how Square's
     * register loads a service into the open sale.
     *
     * One-shot (the seed clears itself on read), so it's safe to call on every
     * Checkout entry. Adds to the existing cart rather than clearing it, like
     * Square adds a service to the current sale. The reservationId is stored on
     * the cart so the resulting order links back to the reservation.
     */
    /**
     * 🔴 DINERO (hz:427d8cf9:D4 y hz:f240839f:D14). Las mesas se cobran en su pantalla. A «Cobrar» sólo llega la sesión que se quedó en
     * PAYING: se tocó «Venta nueva» antes de que contestara «liberar mesa», o falló la lectura que sigue. Regresa al piso como al salir de
     * ella: en PAYING, el siguiente cobro de mostrador se le pagaría a esa cuenta. Antes ponía aquí el renglón «Cuenta Mesa N», muchas veces
     * ya pagada, que se podía cobrar otra vez, guardar o dejar para después. Al reabrirla en «Mesas» se lee su saldo de Avoqado.
     * También con un cobro de aquí todavía abierto (hz:f240839f:D15): no toca el carrito, y con la mesa pegada ese cobro perdía su cuenta.
     */
    fun consumePendingTableCobrar() {
        val session = tableSession.current() ?: return
        if (session.mode != com.avoqado.pos.tables.data.TableSession.Mode.PAYING) return
        secureStorage.venueId?.let { venue ->
            // Si algo de la mesa cambió en ese instante (una ronda que se confirmó), se niega: otra vez con lo nuevo.
            if (!tableSession.estacionar(venue, session)) tableSession.current()?.takeIf { it.mode == session.mode }?.let { tableSession.estacionar(venue, it) }
        }
        if (precioYaDecidido()) _avisoDeVales.value = MESA_CON_VENTA_A_MEDIAS
    }

    /** D13 (Codex r4 #2): una sola inscripción a la vez, en el orden en que llegaron. */
    private var consumiendoClase = false

    fun consumePendingClassSeed() {
        // La que está corriendo procesa la siguiente al terminar: dos a la vez se podían desordenar con el catálogo vacío.
        if (consumiendoClase) return
        // D9/D13: con el cobro abierto o una venta a medio cobrar (su «Saldo pendiente» frenaría el siguiente «Cobrar», Codex r6
        // #1), ninguna recién inscrita entra: pasan a «Clase pendiente» y la cajera decide cuándo agregarlas (nunca solas).
        if (cobroLoImpide(avisar = false) || hayVentaAMedias()) { classCheckoutSeed.esperarTodas(); return }
        val seed = classCheckoutSeed.consume() ?: return
        // D13 (Codex r1 #4): la de otra sucursal no se busca en este catálogo (se perdía sin aviso): espera en la suya.
        if (seed.venueId != null && seed.venueId != secureStorage.venueId) {
            classCheckoutSeed.esperar(seed)
            consumePendingClassSeed()   // Codex r4 #2: la siguiente de la fila no se queda escondida
            return
        }
        consumiendoClase = true
        // Codex r5 #2: si el carrito se descarta (o algo lanza) a media carga, la inscripción ya salió de la fila: vuelve a
        // «Clase pendiente» en vez de perderse con su lugar apartado.
        var colocada = false
        viewModelScope.launch {
            try {
                if (productsRepository.products.value.isEmpty()) {
                    productsRepository.fetchProducts()
                }
                // Codex r5 #3: la cajera cambió de sucursal mientras cargaba el catálogo: espera en la suya.
                if (seed.venueId != null && seed.venueId != secureStorage.venueId) {
                    classCheckoutSeed.esperar(seed); colocada = true
                    return@launch
                }
                // D9 (Codex r1 #3): el cobro se abrió mientras cargaba el catálogo: pasa a pendientes (y las demás al seguir).
                if (cobroLoImpide(avisar = false) || hayVentaAMedias()) {
                    classCheckoutSeed.esperar(seed); colocada = true
                    return@launch
                }
                val product = productsRepository.products.value.firstOrNull { it.id == seed.productId }
                if (product == null) {
                    // D13 (Codex r2 #8): antes se perdía con un log (el lugar ya estaba apartado en el servidor). Ahora queda en
                    // «Clase pendiente», donde la cajera ve que no está en el catálogo o la quita.
                    Log.w("🛒", "Class seed product ${seed.productId} not in catalog — goes to pending")
                    classCheckoutSeed.esperar(seed); colocada = true
                    return@launch
                }
                // Don't clobber a different reservation already linked to the cart:
                // seeding class B into a cart that already carries class A's
                // reservationId would leave the sale linked to only one of them.
                val existingResId = _cartState.value.reservationId
                if (existingResId != null && seed.reservationId != null && existingResId != seed.reservationId) {
                    // D13: antes se perdía (con su lugar ya apartado en el servidor); ahora queda en «Clase pendiente».
                    Log.w("🛒", "Cart already linked to reservation $existingResId — seed ${seed.reservationId} goes to pending")
                    classCheckoutSeed.esperar(seed); colocada = true
                    return@launch
                }
                addProductWithModifiers(product, quantity = seed.quantity, modifiers = emptyList())
                seed.reservationId?.let { resId -> _cartState.update { it.conLaCita(resId, seed) } }
                colocada = true
                ponerClientaDeLaClase(seed)
                Log.d("🛒", "Seeded class ${product.name} x${seed.quantity} from walk-in flow")
            } finally {
                if (!colocada) classCheckoutSeed.esperar(seed)
                consumiendoClase = false
                // Codex r3 #4 y r4 #2: la siguiente de la fila se procesa en su orden, salga como salga ésta. Con el carrito ya
                // descartado no (r5 #2): se quedaría sin correr; la toma el carrito siguiente.
                if (classCheckoutSeed.hayFrescas() && viewModelScope.isActive) consumePendingClassSeed()
            }
        }
    }

    /** D13: las clases que esperan en ESTA sucursal, para el aviso «Clase pendiente». */
    val clasesPendientes: StateFlow<List<com.avoqado.pos.pos.data.ClassCheckoutSeed.Seed>>
        get() = classCheckoutSeed.enEspera

    fun clasesPendientesDeEsteNegocio(): List<com.avoqado.pos.pos.data.ClassCheckoutSeed.Seed> =
        classCheckoutSeed.enEspera.value.filter { it.venueId == null || it.venueId == secureStorage.venueId }

    /**
     * D13: la cajera agrega una «Clase pendiente». Sólo a una venta nueva —carrito vacío y sin cliente elegido— para que nunca
     * caiga en la venta ni con el cliente de otra persona (Codex D13 r1 #1). @return por qué no se pudo, o `null` si entró.
     */
    fun agregarClasePendiente(seed: com.avoqado.pos.pos.data.ClassCheckoutSeed.Seed): String? {
        // D13 (Codex r3 #3): la cajera la quitó («Ya no la cobro aquí») mientras se consultaba a recepción.
        if (!classCheckoutSeed.estaEnEspera(seed)) return "Esta clase ya no está pendiente."
        if (cobroLoImpide()) return AVISO_COBRO_ABIERTO
        if (hayVentaAMedias()) return "Termina la venta a medio cobrar antes de agregar la clase."
        if (!_cartState.value.isEmpty || _selectedCustomer.value != null) {
            return "La clase va en su propia venta: termina o guarda la venta actual (y quita al cliente) para agregarla."
        }
        val product = productsRepository.products.value.firstOrNull { it.id == seed.productId }
            ?: return "Esta clase ya no está en el catálogo de esta sucursal."
        // D13 (Codex r2 #1): un carrito vacío todavía puede ser la copia guardada de otra persona (le quitaron todo). La clase
        // empieza una venta NUEVA, para que su cobro no retire esa copia ni herede nada de ella.
        val antes = _cartState.value.identidadDeVenta
        clearCart()
        if (_cartState.value.identidadDeVenta == antes) return "No se pudo empezar una venta nueva para la clase."
        classCheckoutSeed.quitarDeEspera(seed)
        addProductWithModifiers(product, quantity = seed.quantity, modifiers = emptyList())
        seed.reservationId?.let { resId -> _cartState.update { it.conLaCita(resId, seed) } }
        ponerClientaDeLaClase(seed)
        return null
    }

    /** hz:2c557f40:D1: la clienta que puso su clase. Se olvida en cuanto la cajera elige (o quita) a alguien: ésa ya la decidió ella. */
    private var clientaDeLaClase: String? = null

    /**
     * hz:2c557f40:D1: la venta de la clase sale a nombre de quien se inscribió, por el mismo camino que «Agregar cliente» (su descuento
     * pide el mismo permiso o PIN). No pisa a quien ya trae la venta, ni pone a nadie en la cuenta de una mesa. Con una membresía en
     * el carrito tampoco: se entrega a quien quede en la venta, y ese nombre lo pregunta «Cobrar» (Opus r1 #3).
     */
    private fun ponerClientaDeLaClase(seed: com.avoqado.pos.pos.data.ClassCheckoutSeed.Seed) {
        val clienta = seed.clienta ?: return
        if (_selectedCustomer.value != null || cobrandoUnaMesa() || hasCreditPack) return
        setSelectedCustomer(clienta)
        clientaDeLaClase = clienta.id
    }

    /**
     * Se fue la clase: su clienta se va con ella, aunque quede otra cosa en el carrito (Opus r1 #1). Si no, lo de otra persona se
     * cobraría a su nombre, o la siguiente venta nacería suya, sin que nadie la eligiera.
     */
    private fun soltarClientaDeLaClase() {
        val ella = clientaDeLaClase ?: return
        if (_selectedCustomer.value?.id == ella && _cartState.value.reservationId == null && !hayVentaAMedias()) setSelectedCustomer(null)
    }

    /** D13: «Ya no la cobro aquí» (recepción ya la cobró o la canceló): sale de pendientes; la reserva no se toca. */
    fun quitarClasePendiente(seed: com.avoqado.pos.pos.data.ClassCheckoutSeed.Seed) = classCheckoutSeed.quitarDeEspera(seed)

    // MARK: - Cart Operations

    private fun immediateServiceCourse() = serviceCoursesRepository?.immediateSnapshot()?.takeIf {
        secureStorage.venueType?.uppercase() in setOf("RESTAURANT", "CAFE", "HOTEL_RESTAURANT")
    }

    private fun freezePreparationForPendingProducts() {
        if (cobroAbierto) { cocinaPorAplicar = true; return }   // D9: se aplica en `cerrarCobro()`
        if (_pendingSplitOrder.value != null) return
        val immediate = immediateServiceCourse() ?: return
        val courses = serviceCoursesRepository?.courses?.value.orEmpty()
        _cartState.update { state -> state.copy(items = state.items.map { item ->
            if (item.type !is CartItemType.ProductItem || item.locked || item.areaTicketLineId != null || item.serviceCourse?.preparationVersion == 1) item
            else item.copy(serviceCourse = item.serviceCourse?.let { course -> course.copy(preparationVersion = 1,
                sortOrder = course.sortOrder ?: courses.indexOfFirst { it.id == course.id }.takeIf { it >= 0 } ?: 31) } ?: immediate)
        }) }
    }

    /**
     * El descuento automático que le toca en este momento (hz:3d4be3d8:D3). Quien enseña un precio antes de agregar lo pide UNA vez y lo
     * entrega al agregar: lo que se leyó es lo que entra, aunque la hora empiece o termine en medio.
     */
    fun automaticoDe(product: Product): AutomaticoDelRenglon? = ponAutomaticos?.para(product, _selectedCustomer.value?.grupoId)

    /** hz:2eb4740a:D14: cuándo se agregó un producto, traiga o no descuento. Con uno, la hora con que se leyó su precio. */
    private fun horaDeAgregar(automatico: AutomaticoDelRenglon?): String? = automatico?.agregadoEn ?: ponAutomaticos?.horaDeAgregar()

    fun addProduct(product: Product, automatico: AutomaticoDelRenglon? = ponAutomaticos?.para(product, _selectedCustomer.value?.grupoId)) {
        if (cobroLoImpide()) return
        // Agotado AVISA, nunca bloquea (Square-parity 2026-08-12): el registro
        // del sistema puede estar desfasado y el producto sí existir en el
        // anaquel. El stock queda en negativo como señal de descuadre.
        avisarSiAgotado(product)
        val nuevo = CartItem(
            type = CartItemType.ProductItem(product.id),
            name = product.name,
            unitPrice = product.priceInCents,
            imageUrl = product.imageUrl,
            colorHex = product.color,
            categoryId = product.categoryId ?: product.category?.id,
            serviceCourse = immediateServiceCourse(),
            catalogAt = product.catalogAt,
            automatico = automatico,
            agregadoEn = horaDeAgregar(automatico),
        )
        _cartState.update { state ->
            // Con cuál se junta lo dice `seJuntaCon`. Por qué:
            // 🔴 Una línea de promoción JAMÁS se fusiona: si el cliente pide una
            // cerveza suelta después de aplicar el 2x1, fusionarla subiría la
            // línea de la PROMOCIÓN a cantidad 3 — se cobraría $75 en vez de
            // $100 (el local pierde $25), la instancia viajaría con
            // `quantity = 3` (que el server rechaza junto a `promotionRef`) y el
            // inventario descontaría 3 unidades bajo un 2x1. Los guards de
            // `esLineaFija` no cubren esta puerta: el merge no pasa por ellos.
            // Tras un refresco del catálogo, otra unidad con OTRO precio es otra línea: la vieja conserva el precio
            // que el cliente ya vio. Con el MISMO precio se fusiona y se queda la hora más nueva (ese precio era
            // real en la lista más nueva); exigir la misma hora partiría «Café ×1, Café ×1» en cada refresco.
            // hz:0dc01bdd:D3 (Codex r1 #7): uno con nota no se junta: el segundo flan no va «Para llevar» porque el primero sí.
            // D7: tampoco con una pesada (es una venta aparte; fusionada quedaría cantidad 2 con el total de una).
            // hz:0dc01bdd:D12: ni con una rebajada a mano (sugerencia, descuento de la línea, precio): ésta va sin eso.
            state.copy(items = if (product.hasModifiers) state.items + nuevo else state.items.agregarOJuntar(nuevo))
        }
        Log.d("🛒", "Added product: ${product.name}")
    }

    fun addProductWithModifiers(
        product: Product,
        quantity: Int = 1,
        modifiers: List<SelectedModifier>,
        note: String? = null,
        isCortesia: Boolean = false,
        cortesiaReason: String? = null,
        priceAdjustment: Int? = null,
        /**
         * 🔴 El descuento COMPLETO, no su id. La línea congela `type` y `value`
         * para poder cobrar exactamente lo mismo que el server va a registrar;
         * con sólo el id, el POS cobraba precio de lista y la orden quedaba
         * rebajada — ver [CartItem.itemDiscountType].
         */
        discount: Discount? = null,
        /** f998c8: el motivo que eligió la caja para el descuento o el ajuste de esta línea (con «Pedir motivo» prendido). */
        motivo: com.avoqado.pos.pos.domain.MotivoElegido? = null,
        /** f998c8: el descuento lo trae una sugerencia (upsell), no una persona: no pide motivo. */
        descuentoSugerido: Boolean = false,
        /** Lo puesto a mano manda sobre éste; si se quita, vuelve. */
        automatico: AutomaticoDelRenglon? = ponAutomaticos?.para(product, _selectedCustomer.value?.grupoId),
    ) {
        if (cobroLoImpide()) return
        // Ver addProduct: agotado avisa, nunca bloquea.
        avisarSiAgotado(product)
        val newItem = CartItem(
            type = CartItemType.ProductItem(product.id),
            name = product.name,
            unitPrice = product.priceInCents,
            quantity = quantity,
            imageUrl = product.imageUrl,
            colorHex = product.color,
            categoryId = product.categoryId ?: product.category?.id,
            selectedModifiers = modifiers,
            itemNote = note,
            isCortesia = isCortesia,
            cortesiaReason = cortesiaReason,
            priceAdjustment = priceAdjustment,
            discountReason = motivo?.motivo?.takeIf { discount != null || priceAdjustment != null },
            discountReasonComment = motivo?.comentario?.takeIf { discount != null || priceAdjustment != null },
            descuentoSugerido = descuentoSugerido && discount != null,
            serviceCourse = immediateServiceCourse(),
            catalogAt = product.catalogAt,
            automatico = automatico,
            agregadoEn = horaDeAgregar(automatico),
        ).conDescuento(discount)
        _cartState.update { it.copy(items = it.items + newItem) }
        Log.d("🛒", "Added product with modifiers: ${product.name} x$quantity (${modifiers.size} mods)")
    }

    /**
     * Venta por peso (báscula): agrega una línea pesada. Cada pesada es SIEMPRE una línea NUEVA
     * — jamás se fusiona con otra (D9): dos pesadas del mismo jamón (0.435 y 0.512 kg) son ventas
     * distintas. quantity queda fija en 1; [unitPrice] guarda el precio POR KG y el total de línea
     * lo calcula [CartItem.totalPrice] (round(weightKg × precio/kg)). El aviso de stock lo da el
     * panel de captura (no bloquea aquí — el backend es la autoridad al cobrar).
     */
    fun addProductByWeight(product: Product, weightKg: Double, automatico: AutomaticoDelRenglon? = ponAutomaticos?.para(product, _selectedCustomer.value?.grupoId)) {
        if (cobroLoImpide()) return
        if (weightKg <= 0) return
        val newItem = CartItem(
            type = CartItemType.ProductItem(product.id),
            name = product.name,
            unitPrice = product.priceInCents, // precio POR KG
            quantity = 1,
            imageUrl = product.imageUrl,
            colorHex = product.color,
            categoryId = product.categoryId ?: product.category?.id,
            weightKg = weightKg,
            serviceCourse = immediateServiceCourse(),
            catalogAt = product.catalogAt,
            automatico = automatico,
            agregadoEn = horaDeAgregar(automatico),
        )
        _cartState.update { it.copy(items = it.items + newItem) }
        Log.d("🛒", "Added weighted product: ${product.name} (${weightKg} kg)")
    }

    /** hz:0dc01bdd:D3: el giro del negocio (`Venue.type`). Se descifra en cada lectura: la pantalla lo recuerda. */
    val giro: String? get() = secureStorage.venueType

    /** El tipo de pedido de la venta rápida (selector en el header del carrito). */
    fun setOrderType(orderType: String) {
        if (cobroLoImpide()) return
        _cartState.update { it.copy(orderType = orderType) }
    }

    fun addCustomAmount(name: String, amountCents: Int) {
        if (cobroLoImpide()) return
        val item = CartItem(
            type = CartItemType.CustomAmount,
            name = name,
            unitPrice = amountCents,
        )
        _cartState.update { it.copy(items = it.items + item) }
    }

    /** Add a prepaid credit pack (membresía) to the cart. Charges like a line item; on
     *  payment success the credits are granted to the attached customer. A customer is
     *  required to complete the charge (enforced at checkout). */
    private var lastPackAddId: String? = null
    private var lastPackAddAt: Long = 0

    fun addCreditPack(pack: com.avoqado.pos.articles.data.model.CreditPack) {
        if (cobroLoImpide()) return
        // Debounce accidental double-taps on the grid tile: two identical pack
        // lines within 1.5s is a mis-tap (and would double-charge + double-grant).
        val now = System.currentTimeMillis()
        if (lastPackAddId == pack.id && now - lastPackAddAt < 1500) return
        lastPackAddId = pack.id
        lastPackAddAt = now
        val item = CartItem(
            type = CartItemType.CreditPack(pack.id, pack.saleProof),
            name = pack.name,
            subtitle = if (pack.creditCount > 0) pack.creditsLabel else "Membresía",   // D679: «Ilimitado», nunca 99999
            unitPrice = pack.price.aCentavos(),
        )
        _cartState.update { it.copy(items = it.items + item) }
    }

    /** True when the cart contains a credit-pack line (needs a customer to charge). */
    val hasCreditPack: Boolean get() = _cartState.value.items.any { it.type is CartItemType.CreditPack }

    // MARK: - Promociones (combos, paquetes, 2x1)

    /**
     * Mete una promoción al carrito: UNA línea por opción elegida, todas atadas
     * por el mismo `promotionInstanceId`.
     *
     * Reglas que el server impone y que aquí se respetan por construcción:
     * - **Un 2x1 entra como UNA línea de cantidad 2** (la `quantity` de la
     *   opción), porque la deducción de inventario del server multiplica por
     *   ella. No son dos líneas de 1.
     * - 🔴 **3 combos = 3 instancias distintas, NUNCA `quantity: 3`**: el server
     *   responde 400 con `quantity ≠ 1` junto a `promotionRef`. Por eso cada
     *   toque genera su propio UUID y la cantidad de una línea de promoción no
     *   se puede editar desde el carrito.
     * - **Media promoción no entra**: si a un grupo le falta su elección, no se
     *   agrega nada y se devuelve `false`.
     *
     * El precio de las líneas es el estimado local
     * ([importesDePromocion]) — que además es lo que se cobra en la
     * venta rápida. El precio del PEDIDO lo calcula el server al aplicar.
     *
     * @return `true` sólo si de verdad entró — la UI celebra con eso, así que un
     *   "¡Combo agregado!" nunca puede mentir.
     */
    fun aplicarPromocion(promotion: Promotion, selecciones: Map<String, String> = emptyMap(), times: Map<String, com.avoqado.pos.pos.data.model.ServiceCourseSnapshot> = emptyMap(),
        extras: Map<String, List<SelectedModifier>> = emptyMap(),
        piezasConExtras: Set<String> = emptySet(),
    ): Boolean {
        if (cobroLoImpide()) return false
        val elegidas = opcionesElegidas(promotion, selecciones)
        if (elegidas.isNullOrEmpty()) {
            Log.w("🎁", "Promoción sin elección completa, no se agrega: ${promotion.name}")
            return false
        }
        if (times.isNotEmpty() && elegidas.any { times[it.grupo.id] == null }) return false
        val importes = importesDePromocion(promotion, elegidas)
        val instanceId = UUID.randomUUID().toString()
        val agregadoEn = java.time.Instant.now().toString()
        val nuevas = elegidas.mapIndexed { index, elegida ->
            CartItem(
                type = CartItemType.ProductItem(elegida.opcion.productId),
                // Extras sólo si la pieza manda su lista: sin la marca el SERVIDOR nunca los recibiría.
                selectedModifiers = if (elegida.grupo.id in piezasConExtras) extras[elegida.grupo.id].orEmpty() else emptyList(),
                comboConExtras = elegida.grupo.id in piezasConExtras,
                name = elegida.opcion.productName.ifBlank { promotion.name },
                // El carrito ya pinta `subtitle` bajo el nombre: es donde se lee
                // "Combo del día" sin volver al catálogo.
                subtitle = times[elegida.grupo.id]?.let { "${promotion.name} · ${it.label}" } ?: promotion.name,
                unitPrice = unitarioDePromocion(importes[index], elegida.opcion.quantity.coerceAtLeast(1)),
                quantity = elegida.opcion.quantity.coerceAtLeast(1),
                importeDelCombo = importes[index],
                promotionInstanceId = instanceId,
                promotionName = promotion.name,
                promotionId = promotion.id,
                promotionGroupId = elegida.grupo.id,
                promotionOptionId = elegida.opcion.id,
                promotionAddedAt = agregadoEn,
                serviceCourse = times[elegida.grupo.id],
            )
        }
        // D2: con un combo el descuento del cliente no se queda (spec punto 9: la app no lo pone con combos).
        quitarElDelClientePorOtro()
        _cartState.update { it.copy(items = it.items + nuevas) }
        freezePreparationForPendingProducts()
        Log.d("🎁", "Promoción aplicada: ${promotion.name} (${nuevas.size} líneas, instancia $instanceId)")
        return true
    }

    /**
     * Una promoción se quita COMPLETA: quitar una línea quita a todas sus
     * hermanas. Dejar media promoción en el carrito cobraría un combo a medias,
     * y el cajero no tendría cómo notarlo.
     */
    fun quitarPromocion(instanceId: String) {
        if (cobroLoImpide()) return
        if (_cartState.value.items.any { it.promotionInstanceId == instanceId && loQueFaltaLoImpide(it.id) }) return
        quitarLineasDePromocion(instanceId)
        soltarVentaYaCobrada()
        soltarClientaDeLaClase() // el combo pudo traer su clase
        // D2: sin el combo, el descuento del cliente que bloqueaba vuelve a ponerse solo (si no se quitó). Sólo aquí, en lo que
        // quita el cajero: el cobro por producto quita renglones pagados con [removeItem] y su orden ya decidió su descuento.
        ponerDescuentoDelClienteSiToca()
    }

    private fun quitarLineasDePromocion(instanceId: String) {
        _cartState.update { state -> state.conRenglones(state.items.filterNot { it.promotionInstanceId == instanceId }) }
        Log.d("🎁", "Promoción quitada: instancia $instanceId")
    }

    fun removeItem(itemId: String) {
        if (cobroLoImpide()) return
        // 🔴 La promoción se quita completa venga de donde venga el borrado
        // (deslizar, anular artículos, panel de detalle). El aviso previo
        // ("Se quitará el combo completo") lo da la UI; esta red de seguridad
        // impide que quede media promoción aunque alguien no lo pregunte.
        val promotionInstanceId = _cartState.value.items.firstOrNull { it.id == itemId }?.promotionInstanceId
        if (promotionInstanceId != null) {
            quitarLineasDePromocion(promotionInstanceId)
            return
        }
        val valeId = _cartState.value.items.firstOrNull { it.id == itemId }?.areaTicketId
        if (valeId != null) {
            // Sin apartado no hay nada que soltar en el servidor: el vale se quita aquí. Si no, el borrado fallaba y el
            // renglón se quedaba para siempre después de que el cobro pidiera volver a escanearlo (D1, 20-oct).
            if (areaTicketRepository.session.current() == null) quitarValeDelCarrito(valeId)
            else cambiarVales(listOf(quitarElVale(_cartState.value.items, valeId)))
            return
        }
        // Vaciar el carrito suelta la reserva y el PIN de cuenta ([CartState.conRenglones]): la clase sembrada no se sabe qué línea
        // era, y el siguiente cliente no hereda la aprobación del gerente.
        _cartState.update { state -> state.conRenglones(state.items.filter { it.id != itemId }) }
    }

    // MARK: - Cambios a los vales de la venta (hz:310453f8:D2)

    private val _cambiandoVales = MutableStateFlow(false)
    /** El SERVIDOR está quitando (o regresando) algo de un vale: los botones de la ventana y «Cobrar» se apagan. */
    val cambiandoVales: StateFlow<Boolean> = _cambiandoVales.asStateFlow()

    private var cambiosEnCurso: List<CambioDeVale> = emptyList()

    private val _deshacerVales = MutableStateFlow<DeshacerVales?>(null)
    /** La franja «Quitaste … · Deshacer»: se va con el siguiente cambio de la cuenta. */
    val deshacerVales: StateFlow<DeshacerVales?> by lazy {
        combine(_deshacerVales, _cartState) { hecho, cart -> hecho?.takeIf { it.valeEn(cart) } }
            .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, null)
    }

    private fun DeshacerVales.valeEn(cart: CartState) = cart.identidadDeVenta == venta && cart.items == cuenta

    fun deshacerCambioDeVales() {
        val hecho = _deshacerVales.value?.takeIf { it.valeEn(_cartState.value) } ?: return
        cambiarVales(hecho.cambios, regresando = hecho.texto)
    }

    /**
     * 🔴 DINERO. El único camino que le cambia los vales a la venta: de uno en uno y el doble toque no entra. Mientras contesta el
     * SERVIDOR el cobro no se abre ([hayConsultasDeCodigo], D9). Se detiene en el primer fallo y siempre lo dice
     * (hz:nube0000:na1d591e: antes el fallo sólo iba al log y la cajera creía que se había quitado).
     *
     * [regresando]: es «Deshacer» de ese texto; no ofrece otro «Deshacer», y si no se pudo, la franja se queda con lo que falta.
     */
    fun cambiarVales(cambios: List<CambioDeVale>, regresando: String? = null, alTerminar: () -> Unit = {}) {
        if (cambios.isEmpty() || cobroLoImpide() || detenerPorPagarDespues()) return alTerminar()
        if (!_cambiandoVales.compareAndSet(expect = false, update = true)) {
            // El doble toque de lo mismo ya va en camino; otra cosa no se hizo y se dice (auditoría r1 N1).
            if (cambios != cambiosEnCurso) _avisoDeVales.value = CAMBIO_DE_VALES_EN_CURSO
            return alTerminar()
        }
        cambiosEnCurso = cambios
        val venta = _cartState.value.identidadDeVenta
        _deshacerVales.value = null
        // D9 (Codex r3 #6): mientras el servidor quita el vale, el cobro no se abre (la misma espera que la pistola).
        consultasDeCodigo.update { it + 1 }
        viewModelScope.launch {
            val hechos = mutableListOf<CambioDeVale>()
            val alRevesDeLoHecho = mutableListOf<CambioDeVale>()
            var aviso: String? = null
            try {
                for (cambio in cambios) {
                    aviso = pedirCambioDeVale(cambio, venta)
                    if (aviso != null || _cartState.value.identidadDeVenta != venta) break
                    hechos += cambio
                    val vale = (cambio as? CambioDeVale.Piezas)?.valeId
                    alReves(cambio, elValeSeFue = _cartState.value.items.none { it.areaTicketId == vale })?.let { alRevesDeLoHecho.add(0, it) }
                }
            } finally {
                consultasDeCodigo.update { it - 1 }
                _cambiandoVales.value = false
                alTerminar()
            }
            // Otra venta empezó mientras contestaba: su resultado ya no es de la que está en pantalla.
            if (_cartState.value.identidadDeVenta != venta) return@launch
            val faltaron = cambios.drop(hechos.size)
            // Con la sesión olvidada (venció, o se soltó el cobro) sus vales salen todos del carrito: no sigue ninguno.
            val sinSesion = areaTicketRepository.session.current() == null
            // Quitando, lo dice `valesVencidos`. Con «Deshacer» van los dos: el vale que no regresó no es de los que salieron.
            val yaLoDiceElOtro = regresando == null && sinSesion && areaTicketRepository.session.terminoVencida
            aviso?.takeUnless { yaLoDiceElOtro }?.let {
                _avisoDeVales.value = if (sinSesion) it else it + loQueSigueEnLaCuenta(faltaron, cambios.size, _cartState.value.items)
            }
            soltarVentaYaCobrada()
            if (_cartState.value.identidadDeVenta != venta) return@launch // ya es otra venta: no hay a dónde regresar el vale
            val (texto, porDeshacer) = if (regresando != null) regresando to faltaron else loQueSeHizo(hechos) to alRevesDeLoHecho
            if (porDeshacer.isNotEmpty() && (aviso == null || !sinSesion)) {
                _deshacerVales.value = DeshacerVales(texto, porDeshacer, venta, _cartState.value.items)
            }
        }
    }

    private fun quitarValeDelCarrito(valeId: String) =
        _cartState.update { state -> state.conRenglones(state.items.filter { it.areaTicketId != valeId }) }

    /** null = hecho y ya en el carrito; si no, lo que lee la cajera. */
    private suspend fun pedirCambioDeVale(cambio: CambioDeVale, venta: String): String? {
        val sesion = areaTicketRepository.session
        val apartado = sesion.current()
        val valeId = when (cambio) {
            is CambioDeVale.Piezas -> cambio.valeId
            is CambioDeVale.QuitarVale -> cambio.valeId
            is CambioDeVale.TraerVale -> return when (val leido = resolveScannedBarcode(cambio.codigo)) {
                is ScannedBarcodeResult.AreaTicketsAdded -> null
                is ScannedBarcodeResult.Error -> leido.message
                else -> VALE_SIN_REGRESAR
            }
        }
        if (apartado == null) {
            quitarValeDelCarrito(valeId)
            return VALE_YA_NO_ESTA.takeIf { cambio is CambioDeVale.Piezas }
        }
        if (apartado.tieneAbono()) return com.avoqado.pos.payment.presentation.VALES_CON_ABONO
        val error = runCatching {
            if (cambio is CambioDeVale.Piezas) areaTicketRepository.fijarPiezas(valeId, cambio.renglonId, cambio.quedan)
            else areaTicketRepository.removeTicket(valeId)
        }.onSuccess { replaceAreaTicketLines(it, venta) }.exceptionOrNull() ?: return null
        if (error is kotlinx.coroutines.CancellationException) throw error
        Log.e("🎟️", "No se pudo cambiar el vale: ${error.message}")
        return when ((error as? com.avoqado.pos.areatickets.data.AreaTicketException)?.code) {
            com.avoqado.pos.areatickets.data.COBRO_YA_EMPEZO -> soltarCobroQueYaEmpezo(apartado.id)
            // Ya no está en esta venta, o ya lo tiene otra caja: se relee para que la cuenta diga lo mismo que el servidor. Se pinta la
            // copia del aparato, que nunca retrocede: un latido pudo traer algo más nuevo que esta relectura (auditoría r1 N2 y N3).
            com.avoqado.pos.areatickets.data.VALE_FUERA_DE_LA_VENTA, com.avoqado.pos.areatickets.data.VALE_EN_OTRA_VENTA -> {
                runCatching { areaTicketRepository.refresh() }
                sesion.current()?.let { replaceAreaTicketLines(it, venta, soltarSiQuedaVacia = false) }
                VALE_YA_NO_ESTA
            }
            else -> error.message
        } ?: com.avoqado.pos.areatickets.data.CAMBIO_DE_VALES_SIN_CONFIRMAR
    }

    /**
     * La venta ya estaba armada en el SERVIDOR (salieron del cobro sin red) y así no se le puede quitar nada. Sin un pago, se suelta y
     * los vales salen del carrito: al volver a escanearlos ya se les puede quitar. Con un pago o si no deja, se dice por qué.
     */
    private suspend fun soltarCobroQueYaEmpezo(apartadoId: String): String? {
        val error = runCatching { areaTicketRepository.cancel(soloSi = apartadoId) }.exceptionOrNull() ?: return COBRO_DE_VALES_SOLTADO
        releerSiTieneAbono(error)
        return if (areaTicketRepository.session.current()?.tieneAbono() == true) com.avoqado.pos.payment.presentation.VALES_CON_ABONO
        else error.message
    }

    /** «Cancelar productos» de Atajos: lo suelto uno por uno; de los vales, sólo lo marcado y de un jalón. */
    fun quitarMarcados(marcados: Set<String>) {
        val items = _cartState.value.items
        items.filter { it.id in marcados && it.areaTicketId == null }.forEach { quitarPorElCajero(it.id) }
        cambiarVales(cambiosAlQuitar(items, marcados))
    }

    /**
     * Líneas que no se editan sueltas: las de un vale (precio del server) y las
     * de una promoción. En una promoción la cantidad es parte del contrato —
     * el 2x1 ES una línea de 2— y subirla mandaría `quantity ≠ 1` junto a
     * `promotionRef`, que el server rechaza. Para vender 3 combos se tocan 3
     * veces las tarjetas: 3 instancias.
     */
    private fun esLineaFija(itemId: String): Boolean =
        _cartState.value.items.any { it.id == itemId && (it.locked || it.isPromotionLine) }

    /** 🔴 DINERO: con una parte ya cobrada, el renglón [itemId] no baja de lo que traía al cobrarla ([quedan] = 0: quitarlo). Avisa. */
    // Lo que falta no se quita ni se baja; lo agregado después sí (founder, 7-dic, para mesas: hz:bfdfe409:D3; aquí hz:427d8cf9:D4)
    private fun loQueFaltaLoImpide(itemId: String, quedan: Int = 0): Boolean {
        val enLaVenta = _pendingSplitOrder.value?.renglones?.find { it.id == itemId } ?: return false
        if (quedan >= enLaVenta.quantity) return false
        _avisoDeVales.value =
            if (vaciarBloqueadoPorAbono()) com.avoqado.pos.payment.presentation.VALES_CON_ABONO else LO_QUE_FALTA_NO_SE_QUITA
        return true
    }

    /**
     * hz:15ec4b14:D11 y D12: quedarse sin nada en una venta que la tarjeta cobró, o que nadie sabe si cobró, es «Vaciar» (se quitó uno por
     * uno, o se soltó el apartado de sus vales): ni esa tarjeta, ni su copia guardada, ni su cliente se le pegan a la venta siguiente.
     * Con el cobro abierto espera a [cerrarCobro]; con una parte cobrada la venta sigue viva.
     */
    private fun soltarVentaYaCobrada() {
        if (cobroAbierto || hayVentaAMedias() || !_cartState.value.isEmpty) return
        if (yaCobradoConTarjeta() == null && !tieneCobroEnDuda()) return
        val vencidos = _cartState.value.valesVencidos?.let { conLoDeLaTarjeta(it) } // se sigue leyendo aunque la venta termine
        vaciar()
        if (vencidos != null) _cartState.update { it.copy(valesVencidos = vencidos) }
    }

    /**
     * El aviso de los vales vencidos pide escanearlos y cobrar, y la venta que sigue ya no pregunta por la tarjeta de ésta: se dice aquí,
     * primero (auditoría caja r7 #1 y r8 #1). Ya cobrada, no hay nada que volver a cobrar.
     */
    private fun conLoDeLaTarjeta(vales: String): String = yaCobradoConTarjeta()?.let(::textoVentaYaCobrada)
        ?: listOfNotNull(avisoDeTarjetaSinConfirmar()?.takeIf { it !in vales }, vales).joinToString("\n\n")

    /**
     * Quitar un renglón a mano (deslizar, «Anular artículos», cantidad a cero). 🔴 D5 (Codex r5 #3) y hz:427d8cf9:D4: con una parte
     * cobrada, quitar su «Saldo pendiente» la vaciaba igual que «Vaciar»: no se deja y se dice por qué. Los cobros por artículo
     * quitan lo pagado con [removeItem], sin pasar por aquí.
     */
    fun quitarPorElCajero(itemId: String): Boolean {
        if (cobroLoImpide()) return false
        if (loQueFaltaLoImpide(itemId)) return false
        removeItem(itemId)
        soltarVentaYaCobrada()
        soltarClientaDeLaClase()
        // D2: lo que quitó el cajero (un combo, un vale sin apartado) pudo ser lo que bloqueaba el descuento del cliente.
        ponerDescuentoDelClienteSiToca()
        return true
    }

    /**
     * 🔴 D7: un renglón por peso es UNA pesada, cantidad 1 siempre. Su total ya ignora la cantidad y el SERVIDOR rechaza
     * `quantity ≠ 1` junto a `weightQuantity`. Dos pesadas = dos renglones ([addProductByWeight]). La pantalla ya oculta el
     * selector; esto lo cierra para cualquier otro camino. **iOS** pone la misma regla en su `CartViewModel.items`.
     */
    fun updateQuantity(itemId: String, newQuantity: Int) {
        if (cobroLoImpide()) return
        if (esLineaFija(itemId)) return
        if (newQuantity <= 0) {
            quitarPorElCajero(itemId)
            return
        }
        if (loQueFaltaLoImpide(itemId, quedan = newQuantity)) return
        _cartState.update { state ->
            state.copy(
                items = state.items.map {
                    if (it.id == itemId && it.weightKg == null) it.copy(quantity = newQuantity) else it
                },
            )
        }
    }

    /** hz:2eb4740a:D2: el momento con que se ofrece un descuento con días u horas, en la zona del negocio. */
    fun ahoraDelNegocio(): java.time.ZonedDateTime =
        ponAutomaticos?.ahora() ?: java.time.Instant.now().atZone(com.avoqado.pos.core.util.VenueTimeZone.zoneIdFor(secureStorage.venueTimezone))

    fun applyOrderDiscount(discount: Discount?, motivo: com.avoqado.pos.pos.domain.MotivoElegido? = null) {
        if (cobroLoImpide()) return
        if (_cartState.value.items.any { it.locked }) return
        if (parteCobradaLoImpide(avisar = discount != _cartState.value.orderDiscount)) return
        if (cuponConPremioLoImpide(discount, _cartState.value.pendingStampReward)) return
        // D6: sin «Aplicar descuentos», el descuento se pone con el PIN de un gerente (como Square); sin red o sin PIN, se dice.
        if (discount != null && pedirPinDelDescuentoDeCuenta(discount, motivo)) return
        ponerDescuentoDeCuenta(discount, motivo, autorizacion = null)
    }

    /**
     * 🔴 DINERO (hz:0af4f25d:D1). El SERVIDOR rechaza la venta con un cupón y un premio juntos: sin esto la cajera se enteraba al cobrar, con el
     * dinero ya en la mano. El que llega segundo no se pone y se dice; el que estaba se queda. true = no se puede.
     */
    private fun cuponConPremioLoImpide(descuento: Discount?, premio: com.avoqado.pos.loyalty.data.PremioPorAplicar?): Boolean {
        if (descuento?.couponCode.isNullOrBlank() || premio == null) return false
        _avisoDeDescuento.value = com.avoqado.pos.pos.data.CUPON_NO_SE_COMBINA_CON_PREMIO // no el del premio: su cotización lo pisaría
        return true
    }

    /** Pone (o quita) el descuento de cuenta. [autorizacion]: el PIN del gerente para ESTE descuento (D6), o null. */
    private fun ponerDescuentoDeCuenta(
        discount: Discount?,
        motivo: com.avoqado.pos.pos.domain.MotivoElegido?,
        autorizacion: com.avoqado.pos.pos.data.model.AutorizacionDeCuenta?,
    ) {
        // D2: quitar el del cliente desde la hoja de descuentos es su «Quitar»; otro descuento encima lo quita y lo dice.
        if (discount == null) quitarDescuentoDelCliente() else quitarElDelClientePorOtro()
        // Otro descuento es otra cuenta: el monto fijo del anterior ya no aplica. f998c8: su motivo tampoco (otro descuento, otro por qué).
        _cartState.update {
            it.copy(
                orderDiscount = discount,
                descuentoDeCuentaCongelado = null,
                orderDiscountReason = motivo?.motivo?.takeIf { discount != null },
                orderDiscountReasonComment = motivo?.comentario?.takeIf { discount != null },
                autorizacionDeCuenta = autorizacion,
            )
        }
        // D2: quitar un manual (o cupón) que estaba antes deja lugar al del cliente, si no se le quitó en esta venta.
        if (discount == null) ponerDescuentoDelClienteSiToca()
    }

    private var pidiendoPinDeCuenta = false

    /**
     * 🔴 DINERO (D6, hz:1d10e3f9:D6, «como Square»). Quien no tiene «Aplicar descuentos» toca un descuento de cuenta (del catálogo o
     * manual): lo pone un gerente con su PIN, UNA vez, atado a ESE descuento y sin monto (la cuenta puede crecer). El teclado le
     * enseña cuánto es ahora. Sin red, con el PIN apagado o en un puesto sin «Crear órdenes» (su venta no llevaría el descuento al
     * SERVIDOR) no se pone y se dice. No aplica al cupón, al referido ni al del cliente (sus candados), ni a la cortesía de toda la
     * cuenta ni al que pide aprobación (sus PIN se piden al cobrar). true = se encargó.
     */
    private fun pedirPinDelDescuentoDeCuenta(
        discount: Discount,
        motivo: com.avoqado.pos.pos.domain.MotivoElegido?,
        alCobrar: Boolean = false,
    ): Boolean {
        if (discount.couponCode != null || discount.source != null || discount.pideAprobacion ||
            discount.id.startsWith(CORTESIA_DE_CUENTA_PREFIJO) || puedeAplicarDescuentos()
        ) return false
        val estado = _cartState.value
        val conEste = estado.copy(orderDiscount = discount, descuentoDeCuentaCongelado = null)
        // Codex r4 #9: también en $0 (carrito vacío o sin artículos que apliquen): el % crece con la cuenta y el PIN la cubre.
        val monto = conEste.orderDiscountCents
        if (!hayConexionConAvoqado()) {
            _avisoDeDescuento.value = DESCUENTO_DE_CUENTA_SIN_RED
            return true
        }
        val coordinador = managerOverrideCoordinator?.takeIf { pinPrendido() }
        if (coordinador == null || !com.avoqado.pos.core.domain.RoleManager(secureStorage).hasVenuePermission("orders:create")) {
            _avisoDeDescuento.value = DESCUENTO_DE_CUENTA_SIN_PERMISO
            return true
        }
        if (pidiendoPinDeCuenta) return true
        // La misma etiqueta que [CartState.etiquetaDeCuenta] tendrá con artículos; aquí sin depender del monto (Codex r4 #9: en $0).
        val etiqueta = if (ID_DEL_CATALOGO.matches(discount.id)) discount.id else "manual"
        // D21 (hz:a3cf9914:D21): atado a ESTE carrito y a ESTE valor; el SERVIDOR sólo lo gasta en esta venta con este valor.
        val venta = estado.identidadDeVenta
        val valor = valorDelPinDeCuenta(discount)
        val llave = "descuento-venta:$etiqueta:$venta:$valor"
        // D21 (r2 #1, r3 #1 y #2): si la venta cambia mientras el GERENTE teclea (otro cliente, ninguno, o sin productos), sube.
        val generacion = estado.generacionDelPinDeCuenta
        pidiendoPinDeCuenta = true
        viewModelScope.launch {
            val token = try {
                // D21 r1 #2: el teclado dice el VALOR que se ata al PIN (con el carrito vacío también) y, si difiere, lo que rebaja hoy.
                val legible = valorLegibleDelPinDeCuenta(discount)
                val ahora = formatCents(monto).takeIf { monto > 0 && it != legible }?.let { " (ahora −$it)" }.orEmpty()
                val contexto = "Descuento: ${discount.name} · $legible$ahora"
                if (coordinador.preauthorize(PERMISO_DESCUENTO_DEL_CLIENTE, llave, contexto)) {
                    coordinador.tomarPreautorizado(PERMISO_DESCUENTO_DEL_CLIENTE, llave)
                } else {
                    null
                }
            } finally {
                pidiendoPinDeCuenta = false
            }
            // Canceló o venció; o ya es otra venta, o el cobro ya se abrió: no se pone nada.
            if (token == null || _cartState.value.identidadDeVenta != venta || cobroLoImpide()) return@launch
            if (_cartState.value.items.any { it.locked }) return@launch
            // D21: lo mismo que borraría el PIN ya puesto (A3 y A7) lo descarta en camino; ponerle cliente a una venta sin él, no.
            if (_cartState.value.generacionDelPinDeCuenta != generacion) {
                _avisoDeDescuento.value = DESCUENTO_DE_CUENTA_CAMBIO_LA_VENTA
                return@launch
            }
            val autorizacion = AutorizacionDeCuenta(token, etiqueta, venta = venta, valor = valor)
            if (!alCobrar) {
                // hz:427d8cf9:D1: mientras el GERENTE tecleaba se cobró una parte.
                if (!parteCobradaLoImpide()) ponerDescuentoDeCuenta(discount, motivo, autorizacion)
                return@launch
            }
            // D9: al cobrar sólo faltaba el PIN; el descuento (su motivo, su monto) se queda como está, si sigue siendo ése. El cobro
            // no sigue solo (Codex D9 r1 #4 a #6): la cajera toca «Cobrar» otra vez y pasa por todas las puertas con la venta de ahora.
            if (_cartState.value.orderDiscount != discount) return@launch
            _cartState.update { it.copy(autorizacionDeCuenta = autorizacion) }
            carritoAlSoltarPin = null
        }
        return true
    }

    /**
     * D9 (hz:cf6cbc51:D9): el cobro se cerró sin cobrar y su orden ya había nacido con este PIN: el SERVIDOR lo gastó (también si se
     * anuló). Se suelta por el camino de D21 (sin PIN y la generación +1) y el siguiente «Cobrar» lo pide otra vez. Sólo ESE token.
     */
    fun soltarPinDeCuentaGastado(token: String) {
        if (_cartState.value.autorizacionDeCuenta?.token != token) return
        _cartState.update { it.copy(autorizacionDeCuenta = null, generacionDelPinDeCuenta = it.generacionDelPinDeCuenta + 1) }
        // Copia propia de los renglones: si alguno cambiara por dentro, la comparación falla y se queda el aviso (lado seguro).
        carritoAlSoltarPin = _cartState.value.let { it.copy(items = it.items.map { item -> item.copy() }) }
    }

    /**
     * D9 (founder «A»; Codex r3 a r5: una marca que había que borrar camino por camino sobrevivía a otros que crean una venta): el
     * carrito TAL CUAL quedó al soltar el PIN gastado. «Cobrar» pide ahí mismo el del gerente sólo si el carrito sigue idéntico y no
     * se abrió ningún cobro desde entonces ([abrirCobro]); cualquier cambio (cantidad, premio, cliente, descuento, «Pagar después»)
     * vuelve al aviso de quitar y volver a poner. No viaja con el carrito guardado ni con su foto.
     */
    private var carritoAlSoltarPin: CartState? = null

    /** D9: «Cobrar» pediría ahí mismo el PIN del gerente (para las pruebas). */
    internal val pidePinAlCobrar: Boolean get() = carritoAlSoltarPin?.let { it == _cartState.value } == true

    fun setOrderNote(note: String?) {
        if (cobroLoImpide()) return
        _cartState.update { it.copy(orderNote = note) }
    }

    fun markItemAsCortesia(itemId: String, reason: String?) {
        if (cobroLoImpide()) return
        // Una promoción no se regala línea por línea: el server cobra la
        // promoción completa, así que poner la línea en $0 aquí cobraría algo
        // distinto de lo que queda en la orden. Se quita el combo y se da el
        // producto suelto de cortesía. (El guard es sólo de promoción: el de
        // `locked` no estaba aquí y no es de esta task cambiarlo.)
        if (_cartState.value.items.any { it.id == itemId && it.isPromotionLine }) return
        if (cambiaElPrecio(itemId) { !it.isCortesia } && parteCobradaLoImpide()) return
        _cartState.update { state ->
            state.copy(
                items = state.items.map {
                    if (it.id == itemId) it.copy(isCortesia = true, cortesiaReason = reason)
                    else it
                },
            )
        }
        Log.d("🛒", "Marked item $itemId as cortesia")
    }

    fun updateItemNote(itemId: String, note: String?) {
        if (cobroLoImpide()) return
        if (_cartState.value.items.any { it.id == itemId && it.locked }) return
        _cartState.update { state ->
            state.copy(
                items = state.items.map {
                    if (it.id == itemId) it.copy(itemNote = note) else it
                },
            )
        }
    }

    /** La ficha del producto guarda la cortesía y el precio aunque nadie los haya tocado: sólo cuenta lo que de verdad cambia. */
    private fun cambiaElPrecio(itemId: String, cambia: (CartItem) -> Boolean): Boolean =
        _cartState.value.items.any { it.id == itemId && cambia(it) }

    fun updateItemCortesia(itemId: String, isCortesia: Boolean, reason: String?) {
        if (cobroLoImpide()) return
        if (esLineaFija(itemId)) return
        if (cambiaElPrecio(itemId) { it.isCortesia != isCortesia } && parteCobradaLoImpide()) return
        _cartState.update { state ->
            state.copy(
                items = state.items.map {
                    if (it.id == itemId) it.copy(isCortesia = isCortesia, cortesiaReason = reason)
                    else it
                },
            )
        }
    }

    fun updateItemPriceAdjustment(itemId: String, priceCents: Int?, motivo: com.avoqado.pos.pos.domain.MotivoElegido? = null) {
        if (cobroLoImpide()) return
        if (esLineaFija(itemId)) return
        if (cambiaElPrecio(itemId) { it.priceAdjustment != priceCents } && parteCobradaLoImpide()) return
        _cartState.update { state ->
            state.copy(
                items = state.items.map {
                    if (it.id != itemId) {
                        it
                    } else {
                        // f998c8: un ajuste nuevo trae su motivo; quitar el ajuste conserva el del descuento de catálogo, si queda uno.
                        val conAjuste = it.copy(priceAdjustment = priceCents)
                        when {
                            motivo != null && priceCents != null -> conAjuste.copy(discountReason = motivo.motivo, discountReasonComment = motivo.comentario)
                            priceCents == null && conAjuste.itemDiscountId.isNullOrBlank() -> conAjuste.copy(discountReason = null, discountReasonComment = null)
                            else -> conAjuste
                        }
                    }
                },
            )
        }
    }

    /** hz:3d4be3d8:D3: el renglón queda a precio completo y no vuelve solo; otra pieza igual que se agregue se junta con él, sin descuento. */
    fun quitarAutomatico(itemId: String) = marcarAutomatico(itemId, quitado = true)

    /** Devuelve el mismo que se le puso al agregarlo, aunque su hora ya haya pasado. */
    fun volverAPonerAutomatico(itemId: String) = marcarAutomatico(itemId, quitado = false)

    private fun marcarAutomatico(itemId: String, quitado: Boolean) {
        if (cobroLoImpide()) return
        if (esLineaFija(itemId)) return
        if (!cambiaElPrecio(itemId) { it.automatico != null && it.automaticoQuitado != quitado }) return
        if (parteCobradaLoImpide()) return
        _cartState.update { state ->
            state.copy(items = state.items.map { if (it.id == itemId) it.copy(automaticoQuitado = quitado) else it })
        }
    }

    /** f998c8: el switch y la lista de motivos del negocio (guardados: sirven sin red). Sin repositorio (pruebas), apagado. */
    val motivosDeDescuento: com.avoqado.pos.pos.domain.MotivosDeDescuento
        get() = com.avoqado.pos.pos.domain.MotivosDeDescuento(secureStorage.discountReasonRequired, secureStorage.discountReasons)

    /** f998c8: lo que pide motivo y no lo trae (carrito restaurado, venta que regresó del cobro con saldo…). Vacío = se puede seguir. */
    fun descuentosSinMotivo(): List<String> = _cartState.value.descuentosSinMotivo(motivosDeDescuento)

    /** f998c8: pone el motivo que eligió la caja en todo lo que lo pide y no lo trae (la última puerta antes de cobrar). */
    fun ponerMotivoEnLoQueFalta(motivo: com.avoqado.pos.pos.domain.MotivoElegido) {
        if (cobroLoImpide()) return
        _cartState.update { it.conMotivoEnLoQueFalta(motivo) }
    }

    fun saveCurrentCart(name: String? = null): Boolean {
        if (cobroLoImpide()) return false
        if (detenerPorPagarDespues()) return false
        if (bloqueoDeEntrega() != null) return false
        val state = _cartState.value
        if (state.isEmpty || state.items.any { it.locked }) return false
        // D5 (Codex r3 #5): guardar también vaciaba la venta de vales con abono (y su saldo guardado se cobraba aparte).
        if (vaciarBloqueadoPorAbono()) return false
        // Tablero D3 (Codex r9): guardar soltaba el vínculo y, al restaurarlo, el saldo se cobraba dentro de otra venta.
        if (hayVentaAMedias()) return false

        val cartName = name ?: "Carrito ${
            com.avoqado.pos.core.util.VenueTimeZone.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
        }"
        if (!savedCartsRepository.saveCart(comoCarritoGuardado(state, cartName, _selectedCustomer.value))) return false
        // El cliente se fue CON el carrito guardado (`attachedCustomerId` arriba), así
        // que aquí la venta terminó: si no se suelta, se queda en el encabezado y la
        // venta siguiente nace con él.
        finalizarVenta()
        Log.d("🛒", "Cart saved as: $cartName")
        return true
    }

    /** La copia de «Carritos guardados» de [state]. La usan guardar el carrito y «Pagar después» rechazado con otra venta. */
    private fun comoCarritoGuardado(
        state: CartState,
        cartName: String,
        cliente: SelectedCustomer?,
        // D8: la sucursal del intento cuando se sabe (ponerASalvo); null = la pone el almacén al guardar (Codex r2 #1).
        venueId: String? = null,
    ): SavedCart =
        SavedCart(
            id = state.carritoGuardadoId ?: UUID.randomUUID().toString(),
            name = cartName,
            orderType = state.orderType,
            // 🔴 D5 (Codex r6): se guarda con un vale de ESTA mercancía pedido sin respuesta: la copia nace marcada (D1) y
            // restaurarla pregunta; si no, después de «Recuperar» salía como segundo vale.
            cobroIniciadoEn = savedCartsRepository.savedCarts.value.firstOrNull { it.id == state.carritoGuardadoId }?.cobroIniciadoEn
                ?: System.currentTimeMillis().takeIf {
                    sucursalDeLaVenta?.let { v -> lineasDeValeEnPantalla()?.let { secureStorage.mercanciaDeValeEnDuda(v, it) } } == true
                }
                // hz:83064746:D5: se guarda con un cobro con tarjeta de esta venta todavía en duda.
                ?: com.avoqado.pos.payment.domain.PendientesDeTarjeta.enDudaDesde(secureStorage.pendingCardChargesJson, state.llaveParaLaMaquina),
            items = state.items.map { item ->
                SavedCartItem(
                    lineId = item.id,
                    weightKg = item.weightKg,
                    productId = when (val type = item.type) {
                        is CartItemType.ProductItem -> type.productId
                        is CartItemType.CustomAmount -> null
                        is CartItemType.CreditPack -> null
                    },
                    packId = (item.type as? CartItemType.CreditPack)?.packId,
                    packSaleProof = (item.type as? CartItemType.CreditPack)?.saleProof,
                    packSubtitle = item.subtitle.takeIf { item.type is CartItemType.CreditPack },
                    name = item.name,
                    unitPrice = item.unitPrice,
                    quantity = item.quantity,
                    modifiers = item.selectedModifiers.map { mod ->
                        SavedModifier(
                            groupId = mod.groupId,
                            groupName = mod.groupName,
                            modifierId = mod.modifierId,
                            modifierName = mod.modifierName,
                            priceInCents = mod.priceInCents,
                            note = mod.note,
                        )
                    },
                    note = item.itemNote,
                    isCortesia = item.isCortesia,
                    cortesiaReason = item.cortesiaReason,
                    priceAdjustment = item.priceAdjustment,
                    itemDiscountId = item.itemDiscountId,
                    itemDiscountType = item.itemDiscountType,
                    itemDiscountValue = item.itemDiscountValue,
                    itemDiscountName = item.itemDiscountName,
                    itemDiscountMax = item.itemDiscountMax,
                    discountReason = item.discountReason,
                    discountReasonComment = item.discountReasonComment,
                    descuentoSugerido = item.descuentoSugerido,
                    promotionInstanceId = item.promotionInstanceId,
                    promotionName = item.promotionName,
                    promotionId = item.promotionId,
                    promotionGroupId = item.promotionGroupId,
                    promotionOptionId = item.promotionOptionId,
                    promotionAddedAt = item.promotionAddedAt,
                    importeDelCombo = item.importeDelCombo,
                    comboConExtras = item.comboConExtras,
                    serviceCourse = item.serviceCourse,
                    catalogAt = item.catalogAt,
                    automatico = item.automatico,
                    automaticoQuitado = item.automaticoQuitado,
                    agregadoEn = item.agregadoEn,
                    automaticosQuitados = item.automaticosQuitados,
                )
            },
            orderDiscount = state.orderDiscount,
            orderDiscountReason = state.orderDiscountReason,
            orderDiscountReasonComment = state.orderDiscountReasonComment,
            orderNote = state.orderNote,
            orderTaxPercent = state.orderTaxPercent,
            reservationId = state.reservationId,
            productoDeLaCita = state.productoDeLaCita,
            personasDeLaCita = state.personasDeLaCita,
            attachedCustomerId = cliente?.id,
            // D2: el nombre y el descuento del cliente, el PIN del gerente y los «quitados» viajan con la venta.
            attachedCustomerName = cliente?.name,
            attachedCustomerDescuento = cliente?.descuentoDelCliente,
            attachedCustomerGroupId = cliente?.grupoId,
            autorizacionDelDescuento = state.autorizacionDelDescuento,
            descuentosDeClienteQuitados = state.descuentosDeClienteQuitados,
            llavePagarDespues = state.llavePagarDespues,
            // D8: el carrito se enseña sólo en su sucursal.
            venueId = venueId,
            llaveDeLaMaquina = state.llaveParaLaMaquina,
            intentoConTarjeta = state.intentoConTarjeta,
        )

    fun clearCart() = vaciarCarrito(soltarApartado = true)

    /**
     * [clearCart] con [soltarApartado] = false: no le pide al servidor soltar el apartado de vales. Sólo para cuando el carrito sigue
     * siendo la MISMA venta de vales, ahora por su saldo ([ponerSaldoTrasCuentaCambiada]).
     */
    private fun vaciarCarrito(soltarApartado: Boolean) {
        if (cobroLoImpide()) return
        bloqueoDeEntrega()?.let { _avisoDelCarrito.value = it; return }
        if (soltarApartado && areaTicketRepository.session.current() != null) {
            viewModelScope.launch {
                runCatching { areaTicketRepository.cancel() }
                    .onFailure { Log.e("🎟️", "No se pudo liberar la sesión al limpiar el carrito: ${it.message}") }
            }
        }
        _cartState.value = defaultCartState()
        _avisoDelCarrito.value = null
        // Referral capture state is per-order, so wiping the cart must wipe
        // the code + validation too. The discount referenced by the validation
        // already lives on cartState.orderDiscount and is dropped above.
        tarjetaDelReferido()
        // 🔴 DINERO. Vaciar el carrito es el fin de la venta, así que el vínculo
        // con la orden a medio cobrar muere aquí. Es el camino por el que pasa
        // *casi* todo arranque de venta nueva (cobro completo, guardar carrito,
        // pagar después, vaciar, cambio de local).
        //
        // 🔴 Pero NO es el único: `restoreSavedCart` y el descarte de staff en
        // `fetchStaff` reemplazan `_cartState` a pelo sin pasar por aquí, y por
        // eso limpian el vínculo ellos mismos. Si agregas otro reemplazo directo
        // de `_cartState.value`, **límpialo ahí también** — esto no te cubre solo.
        //
        // Sólo el vínculo DURABLE: `chargingAgainstOrderId` (el cobro abierto) no
        // se toca aquí a propósito — ver su doc.
        //
        // El split lo vuelve a marcar DESPUÉS de dejar el saldo en el carrito.
        _pendingSplitOrder.value = null
        Log.d("🛒", "Cart cleared")
    }

    /**
     * 🔴 FIN DE VENTA: vacía el carrito **y suelta al cliente**.
     *
     * Existe porque `clearCart()` significa dos cosas distintas y mezclarlas cuesta
     * dinero: en un split de mostrador se llama **a media venta** para sustituir el
     * carrito por el "Saldo pendiente", y ahí el cliente TIENE que sobrevivir para la
     * parte 2. Por eso el cliente no se suelta dentro de `clearCart()` — se suelta
     * aquí, donde la venta de verdad se acaba.
     *
     * Es el mismo desdoble que ya se hizo con el vínculo de la orden
     * ([chargingAgainstOrderId] vs. el vínculo durable): dos ciclos de vida que se
     * veían iguales.
     *
     * **Úsalo en toda salida que termine la venta** — vaciar a mano, guardar el
     * carrito, cambiar de local, emitir un vale, pagar después. Dejar `clearCart()` a
     * secas en una de ésas deja al cliente pegado y la venta SIGUIENTE nace con él:
     * lealtad, CFDI e historial de quien no compró. En el cobro NO se usa: ese camino
     * pasa por [aplicarCobroConfirmado], que decide si la venta cerró o sigue viva.
     */
    fun finalizarVenta() {
        if (cobroLoImpide()) return
        bloqueoDeEntrega()?.let { _avisoDelCarrito.value = it; return }
        clearCart()
        setSelectedCustomer(null)
    }

    /**
     * El botón «Vaciar»: termina la venta y, 🔴 D2 (vales-ciclo), suelta la llave de emisión de vales. Es la salida que da el
     * aviso del 409 («… o vacíalo»), y sólo aquí: guardar el carrito o pagar después la conservan, así un vale cuya respuesta
     * se perdió vuelve con el mismo contenido y el servidor devuelve ESE vale en vez de crear otro.
     */
    fun vaciar() {
        if (cobroLoImpide()) return
        if (detenerPorPagarDespues()) return
        secureStorage.venueId?.let { secureStorage.soltarLlaveDeEmisionDeVales(it) }
        finalizarVenta()
    }

    /**
     * J7 (vales-ciclo r0): termina la venta [venta] —la que emitió el vale— sólo si el carrito sigue siendo ella. Reimprimir o
     * guardar el PDF de un vale anterior con otra venta en pantalla no la vacía; sin venta conocida (tras reiniciar), nada.
     */
    fun finalizarVentaSiEs(venta: String?) {
        if (venta != null && venta == _cartState.value.identidadDeVenta) finalizarVenta()
    }

    /** En qué quedó la venta tras un cobro confirmado. Espeja 1:1 los tres caminos. */
    enum class RamaCobro {
        /** Split por producto: se pagaron renglones sueltos. */
        RENGLONES_PAGADOS,

        /** Quedó saldo: el carrito pasa a ser "Saldo pendiente". */
        QUEDA_SALDO,

        /** Pago completo. */
        PAGO_COMPLETO,
    }

    data class CobroAplicado(
        val rama: RamaCobro,
        /**
         * 🔴 La venta se ACABÓ: no queda saldo y el carrito quedó vacío. NO es lo
         * mismo que [RamaCobro.PAGO_COMPLETO]: un split **por producto** que paga
         * los últimos renglones cierra la venta desde [RamaCobro.RENGLONES_PAGADOS].
         */
        val ventaTerminada: Boolean,
        val aplicadoAlCarritoActual: Boolean = true,
    )

    /**
     * 🔴 DINERO. Aplica al carrito el resultado de un cobro confirmado y decide si la
     * venta terminó. Vive aquí —y no en el Composable— porque es una decisión de
     * negocio: en la pantalla no se podía probar, y por eso el hueco de abajo pasó
     * desapercibido.
     *
     * **La venta terminó ⇔ no queda saldo Y el carrito quedó vacío.** Las dos
     * condiciones se cubren entre sí: sin la del saldo, quitar los renglones de un
     * combo podría vaciar el carrito con dinero todavía pendiente; sin la del
     * carrito, un split por producto que paga TODO se leería como venta viva.
     *
     * 🔴 El caso que se escapaba: el `when` evalúa `BYPRODUCT` PRIMERO, así que
     * cobrar por producto marcando todos los renglones —incluso sin ninguna parte
     * previa, la venta entera de un tirón— cae en esa rama con saldo 0. Soltar al
     * cliente sólo en la rama de pago completo dejaba al cliente pegado en **toda**
     * venta cobrada por producto que vaciara el carrito, y la venta siguiente nacía
     * con él.
     */
    fun aplicarCobroConfirmado(
        splitType: String?,
        paidItemIds: Set<String>,
        remainingBalanceCents: Int,
        /** Lo que el servidor confirmó del premio (0 = lo rechazó); null = la venta no llevaba premio. */
        premioConfirmadoCents: Int? = null,
        carritoGuardadoDelCobro: String? = _cartState.value.carritoGuardadoId,
        identidadDeVentaDelCobro: String? = null,
        /** Lo que el servidor corrigió en las líneas de esta venta. Vacío = no se toca ni el carrito ni el descuento. */
        cambiosDePrecio: List<CambioDePrecio> = emptyList(),
        /** El descuento de cuenta como quedó en la orden (fijo tras un 201 con cambios; null tras un 409 o sin descuento). */
        descuentoDeCuentaCongelado: DescuentoCongelado? = null,
        /** D7: `remainingBalanceCents` lo confirmó el SERVIDOR (no es la resta local). */
        saldoDelServidor: Boolean = false,
        /** hz:08ce1314:D1: las personas que faltan si se cobró una de «Partes iguales». */
        personasQueFaltan: Int? = null,
        /** hz:83064746:D5 (Codex r4 #4): los cobros con tarjeta de este pago; su venta se suelta al retirar la copia. */
        cobrosConTarjeta: List<String> = emptyList(),
        /** hz:fb02e3e1:D6: el cobro ya mandó a cocina todo el carrito (`PaymentCompletion.comandaMandada`). */
        comandaMandada: Boolean = false,
    ): CobroAplicado = delCobro {
        val identidadOriginal = _cartState.value.identidadDeVenta
        val creacionOriginal = _cartState.value.creacionIncierta
        val vinoDeGuardado = _cartState.value.vinoDeCarritoGuardado
        val conTarjeta = _cartState.value.intentoConTarjeta
        val nacioAqui = _cartState.value.nacioEnEstaCaja   // Codex código POS r8 #2: el saldo de una venta restaurada sigue siendo restaurado
        val llaveOriginal = _cartState.value.llaveDeLaMaquina // hz:83064746:D5: el saldo es la misma venta para la tarjeta y la máquina
        // hz:83064746:D6 (Codex r3 #6): y conserva a su vendedor, aunque entretanto haya entrado otra sesión (tu propio PIN).
        val vendedorOriginal = _cartState.value.selectedStaffId
        val nombreDelVendedor = _cartState.value.selectedStaffName
        val tipoOriginal = _cartState.value.orderType // hz:0dc01bdd:D1: el saldo sigue siendo «Recoger»
        // El recibo retira su copia; una respuesta tardía no puede tocar la venta siguiente.
        val copiaRetirada = carritoGuardadoDelCobro?.let { savedCartsRepository.deleteCart(it) } ?: true
        if (!copiaRetirada) Log.w("🛒", "No se confirmó el retiro de la copia marcada $carritoGuardadoDelCobro")
        // 🔴 DINERO. hz:83064746:D5 (Codex r4 #4): la venta deja de constar «ya pagada con tarjeta» (y su saldo se puede cobrar) sólo
        // con su copia guardada ya retirada. Si el disco no la retiró, la copia y su saldo siguen frenados: es la misma venta, ya pagada.
        if (copiaRetirada) cobrosConTarjeta.forEach { terminalPaymentService?.adoptarCobro(it) }
        val esLaMismaVenta = identidadDeVentaDelCobro?.let { it == identidadOriginal }
            ?: (carritoGuardadoDelCobro == _cartState.value.carritoGuardadoId)
        if (!esLaMismaVenta) {
            return CobroAplicado(RamaCobro.PAGO_COMPLETO, false, aplicadoAlCarritoActual = false)
        }
        val restoDeLaDivision = personasQueFaltan?.let { RestoDeLaDivision(it, remainingBalanceCents) }
        _cartState.update { it.copy(carritoGuardadoId = null, restoDeLaDivision = restoDeLaDivision) }
        // 🔴 «Se cobra el precio que vio el cliente»: el carrito de ESTA venta queda con el precio de la orden, y su descuento de
        // cuenta como quedó en ella. ANTES de quitar lo pagado: la huella es de la venta completa, y lo que quede es un subconjunto.
        if (cambiosDePrecio.isNotEmpty()) {
            _cartState.update {
                it.copy(items = aplicarCambiosDePrecio(it.items, cambiosDePrecio), descuentoDeCuentaCongelado = descuentoDeCuentaCongelado)
            }
        }
        // D19 (ajuste r7): desde este abono el mínimo ya no se vuelve a medir. DESPUÉS de los precios corregidos y ANTES de quitar lo
        // pagado: se mide la venta completa con el precio que se cobró (Codex r8 #1: con el precio viejo, «Revisa el precio» dejaba dormido
        // un descuento que sí se cobró, y lo que faltaba se colapsaba en «Saldo pendiente»).
        _cartState.update { it.conMinimoYaMedido() }
        // 🔴 El premio ya se canjeó (o no) sobre la ORDEN entera al crearla. Lo que quede por cobrar
        // descuenta lo que el servidor CONFIRMÓ, nunca un estimado nuevo sobre los renglones que quedan
        // (hallazgo P1 de Codex, 27-sep): un monto fijo con lo confirmado, o nada si lo rechazó.
        if (premioConfirmadoCents != null) {
            _cartState.update { estado ->
                estado.copy(
                    pendingStampReward = estado.pendingStampReward
                        ?.takeIf { premioConfirmadoCents > 0 }
                        ?.copy(tipo = "FIXED_AMOUNT", valor = premioConfirmadoCents / 100.0),
                )
            }
        }
        val esPorProducto = splitType == "BYPRODUCT" && paidItemIds.isNotEmpty()
        val rama = when {
            esPorProducto -> {
                // Los renglones de un vale no se le quitan a una venta ya armada (hz:310453f8:D2): los saca el saldo de abajo.
                val deVales = _cartState.value.items.filter { it.areaTicketId != null && areaTicketRepository.session.current() != null }
                paidItemIds.filterNot { id -> deVales.any { it.id == id } }.forEach { removeItem(it) }
                // 🔴 El servidor dice que ya no se debe nada: lo que quede en el carrito ya es parte de esa
                // orden PAGADA (pasa con un premio mayor que la parte cobrada). Dejarlo permitía cobrarlo
                // otra vez en una orden nueva (hallazgo P1 de Codex, ronda 2). hz:427d8cf9:D3: y aunque ya no quede renglón, lo
                // demás de la venta (descuento, cupón, nota, marca de tarjeta) tampoco pasa a la siguiente.
                if (remainingBalanceCents <= 0) clearCart()
                if (comandaMandada) _cartState.update { it.copy(items = it.items.map { linea -> linea.copy(piezasEnCocina = linea.quantity, notaEnCocina = linea.itemNote) }) }
                // D7 (27-oct): el SERVIDOR confirmó un saldo que no es lo que valen los renglones que quedan (otra caja
                // abonó, la terminal quitó un descuento) o ya no queda renglón: el carrito enseña ESE saldo, en la misma
                // venta, para que se pueda cobrar. Sin confirmación (resta local) no se toca: es la de siempre.
                // D10 (Codex r1 #1): también con el saldo LOCAL: con la parte proporcional, saldo − parte ya es lo que falta, y
                // un descuento fijo de toda la cuenta se quedaría entero en los renglones que quedan.
                if (remainingBalanceCents > 0 && _cartState.value.totalCents != remainingBalanceCents) {
                    clearCart()
                    _cartState.update { it.copy(identidadDeVenta = identidadOriginal, creacionIncierta = creacionOriginal, vinoDeCarritoGuardado = vinoDeGuardado, intentoConTarjeta = conTarjeta, nacioEnEstaCaja = nacioAqui, llaveDeLaMaquina = llaveOriginal, selectedStaffId = vendedorOriginal, selectedStaffName = nombreDelVendedor, orderType = tipoOriginal) }
                    addCustomAmount(name = "Saldo pendiente", amountCents = remainingBalanceCents)
                }
                RamaCobro.RENGLONES_PAGADOS
            }
            remainingBalanceCents > 0 -> {
                // El cliente sobrevive: `clearCart()` no lo toca, a propósito.
                clearCart()
                _cartState.update { it.copy(identidadDeVenta = identidadOriginal, creacionIncierta = creacionOriginal, vinoDeCarritoGuardado = vinoDeGuardado, intentoConTarjeta = conTarjeta, nacioEnEstaCaja = nacioAqui, llaveDeLaMaquina = llaveOriginal, selectedStaffId = vendedorOriginal, selectedStaffName = nombreDelVendedor, orderType = tipoOriginal, restoDeLaDivision = restoDeLaDivision) }
                addCustomAmount(name = "Saldo pendiente", amountCents = remainingBalanceCents)
                RamaCobro.QUEDA_SALDO
            }
            else -> {
                clearCart()
                RamaCobro.PAGO_COMPLETO
            }
        }

        val ventaTerminada = remainingBalanceCents <= 0 && _cartState.value.isEmpty
        if (ventaTerminada) {
            if (_cartState.value.identidadDeVenta == identidadOriginal) {
                // Sólo si el vaciado de arriba se negó (`bloqueoDeEntrega`). hz:83064746:D5: la venta siguiente es otra también para la
                // tarjeta y la máquina. D6 (Codex r4 #6): y la vende quien entró; el vendedor conservado era de la venta que terminó.
                val (id, nombre) = vendedorDeLaSesion()
                _cartState.update { it.copy(identidadDeVenta = UUID.randomUUID().toString(), llaveDeLaMaquina = null, selectedStaffId = id, selectedStaffName = nombre, orderType = "DINE_IN") }
            }
            // 🔴 Arrastrar al cliente a la venta siguiente es PEOR que perderlo:
            // perderlo deja un dato faltante; arrastrarlo atribuye lealtad, CFDI e
            // historial a quien no compró.
            setSelectedCustomer(null)
            Log.d("🛒", "Venta cerrada ($rama) — se suelta el cliente")
        }
        CobroAplicado(rama = rama, ventaTerminada = ventaTerminada)
    }

    /**
     * Conserva el checkout normal para cualquier SKU/GTIN. Sólo los códigos del
     * namespace de vales se resuelven en servidor para evitar colisiones y dobles claims.
     */
    fun restoreAreaTicketSession() {
        viewModelScope.launch {
            // 🔴 Restaurar es BEST-EFFORT: corre solo al entrar a Cobrar y no
            // puede tumbar la app.
            //
            // `restore()` empieza por `venueId()`, que LANZA si no hay local
            // seleccionado — y eso pasa de verdad: con la sesión vencida el
            // refresh devuelve 401, el venue se limpia, y al abrir Cobrar la
            // excepción subía sin nadie que la atrapara. Crash al arranque en
            // vez de mandar al login. Reproducido en la D3 el 2026-08-10 con la
            // sesión expirada (AreaTicketException VENUE_REQUIRED).
            //
            // iOS ya lo hacía bien con `try?` (CheckoutView.swift): esto es el
            // espejo, con log para que el fallo no quede invisible.
            val venta = _cartState.value.identidadDeVenta
            runCatching { areaTicketRepository.restore(venta) }
                .onSuccess { checkout -> checkout?.let { proyectarOSoltar(it, venta) } }
                .onFailure { Log.w("🎟️", "No se pudo restaurar la sesión de vales: ${it.message}") }
        }
    }

    /**
     * 🔴 DINERO. Un cobro de vales se detuvo porque este carrito no traía los vales de la sesión del servidor
     * (`PaymentFlowViewModel.valesNoCoincidian`): el carrito toma los de la sesión, que el cobro acaba de releer. Sin red.
     * Con un abono en la orden no se proyecta (`replaceAreaTicketLines`), así que nunca regresa al carrito algo ya pagado.
     */
    fun traerValesDeLaSesion() {
        areaTicketRepository.session.current()?.let { replaceAreaTicketLines(it, _cartState.value.identidadDeVenta) }
    }

    /**
     * 🔴 DINERO (regla 8). Al restaurar: el apartado de ESTA venta (o sin dueño, tras reiniciar) se proyecta; uno sin abono que
     * era de otra venta quedó soltado y se suelta en el servidor en vez de reaparecer aquí. Con abono no se proyecta (D3): lo
     * ofrece el aviso «Cobrar saldo».
     */
    private suspend fun proyectarOSoltar(checkout: AreaTicketCheckout, venta: String) {
        if (checkout.tieneAbono()) return
        // J12 (vales-ciclo, Codex r1): una restauración que tardó compara contra la venta de CUANDO se pidió. Si el carrito ya es
        // otra venta, el apartado que trae puede ser el de esa venta nueva: ni se proyecta ni se suelta.
        if (_cartState.value.identidadDeVenta != venta) {
            // J13 (Codex r2): el que la restauración instaló SIN dueño (venía del disco) es de la venta de cuando se pidió; así la
            // regla 8 lo suelta al siguiente escaneo de la venta nueva, en vez de que ésta lo adopte con sus vales viejos.
            val sesion = areaTicketRepository.session
            if (sesion.ventaDuena == null && sesion.current()?.id == checkout.id) sesion.anotarVentaDuena(venta)
            return
        }
        val duena = areaTicketRepository.session.ventaDuena
        if (duena != null && duena != venta) {
            runCatching { areaTicketRepository.cancel(soloSi = checkout.id) }
                .onFailure {
                    Log.w("🎟️", "No se pudo soltar el apartado de una venta anterior: ${it.message}")
                    releerSiTieneAbono(it)
                }
            return
        }
        replaceAreaTicketLines(checkout, venta)
    }

    private val _latidoPedido = MutableStateFlow(0)
    /**
     * hz:4683c57c:D1: a un escaneo le contestaron «ya venció». La pantalla manda su latido ya, sin esperar al del minuto: o la revive y el siguiente
     * disparo entra, o los de antes salen con su aviso. 🔴 Lo manda ella, que lo cancela en cuanto no quedan vales: el escaneo no pregunta ni
     * reintenta por su cuenta (Codex r2 a r6: su respuesta atrasada caía en otra cuenta o en una ya vacía).
     */
    val latidoPedido: StateFlow<Int> = _latidoPedido.asStateFlow()

    /**
     * Renueva la sesión de cobro de vales para que no venza mientras el cajero
     * trabaja. Espejo de `maintainAreaTicketCheckout` en iOS.
     *
     * Lanza si falla: el llamador decide. Un bache de red no debe tumbar el cobro,
     * pero tampoco queremos tragarnos el error en silencio aquí.
     */
    suspend fun heartbeatAreaTicketSession() {
        val venta = _cartState.value.identidadDeVenta
        areaTicketRepository.preguntarComoQuedo()?.let { replaceAreaTicketLines(it, venta) }
    }

    /** @param lecturaUs la misma lectura de la pistola con el teclado de EE. UU. ([com.avoqado.pos.pos.data.CodigoLeido]); la cámara no la trae. */
    suspend fun resolveScannedBarcode(rawCode: String, lecturaUs: String? = null): ScannedBarcodeResult {
        if (com.avoqado.pos.giftcards.domain.LectorParaTarjetas.abierta.value) return ScannedBarcodeResult.Error("Termina la consulta de la tarjeta primero.")
        // Con el cobro abierto no se consulta nada: ni el servidor se entera de un vale que no se va a cobrar.
        if (cobroAbierto) return ScannedBarcodeResult.Error("Se abrió el cobro: vuelve a escanear al terminar.")
        consultasDeCodigo.update { it + 1 }
        try {
            val resultado = conLasDosLecturas(rawCode, lecturaUs)
            // hz:d5513640:D1: se dice por qué; «Producto no encontrado · Crear nuevo» haría un duplicado.
            val leido = (resultado as? ScannedBarcodeResult.ProductFound)?.product ?: (resultado as? ScannedBarcodeResult.WeightedProductFound)?.product
            if (leido?.categoriaEncendida == false) return ScannedBarcodeResult.Error(avisoDeCategoriaDesactivada(leido))
            // D56: la tarjeta pegada al FINAL de lo que ya había en el campo manual de «Escanear» (WINDOWS: la pistola teclea en
            // el campo) nunca ofrece «Crear nuevo». No se lee: se pide volver a escanearla (leerla abría la respuesta tardía que se
            // liga a otra venta y los choques con el catálogo, Codex D56 r2–r3). Al último: lo que el catálogo reconoce gana.
            val pegada = resultado is ScannedBarcodeResult.Unknown &&
                com.avoqado.pos.loyalty.data.tarjetaDeClienteEn(rawCode) != null &&
                products.value.coincidenciasDeLaLectura(rawCode).isEmpty()
            return if (pegada) ScannedBarcodeResult.TarjetaDeClienteSinLeer(com.avoqado.pos.loyalty.data.TarjetaSinLeer.FALLO) else resultado
        } finally {
            consultasDeCodigo.update { it - 1 }
        }
    }

    private suspend fun conLasDosLecturas(rawCode: String, lecturaUs: String?): ScannedBarcodeResult {
        // D14 (rediseño tras Codex r6): primero la lectura del aparato, EXACTAMENTE como antes (vales, báscula, tarjetas,
        // productos). La de EE. UU. sólo entra después y sólo para productos del catálogo.
        val resultado = resolverCodigo(rawCode)
        if (lecturaUs == null) return resultado
        // Las teclas de «AB-123» con la pistola en inglés y de «AB'123» con la pistola en español son LAS MISMAS: si cada
        // lectura es un producto distinto, no se adivina (como el PLU de báscula repetido).
        val enIngles = products.value.coincidenciasDeLaLectura(lecturaUs)
        val doble = ScannedBarcodeResult.CodigoDoble(avisoDeCodigoDoble(rawCode.trim(), lecturaUs.trim()))
        return when (resultado) {
            is ScannedBarcodeResult.ProductFound -> if (enIngles.any { it.id != resultado.product.id }) doble else resultado
            // Codex r7 #1: la tarjeta de regalo NO se adivina con la segunda lectura (un SKU de proveedor podía abrir la hoja
            // de saldo): con el teclado en español se lee en la hoja de tarjetas, que tiene su propio lector, como hoy.
            is ScannedBarcodeResult.Unknown -> when {
                // Codex r8 #2: la del aparato no encontró nada porque empataron dos productos (sin mayúsculas): se avisa
                // «Producto no encontrado» como en develop, no se elige uno de la otra lectura.
                products.value.coincidenciasDeLaLectura(rawCode).isNotEmpty() -> resultado
                enIngles.size > 1 -> doble
                enIngles.size == 1 -> ScannedBarcodeResult.ProductFound(enIngles.single())
                else -> resultado
            }
            else -> resultado
        }
    }

    private suspend fun leerTarjetaDeCliente(tarjeta: String): ScannedBarcodeResult {
        // D8: la MISMA tarjeta escaneada otra vez mientras se lee no vuelve a preguntar; la primera lectura la aplica. Sólo si la venta y
        // su cliente no cambiaron (Codex r1 #2 y r2 #4: con «Vaciar» a media lectura, la segunda es de otra venta y sí tiene que leerse).
        val lectura = TarjetaEnLectura(tarjeta, _selectedCustomer.value?.id, _cartState.value.identidadDeVenta)
        if (lectura in _tarjetasEnLectura.getAndUpdate { it + lectura }) return ScannedBarcodeResult.YaSeEstaLeyendo
        try {
            return when (val leida = walletScanRepository.escanear(tarjeta)) {
                is com.avoqado.pos.loyalty.data.LecturaDeTarjeta.Leida -> ScannedBarcodeResult.CustomerCardFound(leida.tarjeta)
                is com.avoqado.pos.loyalty.data.LecturaDeTarjeta.SinLeer -> ScannedBarcodeResult.TarjetaDeClienteSinLeer(leida.motivo)
            }
        } finally {
            _tarjetasEnLectura.update { it - lectura }
        }
    }

    private suspend fun resolverCodigo(rawCode: String): ScannedBarcodeResult {
        val code = rawCode.trim()
        val localProduct = products.value.firstOrNull {
            it.sku == code || it.barcode == code || it.gtin == code
        }
        if (!com.avoqado.pos.pos.data.isAreaTicketCode(code)) {
            localProduct?.let { return ScannedBarcodeResult.ProductFound(it) }

            if (code.length == 13 && code.all(Char::isDigit)) {
                val barcodeSettings = runCatching { areaTicketRepository.settings().variableWeightBarcode }.getOrNull()
                if (barcodeSettings?.enabled == true && barcodeSettings.entitled) {
                    val decoded = com.avoqado.pos.pos.data.decodeVariableWeightBarcode(code, barcodeSettings.prefix)
                    if (decoded != null) {
                        val exactMatches = products.value.filter { product ->
                            product.sku == decoded.plu || product.barcode == decoded.plu || product.gtin == decoded.plu
                        }
                        val matches = if (exactMatches.isNotEmpty()) {
                            exactMatches
                        } else {
                            val normalizedPlu = decoded.plu.trimStart('0').ifEmpty { "0" }
                            products.value.filter { product ->
                                listOfNotNull(product.sku, product.barcode, product.gtin).any { candidate ->
                                    candidate.all(Char::isDigit) && candidate.trimStart('0').ifEmpty { "0" } == normalizedPlu
                                }
                            }
                        }
                        if (matches.size > 1) {
                            return ScannedBarcodeResult.Error("El PLU ${decoded.plu} coincide con más de un producto. Corrige el catálogo.")
                        }
                        val weightedProduct = matches.singleOrNull()
                            ?: return ScannedBarcodeResult.Error("El PLU ${decoded.plu} de la báscula no existe en el catálogo.")
                        if (!weightedProduct.soldByWeight) {
                            return ScannedBarcodeResult.Error("El producto ${weightedProduct.name} no está configurado para venta por peso.")
                        }
                        return ScannedBarcodeResult.WeightedProductFound(weightedProduct, decoded.weightKg)
                    }
                }
            }
            // 🔴 Último intento antes de rendirse: puede ser la tarjeta digital de un
            // cliente. Se filtra por FORMA primero (`pareceTarjetaDeCliente`) para no
            // hacer un viaje al servidor por cada producto mal dado de alta — en una
            // caja con fila esa latencia se nota.
            com.avoqado.pos.giftcards.domain.ReconocedorDeTarjeta.reconocer(code)?.let { return ScannedBarcodeResult.GiftCardFound(it) }
            // D53: con forma de tarjeta, nunca «Producto no encontrado · Crear nuevo» (`parecidoACodigo` ya no la empata).
            if (com.avoqado.pos.loyalty.data.pareceTarjetaDeCliente(code)) return leerTarjetaDeCliente(code)

            products.value.parecidoACodigo(code)?.let { return ScannedBarcodeResult.ProductFound(it) }
            return ScannedBarcodeResult.Unknown(code)
        }

        return runCatching {
            // J5 (vales-ciclo r0): la venta y el negocio de ESTE escaneo, antes del primer viaje. Si el cajero vacía y empieza
            // otra venta (o cambia de negocio) mientras se consulta, el vale leído para A nunca cae en B.
            val venta = _cartState.value.identidadDeVenta
            val negocio = secureStorage.venueId
            fun sigueLaVenta() = _cartState.value.identidadDeVenta == venta && secureStorage.venueId == negocio
            // También el de otra cuenta («Falta $20 de $100»), que tapa esta venta (hz:f61f7158:D1).
            fun hayCobro() = cobroAbierto || com.avoqado.pos.payment.domain.PaymentOverlayState.isPaying.value
            val resolved = areaTicketRepository.resolveCheckoutScan(code)
            when (resolved.type) {
                "PRODUCT" -> localProduct?.let(ScannedBarcodeResult::ProductFound)
                    ?: ScannedBarcodeResult.Unknown(code)
                "AREA_TICKET" -> {
                    val settings = areaTicketRepository.settings()
                    val hasNormalItems = _cartState.value.items.any { !it.locked }
                    if (!sigueLaVenta()) {
                        ScannedBarcodeResult.Error(VALES_VENTA_CAMBIO_AL_LEER)
                    } else if (pagarDespuesTomoLaFoto) {
                        // 🔴 D10: con «Pagar después» en camino la venta sale conservando lo que entró; este vale pasaba a la
                        // venta siguiente con su apartado a nombre de la anterior. Sólo el vale: lo que el SERVIDOR dice que es
                        // un producto (aunque su código parezca de vale) sí entra. Igual en iOS.
                        ScannedBarcodeResult.Error(PAGAR_DESPUES_EN_CURSO)
                    } else if (_pendingSplitOrder.value != null) {
                        // 🔴 D4 (20-oct). Con una venta cobrada a medias, el vale armaba una orden NUEVA con lo que faltaba y la
                        // venta de antes se quedaba con su saldo abierto para siempre. Primero se termina esa venta.
                        ScannedBarcodeResult.Error(VALE_CON_VENTA_A_MEDIAS)
                    } else if (!settings.areaTickets.allowMixedCart && hasNormalItems) {
                        ScannedBarcodeResult.Error("Esta sucursal cobra los vales en un carrito separado.")
                    } else if (hayCobro()) {
                        ScannedBarcodeResult.Error("Se abrió el cobro: vuelve a escanear el vale al terminar.")
                    } else if (!soltarApartadoDeOtraVenta(venta)) {
                        ScannedBarcodeResult.Error(VALES_SOLTAR_ANTERIOR)
                    } else if (!sigueLaVenta()) {
                        // Soltar el apartado anterior pudo esperar a la red.
                        ScannedBarcodeResult.Error(VALES_VENTA_CAMBIO_AL_LEER)
                    } else if (hayCobro()) {
                        ScannedBarcodeResult.Error("Se abrió el cobro: vuelve a escanear el vale al terminar.")
                    } else {
                        // Pedir el vale CAMBIA el servidor: una vez pedido se termina aunque la pantalla se vaya (cambiar
                        // de pestaña, girar la tablet). Si no, el servidor quedaba con el vale y el carrito sin él, y el
                        // cobro podía congelar un importe menor (Codex r5). Mientras, el contador sigue y el cobro espera.
                        // Si la pantalla se fue ANTES de pedirlo, no se pide: un paso anterior pudo tragarse la cancelación
                        // (guardar la configuración en disco) y `NonCancellable` la ignoraría (Codex r6).
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        val checkout = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            areaTicketRepository.addTicket(code).also { abierto ->
                                // Regla 8: el apartado es de la venta que escaneó, aunque el carrito haya cambiado mientras;
                                // así nunca aparece en otra venta (queda soltado y se suelta).
                                if (areaTicketRepository.session.current()?.id == abierto.id) {
                                    areaTicketRepository.session.anotarVentaDuena(venta)
                                }
                            }
                        }
                        if (cobroAbierto) return@runCatching ScannedBarcodeResult.Error("Se abrió el cobro: vuelve a escanear el vale al terminar.")
                        if (!sigueLaVenta()) {
                            // El apartado quedó a nombre de A (regla 8): se suelta ya, por el mismo camino que al restaurar,
                            // en vez de esperar al siguiente escaneo. Otro negocio: su sesión ya se olvidó al cambiar.
                            if (secureStorage.venueId == negocio && areaTicketRepository.session.ventaDuena == venta) {
                                proyectarOSoltar(checkout, _cartState.value.identidadDeVenta)
                            }
                            return@runCatching ScannedBarcodeResult.Error(VALES_VENTA_CAMBIO_AL_LEER)
                        }
                        if (!replaceAreaTicketLines(checkout, venta)) {
                            return@runCatching ScannedBarcodeResult.Error("La venta cambió mientras se pedía el vale: vuelve a escanearlo.")
                        }
                        ScannedBarcodeResult.AreaTicketsAdded(checkout.tickets.size)
                    }
                }
                "PAID_AREA_TICKET" -> ScannedBarcodeResult.Error("Ese vale ya está pagado; úsalo en la pantalla de entrega.")
                "AMBIGUOUS" -> ScannedBarcodeResult.Error("El código coincide con un producto y un vale. Revisa la configuración.")
                else -> ScannedBarcodeResult.Error("Vale no encontrado en esta sucursal.")
            }
        }.getOrElse { error ->
            // Una cancelación (la pantalla se fue) no es un «Error» del vale: se deja pasar para que nada siga después.
            if (error is kotlinx.coroutines.CancellationException) throw error
            if ((error as? com.avoqado.pos.areatickets.data.AreaTicketException)?.code == com.avoqado.pos.areatickets.data.SESION_VENCIDA) {
                _latidoPedido.update { it + 1 }
            }
            ScannedBarcodeResult.Error(error.message ?: "No se pudo consultar el vale. Revisa la conexión.")
        }
    }

    /**
     * Regla 8 al escanear: un apartado sin abono que era de OTRA venta (el cajero la vació o la cobró y no se pudo soltar)
     * se suelta antes de abrir uno nuevo; si no se puede, no se escanea (el vale nuevo se le colgaría a esa venta).
     */
    private suspend fun soltarApartadoDeOtraVenta(venta: String): Boolean {
        val sesion = areaTicketRepository.session
        val previo = sesion.current()
        val duena = sesion.ventaDuena
        if (previo != null && duena != null && duena != venta && !previo.tieneAbono()) {
            runCatching { areaTicketRepository.cancel(soloSi = previo.id) }
                .onFailure { releerSiTieneAbono(it) }
            // Sigue ahí sin soltar: no se escanea. Si resultó tener abono, el escaneo lo dice (cobra su saldo primero).
            if (sesion.current()?.let { it.id == previo.id && !it.tieneAbono() } == true) return false
        }
        // F2 (vales-ciclo, Codex r3): soltar pudo esperar a la red. Si la venta ya cambió, no se preparan dueño ni llaves para la que
        // se fue (pisaría la creación de la venta nueva): el llamador ve el cambio y lo dice.
        if (_cartState.value.identidadDeVenta != venta) return true
        // El dueño se anota ANTES de pedir: si la respuesta se pierde, el apartado ya sabe de qué venta es (Codex r7 #3).
        sesion.prepararCreacionPara(venta)
        return true
    }

    /**
     * Soltar devolvió 409 porque la venta ya tiene un abono que esta copia no sabía (su relectura tras cobrar falló): se relee
     * para que el aviso «Cobrar saldo» la muestre (Codex r7 #1).
     */
    private suspend fun releerSiTieneAbono(error: Throwable) {
        if ((error as? com.avoqado.pos.areatickets.data.AreaTicketException)?.code == "CHECKOUT_HAS_PAYMENT") {
            runCatching { areaTicketRepository.refresh() }
        }
    }

    /**
     * 🔴 DINERO (regla 8, Codex r6 #5). Sólo se proyecta a la venta [venta] que pidió la respuesta, si el carrito sigue en
     * ella y el apartado es suyo (sin dueño, tras reiniciar, lo adopta). La respuesta atrasada de una venta que ya se fue no
     * mete sus vales en la siguiente.
     *
     * [soltarSiQuedaVacia] (hz:15ec4b14:D11): el apartado puede volver abierto y ya sin vales, y se suelta en ese momento: la CAJERA puede
     * agregar lo del siguiente cliente aunque falten vales por quitar. Sólo la relectura de un vale que ya no estaba pasa false:
     * [cambiarVales] la suelta enseguida, sin esperar nada, después de decirlo.
     */
    private fun replaceAreaTicketLines(checkout: AreaTicketCheckout, venta: String, soltarSiQuedaVacia: Boolean = true): Boolean {
        // 🔴 D10 (Codex r1 #1): tampoco por la restauración al entrar a Cobrar. Mientras «Pagar después» manda esta venta, sus
        // vales se quedan apartados (sin dueño nuevo) y siguen la regla 8 cuando termine.
        if (pagarDespuesTomoLaFoto) return false
        val sesion = areaTicketRepository.session
        if (_cartState.value.identidadDeVenta != venta || sesion.current()?.id != checkout.id) return false
        val duena = sesion.ventaDuena ?: venta.also(sesion::anotarVentaDuena)
        if (duena != venta) return false
        // 🔴 DINERO. Una sesión con abonos ya no se proyecta al carrito. Tras el primer abono el carrito quedó en «Saldo
        // pendiente» (`aplicarCobroConfirmado`), y la sesión sigue viva porque el servidor no deja cancelar una venta con
        // abono (409). Restaurarla al volver a la pantalla metía todos los vales encima del saldo y el total se inflaba
        // (D3, Codex r7). La copia del aparato puede no saber del abono si su relectura falló: por eso también cuenta que el
        // carrito continúe ESA orden y que el carrito ya la haya anotado (`marcarConAbono`). iOS no lo necesita: conserva
        // los vales y cobra el saldo del servidor.
        // D4 (20-oct): tampoco sobre una venta cobrada a medias de OTRA orden. Un vale apartado antes (o escaneado con su
        // respuesta perdida) se proyectaba al volver a la pantalla encima del saldo pendiente y mezclaba las dos ventas. Se
        // queda apartado y aparece al terminar esa venta.
        val conAbonos = checkout.status == "PARTIALLY_PAID" || (checkout.order?.paidAmount?.moneyToCents() ?: 0) > 0
        if (conAbonos || _pendingSplitOrder.value != null) return false
        val ticketRows = checkout.tickets.flatMap { ticket -> ticket.lines.map { line -> renglonDelVale(ticket, line) } }
        _cartState.update { state ->
            state.copy(
                items = state.items.filterNot { it.locked } + ticketRows,
                orderDiscount = null,
                descuentoDeCuentaCongelado = null,
                orderTaxPercent = null,
            )
        }
        if (soltarSiQuedaVacia) soltarVentaYaCobrada()
        // D2: si ya no queda vale, el descuento del cliente vuelve a ponerse solo (con vales no se pone).
        ponerDescuentoDelClienteSiToca()
        return true
    }

    // MARK: - Referral capture (Plan 5B)

    /** Constant tag for the order discount when it came from a referral. Su hermana: [DESCUENTO_DEL_CLIENTE_SOURCE] (D2). */

    /**
     * El cajero eligió (o quitó) al cliente de esta venta. Es el ÚNICO camino
     * para moverlo: [selectedCustomer] es la copia buena, no un espejo de la
     * pantalla.
     *
     * Cambiar de cliente —o quitarlo— invalida la validación de referido en
     * caché: la regla EXISTING_CUSTOMER es por cliente, así que un `Valid` viejo
     * estaría mintiendo sobre otra persona.
     *
     * [customerName] es opcional para el camino que sólo conoce el id (un
     * carrito guardado, que persiste `attachedCustomerId` y nada más). Sin
     * nombre se cae a "Cliente" —el mismo texto de reserva que ya usa
     * `Customer.fullName`— porque un cliente atado NO puede pintarse como
     * "Agregar cliente": diría que no hay nadie cuando la venta sí lo lleva.
     */
    /**
     * Marca (o quita) el premio que se aplicará al cobrar.
     *
     * El carrito resta un ESTIMADO desde ya (como Square y Toast: el premio se ve en la cuenta
     * antes de cobrar), pero el premio NO se canjea aquí: la orden todavía no existe. El
     * servidor lo canjea al crearla y el cobro usa el monto que él confirma.
     */
    fun setPendingStampReward(premio: com.avoqado.pos.loyalty.data.PremioPorAplicar?): Boolean {
        if (cobroLoImpide()) return false
        // 🔴 Con una venta a medio cobrar, la orden YA decidió su premio: la parte siguiente cobra contra
        // ella sin volver a crearla, así que un premio nuevo (o quitarlo) cambiaría lo cobrado sin
        // canjearse (hallazgo P1 de Codex, ronda 2).
        if (!puedeCambiarPremio()) return false
        val nuevo = premio?.takeIf { p -> p.id.isNotBlank() }
        if (nuevo != null && cuponConPremioLoImpide(_cartState.value.orderDiscount, nuevo)) return false
        // D2: el premio y el descuento del cliente nunca suman: el premio que llega después lo quita.
        if (nuevo != null) quitarElDelClientePorOtro()
        _cartState.update { it.copy(pendingStampReward = nuevo) }
        if (nuevo == null) ponerDescuentoDelClienteSiToca()
        // Rumbo A (A3a): «Aplicar» un combo lo cotiza ya; quitarlo («Quitar premio», «Cobrar sin el premio») suelta la que iba.
        if (nuevo == null) soltarCotizacion() else cotizarCombo()
        return true
    }

    /** hz:797e1cc9:D2: la tarjeta de la clienta elegida por nombre, leída ahora, para abrir el mismo aviso que el escaneo. */
    suspend fun leerTarjetaDe(customerId: String): com.avoqado.pos.loyalty.data.LecturaDeTarjeta = walletScanRepository.leerPorCliente(customerId)

    /** false mientras la venta se cobra por partes contra una orden que ya existe. */
    fun puedeCambiarPremio(): Boolean = _pendingSplitOrder.value == null

    // MARK: - Rumbo A (hz:ca384958:D3): la cotización del premio combo, «Usar sin …» y «Agregar …»

    private var cotizacion: kotlinx.coroutines.Job? = null
    private val _cotizandoHuella = MutableStateFlow<String?>(null)
    /** La huella de la venta que se está cotizando: el renglón dice «Calculando el premio…» si es la de AHORA. */
    val cotizandoHuella: StateFlow<String?> = _cotizandoHuella.asStateFlow()

    /**
     * A3/A4: pide al SERVIDOR la cotización del combo de la venta de AHORA. Un solo vuelo: la misma venta no pide dos veces (doble toque)
     * y una nueva cancela la anterior. La respuesta se escribe sólo si siguen la sesión, la sucursal, la venta y sus entradas, y el cobro
     * no se abrió. Plazo: 8 s.
     */
    fun cotizarCombo() {
        if (cobroAbierto) return
        val s = _cartState.value
        val premio = s.pendingStampReward ?: return
        val huella = s.huellaDeLaCotizacion ?: return
        if (!s.comboQueAplica || com.avoqado.pos.loyalty.data.comboNoSeCotiza(s) != null || _cotizandoHuella.value == huella) return
        val venue = secureStorage.venueId ?: return
        val sello = secureStorage.selloYAccess().first
        val cuerpo = com.avoqado.pos.loyalty.data.cuerpoDeLaCotizacion(
            s, s.selectedStaffId.ifBlank { secureStorage.userId.orEmpty() }, _selectedCustomer.value?.id,
        )
        cotizacion?.cancel()
        _cotizandoHuella.value = huella
        cotizacion = viewModelScope.launch {
            val r = kotlinx.coroutines.withTimeoutOrNull(8_000) { orderRepository.cotizarCombo(venue, cuerpo) }
                ?: com.avoqado.pos.loyalty.data.ResultadoDeCotizacion.SinRespuesta(sinRed = false)
            _cotizandoHuella.compareAndSet(huella, null)
            if (cobroAbierto || venue != secureStorage.venueId || sello != secureStorage.selloYAccess().first) return@launch
            val ahora = _cartState.value
            if (ahora.identidadDeVenta != s.identidadDeVenta || ahora.pendingStampReward?.id != premio.id || ahora.huellaDeLaCotizacion != huella) {
                return@launch
            }
            val nueva = com.avoqado.pos.loyalty.data.CotizacionDelCombo(huella, s.identidadDeVenta, premio.id, System.nanoTime())
            when (r) {
                // Codex rumbo A r1 #8: con precios que la caja no tenía, su total no es el de este carrito: no se guarda, como el 409.
                is com.avoqado.pos.loyalty.data.ResultadoDeCotizacion.Lista -> if (r.respuesta.priceChanges.isEmpty()) {
                    escribirCotizacion(ahora, nueva.copy(respuesta = r.respuesta))
                } else {
                    corregirPreciosDelCombo(ahora, r.respuesta.priceChanges)
                }
                is com.avoqado.pos.loyalty.data.ResultadoDeCotizacion.SinRespuesta -> escribirCotizacion(ahora, nueva.copy(
                    fallo = if (r.sinRed) com.avoqado.pos.payment.data.model.MENSAJE_PREMIO_SIN_RED else com.avoqado.pos.loyalty.data.COMBO_SIN_CALCULAR,
                ))
                is com.avoqado.pos.loyalty.data.ResultadoDeCotizacion.Rechazo -> if (r.cambiosDePrecio.isEmpty()) {
                    escribirCotizacion(ahora, nueva.copy(fallo = r.mensaje))
                } else {
                    corregirPreciosDelCombo(ahora, r.cambiosDePrecio)
                }
            }
        }
    }

    /** El patrón del 409 de precio en el carrito (precios sin congelar, catálogo nuevo, aviso), sin guardar cotización; «Cobrar» vuelve a cotizar. */
    private fun corregirPreciosDelCombo(leido: CartState, cambios: List<com.avoqado.pos.pos.data.model.CambioDePrecio>) {
        _cartState.update { if (it === leido) it.conPreciosDelServidor(cambios, congelar = false) else it }
        refreshProducts()
        _avisoDelPremio.value = com.avoqado.pos.pos.data.model.avisoDeCambioDePrecio(cambios)
    }

    /** La escribe sólo sobre el carrito que se leyó (ninguna escritura se coló entre leerlo y escribirla). */
    private fun escribirCotizacion(leido: CartState, cotizacion: com.avoqado.pos.loyalty.data.CotizacionDelCombo) {
        _cartState.update { if (it === leido) it.copy(cotizacionDelCombo = cotizacion) else it }
    }

    private fun soltarCotizacion() {
        cotizacion?.cancel()
        _cotizandoHuella.value = null
    }

    /** «Reintentar»: vuelve a pedirla aunque nada haya cambiado. */
    fun reintentarCotizacion() = cotizarCombo()

    /**
     * 🔴 DINERO. A3b: «Cobrar» con un combo sin su importe del SERVIDOR no abre el cobro. Sin cotización vigente la pide (una sola, aunque
     * toquen dos veces) y la cajera vuelve a tocar con el total nuevo; con una que no contestó o faltan partes, el renglón dice qué hacer.
     * true = no abrir.
     */
    fun comboDetieneElCobro(): Boolean {
        val s = _cartState.value
        if (!s.comboSinCotizar) return false
        com.avoqado.pos.loyalty.data.comboNoSeCotiza(s)?.let { _avisoDelPremio.value = it }
        if (s.cotizacionVigente == null) cotizarCombo()
        return true
    }

    /** La ventana de «Usar sin …» con la cotización vigente, o null si el SERVIDOR no lo ofrece. Los candados de [setPendingStampReward]. */
    fun prepararUsarSin(): ConfirmacionSinPartes? {
        if (cobroLoImpide() || !puedeCambiarPremio()) return null
        val s = _cartState.value
        val etiqueta = s.usarSinEtiqueta ?: return null
        val c = s.cotizacionVigente ?: return null
        val sin = c.respuesta?.usarSin ?: return null
        val sinNombres = etiqueta.removePrefix("Usar sin ")
        val regala = com.avoqado.pos.loyalty.data.unirNombres(sin.regala.map { it.producto.ifBlank { it.nombreDeLaParte } })
        return ConfirmacionSinPartes(
            cotizacion = c,
            pregunta = "¿El cliente quiere usar su premio sin $sinNombres?",
            detalle = "Se regala $regala (${formatCents(sin.desglose.rewardCents)}) y el premio se gasta.",
            boton = etiqueta,
        )
    }

    /** A3c: «Usar sin …» confirmado: toma el `usarSin` de la cotización vigente, sin otra petición, sólo si sigue siendo la que enseñó la ventana. */
    fun usarSinLoQueFalta(confirmacion: ConfirmacionSinPartes): Boolean {
        if (cobroLoImpide() || !puedeCambiarPremio()) return false
        if (_cartState.value.cotizacionVigente != confirmacion.cotizacion || confirmacion.cotizacion.usarSinAceptado) return false
        _cartState.update {
            if (it.cotizacionDelCombo != confirmacion.cotizacion) it
            else it.copy(cotizacionDelCombo = confirmacion.cotizacion.copy(usarSinAceptado = true))
        }
        return true
    }

    /**
     * «Agregar {producto}»: el producto del catálogo de esta parte, con la misma disponibilidad que la cuadrícula ([menu] = las
     * categorías del menú del aparato, null = todas). Nunca uno por peso (la báscula no cabe en un toque del carrito).
     */
    fun productoParaAgregar(parte: com.avoqado.pos.loyalty.data.ParteDelPremio, menu: Set<String>?): Product? {
        if (parte.tipo != "PRODUCTO") return null
        val producto = products.value.firstOrNull { it.id == parte.productId } ?: return null
        if (producto.soldByWeight || producto.active == false || !producto.categoriaEncendida) return null
        val categoria = producto.categoryId ?: producto.category?.id // fix round 1 #10: como la cuadrícula
        if (menu != null && (categoria == null || categoria !in menu)) return null
        return producto
    }

    /**
     * D2: la lista de clientes pasa el cliente que recibió, con su descuento (spec r4 #1: nunca se vuelve a buscar en memoria). Es la
     * lectura más nueva del cliente: su descuento —o su `null`— manda aunque sea el mismo cliente (C10, Codex r5 #2). Su grupo, igual.
     */
    fun setSelectedCustomer(customer: com.avoqado.pos.customers.data.model.Customer) =
        elegirCliente(customer.id, customer.fullName, customer.descuentoDelCliente, customer.customerGroup?.id, traeSuDescuento = true)

    /**
     * hz:9520ac8a:D4 · B: la tarjeta escaneada con su ficha leída: como desde «Clientes», su descuento (o su `null`) manda aunque sea el
     * mismo cliente (C10). Su grupo puede no venir: entonces la MISMA clienta conserva el que ya se sabía (hz:2eb4740a:D14).
     */
    fun setSelectedCustomerConSuFicha(
        customerId: String,
        customerName: String?,
        ficha: com.avoqado.pos.loyalty.data.FichaDelEscaneo,
    ) {
        val traeSuGrupo = ficha.customerGroup != com.avoqado.pos.loyalty.data.FichaDelEscaneo.SIN_LEER
        elegirCliente(
            customerId, customerName, ficha.descuentoDelCliente, ficha.customerGroup?.id.takeIf { traeSuGrupo },
            traeSuDescuento = true, traeSuGrupo = traeSuGrupo,
        )
    }

    /**
     * hz:9520ac8a:D4 · B (Codex B r3 #4): la tarjeta se leyó pero su ficha no (la consulta falló o tardó): la clienta queda ligada sin su
     * descuento, y la cajera lo sabe.
     */
    fun avisarFichaSinLeer(nombre: String?) {
        // Sin «ver clientes» el SERVIDOR no manda la ficha a propósito (B r3 #3): no es que fallara, no se avisa.
        if (!com.avoqado.pos.core.domain.RoleManager(secureStorage).hasVenuePermission(PERMISO_VER_CLIENTES)) return
        // Codex B r5 #3: con una venta a medias (su orden ya decidió el descuento) o cobrando una mesa, elegirla otra vez no cambia
        // nada: el aviso mandaría a hacer pasos que no sirven.
        if (hayVentaAMedias() || cobrandoUnaMesa()) return
        _avisoDeDescuento.value = textoFichaSinLeer(nombre)
    }

    /** Tarjeta escaneada sin su ficha, quitar al cliente: sin descuento o sin grupo, el MISMO cliente conserva los que ya se sabían. */
    fun setSelectedCustomer(
        customerId: String?,
        customerName: String? = null,
        descuentoDelCliente: com.avoqado.pos.customers.data.model.DescuentoDelCliente? = null,
        grupoId: String? = null,
    ) = elegirCliente(customerId, customerName, descuentoDelCliente, grupoId, traeSuDescuento = false)

    /**
     * hz:9520ac8a:D4 · B (Codex B r4 #1): sube con CADA elección de cliente (aunque repita los mismos datos). Una tarjeta que se leyó antes
     * de la última elección ya es vieja: no se aplica nada de ella.
     */
    @Volatile var revisionDeCliente: Long = 0L
        private set

    private fun elegirCliente(
        customerId: String?,
        customerName: String?,
        descuentoDelCliente: com.avoqado.pos.customers.data.model.DescuentoDelCliente?,
        grupoId: String?,
        traeSuDescuento: Boolean,
        traeSuGrupo: Boolean = traeSuDescuento,
    ) {
        if (cobroLoImpide()) return
        revisionDeCliente++
        clientaDeLaClase = null
        val anterior = _selectedCustomer.value
        val previous = anterior?.id
        val id = customerId?.trim()?.takeIf { it.isNotEmpty() }
        // D2: la tarjeta escaneada del MISMO cliente no trae su descuento; se conserva el que ya se sabía.
        val descuento = if (traeSuDescuento) descuentoDelCliente else descuentoDelCliente ?: anterior?.descuentoDelCliente?.takeIf { previous == id }
        val grupo = if (traeSuGrupo) grupoId else grupoId ?: anterior?.grupoId?.takeIf { previous == id }
        val nuevo = id?.let { SelectedCustomer(it, customerName?.trim()?.takeIf { n -> n.isNotEmpty() } ?: "Cliente", descuento, grupo) }
        if (_selectedCustomer.value == nuevo) return
        _selectedCustomer.value = nuevo
        if (previous != id) {
            _eventosDelAviso.update { it.copy(sinRedAlPedir = false) }
            // hz:427d8cf9:D1: con una parte cobrada, la orden ya lleva el descuento y el premio de quien era: se quedan.
            val yaDecidido = precioYaDecidido()
            // D2: el descuento del cliente (y su PIN) es de ESE cliente: con otro, o sin cliente, se va sólo lo marcado.
            _cartState.update { e ->
                e.copy(
                    orderDiscount = e.orderDiscount.takeUnless { e.descuentoEsDelCliente && !yaDecidido },
                    descuentoDeCuentaCongelado = e.descuentoDeCuentaCongelado.takeUnless { e.descuentoEsDelCliente && !yaDecidido },
                    autorizacionDelDescuento = e.autorizacionDelDescuento?.takeIf { it.customerId == id || yaDecidido },
                    // D21 r1 #1: el PIN del descuento de cuenta se dio viendo a ESE cliente; cambiarlo o quitarlo lo pide otra vez.
                    // Ponerle cliente a una venta sin cliente lo conserva (límite declarado A5 de la promesa).
                    autorizacionDeCuenta = e.autorizacionDeCuenta.takeIf { previous == null || yaDecidido },
                    generacionDelPinDeCuenta = e.generacionDelPinDeCuenta + if (previous != null) 1 else 0,
                )
            }
            // 🔴 El premio es de UN cliente: con otro, el servidor no lo aplica y el carrito ya
            // habría bajado el total por un descuento que no existe.
            if (_cartState.value.pendingStampReward != null && !yaDecidido) {
                _cartState.update { it.copy(pendingStampReward = null) }
            }
            if (previous != null) {
                // Customer changed (incl. switch-to-null). Any cached referral
                // state is for the previous customer, drop it.
                soltarReferido()
            }
        } else if (anterior?.descuentoDelCliente != descuento && !hayVentaAMedias() && !cobrandoUnaMesa()) {
            // D2 (C10, Codex r5 #2): el MISMO cliente volvió con otro descuento (el panel lo cambió o se lo quitó). Lo marcado con los
            // datos viejos se va y abajo se vuelve a poner con los nuevos (un «Quitar» de esta venta se respeta). El PIN de OTRO
            // descuento se va; si sólo cambió el monto, el tope del PIN decide.
            _cartState.update { e ->
                val marcado = e.orderDiscount?.takeIf { e.descuentoEsDelCliente }
                val viejo = marcado != null && (
                    descuento == null || marcado.id != descuento.discountId || marcado.type != descuento.type ||
                        marcado.value != descuento.value || marcado.maxDiscountAmount != descuento.maxDiscountAmount
                    )
                e.copy(
                    orderDiscount = e.orderDiscount.takeUnless { viejo },
                    descuentoDeCuentaCongelado = e.descuentoDeCuentaCongelado.takeUnless { viejo },
                    autorizacionDelDescuento = e.autorizacionDelDescuento?.takeIf { it.discountId == descuento?.discountId },
                )
            }
        }
        // 🔴 DINERO. hz:2eb4740a:D14: sólo si cambió el GRUPO: otra persona del mismo no toca nada, ni un descuento quitado a mano. Con una
        // parte cobrada la orden ya lleva sus precios.
        if (anterior?.grupoId != nuevo?.grupoId && !precioYaDecidido() && !cobrandoUnaMesa()) {
            ponAutomaticos?.let { pon -> _cartState.update { e -> e.copy(items = e.items.map { pon.alCambiarDeCliente(it, nuevo?.grupoId) }) } }
        }
        ponerDescuentoDelClienteSiToca()
    }

    /**
     * Encargo 1afe04 (founder «A», como Toast): qué hace la fila «Ajuste de precio» para ESTA sesión. Con «Aplicar descuentos en
     * TPV», directo; sin él, con el PIN del encargado al cobrar (si el negocio lo prendió) o no se puede. Se lee al momento.
     */
    fun accesoAlAjusteDePrecio(): com.avoqado.pos.pos.domain.AccesoAlAjuste =
        com.avoqado.pos.pos.domain.accesoAlAjuste(
            puedeAprobar = com.avoqado.pos.core.domain.RoleManager(secureStorage).canApproveDiscounts,
            pinPrendido = pinPrendido(),
        )

    // MARK: - D2 · el descuento del cliente

    /** ¿Esta sesión puede aplicar descuentos a la cuenta? Se lee al momento: otra persona pudo entrar con su PIN. */
    private fun puedeAplicarDescuentos(): Boolean = com.avoqado.pos.core.domain.RoleManager(secureStorage).canApplyDiscounts

    /** El negocio tiene prendido el PIN de autorización de gerente (y hay quién lo pida). */
    private fun pinPrendido(): Boolean = managerOverrideCoordinator != null &&
        (tpvSettingsRepository?.managerPinOverrideEnabled?.value ?: secureStorage.managerPinOverrideEnabled)

    /** 🔴 DINERO (D2). [CartState.puedeCrearOrdenConDescuentoDelCliente] con el cliente y la sesión de ahora. */
    fun puedeCrearOrdenConDescuentoDelCliente(): Boolean =
        _cartState.value.puedeCrearOrdenConDescuentoDelCliente(_selectedCustomer.value?.id, puedeAplicarDescuentos())

    /**
     * 🔴 DINERO (D2, spec punto 18). La entrada del cobro («Cobrar», F12, upsell, dividir): una venta con el descuento del cliente
     * sin permiso ni PIN suficiente (un carrito restaurado por otra sesión, una cuenta que creció) no se manda; se dice con el texto
     * del 403. Una venta a medio cobrar ya tiene su orden: no se vuelve a crear. true = detenerse.
     * D9: el descuento de cuenta sin PIN vigente pide aquí el del gerente; con él, el siguiente «Cobrar» ya sale.
     */
    fun detenerCobroPorDescuentoDelCliente(): Boolean {
        if (hayVentaAMedias()) return false
        // 🔴 D6: el descuento de cuenta sin «Aplicar descuentos» ni un PIN vigente (carrito restaurado, otra sesión) no sale. D9: si el
        // PIN lo gastó una venta que el SERVIDOR borró sin dinero, en vez de «Quítalo y vuelve a ponerlo» el teclado del gerente sale aquí.
        val estado = _cartState.value
        if (estado.descuentoDeCuentaPideGerente(puedeAplicarDescuentos())) {
            val descuento = estado.orderDiscount
            if (descuento == null || !pidePinAlCobrar ||
                !pedirPinDelDescuentoDeCuenta(descuento, motivo = null, alCobrar = true)
            ) {
                _avisoDeDescuento.value = DESCUENTO_DE_CUENTA_PIDE_GERENTE
            }
            return true
        }
        if (puedeCrearOrdenConDescuentoDelCliente()) return false
        _avisoDeDescuento.value = textoNoPuedeAplicarDescuentoDelCliente(_selectedCustomer.value?.name)
        releerAvisoDelDescuento()
        return true
    }

    /**
     * Una entrada (cobro, «Pagar después», saldo de tarjeta) frenó por el descuento del cliente: el permiso se leyó ahora, y el aviso
     * del carrito lo vuelve a leer para ofrecer «Pedir autorización» de inmediato (otra persona pudo entrar sin tocar el carrito).
     */
    fun releerAvisoDelDescuento() {
        _eventosDelAviso.update { it.copy(revision = it.revision + 1) }
    }

    /**
     * Cobrar una mesa es la fase 3 del descuento del cliente: ahí no se pone ni se avisa. Una mesa PIDIENDO no cuenta: el mostrador
     * vende con la mesa abierta (la pestaña Cobrar sigue a la mano) y la ronda de la mesa no pasa por este carrito.
     */
    private fun cobrandoUnaMesa(): Boolean = tableSession.current()?.mode == com.avoqado.pos.tables.data.TableSession.Mode.PAYING

    /** El PIN del gerente que ya trae el carrito es de ESTE cliente y ESTE descuento. */
    private fun autorizadoPara(e: CartState, clienteId: String, discountId: String): Boolean =
        e.autorizacionDelDescuento?.let { it.customerId == clienteId && it.discountId == discountId } == true

    /**
     * D2 (spec punto 11): pone el descuento del cliente elegido si toca. No toca si la cuenta ya trae otro descuento de cuenta, un
     * premio, un combo o vales, si se le quitó en esta venta, o con una venta a medio cobrar (su orden ya existe). Se pone con
     * `discounts:apply` o con el PIN de un gerente de ESTE cliente y descuento; si no, lo dice el aviso.
     */
    private fun ponerDescuentoDelClienteSiToca() {
        val cliente = _selectedCustomer.value ?: return
        val d = cliente.descuentoDelCliente ?: return
        if (hayVentaAMedias() || cobrandoUnaMesa()) return
        _cartState.update { e ->
            if (e.orderDiscount != null || e.pendingStampReward != null || cliente.id in e.descuentosDeClienteQuitados ||
                e.items.any { it.isPromotionLine || it.locked } || !(autorizadoPara(e, cliente.id, d.discountId) || puedeAplicarDescuentos())
            ) {
                e
            } else {
                e.copy(orderDiscount = d.comoDescuentoDeCuenta(), descuentoDeCuentaCongelado = null)
            }
        }
    }

    /**
     * D2 (spec punto 12): llega otro descuento de cuenta, un premio o un combo con el del cliente puesto: el del cliente se va,
     * queda «quitado» en esta venta y se dice. Nunca conviven dos.
     */
    private fun quitarElDelClientePorOtro() {
        if (!_cartState.value.descuentoEsDelCliente) return
        // hz:427d8cf9:D1: con una parte cobrada la orden ya lo lleva; sin él, quitar el combo recién puesto no destrababa el cobro.
        if (precioYaDecidido()) return
        val cliente = _selectedCustomer.value
        _cartState.update { e ->
            e.copy(
                orderDiscount = null,
                descuentoDeCuentaCongelado = null,
                descuentosDeClienteQuitados = e.descuentosDeClienteQuitados + listOfNotNull(cliente?.id),
            )
        }
        _avisoDeDescuento.value =
            "Se quitó el descuento de ${nombreParaElDescuento(cliente?.name)}: no se suma con otro descuento ni con un premio o un combo."
    }

    /** «Quitar» en la línea del descuento del cliente: vale para esta venta y este cliente (aunque lo vuelvan a elegir). */
    fun quitarDescuentoDelCliente() {
        if (cobroLoImpide()) return
        // Con una venta a medio cobrar su orden ya lleva el descuento: quitarlo aquí cobraría distinto de lo registrado.
        if (hayVentaAMedias()) return
        val id = _selectedCustomer.value?.id ?: return
        _cartState.update { e ->
            if (!e.descuentoEsDelCliente) e
            else e.copy(orderDiscount = null, descuentoDeCuentaCongelado = null, descuentosDeClienteQuitados = e.descuentosDeClienteQuitados + id)
        }
    }

    /**
     * «Usar el de <Nombre>»: quita el otro descuento de cuenta y el premio, y pone el del cliente. Sólo si el puesto puede ponerlo
     * (permiso o PIN de este cliente); si no, pide el PIN primero y el cambio se hace hasta que el gerente autoriza: nunca se queda la
     * cuenta sin ninguno de los dos.
     */
    fun usarDescuentoDelCliente() {
        if (cobroLoImpide()) return
        val cliente = _selectedCustomer.value ?: return
        val d = cliente.descuentoDelCliente ?: return
        if (!autorizadoPara(_cartState.value, cliente.id, d.discountId) && !puedeAplicarDescuentos()) {
            pedirAutorizacionDelDescuento()
            return
        }
        cambiarAlDelCliente(cliente)
    }

    /**
     * El cambio de «Usar el de <Nombre>» (o el que sigue al PIN): fuera el otro descuento de cuenta y el premio, se pone el del cliente
     * y se dice qué se cambió. Con combo o vales no se toca nada: ahí el del cliente no se pondría y la cuenta quedaría sin ninguno.
     */
    private fun cambiarAlDelCliente(cliente: SelectedCustomer) {
        if (cliente.descuentoDelCliente == null || _cartState.value.items.any { it.locked || it.isPromotionLine } ||
            !puedeCambiarPremio() || cobrandoUnaMesa()
        ) return
        val antes = _cartState.value
        _cartState.update { e ->
            e.copy(
                orderDiscount = e.orderDiscount.takeIf { e.descuentoEsDelCliente },
                descuentoDeCuentaCongelado = e.descuentoDeCuentaCongelado.takeIf { e.descuentoEsDelCliente },
                pendingStampReward = null,
                descuentosDeClienteQuitados = e.descuentosDeClienteQuitados - cliente.id,
            )
        }
        ponerDescuentoDelClienteSiToca()
        val reemplazado = antes.loQueReemplazaElDelCliente()
        if (reemplazado != null && _cartState.value.descuentoEsDelCliente) {
            _avisoDeDescuento.value = "Se cambió ${reemplazado.joinToString(" y ")} por el descuento de ${nombreParaElDescuento(cliente.name)}."
        }
    }

    private var pidiendoAutorizacion = false

    /**
     * «Pedir autorización» (spec puntos 11 y 14): el PIN de un gerente para `discounts:apply`, atado a este cliente, este descuento y
     * el monto de AHORA (lo que ve el gerente en el teclado). El token y su tope se guardan en el carrito y el descuento se pone; si la
     * cuenta crece después y pasa el tope, el aviso pide otro. Necesita red: sin ella se dice y no se abre el teclado.
     */
    fun pedirAutorizacionDelDescuento() {
        if (cobroLoImpide()) return
        _eventosDelAviso.update { it.copy(sinRedAlPedir = false) }
        if (cobrandoUnaMesa()) return
        val cliente = _selectedCustomer.value ?: return
        val estado = _cartState.value
        val descuento = estado.orderDiscount?.takeIf { estado.descuentoEsDelCliente }
            ?: cliente.descuentoDelCliente?.comoDescuentoDeCuenta() ?: return
        if (!hayConexionConAvoqado()) {
            _eventosDelAviso.update { it.copy(sinRedAlPedir = true) }
            return
        }
        val coordinador = managerOverrideCoordinator?.takeIf { pinPrendido() } ?: return
        if (pidiendoAutorizacion) return
        val monto = estado.montoDelDescuentoDelCliente(descuento)
        if (monto <= 0) return
        val llave = "descuento-cliente:${cliente.id}:${descuento.id}:$monto"
        pidiendoAutorizacion = true
        viewModelScope.launch {
            val token = try {
                if (coordinador.preauthorize(PERMISO_DESCUENTO_DEL_CLIENTE, llave, "Descuento de ${cliente.name} −${formatCents(monto)}")) {
                    coordinador.tomarPreautorizado(PERMISO_DESCUENTO_DEL_CLIENTE, llave)
                } else {
                    null
                }
            } finally {
                pidiendoAutorizacion = false
            }
            // Canceló o venció; o llegó tarde y ya es otro cliente u otro descuento (Codex r5): no se guarda ni se cambia nada.
            val ahora = _selectedCustomer.value
            if (token == null || ahora?.id != cliente.id || ahora?.descuentoDelCliente?.discountId != descuento.id) return@launch
            // D9: el gerente puso su PIN, pero el cobro ya se abrió con la venta de antes: no se le pone a la que se cobra.
            if (cobroLoImpide()) return@launch
            _cartState.update {
                it.copy(autorizacionDelDescuento = com.avoqado.pos.pos.data.model.AutorizacionDelDescuento(token, monto, cliente.id, descuento.id))
            }
            // Con el PIN, el descuento del cliente se pone; si la cuenta traía otro o un premio, el cambio se hace hasta AHORA.
            cambiarAlDelCliente(cliente)
        }
    }

    fun onReferralCodeChange(code: String) {
        if (cobroLoImpide()) return
        _referralCode.value = code
        // Editing the code after a result invalidates the result so the
        // banner doesn't lie about the new (untested) code.
        val current = _referralValidation.value
        if (current !is ReferralCaptureUiState.Idle &&
            current !is ReferralCaptureUiState.Validating
        ) {
            _referralValidation.value = ReferralCaptureUiState.Idle
            // hz:f0195707:D2: el de antes ya no viaja, ni su descuento: el nuevo no se ha validado.
            quitarElReferidoDeLaVenta()
        }
    }

    /**
     * Validates the cached [referralCode] against the backend for the
     * cached [selectedCustomer]. No-ops when either is missing. On
     * [ReferralValidationResult.Valid] applies the discount to the cart; on
     * [ReferralValidationResult.Invalid] or network failure clears any
     * discount that the previous validation may have applied.
     */
    fun validateReferralCode() {
        if (cobroLoImpide()) return
        val venueId = secureStorage.venueId
        if (venueId.isNullOrBlank()) {
            Log.w("🎁", "validateReferralCode skipped: no venueId")
            return
        }
        val customerId = _selectedCustomer.value?.id
        if (customerId.isNullOrBlank()) {
            Log.w("🎁", "validateReferralCode skipped: no customer selected")
            return
        }
        val code = _referralCode.value.trim()
        if (code.isBlank()) return
        if (parteCobradaLoImpide()) return

        val intento = ++validacionDelReferido
        viewModelScope.launch {
            _referralValidation.value = ReferralCaptureUiState.Validating
            val resultado = validateReferralUseCase(
                venueId = venueId,
                referralCode = code,
                newCustomerId = customerId,
            )
            // hz:f0195707:D2 (Codex r1 #5): ya se pidió otra (quizá de la misma clienta y el mismo código): ésta no toca nada.
            if (intento != validacionDelReferido) return@launch
            // 🔴 La respuesta es del cliente y del código de ANTES: si mientras tanto quitaron al cliente (aunque lo hayan
            // vuelto a elegir, Codex r2 #1), lo cambiaron o editaron el código, no se aplica. Quitar al cliente vacía el
            // código (`clearReferral()`), así que una respuesta vieja nunca coincide (Codex r1 #2: el descuento volvía a una
            // venta sin cliente).
            if (_selectedCustomer.value?.id != customerId || _referralCode.value.trim() != code) {
                if (_referralValidation.value is ReferralCaptureUiState.Validating) {
                    _referralValidation.value = ReferralCaptureUiState.Idle
                }
                return@launch
            }
            // D9: el cobro se abrió mientras se validaba: la venta que se cobra no cambia (ni se pone ni se quita el descuento).
            // hz:427d8cf9:D1: tampoco si en ese rato ya se cobró una parte.
            if (cobroLoImpide() || parteCobradaLoImpide()) {
                if (_referralValidation.value is ReferralCaptureUiState.Validating) _referralValidation.value = ReferralCaptureUiState.Idle
                return@launch
            }
            resultado.fold(
                onSuccess = { result ->
                    when (result) {
                        is ReferralValidationResult.Valid -> {
                            _referralValidation.value = ReferralCaptureUiState.Valid(
                                referrerName = result.referrerName,
                                discountPercent = result.discountPercent,
                            )
                            applyReferralDiscount(
                                discountPercent = result.discountPercent,
                                referrerName = result.referrerName,
                            )
                            // hz:f0195707:D2: desde aquí el código viaja con la venta, también con un programa en 0 %. Escrito como lo
                            // guarda el SERVIDOR (igual que al validarlo).
                            _cartState.update {
                                it.copy(referido = ReferidoDeLaVenta(code.uppercase(), result.referrerName, result.discountPercent))
                            }
                        }
                        is ReferralValidationResult.Invalid -> {
                            _referralValidation.value = ReferralCaptureUiState.Invalid(result.reason)
                            quitarElReferidoDeLaVenta()
                        }
                    }
                },
                onFailure = { e ->
                    Log.e("🎁", "Referral validate request failed", e)
                    _referralValidation.value = ReferralCaptureUiState.Invalid(
                        ReferralValidationResult.Reason.UNKNOWN,
                    )
                    quitarElReferidoDeLaVenta()
                },
            )
        }
    }

    /** «Quitar» en la tarjeta del referido. hz:427d8cf9:D1: con una parte cobrada su descuento se queda, así que la tarjeta también. */
    fun clearReferral() {
        if (cobroLoImpide()) return
        if (_cartState.value.orderDiscount?.source == REFERRAL_DISCOUNT_SOURCE && parteCobradaLoImpide()) return
        soltarReferido()
    }

    /** Resets referral state and any discount it had applied. */
    private fun soltarReferido() {
        if (cobroLoImpide()) return
        tarjetaDelReferido()
        quitarElReferidoDeLaVenta()
    }

    /**
     * hz:f0195707:D2: la tarjeta del referido pasa a otra venta u otra clienta: la respuesta de una validación pedida antes ya no toca nada
     * (Codex r1 #5 y r2 #5), y un «Validando» que se había copiado no vuelve, porque nadie lo terminaría (Codex r2 #6).
     */
    private fun tarjetaDelReferido(codigo: String = "", estado: ReferralCaptureUiState = ReferralCaptureUiState.Idle) {
        validacionDelReferido++
        _referralCode.value = codigo
        _referralValidation.value = estado.takeUnless { it is ReferralCaptureUiState.Validating } ?: ReferralCaptureUiState.Idle
    }

    /**
     * hz:f0195707:D2: el código deja de viajar y su descuento se quita. El código se va siempre, también con una parte cobrada: su orden ya
     * nació con él y no es de la clienta que elijan después. El descuento, en ese caso, se queda ([clearReferralDiscountOnly]).
     */
    private fun quitarElReferidoDeLaVenta() {
        _cartState.update { if (it.referido == null) it else it.copy(referido = null) }
        clearReferralDiscountOnly()
    }

    /**
     * Clears the cart's orderDiscount only when it originated from a referral.
     * Leaves a manual/coupon discount alone — the cashier may have applied
     * one independently before the referral validation kicked in.
     */
    private fun clearReferralDiscountOnly() {
        // hz:427d8cf9:D1: con una parte cobrada la orden ya lo lleva; quitarlo aquí subía el total y trababa el siguiente cobro.
        if (precioYaDecidido()) return
        _cartState.update { state ->
            if (state.orderDiscount?.source == REFERRAL_DISCOUNT_SOURCE) {
                state.copy(orderDiscount = null, descuentoDeCuentaCongelado = null)
            } else {
                state
            }
        }
        // D2: sin el referido, el descuento del cliente que bloqueaba vuelve a ponerse solo (si no se quitó).
        ponerDescuentoDelClienteSiToca()
    }

    /**
     * Applies the referral percent discount as an order-level discount
     * tagged with [REFERRAL_DISCOUNT_SOURCE]. The cart's existing
     * [CartState.discountCents] formula computes it against the subtotal
     * automatically — no manual math here.
     */
    private fun applyReferralDiscount(discountPercent: Int, referrerName: String) {
        if (discountPercent <= 0) {
            clearReferralDiscountOnly()
            return
        }
        val discount = Discount(
            id = "referral_$referrerName",
            name = "Referido por $referrerName",
            value = discountPercent.toDouble(),
            type = "PERCENTAGE",
            scope = "ORDER",
            source = REFERRAL_DISCOUNT_SOURCE,
        )
        // D2: el referido tampoco se suma al descuento del cliente.
        quitarElDelClientePorOtro()
        _cartState.update { it.copy(orderDiscount = discount, descuentoDeCuentaCongelado = null) }
    }

    /**
     * D1 (vales-ciclo, 26-oct): el vale de un carrito guardado quedó emitido en el servidor. Se retira la copia de la que vino,
     * como hace el cobro confirmado; si no, restaurarla permitía emitir otro vale por la misma mercancía.
     */
    fun retirarCopiaDelVale(copia: String?): Boolean {
        val id = copia ?: return true
        val retirada = savedCartsRepository.deleteCart(id)
        if (!retirada) Log.w("🛒", "No se confirmó el retiro de la copia $id del vale emitido")
        if (_cartState.value.carritoGuardadoId == id) _cartState.update { it.copy(carritoGuardadoId = null) }
        return retirada
    }

    /**
     * 🔴 D5: «Recuperar» confirmó el vale de [intento]. Se retira su copia (D1), como al emitir, y si el carrito en pantalla es la
     * MISMA mercancía del vale, esa venta se termina: ya quedó en el vale (Codex r6 #2: si no, «Emitir» sacaba otro). Las copias
     * guardadas DESPUÉS de perder la respuesta no se borran (r6 #1: borrar por parecido se llevaba otra mercancía): nacen marcadas
     * ([saveCurrentCart]) y restaurarlas pregunta. `false` si la copia no se pudo retirar (el vale sigue sin confirmar).
     */
    fun alRecuperarVale(intento: com.avoqado.pos.areatickets.data.IntentoDeVale): Boolean {
        // D9 (Codex r1 #4): ni la copia ni la venta en cobro se tocan; el vale sigue sin confirmar y «Recuperar» lo vuelve a pedir.
        if (cobroLoImpide()) return false
        // Codex r7 #1: la copia se retira sólo si SIGUE siendo esa mercancía. Si la volvieron a guardar con otra, se queda: trae la
        // marca del D1 (se puso al emitir y guardar la conserva) y restaurarla pregunta.
        val copia = intento.carritoGuardadoId?.let { id -> savedCartsRepository.savedCarts.value.firstOrNull { it.id == id } }
        if (copia != null && lineasDeVale(copia)?.let { intento.mismaMercanciaQue(it) } == true && !retirarCopiaDelVale(copia.id)) {
            return false
        }
        // Codex r7 #2: nunca una venta a medio cobrar (su saldo vive en otra orden), aunque traiga lo mismo.
        if (!hayVentaAMedias()) lineasDeValeEnPantalla()?.takeIf { intento.mismaMercanciaQue(it) }?.let { finalizarVenta() }
        return true
    }

    /** Lo que mandaría «Emitir vale» con una copia guardada, o null si trae algo que un vale no lleva (Codex r8, igual que arriba). */
    private fun lineasDeVale(guardado: SavedCart): List<com.avoqado.pos.areatickets.data.IssueAreaTicketLineRequest>? =
        guardado.items.takeIf { items ->
            guardado.orderDiscount == null && guardado.orderTaxPercent == null && items.isNotEmpty() && items.all {
                it.productId != null && it.packId == null && !it.isCortesia && it.priceAdjustment == null && it.promotionInstanceId == null
            }
        }?.map { item ->
            com.avoqado.pos.areatickets.data.IssueAreaTicketLineRequest(
                clientLineId = item.lineId.orEmpty(),
                productId = item.productId!!,
                quantity = item.quantity.toString(),
                weightKg = item.weightKg?.let { String.format(java.util.Locale.US, "%.3f", it) },
                notes = item.note,
                modifierIds = item.modifiers.map { it.modifierId },
                // D40: igual que `intentoDeVale`, para que «Recuperar» compare también la nota de cada parte.
                modifierNotes = item.modifiers.mapNotNull { m -> com.avoqado.pos.pos.domain.limpiarNotaDelExtra(m.note)?.let { m.modifierId to it } }
                    .toMap().ifEmpty { null },
                discountId = item.itemDiscountId,
            )
        }

    /**
     * Lo que mandaría «Emitir vale» con el carrito en pantalla, o null si trae algo que un vale no lleva (no producto, cortesía,
     * precio a mano, promoción, descuento de cuenta…: `areaTicketIssueBlocker`). Codex r8: sin eso, «misma mercancía» confundía
     * una cortesía con el producto a precio normal.
     */
    private fun lineasDeValeEnPantalla(): List<com.avoqado.pos.areatickets.data.IssueAreaTicketLineRequest>? =
        _cartState.value.takeIf { s ->
            s.items.isNotEmpty() && s.items.all { it.type is CartItemType.ProductItem } &&
                com.avoqado.pos.areatickets.presentation.areaTicketIssueBlocker(s) == null
        }?.let { com.avoqado.pos.areatickets.presentation.intentoDeVale(it).lineas }

    fun prepararCobroDelCarritoGuardado(): Boolean =
        _cartState.value.carritoGuardadoId?.let { savedCartsRepository.marcarCobroIniciado(it) } ?: true

    /** hz:83064746:D5: a qué hora salió el cobro con tarjeta que ya pagó algo de este carrito (aprobado tarde). null = se puede cobrar. */
    fun yaCobradoConTarjeta(): Long? = cobradaEn(_cartState.value.llaveParaLaMaquina)

    /** La de la copia guardada: su venta es la misma en cada restauración ([llaveDe]). */
    fun yaCobradoConTarjeta(copia: SavedCart): Long? = cobradaEn(llaveDe(copia))

    private fun cobradaEn(venta: String): Long? = terminalPaymentService?.takeIf { it.ventaYaCobrada(venta) }?.ventaCobradaEn(venta)

    /**
     * Por qué no se puede cobrar (ni dejar para después) la venta en pantalla, y qué hacer; null = sí se puede. Al decírselo a la cajera, el
     * cliente deja de verla por cobrar (hz:2eb4740a:D8): aquí y no en quien preguntó, porque la aprobación tardía la confirma cualquiera.
     */
    fun avisoDeYaCobrado(): String? = yaCobradoConTarjeta()?.let {
        val laVe = customerDisplay.content.value is com.avoqado.pos.customerdisplay.CustomerContent.Cart
        if (!cobroAbierto && laVe) customerDisplay.idle()
        textoVentaYaCobrada(it)
    }

    /**
     * hz:83064746:D6: con tu PROPIO PIN la pantalla ya no se rehace, pero sigue valiendo «al entrar alguien, vende él» (D66): sin venta a
     * medias, «Vendiendo» vuelve a ser quien entró. La venta a medias conserva al vendedor que se le eligió (también su saldo, en
     * [aplicarCobroConfirmado]), y la siguiente ya es de quien entró (Codex r3 #6: volverlo a elegir lo heredaba la siguiente).
     */
    fun venderComoLaSesion() {
        if (!_cartState.value.isEmpty || hayVentaAMedias() || cobroAbierto) return
        val (id, nombre) = vendedorDeLaSesion()
        _cartState.update { it.copy(selectedStaffId = id, selectedStaffName = nombre) }
    }

    /** Sube cada vez que alguien entra (también con su propio PIN): «Cobrar» vuelve a poner quién vende. */
    val generacionDeSesion: StateFlow<Long> get() = secureStorage.generacionDeSesion

    /** hz:83064746:D5: la tarjeta de esta venta sigue sin respuesta: antes de abrir otro cobro se pregunta ([revisarCobroEnDuda]). */
    fun tieneCobroEnDuda(): Boolean = terminalPaymentService?.hayDudaDe(_cartState.value.llaveParaLaMaquina) == true

    /**
     * hz:15ec4b14:D11: lo que se le dice a la cajera antes de cobrar OTRA VEZ una venta con una tarjeta de la que nadie sabe si pasó; null = no
     * hay ninguna. No frena: ella decide (founder, 2-nov: «se deja cobrar y sólo se avisa»). Se dice en cada «Cobrar» mientras no se sepa:
     * quien aceptó y canceló antes de recibir el dinero lo vuelve a leer.
     */
    fun avisoDeTarjetaSinConfirmar(): String? = terminalPaymentService?.porConfirmarDe(_cartState.value.llaveParaLaMaquina)?.lastOrNull()?.let { tarjeta ->
        val importe = tarjeta.amountCents?.let { " de ${com.avoqado.pos.core.util.formatMoneyFromCents(it + (tarjeta.tipCents ?: 0))}" }.orEmpty()
        "La tarjeta$importe de esta venta quedó sin confirmar. Si la terminal dice que se aprobó, no la cobres otra vez."
    }

    /**
     * Pregunta y espera hasta 5 s; después la consulta sigue sola y su respuesta queda guardada. Sin respuesta la caja deja cobrar, como
     * siempre, y lo dice ([avisoDeTarjetaSinConfirmar]).
     */
    suspend fun revisarCobroEnDuda() {
        val consulta = preguntarPor(setOf(_cartState.value.llaveParaLaMaquina))
        kotlinx.coroutines.withTimeoutOrNull(5_000) { consulta.join() }
    }

    /** Mientras se lee [avisoDeTarjetaSinConfirmar]: la terminal puede volver y registrar su cobro en esos segundos. */
    suspend fun seguirPreguntandoPorLaTarjeta() {
        while (tieneCobroEnDuda()) {
            kotlinx.coroutines.delay(3_000)
            preguntarPor(setOf(_cartState.value.llaveParaLaMaquina)).join()
        }
    }

    /** Sube cuando la caja sabe algo nuevo de un cobro con tarjeta: los avisos y «Carritos guardados» vuelven a leer. */
    val revisionDeTarjetas: StateFlow<Int> = terminalPaymentService?.revisionDeTarjetas ?: MutableStateFlow(0)

    /** Al abrir «Carritos guardados»: el que la tarjeta ya pagó lo dice en su tarjeta sin que nadie toque nada. */
    fun revisarCarritosEnDuda() {
        preguntarPor(savedCarts.value.map(::llaveDe).toSet())
    }

    private fun preguntarPor(ventas: Set<String>) = viewModelScope.launch {
        terminalPaymentService?.revisarDudasDe(ventas)
    }

    /** La venta de una copia guardada: la misma en cada restauración (la máquina de efectivo y la tarjeta la usan igual). */
    private fun llaveDe(copia: SavedCart) = copia.llaveDeLaMaquina ?: "carrito:${copia.id}"

    fun restoreSavedCart(savedCart: SavedCart, confirmado: Boolean = false): Restauracion {
        if (cobroLoImpide()) return Restauracion.CobroAbierto
        // 🔴 hz:83064746:D5: una tarjeta ya pagó esta venta (aprobada tarde). Ni confirmando: sería un doble cargo.
        yaCobradoConTarjeta(savedCart)?.let { return Restauracion.YaCobrado(it) }
        // 27-oct (Codex A-5): la copia de una cuenta de «Pagar después» viva no se vende otra vez, ni confirmando: el cobro
        // normal crearía otra venta por la misma mercancía (la llave sólo protege otro «Pagar después»).
        if (savedCart.pagarDespuesSinDesenlace || payLaterQueue?.copiaLigada(savedCart.id) == true) {
            return Restauracion.YaDejadaParaDespues
        }
        // D5 (Codex r3 #5): restaurar reemplaza el carrito; con una venta de vales con abono la escondía.
        if (vaciarBloqueadoPorAbono()) return Restauracion.BloqueadaPorAbono(com.avoqado.pos.payment.presentation.VALES_CON_ABONO)
        if (precioYaDecidido()) return Restauracion.BloqueadaPorAbono(VENTA_A_MEDIAS_NO_SE_REEMPLAZA) // hz:427d8cf9:D4
        savedCart.cobroIniciadoEn?.let {
            if (!confirmado || !savedCartsRepository.quitarMarca(savedCart.id)) return Restauracion.PideConfirmacion(it)
        }
        // D13: el descuento de catálogo VIVO (en memoria; nunca una petición al restaurar) manda sobre la foto guardada, porque es el
        // que aplicará el SERVIDOR al crear la orden —por `discountId`, con su tipo, su valor y su tope—. Un carrito guardado antes
        // de D13 no trae el tope: copiarlo como null cobraba de menos y la venta quedaba debiendo. Si el descuento no está (catálogo
        // sin cargar todavía, desactivado, o uno manual), se queda lo guardado.
        val catalogoVivo = discountsRepository.discounts.value.associateBy { it.id }
        val items = savedCart.items.map { savedItem ->
            val vivo = savedItem.itemDiscountId?.let { catalogoVivo[it] }
            CartItem(
                id = savedItem.lineId ?: UUID.randomUUID().toString(),
                weightKg = savedItem.weightKg,
                type = when {
                    savedItem.packId != null -> CartItemType.CreditPack(savedItem.packId, savedItem.packSaleProof)
                    savedItem.productId != null -> CartItemType.ProductItem(savedItem.productId)
                    else -> CartItemType.CustomAmount
                },
                name = savedItem.name,
                unitPrice = savedItem.unitPrice,
                quantity = savedItem.quantity,
                selectedModifiers = savedItem.modifiers.map { mod ->
                    SelectedModifier(
                        groupId = mod.groupId,
                        groupName = mod.groupName,
                        modifierId = mod.modifierId,
                        modifierName = mod.modifierName,
                        priceInCents = mod.priceInCents,
                        note = mod.note,
                    )
                },
                itemNote = savedItem.note,
                isCortesia = savedItem.isCortesia,
                cortesiaReason = savedItem.cortesiaReason,
                priceAdjustment = savedItem.priceAdjustment,
                itemDiscountId = savedItem.itemDiscountId,
                itemDiscountType = vivo?.type ?: savedItem.itemDiscountType,
                itemDiscountValue = vivo?.value ?: savedItem.itemDiscountValue,
                itemDiscountName = vivo?.name ?: savedItem.itemDiscountName,
                // Con el descuento vivo a la mano su tope manda aunque sea null (el dueño pudo quitarlo).
                itemDiscountMax = if (vivo != null) vivo.maxDiscountAmount else savedItem.itemDiscountMax,
                // D4: lo dice el catálogo vivo; sin él (borrado o sin cargar) decide el SERVIDOR al crear la venta.
                itemDiscountPideAprobacion = vivo?.pideAprobacion == true,
                // f998c8: el motivo vuelve con su línea; un carrito viejo no lo trae y se pide al cobrar.
                discountReason = savedItem.discountReason,
                discountReasonComment = savedItem.discountReasonComment,
                descuentoSugerido = savedItem.descuentoSugerido,
                // El combo vuelve como combo: mismo `promotionInstanceId` y las
                // mismas elecciones, o el carrito restaurado cobraría el 2x1
                // como dos productos a precio de lista.
                promotionInstanceId = savedItem.promotionInstanceId,
                promotionName = savedItem.promotionName,
                promotionId = savedItem.promotionId,
                promotionGroupId = savedItem.promotionGroupId,
                promotionOptionId = savedItem.promotionOptionId,
                promotionAddedAt = savedItem.promotionAddedAt,
                importeDelCombo = savedItem.importeDelCombo,
                comboConExtras = savedItem.comboConExtras,
                serviceCourse = savedItem.serviceCourse,
                catalogAt = savedItem.catalogAt,
                // El mismo de cuando se agregó, aunque la regla ya venció o se borró: no se busca en el catálogo.
                automatico = savedItem.automatico,
                automaticoQuitado = savedItem.automaticoQuitado,
                agregadoEn = savedItem.agregadoEn,
                automaticosQuitados = savedItem.automaticosQuitados,
                // D679 (Codex android r1 #4): la línea de un paquete vuelve con su «Ilimitado» o «10 créditos».
                subtitle = savedItem.packSubtitle ?: savedItem.promotionName,
            )
        }
        // Referral-sourced discounts must NOT survive a restore without a live
        // validation — the referrer would never be credited for the new sale.
        val restoredDiscount = descuentoDeCuentaRestaurado(savedCart.orderDiscount, catalogoVivo)
        soltarReferido()
        _cartState.value = CartState(
            items = items,
            orderDiscount = restoredDiscount,
            // f998c8: el motivo sólo si el descuento que vuelve es el mismo que se guardó (un referido no vuelve).
            orderDiscountReason = savedCart.orderDiscountReason.takeIf { restoredDiscount != null },
            orderDiscountReasonComment = savedCart.orderDiscountReasonComment.takeIf { restoredDiscount != null },
            orderNote = savedCart.orderNote,
            orderTaxPercent = null,
            reservationId = savedCart.reservationId,
            productoDeLaCita = savedCart.productoDeLaCita.takeIf { savedCart.reservationId != null },
            personasDeLaCita = savedCart.personasDeLaCita.takeIf { savedCart.reservationId != null },
            carritoGuardadoId = savedCart.id,
            vinoDeCarritoGuardado = true,
            selectedStaffId = _cartState.value.selectedStaffId,
            selectedStaffName = _cartState.value.selectedStaffName,
            llavePagarDespues = savedCart.llavePagarDespues,
            // hz:0dc01bdd:D3: «Recoger» guardado vuelve «Recoger»; una copia de una versión anterior no lo traía.
            orderType = savedCart.orderType ?: "DINE_IN",
            autorizacionDelDescuento = savedCart.autorizacionDelDescuento,
            descuentosDeClienteQuitados = savedCart.descuentosDeClienteQuitados,
            // Codex código r1 #2: la misma venta para la máquina en cada restauración (un cobro en duda sigue frenando la tarjeta).
            llaveDeLaMaquina = llaveDe(savedCart),
            intentoConTarjeta = savedCart.intentoConTarjeta,
        )
        // D13 (IVA por producto, plan 7a): «Agregar impuesto» ya no existe — en México el precio ya trae el IVA (LFPC 7 Bis).
        // Un carrito guardado con impuesto aparte se restaura SIN él, y se dice; uno sin impuesto limpia el aviso anterior
        // (r1 #15). Lo ya cobrado y lo encolado no se tocan. La copia guardada se conserva hasta el primer cobro confirmado.
        _avisoDelCarrito.value = if ((savedCart.orderTaxPercent ?: 0) > 0) AVISO_CARRITO_SIN_IMPUESTO else null
        // 🔴 DINERO. Este camino reemplaza el carrito SIN pasar por `clearCart()`,
        // así que el vínculo con una venta a medio cobrar se limpia aquí. Hoy los
        // ids restaurados son UUID nuevos y el guard de `resolvePendingSplit…` ya
        // los cazaría, pero el margen de un invariante de dinero no puede ser un
        // solo guard — y sin esto el cajero vería un aviso falso de "venta
        // anterior a medio cobrar" sobre una venta que ya terminó.
        _pendingSplitOrder.value = null
        // El carrito guardado persiste el id del cliente, no su nombre: se cae a
        // "Cliente" (ver [setSelectedCustomer]) para que el encabezado NO diga
        // "Agregar cliente" sobre una venta que sí lo lleva — y para que ese
        // cliente llegue al cobro, que antes se perdía por el mismo motivo que el
        // bug de rotación: la pantalla tenía su propia copia y ésta no la tocaba.
        //
        // D2: directo, como `volverAlCarrito`: `setSelectedCustomer` le quitaría al carrito restaurado el descuento del cliente y
        // su PIN (son «del cliente anterior» para él). El referido ya se limpió arriba y lo restaurado no trae premio. Después se
        // revisa con ESTA sesión: lo que quedó sin poner se pone si ahora se puede; lo puesto sin permiso ni PIN lo frena el cobro.
        _eventosDelAviso.update { it.copy(sinRedAlPedir = false) }
        clientaDeLaClase = null // la de la venta guardada no la puso la clase que había aquí
        _selectedCustomer.value = savedCart.attachedCustomerId?.trim()?.takeIf { it.isNotEmpty() }?.let {
            SelectedCustomer(
                it, savedCart.attachedCustomerName?.trim()?.takeIf { n -> n.isNotEmpty() } ?: "Cliente",
                savedCart.attachedCustomerDescuento, savedCart.attachedCustomerGroupId,
            )
        }
        ponerDescuentoDelClienteSiToca()
        Log.d("🛒", "Restored saved cart: ${savedCart.name}")
        return Restauracion.Hecha
    }

    fun deleteSavedCart(cartId: String) {
        // D9 (Codex r1 #5): puede ser la copia de la venta que se está cobrando, la que sirve si el cobro queda en duda.
        if (cobroLoImpide()) return
        savedCartsRepository.deleteCart(cartId)
        Log.d("🛒", "Deleted saved cart: $cartId")
    }

    // MARK: - Pagar después (27-oct: sin red, una sola cuenta por venta)

    /** La venta que salió del carrito al mandarla (R3-2), con lo que hace falta para devolverla entera si no se crea. */
    private data class VentaSeparada(
        val venta: CartState,
        val cliente: SelectedCustomer,
        val referralCode: String,
        val referralValidation: ReferralCaptureUiState,
    )

    private val _pagarDespuesEnCurso = MutableStateFlow<EnvioPagarDespues?>(null)

    /**
     * 🔴 D10: «Pagar después» ya tomó la foto de la venta (después de esperar los escaneos en curso). Desde ahí un vale no entra;
     * antes sí, y la venta se rechaza con [VALES_NO_PAGAR_DESPUES] como siempre (Codex D10 r2). Igual en iOS.
     */
    private var pagarDespuesTomoLaFoto = false
    /** No-null mientras se manda: la pantalla de «Pagar después» no se puede cerrar y dice «Guardando la cuenta…». */
    val pagarDespuesEnCurso: StateFlow<EnvioPagarDespues?> = _pagarDespuesEnCurso.asStateFlow()

    private val _resultadoPagarDespues = MutableStateFlow<ResultadoPagarDespues?>(null)
    /** Vive aquí y no en la pantalla: el envío termina aunque la pantalla se recree. */
    val resultadoPagarDespues: StateFlow<ResultadoPagarDespues?> = _resultadoPagarDespues.asStateFlow()

    fun consumirResultadoPagarDespues() {
        _resultadoPagarDespues.value = null
    }

    /**
     * 🔴 Codex iOS r3 #1: mientras «Pagar después» manda una venta (con premio sigue en el carrito), la ENTRADA de cobrar,
     * dividir, guardar, vaciar y buscar se detiene aquí y lo dice — no sólo el botón: F12/F3 de WINDOWS llegan por el mismo
     * camino. true = detenerse.
     */
    fun detenerPorPagarDespues(): Boolean {
        if (_pagarDespuesEnCurso.value == null) return false
        _avisoDeVales.value = PAGAR_DESPUES_EN_CURSO
        return true
    }

    /** El «Continuar» de «Pagar después». Corre en el alcance del ViewModel, no en el de la pantalla (R7). */
    fun pagarDespues(customerId: String) {
        if (_pagarDespuesEnCurso.value != null) return
        viewModelScope.launch { _resultadoPagarDespues.value = createPayLaterOrder(customerId) }
    }

    // MARK: - D39 · atajo «Usar puntos» → «Pagar después» + «Recompensas» en Pedidos (promesa v2, `d39/promesa-atajo.md`)

    /** El envío en curso es del atajo: su ventana es la de «Usar puntos», no la de Atajos › «Pagar después». */
    private var atajoEnCurso = false
    /** El folio de la última cuenta creada por el camino con fila con el importe exacto (lo que el atajo abre). */
    private var folioCreado: String? = null
    /** Codex v3-r2 #8: el número visible de esa cuenta (`#ORD-…`), si el SERVIDOR lo mandó; para el aviso al cerrar sin cobrar. */
    private var numeroCreado: String? = null
    private val _lecturaDelAtajo = MutableStateFlow<LecturaDelAtajo?>(null)
    val lecturaDelAtajo: StateFlow<LecturaDelAtajo?> = _lecturaDelAtajo.asStateFlow()
    private val _resultadoUsarPuntos = MutableStateFlow<ResultadoPagarDespues?>(null)
    /** El desenlace del atajo, aparte del de «Pagar después» (su ventana y sus textos son otros). */
    val resultadoUsarPuntos: StateFlow<ResultadoPagarDespues?> = _resultadoUsarPuntos.asStateFlow()
    fun consumirResultadoUsarPuntos() { _resultadoUsarPuntos.value = null }

    private val _cuentaDelAtajo = MutableStateFlow<SolicitudDeRecompensas?>(null)
    /** v3 «C» (founder, 26-nov): la cuenta que el atajo abre ENCIMA de Cobrar (como Square y Toast, sin salir de la venta). */
    val cuentaDelAtajo: StateFlow<SolicitudDeRecompensas?> = _cuentaDelAtajo.asStateFlow()

    /** La cuenta por enseñar, sólo si es de esta sesión y esta sucursal; si no, se olvida (como la puerta). */
    fun cuentaDelAtajoDeEstaSesion(): SolicitudDeRecompensas? {
        val s = _cuentaDelAtajo.value ?: return null
        if (s.venueId == secureStorage.venueId && s.sello == secureStorage.selloYAccess().first) return s
        cerrarCuentaDelAtajo()
        return null
    }

    /**
     * Codex v3 #3: la ventana pertenece a la visita de Cobrar que mandó la venta. Si Cobrar se desmontó (otra pestaña, girar la pantalla)
     * mientras se creaba la cuenta, al volver no aparece: se dice dónde quedó.
     */
    private var visitaDeCobrar = 0
    private var cobrarMontado = false
    private var girando = false
    fun cobrarSeMonto() {
        if (!girando) visitaDeCobrar++
        girando = false
        cobrarMontado = true
    }
    fun cobrarSeDesmonto() {
        cobrarMontado = false
        girando = false
        // Codex C1-r3 #4: salir de Cobrar con la cuenta abierta (otra pestaña; en WINDOWS, la ventana que cambia de ancho) deja dicho
        // dónde quedó: el aviso sale al volver a Cobrar.
        _cuentaDelAtajo.value?.let { s ->
            _resultadoUsarPuntos.value = ResultadoPagarDespues.Aviso(
                when {
                    s.cobrada -> avisoCobradaSinConfirmar(s.cliente, s.numero)
                    s.cobroIniciado -> avisoCobroPorRevisar(s.cliente, s.numero)
                    else -> avisoCuentaEnPedidos(s.cliente, s.numero)
                },
            )
        }
        cerrarCuentaDelAtajo()
    }
    /** Codex v3-r2 #4: girar la pantalla recrea Cobrar sin salir de él: la visita y la ventana (con su cobro abierto) siguen. */
    fun cobrarSeGira() { cobrarMontado = false; girando = true }

    /** El cobro de la ventana terminó («Listo»): se cierra cuando la cuenta se confirma cerrada (Codex C1-r2 #4). */
    fun cuentaDelAtajoCobrada(orderId: String) {
        _cuentaDelAtajo.value?.takeIf { it.orderId == orderId }?.let { _cuentaDelAtajo.value = it.copy(cobrada = true) }
    }

    /** Se abrió un cobro en la ventana (en línea o desde la copia sin red): si no se confirma «Listo», el aviso manda a revisar (C1-r4/r5). */
    fun cuentaDelAtajoConCobroIniciado(orderId: String) {
        _cuentaDelAtajo.value?.takeIf { it.orderId == orderId && !it.cobroIniciado }?.let { _cuentaDelAtajo.value = it.copy(cobroIniciado = true) }
    }

    /** La ventana se cerró (X, cobrada, cancelada o al salir de Cobrar): se olvida y su «Recompensas» ya no se abre solo. */
    fun cerrarCuentaDelAtajo() {
        val s = _cuentaDelAtajo.value ?: return
        _cuentaDelAtajo.value = null
        puertaDeRecompensas?.atendida(s.orderId)
    }

    private fun enLineaParaElAtajo(): Boolean =
        connectivityMonitor?.let { it.isConnected.value && it.isServerReachable.value } ?: true

    /** La conexión que la ventana de «Usar puntos» observa: al volver, relee el saldo (Codex r2 #7). Sin monitor (pruebas), conectado. */
    val conexionDelAtajo: StateFlow<Boolean> = connectivityMonitor?.let { m ->
        kotlinx.coroutines.flow.combine(m.isConnected, m.isServerReachable) { a, b -> a && b }
            .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), enLineaParaElAtajo())
    } ?: MutableStateFlow(true)

    private fun puedeCanjearPuntos(): Boolean = com.avoqado.pos.core.domain.RoleManager(secureStorage).let {
        it.hasVenuePermission("loyalty:read") && it.hasVenuePermission("orders:update")
    }


    /** Al abrir «Usar puntos»: lee el saldo del cliente elegido, sin cuenta todavía. Sólo orienta (Codex r1 #3). */
    /** Sólo la lectura más reciente escribe: una vieja que termina tarde no pisa a la nueva (Codex r3 R2). */
    private var turnoDeLectura = 0

    fun leerPuntosParaElAtajo() {
        val turno = ++turnoDeLectura
        _lecturaDelAtajo.value = null
        val cliente = _selectedCustomer.value?.id?.takeIf { it.isNotBlank() } ?: return
        val venue = secureStorage.venueId ?: return
        val repo = tableServiceRepository ?: return
        if (!enLineaParaElAtajo()) return
        viewModelScope.launch {
            val leido = repo.getCustomerLoyalty(venue, cliente, null)
            // La lectura es de ESE cliente: si mientras tanto se eligió otro, no se usa (Codex r1 #4).
            if (turno != turnoDeLectura || _selectedCustomer.value?.id != cliente) return@launch
            _lecturaDelAtajo.value = leido.fold(
                onSuccess = { LecturaDelAtajo(cliente, it, null) },
                onFailure = {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    // Codex C1-r5 #2: sin candado de plan en el aparato (meter LOYALTY_PROGRAM al mapa de planes reconstruía la navegación
                    // y vaciaba el carrito); lo decide el SERVIDOR con su 403, como «Recompensas» en Pedidos.
                    // Codex C1-r6: un 403 es «sin acceso» sólo si trae el JSON de error del SERVIDOR (el de un proxy o un WAF es un
                    // fallo de lectura), con la misma regla que el interceptor (`RespuestaProhibida`).
                    val propio = (it as? retrofit2.HttpException)?.takeIf { h -> h.code() == 403 }?.let { h ->
                        com.avoqado.pos.core.data.network.RespuestaProhibida.esDenegacionPropia(h.response()?.errorBody()?.string().orEmpty())
                    } == true
                    LecturaDelAtajo(cliente, null, com.avoqado.pos.core.data.network.FalloDeLectura.de(it), prohibida = propio)
                },
            )
        }
    }

    /** Por qué «Usar puntos» no se puede ahora (null = se puede), con la venta, el cliente y la lectura de este momento. */
    fun motivoSinUsarPuntos(): String? {
        // Fase 2 (r5 #5): el combo se usa al cobrar; «Usar puntos» decide con la venta sin él.
        val venta = _cartState.value.sinCombo()
        val cliente = _selectedCustomer.value?.id
        val sinFila = (venta.pendingStampRewardId != null && venta.premioAplica) || venta.couponCode != null || venta.pideAprobacionDeGerente
        return com.avoqado.pos.pos.presentation.cart.motivoSinUsarPuntos(
            conProductos = !venta.isEmpty,
            clienteId = cliente,
            puedeCanjear = puedeCanjearPuntos(),
            puedeCrear = com.avoqado.pos.core.domain.RoleManager(secureStorage).hasVenuePermission("orders:create"),
            llavePrevia = venta.llavePagarDespues != null,
            sinFila = sinFila,
            noSeDifiere = cliente?.takeIf { it.isNotBlank() }?.let { motivoParaNoDiferir(venta, it) },
            lectura = _lecturaDelAtajo.value,
            enLinea = enLineaParaElAtajo(),
        )
    }

    /**
     * El «Continuar» de «Usar puntos»: la venta va a «Pagar después» por el camino con fila (como Atajos) y, creada por el importe
     * exacto, se pide abrir ESA cuenta en Pedidos con la sucursal y la sesión de ahora. No canjea nada: eso lo hace «Canjear».
     * [clienteConfirmado]: el cliente que la cajera vio al tocar «Continuar»; si otra ventana (el motivo del descuento) se abrió en
     * medio y el lector cambió el cliente, no se crea a nombre del nuevo (Codex r3 R3).
     */
    fun usarPuntos(clienteConfirmado: String? = null) {
        if (_pagarDespuesEnCurso.value != null) return
        val lectura = _lecturaDelAtajo.value
        val cliente = _selectedCustomer.value
        if ((clienteConfirmado != null && cliente?.id != clienteConfirmado) || (lectura != null && cliente?.id != lectura.customerId)) {
            _resultadoUsarPuntos.value = ResultadoPagarDespues.Error(USAR_PUNTOS_CLIENTE_CAMBIO)
            return
        }
        motivoSinUsarPuntos()?.let { _resultadoUsarPuntos.value = ResultadoPagarDespues.Error(it); return }
        val customerId = cliente?.id ?: return
        val venue = secureStorage.venueId ?: return
        val sello = secureStorage.selloYAccess().first
        val visita = visitaDeCobrar
        viewModelScope.launch {
            folioCreado = null
            numeroCreado = null
            atajoEnCurso = true
            val r = try { createPayLaterOrder(customerId) } finally { atajoEnCurso = false }
            val folio = folioCreado.takeIf { r == ResultadoPagarDespues.Creada }
            folioCreado = null
            val numero = numeroCreado?.takeIf { it.isNotBlank() && folio != null }?.let { "#$it" } ?: ""
            numeroCreado = null
            // Codex C1-r1 #4: girar la pantalla no es salir de Cobrar (desmontado un instante, la misma visita).
            val sigueEnCobrar = (cobrarMontado || girando) && visita == visitaDeCobrar
            if (folio != null && sigueEnCobrar) {
                SolicitudDeRecompensas(folio, venue, sello, cliente.name, numero)
                    .let { puertaDeRecompensas?.pedir(it); _cuentaDelAtajo.value = it }
            }
            if (folio != null && !sigueEnCobrar) {
                _resultadoUsarPuntos.value = ResultadoPagarDespues.Aviso(avisoCuentaEnPedidos(cliente.name, numero))
                return@launch
            }
            // Sin respuesta puede ser la red o el SERVIDOR (503): el aviso no afirma cuál (Codex r3 #7).
            _resultadoUsarPuntos.value = if (r is ResultadoPagarDespues.Aviso && r.texto == pagarDespuesGuardadaSinRed(cliente.name)) {
                ResultadoPagarDespues.Aviso(usarPuntosCuentaEnLaFila(cliente.name))
            } else r
        }
    }

    private fun motivoParaNoDiferir(venta: CartState, customerId: String): String? = when {
        venta.isEmpty -> "No hay productos en el carrito"
        venta.items.any { it.brutoSinTope > Int.MAX_VALUE } || venta.items.sumOf { it.brutoSinTope } > Int.MAX_VALUE -> IMPORTE_MUY_GRANDE
        // D5 (Codex r4 #2): pagar después creaba OTRA cuenta y vaciaba la venta de vales con abono.
        vaciarBloqueadoPorAbono() -> com.avoqado.pos.payment.presentation.VALES_CON_ABONO
        // Tablero D3: la cuenta nueva se llevaba el saldo de la venta a medias y la vieja lo seguía debiendo.
        hayVentaAMedias() -> VENTA_A_MEDIAS_NO_SE_GUARDA
        // D1 por otra puerta: un vale se cobra por su apartado; diferido se iba como importe libre y el vale quedaba sin pagar.
        venta.items.any { it.areaTicketLineId != null } -> VALES_NO_PAGAR_DESPUES
        // Codex r2 (ajeno incluido): el cuerpo pierde el `packId` y el paquete nunca se entregaba al saldar.
        venta.items.any { it.type is CartItemType.CreditPack } -> PAQUETES_NO_PAGAR_DESPUES
        // 🔴 hz:f240839f:D14 (Codex r2 #1): hasta la 2.25.87 «Guardar carrito» se podía llevar la cuenta de una mesa, a veces ya pagada.
        // Restaurado aquí, se volvería otra deuda. Ya no se crean; esto es para los que quedaron guardados.
        venta.items.any { it.type is CartItemType.CustomAmount && it.name.startsWith("Cuenta ") } -> IMPORTE_DE_UNA_MESA
        // hz:e0b12f00:D2: una cuenta que queda en $0 es una cortesía; sin permiso la autoriza un gerente con su PIN al COBRAR (una deuda
        // de $0 no tiene nada que diferir, y su reenvío sin red se registraría sin PIN).
        venta.descuentoDeCuentaRegala && !com.avoqado.pos.core.domain.RoleManager(secureStorage).canCompOrders -> CORTESIA_NO_PAGAR_DESPUES
        // D4: un descuento que pide aprobación, sin el permiso: el PIN del gerente no viaja en «Pagar después» (se pide al COBRAR).
        venta.pideAprobacionDeGerente && !com.avoqado.pos.core.domain.RoleManager(secureStorage).canApproveDiscounts ->
            APROBACION_NO_PAGAR_DESPUES
        // D6: el descuento de cuenta sin «Aplicar descuentos» ni un PIN vigente: el gerente lo autoriza al volver a ponerlo.
        venta.descuentoDeCuentaPideGerente(puedeAplicarDescuentos()) -> DESCUENTO_DE_CUENTA_PIDE_GERENTE
        // 🔴 D2 (spec punto 18): el descuento del cliente sin permiso ni PIN suficiente (carrito restaurado por otra sesión, cuenta que
        // creció) no se manda: ni en línea ni a la fila sin red, donde subiría con el descuento sin nadie que lo autorizara.
        !venta.puedeCrearOrdenConDescuentoDelCliente(customerId, puedeAplicarDescuentos()) ->
            textoNoPuedeAplicarDescuentoDelCliente(_selectedCustomer.value?.takeIf { it.id == customerId }?.name)
                .also { releerAvisoDelDescuento() }
        customerId.isBlank() -> "Selecciona un cliente para diferir el pago"
        // Lo mismo que pedía `createOrder` antes de mandar nada.
        venta.selectedStaffId.isBlank() -> "No staff"
        secureStorage.accessToken == null -> "Not authenticated"
        else -> null
    }

    /**
     * 🔴 «Pagar después» (promesa v4, `docs/audit/2026-10-27-pagar-despues-sin-red/`; arreglos de Codex ANDROID r1).
     *
     * La cuenta se escribe en [PayLaterQueue] con la llave de la venta y SÓLO ENTONCES la venta sale del carrito (sus líneas;
     * lo que entró mientras se queda). Sin red queda en la fila y se dice; creada, se compara su total con lo que vio el
     * cliente; rechazada (no se creó) vuelve al carrito, o a «Carritos guardados» si ya hay otra venta, y su fila no se borra
     * hasta que está a salvo. Una venta con premio de sellos nunca entra a la fila para mandarse (R8).
     */
    suspend fun createPayLaterOrder(customerId: String): ResultadoPagarDespues {
        // Sin el ámbar: el diálogo de «Pagar después» ya dice el rechazo (Codex r2 #11: eran dos avisos).
        if (cobroLoImpide(avisar = false)) return ResultadoPagarDespues.Error(AVISO_COBRO_ABIERTO)
        bloqueoDeEntrega()?.let { return ResultadoPagarDespues.Error(it) }
        // 🔴 hz:83064746:D5: dejarla para después abriría otra cuenta por lo que una tarjeta ya pagó.
        avisoDeYaCobrado()?.let { return ResultadoPagarDespues.Error(it) }
        val cliente = _selectedCustomer.value?.takeIf { it.id == customerId } ?: SelectedCustomer(customerId, "Cliente")
        // hz:5e806e4b:D10: la cuenta es de quien TOCÓ. Se lee aquí, antes de las esperas de abajo: mientras puede entrar otra persona.
        val suSello = secureStorage.generacion
        val operadorId = secureStorage.userId
        val operadorNombre = secureStorage.userFirstName
        _pagarDespuesEnCurso.value = EnvioPagarDespues(cliente.name, _cartState.value.sinCombo().totalCents, deUsarPuntos = atajoEnCurso)
        try {
            // Como el cobro (`hayConsultasDeCodigo`): lo leído antes del toque entra ANTES de capturar la venta.
            consultasDeCodigo.first { it == 0 }
            // 🔴 hz:83064746:D5 (Codex r3 #1): como «Cobrar», con la tarjeta de esta venta sin respuesta se le pregunta primero al SERVIDOR
            // (hasta 5 s) y se vuelve a mirar justo antes de capturarla: una aprobación que llegó mientras tanto también la frena.
            if (tieneCobroEnDuda()) revisarCobroEnDuda()
            avisoDeYaCobrado()?.let { return ResultadoPagarDespues.Error(it) }
            pagarDespuesTomoLaFoto = true
            // Fase 2 (hz:ca384958:D3, r5 #5): el premio combo se usa al cobrar. «Pagar después» y «Usar puntos» deciden, mandan y
            // comparan con la venta sin él (el premio sigue en la tarjeta del cliente); un premio de una parte, como hoy.
            val venta = _cartState.value.sinCombo()
            motivoParaNoDiferir(venta, customerId)?.let { return ResultadoPagarDespues.Error(it) }
            // D39 (atajo, Codex r2 #1): lo que se manda es lo que la cajera confirmó: el mismo cliente y por el camino con fila.
            if (atajoEnCurso) cambioDuranteElAtajo(
                clienteEsperado = customerId,
                clienteAhora = _selectedCustomer.value?.id,
                sinFilaAhora = (venta.pendingStampRewardId != null && venta.premioAplica) || venta.couponCode != null || venta.pideAprobacionDeGerente,
            )?.let { return ResultadoPagarDespues.Error(it) }
            val venueId = secureStorage.venueId ?: return ResultadoPagarDespues.Error("No venue selected")
            val cola = payLaterQueue ?: return ResultadoPagarDespues.Error("No se pudo registrar la venta como pagar después")

            // El MISMO pedido que el cobro (`pedidoDelAlta`, el de `PaymentFlowViewModel.buildOrderRequest`): una copia aparte dejaba
            // «pagar después» cobrando el combo a precio de lista, y sin la reserva de la clase, que así no tenía las protecciones de la
            // cita y su llegada podía abrir otra cuenta con la misma clase (hz:0fd37c8c:D1). La reserva viaja sólo si el carrito sabe cuál
            // renglón es la clase (Codex r3 #1 y #2): una venta guardada por una versión anterior no lo sabe y se deja sin liga, como antes;
            // ligada, quitarle la clase dejaría la cuenta de la cita sin ella.
            val request = venta.copy(reservationId = venta.reservationId.takeIf { venta.productoDeLaCita != null })
                .pedidoDelAlta(totalCents = venta.totalCents, paymentMethod = "PAY_LATER", splitType = "FULLPAYMENT")
                // hz:f0195707:D2 (Codex r1 #3): esta misma cuenta ya se intentó y quizá se guardó con un referido que ya no trae: se le dice.
                .let { if (it.referralCode == null && venta.llavePagarDespues != null) it.copy(referralCode = "") else it }
            // El carrito ya enseñó el total con el premio: la cuenta que queda abierta tiene que ser ésa (se canjea al crearla).
            val premio = venta.pendingStampRewardId?.takeIf { venta.premioAplica }
            // D5: el cupón, igual que el premio, sólo se aplica con el SERVIDOR enfrente: nunca a la fila de reenvío.
            // D4 (Codex r1 #5): igual un descuento que pide aprobación: sin red no entra para nadie.
            val sinFila = premio != null || venta.couponCode != null || venta.pideAprobacionDeGerente
            val llave = venta.llavePagarDespues ?: "pay-later:${UUID.randomUUID()}"
            // La llave es de la venta desde ya: cualquier intento siguiente de ESTA venta la reusa (R2-2).
            _cartState.update { if (it.identidadDeVenta == venta.identidadDeVenta) it.copy(llavePagarDespues = llave) else it }
            val capturadaEn = System.currentTimeMillis()
            fun cuerpo(reenvio: Boolean) = OrderRepository.buildCreateOrderPayload(
                request = request,
                staffId = venta.selectedStaffId,
                customerId = customerId,
                orderType = venta.orderType,
                externalId = llave,
                stampRewardId = premio,
                stampRewardExpectedDiscount = venta.stampRewardCents.takeIf { it > 0 },
                // Fase 2 (hz:ca384958:D3): con un combo el SERVIDOR contesta «sólo al cobrar» en vez de «el premio cambió».
                stampRewardVersion = premio?.let { venta.pendingStampReward?.versionSiEsCombo() },
                isOfflineReplay = reenvio,
                createdAtLocal = capturadaEn.takeIf { reenvio },
                operadorId = operadorId,
            )
            val s = VentaSeparada(venta.copy(llavePagarDespues = llave), cliente, _referralCode.value, _referralValidation.value)
            val idDeLaCopia = venta.carritoGuardadoId ?: UUID.randomUUID().toString()
            val fila = com.avoqado.pos.payment.data.PayLaterRow(
                id = llave,
                venueId = venueId,
                staffId = venta.selectedStaffId,
                customerId = cliente.id,
                customerName = cliente.name,
                totalEsperadoCents = venta.totalCents,
                cuerpo = cuerpo(reenvio = true),
                // D3 r2: el id de su copia de respaldo existe desde ya y la fila lo liga (`ligaSuCopia`): si al rechazarse la
                // fila no se puede marcar ni borrar, esa copia no se vende y se retira cuando la cuenta se crea.
                carritoGuardadoId = idDeLaCopia,
                creadaEn = capturadaEn,
                // D9: la venta viaja con su fila, con el id de su copia y el cliente elegido: si el SERVIDOR rechaza el REENVÍO
                // y cierra su llave, vuelve a «Carritos guardados» (`PayLaterQueue.trasElRechazo`).
                venta = comoCarritoGuardado(venta.copy(carritoGuardadoId = idDeLaCopia, llavePagarDespues = llave), cliente.name,
                    cliente, venueId),
                operadorId = operadorId,
                operadorNombre = operadorNombre,
            )
            _pagarDespuesEnCurso.value = EnvioPagarDespues(cliente.name, venta.totalCents, deUsarPuntos = atajoEnCurso)
            // Codex A-5: la copia guardada lleva la llave y la marca de cobro iniciado ANTES de mandar nada. Con premio (sin fila
            // que la ligue) la marca además es vinculante hasta conocer el desenlace (Codex r2 #5).
            // 🔴 hz:83064746:D5 (Codex r6 #1): justo antes de mandar se vuelve a mirar: una aprobación que llegó mientras se armaba la
            // cuenta también la frena.
            cobradaEn(venta.llaveParaLaMaquina)?.let { return ResultadoPagarDespues.Error(textoVentaYaCobrada(it)) }
            val copia = venta.carritoGuardadoId
            if (copia != null && !savedCartsRepository.prepararPagarDespues(copia, llave, vinculante = sinFila)) {
                return ResultadoPagarDespues.Error(PAGAR_DESPUES_NO_SE_GUARDO)
            }
            return withContext(com.avoqado.pos.core.data.network.PasadaConSello(suSello)) {
                if (sinFila) {
                    diferirConPremio(cola, s, venueId, cuerpo(reenvio = false))
                } else {
                    diferirConFila(cola, s, fila, venueId, cuerpo(reenvio = false))
                }
            }
        } finally {
            pagarDespuesTomoLaFoto = false
            _pagarDespuesEnCurso.value = null
        }
    }

    /**
     * R3-2 con el arreglo de Codex A-3: sale del carrito EXACTAMENTE la venta capturada, por id de línea. Lo que entró mientras
     * se escribía (el lector) se queda como otra venta; si se juntó con una línea suya, se queda la diferencia. El cliente, los
     * descuentos y la nota se sueltan sólo si el carrito sigue siendo esa venta.
     */
    private fun separarDelCarrito(venta: CartState) {
        val actual = _cartState.value
        if (actual.identidadDeVenta != venta.identidadDeVenta) return
        val suyas = venta.items.associateBy { it.id }
        val quedan = actual.items.mapNotNull { linea ->
            val suya = suyas[linea.id] ?: return@mapNotNull linea
            // Lo que se queda entró después: ninguna de esas piezas fue todavía a la cocina.
            (linea.quantity - suya.quantity).takeIf { it > 0 }
                ?.let { linea.copy(id = UUID.randomUUID().toString(), quantity = it, piezasEnCocina = 0, notaEnCocina = null) }
        }
        finalizarVenta()
        if (quedan.isNotEmpty()) _cartState.update { it.copy(items = quedan) }
    }

    private suspend fun diferirConFila(
        cola: com.avoqado.pos.payment.data.PayLaterQueue,
        s: VentaSeparada,
        fila: com.avoqado.pos.payment.data.PayLaterRow,
        venueId: String,
        enLinea: String,
    ): ResultadoPagarDespues {
        val llave = fila.id
        // La marca va ANTES de escribir: el reenvío nunca ve esta fila sin ella mientras el intento vive (R7).
        cola.marcarEnCurso(llave)
        // Codex r2 #3: si la fila rechazada no se pudo sacar del reenvío, la marca se queda: este proceso no la reenvía.
        var retenida = false
        val noSeGuardo = { retenida = true; ResultadoPagarDespues.Error(PAGAR_DESPUES_NO_SE_GUARDO) }
        try {
            // Codex A-2/A-3: si la cuenta no quedó en disco, la venta nunca salió del carrito.
            if (!cola.guardar(fila)) return ResultadoPagarDespues.Error(PAGAR_DESPUES_NO_SE_GUARDO)
            separarDelCarrito(s.venta)
            return when (val d = cola.mandar(venueId, enLinea)) {
                // Aceptada (creada o por subir): su copia guardada se retira. Si el retiro no se escribe, la fila espera a
                // confirmarlo (Codex A-5) y la copia, ligada a ella, no se restaura.
                is DesenlacePagarDespues.Creada -> if (d.motivoRevision != null) {
                    if (cola.cambiar(llave) { it.copy(estado = com.avoqado.pos.payment.data.PayLaterRow.Estado.REVISAR,
                            orderId = d.orderId, totalRegistradoCents = d.totalCents, motivo = d.motivoRevision) }) {
                        cola.retirarCopia(s.venta.carritoGuardadoId)
                        ResultadoPagarDespues.Aviso(d.motivoRevision)
                    } else {
                        retenida = true
                        ResultadoPagarDespues.Error(d.motivoRevision + "\n\n" + PAGAR_DESPUES_NO_SE_GUARDO)
                    }
                } else when (val total = d.totalCents) {
                    s.venta.totalCents -> {
                        cola.cerrarAceptada(llave); folioCreado = d.orderId; numeroCreado = d.orden?.orderNumber; ResultadoPagarDespues.Creada
                    }
                    // Existe, pero no se sabe por cuánto: queda por revisar (y nunca se vuelve a crear con otra llave).
                    null -> {
                        cola.cambiar(llave) { it.copy(estado = com.avoqado.pos.payment.data.PayLaterRow.Estado.REVISAR, orderId = d.orderId) }
                        cola.retirarCopia(s.venta.carritoGuardadoId)
                        ResultadoPagarDespues.Aviso(com.avoqado.pos.payment.data.PAGAR_DESPUES_IMPORTE_DESCONOCIDO)
                    }
                    else -> {
                        cola.cerrarAceptada(llave)
                        ResultadoPagarDespues.Aviso(pagarDespuesOtroImporte(s.cliente.name, total, s.venta.totalCents))
                    }
                }
                DesenlacePagarDespues.SinRespuesta, is DesenlacePagarDespues.Pendiente -> {
                    cola.cambiar(llave) {
                        it.copy(estado = com.avoqado.pos.payment.data.PayLaterRow.Estado.PENDIENTE, intentos = it.intentos + 1)
                    }
                    cola.retirarCopia(s.venta.carritoGuardadoId)
                    ResultadoPagarDespues.Aviso(pagarDespuesGuardadaSinRed(s.cliente.name))
                }
                // Un 401 o un 4xx de la API: ESTA única petición (sin reenvíos, R2-2) no creó la cuenta.
                is DesenlacePagarDespues.SesionVencida -> ponerASalvo(cola, s, fila, venueId, d.mensaje) ?: noSeGuardo()
                is DesenlacePagarDespues.Rechazada -> conPreciosDelRechazo(s.also { recordarCitaEnOtraCuenta(it, d) }, d)
                    .let { (corregida, texto) -> ponerASalvo(cola, corregida, fila, venueId, texto) ?: noSeGuardo() }
            }
        } finally {
            if (!retenida) cola.soltar(llave)
        }
    }

    /**
     * Venta con premio (Codex r2 #4/#5): camino de hoy, sin fila. La venta y su premio se quedan en el carrito mientras se manda
     * (la pantalla está bloqueada); sólo si la cuenta se crea sale del carrito lo capturado. Si falla, no se toca nada.
     */
    private suspend fun diferirConPremio(
        cola: com.avoqado.pos.payment.data.PayLaterQueue,
        s: VentaSeparada,
        venueId: String,
        enLinea: String,
    ): ResultadoPagarDespues {
        val copia = s.venta.carritoGuardadoId
        // Tarjetas 1b: la venta sigue en el carrito y sin respuesta no se sabe si quedó creada: no se cobra con saldo (llave = venta).
        val llave = checkNotNull(s.venta.llavePagarDespues)
        marcarCreacionIncierta(s.venta.identidadDeVenta, llave)
        val d = cola.mandar(venueId, enLinea)
        if (d is DesenlacePagarDespues.Rechazada || d is DesenlacePagarDespues.SesionVencida) limpiarCreacionIncierta(llave)
        if (d !is DesenlacePagarDespues.Creada) {
            // No se creó (o, sin respuesta, no se sabe: riesgo aceptado de hoy). La copia vuelve a poderse restaurar.
            copia?.let { savedCartsRepository.soltarPagarDespues(it) }
            return ResultadoPagarDespues.Error(
                when (d) {
                    is DesenlacePagarDespues.Rechazada -> {
                        recordarCitaEnOtraCuenta(s, d)
                        if (d.cambios.isNotEmpty()) {
                            // 🔴 409 de precio: se corrige SIN congelar la venta del carrito (si sigue siendo ella) y se pide el catálogo.
                            _cartState.update {
                                if (it.identidadDeVenta == s.venta.identidadDeVenta) it.conPreciosDelServidor(d.cambios, congelar = false) else it
                            }
                            refreshProducts()
                            avisoDeCambioDePrecio(d.cambios, totalNuevoCents = _cartState.value.totalCents)
                        } else {
                            d.mensaje
                        }
                    }
                    is DesenlacePagarDespues.SesionVencida -> d.mensaje
                    else -> when {
                        s.venta.pendingStampReward != null -> PAGAR_DESPUES_PREMIO_SIN_RED
                        s.venta.couponCode != null -> PAGAR_DESPUES_CUPON_SIN_RED
                        // D4: el descuento que pide aprobación tampoco se deja en la fila sin red.
                        else -> com.avoqado.pos.payment.data.model.DESCUENTO_CON_APROBACION_SIN_RED
                    }
                },
            )
        }
        if (d.motivoRevision != null) return ResultadoPagarDespues.Error(d.motivoRevision)
        // Creada: si el retiro de su copia no se escribe, su marca vinculante la sigue bloqueando (la cuenta ya existe).
        cola.retirarCopia(copia)
        separarDelCarrito(s.venta)
        // Si el servidor no confirmó el premio como lo anunció el carrito, se DICE.
        if (s.venta.pendingStampReward != null) {
            _avisoDelPremio.value = com.avoqado.pos.payment.data.model.cobroConPremio(
                s.venta.totalCents,
                s.venta.stampRewardCents,
                d.orden?.stampReward,
            ).aviso
        }
        // Codex A-7: el premio puede salir bien y la cuenta quedar por otro importe (un extra que subió): también se dice.
        return when (val total = d.totalCents) {
            s.venta.totalCents -> ResultadoPagarDespues.Creada
            null -> ResultadoPagarDespues.Aviso(com.avoqado.pos.payment.data.PAGAR_DESPUES_IMPORTE_DESCONOCIDO)
            else -> ResultadoPagarDespues.Aviso(pagarDespuesOtroImporte(s.cliente.name, total, s.venta.totalCents))
        }
    }

    /** 🔴 409 de precio: no se creó. Se corrige SIN congelar (el reintento lleva el % recalculado) y se pide el catálogo. */
    private fun conPreciosDelRechazo(s: VentaSeparada, d: DesenlacePagarDespues.Rechazada): Pair<VentaSeparada, String> {
        if (d.cambios.isEmpty()) return s to d.mensaje
        val corregida = s.venta.conPreciosDelServidor(d.cambios, congelar = false)
        refreshProducts()
        return s.copy(venta = corregida) to avisoDeCambioDePrecio(d.cambios, totalNuevoCents = corregida.totalCents)
    }

    /**
     * La venta no se dejó para después: vuelve al carrito o a «Carritos guardados». 🔴 Codex A-4: primero su fila sale del
     * reenvío (RECUPERAR; nunca se manda, como venta sin red se saltaría el rechazo de precio).
     *
     * 🔴 D3 (Codex r1/r2; tabla en `.superpowers/sdd/2026-10-29-d3-pagar-despues/tabla-de-casos.md`): nada se borra hasta que
     * su reemplazo en disco está confirmado. 1) Su captura (el id que la fila ya liga) va a «Carritos guardados»; si no se
     * puede, la fila se queda como está. 2) Sale la fila; si no se borra, copia y fila quedan ligadas: una RECUPERAR la
     * traslada el mantenimiento sobre esa misma copia; una EN_VUELO (la marca falló) la retira al crearse la cuenta. 3) Sólo
     * sin fila y con el carrito libre, vuelve LIGADA a su copia, como un carrito restaurado.
     *
     * null = la fila sigue EN_VUELO (ni la marca ni el borrado se confirmaron): la venta NO vuelve y quien llama retiene la
     * marca para que este proceso no la reenvíe.
     */
    private suspend fun ponerASalvo(
        cola: com.avoqado.pos.payment.data.PayLaterQueue,
        s: VentaSeparada,
        fila: com.avoqado.pos.payment.data.PayLaterRow,
        venueId: String,
        motivo: String,
    ): ResultadoPagarDespues.Error? {
        // D8: con la sucursal del intento, no la de ahora: la respuesta pudo llegar después de cambiar de sucursal.
        // hz:0fd37c8c:D1 (Codex r2 #2): con el motivo, para que «Carritos guardados» diga por qué volvió.
        val captura = comoCarritoGuardado(s.venta.copy(carritoGuardadoId = fila.carritoGuardadoId), s.cliente.name, s.cliente, venueId)
            .copy(motivoPagarDespues = motivo)
        val recuperable = cola.cambiar(fila.id) {
            it.copy(estado = com.avoqado.pos.payment.data.PayLaterRow.Estado.RECUPERAR, motivo = motivo, venta = captura)
        }
        if (!savedCartsRepository.saveCart(captura)) {
            return if (recuperable) ResultadoPagarDespues.Error(pagarDespuesNiGuardada(s.cliente.name)) else null
        }
        if (!cola.borrar(fila.id)) {
            return if (recuperable) ResultadoPagarDespues.Error(pagarDespuesACarritosGuardados(s.cliente.name)) else null
        }
        if (!carritoLibrePara(venueId)) return ResultadoPagarDespues.Error(pagarDespuesACarritosGuardados(s.cliente.name))
        val ligada = s.venta.copy(carritoGuardadoId = captura.id, vinoDeCarritoGuardado = true)
        return ResultadoPagarDespues.Error(volverAlCarrito(s, ligada, motivo))
    }

    /**
     * hz:0fd37c8c:D1 (Codex r2 #3): la cita que «Pagar después» supo que se cobra en otra cuenta. «¿Vaciar carrito?» la usa como la del
     * cobro (`PaymentFlowViewModel.citaEnOtraCuenta`): no dice que la clase queda SIN cobro. Sólo cuenta para su misma reserva.
     */
    private val _citaEnOtraCuenta = MutableStateFlow<Pair<String, com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CitaEnOtraCuenta>?>(null)

    /** El aviso, sólo si es de ESTA venta (Codex r3 #3): otra venta con la misma reserva (otra inscripción, un carrito restaurado) no lo hereda. */
    fun citaEnOtraCuentaDe(venta: CartState): com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CitaEnOtraCuenta? =
        _citaEnOtraCuenta.value?.takeIf { it.first == venta.identidadDeVenta }?.second

    /**
     * El último rechazo DE LA CITA manda (Codex r4): si ya no dice «otra cuenta» (la cancelaron y ahora cambió de personas; el SERVIDOR
     * sólo contesta eso si la cita no tiene cuenta viva), el aviso viejo se borra. Un rechazo de otra cosa (un extra que ya no existe,
     * precios) no dice nada de la cita: el aviso se queda (Codex r5).
     */
    private fun recordarCitaEnOtraCuenta(s: VentaSeparada, d: DesenlacePagarDespues.Rechazada) {
        if (!com.avoqado.pos.payment.presentation.PaymentFlowViewModel.esRechazoDeLaCita(d.codigo)) return
        val reserva = s.venta.reservationId?.takeIf { it.isNotBlank() }
        _citaEnOtraCuenta.value = if (reserva != null && com.avoqado.pos.payment.presentation.PaymentFlowViewModel.seCobraEnOtraCuenta(d.codigo)) {
            s.venta.identidadDeVenta to com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CitaEnOtraCuenta(reserva, d.mensaje)
        } else {
            null
        }
    }

    /** Vuelve al carrito libre, en la misma sucursal, sin mezclarse con otra (R3-2). */
    private fun carritoLibrePara(venueId: String) =
        _cartState.value.isEmpty && _selectedCustomer.value == null && secureStorage.venueId == venueId

    private fun volverAlCarrito(s: VentaSeparada, venta: CartState, motivo: String): String {
        // Directo y en este orden: `setSelectedCustomer` le quitaría el premio a la venta que vuelve.
        _selectedCustomer.value = s.cliente
        _cartState.value = venta
        tarjetaDelReferido(s.referralCode, s.referralValidation)
        return motivo
    }

    /** Codex código POS r7 #1: la venta [identidad] mandó un cobro con tarjeta a la terminal; desde aquí la máquina nunca la cobra. */
    fun marcarIntentoConTarjeta(identidad: String) {
        _cartState.update { if (it.identidadDeVenta == identidad) it.copy(intentoConTarjeta = true) else it }
    }

    fun marcarCreacionIncierta(identidad: String, externalId: String) {
        // Rumbo A (A5): el alta salió con esta cotización; si vuelve un «no», el siguiente «Cobrar» cotiza otra vez.
        _cartState.update { if (it.identidadDeVenta == identidad) it.copy(creacionIncierta = externalId, cotizacionDelCombo = null) else it }
    }
    fun limpiarCreacionIncierta(externalId: String) {
        _cartState.update { if (it.creacionIncierta == externalId) it.copy(creacionIncierta = null) else it }
    }
    fun fotoDeLaVenta(): com.avoqado.pos.giftcards.domain.FotoDeLaVenta = _cartState.value.aFoto(_selectedCustomer.value)
    private val duenosDeLaFoto = mutableMapOf<Any, Triple<() -> Boolean, () -> Boolean, () -> Unit>>()
    /** Devuelve desuscripción y permiso para iniciar dinero sin competir con otro dueño de esta venta. */
    fun observarRestauracionDeFoto(puedeRestaurar: () -> Boolean, puedeEmpezarOtroCobro: () -> Boolean, invalidar: () -> Unit): Pair<() -> Unit, () -> Boolean> {
        val dueno = Any()
        duenosDeLaFoto[dueno] = Triple(puedeRestaurar, puedeEmpezarOtroCobro, invalidar)
        return { duenosDeLaFoto.remove(dueno); Unit } to {
            duenosDeLaFoto.all { (otro, callbacks) -> otro === dueno || callbacks.second() }
        }
    }

    /** El «restaurarVenta» del propio cobro (un rechazo del saldo devuelve su foto al carrito): pasa con el cobro abierto. */
    fun restaurarFotoDelCobro(foto: com.avoqado.pos.giftcards.domain.FotoDeLaVenta): Boolean = delCobro { restaurarFoto(foto) }

    fun restaurarFoto(foto: com.avoqado.pos.giftcards.domain.FotoDeLaVenta): Boolean {
        // D9 (Codex r1 #11): «Venta por recuperar» puede ofrecer otra venta con el recibo abierto; sólo el cobro trae su foto.
        if (cobroLoImpide()) return false
        if (!_cartState.value.isEmpty) return false
        val duenos = duenosDeLaFoto.values.toList()
        if (duenos.any { !it.first() }) return false
        duenos.forEach { it.third() }
        // El cliente primero (sus efectos tocan el carrito vacío de ahora) y luego la venta tal como era: marca, PIN y «quitados» (D2).
        setSelectedCustomer(foto.clienteId, foto.clienteNombre, foto.clienteDescuento, foto.clienteGrupoId)
        // D19 (Codex r7 #5): como «Carritos guardados», la venta que vuelve toma el mínimo que la caja ya conoce.
        // D19 (Codex r8 #2): sólo una foto de la app de antes toma el mínimo del catálogo; la de esta versión vuelve tal cual (D13).
        _cartState.value = foto.aCartState().let { if (foto.minimoConocido) it else it.conMinimoDelCatalogo(discountsRepository.discounts.value) }
        // hz:f0195707:D2: con su código vuelve la tarjeta «Referido por …», para que se vea y se pueda quitar. Sin él, la tarjeta queda
        // vacía: la que hubiera en pantalla era de otra venta (Codex r1 #6).
        tarjetaDelReferido(
            foto.referido?.codigo.orEmpty(),
            foto.referido?.let { ReferralCaptureUiState.Valid(it.nombre, it.porcentaje) } ?: ReferralCaptureUiState.Idle,
        )
        _pendingSplitOrder.value = null
        return true
    }
    fun cuentaLigada(): String? = _pendingSplitOrder.value?.orderId

    /**
     * 🔴 hz:77a30fe8:D8: la sucursal de lo que está en pantalla, también cuando la sesión se acaba de cerrar y ya no tiene. Sin esto, al
     * guardar por un cierre forzado una venta con su pago con saldo por recuperar parecía libre y se podía volver a cobrar.
     */
    private val sucursalDeLaVenta: String? get() = secureStorage.venueId ?: savedCartsRepository.sucursal

    fun bloqueoDeEntrega(): String? = com.avoqado.pos.giftcards.domain.SolicitudesDeTarjeta.reservas(secureStorage.giftCardRequestsJson)
        .takeIf { rows -> rows.any { it.venueId == sucursalDeLaVenta } }
        ?.let { com.avoqado.pos.giftcards.domain.TextosDeTarjetas.NO_SE_PUDO_RECUPERAR }

    /**
     * hz:1c2e2347:D2 (Codex r2): una membresía en el carrito sin `creditPacks:sell` (un carrito guardado por otra persona, o que siguió
     * tras «Cambiar usuario») no llega al cobro: se cobraría y su entrega (`credit-packs/:packId/sell`) quedaría por revisar.
     */
    fun bloqueoPorMembresia(): String? = MEMBRESIA_SIN_PERMISO_DE_VENDER.takeIf {
        hasCreditPack && !com.avoqado.pos.core.domain.RoleManager(secureStorage).canVenderPaquetes
    }

    fun getCartForPayment(): CartState = _cartState.value
}

/**
 * Rumbo A (hz:ca384958:D3), A3c: «Usar sin …» aceptado vale sólo para las entradas de SU cotización. Cualquier cambio de la venta lo borra
 * (la cotización se queda: si el cambio se deshace vuelve a valer, pero sin «Usar sin …»). Una nota o la pestaña no lo tocan.
 */
internal fun sinUsarSinVencido(s: CartState): CartState {
    val c = s.cotizacionDelCombo?.takeIf { it.usarSinAceptado } ?: return s
    return if (s.cotizacionVigente != null) s else s.copy(cotizacionDelCombo = c.copy(usarSinAceptado = false))
}

/**
 * hz:ca384958:D3: la categoría de cada renglón de producto es la del catálogo vivo de la caja, como la lee la cuadrícula (la que le
 * faltaba o la que el DUEÑO cambió después de agregarlo). Un producto que el catálogo no trae conserva lo que tenga.
 * ponytail: busca cada renglón en la lista del catálogo en cada escritura; con un índice por id si el carrito se siente lento.
 */
internal fun CartState.conCategoriaDelCatalogo(catalogo: List<com.avoqado.pos.pos.data.model.Product>): CartState {
    var cambio = false
    val renglones = items.map { item ->
        val productId = (item.type as? CartItemType.ProductItem)?.productId ?: return@map item
        val producto = catalogo.firstOrNull { it.id == productId } ?: return@map item
        val categoria = producto.categoryId ?: producto.category?.id ?: item.categoryId
        if (item.categoryId == categoria) return@map item
        cambio = true
        item.copy(categoryId = categoria)
    }
    return if (cambio) copy(items = renglones) else this
}

/** El carrito con [completar] y [sinUsarSinVencido] en cada escritura (`value =`, `update {}` y `compareAndSet`). */
private fun MutableStateFlow<CartState>.normalizado(completar: (CartState) -> CartState): MutableStateFlow<CartState> =
    CarritoNormalizado(this, completar)

private class CarritoNormalizado(
    private val real: MutableStateFlow<CartState>,
    private val completar: (CartState) -> CartState,
) : MutableStateFlow<CartState> by real {
    private fun normalizar(v: CartState): CartState = sinUsarSinVencido(completar(v))
    override var value: CartState
        get() = real.value
        set(v) { real.value = normalizar(v) }
    override fun compareAndSet(expect: CartState, update: CartState): Boolean = real.compareAndSet(expect, normalizar(update))
    override suspend fun emit(value: CartState) = real.emit(normalizar(value))
    override fun tryEmit(value: CartState): Boolean = real.tryEmit(normalizar(value))
}

/** «Usar sin …» tal como lo enseñó la ventana: se aplica sólo si al confirmar [cotizacion] sigue siendo la vigente. */
data class ConfirmacionSinPartes(
    val cotizacion: com.avoqado.pos.loyalty.data.CotizacionDelCombo,
    /** «¿El cliente quiere usar su premio sin Limonada?» */
    val pregunta: String,
    /** «Se regala Gel ($80.00) y el premio se gasta.» */
    val detalle: String,
    /** El botón que confirma: «Usar sin Limonada». */
    val boton: String,
)

/** «El premio combo se usa al cobrar…»: «Pagar después» y «Usar puntos» llevan la venta sin el combo (r5 #5). */
const val PREMIO_COMBO_SOLO_AL_COBRAR = "El premio combo se usa al cobrar: cóbralo ahora o guárdalo para otra visita"

