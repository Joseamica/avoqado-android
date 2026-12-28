package com.avoqado.pos.cashdrawer.presentation

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo
import com.avoqado.pos.cashdrawer.data.ConteoSospechoso
import com.avoqado.pos.cashdrawer.data.PiezaDeEfectivo
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.SobranteQueNoLlegaALaHoja
import com.avoqado.pos.designsystem.components.sinElegirseConTab
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.LocalEsOscuro

internal const val CONTAR_BILLETES = "Contar billetes y monedas"
internal const val USAR_ESTE_TOTAL = "Usar este total"
internal const val OTRO_IMPORTE = "Otro importe"

internal val ConteoSaver = Saver<ConteoDeEfectivo, ArrayList<String>>(
    save = { ArrayList(it.guardar()) },
    restore = { ConteoDeEfectivo.recuperar(it) },
)

private val CANTIDAD = Regex("\\d{0,4}")

/** Desde este ancho caben billetes y monedas lado a lado. */
private val ANCHO_DE_DOS_COLUMNAS = 580.dp

/** El total y un par de renglones: con menos alto que éste no cabrían los dos. */
private val ALTO_MINIMO = 220.dp

/**
 * Debajo del campo del total: el botón para contar pieza por pieza o, si el total del campo salió de ahí, lo contado y «Editar». Si la
 * cajera escribe otro total a mano, el resumen se va: nunca contradice al número. [totalCents] es null con el campo vacío.
 */
