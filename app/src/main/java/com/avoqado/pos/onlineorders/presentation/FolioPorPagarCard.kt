package com.avoqado.pos.onlineorders.presentation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.luminance
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.DiscountText
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.designsystem.theme.Warning
import com.avoqado.pos.onlineorders.domain.GuardadoParaCaja
import com.avoqado.pos.onlineorders.domain.ListaPorPagar
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.TarjetaPorAbrir
import java.time.Instant

/** Claves de las filas de los folios (la lista las usa para «si estabas hasta arriba, te quedas hasta arriba»). */
internal const val CLAVE_BUSCADOR_FOLIOS = "folios-buscador"
internal const val CLAVE_ERROR_FOLIOS = "folios-error"

/** Toque mínimo de 48 dp (los botones de Material miden 40). */
private val ALTO_MINIMO = 48.dp

/**
 * Un folio de «Pedir por QR y pagar en caja»: «Folio W7K3P» (letras separadas y más grande que el nombre), el nombre, qué pidió y
 * el dinero. «Por pagar» trae «Cobrar» («Cobrar en efectivo» sin red) y, sin dinero y con red, «Cancelar folio» a 16 dp de él
 * (A3). «Por entregar» trae «Listo» (con borde) y «Entregado» (relleno), apagados sin red porque el servidor es quien los cierra;
 * lo cobrado en efectivo en ESTE aparato que aún no sube ([cobradoEnElAparatoCents]) dice «Cobro en efectivo guardado…», y lo cobrado
 * aquí con tarjeta que la lista aún no cuenta ([cobradoConTarjetaCents], A5) «Pagado con tarjeta $X». R98: ya «Listo» (READY), la
 * etiqueta «Listo» y sólo «Entregado».
 * hz:a5bfc2b4:D1: en «Por entregar», el que espera la hora de su salida ([esperaSuHora]) dice a qué hora sale solo y sólo trae «Preparar ya».
 */
