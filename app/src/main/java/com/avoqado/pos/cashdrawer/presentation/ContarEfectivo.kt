package com.avoqado.pos.cashdrawer.presentation

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Backspace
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo
import com.avoqado.pos.cashdrawer.data.ConteoSospechoso
import com.avoqado.pos.cashdrawer.data.PiezaDeEfectivo
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.SobranteQueNoLlegaALaHoja
import com.avoqado.pos.designsystem.components.sinElegirseConTab
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.LocalEsOscuro
import kotlinx.coroutines.launch

internal const val CONTAR_BILLETES = "Contar billetes y monedas"
internal const val USAR_ESTE_TOTAL = "Usar este total"
internal const val OTRO_IMPORTE = "Otro importe"

internal val ConteoSaver = Saver<ConteoDeEfectivo, ArrayList<String>>(
    save = { ArrayList(it.guardar()) },
    restore = { ConteoDeEfectivo.recuperar(it) },
)

/** Desde este ancho caben billetes y monedas lado a lado. */
private val ANCHO_DE_DOS_COLUMNAS = 580.dp

/** La hoja se ensancha para contar: caben billetes, monedas y el teclado lado a lado. */
internal val ANCHO_AL_CONTAR = 920.dp

private val ANCHO_DEL_TECLADO = 208.dp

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
 * 🔴 Mientras se cuenta nada aparece ni se mueve (founder, 27-dic: «A, teclado fijo»; docs/audit/2026-12-26-conteo-por-billetes en el
 * workspace). Por eso el teclado de números es de esta pantalla y NO hay campos de texto: el del aparato salía a media cuenta, subía la lista
 * y el segundo toque caía en otro billete. El teclado físico escribe en el mismo renglón elegido.
 *
 * [onCambiar] recibe el cambio y no el conteo ya hecho: dos toques seguidos en «+» suman dos aunque la pantalla no se haya repintado.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ColumnScope.ContarEfectivo(
    conteo: ConteoDeEfectivo,
    instruccion: String,
    onCambiar: ((ConteoDeEfectivo) -> ConteoDeEfectivo) -> Unit,
    onVolver: () -> Unit,
    onUsar: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val spacing = AvoqadoTheme.spacing
    // El renglón en el que se escribe: las piezas en su orden y, al final, «Otro importe».
    val elegido = rememberSaveable { mutableIntStateOf(0) }
    val vistas = remember { List(PiezaDeEfectivo.entries.size + 1) { BringIntoViewRequester() } }
    val alcance = rememberCoroutineScope()
    val raiz = remember { FocusRequester() }
    val boton = remember { FocusRequester() }
    var enElBoton by remember { mutableStateOf(false) }

    fun pieza() = PiezaDeEfectivo.entries.getOrNull(elegido.intValue)
    // Si la persona deslizó la lista, el renglón en el que está escribiendo regresa a la vista.
    fun aLaVista() { alcance.launch { vistas[elegido.intValue].bringIntoView() } }
    // 🔴 Elegir o teclear, con el dedo, el mouse o las flechas, siempre le regresa el teclado físico a la cuenta: si se quedaba en el botón,
    // el siguiente Enter usaba el total y Tab brincaba a $1,000 (Codex r12 #2, r13 #1).
    fun elegir(a: Int) {
        elegido.intValue = a
        raiz.requestFocus()
    }
    fun teclear(tecla: Char) {
        raiz.requestFocus()
        val donde = pieza()
        onCambiar {
            when (tecla) {
                BORRAR -> it.sinLaUltima(donde)
                '.' -> if (donde == null) it.conPunto() else it
                else -> it.conDigito(donde, tecla.digitToInt())
            }
        }
    }
    fun pasar(a: Int) {
        elegir(a.coerceIn(vistas.indices))
        aLaVista()
    }
    fun delTecladoFisico(e: KeyEvent): Boolean {
        if (e.isCtrlPressed || e.isAltPressed || e.isMetaPressed) return false
        val tecla = teclaDeContar(e)
        val accion: () -> Unit = when {
            // Con el botón elegido, Enter y la barra lo oprimen a él.
            enElBoton && (e.key == Key.Enter || e.key == Key.NumPadEnter || e.key == Key.Spacebar) -> return false
            tecla != null && tecla != BORRAR && e.isShiftPressed -> ({}) // «$» es Mayús+4, no un 4 (Codex r12 #6)
            tecla != null -> ({ teclear(tecla); aLaVista() })
            e.key == Key.Tab && e.isShiftPressed -> ({ if (enElBoton) raiz.requestFocus() else pasar(elegido.intValue - 1) })
            e.key == Key.Tab && enElBoton -> ({ pasar(0) })
            e.key == Key.Tab && pieza() == null -> ({ boton.requestFocus() })
            e.key == Key.Enter || e.key == Key.NumPadEnter || e.key == Key.Tab || e.key == Key.DirectionDown || e.key == Key.DirectionRight -> ({ pasar(elegido.intValue + 1) })
            e.key == Key.DirectionUp || e.key == Key.DirectionLeft -> ({ pasar(elegido.intValue - 1) })
            else -> return false
        }
        if (e.type == KeyEventType.KeyDown) accion()
        return true
    }

    // Sin `imePadding`: el teclado del aparato ya se va, y moverse con él sería moverse bajo el dedo.
    BoxWithConstraints(modifier = Modifier.weight(1f, fill = false).fillMaxWidth().then(modifier)) {
        val alto = maxHeight
        val ancho = maxWidth - spacing.xxl * 2
        // El teclado va a un lado si hay ancho para todo, o si no hay alto para ponerlo debajo.
        val aUnLado = ancho >= 820.dp || (ancho >= 500.dp && alto < 620.dp)
        val letra = LocalDensity.current.fontScale.coerceAtLeast(1f)
        // En un teléfono acostado o con letra grande el título se desliza con la lista: su lugar lo necesita el teclado.
        val tituloFijo = aUnLado && alto >= 400.dp * letra
        // En una ventana donde no caben la lista, el teclado y el total, todo se desliza junto.
        val juntos = alto < (if (aUnLado) 160.dp + altoDelTotal(maxWidth, letra) else 380.dp + 100.dp * letra)
        val teclado: @Composable (Modifier) -> Unit = { donde ->
            TecladoDeContar(
                conPunto = pieza() == null,
                altoDeTecla = if (juntos) 44.dp else if (aUnLado) 56.dp else if (alto < 640.dp) 40.dp else 48.dp,
                repartido = aUnLado && !juntos,
                modifier = donde,
                onTecla = { teclear(it); if (!juntos) aLaVista() },
            )
        }
        val titulo: @Composable () -> Unit = { Titulo(onVolver, compacto = !aUnLado) }
        val total: @Composable () -> Unit = { BarraDelTotal(conteo.totalCents, Modifier.focusRequester(boton).onFocusChanged { enElBoton = it.isFocused }, onUsar) }
        Column(modifier = Modifier.focusRequester(raiz).onPreviewKeyEvent { delTecladoFisico(it) }.focusable()) {
            // Aquí adentro: afuera corría antes de que existiera a quién dárselo, y al girar la tableta cerraba la app.
            // Con letra grande el primer renglón nacía fuera de la vista: el marco se tiene que ver antes de teclear (Codex r12 #7). Otra vez
            // si cambia el alto: la hoja se acomoda después de nacer, y al cambiar la ventana se perdía el teclado físico (r13 #3 y #5).
            LaunchedEffect(alto, aUnLado) {
                raiz.requestFocus()
                withFrameNanos { } // este efecto corre antes de que la lista tenga medidas, y sin ellas no se desliza
                vistas[elegido.intValue].bringIntoView()
            }
            if (tituloFijo) titulo()
            // Donde todo se desliza junto, el renglón puede quedar fuera de la vista: esto se queda fijo y dice dónde cae lo que se teclea.
            if (juntos) DondeSeEscribe(pieza(), conteo)
            Row(modifier = Modifier.weight(1f, fill = false).padding(horizontal = spacing.xxl)) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .nestedScroll(SobranteQueNoLlegaALaHoja) // lo que sobra no baja la hoja
                        .verticalScroll(rememberScrollState()),
                ) {
                    if (!tituloFijo) titulo()
                    ListaDePiezas(conteo, instruccion, elegido.intValue, vistas, ::elegir, onCambiar)
                    if (juntos) {
                        teclado(Modifier.fillMaxWidth())
                        total()
                    }
                }
                if (aUnLado && !juntos) teclado(Modifier.padding(start = spacing.xxl, top = spacing.sm).width(ANCHO_DEL_TECLADO))
            }
            if (!juntos) {
                if (!aUnLado) teclado(Modifier.fillMaxWidth().padding(horizontal = spacing.lg).padding(top = spacing.sm))
                total()
            }
        }
    }
}

