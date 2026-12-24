package com.avoqado.pos.onlineorders.domain

import java.time.Instant

/** Estados del pedido en línea según el SERVIDOR; lo que no conocemos es [UNKNOWN] (nunca una excepción). */
enum class OnlineOrderStatus {
    PENDING_ACCEPTANCE, ACCEPTED, READY, COMPLETED, REJECTED, EXPIRED, CANCELLED_BY_CUSTOMER, CANCELLED_BY_STAFF, UNKNOWN;

    companion object {
        fun from(raw: String?): OnlineOrderStatus =
            entries.firstOrNull { it != UNKNOWN && it.name == raw?.trim() } ?: UNKNOWN
    }
}

data class OnlineOrderModifier(val name: String, val quantity: Int)

data class OnlineOrderItem(
    val productId: String?,
    val categoryId: String?,
    val name: String,
    val quantity: Int,
    val note: String?,
    val modifiers: List<OnlineOrderModifier>,
    /** Sólo en un paquete de clases: se cobra y se ve en el pedido, pero la cocina no lo prepara (hz:3a184f5b:D7). */
    val creditPackId: String? = null,
)

/** Dinero en centavos enteros: la bandeja manda pesos y se convierten con decimal exacto. */
data class OnlineOrder(
    val orderId: String,
    val onlineOrderId: String,
    val orderNumber: String,
    val status: OnlineOrderStatus,
    val paymentMode: String,
    val paymentStatus: String,
    val customerName: String?,
    val customerPhone: String?,
    val note: String?,
    val createdAt: Instant,
    val acceptDeadlineAt: Instant?,
    val estimatedReadyAt: Instant?,
    val totalCents: Long,
    val remainingCents: Long,
    val needsPrint: Boolean,
    val items: List<OnlineOrderItem>,
    /** Pedido pagado con tarjeta (`CARD_ONLINE`): `AUTHORIZED` (apartada) | `CONFIRMING` (el banco confirma) | null. Un servidor viejo no lo manda. */
    val cardStatus: String? = null,
    /** `card.status` del servidor (p. ej. `CAPTURED`); null si no hay tarjeta o el servidor es viejo. */
    val cardChargeStatus: String? = null,
    /** Motivo recibido del cierre: `OUT_OF_ITEMS` | `CLOSED` | `TOO_BUSY` | `OTHER` | `PAYMENT_FAILED`; null si no hay. */
    val rejectReason: String? = null,
    /** Tienda híbrida: `false` = folio que se paga en caja (nadie lo acepta); null = el servidor es viejo y no lo manda. */
    val requiresAcceptance: Boolean? = null,
    /** De dónde pidió la clienta (p. ej. `QR`, `WEB`); null si el servidor es viejo. */
    val channel: String? = null,
    /** R67: cuándo quedó pagado un folio de «Por entregar» («Pagado a las HH:MM»); null si el SERVIDOR no lo manda. */
    val paidAt: Instant? = null,
    /** Parte 2 (S14): de qué clienta es la cuenta; null sin cuenta o con un SERVIDOR viejo. Nunca su contacto. */
    val cliente: ClienteDelFolio? = null,
    /** Parte 2 (S14): los beneficios ya aplicados a la cuenta (hasta 10, en el orden en que se aplicaron). */
    val beneficios: List<BeneficioDelFolio> = emptyList(),
    /** Parte 2 (S14): cuántos trae la cuenta en total; si pasa de [beneficios], la tarjeta dice «y N más». */
    val beneficiosTotal: Int = 0,
    /** D661 · R2-2 (task-4-report, «Contract»): el cierre del día lo marcó «No lo recogió»; null = no, o SERVIDOR viejo. */
    val notPickedUpAt: java.time.Instant? = null,
    /** D661 · R2-2: «Devolviendo…» (la devolución está apartada; no se entrega). */
    val refundRequestedAt: java.time.Instant? = null,
    /** D661 · R2-2: «Devuelto». */
    val refundedAt: java.time.Instant? = null,
    /** hz:a5bfc2b4:D1: la clienta lo pidió para cuando termine su clase; `false` con un SERVIDOR viejo. */
    val esDeSalida: Boolean = false,
    /** hz:a5bfc2b4:D1: para qué salida es. null si no es de salida, si su clase se canceló o si su hora no se entiende. */
    val salida: SalidaDeClase? = null,
)

