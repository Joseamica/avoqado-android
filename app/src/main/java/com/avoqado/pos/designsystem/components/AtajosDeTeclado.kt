package com.avoqado.pos.designsystem.components

import android.util.Patterns
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.update
import com.avoqado.pos.designsystem.theme.AvoqadoTheme

/**
 * Atajos de teclado del POS de Windows (founder, 19-oct-2026: «solo en Windows», fijos). Los cajeros con mouse y
 * teclado cobran sin soltar el teclado: F12 cobra, F5 efectivo, F4 terminal, Esc regresa (las teclas viven en cada
 * pantalla). En Android no se registra nada: [AtajoDeTeclado] sólo actúa con [LocalEsEscritorio].
 *
 * La ventana de Windows (`desktop/.../Main.kt`) llama a [atender] con cada tecla que la pantalla no usó. Gana el
 * atajo registrado más recientemente (la pantalla de encima). Mientras haya CUALQUIER [BarreraDeAtajos] (una hoja,
 * un diálogo, un aviso o un panel encima) ninguna tecla responde: el orden en que se registran no es el orden en que
 * se ven (un aviso que ya estaba puede quedar encima de una pantalla que se registra después; Codex r1 #4).
 * La única excepción es [HojaConAtajo]: una hoja que es la ÚNICA barrera puede atender su propia tecla.
 */
object AtajosDeTeclado {
    /** `bloquea` = barrera (hoja, diálogo, aviso); una barrera con `tecla` atiende ésa cuando es la única. */
    private class Registro(val tecla: Key?, val bloquea: Boolean, val intentar: () -> Boolean)

    private val pila = mutableListOf<Registro>()

    /** Cuándo empezó la racha de teclas pegadas (el ritmo de la pistola) de la que se atiende y cuántas lleva. La anota la ventana. */
    internal var inicioDeLaRacha = 0L
    internal var teclasDeLaRacha = 1

    /** true = la tecla era de un atajo activo y ya se hizo lo de su botón. Con la caja tapada ninguno hace nada (hz:5e806e4b). */
    fun atender(tecla: Key): Boolean {
        if (com.avoqado.pos.bloqueo.PantallaDelPos.tapada.value) return false
        val vigentes = pila.toList()
        val barreras = vigentes.filter { it.bloquea }
        // Con dos barreras (la hoja y un aviso encima) no se sabe cuál se ve arriba: nada responde.
        if (barreras.isNotEmpty()) return barreras.singleOrNull()?.takeIf { it.tecla == tecla }?.intentar() ?: false
        return vigentes.asReversed().any { it.tecla == tecla && it.intentar() }
    }

    @Composable
    internal fun Registrar(
        tecla: Key?,
        activo: Boolean,
        bloquea: Boolean = tecla == null,
        /** `false` = se abrió solo (nadie está trabajando en él) y espera con la caja tapada: no detiene el reloj del candado. */
        cuentaComoVentana: Boolean = bloquea,
        accion: () -> Unit,
    ) {
        // Bloqueo de pantalla (hz:5e806e4b): una barrera es una ventana del personal, un panel o una captura abierta: mientras haya
        // una, la caja no está en reposo y el candado no la tapa. En las DOS apps (los atajos, sólo en WINDOWS).
        if (cuentaComoVentana) {
            DisposableEffect(Unit) {
                com.avoqado.pos.bloqueo.PantallaDelPos.ventanasAbiertas.update { it + 1 }
                onDispose { com.avoqado.pos.bloqueo.PantallaDelPos.ventanasAbiertas.update { it - 1 } }
            }
        }
        if (!LocalEsEscritorio.current) return
        val activoAhora by rememberUpdatedState(activo)
        val accionAhora by rememberUpdatedState(accion)
        DisposableEffect(tecla) {
            val registro = Registro(tecla, bloquea) { activoAhora.also { if (it) accionAhora() } }
            pila += registro
            onDispose { pila -= registro }
        }
    }
}

