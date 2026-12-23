package com.avoqado.pos.kiosk.presentation

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.avoqado.pos.core.util.palabrasDelPaquete
import com.avoqado.pos.customerdisplay.CountryChip
import com.avoqado.pos.customerdisplay.CountryPicker
import com.avoqado.pos.customerdisplay.NumericPad
import com.avoqado.pos.customerdisplay.QrCode
import com.avoqado.pos.designsystem.components.Country
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.kiosk.domain.CoachAviso
import com.avoqado.pos.kiosk.domain.KioskContent
import com.avoqado.pos.kiosk.domain.KioskPrint
import com.avoqado.pos.kiosk.domain.conListo
import com.avoqado.pos.kiosk.domain.esGris
import com.avoqado.pos.kiosk.domain.renglonDeLaCompra
import com.avoqado.pos.kiosk.domain.resumenDeClases
import com.avoqado.pos.kiosk.domain.textoDeImpresion
import com.avoqado.pos.kiosk.domain.textoDelCoach
import com.avoqado.pos.kiosk.domain.totalConMoneda
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.avoqado.pos.kiosk.domain.vigenciaTexto
import com.avoqado.pos.kiosk.domain.KioskPack
import com.avoqado.pos.kiosk.domain.KioskSession

/**
 * Autoservicio A MANO: identificarse tecleando y comprar un paquete.
 *
 * ⚠️ **Todavía no se llega aquí.** El kiosco de hoy lo maneja el reloj: abre la
 * lista de la clase en curso y se toca un nombre ([KioskScreen]). Estas
 * pantallas son el respaldo para quien no aparece en la lista y el carril de
 * compra, y entran en las rebanadas siguientes — la de compra, con sus pruebas
 * primero, porque toca dinero.
 *
 * Están escritas y compilando a propósito: [com.avoqado.pos.kiosk.domain.KioskDriver]
 * deja sus callbacks en nulo, y una pantalla sin callback NI PINTA su botón.
 */

private val KTitle = 40.sp
private val KBody = 26.sp
private val KAction = 30.sp
private val KDigits = 46.sp
private val KSmall = 20.sp

// MARK: - 2. Se identifica

@Composable
internal fun Identify(
    content: KioskContent.Identify,
    onDigit: (String) -> Unit,
    onDelete: () -> Unit,
    onSearch: () -> Unit,
    onBack: () -> Unit,
    onPickCountry: () -> Unit,
    onCountry: (Country) -> Unit,
) {
    // El selector de país es de la pantalla, no del estado: si la pantalla se vence, se va con ella.
    var picking by remember { mutableStateOf(false) }
    val openPicker = { onPickCountry(); picking = true }
    // 🔴 La cara del cliente de la D3 puede estar ACOSTADA (1280×800, demo de Mindform 26-oct):
    // en una columna el teclado ocupaba todo el alto, «Buscar» quedaba cortado abajo y al
    // bajar a buscarlo se perdía de vista el número tecleado. Acostada va en dos mitades —el
    // número y los botones a la izquierda, el teclado a la derecha— y todo cabe sin scroll.
    // Sólo si hay alto para el teclado entero (la D3 da ~600 dp); una pantalla acostada más
    // chica conserva la columna con scroll de antes (Codex r1, 26-oct).
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth > maxHeight && maxHeight >= TWO_HALVES_MIN_HEIGHT) {
            Row(
                modifier = Modifier.fillMaxSize().padding(AvoqadoTheme.spacing.xl),
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xl),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    IdentifyHeader(content, openPicker, apilado = true)
                    Spacer(Modifier.height(AvoqadoTheme.spacing.xl))
                    IdentifyActions(content, onSearch, onBack)
                }
                Box(Modifier.weight(1f)) {
                    NumericPad(onKey = onDigit, onDelete = onDelete, compact = true)
                }
            }
        } else {
            // Parada: con scroll, porque en 800 px de ancho el teclado no cabe entero con todo.
            Screen(scrollable = true) {
                IdentifyHeader(content, openPicker)
                Spacer(Modifier.height(AvoqadoTheme.spacing.md))
                NumericPad(onKey = onDigit, onDelete = onDelete, compact = true)
                // Espaciador FIJO, no `weight`: dentro de un Column con scroll la altura deja de
                // estar acotada y `weight` no vale.
                Spacer(Modifier.height(AvoqadoTheme.spacing.lg))
                IdentifyActions(content, onSearch, onBack)
            }
        }
        if (picking) {
            CountryPicker(
                onPick = { onCountry(it); picking = false },
                onClose = { onPickCountry(); picking = false },
            )
        }
    }
}

