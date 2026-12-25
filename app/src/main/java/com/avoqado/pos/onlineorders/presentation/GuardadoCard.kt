package com.avoqado.pos.onlineorders.presentation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.onlineorders.domain.DesenlaceDeGuardado
import com.avoqado.pos.onlineorders.domain.GuardadoParaCaja
import java.time.Instant

/** Toque mínimo de 48 dp (los botones de Material miden 40), como [FolioPorPagarCard]. */
private val ALTO_MINIMO = 48.dp

/**
 * Un pedido hecho antes de abrir caja («Se prepara al llegar»): folio en letras separadas, nombre, renglones, total y hasta cuándo vale
 * (o, si lo pidió para cuando termine su clase, para qué salida es: hz:a5bfc2b4:D1).
 * «Ya llegó» abre su cobro (sin red, en gris con «Necesita conexión»; sin permiso de cobro, no se pinta) y «Cancelar pedido» va a
 * 16 dp debajo, igual que «Cancelar folio». Con desenlace (`Venció`/`Cancelado`) sólo se ve la etiqueta, sin botones.
 * hz:be9ff982:D1: uno ya pagado en línea dice «Pagado» (o «Confirmando el pago») y sólo trae «Ya llegó»: ni se cobra ni se cancela desde la caja.
 */