/** La [tecla] hace lo mismo que el clic en su botón mientras esta pantalla esté a la vista. Apagado = como si no existiera. */
@Composable
fun AtajoDeTeclado(tecla: Key, activo: Boolean = true, accion: () -> Unit) =
    AtajosDeTeclado.Registrar(tecla, activo, accion = accion)

/** Una hoja, diálogo o panel encima: ninguna tecla de atajo responde hasta que se cierra. */
@Composable
fun BarreraDeAtajos(cuentaComoVentana: Boolean = true) =
    AtajosDeTeclado.Registrar(tecla = null, activo = true, cuentaComoVentana = cuentaComoVentana) {}

/**
 * Una hoja encima que es barrera (apaga las teclas de abajo: F12 ya no cobra) pero atiende SU [tecla], como el clic en su
 * botón. Apagada = la tecla no hace nada (no pasa a lo de abajo). Si hay otra barrera a la vez (un aviso), espera.
 */
@Composable
fun HojaConAtajo(tecla: Key, activo: Boolean, accion: () -> Unit) =
    AtajosDeTeclado.Registrar(tecla, activo, bloquea = true, accion = accion)

/**
 * En el cobro de Windows sólo las teclas F y el mouse cobran: Enter y Espacio no «pican» el botón que quedó con el foco.
 * La pistola termina cada código con Enter, y con una terminal o un monto enfocados eso mandaba el cobro (Codex r5). Va
 * en cada control que registra dinero o manda un cobro, ANTES de su `clickable`; los demás siguen con el teclado (r6).
 */
fun Modifier.sinTeclasDeClic(enWindows: Boolean): Modifier =
    if (!enWindows) this else onPreviewKeyEvent { it.key == Key.Enter || it.key == Key.NumPadEnter || it.key == Key.Spacebar }

internal enum class TeclaDeMandar { PASAR, TRAGAR, MANDAR }

/**
 * Enter o Tab en un campo que se quita de la pantalla al mandar (el escáner de «Cambio» y de Cobrar). Se tragan las DOS
 * mitades y se manda sólo al SOLTAR: si mandaba al bajar (la acción «Listo» del campo), el campo ya no estaba al soltar y
 * ese soltar caía en el botón con foco —la X de «Cambio»— y la cerraba (hz:66afeac5:D4). Como `CantidadTecleable`.
 */
internal fun teclaDeMandar(tecla: Key, tipo: KeyEventType): TeclaDeMandar = when {
    tecla != Key.Enter && tecla != Key.NumPadEnter && tecla != Key.Tab -> TeclaDeMandar.PASAR
    tipo == KeyEventType.KeyUp -> TeclaDeMandar.MANDAR
    else -> TeclaDeMandar.TRAGAR
}

fun Modifier.mandaAlSoltarEnter(alSoltar: () -> Unit): Modifier = onPreviewKeyEvent { e ->
    when (teclaDeMandar(e.key, e.type)) {
        TeclaDeMandar.PASAR -> false
        TeclaDeMandar.TRAGAR -> true
        TeclaDeMandar.MANDAR -> { alSoltar(); true }
    }
}

/**
 * WINDOWS (hz:5e5cb690:D1): el único campo de una ventana que manda algo («Enviar ticket»). El cursor entra solo —y regresa si el envío
 * falló y el campo se vuelve a prender— y Enter hace lo mismo que el botón, si está [listo]. En ANDROID, nada: ahí abriría el teclado.
 */
@Composable
fun Modifier.campoQueManda(editable: Boolean, listo: Boolean, enviar: () -> Unit): Modifier {
    if (!LocalEsEscritorio.current) return this
    val foco = remember { FocusRequester() }
    val enter = remember { EnterDePersona() }
    val listoAhora by rememberUpdatedState(listo)
    val enviarAhora by rememberUpdatedState(enviar)
    LaunchedEffect(editable) { if (editable) runCatching { foco.requestFocus() } }
    return focusRequester(foco).onPreviewKeyEvent { e -> enter.tecla(e.key, e.type) { if (listoAhora) enviarAhora() } }
}

