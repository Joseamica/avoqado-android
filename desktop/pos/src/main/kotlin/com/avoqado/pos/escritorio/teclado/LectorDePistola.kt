package com.avoqado.pos.escritorio.teclado

import android.util.Log
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.bloqueo.VentanaDelCandadoAbierta
import com.avoqado.pos.pos.data.LectorHidBus
import com.avoqado.pos.pos.presentation.scanner.BuscadorConElCursor
import com.avoqado.pos.giftcards.presentation.AvisosPasajeros
import com.avoqado.pos.giftcards.presentation.VentanasYPistola
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.Window
import java.awt.event.KeyEvent
import javax.swing.SwingUtilities
import javax.swing.Timer

/**
 * La pistola de códigos (USB o Bluetooth) en Windows. En Android entra por `MainActivity.dispatchKeyEvent` → `LectorHidBus`;
 * en escritorio no hay Activity y, hasta el 7-oct, nada la escuchaba: en la pantalla de cobro (sin campo de texto) lo que
 * tecleaba la pistola no llegaba a ningún lado. Caso real: La Galeterie — el vale salía bien y la caja «no lo leía».
 *
 * 🔴 Por qué no se usa `LectorHid` de Android (ver LectorHidHallazgoTest): ante Windows pistola y teclado son el MISMO
 * aparato, y LectorHid se come teclas en cuanto ve dos rápidas — una persona perdería letras. Aquí no se come nada a ciegas:
 * cada tecla se RETIENE hasta saber si es de una ráfaga. Si la ráfaga cierra con Enter (o Tab) y mide al menos [largoMinimo],
 * es un código y ninguna de sus teclas llega a la app; si no, se DEVUELVEN todas, en su orden. A una persona le cuesta una
 * demora de [esperaMs] como mucho.
 *
 * 🔴 Con un campo de texto escribiendo no se toca nada: la pistola teclea ahí como un teclado (el campo manual de
 * «Escanear» y los demás buscadores dependen de eso). La excepción es «Buscar» de productos ([BuscadorConElCursor], hz:bddf63f4:D1):
 * ahí tampoco se retiene nada, sólo se MIRA; si lo escrito resultó ser una ráfaga con su Enter, se regresa la búsqueda a como estaba
 * y el código entra a la venta. Una ráfaga puede empezar en el campo y acabar retenida, o al revés: un aviso se abrió o se quitó en medio.
 *
 * Todo corre en el hilo de Swing (el despachador de teclas y el Timer). Lógica pura salvo las tres funciones que recibe.
 */
