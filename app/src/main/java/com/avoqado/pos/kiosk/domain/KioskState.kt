package com.avoqado.pos.kiosk.domain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Canal único hacia la cara del cliente cuando trabaja como KIOSCO.
 *
 * Singleton por la misma razón que [com.avoqado.pos.customerdisplay.CustomerDisplayState]:
 * la ventana de la segunda pantalla vive fuera del ciclo de vida de cualquier
 * pantalla del cajero, así que nadie "dueño" puede sostener el estado.
 *
 * 🔴 **Apagado por defecto, y esa es la garantía de que no rompe nada.** Con
 * [enabled] en false este objeto no existe para la app: la segunda pantalla
 * sigue siendo el espejo de siempre y ni una línea del mostrador cambia de
 * comportamiento. Prenderlo es lo único que mete al kiosco a la ventana.
 */
@Singleton
class KioskState @Inject constructor() {

    // MARK: - ¿El kiosco está prendido?

    private val _enabled = MutableStateFlow(false)

    /**
     * true ⇒ la cara del cliente es un kiosco de autoservicio.
     * false ⇒ es el espejo del mostrador de siempre.
     */
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    fun setEnabled(value: Boolean) {
        if (_enabled.value == value) return
        _enabled.value = value
        // Al apagar se vuelve a reposo: si no, al re-prenderlo aparecería el
        // nombre del cliente anterior en la pantalla, de cara a la entrada.
        if (!value) {
            restart()
            _notice.value = null
            // Al prenderlo otra vez todavía no ha contestado nadie: «Cargando…», no lo de la vez anterior (D3, 30-nov).
            _sinRed.value = null
        }
    }

    // MARK: - ¿La última lista falló por red? (Codex r4 #8)

    private val _sinRed = MutableStateFlow<Boolean?>(null)

    /**
     * true ⇒ la última consulta de la lista falló (sin red, o el SERVIDOR no dio una lista válida, Codex r8): el reposo dice
     * «Sin conexión…» y no «se abre antes…».
     * null ⇒ todavía no contesta la primera (D3, 30-nov): el reposo dice «Cargando…».
     */
    val sinRed: StateFlow<Boolean?> = _sinRed.asStateFlow()

    fun setSinRed(value: Boolean) {
        _sinRed.value = value
    }

    // MARK: - El aviso general (Codex r6 #3)

    private val _notice = MutableStateFlow<KioskNotice?>(null)

    /**
     * «¡Listo, Sofía! Cama 4» / «Ya habías registrado tu llegada», en su PROPIO estado: ningún refresco de la lista, cambio
     * de clase ni rechazo de otra alumna lo toca. Lo pone y lo quita (a los 5 s, con OK o con el toque de otro nombre)
     * quien conduce.
     */
    val notice: StateFlow<KioskNotice?> = _notice.asStateFlow()

    fun setNotice(value: KioskNotice?) {
        _notice.value = value
    }

    // MARK: - El QR de la llegada: ya no existe (hz:d46b99a0)

    /** Siempre null: la app nueva no pinta QR de llegada. Queda sólo hasta que la pantalla deje de leerlo (A4). */
    val qr: StateFlow<String?> = MutableStateFlow<String?>(null).asStateFlow()

    // MARK: - Lo que se ve

    private val _content = MutableStateFlow<KioskContent>(KioskContent.Welcome)
    val content: StateFlow<KioskContent> = _content.asStateFlow()

    private val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var revertJob: Job? = null

    /**
     * La última lista de la clase que se enseñó, para volver a ella sin esperar a la red.
     * Es lo que ya estaba a la vista de todos (nombre + inicial), no datos de una persona.
     * Se olvida cuando el reloj cierra la clase.
     */
    var lastRoster: KioskContent.Roster? = null
        private set
    private var lastRosterAt = 0L

    /**
     * Reloj inyectable para las pruebas. MONÓTONO, en ms: sólo mide intervalos (la frescura de la lista). Con la hora de
     * pared, un reloj que retrocede congelaba la lista horas (Codex 0.e r2 R1-2).
     */
    internal var now: () -> Long = { System.nanoTime() / 1_000_000 }

