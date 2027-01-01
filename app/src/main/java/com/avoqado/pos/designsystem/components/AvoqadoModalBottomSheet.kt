package com.avoqado.pos.designsystem.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.avoqado.pos.bloqueo.PantallaDelPos
import kotlinx.coroutines.launch

/** true en el POS de Windows (lo pone `desktop/`). En Android siempre false. */
val LocalEsEscritorio = staticCompositionLocalOf { false }

/**
 * La hoja modal de la app. En Android es el `ModalBottomSheet` de Material, con la pantalla completa del POS ya puesta
 * (`ImmersiveWindow`), igual que `AvoqadoDialog`: antes cada hoja tenía que acordarse de llamarla, y 10 no lo hacían
 * (la de «Agregar cliente» en una venta ya cobrada dejaba ver la barra de Android en el SAMSUNG; en la D3, el dock de
 * Sunmi; 1-nov). Las hojas que todavía la llaman por su cuenta no cambian: es la misma ventana y sólo se aplica una vez.
 * En Windows no hay barras de Android y no se llama.
 *
 * En Windows lleva una **X** arriba a la derecha en lugar de la barrita de arrastre: con mouse no hay gesto de «bajar
 * la hoja» ni botón de atrás, y arrastrarla hasta abajo la dejaba fuera de la vista con la app bloqueada detrás
 * (La Galeterie, 8-oct). La X baja la hoja con su animación y luego avisa a `onDismissRequest`, igual que Esc o tocar
 * fuera de ella.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AvoqadoModalBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    sheetState: SheetState = rememberModalBottomSheetState(),
    containerColor: Color = BottomSheetDefaults.ContainerColor,
    dragHandle: @Composable (() -> Unit)? = { BottomSheetDefaults.DragHandle() },
    /**
     * La hoja ya trae su propia X en la cabecera: en Windows no se le agrega otra (salían dos, 19-oct), sólo un margen arriba, salvo
     * que pida `dragHandle = null` porque trae el suyo. En Android no cambia nada.
     */
    conXPropia: Boolean = false,
    /**
     * Una pantalla, no una hoja: todo el ancho y todo el alto, sin esquinas, y arrastrar no la cierra (seguir bajando una
     * lista que ya llegó arriba tiraría lo capturado). Se cierra con su X y con atrás. Va en esta ventana y no en un `Dialog`
     * porque la de un `Dialog` nace del alto de la configuración y por la franja se toca el tab bar (1920×972 en la Sunmi, ver
     * `TableOrderScreen`).
     */
    aPantallaCompleta: Boolean = false,
    /**
     * Si no es null, Atrás (ANDROID) y Esc (WINDOWS) ya no esconden la ventana: llaman a esto, que decide qué hacer (p. ej.
     * Ajustes sube un nivel o no deja salir de una página ocupada). Quien la usa pone su propia forma de cerrarla.
     */
    alAtras: (() -> Unit)? = null,
    /** La X que se pone en WINDOWS se ve, pero apagada: hay un envío en camino (ver [HojaQueEnvia]). */
    xApagada: Boolean = false,
    /** Lo más que puede medir de ancho. A pantalla completa no cuenta. */
    anchoDeLaHoja: Dp = BottomSheetDefaults.SheetMaxWidth,
    /** La franja de arriba, con la barrita o la X. Aparte porque el [modifier] de Material no baja con la hoja: no oye sus toques. */
    enLaCabecera: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    // Con `alAtras`, la hoja atiende su Esc cuando la ventana se lo pasa (el foco no está en su contenido); lo demás espera.
    if (alAtras != null) HojaConAtajo(Key.Escape, activo = true, accion = alAtras) else BarreraDeAtajos()
    val anchoMaximo = if (aPantallaCompleta) Dp.Unspecified else anchoDeLaHoja
    val forma = if (aPantallaCompleta) RectangleShape else BottomSheetDefaults.ExpandedShape
    val contenido: @Composable ColumnScope.() -> Unit = if (aPantallaCompleta) ({ ContenidoSinArrastre(content) }) else content
    // Material esconde la hoja con Atrás/Esc sin preguntar (ni `confirmValueChange`): con `alAtras` se le apaga eso.
    val propiedades = ModalBottomSheetProperties(shouldDismissOnBackPress = alAtras == null)
    if (!LocalEsEscritorio.current) {
        ModalBottomSheet(
            onDismissRequest = onDismissRequest,
            modifier = modifier,
            sheetState = sheetState,
            sheetMaxWidth = anchoMaximo,
            shape = forma,
            containerColor = containerColor,
            dragHandle = dragHandle?.let { barrita -> { Box(enLaCabecera, contentAlignment = Alignment.Center) { barrita() } } },
            properties = propiedades,
        ) {
            ImmersiveWindow()
            if (alAtras != null) BackHandler(onBack = alAtras)   // el de la ventana de la hoja: le gana al de Material
            contenido()
        }
        return
    }
    val scope = rememberCoroutineScope()
    // Esc de WINDOWS: la tecla llega a lo que tiene el foco; la hoja se queda un ancla para que siempre esté adentro.
    val ancla = remember { FocusRequester() }
    var conFoco by remember { mutableStateOf(false) }
    val esc = if (alAtras == null) Modifier else Modifier
        .focusRequester(ancla)
        .onFocusChanged { conFoco = it.hasFocus }
        .onPreviewKeyEvent { e ->
            if (e.key != Key.Escape) return@onPreviewKeyEvent false
            if (e.type == KeyEventType.KeyDown) alAtras()
            true
        }
        .focusable()
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        modifier = modifier.anilloDeFoco().then(esc),
        sheetState = sheetState,
        sheetMaxWidth = anchoMaximo,
        shape = forma,
        containerColor = containerColor,
        properties = propiedades,
        // Sin barrita, su espacio se queda: si no, la X de la hoja sale pegada al borde de arriba o cortada (hz:2d85d6fc:D4).
        dragHandle = if (conXPropia) dragHandle?.let { { Spacer(enLaCabecera.fillMaxWidth().height(20.dp)) } } else ({
            Box(enLaCabecera.fillMaxWidth().padding(top = 8.dp, end = 8.dp), contentAlignment = Alignment.CenterEnd) {
                IconButton(
                    enabled = !xApagada,
                    onClick = { scope.launch { sheetState.hide() }.invokeOnCompletion { onDismissRequest() } },
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "Cerrar",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }),
    ) {
        com.avoqado.pos.giftcards.presentation.SinDisparosDeLaPistola()   // en ANDROID lo trae `ImmersiveWindow` (hz:8ee25992:D1)
        // Al abrir, y cada vez que lo enfocado se va (p. ej. un botón que desaparece al cambiar de nivel), el foco vuelve al ancla.
        if (alAtras != null) LaunchedEffect(conFoco) { if (!conFoco) runCatching { ancla.requestFocus() } }
        contenido()
    }
}