class LectorDePistola(
    private val reenviar: (KeyEvent) -> Unit,
    private val emitir: (String) -> Unit,
    private val programar: (Int, () -> Unit) -> Unit,
    /** Máximo entre dos teclas de la misma ráfaga: una pistola va a ~10 ms; una persona, a 80-300 ms. Calibrable. */
    private val maxIntervaloMs: Long = 60,
    /** Cuánto se retiene sin que llegue otra tecla. Mayor que [maxIntervaloMs]: el reloj de Windows avanza a saltos de ~16 ms. */
    private val esperaMs: Int = 100,
    /** Como en Android: dos teclas rápidas + Enter (un atajo) no son un código. */
    private val largoMinimo: Int = 4,
) {
    private val retenidas = mutableListOf<KeyEvent>()
    private val texto = StringBuilder()               // la ráfaga entera: lo retenido y lo que se fue escribiendo en «Buscar»
    private var buscar: BuscadorConElCursor.Campo? = null   // el «Buscar» donde cayó parte de la ráfaga…
    private var antes = ""                                  // …y lo que decía antes de ella
    private var seMovio = false                             // …y si cambió en algún momento (con todo seleccionado, el mismo código lo deja igual)
    private val abajo = mutableSetOf<Int>()           // retenidas que bajaron y todavía no suben
    private val tragarAlSoltar = mutableSetOf<Int>()  // teclas de un código ya emitido: su «soltar» tampoco llega
    private var tragarTipeoDelFinal = false
    private var ultimaMs = 0L
    private var soltoShift = false                    // se soltó un Shift después de la última tecla que escribe

    /** El temporizador soltó una ráfaga que, por el reloj de las teclas, seguía viva (PC trabada): su resto pasa tal cual. */
    private var partida = false
    private var turno = 0

    /** @param buscador «Buscar», si tiene el cursor. @return true si [e] NO sigue su camino ahora (se retuvo, o era del código). */
    fun procesar(e: KeyEvent, escribiendo: Boolean, buscador: BuscadorConElCursor.Campo? = null): Boolean = when (e.id) {
        KeyEvent.KEY_PRESSED -> alBajar(e, escribiendo, buscador)
        KeyEvent.KEY_TYPED -> when {
            tragarTipeoDelFinal && e.keyChar in FINALES -> { tragarTipeoDelFinal = false; true }
            retenidas.isEmpty() -> false
            else -> { retenidas += e; true }
        }
        KeyEvent.KEY_RELEASED -> when {
            tragarAlSoltar.remove(e.keyCode) -> true
            e.keyCode == KeyEvent.VK_SHIFT -> { soltoShift = true; false }
            e.keyCode in MODIFICADORES || retenidas.isEmpty() -> false
            else -> { retenidas += e; abajo -= e.keyCode; true }
        }
        else -> false
    }

    private fun alBajar(e: KeyEvent, escribiendo: Boolean, buscador: BuscadorConElCursor.Campo?): Boolean {
        tragarTipeoDelFinal = false
        // La letra ya trae su Shift en los modificadores: un Shift suelto ni parte la ráfaga ni se retiene.
        if (e.keyCode in MODIFICADORES) return false
        buscar?.let { if (it.texto() != antes) seMovio = true }
        if (escribiendo && buscador == null) {
            soltar()
            partida = false
            return false
        }
        val esFinal = e.keyCode == KeyEvent.VK_ENTER || e.keyCode == KeyEvent.VK_TAB
        // De una mayúscula a otra, con el Shift completo en medio (Shift↑ Shift↓), caben dos eventos más que entre dos números, y en
        // Windows cada uno gasta un salto de su reloj: con SendKeys, 62-64 ms contra 31 (medido el 2-nov en la Alienware). De
        // «PIZZAS-001» sólo llegaba «S-001». El plazo extra es sólo para ese caso: quien sostiene Shift no lo suelta entre letras, y
        // el Enter de quien escribe no lo alcanza. Se mantiene debajo de [esperaMs], para que el temporizador siga siendo el que manda.
        val plazoMs = if (e.isShiftDown && soltoShift && !esFinal) maxIntervaloMs * 3 / 2 else maxIntervaloMs
        soltoShift = false
        val seguida = e.`when` - ultimaMs <= plazoMs
        if (partida) {
            if (seguida) {
                // Su inicio ya se devolvió: emitirla sería un código cortado (un vale que no existe).
                ultimaMs = e.`when`
                if (esFinal) partida = false
                return false
            }
            partida = false
        }
        if (esFinal) {
            val codigo = texto.toString().trim()
            // «Buscar» puede seguir marcado detrás de una ventana con su propio campo: si no cambió en toda la ráfaga, las letras no cayeron en él.
            val seEscribio = buscar != null && seMovio
            // En «Buscar» persona y pistola son el mismo teclado: una palabra corta tecleada muy rápido con su Enter no es un disparo (r3 #1).
            // Tampoco si el catálogo la conoce: una persona rápida que busca «1234» la agregaría sin querer (Codex r5 #2 y #3).
            if (retenidas.isEmpty() && !seEscribio || !seguida || codigo.length < if (seEscribio) LARGO_EN_BUSCAR else largoMinimo) {
                soltar()
                return false
            }
            if (seEscribio) buscar?.poner(antes)
            tragarAlSoltar += abajo
            tragarAlSoltar += e.keyCode
            tragarTipeoDelFinal = true
            descartar()
            emitir(codigo)
            return true
        }
        val c = e.keyChar
        val escribe = c != KeyEvent.CHAR_UNDEFINED && !c.isISOControl() && !esAtajo(e)
        if (!escribe) {
            soltar()
            return false
        }
        if (texto.isNotEmpty() && !seguida) soltar()
        if (escribiendo) {
            if (buscar == null) {
                buscar = buscador
                antes = buscador!!.texto()
                seMovio = false
            }
            entregar()
            texto.append(c)
            ultimaMs = e.`when`
            return false
        }
        retenidas += e
        abajo += e.keyCode
        texto.append(c)
        ultimaMs = e.`when`
        val mio = ++turno
        programar(esperaMs) {
            if (mio == turno && retenidas.isNotEmpty()) {
                soltar()
                partida = true
            }
        }
        return true
    }

    /** Ctrl o Alt solos (no los dos: Ctrl+Alt es AltGr, que escribe «@» en teclado español) o la tecla Windows. */
    private fun esAtajo(e: KeyEvent) = e.isControlDown != e.isAltDown || e.isMetaDown

    /**
     * Bloqueo de pantalla (hz:5e806e4b): con la caja tapada se tira lo retenido SIN entregarlo (ni a la caja ni como código) y el
     * temporizador pendiente ya no suelta nada.
     */
    fun vaciarSinEntregar() {
        descartar()
        partida = false
        tragarTipeoDelFinal = false
        // El «soltar» pendiente de un código leído antes de taparse (o en el candado) no se come la siguiente tecla de la otra
        // ventana (hz:4e87da3e:D12, Codex r1 #5).
        tragarAlSoltar.clear()
    }

    /** Devuelve lo retenido, una sola vez y en su orden. */
    private fun soltar() {
        entregar()
        descartar()
    }

    private fun entregar() {
        val salen = retenidas.toList()
        turno++
        retenidas.clear()
        abajo.clear()
        salen.forEach(reenviar)
    }

    private fun descartar() {
        turno++
        retenidas.clear()
        texto.setLength(0)
        buscar = null
        abajo.clear()
    }

    private companion object {
        val FINALES = setOf('\n', '\r', '\t')
        // ponytail: en «Buscar» un código de 4 o 5 se queda escrito (la búsqueda lo enseña y se toca). Lo exacto es saber de qué aparato
        // llega cada tecla (Raw Input de Windows); hacerlo si un negocio con pistola USB y etiquetas cortas lo reporta.
        const val LARGO_EN_BUSCAR = 6
        val MODIFICADORES = setOf(
            KeyEvent.VK_SHIFT, KeyEvent.VK_CONTROL, KeyEvent.VK_ALT, KeyEvent.VK_ALT_GRAPH, KeyEvent.VK_META,
            KeyEvent.VK_WINDOWS, KeyEvent.VK_CAPS_LOCK, KeyEvent.VK_NUM_LOCK,
        )
    }
}