@Composable
internal fun LlamadaAContar(conteo: ConteoDeEfectivo, totalCents: Int?, enabled: Boolean, onContar: () -> Unit) {
    if (!conteo.vacio && conteo.totalCents == totalCents) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = conteo.resumen,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onContar, enabled = enabled) { Text("Editar", fontWeight = FontWeight.SemiBold) }
        }
        return
    }
    Button(
        onClick = onContar,
        enabled = enabled,
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        modifier = Modifier.fillMaxWidth().padding(top = AvoqadoTheme.spacing.sm).heightIn(min = 48.dp),
    ) {
        Text(
            text = CONTAR_BILLETES,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/**
 * hz:1d0a1223:D1: la cuenta pieza por pieza, dentro de la misma hoja de «Abrir caja» o «Cerrar caja». Sólo suma. 🔴 Nunca enseña lo que
 * espera el sistema: el conteo sigue siendo a ciegas. El único color es el del dinero, para reconocer cada pieza de un vistazo.
 *
 * [onCambiar] recibe el cambio y no el conteo ya hecho: dos toques seguidos en «+» suman dos aunque la pantalla no se haya repintado.
 */
@Composable
internal fun ColumnScope.ContarEfectivo(
    conteo: ConteoDeEfectivo,
    instruccion: String,
    onCambiar: ((ConteoDeEfectivo) -> ConteoDeEfectivo) -> Unit,
    onVolver: () -> Unit,
    onUsar: () -> Unit,
    modifier: Modifier = Modifier,
    conDedo: Boolean = false,
) {
    val spacing = AvoqadoTheme.spacing
    val foco = LocalFocusManager.current
    // Billetes, monedas y «Otro importe», en ese orden: el Enter de WINDOWS y el «Siguiente» del teclado van al que sigue.
    val campos = remember { List(PiezaDeEfectivo.entries.size + 1) { FocusRequester() } }
    val boton = remember { FocusRequester() }
    val esEscritorio = LocalEsEscritorio.current
    BoxWithConstraints(modifier = Modifier.weight(1f, fill = false).imePadding().fillMaxWidth().then(modifier)) {
        val alto = maxHeight
        // Donde no caben el total y un par de renglones, el total se desliza con la lista.
        val baja = alto < ALTO_MINIMO
        Column {
            // 🔴 Lo que rodea a los campos no cambia con el alto: quitarles o ponerles el deslizamiento rearma la pantalla cuando se abre el
            // teclado, con un campo activo adentro, y tocar otro campo cerraba la app (visto en una tableta de 8"). Sólo se muda el total.
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .nestedScroll(SobranteQueNoLlegaALaHoja) // lo que sobra no baja la hoja
                    .verticalScroll(rememberScrollState()),
            ) {
                // En WINDOWS, contando no hay barrita ni X arriba: el título necesita su propio aire.
                val aire = if (esEscritorio) spacing.md else 0.dp
                Box(modifier = Modifier.fillMaxWidth().padding(top = aire).padding(horizontal = spacing.sm), contentAlignment = Alignment.Center) {
                    IconButton(onClick = onVolver, modifier = Modifier.align(Alignment.CenterStart)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Volver", tint = MaterialTheme.colorScheme.onSurface)
                    }
                    Text(
                        text = CONTAR_BILLETES,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 52.dp),
                    )
                }
                BoxWithConstraints(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.xxl),
                ) {
                    val billetes: @Composable ColumnScope.() -> Unit = {
                        Renglones("Billetes", PiezaDeEfectivo.entries.filter { it.esBillete }, conteo, campos, alto, onCambiar)
                    }
                    val monedas: @Composable ColumnScope.() -> Unit = {
                        Renglones("Monedas", PiezaDeEfectivo.entries.filterNot { it.esBillete }, conteo, campos, alto, onCambiar)
                    }
                    val otro: @Composable ColumnScope.() -> Unit = {
                        OtroImporte(conteo.otro, campos.last(), boton, alto, { texto -> onCambiar { it.conOtro(texto) } }, { foco.clearFocus() })
                    }
                    val dosColumnas = maxWidth >= ANCHO_DE_DOS_COLUMNAS
                    Column {
                        Text(
                            text = instruccion,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = if (dosColumnas) TextAlign.Center else TextAlign.Start,
                            modifier = Modifier.fillMaxWidth().padding(vertical = spacing.xs),
                        )
                        if (dosColumnas) {
                            Row(horizontalArrangement = Arrangement.spacedBy(spacing.xxxl)) {
                                Column(modifier = Modifier.weight(1f)) { billetes(); otro() }
                                Column(modifier = Modifier.weight(1f), content = monedas)
                            }
                        } else {
                            billetes(); monedas(); otro()
                        }
                    }
                    // Con teclado de computadora se empieza a teclear de inmediato. Con el dedo no, tampoco en WINDOWS: saldría el teclado en
                    // pantalla encima de la lista, y el segundo toque de un doble toque caía en una tecla: 5 de $1,000 (Codex r10 #1).
                    LaunchedEffect(Unit) {
                        withFrameNanos { } // ya acomodada: antes no hay a dónde deslizar para enseñar el campo
                        if (esEscritorio && !conDedo) campos.first().requestFocus()
                    }
                }
                if (baja) BarraDelTotal(conteo.totalCents, boton, onUsar)
            }
            if (!baja) BarraDelTotal(conteo.totalCents, boton, onUsar)
        }
    }
}

@Composable
private fun Encabezado(texto: String) {
    Text(
        text = texto,
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = AvoqadoTheme.spacing.sm, bottom = AvoqadoTheme.spacing.xxs),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Renglones(
    titulo: String,
    piezas: List<PiezaDeEfectivo>,
    conteo: ConteoDeEfectivo,
    campos: List<FocusRequester>,
    alto: Dp,
    onCambiar: ((ConteoDeEfectivo) -> ConteoDeEfectivo) -> Unit,
) {
    Encabezado(titulo)
    piezas.forEach { pieza ->
        val n = conteo.cantidad(pieza)
        val nombre = "$titulo de ${pieza.etiqueta}"
        // Con letra grande en un teléfono el importe no cabe junto a su cantidad: baja a su propio renglón en vez de cortarse.
        FlowRow(
            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
            verticalArrangement = Arrangement.Center,
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
        ) {
            Box(modifier = Modifier.align(Alignment.CenterVertically).width(72.dp).clearAndSetSemantics { }, contentAlignment = Alignment.Center) {
                if (pieza.esBillete) Billete(pieza, contado = n > 0) else Moneda(pieza, contado = n > 0)
            }
            Row(
                modifier = Modifier.align(Alignment.CenterVertically).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BotonDePieza(Icons.Filled.Remove, "Quitar uno: $nombre", visible = n > 0) { onCambiar { it.con(pieza, it.cantidad(pieza) - 1) } }
                CampoDeCantidad(
                    cantidad = n,
                    nombre = nombre,
                    alto = alto,
                    modifier = Modifier
                        .width(54.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)) // cuatro cifras caben también con letra grande
                        .focusRequester(campos[pieza.ordinal])
                        .focusProperties { next = campos[pieza.ordinal + 1] },
                ) { nueva -> onCambiar { it.con(pieza, nueva) } }
                BotonDePieza(Icons.Filled.Add, "Agregar uno: $nombre", visible = true) { onCambiar { it.con(pieza, it.cantidad(pieza) + 1) } }
            }
            Text(
                text = if (n == 0) "" else enCorto(pieza.cents * n),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.End,
                maxLines = 1,
                // Su lugar se aparta desde antes: al aparecer bajaba de renglón, la hoja crecía y el «+» se movía bajo el dedo (Codex r11 #4).
                modifier = Modifier.align(Alignment.CenterVertically).weight(1f)
                    .widthIn(min = 64.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)),
            )
        }
    }
}