@Composable
private fun IdentifyHeader(content: KioskContent.Identify, onPickCountry: () -> Unit, apilado: Boolean = false) {
    Big("Tu teléfono")
    Spacer(Modifier.height(AvoqadoTheme.spacing.md))

    // La lada se ve y se cambia: con +52 fijo, un teléfono de EE.UU. caía en la ficha de otra persona (Codex r1, D3).
    val numero: @Composable () -> Unit = {
        Text(
            text = formatNational(content.national),
            fontSize = KDigits,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            // Un renglón: partido en dos, los diez dígitos se encimaban (visto en la D3, 16-nov).
            maxLines = 1,
            softWrap = false,
        )
    }
    if (apilado) {
        // Acostada en dos mitades, la lada y los diez dígitos no caben en un renglón: la lada va arriba.
        CountryChip(country = content.country, onClick = onPickCountry)
        Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
        numero()
    } else {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
        ) {
            CountryChip(country = content.country, onClick = onPickCountry)
            numero()
        }
    }

    Spacer(Modifier.height(AvoqadoTheme.spacing.md))

    // Dos fracasos DISTINTOS, y decirlo importa: "no te encontramos" manda
    // a la persona con el mostrador; "se cayó la red" le dice que vuelva a
    // intentar. Un mensaje genérico la deja parada sin saber qué hacer.
    when {
        // Para comprar: no se busca a nadie, sólo se guarda a su nombre.
        content.forPack != null -> Sub("Para guardar tus ${palabrasDelPaquete(content.forPack.productTypes).unidades} a tu nombre.")
        content.notFound -> Note("No encontramos ese número. Pregunta en el mostrador.")
        // El servidor contestó que no: se dice su motivo (no es falta de red).
        content.rejection != null -> Note(content.rejection)
        // Sin red y sin poder guardarlo (el aparato nunca oyó al servidor desde que arrancó): el QR sí sirve.
        // En gris: sin conexión es un estado normal, nunca el rojo de un error.
        content.failed -> Sub("Sin conexión. Escanea el QR con tu celular o pide ayuda en el mostrador.")
        else -> Sub("Con el número que usaste al reservar.")
    }
}

@Composable
private fun IdentifyActions(content: KioskContent.Identify, onSearch: () -> Unit, onBack: () -> Unit) {
    if (content.searching) {
        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
    } else {
        PrimaryAction(if (content.forPack != null) "Continuar" else "Buscar", enabled = content.canSearch, onClick = onSearch)
    }
    Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
    // «Regresar» y no «Cancelar»: lleva de vuelta a la lista de la clase.
    GhostAction("Regresar", onClick = onBack)
}

private val TWO_HALVES_MIN_HEIGHT = 480.dp

/** "5512345678" -> "55 1234 5678". Sólo presentación; más de 10 dígitos (otra lada) van seguidos. */
private fun formatNational(digits: String): String = when {
    digits.isEmpty() -> "—"
    digits.length > 10 -> digits
    digits.length <= 2 -> digits
    digits.length <= 6 -> "${digits.take(2)} ${digits.drop(2)}"
    else -> "${digits.take(2)} ${digits.drop(2).take(4)} ${digits.drop(6)}"
}

// MARK: - 3. Su clase