/** Lo que emite la pistola entra al MISMO bus que en Android (`LectorHidBus.leidos` → `CartViewModel.codigosEscaneados`). */
fun emisorDelBus(bus: LectorHidBus): (String) -> Unit {
    // D14 (18-nov): por la puerta pública del bus, la misma del lector integrado de Sunmi. Antes se emitía por reflexión
    // sobre `_codigos`, y al cambiar el bus (los códigos viajan con su lectura en inglés) la pistola de Windows se quedaba
    // sin llegar al cobro.
    // hz:8ee25992:D1: con una ventana con botones encima se tira, como en ANDROID (founder, 17-dic: «a propósito», hz:bddf63f4:D1).
    return { if (VentanasYPistola.frenan()) Log.i("Lector", "código descartado con una ventana encima (${it.length} caracteres)") else bus.recibirDelLectorIntegrado(it) }
}

/**
 * Qué «Buscar» vigila el lector: el que tiene el cursor, sólo con la pantalla principal enfocada. Con una ventana encima (un diálogo, una
 * hoja) las teclas son de ella y el lector se porta como antes; con la caja tapada, sólo existe el PIN (Codex r3 #4). PURA.
 */
internal fun buscadorParaElLector(tapada: Boolean, capaEncima: Boolean, actual: BuscadorConElCursor.Campo?): BuscadorConElCursor.Campo? =
    actual.takeUnless { tapada || capaEncima }