/**
 * hz:a5bfc2b4:D1: la salida de una clase, para la que se aparta un pedido. [hora] = cuándo termina la clase; [sale] = a qué hora se manda
 * a preparar solo: viene únicamente mientras espera, ya pagado (y no si se devolvió completa: ésa ya no se prepara). [prepararA] = a qué hora se
 * prepararía uno que está por pagar: con el SERVIDOR al día no espera nada; sirve si se cobra aquí sin red. null con un SERVIDOR viejo.
 */
data class SalidaDeClase(val hora: Instant, val clase: String? = null, val sale: Instant? = null, val prepararA: Instant? = null)

/** Parte 2 (S14): la clienta de la cuenta, con su nombre corto del SERVIDOR («Ana L.»). */
data class ClienteDelFolio(val id: String, val nombre: String)

/** Parte 2 (S14): una fila de descuento de la cuenta (premio, cupón, puntos, automático), en centavos. */
data class BeneficioDelFolio(val nombre: String, val montoCents: Long)

/**
 * Lo que dice el servidor al tocar «Cobrar»: el saldo (lo único que mueve dinero) y el precio de cada producto del pedido, que
 * sólo sirve para enseñar «Ver productos». [precios] es null si ya hubo un pago o si algún producto no se pudo leer completo:
 * el saldo vale igual. Tienda híbrida (A3): [estadoDeLaCuenta] (`Order.status`; `CANCELLED` = el folio venció o lo cancelaron)
 * y [pagadoA] (el último cobro que entró) dicen, al releer un folio, si ya no se puede cobrar o si otra caja ya lo cobró.
 */
data class SaldoDelPedido(
    val saldoCents: Long,
    val precios: List<PrecioDeRenglon>? = null,
    val estadoDeLaCuenta: String? = null,
    val pagadoA: Instant? = null,
    /** D13: los ids de los pagos COMPLETADOS que trajo esta MISMA respuesta (lo que [saldoCents] ya cuenta). null = no vino la lista. */
    val pagos: Set<String>? = null,
    /** hz:86fd7984:D2: la clienta ligada a la cuenta (null = ninguna): el recibo del cobro la enseña en vez de «Agregar cliente». */
    val cliente: ClienteDelFolio? = null,
)

/**
 * Un producto del detalle del pedido: nombre guardado, cantidad, lo que cobra el renglón entero (con extras) en centavos, y su
 * nota y extras de AHORA (para no enseñar los de una bandeja vieja si otra caja los cambió).
 */
data class PrecioDeRenglon(
    val name: String,
    val quantity: Int,
    val totalCents: Long,
    val note: String? = null,
    val modifierNames: List<String> = emptyList(),
)

/** [pending] y [active] vienen en TODA respuesta (conteos exactos del servidor, aunque la lista sea de otro filtro). */
data class Inbox(
    val serverTime: Instant,
    val pending: Int,
    val active: Int,
    val done: Int,
    val orders: List<OnlineOrder>,
    val storeOff: Boolean,
    val truncated: Boolean,
    val nextCursor: String?,
    /**
     * D662: la tienda se pausó sola (2 pedidos seguidos sin aceptar) y sigue así hasta «Reanudar». `null` = esta respuesta no trae el
     * estado de la tienda (el SERVIDOR no lo pudo leer): se conserva lo último que se supo. Un servidor viejo trae `store` sin el campo
     * ⇒ `false` (no tiene pausa sola).
     */
    val autoPaused: Boolean? = false,
)

/**
 * Rappi 2b: un pedido de plataforma que el negocio cobra en EFECTIVO con su repartidor («Rappi · por cobrar»). Centavos enteros tal
 * como los manda `GET online-orders/delivery-cash`; [remainingBalanceCents] = venta + propina + lo de la plataforma.
 */
