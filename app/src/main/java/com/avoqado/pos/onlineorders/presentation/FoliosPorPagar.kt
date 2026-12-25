package com.avoqado.pos.onlineorders.presentation

import com.avoqado.pos.onlineorders.data.FolioCobradoConTarjeta
import com.avoqado.pos.onlineorders.domain.HuellaDeFolio
import com.avoqado.pos.onlineorders.domain.ListaPorPagar
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.onlineorders.domain.TarjetaPorAbrir
import java.text.Normalizer
import java.time.Duration
import java.time.Instant
import kotlin.math.max

/** Tienda híbrida (A2): lógica PURA de las secciones «Por pagar» y «Por entregar» (la pantalla sólo la pinta). */

/** «Ya pagó $X de $Y»: hubo un abono y todavía falta algo. */
internal fun hayAbono(pedido: OnlineOrder): Boolean = pedido.remainingCents in 1 until pedido.totalCents

internal fun yaPagadoCents(pedido: OnlineOrder): Long = (pedido.totalCents - pedido.remainingCents).coerceAtLeast(0)

/**
 * El número de una sección nunca contradice su lista (m1 de A1: un folio dañado se salta y el servidor lo sigue contando). Con más
 * páginas por traer vale el exacto del servidor; si no, lo que de verdad se ve.
 */
fun numeroDeSeccion(conteo: Int, mostrados: Int, hayMas: Boolean): Int = if (hayMas) max(conteo, mostrados) else mostrados

/** La insignia de «Pedidos en línea» en «Más»: lo que espera una persona (aceptar, cobrar o, D661, abrir un pagado en línea). */
fun numeroDelMenu(porAceptar: Int, porPagar: Int, porAbrir: Int = 0, alLlegar: Int = 0): Int = porAceptar + porPagar + porAbrir + alLlegar

/**
 * La sección de folios sale si el servidor la tiene (un «no disponible» la esconde aunque haya algo guardado) y hay algo que decir.
 * D661: un pagado en línea por abrir la mantiene a la vista aunque el negocio cambie a «Mi equipo» o apague la tienda. PURA.
 */
fun seccionDeFoliosVisible(lista: ListaPorPagar): Boolean =
    lista.disponible &&
        (lista.showTile || lista.porPagar.isNotEmpty() || lista.porEntregar.isNotEmpty() || lista.tarjetasPorAbrir.isNotEmpty())

/** D661: el botón de un pagado en línea por abrir. Abrir es cobrar una tarjeta: pide conexión, y otra caja no lo está cobrando. PURA. */
fun sePuedeAbrir(tarjeta: TarjetaPorAbrir, sinConexion: Boolean, ocupado: Boolean): Boolean =
    !sinConexion && !tarjeta.cobrando && !ocupado

/** D661: lo que dice ese botón (lo que se puede, o por qué no). PURA. */
fun textoDeAbrir(tarjeta: TarjetaPorAbrir, sinConexion: Boolean, ocupado: Boolean): String = when {
    tarjeta.cobrando -> TextosPedidosEnLinea.COBRANDO_EN_OTRA_CAJA
    ocupado -> TextosPedidosEnLinea.ABRIENDO
    sinConexion -> TextosPedidosEnLinea.ABRIR_NECESITA_CONEXION
    else -> TextosPedidosEnLinea.ABRIR_Y_COBRAR
}

internal fun normalizar(texto: String): String =
    Normalizer.normalize(texto, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "").lowercase()

/**
 * R61: con 3 o más caracteres (sin contar espacios ni guiones) busca por folio, sin importar mayúsculas ni la W ni el guion, y por
 * nombre sin importar acentos. Con menos, no filtra.
 */
fun filtrarFolios(lista: List<OnlineOrder>, texto: String): List<OnlineOrder> {
    val nombre = normalizar(texto).trim()
    val folio = nombre.replace("-", "").replace(" ", "")
    if (folio.length < 3) return lista
    return lista.filter {
        normalizar(it.orderNumber).contains(folio) || normalizar(it.customerName.orEmpty()).contains(nombre)
    }
}