/** Para que Enter lo mande: el SERVIDOR no revisa el correo, y «ana@ejemplo» se daba por enviado. El botón sigue igual. */
internal fun correoCompleto(correo: String): Boolean = Patterns.EMAIL_ADDRESS.matcher(correo.trim()).matches()

/**
 * Con el cursor en un campo la pistola escribe ahí su código y lo termina con Enter: 10 números en «WhatsApp» son un teléfono completo, y
 * el ticket saldría a un desconocido. Un Enter pegado a la tecla anterior (menos de [PAUSA_MS]) es suyo y no manda. Como
 * [mandaAlSoltarEnter], se queda las dos mitades y manda al soltar: el campo ya no está y ese soltar caería en la pantalla de atrás.
 */
internal class EnterDePersona(private val reloj: () -> Long = System::currentTimeMillis) {
    private var ultima = 0L
    private var manda = false

    /** @return true si la tecla es Enter: no sigue su camino. */
    fun tecla(tecla: Key, tipo: KeyEventType, enviar: () -> Unit): Boolean {
        val esEnter = tecla == Key.Enter || tecla == Key.NumPadEnter
        if (tipo == KeyEventType.KeyDown) {
            val ahora = reloj()
            manda = esEnter && ahora - ultima >= PAUSA_MS
            ultima = ahora
        } else if (esEnter && manda) {
            manda = false
            enviar()
        }
        return esEnter
    }

    // ponytail: por tiempo, como `LectorDePistola` (una pistola va a ~10 ms por tecla y él espera 100); lo exacto sería saber de qué
    // aparato llega cada tecla.
    private companion object { const val PAUSA_MS = 100L }
}

/**
 * Mientras [cobroAbierto], lo de atrás (la venta) sólo recibe las teclas de [pasaDetrasDelCobro]: un producto que quedó con
 * el foco se «picaba» con Enter —la pistola termina cada código con Enter— y entraba al carrito sin cobrarse (pendientes,
 * Codex r1 #1). Va en la raíz de la venta, hermana del cobro (en iOS el cobro es otra pantalla y no hace falta).
 */
@Composable
fun Modifier.sinTeclasDetrasDelCobro(cobroAbierto: () -> Boolean): Modifier {
    val regla by rememberUpdatedState(cobroAbierto)
    val aviso = remember { { regla() } }
    // Cada zona quita sólo SU aviso: la que pierde el foco (o se va) no borra el de la que lo acaba de ganar.
    val quitarElMio = { if (MovimientoConTab.tapado === aviso) MovimientoConTab.tapado = null }
    DisposableEffect(Unit) { onDispose(quitarElMio) }
    return onFocusChanged { if (it.hasFocus) MovimientoConTab.tapado = aviso else quitarElMio() }
        .onPreviewKeyEvent { (regla() && !pasaDetrasDelCobro(it)) || tabSigueEnLoDeArriba(it, tapada = regla()) }
}

/**
 * Lista corta de lo que pasa: atajos (F1–F12, Esc: los atiende la ventana), las que mueven el foco hacia el cobro (Tab,
 * flechas, Inicio/Fin, Re/Av Pág) y las del sistema (volumen, atrás). Todo lo demás se frena. Adivinar «qué escribe» por
 * el carácter falló dos veces: en Windows las F y las flechas traen `CHAR_UNDEFINED` y en Android el centro del D-pad
 * trae 0, y las dos «picaban» o se perdían (pendientes, prueba en Windows real y Codex r3).
 */
internal fun pasaDetrasDelCobro(e: KeyEvent): Boolean = e.key in TECLAS_QUE_PASAN_DETRAS_DEL_COBRO