data class PedidoPorCobrar(
    val orderId: String,
    val orderNumber: String,
    val provider: String,
    val customerName: String?,
    val createdAt: Instant,
    val remainingBalanceCents: Long,
    val saleCents: Long,
    val tipCents: Long,
    val thirdPartyCents: Long,
    val thirdPartyLabel: String,
)

/** [disponible] = `false` si el servidor no tiene la ruta (404) o la persona no puede leerla (403): la sección no sale. */
data class ListaPorCobrar(
    val pedidos: List<PedidoPorCobrar>,
    val total: Int,
    val truncated: Boolean,
    val nextCursor: String?,
    val disponible: Boolean = true,
)

/** Conteos exactos del servidor de «Por pagar» y «Por entregar» (no los de la página leída). */
data class ConteosPorPagar(
    val toPay: Int,
    val toDeliver: Int,
    /** «Se prepara al llegar»: guardados sin vencer. Con servidor viejo, 0. */
    val alLlegar: Int = 0,
    /** Sólo con búsqueda (`q`): cuántos guardados coinciden en el servidor. */
    val alLlegarCoincidencias: Int? = null,
    /** hz:a5bfc2b4:D1: de los de [toDeliver], cuántos esperan la hora de su salida (los que traen `salida`). Con servidor viejo, 0. */
    val enEspera: Int = 0,
)

/** Cursores de «Cargar más» por sección; null = no hay más. */
data class CursoresPorPagar(val toPay: String?, val toDeliver: String?, val alLlegar: String? = null)

/**
 * Un renglón de «Se prepara al llegar». Qué es lo decide [orderId], nunca [pagado]:
 * - sin él, un guardado ([guardadoId]): se pidió antes de abrir caja y todavía no es cuenta; nace al tocar «Ya llegó».
 * - con él (hz:be9ff982:D1), uno que la clienta ya pagó con tarjeta en línea: ya es cuenta y no hay nada que cobrar. «Ya llegó» sólo lo
 *   manda a prepararse. No tiene [guardadoId], así que ni el cobro ni «Cancelar pedido», que lo necesitan, lo alcanzan.
 */
data class GuardadoParaCaja(
    val guardadoId: String?,
    val folio: String,
    val nombre: String?,
    val totalCents: Long,
    val renglones: List<RenglonDeGuardado>,
    val valeHasta: Instant?,
    val abrimos: Instant?,
    val createdAt: Instant?,
    val desenlace: DesenlaceDeGuardado?,
    /** hz:a5bfc2b4:D1: para qué salida lo pidió; null en los de siempre (y con un SERVIDOR viejo). */
    val salida: SalidaDeClase? = null,
    /** hz:be9ff982:D1: la cuenta de uno ya pagado en línea; null en un guardado (y con un SERVIDOR viejo). */
    val orderId: String? = null,
    /** El cargo ya se cobró. `false` con [orderId] = el banco todavía lo está confirmando. */
    val pagado: Boolean = false,
) {
    /** La llave del renglón, armada como la del SERVIDOR: dos con el mismo folio no se confunden. */
    val clave: String get() = if (orderId != null) "p:$orderId" else "g:$guardadoId"
}

/** [nombre] nulo = el producto ya no está en el catálogo; los extras sin nombre se omiten al leer. */
data class RenglonDeGuardado(val nombre: String?, val cantidad: Int, val nota: String?, val extras: List<Pair<String, Int>>)

enum class DesenlaceDeGuardado { VENCIDO, CANCELADO }