/**
 * hz:23731050:D2: la marca de «este folio se está abriendo para cobrar». Va en `ocupados` JUNTO a su orderId (lo toman y lo sueltan
 * en el mismo paso `atenderYaLlego` y `abrirCobro`); cancelar, reimprimir o «Listo» ocupan el orderId sin esta marca.
 */
internal const val LLAVE_ABRIENDO = "abriendo:"

fun llaveDeAbriendo(orderId: String) = LLAVE_ABRIENDO + orderId

/**
 * A3: el botón de cobrar un folio dice lo único que se puede sin red (la tarjeta y la tarjeta de regalo necesitan conexión).
 * hz:23731050:D2: con red, mientras ESE folio se abre ([llaveDeAbriendo]; también el que nació de «Ya llegó») dice «Abriendo…». Sin
 * red sigue diciendo «Cobrar en efectivo» (en gris mientras abre), como antes.
 */
fun textoDeCobro(sinConexion: Boolean, abriendo: Boolean = false): String = when {
    sinConexion -> TextosPedidosEnLinea.COBRAR_EN_EFECTIVO
    abriendo -> TextosPedidosEnLinea.ABRIENDO
    else -> TextosPedidosEnLinea.COBRAR
}

/** A3: «Cancelar folio» no existe en un folio con dinero ni sin `orders:cancel-unpaid`; sin red vuelve con la conexión. */
fun muestraCancelarFolio(pedido: OnlineOrder, puedeCancelar: Boolean, sinConexion: Boolean): Boolean =
    puedeCancelar && !sinConexion && sinDinero(pedido)

/**
 * A3: por qué ya no se cobra un folio cuya cuenta se canceló. Pasada su hora (o sin hora conocida), venció; antes, otra caja o el panel
 * lo canceló. Las dos dicen «cóbralo como venta normal». Lo usan la relectura al tocar «Cobrar» y el 400 dentro del cobro.
 */
fun textoDeFolioCerrado(venceA: Instant?, ahora: Instant): String =
    if (venceA == null || !venceA.isAfter(ahora)) TextosPedidosEnLinea.FOLIO_VENCIDO else TextosPedidosEnLinea.FOLIO_CANCELADO

/**
 * Parte 2 (S14): «Con cuenta: Ana L.», como el DASHBOARD. null sin cuenta (o con un SERVIDOR viejo): la tarjeta queda como hoy. Sin
 * «suma su sello al pagar» (Codex A1 r2 #2): la lista no dice si los sellos siguen prendidos y el aparato sólo guarda el último que vio
 * al ligar un cliente; prometerlo con eso puede mentir. PURA.
 */
fun lineaDeCuenta(pedido: OnlineOrder): String? = pedido.cliente?.let { TextosPedidosEnLinea.conCuenta(it.nombre) }

/** Parte 2 (S14, R1): cuántos beneficios trae la cuenta además de los que llegaron («y N más»); nunca se esconden. PURA. */
fun beneficiosDeMas(pedido: OnlineOrder): Int = (pedido.beneficiosTotal - pedido.beneficios.size).coerceAtLeast(0)

/** R67: «Pagado a las 10:05» en «Por entregar»; el de otro día dice cuál («Pagado el 23 dic a las 10:05»). null si el SERVIDOR no manda `paidAt`. */
fun textoDePago(pedido: OnlineOrder, ahora: Instant): String? = pedido.paidAt?.let { TextosPedidosEnLinea.pagadoCuando(cuandoSale(it, ahora)) }

/**
 * A3: lo cobrado en efectivo en ESTE aparato que la cola todavía no sube ([enCola]) sale de «Por pagar» y entra primero a «Por
 * entregar», sin esperar a la red: así nadie lo cobra dos veces. La lista del servidor no se toca: esto es sólo lo que se pinta.
 */
fun conLoCobradoEnElAparato(lista: ListaPorPagar, enCola: Set<String>): ListaPorPagar {
    val (movidos, quedan) = lista.porPagar.partition { it.orderId in enCola }
    if (movidos.isEmpty()) return lista
    val ids = movidos.map { it.orderId }.toSet()
    return lista.copy(
        porPagar = quedan,
        porEntregar = movidos + lista.porEntregar.filter { it.orderId !in ids },
        counts = lista.counts.copy(
            toPay = (lista.counts.toPay - movidos.size).coerceAtLeast(0),
            toDeliver = lista.counts.toDeliver + movidos.size,
            enEspera = lista.counts.enEspera + movidos.count(::esperaSuHora),
        ),
    )
}