    fun show(content: KioskContent) {
        when (content) {
            // La hora NO se toca aquí: una confirmación local (✓, renglón abierto) no hace más
            // nueva la lista. Sólo la que llega del servidor ([showFromServer]) cuenta (Codex r3).
            is KioskContent.Roster -> lastRoster = content
            is KioskContent.Welcome -> lastRoster = null
            else -> Unit
        }
        _content.value = content
        revertJob?.cancel()

        // 🔴 Todo lo que enseñe datos de una persona se borra solo. Un kiosco
        // en la entrada no tiene quien lo cierre: sin este temporizador, el
        // nombre y las clases de quien acaba de pasar se quedan ahí para el
        // siguiente de la fila.
        val timeoutMs = when (content) {
            is KioskContent.CheckedIn -> DONE_TIMEOUT_MS
            // r4 #40: 20 s pase lo que pase; ni «Imprimir» ni un toque la alargan ([keepAlive], [replaceQuietly]).
            is KioskContent.Purchased -> PURCHASED_TIMEOUT_MS
            is KioskContent.Coach -> coachTimeout(content)
            // Identify también: cada tecla reinicia la cuenta (`keepAlive`), así que a quien
            // teclea despacio no se le borra; lo que se borra es el número que alguien dejó
            // a medias y se fue (Codex r1, 26-oct).
            // …salvo mientras busca: vencerla ahí descartaría el «Listo» de un check-in que sí
            // se registró (Codex r2). La búsqueda termina sola con los límites del cliente.
            is KioskContent.Identify -> if (content.searching) null else IDENTIFIED_TIMEOUT_MS
            is KioskContent.Found, is KioskContent.Offer -> IDENTIFIED_TIMEOUT_MS
            is KioskContent.Trouble -> TROUBLE_TIMEOUT_MS
            is KioskContent.Paying -> payingTimeout(content)
            else -> null
        }
        timeoutMs?.let { scheduleRestart(it) }
    }

    private fun scheduleRestart(afterMs: Long) {
        revertJob?.cancel()
        revertJob = timerScope.launch {
            delay(afterMs)
            // 🔴 A la LISTA, no al reposo. Antes ponía «Bienvenida» sin avisarle a nadie y la
            // lista sólo regresaba con el siguiente tic del reloj (~15 s, D3, 26-oct): la de
            // atrás veía «El registro se abre antes de cada clase» con la clase abierta.
            backToList()
            onTimedOut?.invoke()
        }
    }

    /**
     * El cliente sigue tocando: reinicia el temporizador para que no se le
     * desaparezca la pantalla enfrente. No aplica al reposo ni a la captura.
     */
    fun keepAlive() {
        val c = _content.value
        val timeoutMs = when (c) {
            is KioskContent.CheckedIn -> DONE_TIMEOUT_MS
            is KioskContent.Purchased -> return
            is KioskContent.Coach -> coachTimeout(c) ?: return
            is KioskContent.Identify -> if (c.searching) return else IDENTIFIED_TIMEOUT_MS
            is KioskContent.Found, is KioskContent.Offer -> IDENTIFIED_TIMEOUT_MS
            is KioskContent.Trouble -> TROUBLE_TIMEOUT_MS
            is KioskContent.Paying -> payingTimeout(c)
            else -> return
        }
        scheduleRestart(timeoutMs)
    }

    /**
     * El panel «Coach»: 6 s con el resultado; nada mientras se manda (la respuesta tiene que verse); 30 s sin toques en lo
     * demás. La espera corta de 3 PIN malos (30 s) se ve entera y luego cuenta lo de siempre; una larga del SERVIDOR (429) no
     * tapa la lista de las alumnas: el panel se cierra a los 30 s y al abrirlo otra vez sigue la cuenta.
     */
    private fun coachTimeout(c: KioskContent.Coach): Long? {
        val aviso = c.aviso
        return when {
            aviso is CoachAviso.Hecho -> COACH_DONE_MS
            c.sending -> null
            aviso is CoachAviso.Espera && aviso.segundos * 1_000L <= COACH_IDLE_MS -> aviso.segundos * 1_000L + COACH_IDLE_MS
            else -> COACH_IDLE_MS
        }
    }

    /**
     * Cambia lo que se ve SIN tocar su reloj, y sólo si sigue la MISMA pantalla. Lo que no es un toque —el PIN que se borra
     * solo, la cuenta regresiva, el aviso de la impresión— no alarga la pantalla.
     */
    fun replaceQuietly(content: KioskContent) {
        if (content::class != _content.value::class) return
        _content.value = content
    }