/** Lo que contestó «Ya llegó» (el SERVIDOR contesta 200 con un `outcome` para todo desenlace). Cada caso tiene su texto fijo. */
sealed interface ResultadoYaLlego {
    /**
     * `OK` sin pagar · `YA_LLEGO` + `POR_PAGAR`: la cuenta existe y se cobra. Permisos 4e-1 (hz:1c2e2347:D7): [puedeCobrar] es lo que
     * dijo el SERVIDOR sobre esta caja cuando el «Ya llegó» fue con el PIN del gerente; null = no lo dijo (sin PIN, o un SERVIDOR viejo).
     */
    data class Cobrar(val orderId: String, val folio: String, val puedeCobrar: Boolean? = null) : ResultadoYaLlego
    /** `OK` pagado ([enCero]: total en $0) · `YA_LLEGO` + `POR_ENTREGAR`. */
    data class Entregar(val orderId: String, val folio: String, val enCero: Boolean) : ResultadoYaLlego
    /**
     * hz:a5bfc2b4:D1 (`EN_ESPERA`): ya está pagado y es para la salida de su clase. Se prepara solo a las [sale] (null si esa hora no se
     * entiende): ni se cobra ni se entrega todavía.
     */
    data class EnEspera(val sale: Instant?) : ResultadoYaLlego
    data object YaEntregado : ResultadoYaLlego
    data object SeCancelo : ResultadoYaLlego
    data object Vencido : ResultadoYaLlego
    /** [antes]/[ahora] en pesos tal como llegaron (texto, nunca `Double`): [ahora] vuelve como `totalAceptado`. */
    data class CambioDeTotal(val antes: String, val ahora: String, val quitar: List<String>, val fichaInactiva: Boolean) : ResultadoYaLlego
    data class NoDisponible(val productos: List<String>) : ResultadoYaLlego
    data object NoSePuede : ResultadoYaLlego
    /** Un `outcome` que esta versión no conoce: la cuenta pudo nacer, nunca se invita a cobrarlo como venta nueva. */
    data object Desconocido : ResultadoYaLlego
    data object YaNoEsta : ResultadoYaLlego
    /** Sin red, tiempo agotado, 5xx o cuerpo ilegible: no se sabe si llegó. */
    data object SinRespuesta : ResultadoYaLlego
    data object SinPermiso : ResultadoYaLlego
    data class Rechazo(val mensaje: String) : ResultadoYaLlego
    /** Permisos 4e-1 (hz:1c2e2347:D7): `403 AUTORIZACION_NO_SIRVE`, con el texto del SERVIDOR: hay que pedir el PIN otra vez. */
    data class NoSirveElPin(val texto: String) : ResultadoYaLlego
}

/**
 * hz:be9ff982:D1: lo que contestó «Ya llegó» de uno ya pagado en línea. 🔴 A propósito es otro tipo y no tiene un caso «cobrar»: conteste
 * lo que conteste el SERVIDOR, un pagado no puede terminar en la pantalla de cobro.
 */
sealed interface ResultadoYaLlegoPagado {
    /** Está pagado y ya se mandó a preparar (ahora, o antes en otra caja). */
    data object Entregar : ResultadoYaLlegoPagado
    data object YaEntregado : ResultadoYaLlegoPagado
    data object SeCancelo : ResultadoYaLlegoPagado
    /** Pasó su hora: el dueño lo resuelve en el panel. */
    data object Vencido : ResultadoYaLlegoPagado
    /** El banco todavía no contesta: se puede volver a tocar. */
    data object ConfirmandoPago : ResultadoYaLlegoPagado
    /** `409 PAYMENT_REQUIRED`: a la cuenta le falta un pago. [mensaje] es el del SERVIDOR y se enseña tal cual. */
    data class FaltaUnPago(val mensaje: String) : ResultadoYaLlegoPagado
    data object YaNoEsta : ResultadoYaLlegoPagado
    /** Algo que esta versión no conoce (también un `POR_PAGAR`, que no puede ser): nunca se invita a cobrarlo. */
    data object Desconocido : ResultadoYaLlegoPagado
    /** Sin red, tiempo agotado, 5xx o cuerpo ilegible: no se sabe si llegó; otro toque es seguro. */
    data object SinRespuesta : ResultadoYaLlegoPagado
    data object SinPermiso : ResultadoYaLlegoPagado
    data object Rechazo : ResultadoYaLlegoPagado
    /** `403 AUTORIZACION_NO_SIRVE`, con el texto del SERVIDOR: hay que pedir el PIN otra vez. */
    data class NoSirveElPin(val texto: String) : ResultadoYaLlegoPagado
}