/**
 * hz:a5bfc2b4:D1: en «Por entregar», el que trae `salida` ya está pagado y espera la hora de su salida: el SERVIDOR se la quita cuando lo
 * suelta. No se entrega, no cuenta como pendiente y no suena. Sólo vale para un renglón de esa lista: uno por pagar también la trae. PURA.
 */
fun esperaSuHora(pedido: OnlineOrder): Boolean = pedido.salida != null

/**
 * R100: las marcas de tarjeta que una lectura 2xx y COMPLETA del negocio [venueId] ya cuenta (quien llama garantiza las dos cosas:
 * un 403/404 «no disponible» o una lectura parcial nunca llegan aquí). [vistos] = las órdenes que trajo esa lectura; [porPagarCompleto]
 * = los folios de su «Por pagar» si la sección vino ENTERA (null si esta lectura no lo dice). Se suelta una marca si:
 * - la orden está a la vista y lo que falta bajó al menos lo cobrado (`remaining <= saldoAntes - monto`), o
 * - es un folio de ESTE negocio y ya no está en un «Por pagar» completo.
 * Nunca la de otro negocio. Una marca de A5 (sin negocio) sólo con la orden a la vista: su ausencia no prueba nada. Una lista de
 * antes del cobro no suelta nada: trae la orden con todo su saldo. PURA.
 */
fun tarjetasConfirmadas(
    marcas: List<FolioCobradoConTarjeta>,
    venueId: String,
    vistos: List<OnlineOrder>,
    porPagarCompleto: Set<String>? = null,
): List<FolioCobradoConTarjeta> {
    val porId = vistos.associateBy { it.orderId }
    return marcas.filter { marca ->
        if (marca.venueId != null && marca.venueId != venueId) return@filter false
        val visto = porId[marca.orderId]
        when {
            visto != null -> visto.remainingCents <= marca.saldoAntesCents - marca.montoCents
            marca.venueId == null -> false
            else -> marca.esFolio && porPagarCompleto != null && marca.orderId !in porPagarCompleto
        }
    }
}

/**
 * 🔴 R104, la ÚNICA regla para soltar la marca de un FOLIO: la copia guardada en disco ([copia], la página 1 de «Por pagar» del
 * negocio [venueId]; es lo que «Cobrar» usa sin red) ya cuenta el pago. Así la protección y el respaldo sin red no se pueden separar:
 * - el folio está en su «Por pagar» y lo que falta bajó al menos lo cobrado; o
 * - ya no está en su «Por pagar» y esa sección vino entera (si quedaban páginas, pudo seguir debiendo en otra).
 * Nunca la de otro negocio ni una de «Mi equipo» (ésas las suelta la Bandeja). Una de A5 (sin negocio) sólo con el folio a la vista en
 * la copia. Ninguna lista en memoria, página extra ni Bandeja suelta la marca de un folio. PURA.
 */
fun tarjetasConfirmadasPorLaCopia(marcas: List<FolioCobradoConTarjeta>, venueId: String, copia: ListaPorPagar): List<FolioCobradoConTarjeta> {
    if (!copia.disponible) return emptyList()
    val porPagar = copia.porPagar.associateBy { it.orderId }
    val porEntregar = copia.porEntregar.map { it.orderId }.toSet()
    return marcas.filter { marca ->
        // D14: la de fuera de la bandeja también, si la copia trae su orden (pudo ser un folio cobrado desde «Pedidos → detalle»).
        if ((!marca.esFolio && !marca.fueraDeLaBandeja) || (marca.venueId != null && marca.venueId != venueId)) return@filter false
        val debe = porPagar[marca.orderId]
        when {
            debe != null -> debe.remainingCents <= marca.saldoAntesCents - marca.montoCents
            // Sin la orden en «Por pagar», la de fuera sólo se suelta si está en «Por entregar»: no estar no prueba que sea un folio
            // pagado (pudo ser de «Mi equipo»); si nadie la ve, se cae sola a las 24 h.
            marca.venueId == null || marca.fueraDeLaBandeja -> marca.orderId in porEntregar
            else -> copia.nextCursors.toPay == null
        }
    }
}

