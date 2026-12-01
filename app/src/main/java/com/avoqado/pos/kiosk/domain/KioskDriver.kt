package com.avoqado.pos.kiosk.domain

import com.avoqado.pos.designsystem.components.Countries
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.kiosk.data.KioskPhone
import com.avoqado.pos.kiosk.data.KioskRosterDto
import com.avoqado.pos.kiosk.data.KioskTap
import com.avoqado.pos.kiosk.data.PackStatus
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.ReciboDeCompraDelKiosco
import com.avoqado.pos.reservations.data.PendingReservationActionDao
import com.avoqado.pos.reservations.data.ReservationActionsRetrier
import com.avoqado.pos.reservations.data.ReservationRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.avoqado.pos.kiosk.data.KioskCheckInApi
import com.avoqado.pos.kiosk.domain.KioskCodePanel.Note
import com.avoqado.pos.kiosk.domain.KioskCodePanel.Stage
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Quien CONDUCE el kiosco. Su idea central: **la pantalla la manda el reloj, no
 * una persona.**
 *
 * A las 5:40 se abre sola la lista de la clase de las 6:00; al cerrar su ventana
 * se cierra sola y vuelve a la marca del negocio; a las 6:40 se abre la de las
 * 7:00. Nadie del estudio toca nada, y **la agenda del día jamás aparece** — sólo
 * quien viene a la clase de ahorita.
 *
 * 🔴 **La ventana la decide el SERVIDOR** (Modo Autoservicio 0.e): la lista del
 * kiosco (`…/kiosk/roster`) ya llega filtrada, con `closesAt` (cierre de su
 * ventana, hora del servidor) y `closesInMs` (lo que le quedaba al contestar). El
 * aparato no calcula ventanas ni usa su hora de pared, y el servidor la vuelve a
 * checar al registrar la llegada (422 `CHECK_IN_OUTSIDE_WINDOW`).
 *
 * **La llegada lleva código** (hz:d46b99a0): la alumna toca su nombre, le llega un código de 2 dígitos y lo teclea en
 * SU panel. Cada nombre tiene su propia petición ([codeJobs]): tocar a otra no cancela la anterior. **Sin red es
 * online-only a propósito y lo dice** (gris, «Reintentar»): la app nueva nunca guarda una llegada sin código.
 * - la lista CADUCA sola al cerrar su ventana ([KioskState.expireRoster]), sin borrar a quien teclea o paga, y esperando
 *   a quien confirma en ese instante;
 * - la cola de la versión anterior (filas `KioskTap`/`KioskPhone` ya guardadas) la sigue mandando el
 *   [ReservationActionsRetrier] por su ruta vieja, y cada respuesta buena de la lista también la vacía.
 *
 * Singleton y no ViewModel: la segunda pantalla sigue viva sin importar en qué
 * pantalla ande el cajero.
 */