/** «$2,000», y con centavos sólo si los hay: el importe cabe junto a su cantidad. */
private fun enCorto(cents: Int): String = ConteoSospechoso.pesos(cents).removeSuffix(".00")

@Composable
private fun BotonDePieza(icono: ImageVector, descripcion: String, visible: Boolean, onClick: () -> Unit) {
    // Sin piezas no hay qué quitar: el hueco se queda para que la cantidad no brinque.
    if (!visible) {
        Box(Modifier.size(width = 42.dp, height = 44.dp))
        return
    }
    Box(
        modifier = Modifier
            .size(width = 42.dp, height = 44.dp)
            .sinElegirseConTab()
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icono, contentDescription = descripcion, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(20.dp))
    }
}

/** Al abrirse el teclado queda menos alto y, en una ventana baja, el campo activo se iba con lo que se desliza: se vuelve a enseñar. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.aLaVista(alto: Dp, enfocado: Boolean): Modifier {
    val este = remember { BringIntoViewRequester() }
    LaunchedEffect(alto, enfocado) {
        if (enfocado) {
            withFrameNanos { }
            este.bringIntoView()
        }
    }
    return bringIntoViewRequester(este)
}

/**
 * Un campo de texto común, a propósito: lo que se ve es lo que hay. 🔴 No le pongas «lo primero que tecleas reemplaza la cantidad»: se
 * intentó de tres formas (hz:1d0a1223:D1) y cada una guardaba otro número con quien teclea rápido, pega o corrige con el teclado.
 * Sólo el cursor es suyo: un toque lo deja siempre al final; las flechas lo mueven. Caía entre las dos cifras de un «16» y borrar quitaba
 * el 1 (visto en una tableta, también con el campo ya activo y el teclado escondido).
 */
@Composable
private fun CampoDeCantidad(cantidad: Int, nombre: String, alto: Dp, modifier: Modifier, onCambiar: (Int) -> Unit) {
    fun alFinal(n: Int) = (if (n == 0) "" else n.toString()).let { TextFieldValue(it, TextRange(it.length)) }
    var valor by remember { mutableStateOf(alFinal(cantidad)) }
    if ((valor.text.toIntOrNull() ?: 0) != cantidad) valor = alFinal(cantidad) // cambió con «+» o «−»
    var enfocado by remember { mutableStateOf(false) }
    var conToque by remember { mutableStateOf(false) } // lo último fue un toque o un clic, no una tecla
    BasicTextField(
        value = valor,
        onValueChange = { nuevo ->
            if (conToque && nuevo.text == valor.text && nuevo.selection.collapsed) {
                valor = valor.copy(selection = TextRange(valor.text.length))
                return@BasicTextField
            }
            // Lo que no es una cantidad se ignora entero: quitarle el punto a un «12.00» pegado lo volvía 1200.
            if (CANTIDAD.matches(nuevo.text)) {
                valor = nuevo
                onCambiar(nuevo.text.toIntOrNull() ?: 0)
            }
        },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(
            color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
        ),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
        modifier = modifier
            .aLaVista(alto, enfocado)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) if (awaitPointerEvent(PointerEventPass.Initial).type == PointerEventType.Press) {
                        conToque = true
                        valor = valor.copy(selection = TextRange(valor.text.length)) // aunque toque donde ya estaba el cursor, que no avisa
                    }
                }
            }
            .onPreviewKeyEvent { conToque = false; false }
            .onFocusChanged {
                if (enfocado && !it.isFocused) valor = alFinal(cantidad) // «05» queda en «5», y al volver con Tab se sigue desde el final
                enfocado = it.isFocused
            }
            .semantics { contentDescription = nombre },
        decorationBox = { campo -> EnElCampo(enfocado, "0".takeIf { valor.text.isEmpty() }, Alignment.Center, campo) },
    )
}