/**
 * R100: lo cobrado con tarjeta en ESTE aparato que la lista a la vista ([lista]) todavía no cuenta, por folio de «Por pagar» -> monto.
 * Junta las marcas ([marcas], ya del negocio) y los positivos que siguen en la lista durable de cobros ([positivos], orden -> monto).
 * La pantalla los pasa a «Por entregar» y el número del menú no los cuenta. PURA.
 */
fun cobradosConTarjetaEnLaLista(
    marcas: List<FolioCobradoConTarjeta>,
    positivos: Map<String, Long>,
    lista: ListaPorPagar?,
): Map<String, Long> {
    val porPagar = lista?.porPagar.orEmpty().associateBy { it.orderId }
    // A1: una marca de saldo frena «Cobrar» (`dineroSinConfirmar`) pero no mueve el folio: pudo ser parcial y todavía debe.
    val deMarcas = marcas.filter { m -> !m.conSaldo && porPagar[m.orderId]?.let { it.remainingCents > m.saldoAntesCents - m.montoCents } == true }
        .groupBy { it.orderId }.mapValues { (_, m) -> m.sumOf { it.montoCents } }
    return (deMarcas.keys + positivos.keys.filter { it in porPagar }).associateWith { deMarcas[it] ?: positivos.getValue(it) }
}

/** La huella de [orderId] en [lista] (`toPay` / `toDeliver`); null si no está. PURA. */
fun huellaDe(lista: ListaPorPagar?, orderId: String): HuellaDeFolio? {
    lista ?: return null
    lista.porPagar.firstOrNull { it.orderId == orderId }?.let { return HuellaDeFolio("toPay", it.status, it.remainingCents) }
    lista.porEntregar.firstOrNull { it.orderId == orderId }?.let { return HuellaDeFolio("toDeliver", it.status, it.remainingCents) }
    return null
}

/**
 * ¿La [lista] trae [orderId] igual que ANTES de la acción? El que se adelantó ([HuellaDeFolio.quedo], hz:a5bfc2b4:D1) además tiene que seguir
 * esperando: ya suelto vuelve con el MISMO estado y lo mismo por cobrar.
 */
private fun sigueComoAntes(huella: HuellaDeFolio, lista: ListaPorPagar, orderId: String): Boolean =
    huellaDe(lista, orderId) == huella.copy(quedo = null) &&
        (huella.quedo == null || lista.porEntregar.any { it.orderId == orderId && esperaSuHora(it) })

/**
 * R100 (Codex r2 #3), la regla de la TPV y del DASHBOARD: tras una acción confirmada («Listo», «Entregado», «Cancelar folio») el
 * folio se esconde mientras la lista lo siga trayendo con la huella de ANTES de la acción; así una relectura que falló nunca devuelve
 * un «Listo» o un «Cancelar» vivos. En cuanto el SERVIDOR lo trae distinto, vuelve a salir.
 * hz:a5bfc2b4:D1: el que se adelantó con «Preparar ya» no se esconde: se ve y se cuenta con los que toca entregar. PURA.
 */
fun sinLosYaAtendidos(lista: ListaPorPagar, ocultos: Map<String, HuellaDeFolio>): ListaPorPagar {
    if (ocultos.isEmpty()) return lista
    fun huellaVigente(orderId: String) = ocultos[orderId]?.takeIf { sigueComoAntes(it, lista, orderId) }
    val porPagar = lista.porPagar.filter { huellaVigente(it.orderId) == null }
    val porEntregar = lista.porEntregar.mapNotNull { pedido ->
        val huella = huellaVigente(pedido.orderId) ?: return@mapNotNull pedido
        huella.quedo?.let { pedido.copy(status = it, salida = null) }
    }
    if (porPagar == lista.porPagar && porEntregar == lista.porEntregar) return lista
    return lista.copy(
        porPagar = porPagar,
        porEntregar = porEntregar,
        counts = lista.counts.copy(
            toPay = (lista.counts.toPay - (lista.porPagar.size - porPagar.size)).coerceAtLeast(0),
            toDeliver = (lista.counts.toDeliver - (lista.porEntregar.size - porEntregar.size)).coerceAtLeast(0),
            enEspera = (lista.counts.enEspera - (lista.porEntregar.count(::esperaSuHora) - porEntregar.count(::esperaSuHora))).coerceAtLeast(0),
        ),
    )
}