@Composable
private fun Titulo(onVolver: () -> Unit, compacto: Boolean) {
    // En WINDOWS, contando no hay barrita ni X arriba: el título necesita su propio aire.
    val aire = if (LocalEsEscritorio.current) AvoqadoTheme.spacing.md else 0.dp
    Box(modifier = Modifier.fillMaxWidth().padding(top = aire).padding(horizontal = AvoqadoTheme.spacing.sm), contentAlignment = Alignment.Center) {
        IconButton(onClick = onVolver, modifier = Modifier.align(Alignment.CenterStart)) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Volver", tint = MaterialTheme.colorScheme.onSurface)
        }
        Text(
            text = CONTAR_BILLETES,
            // En un teléfono, en un renglón: cada renglón de más es un billete menos a la vista.
            style = if (compacto) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 52.dp),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ListaDePiezas(
    conteo: ConteoDeEfectivo,
    instruccion: String,
    elegido: Int,
    vistas: List<BringIntoViewRequester>,
    onElegir: (Int) -> Unit,
    onCambiar: ((ConteoDeEfectivo) -> ConteoDeEfectivo) -> Unit,
) {
    val spacing = AvoqadoTheme.spacing
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val dosColumnas = maxWidth >= ANCHO_DE_DOS_COLUMNAS
        val renglones: @Composable (String, Boolean) -> Unit = { titulo, billetes ->
            Encabezado(titulo)
            PiezaDeEfectivo.entries.filter { it.esBillete == billetes }.forEach { pieza ->
                Renglon(pieza, "$titulo de ${pieza.etiqueta}", conteo.cantidad(pieza), elegido == pieza.ordinal, Modifier.bringIntoViewRequester(vistas[pieza.ordinal]), { onElegir(pieza.ordinal) }, onCambiar)
            }
        }
        val otro: @Composable () -> Unit = {
            OtroImporte(conteo.otro, elegido == vistas.lastIndex, Modifier.bringIntoViewRequester(vistas.last())) { onElegir(vistas.lastIndex) }
        }
        Column {
            Text(
                text = instruccion,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(vertical = spacing.xs),
            )
            if (dosColumnas) {
                Row(horizontalArrangement = Arrangement.spacedBy(spacing.xxl)) {
                    Column(modifier = Modifier.weight(1f)) { renglones("Billetes", true); otro() }
                    Column(modifier = Modifier.weight(1f)) { renglones("Monedas", false) }
                }
            } else {
                renglones("Billetes", true); renglones("Monedas", false); otro()
            }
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

/** 🔴 Siempre un renglón: si creciera con la cifra, el teclado se movería bajo el dedo (Codex r13 #2). Si no cabe, se corta «Monedas de» y nunca el valor ni la cifra (r14 #3). */
@Composable
private fun DondeSeEscribe(pieza: PiezaDeEfectivo?, conteo: ConteoDeEfectivo) {
    val nombre = if (pieza == null) "$OTRO_IMPORTE:" else if (pieza.esBillete) "Billetes de" else "Monedas de"
    val lleva = if (pieza == null) "$ ${conteo.otro.ifEmpty { "0" }}" else "${pieza.etiqueta}: ${conteo.cantidad(pieza)}"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AvoqadoTheme.spacing.xxl, vertical = AvoqadoTheme.spacing.xxs)
            .clearAndSetSemantics { text = AnnotatedString("$nombre $lleva") },
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
    ) {
        Text(nombre, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(lleva, maxLines = 1, softWrap = false, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Renglon(
    pieza: PiezaDeEfectivo,
    nombre: String,
    n: Int,
    elegido: Boolean,
    modifier: Modifier,
    onElegir: () -> Unit,
    onCambiar: ((ConteoDeEfectivo) -> ConteoDeEfectivo) -> Unit,
) {
    val letra = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val alElegir by rememberUpdatedState(onElegir)
    // «+» y «−» también eligen su renglón: lo que se teclea después cae en lo último que se tocó.
    val cambiar = { cuanto: Int -> onElegir(); onCambiar { it.con(pieza, it.cantidad(pieza) + cuanto) } }
    // Con letra grande en un teléfono el importe no cabe junto a su cantidad: baja a su propio renglón en vez de cortarse.
    FlowRow(
        // Todo el renglón elige: el hueco del «−» no contestaba y lo tecleado caía en el billete anterior (Codex r12 #1).
        modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp).pointerInput(pieza) { detectTapGestures { alElegir() } },
        verticalArrangement = Arrangement.Center,
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.CenterVertically)
                .width(72.dp)
                .clearAndSetSemantics { },
            contentAlignment = Alignment.Center,
        ) {
            if (pieza.esBillete) Billete(pieza, contado = n > 0) else Moneda(pieza, contado = n > 0)
        }
        Row(
            modifier = modifier.align(Alignment.CenterVertically).renglonElegible(elegido),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BotonDePieza(Icons.Filled.Remove, "Quitar uno: $nombre", visible = n > 0) { cambiar(-1) }
            Box(
                modifier = Modifier
                    .size(width = 54.dp * letra, height = 44.dp) // cuatro cifras caben también con letra grande
                    .sinElegirseConTab()
                    .clickable(onClick = onElegir)
                    .semantics { contentDescription = nombre; selected = elegido },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "$n",
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (n > 0) FontWeight.SemiBold else null,
                    color = if (n > 0) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            BotonDePieza(Icons.Filled.Add, "Agregar uno: $nombre", visible = true) { cambiar(1) }
        }
        Text(
            text = if (n == 0) "" else enCorto(pieza.cents * n),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.End,
            maxLines = 1,
            // Su lugar se aparta desde antes: al aparecer bajaba de renglón, la hoja crecía y el «+» se movía bajo el dedo (Codex r11 #4).
            modifier = Modifier.align(Alignment.CenterVertically).weight(1f).widthIn(min = 64.dp * letra),
        )
    }
}

/** La pastilla de un renglón, con su marco cuando ahí cae lo que se teclea. */
@Composable
private fun Modifier.renglonElegible(elegido: Boolean): Modifier = clip(CircleShape)
    .background(MaterialTheme.colorScheme.surfaceVariant)
    .border(2.dp, if (elegido) MaterialTheme.colorScheme.onSurface else Color.Transparent, CircleShape)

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

@Composable
private fun OtroImporte(texto: String, elegido: Boolean, modifier: Modifier, onElegir: () -> Unit) {
    val alElegir by rememberUpdatedState(onElegir)
    // El título también elige, como en las piezas: tocarlo no contestaba y lo tecleado caía en el billete anterior (Codex r14 #1).
    Column(Modifier.fillMaxWidth().pointerInput(Unit) { detectTapGestures { alElegir() } }) {
        Encabezado(OTRO_IMPORTE)
        Box(
            modifier = modifier
                .fillMaxWidth()
                .renglonElegible(elegido)
                .sinElegirseConTab()
                .clickable(onClick = onElegir)
                .semantics { contentDescription = OTRO_IMPORTE; selected = elegido }
                .heightIn(min = 44.dp)
                .padding(horizontal = AvoqadoTheme.spacing.lg),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                text = if (texto.isEmpty()) "$ Bolsas o moneda de $100" else "$ $texto",
                style = if (texto.isEmpty()) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                fontWeight = if (texto.isEmpty()) null else FontWeight.SemiBold,
                color = if (texto.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
        }
    }
}

// MARK: - El teclado

private const val BORRAR = '\b'
private val TECLAS = listOf("123", "456", "789", ".0$BORRAR")

/** Qué escribe una tecla del teclado físico: un número, el punto o [BORRAR]. */
private fun teclaDeContar(e: KeyEvent): Char? = when (e.key) {
    Key.Backspace, Key.Delete -> BORRAR
    Key.Period, Key.NumPadDot -> '.' // la coma es de miles y no escribe nada: «1,250.50» quedaba en $1.25 (Codex r12 #5)
    Key.Zero, Key.NumPad0 -> '0'
    Key.One, Key.NumPad1 -> '1'
    Key.Two, Key.NumPad2 -> '2'
    Key.Three, Key.NumPad3 -> '3'
    Key.Four, Key.NumPad4 -> '4'
    Key.Five, Key.NumPad5 -> '5'
    Key.Six, Key.NumPad6 -> '6'
    Key.Seven, Key.NumPad7 -> '7'
    Key.Eight, Key.NumPad8 -> '8'
    Key.Nine, Key.NumPad9 -> '9'
    else -> null
}

/** Siempre a la vista y siempre en el mismo lugar. El punto se apaga fuera de «Otro importe», sin irse. */
@Composable
private fun TecladoDeContar(conPunto: Boolean, altoDeTecla: Dp, repartido: Boolean, modifier: Modifier, onTecla: (Char) -> Unit) {
    Column(
        modifier = modifier.clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        TECLAS.forEach { fila ->
            // [repartido]: si no caben a [altoDeTecla], las cuatro filas se achican parejo; una estimación recortaba la última (Codex r12 #8).
            Row(modifier = if (repartido) Modifier.weight(1f, fill = false) else Modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                fila.forEach { tecla ->
                    val sirve = tecla != '.' || conPunto
                    val tinta = MaterialTheme.colorScheme.onSurface.copy(alpha = if (sirve) 1f else 0.3f)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(altoDeTecla)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .sinElegirseConTab()
                            .clickable(enabled = sirve) { onTecla(tecla) }
                            .semantics { contentDescription = when (tecla) { BORRAR -> "Borrar"; '.' -> "Punto"; else -> "Tecla $tecla" } },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (tecla == BORRAR) Icon(Icons.AutoMirrored.Outlined.Backspace, contentDescription = null, tint = tinta, modifier = Modifier.size(22.dp))
                        else Cifra("$tecla", 22.dp, tinta)
                    }
                }
            }
        }
    }
}

/** El importe junto a su botón, o encima si no caben. Lo deciden el ancho y la letra, nunca el importe (Codex r11 #3). */
private fun enUnRenglon(anchoDeAdentro: Dp, letra: Float) = anchoDeAdentro >= 280.dp * letra

/** Cuánto pide [BarraDelTotal], con holgura, para saber si el teclado cabe a un lado. */
private fun altoDelTotal(ancho: Dp, letra: Float) = if (enUnRenglon(ancho - 64.dp, letra)) 44.dp + 48.dp * letra else 100.dp + 45.dp * letra

@Composable
private fun BarraDelTotal(totalCents: Int, delBoton: Modifier, onUsar: () -> Unit) {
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
        val letra = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val holgada = maxWidth >= 400.dp * letra
        val estilo = if (holgada) MaterialTheme.typography.displaySmall else MaterialTheme.typography.headlineMedium
        val total: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier = modifier) {
                Text("Total contado", style = MaterialTheme.typography.bodySmall, color = tinta.copy(alpha = 0.8f))
                Text(
                    text = ConteoSospechoso.pesos(totalCents),
                    // En un teléfono, de un millón en adelante se achica la letra para no cortarse. 🔴 El alto va fijo: si cambiara con el
                    // importe, el teclado se movería bajo el dedo (Codex r12 #9, r13 #4).
                    style = if (!holgada && totalCents >= 100_000_000) estilo.copy(fontSize = 14.sp) else estilo,
                    modifier = Modifier.height(with(LocalDensity.current) { estilo.lineHeight.toDp() }).wrapContentHeight(),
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
                contentPadding = PaddingValues(horizontal = if (holgada) spacing.xxl else spacing.lg),
                modifier = modifier.heightIn(min = 48.dp).then(delBoton),
            ) {
                Text(USAR_ESTE_TOTAL, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            }
        }
        // 🔴 Lado a lado o en dos renglones lo deciden el ancho y la letra, nunca el importe: al pasar de $990 a $1,000 cambiaba de alto y la
        // lista se movía bajo el dedo (Codex r11 #3).
        if (enUnRenglon(maxWidth, letra)) {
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