@Singleton
class KioskDriver @Inject constructor(
    private val kiosk: KioskState,
    private val dates: VenueDateTimeFormatter,
    private val kioskCheckIn: KioskCheckInApi,
    private val pendingDao: PendingReservationActionDao,
    private val retrier: ReservationActionsRetrier,
    private val printer: PrinterService,
) {

    /**
     * Reloj MONÓTONO en nanos (también en WINDOWS). Las pruebas lo cambian; no va en el constructor porque Dagger y
     * Guice no ven valores por default.
     */
    internal var mono: () -> Long = System::nanoTime

    /** ¿Este aparato trae impresora integrada? (correcciones r5 #17). Las pruebas lo cambian. */
    internal var conIntegrada: () -> Boolean = { traeImpresoraIntegrada(android.os.Build.MANUFACTURER, android.os.Build.MODEL) }


    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var ticker: Job? = null
    private var work: Job? = null
    private var refreshJob: Job? = null
    private var expiry: Job? = null

    /** La petición del código de cada reserva (pedir o confirmar). [work] nunca las cancela: son de cada alumna. */
    private val codeJobs = mutableMapOf<String, Job>()

    /** El reloj de «Reenviar» de cada reserva (`resendInMs` del SERVIDOR). */
    private val resendJobs = mutableMapOf<String, Job>()

    /**
     * Reserva → [refreshGen] en el momento en que el SERVIDOR le confirmó la llegada. Su ✓ resiste a las consultas de la
     * lista que salieron ANTES; la primera que salió después manda (si recepción la deshizo, el ✓ se va).
     */
    private val confirmadasAqui = mutableMapOf<String, Int>()

    /** La clase (y la época) de la lista pintada: si cambia, se borra todo lo del código. */
    private var claseActual: String? = null

    private var panelIdle: Job? = null
    private var noticeJob: Job? = null

    /** Turno de cada consulta: sólo la más reciente pinta; una respuesta vieja se descarta (Codex r2). */
    private var refreshGen = 0

    /** Cuándo tocó alguien por última vez (ms monótonos), para no cerrarle la pantalla encima. null = nadie. */
    private var lastTouchAt: Long? = null

    /** La ventana de la lista pintada: cuándo se PIDIÓ (nanos monótonos), su cierre tal cual y lo que le quedaba. */
    private class Ventana(val pedidaAt: Long, val closesAt: String, val closesInMs: Long)

    private var ventana: Ventana? = null

    /** Quién da por llegado el SERVIDOR en la última lista pintada: a ellos nunca se les quita la ✓. */
    private var llegadosSegunServidor: Set<String> = emptySet()

    /** Lo que le queda a la ventana ahora, contado desde que se pidió la lista. */
    private fun Ventana.restaMs(): Long = closesInMs - (mono() - pedidaAt) / 1_000_000

    private fun nowMs(): Long = mono() / 1_000_000

    /** Se enchufa una vez al arrancar la app. Idempotente. */
    fun attach() {
        kiosk.onCheckIn = { touched(); checkIn(it) }
        // 🔴 Salir es INMEDIATO y no depende de la red.
        //
        // Antes esto sólo pedía un refresco, y el refresco puede tardar o fallar
        // (sin red la lista no llega y se sale sin tocar la pantalla). El
        // botón "Cancelar" del teclado quedaba muerto y la persona atrapada tecleando —
        // el founder se topó con eso en la D3.
        //
        // Un botón de salida que depende de una llamada de red no es un botón de salida.
        // Primero se suelta la pantalla (y con ella los datos de quien estaba ahí) volviendo
        // a la lista que ya se tenía —no a «Bienvenida» con la clase abierta, D3 26-oct—, y
        // ya después se pide la lista al día.
        kiosk.onRestart = {
            touched()
            kiosk.backToList()
            refreshNow()
        }
        // Un «Listo» que se vence solo no es un toque: no detiene el reloj, sólo lo adelanta.
        kiosk.onTimedOut = { refreshNow() }

        // El código de llegada (hz:d46b99a0). Ya no hay «teclear tu teléfono» para llegar (`onStart` queda sin enchufar):
        // el teclado del teléfono sólo sirve para comprar un paquete.
        kiosk.onCodeDigit = { d -> touched(); codeDigit(d) }
        kiosk.onCodeDelete = { touched(); editOpenPanel { if (it.stage == Stage.Enter) it.copy(digits = it.digits.dropLast(1)) else it } }
        kiosk.onCodeResend = { touched(); resend() }
        kiosk.onCodeRetry = { touched(); retry() }
        kiosk.onCodeCancel = { touched(); closeOpenPanel() }
        kiosk.onNoticeOk = { touched(); noticeJob?.cancel(); clearNotice() }

        kiosk.onDigit = { d -> touched(); editDigits { it + d } }
        kiosk.onDelete = { touched(); editDigits { it.dropLast(1) } }
        kiosk.onSearch = { touched(); searchOrPay() }
        kiosk.onPickCountry = { touched() }
        kiosk.onCountry = { c -> touched(); pickCountry(c) }

        // Compra: el cliente elige un paquete de precio de CATÁLOGO y lo paga en SU
        // teléfono escaneando un QR. Sin PIN de empleado, por decisión del founder — un
        // kiosco que pide PIN en cada compra no es un kiosco. Lo que hace segura la
        // operación no es el PIN: es que el kiosco nunca elige cuánto cobrar ni a quién,
        // y que la tarjeta nunca toca este aparato.
        kiosk.onSeePacks = { touched(); showPacks() }
        kiosk.onPackToggled = { id -> touched(); togglePack(id) }
        kiosk.onBuy = { touched(); buy() }

        // Coach (contratos §1): su PIN en un solo paso. Online-only a propósito: sin red lo dice y no guarda nada.
        kiosk.onCoach = { touched(); openCoach() }
        kiosk.onCoachDigit = { d -> touched(); editCoachPin { if (it.length < COACH_PIN_MAX) it + d else it } }
        kiosk.onCoachDelete = { touched(); editCoachPin { it.dropLast(1) } }
        kiosk.onCoachRegister = { touched(); coachRegister() }
        kiosk.onCoachCancel = { touched(); closeCoach() }
        kiosk.onCoachDone = { touched(); doneCoach() }
        // «Imprimir recibo»: `touched` no alarga «Compra confirmada» (KioskState.keepAlive la deja en sus 20 s, r4 #40).
        kiosk.onPrintReceipt = { touched(); printReceipt() }

        scope.launch {
            kiosk.enabled.collect { on -> if (on) start() else stop() }
        }
    }

    private fun start() {
        if (ticker?.isActive == true) return
        ticker = scope.launch {
            while (isActive) {
                refresh()
                delay(POLL_MS)
            }
        }
    }

    private fun stop() {
        ticker?.cancel(); ticker = null
        work?.cancel(); work = null
        refreshJob?.cancel(); refreshJob = null
        expiry?.cancel(); expiry = null
        codeJobs.values.forEach { it.cancel() }; codeJobs.clear()
        resendJobs.values.forEach { it.cancel() }; resendJobs.clear()
        panelIdle?.cancel(); noticeJob?.cancel()
        coachPinIdle?.cancel(); coachSend?.cancel(); coachTick?.cancel(); printJob?.cancel()
    }


    private fun touched() {
        lastTouchAt = nowMs()
        kiosk.keepAlive()
    }

    /**
     * Volver a la lista AHORA porque alguien lo pidió — el botón "Cancelar" del teclado,
     * o "Empezar de nuevo" tras un problema.
     *
     * 🔴 Va con `force`. Los dos guardias de [refresh] existen para que el RELOJ no le
     * quite la pantalla a nadie, y ambos bloqueaban esto: el de inactividad porque
     * `touched()` corre justo antes, y el de propiedad porque la pantalla del teclado no
     * es del reloj. Resultado: el botón Cancelar no hacía nada y la persona quedaba
     * atrapada en el teclado. Lo pidió el founder tocándolo en la D3.
     *
     * Un guardia que también frena a quien pide salir no está protegiendo a nadie.
     */
    private fun refreshNow() {
        work?.cancel()
        refreshJob?.cancel()
        refreshJob = scope.launch { refresh(force = true) }
    }

    // MARK: - El reloj decide

    /**
     * @param force lo pidió una PERSONA (botón Cancelar / Empezar de nuevo), no el reloj.
     * Los dos guardias de abajo protegen contra el reloj; a quien pide salir hay que
     * dejarlo salir.
     */
    private suspend fun refresh(force: Boolean = false) {
        // 🔴 Nunca le quites la pantalla a alguien que está tocando. Es lo que
        // pidió el founder tal cual, y es lo que separa un kiosco usable de uno
        // que se cierra justo cuando ibas a picar tu nombre.
        // Con el reloj MONÓTONO: con la hora de pared, un reloj que retrocede congelaba la lista horas (0.e, r2 R1-2).
        if (!force && lastTouchAt?.let { nowMs() - it < INTERACTION_HOLD_MS } == true) return

        // 🔴 Y el reloj manda sobre la LISTA, no sobre alguien a media operación.
        //
        // El guardia de arriba sólo cuenta segundos desde el último toque, así que a los
        // 25 s borraba el teclado de "¿No apareces?" con la persona todavía enfrente
        // tecleando su teléfono — y de paso habría borrado un QR de pago a medio escanear.
        // `KioskState` ya lo decía en su propio código ("Identify no caduca sola: alguien
        // tecleando despacio no merece que se le borre el número"); este tick lo violaba.
        //
        // Sólo el reposo y la lista son del reloj. Todo lo demás es de quien está ahí, y
        // se cierra con su propio temporizador o con el botón de salir.
        //
        // Se vio en la D3, no en el compilador ni en las pruebas: aguantaba exactamente
        // 25 segundos y se iba.
        if (!force && !tickerOwnsScreen(kiosk.content.value)) return

        val turno = ++refreshGen
        val epoca = kiosk.epoch
        // Justo ANTES de pedirla: contar desde aquí hace que la demora de la red sólo pueda cerrar la lista antes, nunca
        // después (Codex 0.e r3 #1).
        var pedidaAt = mono()
        var respuesta = kioskCheckIn.roster()
        // D3 (30-nov): al abrir la app la sesión vencida tardó 8.6 s en renovarse y la primera lista se cortó a los 10 s; la
        // siguiente salía 15 s después y mientras tanto decía «Sin conexión» con el SERVIDOR contestando. Antes de la primera
        // respuesta, una falla se pide otra vez al instante: el aviso de falla sólo si falla también.
        if (respuesta.isFailure && kiosk.sinRed.value == null && turno == refreshGen && epoca == kiosk.epoch) {
            pedidaAt = mono()
            respuesta = kioskCheckIn.roster()
        }
        // Codex r4 #8: el reposo dice «Sin conexión…» si la última consulta falló (arranque sin red o lista caducada). Codex r8:
        // cualquier falla, no sólo la de red: con un 503 decía «El registro se abre antes de cada clase», como si no hubiera
        // clase. Ya pasaba antes del reintento con un 503 en la primera petición.
        if (turno == refreshGen && epoca == kiosk.epoch) kiosk.setSinRed(respuesta.isFailure)
        val roster = respuesta.getOrElse { return } // Sin lista: deja lo que ya estaba, no parpadea.

        pintar(roster, pedidaAt, turno, epoca)

        // 🔴 Disparador (Codex 0.e r1 #2): la cola general sólo se vacía cuando vuelve la red, y con WiFi sin datos nunca
        // «vuelve». Una respuesta buena de la lista acaba de probar que hay red, haya clase o no.
        // Asistencia verificada: los teléfonos tecleados sin red salen por el mismo mensajero.
        if (pendingDao.countPending(KioskPhone.ACTION, ReservationRepository.MAX_ATTEMPTS) > 0) retrier.drain(KioskPhone.ACTION)
        if (pendingDao.countPending(KioskTap.ACTION, ReservationRepository.MAX_ATTEMPTS) > 0) {
            retrier.drain(KioskTap.ACTION)
            // Lo que se pintó arriba con la cola puede haber salido rechazado en este envío; y lo que ya salió deja de estar
            // «por subir».
            val quitar = rechazadas()
            val sigue = pendingDao.pendingIds(KioskTap.ACTION, ReservationRepository.MAX_ATTEMPTS).toSet()
            val actual = kiosk.content.value as? KioskContent.Roster
            if (actual != null) {
                // Codex r5: lo que ya subió cuenta YA (sus lugares, una sola vez) y se pide la lista con los totales del SERVIDOR.
                val subieron = actual.porSubir - sigue - quitar
                val nueva = actual.copy(
                    people = actual.people.sinPalomita(quitar),
                    porSubir = actual.porSubir intersect sigue,
                    arrivedCount = actual.arrivedCount + actual.people.filter { it.reservationId in subieron }.sumOf { it.partySize },
                )
                if (nueva != actual) kiosk.show(nueva)
                if (subieron.isNotEmpty()) pedirListaYa()
            }
        }
    }

    /**
     * 🔴 Con red, un rechazo no pinta ✓ (Codex código r1 #1 y r2 #1). Quién debe perderla: tiene una llegada del kiosco en
     * CUARENTENA (el servidor la rechazó, o se agotó), ninguna otra todavía en camino, y el SERVIDOR no la da por llegada.
     * Se lee de la tabla, así cubre el rechazo de CUALQUIER envío: el del toque, el del refresco o el de fondo.
     */
    private suspend fun rechazadas(): Set<String> {
        val cuarentena = pendingDao.exhausted(ReservationRepository.MAX_ATTEMPTS)
            .filter { it.action == KioskTap.ACTION }
            .map { it.reservationId }
            .toSet()
        if (cuarentena.isEmpty()) return emptySet()
        return cuarentena - pendingDao.pendingIds(KioskTap.ACTION, ReservationRepository.MAX_ATTEMPTS).toSet() -
            llegadosSegunServidor - confirmadasAqui.keys
    }

    private fun List<KioskPerson>.sinPalomita(ids: Set<String>): List<KioskPerson> =
        map { if (it.reservationId in ids && it.checkedIn) it.copy(checkedIn = false) else it }

    private suspend fun pintar(roster: KioskRosterDto?, pedidaAt: Long, turno: Int, epoca: Int) {
        // Las llegadas que siguen en la cola vieja llevan su ✓ aunque el servidor todavía no las tenga.
        val enCola = if (roster == null) emptyList() else pendingDao.pendingIds(KioskTap.ACTION, ReservationRepository.MAX_ATTEMPTS)

        // 🔴 Los guardias de arriba se miraron ANTES de la red. Si mientras esperábamos alguien
        // tocó «¿No apareces?», la respuesta llega tarde y no puede taparle el teclado
        // (Codex r1, 26-oct). Cubre también al `force`: quien pidió salir ya está en la lista.
        if (!tickerOwnsScreen(kiosk.content.value) || turno != refreshGen || epoca != kiosk.epoch) return

        if (roster == null) {
            val actual = kiosk.content.value
            // Con alguien confirmando o leyendo su aviso la lista se queda: la caducidad espera a que termine y luego la
            // quita (Codex código r1 #3: una consulta que salió antes del toque y llegó ya cerrada borraba el ✓).
            if (actual is KioskContent.Roster && actual.enCamino()) return
            if (actual !is KioskContent.Welcome) kiosk.show(KioskContent.Welcome)
            return
        }

        // 🔴 Los paneles y el aviso son de las PERSONAS, no del ciclo de refresco: la lista nueva los conserva (sólo los de
        // reservas que siguen en ella). Otra clase, otra sesión, o una lista que ya había caducado ⇒ se borra todo.
        val clase = "$epoca|${roster.classSessionId ?: roster.startsAt}"
        val previo = (kiosk.content.value as? KioskContent.Roster)?.takeIf { clase == claseActual }
        if (previo == null) confirmadasAqui.clear()
        claseActual = clase
        llegadosSegunServidor = roster.people.filter { it.checkedIn }.map { it.reservationId }.toSet()
        val ids = roster.people.map { it.reservationId }.toSet()

        // El ✓ que el SERVIDOR nos confirmó resiste a una consulta que salió ANTES de la confirmación; la primera que salió
        // después manda, y su entrada se borra.
        confirmadasAqui.keys.retainAll(ids)
        val retenidas = confirmadasAqui.filterValues { g -> turno <= g }.keys
        confirmadasAqui.keys.removeAll { it !in retenidas }
        val faltan = roster.people.filter { it.reservationId in retenidas && !it.checkedIn }

        kiosk.showFromServer(
            KioskContent.Roster(
                classTitle = roster.classTitle,
                timeLabel = dates.formatTime(roster.startsAt),
                staffLabel = roster.staffFirstName?.let { "con $it" },
                // 🔴 ORDEN ALFABÉTICO, y es una decisión de seguridad, no de estética.
                //
                // El servidor devuelve las reservas en su propio orden, y confirmar una
                // llegada la MUEVE de sitio. En la D3 se vio: Ana tocó su nombre y saltó
                // al final de la lista. En un kiosco eso es peligroso — la siguiente
                // persona ya estaba estirando el dedo hacia donde SU nombre estaba hace
                // un segundo, y termina confirmando la llegada de alguien más.
                //
                // Alfabético es el único orden que no se mueve cuando alguien confirma, y
                // es como uno busca su propio nombre en una lista.
                people = sortRoster(
                    roster.people.map {
                        val p = it.copy(classSessionId = roster.classSessionId)
                        if (it.reservationId in enCola || it.reservationId in retenidas) p.copy(checkedIn = true) else p
                    },
                ),
                // Lugares, no nombres: el contador es del SERVIDOR (con los ✓ retenidos encima).
                arrivedCount = (roster.arrivedCount ?: roster.people.filter { it.checkedIn }.sumOf { it.partySize }) +
                    faltan.sumOf { it.partySize },
                expectedCount = roster.expectedCount ?: roster.people.sumOf { it.partySize },
                // «Tu clase cambió» se queda sus 5 s en el panel de quien lo recibió aunque su renglón ya no venga.
                panels = previo?.panels.orEmpty().filter { (k, p) -> k in ids || p.note == Note.ClassChanged },
                openPanelId = previo?.openPanelId?.takeIf { it in ids || previo.panels[it]?.note == Note.ClassChanged },
                classSessionId = roster.classSessionId,
                // Codex r4 #6: la ✓ de la cola vieja se rotula aparte y no entra al contador del SERVIDOR.
                porSubir = enCola.toSet().intersect(ids) - llegadosSegunServidor - retenidas,
            ),
        )
        caducarAlCerrar(Ventana(pedidaAt, roster.closesAt, roster.closesInMs))
    }

    /** Alguien confirmando, pidiendo su código o leyendo su aviso: la caducidad espera a que termine. */
    private fun KioskContent.Roster.enCamino(): Boolean =
        busyId != null || justConfirmedId != null ||
            panels.any { (id, p) -> (p.stage == Stage.Sending || p.stage == Stage.Confirming) && codeJobs[id]?.isActive == true }

    /**
     * La lista CADUCA sola al cerrar su ventana (Codex 0.e r1 #3, r2 R1-3, r3 #2). Con red, la siguiente lista la
     * reemplaza antes; sin red, esto es lo único que la quita. Si alguien sigue en camino, espera a que termine
     * (Codex r4 #2): quien tocó justo antes del cierre no se queda sin su respuesta.
     */
    private fun caducarAlCerrar(nueva: Ventana) {
        ventana = nueva
        expiry?.cancel()
        expiry = scope.launch {
            // ponytail: en Android `delay` no cuenta el sueño profundo; el kiosco tiene la pantalla prendida.
            delay(nueva.restaMs())
            kiosk.content.first { it !is KioskContent.Roster || !it.enCamino() }
            kiosk.expireRoster()
        }
    }

    // MARK: - Comprar: el teléfono

    /** Edita los dígitos sin perder el resto del estado de la pantalla. */
    private fun editDigits(transform: (String) -> String) {
        val current = kiosk.content.value as? KioskContent.Identify ?: return
        kiosk.show(
            current.copy(
                national = transform(current.national).take(nationalDigitsFor(current.country).last),
                notFound = false,
                failed = false,
                rejection = null,
            ),
        )
    }

    /**
     * Cambió la lada: el número se BORRA y se teclea otra vez.
     *
     * 🔴 Nunca se recorta en silencio (Codex r3, D3): quien tecleaba «30123456789» con México y luego elegía Alemania
     * mandaba «+49 3012345678» —un dígito menos, otro número— y sus clases podían caer en otra ficha.
     */
    private fun pickCountry(country: com.avoqado.pos.designsystem.components.Country) {
        val current = kiosk.content.value as? KioskContent.Identify ?: return
        kiosk.show(
            current.copy(
                country = country,
                national = "",
                notFound = false,
                failed = false,
                rejection = null,
            ),
        )
    }

    // MARK: - Comprar un paquete

    private fun showPacks() {
        // Founder (1-dic): en la demo salieron 9 pedidos en el mismo segundo: cada toque de más cancelaba y volvía a pedir.
        // Mientras carga, otro «Comprar paquete» no hace nada.
        if ((kiosk.content.value as? KioskContent.Offer)?.loading == true) return
        // Codex r5/r6 #5: la lista que «Cancelar» restaura no se lleva cifras (tampoco con una confirmación en vuelo).
        lista()?.let { r -> r.openPanelId?.let { kiosk.show(r.cerrarPanel(it)) } }
        work?.cancel()
        // Al primer toque se ve algo: «Cargando paquetes…» (antes la pantalla no cambiaba en 2-5 s).
        kiosk.show(KioskContent.Offer(customerName = "", packs = emptyList(), loading = true))
        work = scope.launch {
            val respuesta = kioskCheckIn.packs()
            // Ya se fue de la carga («Cancelar», o se venció): lo que llegue no tapa otra pantalla.
            if ((kiosk.content.value as? KioskContent.Offer)?.loading != true) return@launch
            respuesta.fold(
                onSuccess = { list ->
                    if (list.isEmpty()) {
                        // Sin paquetes configurados no se enseña una pantalla vacía: se
                        // dice qué pasa. Una pantalla muda en la entrada es un bug visible.
                        kiosk.show(
                            KioskContent.Trouble(
                                title = "Por ahora no hay paquetes",
                                message = "Pregunta en el mostrador por las opciones.",
                            ),
                        )
                    } else {
                        kiosk.show(KioskContent.Offer(customerName = "", packs = list.map { it.toKioskPack() }))
                    }
                },
                onFailure = { kiosk.show(KioskContent.Trouble("No pudimos cargar los paquetes. Pide ayuda en el mostrador.")) },
            )
        }
    }

    /** Marcar NO cobra: el mismo criterio que el upsell del mostrador. */
    private fun togglePack(id: String) {
        val current = kiosk.content.value as? KioskContent.Offer ?: return
        kiosk.show(current.copy(selectedId = if (current.selectedId == id) null else id))
    }

    /**
     * «Comprar»: antes del QR se pide el teléfono, para que las clases caigan a SU nombre.
     *
     * 🔴 D3 del pizarrón: la sesión de pago salía sin contacto, Stripe cobraba y el servidor no
     * podía entregar las clases — dinero cobrado, nada a cambio.
     */
    private fun buy() {
        val current = kiosk.content.value as? KioskContent.Offer ?: return
        val pack = current.selected ?: return
        work?.cancel()
        kiosk.show(KioskContent.Identify(country = Countries.pinned.first(), national = "", forPack = pack))
    }

    /** El teclado del teléfono sólo sirve para comprar ([KioskContent.Identify.forPack]): la llegada va con código. */
    private fun searchOrPay() {
        val current = kiosk.content.value as? KioskContent.Identify ?: return
        val pack = current.forPack ?: return
        if (!current.canSearch) return
        pay(pack, current.phone)
    }

    /**
     * Pide el enlace, enseña el QR y pregunta cada 3 s si ya se pagó.
     *
     * Sin red: crear el pago falla y se dice («Pide ayuda en el mostrador»); si la red se cae
     * con el QR a la vista, el QR se queda — la clienta paga con la red de SU teléfono y el
     * servidor entrega igual. Aquí no hay nada local que perder ni cola: el pago vive en Stripe y
     * la entrega en el servidor. «Regresar» y el vencimiento de 5 min cancelan [work].
     *
     * Manda el precio y la vigencia que se ENSEÑARON: si cambiaron, el SERVIDOR no cobra y se enseña el paquete al día.
     */
    private fun pay(pack: KioskPack, phone: String) {
        work?.cancel()
        // Se entra a la pantalla de pago SIN enlace todavía: pinta su espera en vez de
        // dejar el botón hundido sin que pase nada visible.
        kiosk.show(KioskContent.Paying(customerName = "", pack = pack, payUrl = null))

        work = scope.launch {
            val checkout = kioskCheckIn.packCheckout(pack.id, phone, pack.priceCents, pack.validityDays).getOrElse { e ->
                // Una cancelación («Regresar») también llega como falla: ésa no se pinta.
                if (!isActive) return@launch
                if (e is KioskCheckInApi.PackChanged) return@launch packChanged(pack.id)
                (kiosk.content.value as? KioskContent.Paying)?.let { kiosk.show(it.copy(failed = true)) }
                return@launch
            }
            val base = kiosk.content.value as? KioskContent.Paying ?: return@launch
            kiosk.show(base.copy(payUrl = checkout.url))

            // La compra confirmada llega con el `PAID` (contratos §2); un SERVIDOR viejo no la manda y se enseña lo de antes.
            var compra: KioskPurchase? = null
            val outcome = waitForPackOutcome({
                kioskCheckIn.packCheckoutStatus(checkout.sessionId).map { s -> compra = s.purchase ?: compra; s.status }
            })
            if (kiosk.content.value !is KioskContent.Paying) return@launch
            when (outcome) {
                PackStatus.PAID -> {
                    // Codex contacto r2 #3: el teléfono del papel es el que la persona TECLEÓ aquí, no el de la ficha
                    // (que recepción pudo cambiar con el QR abierto). El SERVIDOR ya no lo manda.
                    val confirmada = compra?.copy(phone = phone)
                    // Correcciones r5 #17: [Imprimir recibo] por el modelo del aparato, sin preguntarle al servicio de la
                    // impresora; si al imprimir no responde o falla, «No se pudo imprimir. Tu recibo está en tu celular».
                    val conPapel = confirmada != null && conIntegrada()
                    kiosk.show(
                        KioskContent.Purchased(
                            pack = pack,
                            purchase = confirmada,
                            vigencia = confirmada?.let { vigenciaDeLaCompra(it) } ?: vigenciaTexto(pack.validityDays),
                            canPrint = conPapel,
                        ),
                    )
                }
                else -> kiosk.show(
                    KioskContent.Trouble(
                        title = "El pago venció",
                        message = "Vuelve a intentarlo o pide ayuda en el mostrador.",
                    ),
                )
            }
        }
    }

    /** «El paquete cambió»: el catálogo al día, con el mismo elegido si sigue, antes de cobrar. */
    private suspend fun packChanged(selectedId: String) {
        val list = kioskCheckIn.packs().getOrNull().orEmpty().map { it.toKioskPack() }
        if (kiosk.content.value !is KioskContent.Paying) return
        if (list.isEmpty()) return kiosk.show(KioskContent.Trouble("No pudimos cargar los paquetes. Pide ayuda en el mostrador."))
        kiosk.show(
            KioskContent.Offer(
                customerName = "",
                packs = list,
                selectedId = selectedId.takeIf { id -> list.any { it.id == id } },
                changed = true,
            ),
        )
    }

    private fun KioskCheckInApi.Pack.toKioskPack() = KioskPack(id, name, priceCents, detail, validityDays)

    /** «+525512345678» → «55 1234 5678»; si no son 10 dígitos de México, tal cual. */
    private fun telefonoParaElPapel(tel: String): String {
        val d = com.avoqado.pos.core.util.digitosNacionales(tel)
        return if (d.length == 10) "${d.substring(0, 2)} ${d.substring(2, 6)} ${d.substring(6)}" else tel
    }

    private fun vigenciaDeLaCompra(c: KioskPurchase): String =
        c.expiresAt?.let { "Vigencia: hasta el ${enSuZona(it, c.timeZone, VenueDateTimeFormatter.DATE_PATTERN, dates::formatDate)}" }
            ?: "Sin vencimiento"

    /** Codex código r1 #14: en la zona de la sucursal que cobró si la compra la trae; si no, la del negocio de la sesión. */
    private fun enSuZona(iso: String, zona: String?, patron: String, sinZona: (String) -> String): String {
        val instante = VenueDateTimeFormatter.parseIso(iso)
        if (zona == null || instante == null) return sinZona(iso)
        return com.avoqado.pos.core.util.VenueTimeZone.at(instante, zona)
            .format(java.time.format.DateTimeFormatter.ofPattern(patron, VenueDateTimeFormatter.SPANISH_MX))
    }

    // MARK: - El recibo de la compra (diseño r3/r4 · D4)

    private var printJob: Job? = null

    /**
     * [Imprimir recibo]: a la INTEGRADA, por su fila, sin nombre ni correo (r3 #16, r4 #31). Justo antes del primer byte se
     * revisa que siga a la vista ESTA compra (su folio); si la pantalla ya cambió, no sale nada. «Se mandó a imprimir», nunca
     * «Recibo impreso» (r3 #24). No alarga los 20 s de la pantalla (r4 #40): el aviso cambia sin tocar su reloj.
     *
     * Después de que la alumna deja la pantalla no se sigue nada de su compra: lo que pase con el papel ya no se enseña.
     */
    private fun printReceipt() {
        val c = kiosk.content.value as? KioskContent.Purchased ?: return
        val compra = c.purchase ?: return
        if (!c.canPrint || c.printing == KioskPrint.Sending) return
        kiosk.replaceQuietly(c.copy(printing = KioskPrint.Sending))
        val recibo = ReciboDeCompraDelKiosco(
            negocio = compra.venueName,
            paquete = compra.packName,
            renglones = compra.items.map(::renglonDeLaCompra) + listOfNotNull(resumenDeClases(compra)),
            total = totalConMoneda(compra.amountPaidCents, compra.currency),
            folio = compra.ref,
            fecha = compra.purchasedAt?.let { enSuZona(it, compra.timeZone, VenueDateTimeFormatter.DATETIME_PATTERN, dates::formatDateTime) }
                ?: dates.formatDateTime(System.currentTimeMillis()),
            vigencia = c.vigencia,
            telefono = compra.phone?.takeIf { it.isNotBlank() }?.let(::telefonoParaElPapel),
            correo = compra.email?.takeIf { it.isNotBlank() },
        )
        printJob = scope.launch {
            val salida = printer.printKioskPurchaseReceipt(recibo) { aLaVista(compra.ref) != null }
            val ahora = aLaVista(compra.ref) ?: return@launch
            kiosk.replaceQuietly(
                ahora.copy(printing = if (salida is PrinterService.PrintOutcome.Printed) KioskPrint.Sent else KioskPrint.Failed),
            )
        }
    }

    /** «Compra confirmada» de ESA compra, si es lo que se ve. */
    private fun aLaVista(ref: String): KioskContent.Purchased? =
        (kiosk.content.value as? KioskContent.Purchased)?.takeIf { it.purchase?.ref == ref }

    // MARK: - Coach (contratos §1, diseño r4: un solo paso)

    /** El PIN a medio escribir se borra a los 10 s; el envío; la cuenta regresiva de la espera. */
    private var coachPinIdle: Job? = null
    private var coachSend: Job? = null
    private var coachTick: Job? = null

    /** PIN malos seguidos en ESTE aparato; al 3.º, 30 s de espera (aparte del tope del SERVIDOR). */
    private var pinMalos = 0

    /** El `actionId` del toque cuya respuesta espera el panel (Codex código r7 #39). */
    private var toqueEsperado: String? = null

    /** Hasta cuándo (ms monótonos) no se acepta otro PIN, y si la espera la puso el SERVIDOR (429). Sobrevive a cerrar el panel. */
    private var esperaHasta: Long? = null
    private var esperaDelServidor = false

    private fun coach(): KioskContent.Coach? = kiosk.content.value as? KioskContent.Coach

    private fun openCoach() {
        // Como «Comprar paquete»: el panel del código que estaba abierto se cierra con su regla (lo que se restaura no lleva cifras).
        lista()?.let { r -> r.openPanelId?.let { kiosk.show(r.cerrarPanel(it)) } }
        coachPinIdle?.cancel()
        kiosk.show(KioskContent.Coach(aviso = esperaVigente()))
    }

    /** «Cancelar»: vuelve a la lista y el PIN se va con el panel. Mientras se manda no hay salida: la respuesta tiene que verse. */
    private fun closeCoach() {
        if (coach()?.sending != false) return
        coachPinIdle?.cancel()
        kiosk.backToList()
        refreshNow()
    }

    /**
     * Founder (1-dic): «Listo» del aviso de éxito regresa a la lista sin esperar los 6 s. Sólo trae la lista al día: no cancela
     * nada pendiente (el código de una alumna en camino, una compra, la espera del PIN).
     */
    private fun doneCoach() {
        if (coach()?.aviso !is CoachAviso.Hecho) return
        kiosk.backToList()
        pedirListaYa()
    }

    private fun editCoachPin(f: (String) -> String) {
        val c = coach() ?: return
        if (c.sending || c.aviso is CoachAviso.Hecho || c.aviso is CoachAviso.Espera) return
        kiosk.show(c.copy(pin = f(c.pin), aviso = null))
        // 10 s sin tocar ⇒ el PIN a medio escribir se borra, sin alargar el panel (no es un toque).
        coachPinIdle?.cancel()
        coachPinIdle = scope.launch {
            delay(COACH_PIN_IDLE_MS)
            coach()?.takeIf { it.pin.isNotEmpty() && !it.sending }?.let { kiosk.replaceQuietly(it.copy(pin = "")) }
        }
    }

    /**
     * [Registrar]: el PIN sale del estado ANTES de tocar la red (no queda uno escrito para que otra persona lo mande) y viaja
     * con un `actionId` nuevo. Si se pierde la respuesta ([perdida]), UN reintento con el mismo cuerpo: el SERVIDOR contesta lo
     * de la primera vez sin escribir otra.
     *
     * Correcciones r4 (dirección nueva): la D3 no guarda llaves entre toques. Que volver a poner el PIN tras «No supimos» no
     * invierta la checada lo cuida el SERVIDOR: una checada repetida de esa persona en 5 min contesta lo que ya quedó.
     */
    private fun coachRegister() {
        val c = coach() ?: return
        if (!c.canRegister) return
        val pin = c.pin
        val actionId = UUID.randomUUID().toString()
        val sello = kioskCheckIn.sesion()
        coachPinIdle?.cancel()
        // Codex código r7 #39: el panel espera ESTE toque. Una respuesta de un toque anterior (otra coach, antes de un cambio de
        // sucursal) ya no se enseña aquí.
        toqueEsperado = actionId
        kiosk.show(c.copy(pin = "", sending = true, aviso = null))
        coachSend = scope.launch {
            val primera = kioskCheckIn.coachClock(pin, actionId, sello)
            // Correcciones r5 #35: el reintento sale sólo con la MISMA sesión y sucursal del toque. Si cambiaron, no se reintenta
            // («No supimos si quedó…»): saldría con la sesión de otra persona, o a otra sucursal. Y si cambian entre esta
            // comprobación y el envío (r6 #35), la petición lleva la generación del toque y `AuthInterceptor` no la deja salir.
            val mismaSesion = kioskCheckIn.sesion() == sello
            val res = if (perdida(primera.exceptionOrNull()) && mismaSesion) kioskCheckIn.coachClock(pin, actionId, sello) else primera
            // Se apagó el kiosco o cambió la sesión mientras tanto, o el panel ya espera el toque de otra persona: ya no hay a
            // quién decírselo.
            if (toqueEsperado != actionId || coach()?.sending != true) return@launch
            toqueEsperado = null
            res.fold(
                onSuccess = { r ->
                    pinMalos = 0
                    kiosk.show(KioskContent.Coach(aviso = CoachAviso.Hecho(r.result, r.firstName, horaDelCoach(r.at))))
                },
                onFailure = { e -> coachFailed(e, primera.exceptionOrNull()) },
            )
        }
    }

    /**
     * La respuesta se perdió: sin respuesta (red, tiempo agotado) o un 502/503/504 de en medio (Codex código r4 #30). La checada
     * pudo quedar; nunca es un «no» del SERVIDOR.
     */
    private fun perdida(e: Throwable?): Boolean = e is IOException || (e is KioskCheckInApi.Rejected && e.status in 502..504)

    private fun coachFailed(e: Throwable, primera: Throwable?) {
        val aviso = when (e) {
            is KioskCheckInApi.WrongPin -> {
                if (++pinMalos >= COACH_PIN_TRIES) {
                    pinMalos = 0
                    return waitCoach(COACH_LOCAL_WAIT_S, delServidor = false)
                }
                CoachAviso.PinIncorrecto
            }
            is KioskCheckInApi.TooManyPins -> return waitCoach(e.retryAfterSeconds, delServidor = true)
            is KioskCheckInApi.PhotoRequired -> CoachAviso.Rechazo(e.message ?: COACH_MOSTRADOR)
            // Las dos veces se quedó en el aparato: al SERVIDOR no llegó nada. Si una pudo llegar, no se afirma ni lo uno ni lo otro.
            is IOException -> if (nuncaSalio(e) && primera != null && nuncaSalio(primera)) CoachAviso.SinConexion else CoachAviso.NoSupimos
            // Un 502/503/504 no es un «no» del SERVIDOR (Codex código r4 #30): la checada pudo quedar.
            is KioskCheckInApi.Rejected -> if (perdida(e)) {
                CoachAviso.NoSupimos
            } else {
                CoachAviso.Rechazo(e.message?.takeUnless { it.startsWith("HTTP ") } ?: COACH_MOSTRADOR)
            }
            else -> CoachAviso.Rechazo(COACH_MOSTRADOR)
        }
        kiosk.show(KioskContent.Coach(aviso = aviso))
    }

    /** La espera (3 PIN malos aquí, o 429 del SERVIDOR) con su cuenta regresiva. Los segundos que pasan no son toques. */
    private fun waitCoach(segundos: Int, delServidor: Boolean) {
        val s = segundos.coerceAtLeast(1)
        esperaHasta = nowMs() + s * 1_000L
        esperaDelServidor = delServidor
        kiosk.show(KioskContent.Coach(aviso = CoachAviso.Espera(s, delServidor)))
        coachTick?.cancel()
        coachTick = scope.launch {
            while (true) {
                delay(1_000)
                val aviso = esperaVigente()
                coach()?.takeIf { it.aviso is CoachAviso.Espera }?.let { kiosk.replaceQuietly(it.copy(aviso = aviso)) }
                if (aviso == null) {
                    esperaHasta = null
                    return@launch
                }
            }
        }
    }

    private fun esperaVigente(): CoachAviso.Espera? {
        val resta = esperaHasta?.let { ((it - nowMs() + 999) / 1_000).toInt() } ?: return null
        return if (resta > 0) CoachAviso.Espera(resta, esperaDelServidor) else null
    }

    /**
     * «11:44 p. m.», en hora del NEGOCIO y como se dice en México. D3 (30-nov): «11:44» a las 23:44 no decía si era de día
     * o de noche. Armada a mano y no con el patrón «a»: el texto de «a» cambia entre el JDK y el Android del aparato.
     */
    private fun horaDelCoach(at: String?): String? = runCatching {
        dates.toZonedDateTime(at)?.let { "${(it.hour + 11) % 12 + 1}:${it.minute.toString().padStart(2, '0')} ${if (it.hour < 12) "a. m." else "p. m."}" }
    }.getOrNull()

    // MARK: - Llegar con código (hz:d46b99a0)

    /**
     * Tocó su nombre: se abre SU panel y se pide su código en SU petición. Se queda en la lista: la de atrás toca el
     * suyo de inmediato, sin cancelar a nadie. Un renglón con ✓ sí responde: «Ya habías registrado tu llegada» (D4).
     *
     * 🔴 Sin red no se guarda nada: sin código no hay llegada. El panel lo dice en gris y ofrece «Reintentar».
     */
    private fun checkIn(person: KioskPerson) {
        val current = lista() ?: return
        val v = ventana ?: return
        // Ya cerró la ventana (reloj monótono desde que se PIDIÓ la lista): no se pide nada y la lista caduca, salvo que
        // alguien siga en camino (lo hace la caducidad cuando termine).
        if (v.restaMs() <= 0) {
            if (!current.enCamino()) kiosk.expireRoster()
            return
        }
        val id = person.reservationId
        // Codex r5 #3: la clase es la del renglón PINTADO. Si la lista en memoria ya es de otra clase, no se pide nada: se trae
        // la lista al día y se vuelve a tocar.
        if (person.classSessionId != current.classSessionId) return pedirListaYa()
        if (person.checkedIn) return showNotice(KioskNotice.AlreadyArrived)
        // Codex r6 #2: tocar otro nombre cierra el panel que estaba a la vista con la regla de siempre (sin captura).
        val base = current.openPanelId?.takeIf { it != id }?.let { current.cerrarPanel(it) } ?: current
        val paneles = base.panels
        val previo = paneles[id]
        clearNotice()
        if (previo != null && previo.stage != Stage.Mostrador) {
            // Su panel sigue vivo (pidiendo, tecleando o confirmando): sólo se vuelve a ver.
            kiosk.show(base.copy(openPanelId = id))
        } else {
            val panel = KioskCodePanel(
                reservationId = id,
                firstName = primerNombre(person.displayName),
                stage = Stage.Sending,
                classSessionId = person.classSessionId,
            )
            kiosk.show(base.copy(panels = paneles + (id to panel), openPanelId = id))
            requestCode(id, person.classSessionId)
        }
        idleTimer(id)
    }

    /** Pide (o reenvía) el código de [id]. El mismo código; los intentos los dice el SERVIDOR. */
    private fun requestCode(id: String, clase: String?) = launchCode(id) {
        val res = kioskCheckIn.requestCode(id, clase)
        currentCoroutineContext().ensureActive()
        res.fold(
            onSuccess = { r ->
                when (r) {
                    is KioskCheckInApi.CodeRequest.Sent -> {
                        // Reusado (Codex r4 #9): el SERVIDOR no mandó nada nuevo y no afirma ningún canal. No se dice «Te
                        // mandamos»: «Si ya te llegó, úsalo» y cuándo puede pedir otro.
                        val esperaMs = if (r.reused) r.retryInSeconds?.let { it * 1_000L } ?: r.resendInMs else r.resendInMs
                        editPanel(id) { p ->
                            p.copy(
                                stage = Stage.Enter,
                                digits = "",
                                attemptId = null,
                                note = null,
                                phoneHint = r.phoneHint,
                                viaWhatsapp = r.whatsapp,
                                viaEmail = r.email,
                                attemptsLeft = r.attemptsLeft,
                                canResend = esperaMs <= 0,
                                reusedRetryInSeconds = if (r.reused) ((esperaMs + 999) / 1_000).toInt().coerceAtLeast(0) else null,
                            )
                        }
                        resendTimer(id, esperaMs)
                    }
                    // Tope de entregas: el código que ya le llegó sigue valiendo, así que se queda tecleando, sin «Reenviar» y
                    // con los intentos que ya tenía (D3, 29-nov). Sin contacto, contacto cambiado o sin salir: al mostrador.
                    is KioskCheckInApi.CodeRequest.NotSent -> when (r.reason) {
                        // Si ya lo cerró (canceló con la petición en vuelo), no se guarda un teclado que nadie revisó (Codex r8 #1).
                        "SIN_ENTREGAS" -> if (lista()?.openPanelId != id) dropPanel(id) else editPanel(id) {
                            it.copy(stage = Stage.Enter, digits = "", attemptId = null, note = null, canResend = false,
                                reusedRetryInSeconds = null, sinEntregas = true)
                        }
                        "SIN_INTENTOS" -> mostrador(id, Note.NoAttempts)
                        else -> mostrador(id, Note.CannotSend)
                    }
                    KioskCheckInApi.CodeRequest.AlreadyCheckedIn -> arrived(id, already = true)
                }
            },
            onFailure = { e -> if (e is KioskCheckInApi.ClassChanged) classChanged(id) else failed(id, e, Note.OfflineSend) },
        )
    }

    /** Un dígito; al 2.º el panel confirma solo, con un `attemptId` nuevo. */
    private fun codeDigit(d: String) {
        val r = lista() ?: return
        val id = r.openPanelId ?: return
        val p = r.panels[id] ?: return
        if (p.stage != Stage.Enter || p.digits.length >= 2) return
        idleTimer(id)
        val digits = p.digits + d
        if (digits.length < 2) return editPanel(id) { it.copy(digits = digits) }
        val attemptId = UUID.randomUUID().toString()
        editPanel(id) { it.copy(digits = digits, attemptId = attemptId, stage = Stage.Confirming, note = null) }
        confirm(id, digits, attemptId, p.classSessionId)
    }

    /** Confirma [code]. Se pinta según el estado VIGENTE que contesta el SERVIDOR, no según el desenlace guardado. */
    private fun confirm(id: String, code: String, attemptId: String, clase: String?) = launchCode(id) {
        val res = kioskCheckIn.confirmCode(id, code, attemptId, clase)
        currentCoroutineContext().ensureActive()
        res.fold(
            onSuccess = { c ->
                if (c.checkedInNow) {
                    arrived(id, already = c.alreadyCheckedIn, spot = c.spotLabel)
                } else {
                    // Recepción deshizo la llegada después: sin ✓, a teclear otra vez.
                    editPanel(id) { it.copy(stage = Stage.Enter, digits = "", attemptId = null, attemptsLeft = c.attemptsLeft, note = null) }
                }
            },
            onFailure = { e ->
                when {
                    e is KioskCheckInApi.WrongCode && e.checkedInNow -> arrived(id, already = true)
                    e is KioskCheckInApi.WrongCode && e.attemptsLeft <= 0 -> mostrador(id, Note.NoAttempts)
                    e is KioskCheckInApi.WrongCode -> editPanel(id) {
                        it.copy(stage = Stage.Enter, digits = "", attemptId = null, attemptsLeft = e.attemptsLeft, note = Note.Wrong)
                    }
                    e is KioskCheckInApi.CodeLocked -> mostrador(id, Note.NoAttempts)
                    e is KioskCheckInApi.ContactChanged -> mostrador(id, Note.CannotSend)
                    e is KioskCheckInApi.ClassChanged -> classChanged(id)
                    // Sin red se conservan los dígitos y el attemptId mientras el panel siga abierto: «Reintentar» repite la
                    // MISMA petición. Si ya se cerró, no queda nada que reintentar (Codex r6 #2).
                    else -> failed(id, e, Note.OfflineConfirm)
                }
            },
        )
    }

    /** «Reenviar»: sólo con el código ya a la vista y su espera cumplida. */
    private fun resend() {
        val id = lista()?.openPanelId ?: return
        val p = lista()?.panels?.get(id) ?: return
        if (p.stage != Stage.Enter || !p.canResend) return
        idleTimer(id)
        editPanel(id) { it.copy(stage = Stage.Sending, canResend = false, note = null) }
        requestCode(id, p.classSessionId)
    }

    /** «Reintentar» sin red: la misma petición (al confirmar, el mismo código y el mismo `attemptId`). */
    private fun retry() {
        val id = lista()?.openPanelId ?: return
        val p = lista()?.panels?.get(id) ?: return
        if (p.stage != Stage.Mostrador) return
        idleTimer(id)
        when (p.note) {
            Note.OfflineSend -> {
                editPanel(id) { it.copy(stage = Stage.Sending, note = null) }
                requestCode(id, p.classSessionId)
            }
            Note.OfflineConfirm -> {
                val attemptId = p.attemptId ?: return
                editPanel(id) { it.copy(stage = Stage.Confirming, note = null) }
                confirm(id, p.digits, attemptId, p.classSessionId)
            }
            else -> Unit
        }
    }

    /** Sin red ⇒ [offline] en gris; el SERVIDOR ya la da por llegada ⇒ ✓; cualquier otro rechazo ⇒ mostrador y a la lista. */
    private suspend fun failed(id: String, e: Throwable, offline: Note) = when {
        e is IOException -> mostrador(id, offline)
        e is KioskCheckInApi.Rejected && e.checkedInNow == true -> arrived(id, already = true)
        else -> rejected(id)
    }

    /** 409, 429, 422 o lo que sea: «No pudimos registrar tu llegada…» y, a los 5 s (o con «Cancelar»), la lista. */
    private suspend fun rejected(id: String) {
        mostrador(id, Note.Rejected)
        delay(KioskState.NOTICE_MS)
        if (guardada()?.panels?.get(id)?.note == Note.Rejected) dropPanel(id)
    }

    /**
     * Codex r4 #3 / r5: la reserva ya no está en la clase que se ve. «Tu clase cambió. Vuelve a tocar tu nombre.» va en SU
     * panel (nunca en el aviso general, que puede ser el «¡Listo!» de otra), se pide la lista al día y a los 5 s se quita.
     */
    private suspend fun classChanged(id: String) {
        mostrador(id, Note.ClassChanged)
        pedirListaYa()
        delay(KioskState.NOTICE_MS)
        if (guardada()?.panels?.get(id)?.note == Note.ClassChanged) dropPanel(id)
    }

    /**
     * La lista al día YA, sin cancelar una compra ni otra consulta (sólo pinta la más reciente, y sólo si la lista es del
     * reloj).
     */
    private fun pedirListaYa() {
        refreshJob = scope.launch { refresh(force = true) }
    }

    private fun mostrador(id: String, note: Note) = editPanel(id) { it.copy(stage = Stage.Mostrador, note = note) }

    /**
     * El SERVIDOR dice que [id] llegó: ✓, su panel se cierra y, si nadie más tiene un panel abierto, el aviso. Sólo
     * suma lugares si la llegada es de ESTA confirmación.
     */
    private fun arrived(id: String, already: Boolean, spot: String? = null) {
        val r = guardada() ?: return
        val person = r.people.firstOrNull { it.reservationId == id } ?: return
        confirmadasAqui[id] = refreshGen
        // Codex r5: sus lugares cuentan si la lista todavía no los contaba (sin ✓, o ✓ «por subir»), también con
        // ALREADY_CHECKED_IN (recepción la registró después del último refresco). Una vez: después ya tiene ✓ y no está
        // «por subir». Los totales del SERVIDOR llegan con la lista que se pide aquí.
        val suma = !person.checkedIn || id in r.porSubir
        editRoster {
            r.copy(
                people = r.people.map { if (it.reservationId == id) it.copy(checkedIn = true) else it },
                arrivedCount = if (suma) r.arrivedCount + person.partySize else r.arrivedCount,
                porSubir = r.porSubir - id,
                panels = r.panels - id,
                openPanelId = r.openPanelId.takeIf { it != id },
            )
        }
        pedirListaYa()
        // Otra alumna tiene su panel abierto: no se le tapa; Ana ya tiene su ✓.
        if (r.openPanelId != null && r.openPanelId != id) return
        showNotice(
            if (already) KioskNotice.AlreadyArrived
            else KioskNotice.Arrived(primerNombre(person.displayName), spot ?: person.spotLabel),
        )
    }

    private fun showNotice(n: KioskNotice) {
        kiosk.setNotice(n)
        noticeJob?.cancel()
        noticeJob = scope.launch {
            delay(KioskState.NOTICE_MS)
            clearNotice()
        }
    }

    private fun clearNotice() {
        noticeJob?.cancel()
        kiosk.setNotice(null)
    }

    /** «Cancelar» (y los 60 s): cierra el panel visible con [cerrarPanel]; su petición en vuelo sigue. */
    private fun closeOpenPanel() {
        val r = lista() ?: return
        val id = r.openPanelId ?: return
        panelIdle?.cancel()
        kiosk.show(r.cerrarPanel(id))
    }

    /**
     * La ÚNICA regla para cerrar un panel (Codex r6 #2: «Cancelar», tocar otro nombre, «Comprar paquete» y los 60 s). La
     * captura (cifras y `attemptId`) se borra SIEMPRE; una respuesta que llegue después no la restaura. Un panel sin nada
     * en vuelo (con aviso o «Reintentar») se suelta entero: «Reintentar» sólo existe con el panel abierto. Con una petición
     * en vuelo se queda, sin captura, para recibir su respuesta.
     */
    private fun KioskContent.Roster.cerrarPanel(id: String): KioskContent.Roster {
        val p = panels[id]
        val nuevos = when {
            p == null -> panels
            // El del tope de entregas tampoco se guarda (Codex r7 #1): al volver a tocar el nombre se le pregunta otra vez al
            // SERVIDOR, que revisa contacto e intentos de ESE momento.
            p.stage == Stage.Mostrador || (p.sinEntregas && p.stage == Stage.Enter) -> panels - id
            else -> panels + (id to p.copy(digits = "", attemptId = null))
        }
        return copy(panels = nuevos, openPanelId = openPanelId.takeIf { it != id })
    }

    private fun dropPanel(id: String) = editRoster { r -> r.copy(panels = r.panels - id, openPanelId = r.openPanelId.takeIf { it != id }) }

    /** 60 s sin tocar el panel visible ⇒ se cierra. */
    private fun idleTimer(id: String) {
        panelIdle?.cancel()
        panelIdle = scope.launch {
            delay(KioskState.PANEL_IDLE_MS)
            if (lista()?.openPanelId == id) closeOpenPanel()
        }
    }

    private fun resendTimer(id: String, inMs: Long) {
        resendJobs.remove(id)?.cancel()
        if (inMs <= 0) return
        resendJobs[id] = scope.launch {
            delay(inMs)
            editPanel(id) { it.copy(canResend = true) }
        }
    }

    /**
     * Una petición por reserva; ninguna otra alumna la cancela. Sólo se lanza con su panel en reposo, así que la anterior
     * de ESTA reserva ya contestó: lo único que puede seguir vivo es su reloj de rechazo, que no debe cerrar la nueva.
     */
    private fun launchCode(id: String, block: suspend () -> Unit) {
        codeJobs[id]?.cancel()
        val job = scope.launch { block() }
        codeJobs[id] = job
        job.invokeOnCompletion { if (codeJobs[id] === job) codeJobs.remove(id) }
    }

    private fun lista(): KioskContent.Roster? = kiosk.content.value as? KioskContent.Roster

    /** La lista a la vista o, con otra pantalla encima, la que «Cancelar» va a restaurar. */
    private fun guardada(): KioskContent.Roster? = lista() ?: kiosk.lastRoster

    /** Las respuestas del código nunca se tiran: si la lista no está a la vista, se guardan en la que se restaura. */
    private fun editRoster(f: (KioskContent.Roster) -> KioskContent.Roster) {
        val visible = lista()
        val r = visible ?: kiosk.lastRoster ?: return
        val nuevo = f(r)
        if (nuevo == r) return
        if (visible != null) kiosk.show(nuevo) else kiosk.updateHiddenRoster(nuevo)
    }

    /** Sólo el panel de [id], si sigue a la vista: una respuesta tardía nunca toca el de otra. */
    private fun editPanel(id: String, f: (KioskCodePanel) -> KioskCodePanel) = editRoster { r ->
        r.panels[id]?.let { r.copy(panels = r.panels + (id to f(it))) } ?: r
    }

    private fun editOpenPanel(f: (KioskCodePanel) -> KioskCodePanel) {
        val id = lista()?.openPanelId ?: return
        idleTimer(id)
        editPanel(id, f)
    }

    private companion object {
        /** Cada cuánto se pregunta "¿qué clase toca?". */
        const val POLL_MS = 15_000L

        /** Coach: el PIN a medio escribir se borra tras esto sin tocar el teclado. */
        const val COACH_PIN_IDLE_MS = 10_000L

        /** Coach: PIN malos seguidos antes de la espera local, y cuánto dura. */
        const val COACH_PIN_TRIES = 3
        const val COACH_LOCAL_WAIT_S = 30

        const val COACH_MOSTRADOR = "No pudimos registrarlo. Hazlo en el mostrador."

        /** Cuánto se respeta a quien acaba de tocar antes de volver a mandar el reloj. */
        const val INTERACTION_HOLD_MS = 25_000L
    }
}