    /**
     * 🔴 El QR no se queda para siempre (D3): antes «Paying» no vencía y, si la persona se iba sin
     * pagar, la entrada quedaba con su QR y sin la lista de la clase. 5 min alcanzan para sacar el
     * teléfono y pagar; si paga después, el servidor entrega igual. Sin enlace (falló), como un error.
     */
    private fun payingTimeout(c: KioskContent.Paying): Long = if (c.failed) TROUBLE_TIMEOUT_MS else PAYING_TIMEOUT_MS

    /** Vuelve al reposo YA y suelta cualquier dato de la persona anterior. */
    fun restart() {
        revertJob?.cancel()
        lastRoster = null
        _content.value = KioskContent.Welcome
    }

    /**
     * Terminó con alguien: vuelve a la lista de la clase abierta, limpia (sin el renglón
     * abierto de quien ya se fue). Sin clase abierta, al reposo. Igual suelta los datos de
     * la persona: la lista es lo que ya estaba a la vista.
     *
     * 🔴 Sólo una lista RECIENTE. Mientras alguien teclea el reloj no repinta, y la clase pudo
     * cerrarse (o cambiar la sucursal): una lista vieja volvería a enseñar nombres que ya no
     * tocan. Vieja ⇒ reposo, y quien conduce pide la lista al día enseguida (Codex r1, 26-oct).
     */
    fun backToList() {
        val lista = lastRoster?.takeIf { now() - lastRosterAt < LIST_FRESH_MS }
        if (lista == null) return restart()
        // El panel abierto era de quien ya se fue; los paneles se quedan (con lo que contestó el SERVIDOR mientras tanto)
        // y el aviso también: se quita solo a los 5 s.
        show(lista.copy(busyId = null, justConfirmedId = null, openPanelId = null))
    }

    /**
     * Otra pantalla está encima (comprar un paquete): lo que contesta el SERVIDOR de un código se guarda en la lista que
     * «Cancelar» restaura, sin enseñarla y sin hacerla más nueva. Así no se pierde un ✓ aceptado ni queda un panel atorado.
     */
    fun updateHiddenRoster(roster: KioskContent.Roster) {
        if (_content.value !is KioskContent.Roster && lastRoster != null) lastRoster = roster
    }

    /** La lista recién llegada del servidor: la única que cuenta para su vigencia. */
    fun showFromServer(roster: KioskContent.Roster) {
        show(roster)
        lastRosterAt = now()
    }

    /**
     * Cerró la ventana de la clase: la lista CADUCA. Se borra la copia que «Cancelar» recupera y, si la lista está en
     * pantalla, se pone la bienvenida. Nada más (Modo Autoservicio 0.e, Codex r3 #2): no sube [epoch] ni llama
     * [restart], así que no borra a quien teclea en «¿No apareces?», paga un paquete o lee su confirmación.
     */
    fun expireRoster() {
        lastRoster = null
        if (_content.value is KioskContent.Roster) show(KioskContent.Welcome)
    }

    /** Sube con cada cambio de sesión: una consulta que salió antes ya no puede pintar. */
    var epoch = 0
        private set

    /**
     * Cambió la sesión o la sucursal: lo que hay a la vista y lo guardado son de la anterior.
     * Se borra la pantalla (no sólo la copia) y se invalidan las consultas en camino (Codex r3).
     */
    fun forgetRoster() {
        epoch++
        _notice.value = null
        restart()
    }

    // MARK: - Lo que el cliente toca (de vuelta hacia quien conduce)

    /** Tocó "Tengo clase hoy": arranca la identificación. */
    var onStart: (() -> Unit)? = null

    /** Un dígito del teclado propio. La ventana del cliente NO recibe el del sistema. */
    var onDigit: ((String) -> Unit)? = null
    var onDelete: (() -> Unit)? = null
    /** Abrió el selector de país (sólo cuenta como toque: el selector vive en la pantalla). */
    var onPickCountry: (() -> Unit)? = null

    /** Eligió su país en el selector: cambia la lada con la que se compone su teléfono. */
    var onCountry: ((com.avoqado.pos.designsystem.components.Country) -> Unit)? = null

    /** Buscar con el número tecleado. */
    var onSearch: (() -> Unit)? = null

    /** Tocó su nombre en la lista de la clase en curso. Es el camino normal. */
    var onCheckIn: ((KioskPerson) -> Unit)? = null

    /**
     * Confirmó desde el camino a mano (se buscó y eligió su clase). Separado del
     * de arriba a propósito: son dos superficies distintas hacia el mismo
     * check-in, y colapsarlas obligaría a adivinar de cuál vino el toque.
     */
    var onCheckInSession: ((KioskSession) -> Unit)? = null

