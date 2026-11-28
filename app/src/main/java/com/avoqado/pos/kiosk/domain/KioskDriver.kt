package com.avoqado.pos.kiosk.domain

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.designsystem.components.Countries
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.kiosk.data.KioskPhone
import com.avoqado.pos.kiosk.data.KioskQr
import com.avoqado.pos.kiosk.data.KioskRosterDto
import com.avoqado.pos.kiosk.data.KioskTap
import com.avoqado.pos.kiosk.data.PackStatus
import com.avoqado.pos.reservations.data.PendingReservationActionDao
import com.avoqado.pos.reservations.data.PendingReservationActionEntity
import com.avoqado.pos.reservations.data.ReservationActionsRetrier
import com.avoqado.pos.reservations.data.ReservationRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import java.time.Instant
import java.util.UUID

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
 * **Sin red funciona igual, con ✓** (founder, 27-oct):
 * - la llegada se GUARDA en el aparato antes de cualquier red, con el cierre que
 *   vio la persona y lo que faltaba para él (`msBeforeClose`, contado con el reloj
 *   MONÓTONO desde justo antes de pedir la lista: la demora de la red sólo puede
 *   cerrar antes, nunca después); la persona ve su ✓ y «Sin conexión · Tu llegada
 *   quedó guardada y se envía sola.» en gris;
 * - la lista CADUCA sola al cerrar su ventana ([KioskState.expireRoster]), sin borrar
 *   a quien teclea o paga, y esperando el ✓ de un toque en camino;
 * - **un solo mensajero**: este conductor nunca hace su propio POST; le pide al
 *   [ReservationActionsRetrier] que mande las filas del kiosco (bajo candado), y
 *   cada respuesta buena de la lista también las vacía.
 *
 * Singleton y no ViewModel: la segunda pantalla sigue viva sin importar en qué
 * pantalla ande el cajero.
 */