@Composable
internal fun Found(
    content: KioskContent.Found,
    onCheckIn: (KioskSession) -> Unit,
    onSeePacks: () -> Unit,
    onDone: () -> Unit,
) {
    Screen {
        Spacer(Modifier.weight(1f))
        Big("Hola, ${content.customerName}")
        Spacer(Modifier.height(AvoqadoTheme.spacing.lg))

        if (content.sessions.isEmpty()) {
            // Venir sin reserva NO es un error: es quien pasa a comprar. Por eso
            // esta pantalla ofrece paquetes en vez de disculparse.
            Sub("Hoy no tienes ninguna clase agendada.")
        } else {
            content.sessions.forEach { s ->
                SessionCard(s) { onCheckIn(s) }
                Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
            }
        }

        if (content.failed) {
            Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
            Note("No pudimos confirmar tu llegada. Avisa en el mostrador.")
        }

        Spacer(Modifier.weight(1f))
        if (LocalKioskApretado.current) {
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                GhostAction("Ver paquetes", modifier = Modifier.weight(1f), onClick = onSeePacks)
                GhostAction("Listo", modifier = Modifier.weight(1f), onClick = onDone)
            }
        } else {
            GhostAction("Ver paquetes", onClick = onSeePacks)
            Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
            GhostAction("Listo", onClick = onDone)
        }
    }
}

@Composable
private fun SessionCard(session: KioskSession, onCheckIn: () -> Unit) {
    val apretado = LocalKioskApretado.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(if (apretado) AvoqadoTheme.spacing.md else AvoqadoTheme.spacing.lg),
    ) {
        Text(session.title, fontSize = if (apretado) 22.sp else KAction, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(AvoqadoTheme.spacing.xxs))
        Text(
            text = listOfNotNull(session.timeLabel, session.staffLabel).joinToString(" · "),
            fontSize = if (apretado) 18.sp else KBody,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(if (apretado) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.md))
        if (session.alreadyCheckedIn) {
            // Ya llegó: se lo confirmamos, no se lo volvemos a pedir. Un botón
            // que repite algo ya hecho invita a tocarlo dos veces.
            Text(
                text = "Ya confirmaste tu llegada",
                fontSize = if (apretado) 18.sp else KBody,
                fontWeight = FontWeight.SemiBold,
                color = Success,
            )
        } else {
            PrimaryAction("Confirmar que llegué", onClick = onCheckIn)
        }
    }
}

// MARK: - 4. Listo

@Composable
internal fun CheckedIn(content: KioskContent.CheckedIn) {
    if (content.offline) {
        // Asistencia verificada: guardada sin red. En gris y sin nombre; nunca en el rojo de un error.
        Screen {
            Spacer(Modifier.weight(1f))
            Checkmark()
            Spacer(Modifier.height(AvoqadoTheme.spacing.xl))
            Big("Tu llegada quedó guardada")
            Spacer(Modifier.height(AvoqadoTheme.spacing.md))
            Sub(if (content.waiting) "Se registra sola en un momento." else "Sin conexión · Se registra sola cuando vuelva el internet.")
            Spacer(Modifier.height(AvoqadoTheme.spacing.md))
            Text("Puedes pasar", fontSize = KBody, fontWeight = FontWeight.SemiBold, color = Success)
            Spacer(Modifier.weight(1f))
        }
        return
    }
    Screen {
        Spacer(Modifier.weight(1f))
        Checkmark()
        Spacer(Modifier.height(AvoqadoTheme.spacing.xl))
        Big("Listo, ${content.customerName}")
        Spacer(Modifier.height(AvoqadoTheme.spacing.md))
        // El separador sólo si hay las dos partes: por el respaldo del teléfono la hora
        // llega vacía (el servidor devuelve la clase, no su etiqueta formateada) y quedaba
        // un "·" colgando al final. Se vio en la D3, de frente al cliente.
        // Lugar y coach, lo mismo que dice el renglón al tocar su nombre en la lista.
        val s = content.session
        Sub(listOfNotNull(s.title.takeIf { it.isNotBlank() }, s.timeLabel.takeIf { it.isNotBlank() }, s.spotLabel, s.staffLabel).joinToString(" · "))
        Spacer(Modifier.height(AvoqadoTheme.spacing.md))
        Text("Puedes pasar", fontSize = KBody, fontWeight = FontWeight.SemiBold, color = Success)
        Spacer(Modifier.weight(1f))
    }
}

