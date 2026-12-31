package com.avoqado.pos.reservations.presentation.detail

import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.reservations.data.ToqueEnLaCaja
import com.avoqado.pos.reservations.data.model.AnticipoPorPedir
import com.avoqado.pos.reservations.data.model.CuentaSinCobrar
import com.avoqado.pos.reservations.data.model.DepositStatus
import com.avoqado.pos.reservations.data.model.PersonaFija
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationStateMachine
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.domain.UndoNoShowTexts

data class ReservationDetailUiState(
    val isLoading: Boolean = true,
    val reservation: Reservation? = null,
    val capability: ReservationsCapability = ReservationsCapability(false, false, false, false),
    val pendingAction: ReservationAction? = null,
    /** Con [pendingAction]: la respuesta de «¿Qué pasó en la caja?» que la mandó; null si salió de la barra. Se lee en [contestando]. */
    val respuestaElegida: RespuestaDelAnticipo? = null,
    val error: String? = null,
    /**
     * na15bdb8 y D6 · A: el `error` es un aviso de la red o de que ya estaba así (estado normal, no falla): se pinta neutro,
     * nunca en rojo.
     */
    val errorSinRed: Boolean = false,
    /** hz:4088e050:D6, con [error]: otra persona la movió mientras se reagendaba. La hoja regresa al horario de hoy. */
    val yaLaMovieron: Boolean = false,
    /**
     * hz:0e9fdf20:D4: la cuenta (id) cuya llegada el SERVIDOR no dejó deshacer porque ya tiene un pago. Lo dice el recuadro de la pregunta y no
     * el aviso: así siempre habla de la reserva que se está viendo, aunque otra caja la cobre o la conteste mientras tanto.
     */
    val noSeDeshace: String? = null,
    val justCompletedAction: ReservationAction? = null,
    /** hz:0e9fdf20:D23: se acaba de crear con «Pedir anticipo» prendido: en cuanto se lea, sale esa ventana. */
    val abrePedirAnticipo: Boolean = false,
    /**
     * hz:0e9fdf20:D23: lo último que se mandó se quedó sin respuesta, y pudo guardarse después de releerla. En la CPAD el anticipo quedó pedido
     * y la ficha seguía ofreciendo pedirlo al volver el internet: se relee sola ([esperaDelAnticipo]).
     */
    val sinRespuesta: Boolean = false,
    /** hz:0e9fdf20:D24: la caja de este aparato, leída al abrir una ventana que mueve efectivo. Null, todavía no se lee. */
    val caja: CashDrawerRepository.CajaParaElServidor? = null,
    /** Recibir o devolver se quedó sin respuesta: hasta tocar «Revisar», que repite ESE toque, no se sabe si quedó y nadie cobra ni entrega. */
    val enLaCaja: ToqueEnLaCaja? = null,
    /** hz:0e9fdf20:D4: cambió de hora después de leerla aquí. Lo mira la hoja de cancelar, que se cierra: ahí se decidió con la otra. */
    val cambioDeHora: Boolean = false,
    /** Con [justCompletedAction]: el folio de la cuenta que se canceló al deshacer la llegada (la relectura de la reserva ya no lo trae). */
    val cuentaCancelada: String? = null,
    /** hz:97e5caff:D1: la cuenta que se acabó de cobrar aquí, como se debía. Ya no se pide aunque la lectura tarde o el efectivo siga sin
     *  subir; si luego debe otra cantidad (otra caja le agregó algo), se vuelve a decir. */
    val cobradaAqui: com.avoqado.pos.reservations.data.model.CuentaSinCobrar? = null,
    /** D4: «Marcar resuelto» del pendiente en camino (un solo POST). */
    val resolvingPending: Boolean = false,
    /** Palomita que no sale de un [ReservationAction] («Pendiente resuelto»). */
    val notice: String? = null,
    /** «Marcar resuelto» que no salió: sin red en ámbar, un rechazo con su texto humanizado (nunca crudo). */
    val resolveNotice: com.avoqado.pos.reservations.presentation.undo.UndoNoShowFlow.Notice? = null,
) {

    /** hz:0e9fdf20:D23: se ofrece mandarle la liga. Si esta cita no lo admite, sale en gris con su motivo ([Reservation.depositRequestable]). */
    val ofreceLaLiga: Boolean
        get() = reservation?.let { it.depositRequestable?.offered == true && it.depositAmount == null && it.porLlegar } == true && capability.canUpdate

    /** hz:0e9fdf20:D24: lo puede dejar aquí, también el que se le pidió por la liga y no ha pagado. Lo recibe quien cobra. */
    val ofreceDejarloAqui: Boolean
        get() = reservation?.let {
            it.depositCollectable?.offered == true && it.porLlegar && (it.depositStatus == null || it.anticipoSinPagar)
        } == true && capability.canCharge

    /** El botón «Pedir anticipo». */
    val ofrecePedirAnticipo: Boolean get() = ofreceLaLiga || (ofreceDejarloAqui && reservation?.depositStatus == null)

    /** Lo que se dice hasta arriba de la ficha: en duda, por entregar, o que otra ficha lo mandó y va en camino. */
    val avisoDeLaCaja: ToqueEnLaCaja? get() = enLaCaja?.takeIf { it.enDuda || it.porEntregar || pendingAction == null }

    /** No se sabe todavía cómo quedó: ni se contesta ni se mueve nada más de su anticipo. */
    val porRevisar: ToqueEnLaCaja? get() = avisoDeLaCaja?.takeIf { !it.porEntregar }

    /** Lo que admite hoy cada manera; null si no se puede. */
    val porLaLiga: AnticipoPorPedir? get() = reservation?.depositRequestable?.takeIf { ofreceLaLiga && it.ok }
    val dejandoloAqui: AnticipoPorPedir? get() = reservation?.depositCollectable?.takeIf { ofreceDejarloAqui && it.ok }?.copy(min = "0.01")

    /** Pedido por el personal, sin pagar y todavía se puede pagar en línea. */
    val esperaQueLoPague: Boolean
        get() = reservation?.let { it.anticipoSinPagar && it.porLlegar && it.depositPayable?.ok != false } == true

    /** También si ya llegó y no lo pagó. Terminada, el SERVIDOR ya no deja; de quien ya llegó dice que llegó, no que terminó: se mira la hora. */
    val puedeQuitarAnticipo: Boolean
        get() = reservation?.let {
            it.anticipoSinPagar &&
                (it.porLlegar && it.depositPayable?.motivo != "ENDED" || it.status == ReservationStatus.CHECKED_IN && !it.yaTermino)
        } == true && capability.canUpdate

    /** hz:0e9fdf20:D1: la respuesta que va en camino. */
    val contestando: RespuestaDelAnticipo? get() = respuestaElegida.takeIf { pendingAction != null }

    val respuestasDelAnticipo: List<RespuestaDelAnticipo> get() = reservation?.let { respuestasPosibles(it, capability) }.orEmpty()

    /** hz:0e9fdf20:D1: falta que el cliente pague, que alguien conteste o que llegue la devolución: puede cambiar sin tocar esta caja. */
    val esperaDelAnticipo: Boolean
        get() = sinRespuesta || reservation?.let {
            it.depositQuestion != null || !it.depositDecision?.options.isNullOrEmpty() || it.refundStatus == "PENDING" ||
                (it.anticipoSinPagar && it.porLlegar) ||
                // Recién cancelada o marcada: lo que contestó esa escritura no trae la pregunta, y la relectura pudo fallar.
                ((it.status == ReservationStatus.NO_SHOW || it.status == ReservationStatus.CANCELLED) &&
                    it.dineroSinDecidir)
        } == true

    /**
     * D4: «Sí llegó» sólo sobre un «No se presentó» y con permiso de editar reservaciones. Tampoco si «Sí vino» y «Todavía no le cobramos» ya
     * hacen lo mismo (hz:0e9fdf20:D4): dos botones casi iguales confunden.
     */
    val canUndoNoShow: Boolean
        get() = reservation?.status == ReservationStatus.NO_SHOW && capability.canUpdate &&
            "NOT_CHARGED" !in reservation.depositDecision?.options.orEmpty()

    /** La toque quien la toque. No donde el SERVIDOR siempre diría que no: la que corrigió un «No se presentó» y la visita de un pase. */
    private val llegadaReversible: Boolean
        get() = reservation?.let {
            ReservationStateMachine.canExecute(it.status, ReservationAction.UNDO_CHECK_IN) && it.noShowCorrection == null && it.checkInMethod != "PASS"
        } == true

    val canUndoCheckIn: Boolean get() = llegadaReversible && capability.canUpdate

    /** hz:97e5caff:D1: desde que llega y también ya completada, hasta que se cobre. */
    val cuentaSinCobrar: CuentaSinCobrar?
        get() = reservation?.takeIf { it.status == ReservationStatus.CHECKED_IN || it.status == ReservationStatus.COMPLETED }?.unpaidOrder
            ?.takeIf { it != cobradaAqui }
            // hz:0e9fdf20:D4: se abrió sin descontar lo que ya pagó. Mientras se pueda deshacer la llegada, eso dice la ficha.
            // También a quien no puede deshacerla: se lo pide a un gerente, no la cobra completa.
            ?.takeUnless { llegadaReversible && it.id == reservation.depositQuestion?.orderWithoutDeposit?.id }

    /** La franja ámbar: lo que la corrección dejó pendiente y nadie ha marcado resuelto. */
    val openPendingTexts: List<String>
        get() = reservation?.noShowCorrection?.takeIf { it.isOpen }?.pending
            ?.map { UndoNoShowTexts.pending(it, cita = reservation.noEsDeClase) }.orEmpty()

    /** hz:db4e970e:D1: ya llegó, y por qué ya no se cambia quién la atendió. Sólo a quien sí la podría cambiar, y si el SERVIDOR lo dijo. */
    val personaFija: PersonaFija?
        get() = reservation?.staffLocked?.takeIf {
            it != PersonaFija.NO_SE_SABE && capability.canUpdate && reservation.noEsDeClase &&
                ReservationStateMachine.canExecute(reservation.status, ReservationAction.CHANGE_STAFF)
        }

    /** Sin «Reagendar» en una reserva de clase, se dice dónde se cambia a quien la podría cambiar. */
    val seCambiaEnElPanel: Boolean get() = reservation?.noEsDeClase == false && isAllowed(ReservationAction.UPDATE)

    fun isAllowed(action: ReservationAction): Boolean {
        val r = reservation ?: return false
        if (!ReservationStateMachine.canExecute(r.status, action)) return false
        return when (action) {
            ReservationAction.CANCEL -> capability.canCancel
            // hz:4088e050:D4: la hora de una clase es la de su clase; el SERVIDOR pide moverla a otra, y eso hoy sólo lo hace el panel.
            ReservationAction.RESCHEDULE -> capability.canUpdate && r.noEsDeClase
            ReservationAction.CHANGE_STAFF -> capability.canUpdate && r.noEsDeClase && r.staffLocked == null
            else -> capability.canUpdate
        }
    }
}