/**
 * A qué ventana le toca el teclado físico: con la caja tapada, sólo a la del candado (la cajera teclea su PIN, hz:4e87da3e:D12); sin
 * tapar, sólo a la de la caja. Las demás ventanas de la app no pasan por el lector.
 */
internal fun leTocaAlLector(tapada: Boolean, deLaCaja: Boolean, delCandado: Boolean): Boolean = if (tapada) delCandado else deLaCaja

/**
 * Engancha [LectorDePistola] a la ventana de la caja con un KeyEventDispatcher de AWT, que ve cada tecla ANTES que Compose.
 * Si algo truena aquí, la tecla sigue su camino: el lector nunca deja al cajero sin teclado.
 */
object PistolaDeLaVentana {
    private var despachador: KeyEventDispatcher? = null

    fun instalar(ventana: Window, emitir: (String) -> Unit) {
        desinstalar()
        val focos = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        val lector = LectorDePistola(
            // La entrega normal de AWT al componente, SIN volver a pasar por este despachador. Una tecla que el temporizador suelta
            // tarde sólo se entrega si su ventana todavía es la que oye el teclado (la caja tapada no recibe nada).
            reenviar = { if (leToca(it, ventana)) focos.redispatchEvent(it.component, it) },
            // Nunca se registra el código (puede ser la tarjeta de un cliente): sólo cuántos caracteres. Con la caja tapada se tira:
            // no llega al cobro ni al PIN del candado (hz:5e806e4b; hz:4e87da3e:D12).
            emitir = {
                if (PantallaDelPos.tapada.value) {
                    Log.i("Lector", "código descartado con la caja tapada (${it.length} caracteres)")
                } else {
                    Log.i("Lector", "código leído (${it.length} caracteres)")
                    emitir(it)
                }
            },
            programar = { ms, f -> Timer(ms) { f() }.apply { isRepeats = false }.start() },
        )
        var tapadaAntes = PantallaDelPos.tapada.value
        despachador = KeyEventDispatcher { e ->
            val tapada = PantallaDelPos.tapada.value
            // Al taparse o destaparse, lo retenido de antes se tira: no se mezcla con lo que llega a la otra ventana. Un Enter que la
            // cajera sostiene al destapar sí llega a la caja, como en «Cambiar usuario» (Codex r3: filtrarlo abría casos peores).
            if (tapada != tapadaAntes) {
                tapadaAntes = tapada
                runCatching { lector.vaciarSinEntregar() }
            }
            // Bloqueo de pantalla (hz:5e806e4b): con la caja tapada sólo el candado oye el teclado físico; lo de las demás ventanas
            // se tira. hz:4e87da3e:D12: lo del candado pasa por el lector, que separa la pistola (se tira) de la persona (al PIN).
            if (!leToca(e, ventana)) return@KeyEventDispatcher tapada
            // El aviso que se quita solo no tiene el foco: su Esc se atiende aquí, no en la ventana de abajo (Codex r4 #1).
            if (!tapada && AvisosPasajeros.atenderEsc(e)) return@KeyEventDispatcher true
            val origen = e.component
            // inputMethodRequests != null = un campo de Compose escribiendo (lo mismo que lee TecladoDeLaVentana).
            val buscador = buscadorParaElLector(tapada, TecladoDeLaVentana.capaEnfocada() != null, BuscadorConElCursor.actual)
            runCatching { lector.procesar(e, escribiendo = origen.inputMethodRequests != null, buscador) }
                .onFailure { Log.w("Lector", "El lector de pistola falló; la tecla sigue su camino", it) }
                .getOrDefault(false)
        }.also(focos::addKeyEventDispatcher)
    }

    private fun leToca(e: KeyEvent, caja: Window): Boolean {
        val origen = e.component ?: return false
        fun de(ventana: Window?) = ventana != null && (origen === ventana || SwingUtilities.getWindowAncestor(origen) === ventana)
        return leTocaAlLector(PantallaDelPos.tapada.value, deLaCaja = de(caja), delCandado = de(VentanaDelCandadoAbierta.actual))
    }

    fun desinstalar() {
        despachador?.let { KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(it) }
        despachador = null
    }
}
