package com.avoqado.pos.onlineorders.presentation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import java.time.Instant

/**
 * Los diálogos que una tarjeta pide a la bandeja (viven fuera de la lista). CANCELAR_FOLIO (A3): el de «Por pagar», con su texto.
 * PREPARAR_YA (hz:a5bfc2b4:D1): el de uno de «Por entregar» que espera la hora de su salida.
 */
enum class TipoDeDialogo { ACEPTAR, RECHAZAR, CANCELAR, CANCELAR_FOLIO, CANCELAR_GUARDADO, PREPARAR_YA }

/** En qué sección de la bandeja vive la tarjeta: de ella dependen sus acciones. */
enum class SeccionDePedido { POR_ACEPTAR, EN_PREPARACION, LISTOS, HOY }

/** ¿El pedido ya no debe nada? «Pagado» (en línea) o saldo en cero. */
internal fun estaPagado(pedido: OnlineOrder): Boolean = pedido.paymentStatus == "PAID" || pedido.remainingCents <= 0

/** Cancelar sólo aplica a un pedido SIN dinero: nada cobrado ni abonado. */
internal fun sinDinero(pedido: OnlineOrder): Boolean = pedido.paymentStatus == "PENDING" && pedido.remainingCents >= pedido.totalCents

/**
 * Permisos 4e-1 (hz:1c2e2347:D7): «Cancelar» de la tarjeta. En la base sólo existía dentro del bloque de acciones (`orders:update`) Y pedía
 * cancelar: con el PIN de gerente apagado ([muestraAcciones] == `orders:update`) se ve como hoy; con el PIN prendido [muestraAcciones] es
 * verdadero y manda [muestraCancelar] (Codex código r1 #3).
 */
internal fun verCancelarEnLaTarjeta(pedido: OnlineOrder, muestraAcciones: Boolean, muestraCancelar: Boolean): Boolean =
    muestraAcciones && muestraCancelar && sinDinero(pedido)

internal fun esTarjetaEnLinea(pedido: OnlineOrder): Boolean = pedido.paymentMode == "CARD_ONLINE"

/** hz:a79a8778:D1: un pedido «pagar al recoger» que todavía debe. El SERVIDOR no lo deja entregar (409 «Cobra el pedido antes de entregarlo.»). */
internal fun faltaCobrar(pedido: OnlineOrder): Boolean = !esTarjetaEnLinea(pedido) && !estaPagado(pedido)

/** «Cobrar» nunca se ofrece en un pedido de tarjeta en línea (la tarjeta se cobra sola al aceptar); en los demás, sólo con saldo. */
internal fun sePuedeCobrar(pedido: OnlineOrder, permiso: Boolean): Boolean = permiso && faltaCobrar(pedido)

/** «Listo» sólo en preparación y sin marca de «Devolviendo…»/«Devuelto»/«No recogido» (como la tarjeta del folio): ese pedido no se entrega. */
internal fun muestraListo(pedido: OnlineOrder, seccion: SeccionDePedido): Boolean =
    seccion == SeccionDePedido.EN_PREPARACION && sePuedeEntregar(pedido)

/** «Aceptar» se apaga mientras el banco confirma el pago de una tarjeta. */
internal fun sePuedeAceptar(pedido: OnlineOrder): Boolean = pedido.cardStatus != "CONFIRMING"

private val CERRADOS_SIN_COMPLETAR = setOf(
    OnlineOrderStatus.REJECTED, OnlineOrderStatus.EXPIRED, OnlineOrderStatus.CANCELLED_BY_CUSTOMER, OnlineOrderStatus.CANCELLED_BY_STAFF,
)

/**
 * Lo que dice el renglón de dinero de la tarjeta: «Pagado», «Cobrar al recoger $X» o, en tarjeta en línea, su propio texto. R2-2: un pedido
 * devuelto, devolviéndose o no recogido dice eso, nunca «Pagado».
 */
internal fun textoDeDinero(pedido: OnlineOrder): String = marcaDelPedido(pedido) ?: when {
    !esTarjetaEnLinea(pedido) -> textoDeDineroEnLocal(pedido)
    pedido.status in CERRADOS_SIN_COMPLETAR ->
        when (pedido.cardChargeStatus) {
            "CAPTURED" -> TextosPedidosEnLinea.TARJETA_COBRADA_DEVUELVELA
            "RELEASED", "ABANDONED", "CAPTURE_FAILED" -> TextosPedidosEnLinea.NO_SE_COBRO_LA_TARJETA
            // RELEASING, AUTHORIZED, CAPTURING u otro: el desenlace no se conoce, nunca se afirma «no se cobró».
            else -> TextosPedidosEnLinea.LIBERANDO_LA_TARJETA
        }
    // Sólo un cargo CAPTURED afirma la tarjeta: la cuenta pudo pagarse por otro camino y la tarjeta se soltó.
    estaPagado(pedido) -> if (pedido.cardChargeStatus == "CAPTURED") TextosPedidosEnLinea.PAGADO_CON_TARJETA else TextosPedidosEnLinea.PAGADO
    pedido.cardStatus == "CONFIRMING" -> TextosPedidosEnLinea.CONFIRMANDO_PAGO
    else -> TextosPedidosEnLinea.TARJETA_SE_COBRA_AL_ACEPTAR
}