private val TECLAS_QUE_PASAN_DETRAS_DEL_COBRO = setOf(
    Key.F1, Key.F2, Key.F3, Key.F4, Key.F5, Key.F6, Key.F7, Key.F8, Key.F9, Key.F10, Key.F11, Key.F12, Key.Escape,
    Key.Tab, Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight,
    Key.MoveHome, Key.MoveEnd, Key.PageUp, Key.PageDown,
    Key.VolumeUp, Key.VolumeDown, Key.VolumeMute, Key.Back,
)

/** Los dígitos del teclado: los de arriba y los del bloque numérico. */
private val CIFRAS: Map<Key, Int> = listOf(
    listOf(Key.Zero, Key.One, Key.Two, Key.Three, Key.Four, Key.Five, Key.Six, Key.Seven, Key.Eight, Key.Nine),
    listOf(Key.NumPad0, Key.NumPad1, Key.NumPad2, Key.NumPad3, Key.NumPad4, Key.NumPad5, Key.NumPad6, Key.NumPad7, Key.NumPad8, Key.NumPad9),
).flatMap { it.withIndex() }.associate { it.value to it.index }

/** Lo que escribe [AtajosDelImporte]. Con el cursor en un campo son del campo: la ventana no se las da a los atajos. */
internal val TECLAS_DEL_IMPORTE: Set<Key> = CIFRAS.keys + setOf(Key.Plus, Key.NumPadAdd, Key.Backspace)

/**
 * WINDOWS (hz:15ec4b14:D13): el teclado de la computadora escribe el importe. [importe] se lee AL MOMENTO: dos teclas casi juntas llegan de
 * golpe (`LectorDePistola` las junta) y la pantalla no se repinta entre una y otra.
 *
 * Un código de la pistola no es un importe. Con su Enter se lo queda el lector; si no lo manda, o si la PC se trabó a media lectura, sus
 * números llegan hasta aquí: a la cuarta tecla pegada el importe vuelve al de antes y se ignora el resto. Uno de 1 a 3 números es idéntico a
 * una persona: queda a la vista, sin agregarse. Enter no agrega (la pistola termina cada código con Enter; founder, 19-oct).
 */
@Composable
internal fun AtajosDelImporte(activo: Boolean, importe: () -> Int, conCifra: (Int, Int) -> Int, poner: (Int) -> Unit, agregar: () -> Unit) {
    val antes = remember { longArrayOf(-1L, 0L) }   // la racha que se está escribiendo y el importe de antes de ella
    val siEsDePersona = { accion: () -> Unit ->
        if (antes[0] != AtajosDeTeclado.inicioDeLaRacha) {
            antes[0] = AtajosDeTeclado.inicioDeLaRacha
            antes[1] = importe().toLong()
        }
        if (AtajosDeTeclado.teclasDeLaRacha < TECLAS_DE_UN_CODIGO) accion() else poner(antes[1].toInt())
    }
    CIFRAS.forEach { (tecla, cifra) -> AtajoDeTeclado(tecla, activo) { siEsDePersona { poner(conCifra(importe(), cifra)) } } }
    AtajoDeTeclado(Key.Backspace, activo) { siEsDePersona { poner(importe() / 10) } }
    AtajoDeTeclado(Key.Plus, activo) { siEsDePersona(agregar) }
    AtajoDeTeclado(Key.NumPadAdd, activo) { siEsDePersona(agregar) }
}

/** El mismo largo mínimo de un código que `LectorDePistola`. */
private const val TECLAS_DE_UN_CODIGO = 4

/** La tecla en chiquito a la derecha de su botón. Sólo en Windows. */
@Composable
fun TeclaDeAtajo(
    texto: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    if (!LocalEsEscritorio.current) return
    Text(
        text = texto,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        modifier = modifier
            .border(1.dp, color.copy(alpha = 0.4f), RoundedCornerShape(AvoqadoTheme.cornerRadius.sm))
            .padding(horizontal = AvoqadoTheme.spacing.xxs, vertical = 1.dp),
    )
}