@Composable
private fun OtroImporte(texto: String, foco: FocusRequester, siguiente: FocusRequester, alto: Dp, onCambiar: (String) -> Unit, onListo: () -> Unit) {
    var enfocado by remember { mutableStateOf(false) }
    Encabezado(OTRO_IMPORTE)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = AvoqadoTheme.spacing.lg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("$", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
        BasicTextField(
            value = texto,
            onValueChange = onCambiar,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onListo() }),
            modifier = Modifier
                .weight(1f)
                .aLaVista(alto, enfocado)
                .focusRequester(foco)
                // En dos columnas, Tab regresaría a las monedas y nunca llegaría al botón.
                .focusProperties { next = siguiente }
                .onFocusChanged { enfocado = it.isFocused }
                .semantics { contentDescription = OTRO_IMPORTE },
            decorationBox = { campo -> EnElCampo(enfocado, "Bolsas o moneda de $100".takeIf { texto.isEmpty() }, Alignment.CenterStart, campo) },
        )
    }
}

/** La caja de un campo: alta como el dedo, con su ejemplo en gris y una raya abajo cuando se está escribiendo. */
@Composable
private fun EnElCampo(enfocado: Boolean, ejemplo: String?, alineado: Alignment, campo: @Composable () -> Unit) {
    Box(modifier = Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 4.dp), contentAlignment = alineado) {
        if (ejemplo != null) {
            Text(
                text = ejemplo,
                style = if (ejemplo.length > 1) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                modifier = Modifier.clearAndSetSemantics { },
            )
        }
        campo()
        if (enfocado) {
            Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp).fillMaxWidth().height(2.dp).background(MaterialTheme.colorScheme.onSurface))
        }
    }
}

@Composable
private fun BarraDelTotal(totalCents: Int, foco: FocusRequester, onUsar: () -> Unit) {
    val spacing = AvoqadoTheme.spacing
    val fondo = MaterialTheme.colorScheme.inverseSurface
    val tinta = MaterialTheme.colorScheme.inverseOnSurface
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = spacing.lg)
            .padding(top = spacing.sm, bottom = spacing.md)
            .clip(RoundedCornerShape(24.dp))
            .background(fondo)
            .padding(start = spacing.xl, end = spacing.md, top = spacing.md, bottom = spacing.md),
    ) {
        val total: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier = modifier) {
                Text("Total contado", style = MaterialTheme.typography.bodySmall, color = tinta.copy(alpha = 0.8f))
                Text(
                    text = ConteoSospechoso.pesos(totalCents),
                    style = MaterialTheme.typography.displaySmall,
                    fontWeight = FontWeight.Bold,
                    color = tinta,
                    maxLines = 1,
                )
            }
        }
        val usar: @Composable (Modifier) -> Unit = { modifier ->
            Button(
                onClick = onUsar,
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(containerColor = tinta, contentColor = fondo),
                modifier = modifier.heightIn(min = 48.dp).focusRequester(foco),
            ) {
                Text(USAR_ESTE_TOTAL, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            }
        }
        // 🔴 Lado a lado o en dos renglones lo deciden el ancho y la letra, nunca el importe: al pasar de $990 a $1,000 cambiaba de alto y la
        // lista se movía bajo el dedo (Codex r11 #3).
        if (maxWidth >= 400.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) { total(Modifier.weight(1f)); usar(Modifier) }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(spacing.sm)) { total(Modifier); usar(Modifier.fillMaxWidth().padding(end = spacing.sm)) }
        }
    }
}