/**
 * ¿El aparato es de los que traen impresora integrada? Por su fabricante y modelo, sin preguntarle al servicio de la
 * impresora (correcciones r5 #17). Medido: la Sunmi D3 contesta `Build.MODEL` «D3».
 * ponytail: sólo los modelos medidos; otro con cabezal se agrega al medirlo (sin él, la compra no ofrece papel).
 */
internal fun traeImpresoraIntegrada(fabricante: String?, modelo: String?): Boolean =
    fabricante.equals("SUNMI", ignoreCase = true) && modelo?.trim()?.uppercase() in MODELOS_CON_INTEGRADA

private val MODELOS_CON_INTEGRADA = setOf("D3")

/**
 * La petición seguro NO llegó al SERVIDOR: sin red, sin DNS o nadie escuchando. Un tiempo agotado o un corte a media
 * respuesta sí pudo llegar, y ahí no se afirma nada.
 */
internal fun nuncaSalio(e: Throwable): Boolean =
    e is java.net.UnknownHostException || e is java.net.ConnectException || e is java.net.NoRouteToHostException

/**
 * Pregunta por el pago cada [intervalMs] hasta que el servidor diga `PAID` o `EXPIRED`.
 *
 * `OPEN` y las fallas de red siguen preguntando: con la red caída el QR sigue sirviendo (la
 * clienta paga con SU teléfono). Lo termina la cancelación de quien lo llamó («Regresar» o el
 * vencimiento del QR), nunca un tope propio.
 */
internal suspend fun waitForPackOutcome(
    poll: suspend () -> Result<PackStatus>,
    intervalMs: Long = 3_000L,
): PackStatus {
    while (true) {
        val status = poll().getOrNull()
        if (status == PackStatus.PAID || status == PackStatus.EXPIRED) return status
        delay(intervalMs)
    }
}