// MARK: - 5. Comprar un paquete

@Composable
internal fun Offer(
    content: KioskContent.Offer,
    onToggle: (String) -> Unit,
    onBuy: () -> Unit,
    onBack: () -> Unit,
) {
    // Founder (1-dic): «se ve enorme en pantalla grande o chica… tienen que scrollear para ver los paquetes». Todo se mide con
    // el ANCHO de la cara ([k]: 1 en la grande de la D3, 1280 dp): letra, aire y tarjetas proporcionados, y en horizontal los
    // paquetes van en cuadrícula (2 columnas; 3 con más de 4). Con 4-6 paquetes caben sin desplazarse en las dos caras.
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val k = (maxWidth / 1280.dp).coerceIn(0.75f, 1.2f)
        val columnas = when {
            maxWidth <= maxHeight -> 1
            content.packs.size > 4 && maxWidth >= 900.dp -> 3
            else -> 2
        }.coerceAtMost(content.packs.size.coerceAtLeast(1))
        val hueco = (10 * k).dp
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = (20 * k).dp, vertical = (14 * k).dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val titulo = (28 * k).sp
            Text("Paquetes", fontSize = titulo, lineHeight = titulo * 1.2f, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
            Text(
                if (content.changed) "El paquete cambió. Revisa el precio y la vigencia antes de pagar." else "Elige uno y págalo con tu teléfono.",
                fontSize = (17 * k).coerceAtLeast(15f).sp,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(hueco))

            // 🔴 Sólo la lista se desliza (si de verdad no caben); «Comprar» y «Cancelar» siempre a la vista. En la cara del
            // cliente de la D3 (800 px) tres paquetes empujaban «Cancelar» fuera de la pantalla (D3 de la oficina, 28-oct).
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .testTag(PAQUETES_DEL_KIOSCO)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(hueco),
            ) {
                if (content.loading) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = (24 * k).dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(Modifier.size((28 * k).dp), color = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(AvoqadoTheme.spacing.md))
                        Text("Cargando paquetes…", fontSize = (18 * k).coerceAtLeast(15f).sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                content.packs.chunked(columnas).forEach { fila ->
                    // Cada tarjeta con su alto natural: igualarlas con el alto intrínseco las medía con otro ancho y cortaba el
                    // texto (Codex código r7 #40).
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(hueco), verticalAlignment = Alignment.Top) {
                        fila.forEach { p ->
                            val elegido = p.id == content.selectedId
                            PackCard(p, selected = elegido, alaVista = content.changed && elegido, k = k, modifier = Modifier.weight(1f)) {
                                onToggle(p.id)
                            }
                        }
                        repeat(columnas - fila.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
            Spacer(Modifier.height(hueco))

            // Founder (1-dic): «los botones de elige paquete y cancelar mejor posicionados». En las DOS caras, un renglón fijo,
            // compacto y centrado con tope de ancho: «Cancelar» secundario a la izquierda, comprar principal y más ancho.
            val comprar = content.selected?.let { "Comprar ${it.name}" } ?: "Elige un paquete"
            CompositionLocalProvider(LocalKioskApretado provides true) {
                Row(
                    modifier = Modifier.widthIn(max = BOTONES_DE_LA_TIENDA_MAX).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GhostAction("Cancelar", modifier = Modifier.weight(1f), onClick = onBack)
                    PrimaryAction(comprar, enabled = content.selected != null, modifier = Modifier.weight(2f), onClick = onBuy)
                }
            }
        }
    }
}

/** Lo más ancho que llega el renglón «Cancelar | Comprar …» de la tienda (en 1920 px no va de orilla a orilla). */
private val BOTONES_DE_LA_TIENDA_MAX = 820.dp

/** La lista de paquetes de la tienda del kiosco (las pruebas miden si cabe sin desplazarse). */
internal const val PAQUETES_DEL_KIOSCO = "PaquetesDelKiosco"

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PackCard(
    pack: KioskPack,
    selected: Boolean,
    alaVista: Boolean = false,
    k: Float,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    // hz:5e806e4b:D1 — con «El paquete cambió» la lista vuelve arriba y, si el elegido no era el primero, su precio nuevo quedaba
    // fuera de la vista (D3, 1280×800: se ve paquete y medio). Se trae a la vista en cuanto la lista ya está pintada.
    val aLaVista = remember { BringIntoViewRequester() }
    LaunchedEffect(alaVista) {
        if (alaVista) {
            withFrameNanos { }
            aLaVista.bringIntoView()
        }
    }
    val nombre = (22 * k).coerceAtLeast(18f).sp
    val letraDetalle = (15 * k).coerceAtLeast(14f).sp
    Column(
        modifier = modifier
            .bringIntoViewRequester(aLaVista)
            .clip(RoundedCornerShape(16.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.surfaceVariant
                else MaterialTheme.colorScheme.surfaceContainerHigh,
            )
            .clickable(onClick = onClick)
            .heightIn(min = 48.dp)
            .padding((12 * k).dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            // Codex código r7 #40: el nombre ENTERO, en las dos caras (dos paquetes pueden distinguirse sólo al final).
            Text(
                pack.name,
                fontSize = nombre,
                lineHeight = nombre * 1.15f,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width((8 * k).dp))
            Text(pesos(pack.priceCents), fontSize = nombre, lineHeight = nombre * 1.15f, fontWeight = FontWeight.Bold, maxLines = 1)
        }
        Spacer(Modifier.height((4 * k).dp))
        // La vigencia va primero para que nunca se corte; el detalle, a lo más 2 renglones (Codex r1 #19: una descripción larga
        // se llevaba la altura). Codex r3 #39: el paquete ELEGIDO enseña su detalle completo (dos iguales se distinguen por él).
        Text(
            listOfNotNull(vigenciaTexto(pack.validityDays, pack.startsOnFirstClass == true, pack.productTypes), pack.detail).joinToString(" · "),
            fontSize = letraDetalle,
            lineHeight = letraDetalle * 1.25f,
            maxLines = if (selected) Int.MAX_VALUE else 2,
            overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Centavos -> "$1,800". El precio ya viene del catálogo; aquí sólo se pinta. */
private fun pesos(cents: Int): String {
    val whole = cents / 100
    val miles = "$" + whole.toString().reversed().chunked(3).joinToString(",").reversed()
    // Codex r1 #20 (30-nov): $199.50 salía «$199» y Stripe cobraba $199.50. Los centavos sólo si los hay.
    return if (cents % 100 == 0) miles else miles + "." + (cents % 100).toString().padStart(2, '0')
}

// MARK: - 6. Pasa tu tarjeta

@Composable
internal fun Paying(content: KioskContent.Paying, onBack: () -> Unit) {
    // 🔴 «Regresar» SIEMPRE a la vista (D3): antes esta pantalla no tenía salida ni vencía, y quien
    // se arrepentía dejaba su QR en la entrada. Acostada (la cara del cliente de la D3, ~600 dp de
    // alto) el QR va a la izquierda y lo demás a la derecha: en una columna el botón quedaba cortado.
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth > maxHeight) {
            Row(
                modifier = Modifier.fillMaxSize().padding(AvoqadoTheme.spacing.xl),
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xl),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { PayingQr(content) }
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    PayingInfo(content)
                    Spacer(Modifier.height(AvoqadoTheme.spacing.xl))
                    GhostAction("Regresar", onClick = onBack)
                }
            }
        } else {
            Screen(scrollable = true) {
                PayingQr(content)
                Spacer(Modifier.height(AvoqadoTheme.spacing.xl))
                PayingInfo(content)
                Spacer(Modifier.height(AvoqadoTheme.spacing.xl))
                GhostAction("Regresar", onClick = onBack)
            }
        }
    }
}

@Composable
private fun PayingQr(content: KioskContent.Paying) {
    when {
        content.failed -> Note("No pudimos preparar el pago. Pide ayuda en el mostrador.")
        content.payUrl == null -> CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
        else -> QrCode(content = content.payUrl, size = if (LocalKioskApretado.current) 220.dp else 260.dp)
    }
}

@Composable
private fun PayingInfo(content: KioskContent.Paying) {
    Big("Escanea para pagar")
    Spacer(Modifier.height(AvoqadoTheme.spacing.md))
    // 🔴 Se paga en SU teléfono, no aquí: este aparato no tiene lector y, sobre todo,
    // nadie debería meter su tarjeta en la pantalla compartida de la entrada.
    Sub("Con la cámara de tu teléfono.")
    Spacer(Modifier.height(AvoqadoTheme.spacing.lg))
    Text(
        text = pesos(content.pack.priceCents),
        fontSize = if (LocalKioskApretado.current) 40.sp else 56.sp,
        fontWeight = FontWeight.Bold,
    )
    Spacer(Modifier.height(AvoqadoTheme.spacing.xs))
    Sub(content.pack.name)
    Spacer(Modifier.height(AvoqadoTheme.spacing.lg))
    // La pantalla cambia sola a «¡Listo!» cuando el servidor ya entregó las clases; antes de
    // eso no se promete nada que no haya pasado.
    val unidades = palabrasDelPaquete(content.pack.productTypes).unidades
    Sub("Tus $unidades aparecen ${if (unidades == "clases") "solas" else "solos"} al terminar el pago.")
}

/**
 * «Compra confirmada» (diseño r3/r4 · D4): paquete, folio, clases, vigencia y total con su moneda. 🔴 Sin nombre ni correo
 * (r4 #31). [Imprimir recibo] sólo con impresora integrada; lo que pasa al imprimir se dice abajo, en gris.
 */
@Composable
internal fun Purchased(content: KioskContent.Purchased, onPrint: (() -> Unit)?, onDone: () -> Unit) {
    val apretado = LocalKioskApretado.current
    val compra = content.purchase
    Screen {
        Spacer(Modifier.weight(1f))
        Checkmark()
        Spacer(Modifier.height(if (apretado) AvoqadoTheme.spacing.md else AvoqadoTheme.spacing.xl))
        Big("Compra confirmada")
        Spacer(Modifier.height(AvoqadoTheme.spacing.xs))
        Text(
            compra?.packName ?: content.pack.name,
            fontSize = if (apretado) 22.sp else KAction,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(AvoqadoTheme.spacing.xs))
        if (compra != null) {
            Sub("Folio ${compra.ref}")
            // El total del SERVIDOR (Codex código r1 #15); un SERVIDOR viejo no lo manda y se juntan los renglones.
            (resumenDeClases(compra) ?: compra.items.takeIf { it.isNotEmpty() }?.joinToString(" · ", transform = ::renglonDeLaCompra))
                ?.let { Sub(it) }
            Sub(content.vigencia)
            Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
            Text(
                totalConMoneda(compra.amountPaidCents, compra.currency),
                fontSize = if (apretado) 30.sp else 40.sp,
                fontWeight = FontWeight.Bold,
            )
        } else {
            // SERVIDOR viejo, sin `purchase`: lo que sí sabemos.
            Sub(content.vigencia)
            Sub("Tus ${palabrasDelPaquete(content.pack.productTypes).unidades} ya están en tu cuenta.")
        }
        content.printing?.let {
            Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
            Sub(textoDeImpresion(it))
        }
        Spacer(Modifier.weight(1f))
        // En un renglón en las dos caras: apilados, en la grande (720 dp) no cabían con un paquete de varias clases.
        val imprimir = onPrint?.takeIf { content.canPrint && compra != null }
        Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            if (imprimir != null) {
                GhostAction(
                    if (content.printing == KioskPrint.Sending) "Mandando…" else "Imprimir ticket",
                    modifier = Modifier.weight(1f),
                    onClick = imprimir,
                )
            }
            PrimaryAction("Listo", modifier = Modifier.weight(1f), onClick = onDone)
        }
    }
}

// MARK: - 7. Coach (contratos §1, diseño r4: un solo paso)

/**
 * La coach escribe su PIN y toca [Registrar]: el SERVIDOR decide si es su entrada o su salida. El PIN se pinta como puntos y
 * el teclado es el del kiosco (la ventana no recibe el del sistema). Sin red y «no supimos» van en gris, nunca en rojo.
 */
@Composable
internal fun Coach(
    content: KioskContent.Coach,
    onDigit: (String) -> Unit,
    onDelete: () -> Unit,
    onRegister: () -> Unit,
    onCancel: () -> Unit,
    onDone: () -> Unit = {},
) {
    val aviso = content.aviso
    if (aviso is CoachAviso.Hecho) {
        // El resultado, en grande; se va solo a los 6 s. Founder (1-dic): el de éxito trae «Listo» para no esperarlos.
        Screen {
            Spacer(Modifier.weight(1f))
            Big(textoDelCoach(aviso))
            Spacer(Modifier.weight(1f))
            if (conListo(aviso.resultado)) {
                PrimaryAction("Listo", modifier = Modifier.widthIn(max = 420.dp), onClick = onDone)
            }
        }
        return
    }
    val apretado = LocalKioskApretado.current
    val tecleando = !content.sending && aviso !is CoachAviso.Espera
    val cabeza: @Composable () -> Unit = {
        Big("Escribe tu PIN para registrar tu entrada o tu salida")
        Spacer(Modifier.height(AvoqadoTheme.spacing.md))
        Text(
            text = if (content.pin.isEmpty()) "—" else "●".repeat(content.pin.length),
            fontSize = if (apretado) 34.sp else KDigits,
            fontWeight = FontWeight.Bold,
            letterSpacing = 4.sp,
            maxLines = 1,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
        when {
            content.sending -> Sub("Registrando…")
            aviso != null -> if (aviso.esGris()) Sub(textoDelCoach(aviso)) else Note(textoDelCoach(aviso))
        }
    }
    val botones: @Composable () -> Unit = {
        PrimaryAction("Registrar", enabled = content.canRegister, onClick = onRegister)
        Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
        // Mientras se manda no hay salida: la respuesta tiene que verse (el conductor también lo cuida).
        GhostAction("Cancelar", onClick = { if (!content.sending) onCancel() })
    }
    val teclado: @Composable () -> Unit = {
        NumericPad(
            onKey = { if (tecleando) onDigit(it) },
            onDelete = { if (tecleando) onDelete() },
            compact = true,
            keyHeight = if (apretado) 60.dp else null,
        )
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth > maxHeight && maxHeight >= TWO_HALVES_MIN_HEIGHT) {
            Row(
                modifier = Modifier.fillMaxSize().padding(if (apretado) AvoqadoTheme.spacing.lg else AvoqadoTheme.spacing.xl),
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xl),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    cabeza()
                    Spacer(Modifier.height(AvoqadoTheme.spacing.lg))
                    botones()
                }
                Box(Modifier.weight(1f)) { teclado() }
            }
        } else {
            Screen(scrollable = true) {
                cabeza()
                Spacer(Modifier.height(AvoqadoTheme.spacing.md))
                teclado()
                Spacer(Modifier.height(AvoqadoTheme.spacing.lg))
                botones()
            }
        }
    }
}