@Composable
fun FolioPorPagarCard(
    pedido: OnlineOrder,
    porEntregar: Boolean,
    ahora: Instant,
    sinConexion: Boolean,
    puedeActualizar: Boolean,
    ocupado: Boolean,
    onListo: () -> Unit,
    onEntregado: () -> Unit,
    modifier: Modifier = Modifier,
    /** Permisos 4e-1 (hz:1c2e2347:D7): «Listo» y «Entregado» se ven con el permiso o con el PIN de gerente prendido; por defecto, el permiso. */
    muestraAcciones: Boolean = puedeActualizar,
    /** Lo cobrado en efectivo en ESTE aparato que la cola aún no sube (`amountCents` de su fila); null = nada. */
    cobradoEnElAparatoCents: Long? = null,
    puedeCobrar: Boolean = false,
    puedeCancelar: Boolean = false,
    onCobrar: () -> Unit = {},
    onCancelar: () -> Unit = {},
    /** A5: lo cobrado con tarjeta en ESTE aparato que la lista del servidor todavía no cuenta; null = nada. */
    cobradoConTarjetaCents: Long? = null,
    /** hz:23731050:D2: ESTE folio se está abriendo para cobrar ([llaveDeAbriendo] en `ocupados`): su «Cobrar» dice «Abriendo…». */
    abriendo: Boolean = false,
    /** hz:a5bfc2b4:D1: la hora del SERVIDOR, para «hoy», «mañana» y «ya es su hora» de su salida ([ahora] es la del aparato). */
    ahoraDelServidor: Instant = ahora,
    /** hz:a5bfc2b4:D1: hay conexión, pero la última lectura falló: tampoco se sabe si el SERVIDOR ya lo soltó. */
    noSePudoLeer: Boolean = false,
    onPrepararYa: () -> Unit = {},
    /** hz:be9ff982:D1: lo que dice en qué lugar de la lista va; si cambia, la tarjeta se movió y «Listo» y «Entregado» esperan otra vez. */
    lugar: Any? = null,
) {
    val espacio = AvoqadoTheme.spacing
    Card(
        modifier = modifier.fillMaxWidth().testTag("folio-${pedido.orderId}"),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(Modifier.padding(espacio.lg), verticalArrangement = Arrangement.spacedBy(espacio.sm)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(
                    buildAnnotatedString {
                        append("Folio ")
                        // El código más grande que el nombre y con las letras separadas: la clienta lo dice en voz alta.
                        withStyle(SpanStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)) { append(pedido.orderNumber) }
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(horaDelPedido(pedido, ahoraDelServidor), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (porEntregar) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(espacio.sm)) {
                    Text(TextosPedidosEnLinea.PARA_RECOGER, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (yaEstaListo(pedido)) {
                        // R98: una etiqueta neutra del tema (nunca rojo): ya se avisó que está listo, falta entregarlo.
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.testTag("folio-listo-chip-${pedido.orderId}"),
                        ) {
                            Text(
                                TextosPedidosEnLinea.LISTO,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = espacio.sm, vertical = espacio.xxs),
                            )
                        }
                    }
                }
            }
            pedido.customerName?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
            // Parte 2 (mockup 2c·2): ya viene ligada a su cuenta; la cajera no tiene que buscarla.
            lineaDeCuenta(pedido)?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("folio-cuenta-${pedido.orderId}"))
            }
            // hz:a5bfc2b4:D1: para cuándo es, también ya cobrado en «Por entregar»: nadie lo prepara antes de la salida de su clase.
            pedido.salida?.let {
                Text(lineaDeSalida(it, ahoraDelServidor), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("folio-salida-${pedido.orderId}"))
            }
            if (pedido.items.isNotEmpty()) {
                Text(
                    pedido.items.joinToString(" · ") { "${it.quantity} × ${it.name}" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            pedido.note?.takeIf { it.isNotBlank() }?.let { Text(TextosPedidosEnLinea.notaDelPedido(it), style = MaterialTheme.typography.bodyMedium) }
            BeneficiosDelFolio(pedido)

            if (porEntregar) {
                val espera = esperaSuHora(pedido)
                // Sólo con `sale` se dice la hora y se puede adelantar: sin ella es uno devuelto o uno cobrado aquí que el SERVIDOR aún no cuenta.
                val sale = pedido.salida?.sale?.takeIf { marcaDelPedido(pedido) == null }
                // Lo cobrado aquí que el SERVIDOR aún no cuenta tampoco sale hasta que vuelva la red: su hora es la que traía por pagar.
                val suHora = sale ?: pedido.salida?.prepararA?.takeIf { cobradoEnElAparatoCents != null || cobradoConTarjetaCents != null }
                val yaEsSuHora = suHora != null && yaEsSuHoraSinRed(suHora, sinConexion || noSePudoLeer, ahoraDelServidor)
                Text(
                    // Lo cobrado aquí sin red: lo que guardó la cola (no el total ni el saldo de la lista); con tarjeta, lo que cobró la terminal.
                    // R2-2: devuelto, devolviéndose o no recogido lo dice en vez de «Pagado».
                    marcaDelPedido(pedido) ?: when {
                        yaEsSuHora -> TextosPedidosEnLinea.ES_SU_HORA_SIN_RED
                        cobradoEnElAparatoCents != null -> TextosPedidosEnLinea.pagadoEnEfectivo(formatoPesos(cobradoEnElAparatoCents))
                        cobradoConTarjetaCents != null -> TextosPedidosEnLinea.pagadoConTarjeta(formatoPesos(cobradoConTarjetaCents))
                        espera -> TextosPedidosEnLinea.pagadoSaleSola(sale?.let { cuandoSale(it, ahoraDelServidor) })
                        else -> TextosPedidosEnLinea.pagado(formatoPesos(pedido.totalCents))
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                when {
                    cobradoEnElAparatoCents != null -> Text(
                        TextosPedidosEnLinea.COBRO_EN_EFECTIVO_GUARDADO,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("folio-guardado-${pedido.orderId}"),
                    )
                    cobradoConTarjetaCents != null -> Text(
                        TextosPedidosEnLinea.COBRO_CON_TARJETA_AQUI,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("folio-tarjeta-${pedido.orderId}"),
                    )
                    // El que espera no dice «Pagado $X» arriba: su total va aquí.
                    else -> listOfNotNull(TextosPedidosEnLinea.totalPagadoEnLinea(formatoPesos(pedido.totalCents)).takeIf { espera }, textoDePago(pedido, ahoraDelServidor))
                        .takeIf { it.isNotEmpty() }?.let {
                            Text(it.joinToString(" · "), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                }
                if (muestraAcciones && sale != null) {
                    if (!sinConexion) {
                        OutlinedButton(onClick = onPrepararYa, enabled = !ocupado, modifier = Modifier.heightIn(min = ALTO_MINIMO).testTag("folio-preparar-${pedido.orderId}")) {
                            Text(TextosPedidosEnLinea.PREPARAR_YA)
                        }
                    } else if (!yaEsSuHora) {
                        Text(TextosPedidosEnLinea.PREPARAR_SIN_RED, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                // R2-2: sin «Listo» ni «Entregado» en un pedido devuelto, devolviéndose o no recogido; tampoco en el que espera su hora.
                if (muestraAcciones && sePuedeEntregar(pedido) && !espera) {
                    // Los dos pesan igual en la TPV y en el panel: «Listo» con borde y «Entregado» relleno, en ese orden.
                    // Lo cobrado aquí que el servidor todavía no cuenta (efectivo sin subir, tarjeta sin releer): esperan a que lo cuente.
                    val enLinea = !sinConexion && !ocupado && cobradoEnElAparatoCents == null && cobradoConTarjetaCents == null
                    val listo = yaEstaListo(pedido)
                    val tocar = sinToqueRepetido(listo to lugar)
                    // «Entregado» no se deshace: más aire entre los dos para no tocar el equivocado.
                    Row(horizontalArrangement = Arrangement.spacedBy(espacio.md)) {
                        // R98: ya «Listo», sólo queda «Entregado» (la etiqueta de arriba lo dice).
                        if (!listo) {
                            OutlinedButton(onClick = { tocar(onListo) }, enabled = enLinea, modifier = Modifier.heightIn(min = ALTO_MINIMO).testTag("folio-listo-${pedido.orderId}")) {
                                Text(TextosPedidosEnLinea.LISTO)
                            }
                        }
                        Button(onClick = { tocar(onEntregado) }, enabled = enLinea, modifier = Modifier.heightIn(min = ALTO_MINIMO).testTag("folio-entregado-${pedido.orderId}")) {
                            Text(TextosPedidosEnLinea.ENTREGADO)
                        }
                    }
                }
            } else {
                textoDeVencimiento(pedido, ahora, sinConexion)?.let { vence ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(espacio.xs)) {
                        // El ámbar de «vence pronto» va en el punto: como texto no llega a 4.5:1 sobre blanco.
                        if (vence.pronto) Box(Modifier.size(8.dp).background(Warning, CircleShape))
                        Text(vence.texto, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("vence-${pedido.orderId}"))
                    }
                }
                if (hayAbono(pedido)) {
                    Text(
                        TextosPedidosEnLinea.yaPago(formatoPesos(yaPagadoCents(pedido)), formatoPesos(pedido.totalCents)),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // La cifra grande es lo que hay que cobrar, con «Cobrar» a su lado (mockup 3a).
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(espacio.md)) {
                    Text(
                        if (hayAbono(pedido)) TextosPedidosEnLinea.falta(formatoPesos(pedido.remainingCents))
                        else TextosPedidosEnLinea.totalACobrar(formatoPesos(pedido.remainingCents)),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    if (puedeCobrar) {
                        // hz:24d26862:D5: con otra persona enfrente, el toque repetido abría el cobro del que subió a este lugar.
                        val tocar = sinToqueRepetido(lugar)
                        Button(
                            onClick = { tocar(onCobrar) },
                            enabled = !ocupado,
                            modifier = Modifier.heightIn(min = ALTO_MINIMO).testTag("folio-cobrar-${pedido.orderId}"),
                        ) { Text(textoDeCobro(sinConexion, abriendo)) }
                    }
                }
                if (muestraCancelarFolio(pedido, puedeCancelar, sinConexion)) {
                    // Al menos 16 dp de «Cobrar»: los 8 del renglón + estos 8. Siempre pregunta antes (diálogo fuera de la lista).
                    TextButton(
                        onClick = onCancelar,
                        enabled = !ocupado,
                        modifier = Modifier.padding(top = espacio.sm).heightIn(min = ALTO_MINIMO).testTag("folio-cancelar-${pedido.orderId}"),
                    ) { Text(TextosPedidosEnLinea.CANCELAR_FOLIO, color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
}

/**
 * Parte 2 (mockup 2c·2): lo que la cuenta ya trae rebajado, en verde con su monto («Café gratis (premio de Ana) −$65.00»), y «y N más»
 * si el SERVIDOR trae más de los que manda (nunca se esconden). Así «pidió latte y shake, ¿por qué $69?» se ve aquí. Sin beneficios, nada.
 * Verde del carrito en claro (`DiscountText`, 4.9:1); en oscuro `Success`, que sí se lee sobre la superficie oscura.
 * También la pinta [OnlineOrderCard] (hz:6124f3f4:D1).
 */
@Composable
internal fun BeneficiosDelFolio(pedido: OnlineOrder) {
    if (pedido.beneficios.isEmpty()) return
    val verde = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) Success else DiscountText
    Column(Modifier.fillMaxWidth().testTag("folio-beneficios-${pedido.orderId}"), verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xxs)) {
        pedido.beneficios.forEach { b ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                Text(b.nombre, style = MaterialTheme.typography.bodyMedium, color = verde, modifier = Modifier.weight(1f))
                Text(TextosPedidosEnLinea.montoDeBeneficio(formatoPesos(b.montoCents)), style = MaterialTheme.typography.bodyMedium, color = verde)
            }
        }
        beneficiosDeMas(pedido).takeIf { it > 0 }?.let {
            Text(TextosPedidosEnLinea.beneficiosDeMas(it), style = MaterialTheme.typography.bodySmall, color = verde)
        }
    }
}

/** hz:24d26862:D4: lo que [seccionesDeFolios] pone arriba de los pedidos normales: al cambiar, los mueve. */
internal fun lugarDeLosFolios(lista: ListaPorPagar?, coincidencias: ListaPorPagar?, busqueda: String): Any? = lista?.let {
    listOf(
        busqueda, it.tarjetasPorAbrir.map { t -> t.orderId }, it.porPagar.map { p -> p.orderId }, it.porEntregar.map { p -> p.orderId },
        guardadosAVer(it, coincidencias, busqueda).map { g -> g.clave to g.desenlace },
    )
}

/**
 * Las filas de la pantalla para los folios: buscador, «Por pagar» y «Por entregar» (más sus estados: error con «Reintentar»,
 * vacío con su porqué, sin resultados, «de hace N min», «Cargar más»). El número de cada cabecera nunca contradice su lista.
 */
internal fun LazyListScope.seccionesDeFolios(
    lista: ListaPorPagar?,
    error: Boolean,
    leyendo: Boolean,
    busqueda: String,
    ahora: Instant,
    /** hz:a5bfc2b4:D1: la hora del SERVIDOR, sólo para «hoy», «mañana» y «ya es su hora» de una salida. */
    ahoraDelServidor: Instant,
    sinConexion: Boolean,
    puedeActualizar: Boolean,
    /** Permisos 4e-1: «Listo»/«Entregado» de «Por entregar» (el permiso o el PIN de gerente); «Abrir y cobrar» sigue con [puedeActualizar]. */
    muestraAcciones: Boolean = puedeActualizar,
    ocupados: Set<String>,
    cargandoMas: Boolean,
    onBuscar: (String) -> Unit,
    onListo: (String) -> Unit,
    onEntregado: (OnlineOrder) -> Unit,
    onCargarMas: (seccion: String) -> Unit,
    onReintentar: () -> Unit,
    // A3: cobrar y cancelar un folio; lo cobrado aquí sin subir ya viene movido a «Por entregar» (`conLoCobradoEnElAparato`).
    cobradosEnElAparato: Map<String, Long> = emptyMap(),
    // A5: lo cobrado aquí con tarjeta que la lista todavía no cuenta (también viene movido a «Por entregar»).
    cobradosConTarjeta: Map<String, Long> = emptyMap(),
    puedeCobrar: Boolean = false,
    puedeCancelar: Boolean = false,
    onCobrar: (OnlineOrder) -> Unit = {},
    onCancelar: (orderId: String) -> Unit = {},
    // D661: «Abrir y cobrar» un pagado con tarjeta en línea (sólo con `orders:update`, igual que aceptar).
    onAbrirYCobrar: (orderId: String) -> Unit = {},
    // «Se prepara al llegar»: lo que encontró el SERVIDOR con la búsqueda, los permisos y las dos acciones de cada guardado.
    coincidenciasAlLlegar: ListaPorPagar? = null,
    puedeYaLlego: Boolean = false,
    /** hz:be9ff982:D1: «Ya llegó» de uno ya pagado en línea; no pide el permiso de cobrar. */
    puedeYaLlegoPagado: Boolean = false,
    puedeCancelarGuardado: Boolean = false,
    onYaLlego: (GuardadoParaCaja) -> Unit = {},
    onCancelarGuardado: (GuardadoParaCaja) -> Unit = {},
    // hz:a5bfc2b4:D1: los ya pagados que esperan la hora de su salida.
    noSePudoLeer: Boolean = false,
    onPrepararYa: (orderId: String) -> Unit = {},
    /** hz:24d26862:D5: lo que tapa la lista o la recorre desde arriba, ver [sinToqueRepetido]. */
    encima: Any? = null,
) {
    if (lista == null) {
        if (!error && leyendo) {
            item(key = CLAVE_ERROR_FOLIOS) {
                Text(TextosPedidosEnLinea.FOLIOS_LEYENDO, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("folios-leyendo"))
            }
        }
        if (error) {
            item(key = CLAVE_ERROR_FOLIOS) {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                    Text(TextosPedidosEnLinea.FOLIOS_ERROR, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedButton(onClick = onReintentar, modifier = Modifier.heightIn(min = ALTO_MINIMO).testTag("folios-reintentar")) {
                        Text(TextosPedidosEnLinea.REINTENTAR)
                    }
                }
            }
        }
        return
    }
    item(key = CLAVE_BUSCADOR_FOLIOS) { BuscadorDeFolios(busqueda, onBuscar) }

    // D661: lo que suena va primero, debajo del buscador (que sigue siendo la primera fila: «si estabas hasta arriba, te quedas arriba»).
    // No se filtra con la búsqueda: son pocos y cada minuto cuenta (si nadie lo abre en 10 min se libera sin cobrar).
    if (lista.tarjetasPorAbrir.isNotEmpty()) {
        item(key = "h-pagados-en-linea") {
            CabeceraDeFolios(TextosPedidosEnLinea.SECCION_PAGADOS_EN_LINEA, lista.tarjetasPorAbrir.size, lista.guardadoHaceMin, "seccion-pagados-en-linea")
        }
        items(lista.tarjetasPorAbrir, key = { "pagado-en-linea-${it.orderId}" }) { tarjeta ->
            PagadoEnLineaCard(
                tarjeta = tarjeta,
                sinConexion = sinConexion,
                puedeAbrir = puedeActualizar,
                ocupado = tarjeta.orderId in ocupados,
                onAbrir = { onAbrirYCobrar(tarjeta.orderId) },
                lugar = encima to lista.tarjetasPorAbrir.map { it.orderId },
            )
        }
    }

    val busca = busqueda.replace("-", "").replace(" ", "").length >= 3
    val porPagar = if (busca) filtrarFolios(lista.porPagar, busqueda) else lista.porPagar
    val porEntregar = if (busca) filtrarFolios(lista.porEntregar, busqueda) else lista.porEntregar
    val hayMasPorPagar = lista.nextCursors.toPay != null
    val hayMasPorEntregar = lista.nextCursors.toDeliver != null
    val guardados = guardadosAVer(lista, coincidenciasAlLlegar, busqueda)
    val hayMasAlLlegar = (if (busca && coincidenciasAlLlegar != null) coincidenciasAlLlegar.nextCursors.alLlegar else lista.nextCursors.alLlegar) != null

    if (busca && porPagar.isEmpty() && porEntregar.isEmpty() && guardados.isEmpty()) {
        // Con más páginas por traer, el folio pudo quedar en una que no se ha cargado: nunca se dice «no encontramos».
        if (hayMasPorPagar || hayMasPorEntregar || hayMasAlLlegar) {
            item(key = "folios-sin-resultados") {
                Mensaje(
                    TextosPedidosEnLinea.sinResultadosEntre(lista.porPagar.size + lista.porEntregar.size + lista.alLlegar.size),
                    TextosPedidosEnLinea.SIN_RESULTADOS_ENTRE_AYUDA, "folios-sin-resultados-parciales",
                )
            }
        } else {
            item(key = "folios-sin-resultados") {
                Mensaje(
                    TextosPedidosEnLinea.sinResultados(busqueda.trim()),
                    ayudaSinResultados(sinConexion, lista),
                    "folios-sin-resultados",
                )
            }
            return
        }
    }

    if (porPagar.isNotEmpty() || (!busca && lista.showTile) || (busca && hayMasPorPagar)) {
        item(key = "h-folios-por-pagar") {
            val n = if (busca) porPagar.size else numeroDeSeccion(lista.counts.toPay, porPagar.size, hayMasPorPagar)
            CabeceraDeFolios(TextosPedidosEnLinea.SECCION_POR_PAGAR, n, lista.guardadoHaceMin, "seccion-por-pagar")
        }
        if (porPagar.isEmpty() && !busca) {
            item(key = "folios-por-pagar-vacio") {
                Mensaje(TextosPedidosEnLinea.POR_PAGAR_VACIO, TextosPedidosEnLinea.POR_PAGAR_VACIO_AYUDA, "folios-por-pagar-vacio")
            }
        }
        val lugar = encima to (lista.tarjetasPorAbrir.map { it.orderId } to porPagar.map { it.orderId })
        items(porPagar, key = { "folio-pagar-${it.orderId}" }) { pedido ->
            FolioPorPagarCard(
                pedido, false, ahora, sinConexion, puedeActualizar, pedido.orderId in ocupados || hayYaLlegoEnCurso(ocupados), {}, {},
                puedeCobrar = puedeCobrar, puedeCancelar = puedeCancelar,
                onCobrar = { onCobrar(pedido) }, onCancelar = { onCancelar(pedido.orderId) },
                abriendo = llaveDeAbriendo(pedido.orderId) in ocupados,
                ahoraDelServidor = ahoraDelServidor,
                lugar = lugar,
            )
        }
        if (hayMasPorPagar) {
            item(key = "folios-pagar-mas") {
                CargarMas(lista.porPagar.size, lista.counts.toPay, sinConexion || cargandoMas, "cargar-mas-por-pagar") { onCargarMas(OnlineOrdersViewModel.SECCION_POR_PAGAR) }
            }
        }
    }
    if (porEntregar.isNotEmpty() || (busca && hayMasPorEntregar)) {
        // hz:a5bfc2b4:D1: arriba lo que toca entregar, como siempre; abajo, con su propio encabezado, lo que sale solo a su hora.
        val (esperan, tocaEntregar) = porEntregar.partition(::esperaSuHora)
        val salenSolos = esperan.sortedBy { it.salida?.run { sale ?: hora } }
        val nEsperan = if (busca) salenSolos.size else numeroDeSeccion(lista.counts.enEspera, salenSolos.size, hayMasPorEntregar)
        val nTocan = if (busca) tocaEntregar.size else numeroDeSeccion(lista.counts.toDeliver - lista.counts.enEspera, tocaEntregar.size, hayMasPorEntregar)
        val deHace = if (porPagar.isEmpty()) lista.guardadoHaceMin else null
        val conTocan = nTocan > 0 || nEsperan == 0
        // Las tarjetas de aquí para arriba, como se pintan: uno que entra o sale mueve a los demás en ese mismo cuadro.
        val lugar = encima to lista.tarjetasPorAbrir.map { it.orderId } + (porPagar + tocaEntregar + salenSolos).map { it.orderId }
        fun tarjetas(pedidos: List<OnlineOrder>) = items(pedidos, key = { "folio-entregar-${it.orderId}" }) { pedido ->
            FolioPorPagarCard(
                pedido, true, ahora, sinConexion, puedeActualizar, pedido.orderId in ocupados,
                onListo = { onListo(pedido.orderId) }, onEntregado = { onEntregado(pedido) },
                muestraAcciones = muestraAcciones,
                cobradoEnElAparatoCents = cobradosEnElAparato[pedido.orderId],
                cobradoConTarjetaCents = cobradosConTarjeta[pedido.orderId],
                ahoraDelServidor = ahoraDelServidor,
                noSePudoLeer = noSePudoLeer,
                onPrepararYa = { onPrepararYa(pedido.orderId) },
                lugar = lugar,
            )
        }
        if (conTocan) {
            item(key = "h-folios-por-entregar") {
                CabeceraDeFolios(TextosPedidosEnLinea.SECCION_POR_ENTREGAR, nTocan, deHace, "seccion-por-entregar")
            }
            tarjetas(tocaEntregar)
        }
        if (nEsperan > 0) {
            item(key = "h-folios-salen-solos") {
                CabeceraDeFolios(TextosPedidosEnLinea.SALEN_SOLOS, nEsperan, deHace.takeIf { !conTocan }, "seccion-salen-solos")
            }
            tarjetas(salenSolos)
        }
        if (hayMasPorEntregar) {
            item(key = "folios-entregar-mas") {
                CargarMas(lista.porEntregar.size, lista.counts.toDeliver, sinConexion || cargandoMas, "cargar-mas-por-entregar") { onCargarMas(OnlineOrdersViewModel.SECCION_POR_ENTREGAR) }
            }
        }
    }
    // «Se prepara al llegar» va al final: no suena ni va a cocina; espera a que la clienta llegue. Su número es el conteo del SERVIDOR.
    if (guardados.isNotEmpty() || (busca && hayMasAlLlegar)) {
        seccionAlLlegar(
            guardados = guardados,
            numero = if (busca) guardados.size else if (hayMasAlLlegar) maxOf(lista.counts.alLlegar, guardados.size) else lista.counts.alLlegar,
            guardadoHaceMin = if (porPagar.isEmpty() && porEntregar.isEmpty()) lista.guardadoHaceMin else null,
            hayMas = hayMasAlLlegar,
            totalDelServidor = lista.counts.alLlegar,
            sinConexion = sinConexion,
            cargandoMas = cargandoMas,
            ocupados = ocupados,
            puedeYaLlego = puedeYaLlego,
            puedeYaLlegoPagado = puedeYaLlegoPagado,
            puedeCancelar = puedeCancelarGuardado,
            onYaLlego = onYaLlego,
            onCancelar = onCancelarGuardado,
            ahoraDelServidor = ahoraDelServidor,
            // El folio del que acaba de llegar entra arriba, en «Por entregar», y baja a los que siguen esperando.
            lugar = encima to lista.tarjetasPorAbrir.map { it.orderId } + (porPagar + porEntregar).map { it.orderId },
        ) { onCargarMas(OnlineOrdersViewModel.SECCION_AL_LLEGAR) }
    }
}

/**
 * D661: un pedido pagado con tarjeta en línea en «No, entran solos» que espera que una caja lo abra. El dinero está apartado: «Abrir y
 * cobrar» lo cobra, lo pasa a «Por entregar» y su comanda sale sola. Sin red el botón lo dice (es un cobro con tarjeta); si otra caja lo
 * está cobrando, «Cobrándose en otra caja…». Sin `orders:update` no hay botón: se dice a quién pedírselo.
 */
@Composable
private fun PagadoEnLineaCard(
    tarjeta: TarjetaPorAbrir,
    sinConexion: Boolean,
    puedeAbrir: Boolean,
    ocupado: Boolean,
    onAbrir: () -> Unit,
    /** Lo que mueve su botón, ver [sinToqueRepetido]. */
    lugar: Any?,
) {
    val espacio = AvoqadoTheme.spacing
    Card(
        modifier = Modifier.fillMaxWidth().testTag("pagado-en-linea-${tarjeta.orderId}"),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(Modifier.padding(espacio.lg), verticalArrangement = Arrangement.spacedBy(espacio.sm)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(
                    buildAnnotatedString {
                        append("Folio ")
                        withStyle(SpanStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)) { append(tarjeta.orderNumber) }
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(horaDelNegocio(tarjeta.createdAt), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            tarjeta.customerName?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
            Text(TextosPedidosEnLinea.PAGADO_EN_LINEA_AYUDA, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(espacio.md)) {
                Text(
                    TextosPedidosEnLinea.totalPagadoEnLinea(formatoPesos(tarjeta.totalCents)),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                if (puedeAbrir) {
                    val habilitado = sePuedeAbrir(tarjeta, sinConexion, ocupado)
                    // hz:24d26862:D5: abrir es cobrar la tarjeta y sacar la comanda: nunca la del que sube a este lugar.
                    val tocar = sinToqueRepetido(habilitado to lugar)
                    Button(
                        onClick = { tocar(onAbrir) },
                        enabled = habilitado,
                        modifier = Modifier.heightIn(min = ALTO_MINIMO).testTag("pagado-en-linea-abrir-${tarjeta.orderId}"),
                    ) { Text(textoDeAbrir(tarjeta, sinConexion, ocupado)) }
                }
            }
            if (!puedeAbrir) {
                Text(TextosPedidosEnLinea.PAGADOS_EN_LINEA_SIN_PERMISO, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun BuscadorDeFolios(texto: String, onCambio: (String) -> Unit) {
    OutlinedTextField(
        value = texto,
        onValueChange = onCambio,
        singleLine = true,
        placeholder = { Text(TextosPedidosEnLinea.BUSCAR_FOLIO) },
        leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
        trailingIcon = {
            if (texto.isNotEmpty()) {
                IconButton(onClick = { onCambio("") }, modifier = Modifier.size(ALTO_MINIMO)) {
                    Icon(Icons.Outlined.Close, contentDescription = TextosPedidosEnLinea.LIMPIAR_BUSQUEDA)
                }
            }
        },
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("buscador-folios"),
    )
}

@Composable
internal fun CabeceraDeFolios(titulo: String, numero: Int, guardadoHaceMin: Long?, etiqueta: String) {
    Row(
        Modifier.padding(top = AvoqadoTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
    ) {
        Text("$titulo ($numero)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.testTag(etiqueta))
        // Sin red la lista sale del aparato: se dice qué tan vieja es (la hora de cada vencimiento ya es fija).
        guardadoHaceMin?.let {
            Text(TextosPedidosEnLinea.deHaceMin(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun Mensaje(titulo: String, ayuda: String, etiqueta: String) {
    Column(Modifier.fillMaxWidth().testTag(etiqueta), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs)) {
        Text(titulo, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
        Text(ayuda, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun CargarMas(mostrados: Int, total: Int, apagado: Boolean, etiqueta: String, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            TextosPedidosEnLinea.mostrandoDe(mostrados, maxOf(total, mostrados)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(onClick = onClick, enabled = !apagado, modifier = Modifier.fillMaxWidth().heightIn(min = ALTO_MINIMO).testTag(etiqueta)) {
            Text(TextosPedidosEnLinea.CARGAR_MAS)
        }
    }
}