/** Permisos 4e-1 (hz:1c2e2347:D7): [NO_SIRVE_EL_PIN] = `403 AUTORIZACION_NO_SIRVE` (el texto lo pone la pantalla). */
enum class ResultadoCancelarGuardado {
    CANCELADO, CANCELADO_POR_CLIENTA, YA_LLEGO, VENCIDO, YA_NO_ESTA, SIN_RESPUESTA, SIN_PERMISO, RECHAZO, NO_SIRVE_EL_PIN,
}

/**
 * Tienda híbrida: folios que se pagan en caja ([porPagar], con [OnlineOrder.remainingCents] = «Falta $X» y
 * [OnlineOrder.acceptDeadlineAt] = vencimiento) y los ya pagados que esperan entrega ([porEntregar]).
 * [disponible] = `false` si el servidor no tiene la ruta (404) o la persona no puede leerla (403): la sección no sale.
 * [guardadoHaceMin] sólo viene de `porPagarGuardado()` («de hace N min»); en una lectura en vivo es null.
 */
data class ListaPorPagar(
    val disponible: Boolean,
    val showTile: Boolean,
    val pollSeconds: Int,
    val counts: ConteosPorPagar,
    val porPagar: List<OnlineOrder>,
    val porEntregar: List<OnlineOrder>,
    val nextCursors: CursoresPorPagar,
    val guardadoHaceMin: Long? = null,
    /** «Se prepara al llegar»: vacía con un servidor viejo. */
    val alLlegar: List<GuardadoParaCaja> = emptyList(),
    /**
     * R101: lo escondido tras una acción confirmada, guardado en la MISMA copia que la lista (sólo lo trae `porPagarGuardado()`): al
     * reiniciar no vuelven botones viejos.
     */
    val ocultos: Map<String, HuellaDeFolio> = emptyMap(),
    /**
     * R101: la página 1 de esta lectura YA es la copia guardada en el aparato (`false` si no se pudo escribir). Sólo así una marca de
     * tarjeta puede soltarse: no queda detrás una copia vieja con el saldo de antes del pago.
     */
    val copiaGuardada: Boolean = true,
    /**
     * R102: esta lectura se PIDIÓ antes que la que dejó la copia guardada (llegó tarde). Se descarta: no guarda, no suelta marcas, no
     * arrastra lo escondido y no reemplaza ninguna lista más nueva en memoria.
     */
    val masViejaQueLaCopia: Boolean = false,
    /**
     * W-1: el número de la lectura de la página 1 (R102, tomado antes de la red en el repositorio único); en la copia guardada, el de la
     * lectura que la dejó (0 tras reiniciar). Más alto = más nuevo. La pantalla lo compara con la copia: sin red se queda con la más
     * nueva de las dos, que es la que usa «Cobrar».
     */
    val numero: Long = 0L,
    /**
     * D661: pedidos pagados con tarjeta en línea en «No, entran solos» que esperan que una caja los abra (abrir = cobrar). Lista propia
     * del servidor (tope 50, del más viejo al más nuevo), independiente de la sección y del cursor. Un servidor viejo no la manda.
     */
    val tarjetasPorAbrir: List<TarjetaPorAbrir> = emptyList(),
    /** D661: pedidos ya cobrados cuya comanda falta (últimas 24 h, tope 50); también los que el cierre del día ya cerró. */
    val comandasPorImprimir: List<ComandaPorImprimir> = emptyList(),
    /**
     * hz:a5bfc2b4:D1: a qué hora se prepara solo el más próximo de los pedidos de salida que esperan en el negocio. null = ninguno espera, un
     * servidor viejo o una hora que no se entiende. Con ella el aparato que imprime no se duerme (`VigilanteDePedidosEnLinea.noSeDuerme`).
     */
    val proximaSalida: Instant? = null,
    /**
     * hz:a5bfc2b4:D1: qué hora era en el SERVIDOR al contestar. Con ella la `sale` de cada pedido pasa al reloj de la caja, que puede ir adelantado
     * o atrasado.
     */
    val horaDelServidor: Instant? = null,
)