private fun textoDeDineroEnLocal(pedido: OnlineOrder): String = when {
    estaPagado(pedido) -> TextosPedidosEnLinea.PAGADO
    // hz:15ec4b14:D12: rechazado, vencido o cancelado: ya no hay nada que cobrar al recoger.
    pedido.status in CERRADOS_SIN_COMPLETAR && sinDinero(pedido) -> TextosPedidosEnLinea.NO_SE_COBRO
    else -> TextosPedidosEnLinea.cobrarAlRecoger(formatoPesos(pedido.remainingCents))
}

/**
 * Una tarjeta de pedido. Acciones por sección (spec A3):
 * - Por aceptar: Aceptar (10/15/20/30 min) y Rechazar (motivo).
 * - En preparación: Listo, Cobrar, Entregado, y Cancelar (sin dinero, con `orders:cancel-unpaid`).
 * - Listos: Cobrar, Entregado, y Cancelar (igual).
 * - Hoy: sólo lectura.
 * «Cobrar» sólo se muestra si queda saldo; mientras quede, «Entregado» sale apagado (hz:a79a8778:D1).
 * Permisos 4e-1 (hz:1c2e2347:D7): «Aceptar», «Rechazar», «Listo», «Entregado» y «Cancelar» se
 * ven con el permiso O con el «PIN de gerente» prendido ([muestraAcciones], [muestraCancelar]: al tocar, un gerente pone su PIN);
 * «Reimprimir» y «Cobrar» siguen pidiendo `orders:update` ([puedeActualizar]).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OnlineOrderCard(
    pedido: OnlineOrder,
    seccion: SeccionDePedido,
    puedeActualizar: Boolean,
    puedeCancelar: Boolean,
    puedeCobrar: Boolean,
    sinConexion: Boolean,
    ocupado: Boolean,
    /** Permisos 4e-1: ver las acciones autorizables (el permiso o el PIN de gerente prendido); por defecto, el permiso de hoy. */
    muestraAcciones: Boolean = puedeActualizar,
    muestraCancelar: Boolean = puedeCancelar,
    /** Aceptar, rechazar y cancelar piden su diálogo a la bandeja: viven fuera de la lista (la fila puede salir de la ventana). */
    onPedirDialogo: (TipoDeDialogo) -> Unit,
    onListo: () -> Unit,
    onEntregado: () -> Unit,
    /** A5 lo llena: abre el cobro del pedido. En A3 es sólo el botón. */
    onCobrar: () -> Unit,
    /** Vuelve a sacar la comanda en este aparato, sin reclamar. */
    onReimprimir: () -> Unit = {},
    modifier: Modifier = Modifier,
    /** hz:be9ff982:D1: la hora del SERVIDOR, para decir el día de uno que no se pidió hoy. */
    ahoraDelServidor: Instant = Instant.now(),
    /** hz:24d26862:D4: lo que mueve esta tarjeta en la lista: al cambiar, sus botones esperan su medio segundo ([sinToqueRepetido]). */
    lugar: Any? = null,
) {
    val espacio = AvoqadoTheme.spacing
    Card(
        modifier = modifier.fillMaxWidth().testTag("pedido-${pedido.orderId}"),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(Modifier.padding(espacio.lg), verticalArrangement = Arrangement.spacedBy(espacio.sm)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(
                    TextosPedidosEnLinea.pedidoNumero(pedido.orderNumber),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(horaDelPedido(pedido, ahoraDelServidor), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(TextosPedidosEnLinea.PARA_RECOGER, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val cliente = listOfNotNull(pedido.customerName?.takeIf { it.isNotBlank() }, pedido.customerPhone?.takeIf { it.isNotBlank() })
            if (cliente.isNotEmpty()) Text(cliente.joinToString(" · "), style = MaterialTheme.typography.bodyMedium)

            pedido.items.forEach { renglon ->
                Column {
                    Text("${renglon.quantity} × ${renglon.name}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    renglon.modifiers.forEach { m ->
                        Text(
                            "   + ${if (m.quantity > 1) "${m.quantity} × " else ""}${m.name}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    renglon.note?.takeIf { it.isNotBlank() }?.let {
                        Text("   “$it”", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            pedido.note?.takeIf { it.isNotBlank() }?.let {
                Text("Nota: $it", style = MaterialTheme.typography.bodyMedium)
            }
            // hz:6124f3f4:D1: por qué el total es menor que la suma de sus productos, igual que en «Por pagar».
            BeneficiosDelFolio(pedido)

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(textoDeDinero(pedido), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                Text(formatoPesos(pedido.totalCents), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }

            if (seccion == SeccionDePedido.HOY) {
                TextosPedidosEnLinea.textoDelMotivo(pedido.rejectReason)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("motivo-${pedido.orderId}"))
                }
            }

            // Permisos 4e-1: antes un solo `puedeActualizar` abría todo el bloque; ahora cada botón trae su condición y el bloque se pinta si
            // se ve alguno. «Reimprimir» y «Cobrar» no son autorizables: siguen con `orders:update` aunque el bloque se pinte por otro botón.
            val verListo = muestraAcciones && muestraListo(pedido, seccion)
            val verCobrar = puedeActualizar && sePuedeCobrar(pedido, puedeCobrar)
            val verEntregado = muestraAcciones && sePuedeEntregar(pedido)
            // hz:a79a8778:D1: mientras deba, «Entregado» sale apagado con su porqué (como el DASHBOARD): el SERVIDOR lo rechazaría.
            val debe = faltaCobrar(pedido)
            val verCancelar = verCancelarEnLaTarjeta(pedido, muestraAcciones, muestraCancelar)
            val hayAcciones = when (seccion) {
                SeccionDePedido.POR_ACEPTAR -> muestraAcciones
                SeccionDePedido.EN_PREPARACION, SeccionDePedido.LISTOS -> verListo || verCobrar || puedeActualizar || verEntregado || verCancelar
                SeccionDePedido.HOY -> false
            }
            if (hayAcciones) {
                Spacer(Modifier.height(espacio.xxs))
                // Sin red las acciones en línea se apagan con texto neutro; el efectivo («Cobrar») se guarda y sube solo.
                val enLinea = !sinConexion && !ocupado
                FlowRow(horizontalArrangement = Arrangement.spacedBy(espacio.sm), verticalArrangement = Arrangement.spacedBy(espacio.sm)) {
                    when (seccion) {
                        SeccionDePedido.POR_ACEPTAR -> {
                            Button(onClick = { onPedirDialogo(TipoDeDialogo.ACEPTAR) }, enabled = enLinea && sePuedeAceptar(pedido), modifier = Modifier.testTag("aceptar-${pedido.orderId}")) {
                                Text(TextosPedidosEnLinea.ACEPTAR)
                            }
                            OutlinedButton(onClick = { onPedirDialogo(TipoDeDialogo.RECHAZAR) }, enabled = enLinea, modifier = Modifier.testTag("rechazar-${pedido.orderId}")) {
                                Text(TextosPedidosEnLinea.RECHAZAR)
                            }
                        }
                        SeccionDePedido.EN_PREPARACION, SeccionDePedido.LISTOS -> {
                            // Al irse «Cobrar», los de su derecha se recorren.
                            val tocar = sinToqueRepetido(verCobrar to lugar)
                            if (verListo) {
                                Button(onClick = { tocar(onListo) }, enabled = enLinea, modifier = Modifier.testTag("listo-${pedido.orderId}")) {
                                    Text(TextosPedidosEnLinea.LISTO)
                                }
                            }
                            if (verCobrar) {
                                Button(onClick = { tocar(onCobrar) }, enabled = !ocupado, modifier = Modifier.testTag("cobrar-${pedido.orderId}")) {
                                    Text(TextosPedidosEnLinea.COBRAR)
                                }
                            }
                            // La comanda sale en la impresora de ESTE aparato: no necesita red (el servidor no interviene).
                            if (puedeActualizar) {
                                OutlinedButton(onClick = { tocar(onReimprimir) }, enabled = !ocupado, modifier = Modifier.testTag("reimprimir-${pedido.orderId}")) {
                                    Text(TextosPedidosEnLinea.REIMPRIMIR)
                                }
                                // Ronda 3: la comanda de un pedido marcado se puede reimprimir (lo pide una persona), pero junto al botón se dice qué es.
                                marcaDelPedido(pedido)?.let { marca ->
                                    Text(
                                        marca,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.align(Alignment.CenterVertically).testTag("marca-${pedido.orderId}"),
                                    )
                                }
                            }
                            // R2-2: un pedido devuelto, devolviéndose o no recogido no se entrega.
                            if (verEntregado) {
                                OutlinedButton(onClick = { tocar(onEntregado) }, enabled = enLinea && !debe, modifier = Modifier.testTag("entregado-${pedido.orderId}")) {
                                    Text(TextosPedidosEnLinea.ENTREGADO)
                                }
                            }
                            if (verCancelar) {
                                TextButton(onClick = { onPedirDialogo(TipoDeDialogo.CANCELAR) }, enabled = enLinea, modifier = Modifier.testTag("cancelar-${pedido.orderId}")) {
                                    Text(TextosPedidosEnLinea.CANCELAR, color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                        SeccionDePedido.HOY -> Unit
                    }
                }
                val porQueApagado = when {
                    sinConexion -> TextosPedidosEnLinea.REINTENTA
                    seccion != SeccionDePedido.POR_ACEPTAR && verEntregado && debe -> TextosPedidosEnLinea.FALTA_COBRARLO
                    else -> null
                }
                if (porQueApagado != null) {
                    Text(porQueApagado, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