// MARK: - El dinero

private val ORO = Color(0xFFD8AE4F)
private val PLATA = Color(0xFFC6CAD0)
private val TINTA_DE_MONEDA = Color(0xFF1C1C1E)
private val FRANJA_DEL_20 = Color(0xFFB5323F)

/** El color de cada billete de la familia G (banxico.org.mx); el de $20 es verde con rojo. */
private fun colorDelBillete(pieza: PiezaDeEfectivo): Color = when (pieza) {
    PiezaDeEfectivo.BILLETE_1000 -> Color(0xFF686D73)
    PiezaDeEfectivo.BILLETE_500 -> Color(0xFF2C679F)
    PiezaDeEfectivo.BILLETE_200 -> Color(0xFF2F7A4D)
    PiezaDeEfectivo.BILLETE_100 -> Color(0xFFB5323F)
    PiezaDeEfectivo.BILLETE_50 -> Color(0xFF7B4797)
    else -> Color(0xFF3D7A43)
}

/** Lo que falta por contar se ve pálido; al contarlo toma su color. */
@Composable
private fun palido(color: Color, cuanto: Float): Color = color.copy(alpha = cuanto).compositeOver(MaterialTheme.colorScheme.surface)

/** La cifra es parte del dibujo: no crece con la letra grande del aparato (el renglón ya se lee con su nombre). */
@Composable
private fun Cifra(texto: String, tamano: Dp, color: Color, modifier: Modifier = Modifier) {
    Text(
        text = texto,
        fontSize = with(LocalDensity.current) { tamano.toSp() },
        lineHeight = with(LocalDensity.current) { tamano.toSp() },
        fontWeight = FontWeight.Bold,
        color = color,
        maxLines = 1,
        softWrap = false,
        modifier = modifier,
    )
}

@Composable
private fun Billete(pieza: PiezaDeEfectivo, contado: Boolean) {
    val color = colorDelBillete(pieza)
    val tinta = if (contado) Color.White else lerp(color, MaterialTheme.colorScheme.onSurface, if (LocalEsOscuro.current) 0.6f else 0.2f)
    Row(
        modifier = Modifier
            .size(width = 72.dp, height = 36.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(if (contado) color else palido(color, 0.16f)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .height(36.dp)
                .padding(3.dp)
                .border(1.dp, tinta.copy(alpha = 0.35f), RoundedCornerShape(3.dp))
                .padding(start = 4.dp, end = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Cifra(pieza.etiqueta, 14.dp, tinta, Modifier.weight(1f))
            Box(Modifier.size(width = if (pieza == PiezaDeEfectivo.BILLETE_1000) 8.dp else 13.dp, height = 20.dp).clip(CircleShape).background(tinta.copy(alpha = 0.18f)))
        }
        if (pieza == PiezaDeEfectivo.BILLETE_20) {
            Box(Modifier.width(8.dp).height(36.dp).background(if (contado) FRANJA_DEL_20 else palido(FRANJA_DEL_20, 0.25f)))
        }
    }
}

@Composable
private fun Moneda(pieza: PiezaDeEfectivo, contado: Boolean) {
    val (aro, centro) = when {
        pieza.cents >= 1_000 -> ORO to PLATA
        pieza.cents >= 100 -> PLATA to ORO
        else -> PLATA to PLATA
    }
    Box(
        modifier = Modifier
            .size(if (pieza.cents >= 100) 42.dp else 36.dp)
            .clip(CircleShape)
            .background(if (contado) aro else palido(aro, 0.42f))
            .padding(5.dp)
            .clip(CircleShape)
            .background(if (contado) centro else palido(centro, 0.38f)),
        contentAlignment = Alignment.Center,
    ) {
        Cifra(pieza.etiqueta, if (pieza.cents >= 100) 13.dp else 12.dp, if (contado) TINTA_DE_MONEDA else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f))
    }
}