    /** "Quiero un paquete": abre la oferta. */
    var onSeePacks: (() -> Unit)? = null

    /** Marca/desmarca un paquete. NO cobra. */
    var onPackToggled: ((String) -> Unit)? = null

    /** Confirmó la compra: AQUÍ sí sale el cobro hacia la terminal. */
    var onBuy: (() -> Unit)? = null

    /** Empezar de nuevo / cancelar. Siempre disponible. */
    var onRestart: (() -> Unit)? = null

    /** Una pantalla de persona se venció sola: quien conduce pide la lista al día. */
    var onTimedOut: (() -> Unit)? = null

    // MARK: - El panel del código (hz:d46b99a0)

    /** Un dígito del código de llegada; al 2.º el panel confirma solo. */
    var onCodeDigit: ((String) -> Unit)? = null
    var onCodeDelete: (() -> Unit)? = null

    /** «Reenviar»: el mismo código por otra entrega (sólo con `canResend`). */
    var onCodeResend: (() -> Unit)? = null

    /** «Reintentar» sin red: repite la misma petición (al confirmar, el mismo `attemptId`). */
    var onCodeRetry: (() -> Unit)? = null

    /** «Cancelar»: cierra el panel visible; su petición sigue. */
    var onCodeCancel: (() -> Unit)? = null

    /** «OK» del aviso «¡Listo, …!» / «Ya habías registrado tu llegada». */
    var onNoticeOk: (() -> Unit)? = null

    // MARK: - Coach (contratos §1) y el recibo de la compra (contratos §2)

    /** «Coach» de la esquina (bienvenida y lista): abre el panel del PIN. Sin callback, la esquina no lo pinta. */
    var onCoach: (() -> Unit)? = null
    var onCoachDigit: ((String) -> Unit)? = null
    var onCoachDelete: (() -> Unit)? = null
    var onCoachRegister: (() -> Unit)? = null
    var onCoachCancel: (() -> Unit)? = null

    /** «Listo» del resultado del Coach: a la lista sin esperar los 6 s. */
    var onCoachDone: (() -> Unit)? = null

    /** [Imprimir recibo] de «Compra confirmada». */
    var onPrintReceipt: (() -> Unit)? = null

    /** Suelta las devoluciones de llamada al desmontar quien conducía. */
    fun clearCallbacks() {
        onStart = null
        onDigit = null
        onDelete = null
        onPickCountry = null
        onCountry = null
        onSearch = null
        onCheckIn = null
        onCheckInSession = null
        onSeePacks = null
        onPackToggled = null
        onBuy = null
        onRestart = null
        onTimedOut = null
        onCodeDigit = null
        onCodeDelete = null
        onCodeResend = null
        onCodeRetry = null
        onCodeCancel = null
        onNoticeOk = null
        onCoach = null
        onCoachDigit = null
        onCoachDelete = null
        onCoachRegister = null
        onCoachCancel = null
        onCoachDone = null
        onPrintReceipt = null
    }

    companion object {
        /** Sin tocar el panel del código este tiempo, se cierra (su petición sigue). */
        const val PANEL_IDLE_MS = 60_000L

        /** Lo que dura a la vista el aviso de llegada, o un rechazo antes de volver a la lista. */
        const val NOTICE_MS = 5_000L

        // Alcanza para leer "listo, Ana" y alejarse.
        private const val DONE_TIMEOUT_MS = 12_000L
        // «Compra confirmada»: leer el folio y, si quiere, imprimir (r4 #40).
        private const val PURCHASED_TIMEOUT_MS = 20_000L
        /** El panel «Coach»: sin toques se cierra; con el resultado, lo que tarda en leerse. */
        const val COACH_IDLE_MS = 30_000L
        const val COACH_DONE_MS = 6_000L
        // Con datos de una persona en pantalla se corta antes: es lo que
        // vería el siguiente de la fila si ella se va sin cerrar.
        private const val IDENTIFIED_TIMEOUT_MS = 45_000L
        private const val TROUBLE_TIMEOUT_MS = 15_000L
        private const val PAYING_TIMEOUT_MS = 300_000L
        // Lo que tarda alguien en teclear y elegir; más viejo que esto, mejor preguntar.
        private const val LIST_FRESH_MS = 120_000L
    }
}