/**
 * Lo que queda escondido tras una lectura buena (R100/R101, la misma regla en memoria y en la copia guardada): se queda lo que la lista
 * sigue trayendo IGUAL; se suelta lo que trae distinto; lo que ya no trae se poda sólo si su sección vino entera (si no, pudo seguir
 * igual en una página sin leer). PURA.
 */
fun ocultosQueSiguen(ocultos: Map<String, HuellaDeFolio>, lista: ListaPorPagar): Map<String, HuellaDeFolio> =
    ocultos.filter { (id, huella) ->
        if (huellaDe(lista, id) != null) {
            sigueComoAntes(huella, lista, id)
        } else {
            (if (huella.seccion == OnlineOrdersViewModel.SECCION_POR_PAGAR) lista.nextCursors.toPay else lista.nextCursors.toDeliver) != null
        }
    }

/** R98 (A): un folio ya marcado «Listo» sigue en «Por entregar» con su etiqueta y sólo «Entregado» (nunca «Listo» otra vez). */
fun yaEstaListo(pedido: OnlineOrder): Boolean = pedido.status == OnlineOrderStatus.READY

/** Cuánto falta para que venza un folio. [pronto] = 5 min o menos: el punto se pinta en ámbar (nunca rojo, nunca el texto). */
data class VencimientoFolio(val texto: String, val pronto: Boolean)

/**
 * Con red «Vence en N min» (N redondeado hacia arriba: nunca promete de más); sin red la hora fija «Vence a las HH:MM», porque un
 * contador sin conexión miente. Ya vencido: «Venció a las HH:MM», sin cuenta ni color. `null` si el folio no trae vencimiento, o si
 * tiene abono (A5, Codex r1 #5): el SERVIDOR conserva vivo un folio con dinero; la tarjeta dice «Ya pagó $X de $Y» y «Falta $Z».
 * hz:a5bfc2b4:D1: con su salida a la vista pueden faltar horas, y la tarjeta ya dice para cuándo es: los minutos salen en la última media hora.
 */
fun textoDeVencimiento(pedido: OnlineOrder, ahora: Instant, sinConexion: Boolean): VencimientoFolio? {
    if (hayAbono(pedido)) return null
    val vence = pedido.acceptDeadlineAt ?: return null
    if (!vence.isAfter(ahora)) return VencimientoFolio(TextosPedidosEnLinea.yaVencio(horaDelNegocio(vence)), pronto = false)
    if (sinConexion) return VencimientoFolio(TextosPedidosEnLinea.venceALas(horaDelNegocio(vence)), pronto = false)
    val restante = Duration.between(ahora, vence)
    if (pedido.salida != null && restante > Duration.ofMinutes(30)) return null
    val minutos = restante.toMinutes() + if (restante.toMillis() % 60_000 > 0) 1 else 0
    return VencimientoFolio(TextosPedidosEnLinea.venceEn(minutos.toInt()), pronto = minutos <= 5)
}

/**
 * D661 · R2-2 (Ruling 36): el cierre de un pedido que ya no se entrega, con la precedencia del SERVIDOR: «Devuelto» > «Devolviendo…» >
 * «No lo recogió». null = sin marca (o un SERVIDOR viejo): todo como antes. PURA.
 */
fun marcaDelPedido(pedido: OnlineOrder): String? = when {
    pedido.refundedAt != null -> TextosPedidosEnLinea.DEVUELTO
    pedido.refundRequestedAt != null -> TextosPedidosEnLinea.DEVOLVIENDO
    pedido.notPickedUpAt != null -> TextosPedidosEnLinea.NO_LO_RECOGIO
    else -> null
}

/** R2-2: «Entregado» (y «Listo») sólo sin marca: un pedido devuelto, devolviéndose o no recogido no se entrega desde la caja. PURA. */
fun sePuedeEntregar(pedido: OnlineOrder): Boolean = marcaDelPedido(pedido) == null