@Singleton
class KioskDriver @Inject constructor(
    private val kiosk: KioskState,
    private val dates: VenueDateTimeFormatter,
    private val kioskCheckIn: com.avoqado.pos.kiosk.data.KioskCheckInApi,
    private val pendingDao: PendingReservationActionDao,
    private val retrier: ReservationActionsRetrier,
    private val secureStorage: SecureStorage,
) {

    /**
     * Reloj MONÓTONO en nanos (también en WINDOWS). Las pruebas lo cambian; no va en el constructor porque Dagger y
     * Guice no ven valores por default.
     */
    internal var mono: () -> Long = System::nanoTime

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var ticker: Job? = null
    private var work: Job? = null
    private var refreshJob: Job? = null
    private var expiry: Job? = null
    private var qrJob: Job? = null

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

        // Respaldo "no aparezco en la lista": teclear el teléfono. Se identifica por
        // CONTACTO, como el resto del mercado (WellnessLiving pide "Client ID, Email, or
        // Phone number"), y no por el código de confirmación — que nadie se sabe de
        // memoria. Lo que hace seguro aceptar un teléfono no es esta pantalla: es que el
        // servidor conteste lo mismo cuando no hay reserva que cuando el número no
        // existe, y que su límite de intentos sea durable.
        kiosk.onStart = { touched(); kiosk.show(KioskContent.Identify(country = Countries.pinned.first(), national = "")) }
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
        qrJob = scope.launch {
            while (isActive) {
                // El QR nunca tumba al kiosco: una falla aquí deja el QR como estaba y se reintenta en la siguiente vuelta.
                try {
                    pintarQr()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("🪪", "No se pudo pintar el QR de llegada: ${e.message}")
                }
                delay(QR_TICK_MS)
            }
        }
    }

    /**
     * Asistencia verificada (16-nov-2026): el QR de la llegada, firmado por ESTE aparato con su llave. Sin llave guardada
     * (o de otra sucursal) la pide; con ella, pinta el paso de rotación vigente sin tocar la red: así sigue saliendo aunque
     * se caiga el internet del local. La hora es la del SERVIDOR estimada (ancla + reloj monótono); sin ancla, la del
     * aparato (si está mal, el servidor contesta «venció» y nunca marca otra clase).
     */
    private suspend fun pintarQr() {
        val venueId = secureStorage.venueId ?: return kiosk.setQr(null)
        var llave = KioskQr.leer(secureStorage.kioskQrKey)?.takeIf { it.venueId == venueId }
        if (llave == null) {
            // Codex r3 #3: antes de esperar la red, se quita el QR de otra sucursal que pudiera seguir a la vista.
            kiosk.setQr(null)
            val ahora = nowMs()
            if (ahora - ultimaPeticionDeLlave < KEY_RETRY_MS && ultimaPeticionDeLlave != 0L) return kiosk.setQr(null)
            ultimaPeticionDeLlave = ahora
            llave = kioskCheckIn.qrKey(secureStorage.kioskDeviceKey).getOrNull() ?: return kiosk.setQr(null)
            if (secureStorage.venueId != venueId) return
            secureStorage.kioskQrKey = KioskQr.guardar(llave)
        }
        val ahoraMs = kioskCheckIn.horaDelServidorMs() ?: System.currentTimeMillis()
        // La sucursal pudo cambiar mientras se pedía la llave: sólo se pinta si sigue siendo la misma.
        if (secureStorage.venueId != llave.venueId) return kiosk.setQr(null)
        kiosk.setQr(KioskQr.url(llave, KioskQr.paso(ahoraMs, llave.rotateSeconds)))
    }

    /** Cuándo se pidió la llave por última vez (ms monótonos): sin red no se pide en cada vuelta. */
    private var ultimaPeticionDeLlave = 0L

    private fun stop() {
        qrJob?.cancel(); qrJob = null
        ticker?.cancel(); ticker = null
        work?.cancel(); work = null
        refreshJob?.cancel(); refreshJob = null
        expiry?.cancel(); expiry = null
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
        val pedidaAt = mono()
        val roster = kioskCheckIn.roster().getOrElse { return } // Sin red: deja lo que ya estaba, no parpadea.

        pintar(roster, pedidaAt, turno, epoca)

        // 🔴 Disparador (Codex 0.e r1 #2): la cola general sólo se vacía cuando vuelve la red, y con WiFi sin datos nunca
        // «vuelve». Una respuesta buena de la lista acaba de probar que hay red, haya clase o no.
        // Asistencia verificada: los teléfonos tecleados sin red salen por el mismo mensajero.
        if (pendingDao.countPending(KioskPhone.ACTION, ReservationRepository.MAX_ATTEMPTS) > 0) retrier.drain(KioskPhone.ACTION)
        if (pendingDao.countPending(KioskTap.ACTION, ReservationRepository.MAX_ATTEMPTS) > 0) {
            retrier.drain(KioskTap.ACTION)
            // Lo que se pintó arriba con la cola puede haber salido rechazado en este envío.
            val quitar = rechazadas()
            val actual = kiosk.content.value as? KioskContent.Roster
            if (actual != null && quitar.isNotEmpty()) kiosk.show(actual.copy(people = actual.people.sinPalomita(quitar)))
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
            llegadosSegunServidor
    }

    private fun List<KioskPerson>.sinPalomita(ids: Set<String>): List<KioskPerson> =
        map { if (it.reservationId in ids && it.checkedIn) it.copy(checkedIn = false) else it }

    private suspend fun pintar(roster: KioskRosterDto?, pedidaAt: Long, turno: Int, epoca: Int) {
        // Las llegadas que siguen en la cola llevan su ✓ aunque el servidor todavía no las tenga.
        val enCola = if (roster == null) emptyList() else pendingDao.pendingIds(KioskTap.ACTION, ReservationRepository.MAX_ATTEMPTS)

        // 🔴 Los guardias de arriba se miraron ANTES de la red. Si mientras esperábamos alguien
        // tocó «¿No apareces?», la respuesta llega tarde y no puede taparle el teclado
        // (Codex r1, 26-oct). Cubre también al `force`: quien pidió salir ya está en la lista.
        if (!tickerOwnsScreen(kiosk.content.value) || turno != refreshGen || epoca != kiosk.epoch) return

        if (roster == null) {
            val actual = kiosk.content.value
            // Con alguien en camino o leyendo su ✓ la lista se queda: la caducidad espera a que termine y luego la quita
            // (Codex código r1 #3: una consulta que salió antes del toque y llegó ya cerrada borraba el ✓).
            if (actual is KioskContent.Roster && (actual.busyId != null || actual.justConfirmedId != null)) return
            if (actual !is KioskContent.Welcome) kiosk.show(KioskContent.Welcome)
            return
        }

        // 🔴 La confirmación es de la PERSONA, no del ciclo de refresco.
        //
        // Sin esto, el tick que llega justo después de un check-in reconstruye la lista
        // desde cero y borra `justConfirmedId` — la tarjeta con su lugar y su coach
        // parpadeaba y se iba antes de que nadie alcanzara a leerla. Se vio en la D3
        // instrumentando la pantalla: aparecía y desaparecía en la misma respiración.
        //
        // `busyId` viaja igual: si se perdiera, el renglón dejaría de mostrar su espera a
        // media petición y parecería que el toque no hizo nada.
        val previo = kiosk.content.value as? KioskContent.Roster
        llegadosSegunServidor = roster.people.filter { it.checkedIn }.map { it.reservationId }.toSet()

        kiosk.showFromServer(
            KioskContent.Roster(
                justConfirmedId = previo?.justConfirmedId,
                busyId = previo?.busyId,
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
                people = sortRoster(roster.people.map { if (it.reservationId in enCola) it.copy(checkedIn = true) else it }),
                // Asistencia verificada: el servidor ya no manda nombres; si es uno viejo, se cuentan de su lista.
                arrivedCount = roster.arrivedCount ?: roster.people.count { it.checkedIn },
                expectedCount = roster.expectedCount ?: roster.people.size,
            ),
        )
        caducarAlCerrar(Ventana(pedidaAt, roster.closesAt, roster.closesInMs))
    }

    /**
     * La lista CADUCA sola al cerrar su ventana (Codex 0.e r1 #3, r2 R1-3, r3 #2). Con red, la siguiente lista la
     * reemplaza antes; sin red, esto es lo único que la quita. Si hay un toque en camino o su ✓ a la vista, espera a que
     * termine (Codex r4 #2): quien tocó justo antes del cierre con mala red no se queda sin su ✓.
     */
    private fun caducarAlCerrar(nueva: Ventana) {
        ventana = nueva
        expiry?.cancel()
        expiry = scope.launch {
            // ponytail: en Android `delay` no cuenta el sueño profundo; el kiosco tiene la pantalla prendida.
            delay(nueva.restaMs())
            kiosk.content.first { it !is KioskContent.Roster || (it.busyId == null && it.justConfirmedId == null) }
            kiosk.expireRoster()
        }
    }

    // MARK: - Confirmar llegada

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

    /**
     * Manda el teléfono y, si el servidor hace el check-in, lo confirma en pantalla.
     *
     * Es UN paso, no dos: el servidor no devuelve "esta persona tiene estas clases" y
     * luego se elige. Eso sería un buscador de personas en la entrada del negocio. Aquí,
     * cuando llega algo que pintar, es porque el check-in YA ocurrió.
     */
    private fun identify() {
        val current = kiosk.content.value as? KioskContent.Identify ?: return
        if (!current.canSearch) return
        val venueId = secureStorage.venueId ?: return

        work?.cancel()
        kiosk.show(current.copy(searching = true, notFound = false, failed = false, rejection = null))

        work = scope.launch {
            // 🔴 Asistencia verificada (D-D): la llegada se GUARDA antes de tocar la red, con la hora del SERVIDOR estimada y
            // su id. Si el proceso muere o no hay red, el reintentador la manda sola. Sin ancla (el aparato no ha oído al
            // servidor desde que arrancó) no se guarda: su hora podía caer en la clase de ayer (Codex r1 #4).
            val horaMs = kioskCheckIn.horaDelServidorMs()
            val opId = UUID.randomUUID().toString()
            val guardada = horaMs?.let { Instant.ofEpochMilli(it).toString() }
            val rowId = guardada?.let {
                withContext(NonCancellable) {
                    pendingDao.insert(
                        PendingReservationActionEntity(
                            reservationId = "phone:$opId",
                            action = KioskPhone.ACTION,
                            payloadJson = KioskPhone.payload(KioskPhone.Saved(venueId, current.phone, it, opId)),
                        ),
                    )
                }
            }
            // Con la lada: el servidor compara los últimos 10, y con otra lada de 8 dígitos ésta completa la búsqueda.
            val result = kioskCheckIn.checkIn(current.phone, venueId, guardada, if (guardada != null) opId else null)
            val outcome = KioskPhone.outcome(result)
            // Ya salió (o el servidor dijo que no): la fila sobra. Sin red o 5xx se queda y la manda el reintentador.
            if (rowId != null && outcome !is KioskTap.Outcome.Kept) withContext(NonCancellable) { pendingDao.delete(rowId) }
            val base = kiosk.content.value as? KioskContent.Identify ?: return@launch

            result.fold(
                onSuccess = { c ->
                    kiosk.show(
                        KioskContent.CheckedIn(
                            customerName = c.displayName,
                            session = KioskSession(
                                reservationId = c.reservationId.orEmpty(),
                                title = c.title,
                                timeLabel = "",
                                staffLabel = c.staffLabel,
                                alreadyCheckedIn = c.alreadyCheckedIn,
                                // Desde la asistencia verificada el lugar viene en la respuesta; con un servidor viejo, de
                                // la lista que ya se tenía.
                                spotLabel = c.spotLabel ?: kiosk.lastRoster?.people
                                    ?.firstOrNull { it.reservationId == c.reservationId }
                                    ?.spotLabel,
                            ),
                        ),
                    )
                },
                onFailure = { err ->
                    if (rowId != null && outcome == KioskTap.Outcome.Kept) {
                        // Sin red NO es error: quedó guardada y se manda sola (regla «sin red»).
                        kiosk.show(
                            KioskContent.CheckedIn(
                                customerName = "",
                                session = KioskSession(reservationId = "", title = "", timeLabel = "", staffLabel = null),
                                offline = true,
                                // Con internet y el servidor pidiendo esperar (429 o falla suya) no es «sin conexión» (Codex r9 #2).
                                waiting = err !is java.io.IOException,
                            ),
                        )
                        return@fold
                    }
                    // "No encontramos nada" y "se cayó la red" NO son lo mismo para quien
                    // está parado ahí: uno se arregla tecleando otra vez, el otro no.
                    // Y «el servidor dijo que no» tampoco es «sin conexión» (Codex r8 #5): se enseña su motivo.
                    val rechazo = when (err) {
                        is com.avoqado.pos.kiosk.data.KioskCheckInApi.TooManyAttempts ->
                            "Demasiados intentos. Espera un minuto y vuelve a intentar."
                        is com.avoqado.pos.kiosk.data.KioskCheckInApi.Rejected,
                        is com.avoqado.pos.kiosk.data.KioskCheckInApi.OutsideWindow,
                        -> err.message?.takeIf { it.isNotBlank() } ?: "No pudimos registrar tu llegada. Pide ayuda en el mostrador."
                        else -> null
                    }
                    val noEncontrada = err is com.avoqado.pos.kiosk.data.KioskCheckInApi.NotFound
                    kiosk.show(
                        base.copy(
                            searching = false,
                            notFound = noEncontrada,
                            failed = !noEncontrada && rechazo == null,
                            rejection = rechazo,
                        ),
                    )
                },
            )
        }
    }

    // MARK: - Comprar un paquete

    private fun showPacks() {
        work?.cancel()
        work = scope.launch {
            kioskCheckIn.packs().fold(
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
                        kiosk.show(
                            KioskContent.Offer(
                                customerName = "",
                                packs = list.map { KioskPack(it.id, it.name, it.priceCents, it.detail, it.validityDays) },
                            ),
                        )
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

    /** El mismo teclado sirve para buscar una reserva o para comprar: lo decide [KioskContent.Identify.forPack]. */
    private fun searchOrPay() {
        val current = kiosk.content.value as? KioskContent.Identify ?: return
        val pack = current.forPack ?: return identify()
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
     */
    private fun pay(pack: KioskPack, phone: String) {
        work?.cancel()
        // Se entra a la pantalla de pago SIN enlace todavía: pinta su espera en vez de
        // dejar el botón hundido sin que pase nada visible.
        kiosk.show(KioskContent.Paying(customerName = "", pack = pack, payUrl = null))

        work = scope.launch {
            val checkout = kioskCheckIn.packCheckout(pack.id, phone, pack.priceCents, pack.validityDays).getOrElse {
                // Una cancelación («Regresar») también llega como falla: ésa no se pinta.
                if (isActive) (kiosk.content.value as? KioskContent.Paying)?.let { kiosk.show(it.copy(failed = true)) }
                return@launch
            }
            val base = kiosk.content.value as? KioskContent.Paying ?: return@launch
            kiosk.show(base.copy(payUrl = checkout.url))

            val outcome = waitForPackOutcome({ kioskCheckIn.packCheckoutStatus(checkout.sessionId) })
            if (kiosk.content.value !is KioskContent.Paying) return@launch
            when (outcome) {
                PackStatus.PAID -> kiosk.show(KioskContent.Purchased(customerName = "", pack = pack))
                else -> kiosk.show(
                    KioskContent.Trouble(
                        title = "El pago venció",
                        message = "Vuelve a intentarlo o pide ayuda en el mostrador.",
                    ),
                )
            }
        }
    }

    /**
     * Tocó su nombre.
     *
     * 🔴 Se queda EN LA LISTA. En una clase se registran varias personas
     * seguidas: mandar a cada una a un "Listo, Ana" de pantalla completa
     * bloquearía a la siguiente de la fila durante segundos. Su renglón se marca
     * y la de atrás toca el suyo de inmediato.
     *
     * 🔴 Sin red funciona igual (Modo Autoservicio 0.e): la llegada se GUARDA antes de cualquier red y el
     * [ReservationActionsRetrier] la manda — este conductor nunca hace su propio POST (un solo mensajero).
     */
    private fun checkIn(person: KioskPerson) {
        val current = kiosk.content.value as? KioskContent.Roster ?: return
        if (person.checkedIn) return
        val venueId = secureStorage.venueId ?: return
        val v = ventana ?: return

        // Lo que faltaba para el cierre, con el reloj monótono desde que se PIDIÓ la lista: no depende de la hora del
        // aparato ni de reinicios. Ya cerró ⇒ la lista caduca y no se guarda nada (el servidor tampoco lo aceptaría).
        val msBeforeClose = v.restaMs()
        if (msBeforeClose <= 0) {
            // Con alguien en camino o leyendo su ✓ no se caduca aquí: lo hace el trabajo de la caducidad cuando termine.
            if (current.busyId == null && current.justConfirmedId == null) kiosk.expireRoster()
            return
        }

        // 🔴 Si alguien sigue esperando su envío (WiFi sin datos: un timeout entero), su llegada YA está guardada —el
        // `insert` corre al tocar y no se cancela—. Al tocar la de atrás se le deja su ✓ con el aviso en gris; si no, se
        // quedaba sin nada, volvía a tocar y cancelaba a la siguiente (revisión de Task 7, Important 1).
        val previo = current.busyId
        kiosk.show(
            current.copy(
                busyId = person.reservationId,
                failed = false,
                offline = previo != null,
                people = if (previo == null) current.people
                else current.people.map { if (it.reservationId == previo) it.copy(checkedIn = true) else it },
            ),
        )
        work?.cancel()

        work = scope.launch {
            // 🔴 Se guarda ANTES de mandar: si el proceso muere después, la fila sigue y se manda sola con la misma hora.
            // `insert` y no `enqueue`: `enqueue` borra filas «iguales». Sin cancelar: si la de atrás toca su nombre en
            // este instante, esta llegada ya se aceptó y su fila la manda el siguiente drain.
            val rowId = withContext(NonCancellable) {
                pendingDao.insert(
                    PendingReservationActionEntity(
                        reservationId = person.reservationId,
                        action = KioskTap.ACTION,
                        payloadJson = KioskTap.payload(venueId, v.closesAt, msBeforeClose, name = person.displayName),
                    ),
                )
            }
            // Si otro drain ya la mandó, el mapa no la trae: lo dice la tabla.
            val outcome = retrier.drain(KioskTap.ACTION)[rowId] ?: deLaTabla(pendingDao.byId(rowId))
            // Quien tocó antes y se quedó con su ✓ pudo salir rechazado en este envío o en otro (el de fondo, el del
            // refresco): se le quita. Su fila se queda en cuarentena, a la vista del gerente.
            val rechazados = rechazadas()
            val base = kiosk.content.value as? KioskContent.Roster ?: return@launch

            // Sin red o con 5xx la persona SÍ llegó y su llegada está guardada: pintarlo como error sería mentir al
            // revés — la regla del repo lo prohíbe explícitamente.
            val ok = outcome !is KioskTap.Outcome.Refused
            kiosk.show(
                base.copy(
                    busyId = null,
                    failed = !ok,
                    offline = outcome == KioskTap.Outcome.Kept,
                    justConfirmedId = if (ok) person.reservationId else null,
                    people = base.people.map {
                        when {
                            it.reservationId == person.reservationId && ok -> it.copy(checkedIn = true)
                            it.reservationId in rechazados -> it.copy(checkedIn = false)
                            else -> it
                        }
                    },
                ),
            )
            // Rechazo EN VIVO: la persona ya leyó «No se pudo confirmar. Avisa en el mostrador.»; su fila no ensucia la
            // cuarentena. Si no estaba la lista a la vista para decírselo, la fila se queda en cuarentena (visible).
            if (!ok) pendingDao.delete(rowId)

            // Se encoge solo. Si mientras tanto alguien más confirma, ese otro
            // renglón manda y este cierre ya no aplica.
            if (ok) {
                delay(CONFIRMED_EXPANDED_MS)
                val ahora = kiosk.content.value as? KioskContent.Roster ?: return@launch
                if (ahora.justConfirmedId == person.reservationId) {
                    kiosk.show(ahora.copy(justConfirmedId = null))
                }
            }
        }
    }

    /** Sin fila ⇒ ya se mandó; agotada ⇒ cuarentena con su motivo; si no ⇒ se queda y se manda sola. */
    private fun deLaTabla(row: PendingReservationActionEntity?): KioskTap.Outcome = when {
        row == null -> KioskTap.Outcome.Sent
        row.attemptCount >= ReservationRepository.MAX_ATTEMPTS -> KioskTap.Outcome.Refused(row.lastError)
        else -> KioskTap.Outcome.Kept
    }

    private companion object {
        /** Cada cuánto se pregunta "¿qué clase toca?". */
        const val POLL_MS = 15_000L

        /** Cuánto se respeta a quien acaba de tocar antes de volver a mandar el reloj. */
        const val INTERACTION_HOLD_MS = 25_000L

        /** Cuánto se queda abierto el renglón con el lugar y el instructor. */
        const val CONFIRMED_EXPANDED_MS = 8_000L

        /** Cada cuánto se revisa si toca un QR nuevo (el QR cambia cada 30 s; esto sólo es la revisión). */
        const val QR_TICK_MS = 5_000L

        /** Sin llave y sin red: cada cuánto se vuelve a pedir. */
        const val KEY_RETRY_MS = 30_000L
    }
}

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