@Composable
fun GuardadoCard(
    guardado: GuardadoParaCaja,
    puedeYaLlego: Boolean,
    puedeCancelar: Boolean,
    sinConexion: Boolean,
    ocupado: Boolean,
    onYaLlego: () -> Unit,
    onCancelar: () -> Unit,
    modifier: Modifier = Modifier,
    /** Codex r2: el «Ya llegó» de OTRO guardado va en camino: éste espera (en gris, sin «Abriendo…»). */
    otroEnCurso: Boolean = false,
    /** hz:a5bfc2b4:D1: la hora del SERVIDOR, para «hoy» y «mañana» de su salida y de hasta cuándo vale. */
    ahoraDelServidor: Instant = Instant.now(),
    /** hz:be9ff982:D1: lo que mueve esta tarjeta en la lista: al cambiar, «Ya llegó» espera su medio segundo ([sinToqueRepetido]). */
    lugar: Any? = null,
) {
    val espacio = AvoqadoTheme.spacing
    val id = guardado.guardadoId ?: guardado.orderId
    Card(
        modifier = modifier.fillMaxWidth().testTag("guardado-$id"),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(Modifier.padding(espacio.lg), verticalArrangement = Arrangement.spacedBy(espacio.sm)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(
                    buildAnnotatedString {
                        append("Folio ")
                        withStyle(SpanStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)) { append(guardado.folio) }
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
                etiquetaDe(guardado)?.let { etiqueta ->
                    // Etiqueta neutra del tema (nunca rojo): dice cómo va; no pide nada.
                    Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.testTag("guardado-desenlace-$id")) {
                        Text(
                            etiqueta,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = espacio.sm, vertical = espacio.xxs),
                        )
                    }
                }
            }
            guardado.nombre?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
            guardado.renglones.forEach { r ->
                Column {
                    Text("${r.cantidad} × ${nombreDelRenglon(r)}", style = MaterialTheme.typography.bodyMedium)
                    r.extras.forEach { (nombre, veces) ->
                        Text(
                            if (veces > 1) "+ $nombre × $veces" else "+ $nombre",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = espacio.md),
                        )
                    }
                    r.nota?.takeIf { it.isNotBlank() }?.let { Text(TextosPedidosEnLinea.notaDelPedido(it), style = MaterialTheme.typography.bodySmall) }
                }
            }
            Text(formatoPesos(guardado.totalCents), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            // hz:a5bfc2b4:D1: uno de salida dice para cuándo es, no hasta cuándo vale.
            // hz:be9ff982:D1: uno que venció sin que el banco confirme sólo dice eso.
            val vencioSinConfirmar = guardado.orderId != null && !guardado.pagado && guardado.desenlace == DesenlaceDeGuardado.VENCIDO
            val paraCuando = guardado.salida?.let { lineaDeSalida(it, ahoraDelServidor) }
                ?: guardado.valeHasta?.let { lineaDeVigencia(it, ahoraDelServidor) }
            paraCuando?.takeUnless { vencioSinConfirmar }?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            // Sólo con el cargo ya cobrado: mientras el banco confirma no hay nada que el dueño pueda devolver.
            if (guardado.pagado && guardado.desenlace == DesenlaceDeGuardado.VENCIDO) {
                Text(TextosPedidosEnLinea.VENCIO_PAGADO, style = MaterialTheme.typography.bodyMedium)
            }
            if (guardado.desenlace == null) {
                if (puedeYaLlego) {
                    val habilitado = yaLlegoHabilitado(guardado, puedeYaLlego, sinConexion, ocupado || otroEnCurso)
                    val tocar = sinToqueRepetido(habilitado to lugar)
                    Button(
                        onClick = { tocar(onYaLlego) },
                        enabled = habilitado,
                        modifier = Modifier.heightIn(min = ALTO_MINIMO).testTag("ya-llego-$id"),
                    ) { Text(if (ocupado && guardado.orderId != null) TextosPedidosEnLinea.AVISANDO else textoDeYaLlego(ocupado, sinConexion)) }
                }
                if (puedeCancelar && guardado.orderId == null) {
                    // 16 dp de «Ya llegó» (8 del renglón + 8 de aquí). Sin red en gris y con su porqué: nunca se esconde.
                    TextButton(
                        onClick = onCancelar,
                        enabled = !sinConexion && !ocupado && !otroEnCurso,
                        modifier = Modifier.padding(top = espacio.sm).heightIn(min = ALTO_MINIMO).testTag("cancelar-guardado-$id"),
                    ) {
                        Text(
                            if (sinConexion) TextosPedidosEnLinea.NECESITA_CONEXION else TextosPedidosEnLinea.CANCELAR_CONFIRMA,
                            color = if (sinConexion) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}

/** «Se prepara al llegar · N», sus notas y las tarjetas (claves `h-al-llegar`, `guardado-…`, `guardados-mas`), dentro de la lista de folios. */
internal fun LazyListScope.seccionAlLlegar(
    guardados: List<GuardadoParaCaja>,
    numero: Int,
    guardadoHaceMin: Long?,
    hayMas: Boolean,
    totalDelServidor: Int,
    sinConexion: Boolean,
    cargandoMas: Boolean,
    ocupados: Set<String>,
    puedeYaLlego: Boolean,
    puedeYaLlegoPagado: Boolean,
    puedeCancelar: Boolean,
    onYaLlego: (GuardadoParaCaja) -> Unit,
    onCancelar: (GuardadoParaCaja) -> Unit,
    ahoraDelServidor: Instant,
    /** Lo que se pinta arriba de esta sección. */
    lugar: Any? = null,
    onCargarMas: () -> Unit,
) {
    // Con desenlace la tarjeta pierde sus botones: también mueve a las de abajo.
    val lugarDeTodas = lugar to guardados.map { it.clave to it.desenlace }
    item(key = "h-al-llegar") {
        Column(Modifier.padding(top = AvoqadoTheme.spacing.sm), verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xxs)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                Text(
                    TextosPedidosEnLinea.seccionAlLlegar(numero),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("seccion-al-llegar"),
                )
                guardadoHaceMin?.let {
                    Text(TextosPedidosEnLinea.deHaceMin(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            notasDeAlLlegar(guardados).forEach {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    items(guardados, key = { "guardado-${it.clave}" }) { g ->
        GuardadoCard(
            guardado = g,
            puedeYaLlego = if (g.orderId != null) puedeYaLlegoPagado else puedeYaLlego,
            puedeCancelar = puedeCancelar,
            sinConexion = sinConexion,
            ocupado = g.guardadoId?.let(::llaveDeYaLlego) in ocupados || "guardado:${g.clave}" in ocupados,
            otroEnCurso = hayYaLlegoEnCurso(ocupados),
            onYaLlego = { onYaLlego(g) },
            onCancelar = { onCancelar(g) },
            ahoraDelServidor = ahoraDelServidor,
            lugar = lugarDeTodas,
        )
    }
    if (hayMas) {
        item(key = "guardados-mas") {
            CargarMas(guardados.size, totalDelServidor, sinConexion || cargandoMas, "cargar-mas-al-llegar", onCargarMas)
        }
    }
}

/** «Cambió desde la noche…»: la caja confirma el total nuevo antes de cobrar. Los dos botones se apagan sin red (el VM tampoco manda). */
@Composable
internal fun DialogoDeCambioDeTotal(cambio: CambioPendiente, sinConexion: Boolean, onCobrar: () -> Unit, onNo: () -> Unit, enCurso: Boolean = false) {
    // hz:24d26862:D5: sale cuando el SERVIDOR contesta: el toque que se repite en «Ya llegó» cobraría el total nuevo sin que se leyera.
    val tocar = sinToqueRepetido(cambio)
    AvoqadoDialog(
        title = "Folio ${cambio.guardado.folio}",
        description = textoDeCambioDeTotal(cambio.cambio),
        onDismiss = onNo,
        actionButton = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md)) {
                OutlinedButton(onClick = onNo, modifier = Modifier.weight(1f).heightIn(min = ALTO_MINIMO).testTag("cambio-de-total-no")) {
                    Text(TextosPedidosEnLinea.NO_COBRAR)
                }
                Button(
                    onClick = { tocar(onCobrar) },
                    enabled = !sinConexion && !enCurso,
                    modifier = Modifier.weight(1f).heightIn(min = ALTO_MINIMO).testTag("cambio-de-total-cobrar"),
                ) { Text(TextosPedidosEnLinea.cobrarMonto(pesosDelServidor(cambio.cambio.ahora))) }
            }
        },
    ) {}
}

/** «¿Cancelar el pedido W4K7 de Ana? No se le cobra nada.» Siempre pregunta. */
@Composable
internal fun DialogoDeCancelarGuardado(guardado: GuardadoParaCaja, sinConexion: Boolean, onSi: () -> Unit, onNo: () -> Unit) {
    val tocar = sinToqueRepetido(guardado.clave)
    AvoqadoDialog(
        title = TextosPedidosEnLinea.CANCELAR_CONFIRMA,
        description = TextosPedidosEnLinea.cancelarGuardadoPregunta(guardado.folio, guardado.nombre),
        onDismiss = onNo,
        actionButton = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md)) {
                OutlinedButton(onClick = onNo, modifier = Modifier.weight(1f).heightIn(min = ALTO_MINIMO).testTag("cancelar-guardado-no")) {
                    Text(TextosPedidosEnLinea.NO_CANCELAR)
                }
                Button(
                    onClick = { tocar(onSi) },
                    enabled = !sinConexion,
                    modifier = Modifier.weight(1f).heightIn(min = ALTO_MINIMO).testTag("cancelar-guardado-si"),
                ) { Text(TextosPedidosEnLinea.CANCELAR_CONFIRMA) }
            }
        },
    ) {}
}