/**
 * Una hoja que manda algo al SERVIDOR: mientras [enviando] no se cierra por ningún camino (X, tocar fuera, arrastrar, Atrás, Esc) ni
 * cambian la pestaña o la persona. Cerrada a medio envío, lo creado no se veía y el motivo del rechazo se perdía (hz:94a235df:D15).
 * [onCerrar] son las salidas de la persona; cerrarla al terminar lo hace quien la usa, por su lado. [enviando] TIENE que apagarse
 * siempre (éxito, error, sin red): si no, la hoja atrapa.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HojaQueEnvia(
    enviando: Boolean,
    onCerrar: () -> Unit,
    /** Para oír los toques de toda la hoja, también los de su cabecera. */
    enLaHoja: Modifier = Modifier,
    containerColor: Color = BottomSheetDefaults.ContainerColor,
    content: @Composable ColumnScope.() -> Unit,
) {
    val ocupada by rememberUpdatedState(enviando)
    val cerrar: () -> Unit = { if (!ocupada) onCerrar() }
    // La MISMA función siempre: es parte de la llave del estado de la hoja, y otra cada vez lo volvería a crear.
    val vetar = remember { { valor: SheetValue -> valor != SheetValue.Hidden || !ocupada } }
    DisposableEffect(enviando) {
        PantallaDelPos.guardandoAlta.value = enviando
        onDispose { PantallaDelPos.guardandoAlta.value = false }
    }
    AvoqadoModalBottomSheet(
        onDismissRequest = cerrar,
        enLaCabecera = enLaHoja,
        alAtras = cerrar,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = vetar),
        containerColor = containerColor,
        xApagada = enviando,
    ) {
        // Con la rueda o el dedo sobre una lista que ya llegó arriba, la hoja tampoco baja.
        Column(if (enviando) enLaHoja.nestedScroll(SobranteQueNoLlegaALaHoja) else enLaHoja, content = content)
    }
}

/**
 * Material3 1.3.1 no trae cómo apagar el arrastre de la hoja. Lo que queda es que no le llegue: el `pointerInput` se queda el
 * gesto sobre lo que no se desliza, y la conexión se queda lo que una lista ya no pudo moverse.
 */
@Composable
private fun ContenidoSinArrastre(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(SobranteQueNoLlegaALaHoja)
            .pointerInput(Unit) { detectVerticalDragGestures { cambio, _ -> cambio.consume() } }
            // La barra de estado va oculta: en un celular con cámara dentro de la pantalla, el título o la ✕ quedarían debajo. Después
            // del `pointerInput`, para que esa franja tampoco arrastre la hoja.
            .displayCutoutPadding(),
        content = content,
    )
}

/** Lo que una lista ya no pudo moverse (con el dedo o la rueda del mouse) no baja la hoja. */
internal val SobranteQueNoLlegaALaHoja = object : NestedScrollConnection {
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource) = available
    override suspend fun onPostFling(consumed: Velocity, available: Velocity) = available
}