/**
 * D661: un pedido pagado con tarjeta en línea en «No, entran solos»: el dinero está APARTADO y se cobra cuando una caja lo abre. El total
 * llega en PESOS y aquí va en centavos exactos. [cobrando] = otra caja lo está cobrando en este momento: no se abre otra vez.
 */
data class TarjetaPorAbrir(
    val orderId: String,
    val orderNumber: String,
    val customerName: String?,
    val totalCents: Long,
    val createdAt: Instant,
    val cobrando: Boolean,
)

/** D661: un pedido cobrado cuya comanda todavía no sale. Sus renglones salen de «Por entregar» o de leer ESE pedido. */
data class ComandaPorImprimir(val orderId: String, val orderNumber: String)

/**
 * Lo que contestó el reclamo de la comanda. [reclamado] = este aparato la imprime. [posibleRepetida] (Ruling 9): el reclamo se concedió
 * sobre otro que venció sin confirmarse, así que el papel pudo haber salido ya: la comanda dice arriba «POSIBLE REPETIDA».
 */
data class ReclamoDeImpresion(
    val reclamado: Boolean,
    val posibleRepetida: Boolean = false,
    /** Permisos 4e-1 (hz:1c2e2347:D7): el reclamo fue con el PIN del gerente y el SERVIDOR dijo `AUTORIZACION_NO_SIRVE`. */
    val pinNoSirve: Boolean = false,
)

/**
 * Permisos 4e-1 (hz:1c2e2347:D7): cómo terminó confirmar una comanda reclamada con el PIN del gerente. [NO_QUEDO] = el SERVIDOR contestó que
 * no (ya estaba sellada, la tiene otro aparato o un 4xx); [SIN_CONFIRMAR] = no contestó (sin red o 5xx); [PIN_NO_SIRVE] =
 * `403 AUTORIZACION_NO_SIRVE`.
 */
enum class ConfirmacionDeComanda { CONFIRMADA, NO_QUEDO, SIN_CONFIRMAR, PIN_NO_SIRVE }

/**
 * R100/R101 (Codex r2 #3): cómo se veía un folio ANTES de una acción: su sección (`toPay`/`toDeliver`), su estado y lo que falta.
 * hz:a5bfc2b4:D1: [quedo] = el estado en que quedó uno que se adelantó con «Preparar ya». Ése no se esconde: mientras la lista lo siga
 * trayendo esperando su hora se ve así, ya suelto (escondido, sin red no lo vería nadie). null = se esconde.
 */
data class HuellaDeFolio(val seccion: String, val status: OnlineOrderStatus, val remainingCents: Long, val quedo: OnlineOrderStatus? = null)

sealed interface AccionResultado {
    data object Hecho : AccionResultado
    data class YaNoDisponible(val status: OnlineOrderStatus) : AccionResultado
    data object SinConexion : AccionResultado
    /** `409 ONLINE_ORDER_CONFIRMING_PAYMENT`: el banco aún confirma el pago; no es error rojo. */
    data class ConfirmandoPago(val mensaje: String) : AccionResultado
    data class Error(val mensaje: String) : AccionResultado {
        /** hz:a5bfc2b4:D1: falló sin decir si se aplicó (408, 429, 5xx, o un 403: habla del permiso). Va en el cuerpo: no cuenta para `equals`. */
        var sinSaber: Boolean = false
            internal set
    }
    /** Permisos 4e-1 (hz:1c2e2347:D7): `403 AUTORIZACION_NO_SIRVE`, con el texto del SERVIDOR: hay que pedir el PIN otra vez. */
    data class PinNoSirve(val texto: String) : AccionResultado
}

/**
 * hz:a5bfc2b4:D1: el SERVIDOR contestó que no se hizo. Sin respuesta, o con una que no lo dice, pudo haberse hecho; también con un «no» a la persona
 * (403 o un PIN que no sirve, hz:be9ff982:D1): el toque de antes, sin respuesta, pudo entrar. PURA.
 */
fun dijoQueNo(resultado: AccionResultado): Boolean = when (resultado) {
    AccionResultado.Hecho, AccionResultado.SinConexion, is AccionResultado.PinNoSirve -> false
    is AccionResultado.Error -> !resultado.sinSaber
    else -> true
}
