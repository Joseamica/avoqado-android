package com.avoqado.pos.payment.domain

import com.avoqado.pos.core.util.formatMoneyFromCents

/**
 * Lo que el server sabe de una solicitud de cobro cuando le preguntamos por su `requestId`.
 *
 * 🔴 `NotFound` y `Unreachable` NO son lo mismo, y confundirlos es lo que cuesta dinero:
 * el primero sólo dice que la consulta no encontró la solicitud;
 * el segundo es ignorancia pura (no pudimos preguntar).
 */
sealed class ChargeStatusProbe {
    /**
     * El server contestó con el estado durable de la solicitud.
     *
     * Los campos desde [outcome] son el DESENLACE CANÓNICO del servidor (diseño §C.1, 11-sep) y son
     * **opcionales**: un servidor que todavía no los manda los deja en `null` y cada cliente decide
     * con lo de siempre. Se leen como texto libre, nunca como enum estricto — un valor nuevo del
     * servidor no puede tumbar la lectura del estado de un cobro.
     */
    data class Known(
        val status: String,
        val inProgress: Boolean,
        val paymentId: String? = null,
        val cancelDisposition: String? = null,
        /** `CHARGED` · `NOT_CHARGED` · `UNRESOLVED`, o lo que el servidor agregue después. */
        val outcome: String? = null,
        val outcomeEvidence: String? = null,
        val evidenceClass: String? = null,
        /** Lápida de admisión `REJECTED_*` y presentación de terminal libre; por sí solo nunca acredita ausencia de cobro. */
        val failureCode: String? = null,
        val reconciliationRequired: Boolean? = null,
        /**
         * 🔴 El texto que ESCRIBIÓ EL SERVIDOR, cuando lo manda. Hoy sólo viene con `PROCESSOR_DECLINED`:
         * el servidor traduce el código del banco a nuestras palabras («51 FONDOS INSUFICIENTES» → «No tiene
         * fondos suficientes»), y ese motivo es lo único accionable para el cajero. Opcional a propósito: un
         * servidor que no lo mande deja que el POS use su texto de siempre.
         */
        val errorMessage: String? = null,
        /** La orden del cobro según el servidor: completa una intención de cancelar que no la conocía. */
        val orderId: String? = null,
        val terminalId: String? = null,
        /** La llave del ticket: sin ella un cobro recuperado se queda sin QR y sin calificación. */
        val receiptAccessKey: String? = null,
    ) : ChargeStatusProbe()

    /** 404: no se encontró la solicitud; no demuestra ausencia de cargo. */
    data object NotFound : ChargeStatusProbe()

    /** No se pudo consultar (server caído, sin red, 5xx del proxy): NO se sabe nada. */
    data object Unreachable : ChargeStatusProbe()
}

/**
 * Desenlace de un cobro con tarjeta. Son TRES, no dos — el tercero es el que faltaba
 * y por eso un fallo de transporte se pintaba como fracaso y el cajero cobraba dos veces.
 */
sealed class CardChargeOutcome {
    /** Consta que la tarjeta SÍ se cobró. Se sigue el flujo normal, sin error a la vista. */
    data class Charged(val paymentId: String?, val receiptAccessKey: String? = null) : CardChargeOutcome()

    /**
     * Consta que NO se cobró: reintentar es seguro.
     *
     * 🔴 Sólo nace de un estado terminal que lo AFIRME (`FAILED`, `CANCELLED`). Nunca de una
     * ausencia (404) ni de una ignorancia (no se pudo preguntar) — ésas son `Undetermined`.
     */
    /**
     * D58: [sinCobroNiRechazo] = nadie cobró y nadie rechazó (cancelación aceptada, la terminal se liberó sin evidencia, un cajero
     * confirmó que no se cobró): la pantalla lo dice neutro, no «Error en el pago». Un rechazo del banco o un fallo queda en false.
     */
    data class NotCharged(
        val message: String,
        val sinCobroNiRechazo: Boolean = false,
        /** hz:bdd815fd:D4: la lápida de «la cuenta cambió» (D53): el flujo relee los vales y vuelve al carrito con el saldo nuevo. */
        val cuentaCambio: Boolean = false,
        val cuentaNoCobrable: Boolean = false,
        val cuentaInexistente: Boolean = false,
        /** Fase 2 (hz:ca384958:D3): la lápida `REJECTED_ORDER_CANCELLED` (la venta ya estaba cancelada). */
        val cuentaCancelada: Boolean = false,
        /**
         * hz:15ec4b14:D11: el SERVIDOR la dio por no cobrada sólo porque nadie contestó en su ventana. La terminal sin conexión pudo aprobarla:
         * se puede volver a cobrar (founder, 2-nov: «se deja cobrar y sólo se avisa»), pero antes se dice que revise la terminal.
         */
        val nadieContesto: Boolean = false,
    ) : CardChargeOutcome()

    /** No se pudo determinar. Ni éxito ni fracaso: jamás ofrecer un reintento a ciegas. */
    data class Undetermined(val message: String) : CardChargeOutcome()
}

/**
 * Cómo terminó la espera del resultado de la terminal. Tres finales son AMBIGUOS —el server
 * nunca nos dijo el desenlace— y uno es una respuesta real de negocio.
 */
sealed class ChargeWaitEnding {
    /** El server contestó con un código HTTP. */
    data class Http(val code: Int) : ChargeWaitEnding()

    /** Se cayó la red / se cortó el socket antes de saber nada. */
    data object NetworkError : ChargeWaitEnding()

    /**
     * Se venció el plazo máximo que el POS está dispuesto a esperar.
     *
     * Existe porque hay avisos que NUNCA van a llegar: la terminal se queda sin batería,
     * pierde el WiFi, o alguien la apaga a media transacción (medido: cancelar desde una
     * Nexgo no emitía nada y el POS se quedaba en "Procesando pago…" para siempre).
     */
    data object CeilingExceeded : ChargeWaitEnding()
}

/** Qué hacer con UNA lectura del estado: ya alcanza para decidir, o hay que volver a preguntar. */
sealed class ProbeDecision {
    data class Resolved(val outcome: CardChargeOutcome) : ProbeDecision()
    data object KeepPolling : ProbeDecision()
}

/**
 * Lo que el server dijo al RECHAZAR la creación del intento (cuerpo de un 4xx del POST), ya leído.
 *
 * `blockingRequestId` es la solicitud que, según el server, ocupa la terminal. Es la llave de la
 * correlación: si nombra a OTRA, este intento nunca existió; si nombra a ÉSTA, es mi propio
 * intento —de un POST anterior que sí llegó— y hay que preguntar cómo quedó.
 *
 * `scope` (C1, opcional): `TERMINAL` = el aparato está ocupado; `ORDER` = la VENTA tiene un cobro pendiente de confirmar,
 * en cualquier terminal. Un servidor viejo no lo manda.
 */
data class CreationRejection(
    val code: String?,
    val blockingRequestId: String?,
    val amountCents: Int? = null,
    val ageSeconds: Int? = null,
    val senderDevice: String? = null,
    val scope: String? = null,
)

/**
 * La decisión del camino del dinero, PURA y sin red: dado lo que el server dice de una
 * solicitud de cobro, ¿cobró, no cobró, o no se sabe?
 *
 * Contexto (incidente del 2026-08-10, Sunmi D3): el backend se reinició a media espera larga,
 * ngrok devolvió 503, la app concluyó "Error en el pago" — y la terminal SÍ había cobrado 8s
 * después. El cajero tocó Reintentar y la tarjeta se cobró dos veces.
 *
 * Regla que codifica esta clase: **un fallo de TRANSPORTE no es un fallo de COBRO.**
 * Sólo el estado durable del server resuelve, y ante la duda se dice que hay duda.
 */
object CardChargeDecision {
    /** La terminal ya quedó libre y la venta sigue en duda. 🔴 Libera el aparato, no la venta: sólo cambia las palabras. Igual en iOS. */
    fun terminalLibreVentaEnDuda(probe: ChargeStatusProbe): Boolean =
        probe is ChargeStatusProbe.Known && probe.status == "TIMED_OUT" &&
            (probe.failureCode == "AUTO_RELEASED" || probe.failureCode == "MANUAL_RELEASE") && probe.outcome == "UNRESOLVED"


    /** El texto que ve el cajero cuando nadie sabe si se cobró. Ni éxito ni fracaso. */
    const val UNDETERMINED_MESSAGE =
        "Estamos confirmando el cobro. No vuelvas a pasar la tarjeta."

    /** Lo que se le dice al resultado tardío cuando la cancelación ya se resolvió sin cargo. */
    const val CANCEL_ALREADY_RESOLVED_MESSAGE = "La cancelación ya se resolvió: no se cobró."

    /** Lo que se le dice cuando ese cobro YA quedó aplicado a esta misma venta. */
    const val CHARGE_ALREADY_APPLIED_MESSAGE = "El cobro ya se aplicó a la venta."

    /**
     * El desenlace que gobierna un resultado TARDÍO del POST, cruzado con lo que ya se supo de esa
     * cancelación en este proceso.
     *
     * 🔴 Un veredicto de «no se cobró» tapa la DUDA, nunca un cobro ACREDITADO. El `paymentId` lo
     * emite el servidor al registrar el Payment: si llega, el dinero salió, y el veredicto sólo
     * significa que se emitió antes de que ese registro existiera. Taparlo dejaría la venta impaga
     * con el cargo encima y al cajero pasando la tarjeta otra vez — el doble cobro es el límite
     * duro del founder, y pesa más que una venta marcada de más (que el arqueo sí ve).
     *
     * La excepción es que ese cobro YA esté aplicado a ESTA venta: ahí no hay dinero perdido de
     * vista, y re-armar la llave sólo obligaría al cajero a resolver algo que ya está resuelto.
     */
    fun staleOutcome(
        resultado: CardChargeOutcome,
        verdictoNoSeCobro: Boolean,
        cobroYaAplicadoAEstaVenta: Boolean,
    ): CardChargeOutcome = when {
        cobroYaAplicadoAEstaVenta -> CardChargeOutcome.NotCharged(CHARGE_ALREADY_APPLIED_MESSAGE)
        resultado is CardChargeOutcome.Charged -> resultado
        verdictoNoSeCobro -> CardChargeOutcome.NotCharged(CANCEL_ALREADY_RESOLVED_MESSAGE, sinCobroNiRechazo = true)
        else -> resultado
    }

    /**
     * Plazo máximo que el POS espera el resultado de la terminal antes de cortar la espera
     * e ir a consultar el estado durable. **Vencerse NO es fracasar**: sólo deja de esperar.
     *
     * 🔴 El número no es libre — tiene que ser MÁS LARGO que la ventana que la terminal tiene
     * a propósito, no más corto:
     *  - el server corta su long-poll a los **300 s** ("La terminal no respondió en 5 minutos");
     *  - este cliente da **310 s** de `readTimeout` porque alguien tiene que llegar físicamente
     *    a pasar la tarjeta y el cliente puede tardar (`.claude/rules/offline-first-y-hub-lan.md`);
     *  - **330 s** deja 20 s de holgura sobre ese 310 s para que la respuesta alcance a viajar.
     *
     * Es un tope de reloj de pared: cubre el caso en que el socket se queda vivo pero mudo
     * (proxy con keep-alive, TCP a medio cerrar) y el `readTimeout` nunca dispara.
     * Acortarlo rompería cobros legítimos, que es peor que el bug que cierra.
     */
    const val WAIT_CEILING_MS = 330_000L

    /** Código con el que el server rechaza CREAR un intento porque la terminal está tomada. */
    const val TERMINAL_BUSY_CODE = "TERMINAL_BUSY"

    /** Frase que hace seguro reintentar: este intento no llegó a la terminal. */
    const val NOT_SENT_NOTICE =
        "Este cobro NO se envió a la terminal, no se cobró nada. Espera a que termine o elige otra terminal."

    /** C1: el alcance del 409 cuando lo que está ocupado es la VENTA, no el aparato (`details.scope`). */
    const val SCOPE_ORDER = "ORDER"

    /**
     * C1 (22-oct): el 409 por ORDEN. La frase de terminal ocupada («elige otra terminal») ahí no aplica: otra terminal
     * recibe el mismo rechazo. Texto IGUAL en iOS (`ORDEN_CON_COBRO_PENDIENTE`).
     */
    const val ORDEN_CON_COBRO_PENDIENTE = "Esta venta tiene un cobro pendiente de confirmar."

    /** C1: el botón de «Terminal ocupada» que abre la revisión del cobro que la ocupa. Texto IGUAL en iOS. */
    const val REVISAR_ESE_COBRO = "Revisar ese cobro"

    /**
     * ¿El server se NEGÓ a crear ESTE intento porque OTRA solicitud ocupa la terminal?
     *
     * Es la única lectura de un 409 que permite concluir sin preguntar: el server sólo lanza
     * `TERMINAL_BUSY` cuando la fila de ESTE `requestId` no existe (si existiera, haría replay
     * de su desenlace, `terminal-payment.service.ts` → `isPrismaUniqueViolation`). Así que nada
     * de este cobro llegó a la terminal y ninguna tarjeta pudo cobrarse con esta llave.
     *
     * Tratarlo como incertidumbre dejaba una llave armada que el GET contestaba con 404 para
     * siempre: la tablet se quedaba en «Cobro sin confirmar» por un cobro que jamás se envió
     * (Testarudo, 2026-09-10: la PAX con el slot tomado bloqueó a la tablet durante horas).
     *
     * 🔴 Lo que lo hace seguro es la CORRELACIÓN, no el código: un `TERMINAL_BUSY` que nombre a
     * ESTA misma solicitud —o que no nombre a nadie (server viejo)— NO alcanza y se conserva la
     * duda. Un cancel tampoco lo cambia: cancelar un intento que nunca se creó no pudo cobrar.
     */
    fun refusedForAnotherRequest(rejection: CreationRejection?, requestId: String): Boolean {
        if (rejection?.code != TERMINAL_BUSY_CODE) return false
        val blocker = rejection.blockingRequestId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return blocker != requestId
    }

    /**
     * Lo que ve el cajero cuando la terminal está tomada: qué la ocupa, cuánto, desde cuándo y
     * desde qué aparato — y, con todas sus letras, que ESTE cobro no se envió. Sin esa frase el
     * cajero no sabe si puede volver a cobrar; con ella, elegir otra terminal es seguro.
     *
     * C1: con `scope = ORDER` lo que está ocupado es la VENTA y se dice eso ([ORDEN_CON_COBRO_PENDIENTE]); la salida es
     * «Revisar ese cobro», no otra terminal.
     */
    fun busyMessage(rejection: CreationRejection, serverMessage: String?): String {
        if (rejection.scope == SCOPE_ORDER) return ORDEN_CON_COBRO_PENDIENTE
        val amountCents = rejection.amountCents
        val head = if (amountCents != null) {
            val minutes = (rejection.ageSeconds ?: 0) / 60
            val since = if (minutes < 1) "hace un momento" else "hace $minutes min"
            val device = rejection.senderDevice?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
            val amount = formatMoneyFromCents(amountCents)
            "Terminal ocupada: otro cobro de $amount $since$device."
        } else {
            serverMessage?.takeIf { it.isNotBlank() }?.trimEnd('.')?.plus(".") ?: "Terminal ocupada por otro cobro."
        }
        return "$head $NOT_SENT_NOTICE"
    }

    /** Emitted commands require status recovery after transport, ambiguous HTTP, or cancellation. */
    fun mustReconcile(ending: ChargeWaitEnding, cancelRequested: Boolean): Boolean = when {
        cancelRequested -> true
        else -> when (ending) {
            is ChargeWaitEnding.Http -> isTransportFailure(ending.code) || ending.code in setOf(400, 404, 409, 422)
            ChargeWaitEnding.NetworkError -> true
            ChargeWaitEnding.CeilingExceeded -> true
        }
    }

    /** Transport classification only; other ambiguous HTTP codes also reconcile above. */
    fun isTransportFailure(httpCode: Int): Boolean = httpCode >= 500 || httpCode == 408

    /** D4: el 412 de D53 («la cuenta cambió mientras se cobraba») y su lápida. */
    const val CODIGO_CUENTA_CAMBIO = "ORDER_BALANCE_CHANGED"
    private const val LAPIDA_CUENTA_CAMBIO = "REJECTED_ORDER_BALANCE_CHANGED"

    /** D4: si el SERVIDOR no dio su texto. */
    const val CUENTA_CAMBIO_RESPALDO = "La cuenta cambió mientras se cobraba. No se cobró la tarjeta."

    /** D53: las lápidas de admisión cuyo texto escribe el SERVIDOR con el saldo (D7 «falta $X» y D53 «la cuenta cambió»). */
    private val LAPIDAS_DE_SALDO = setOf("REJECTED_ORDER_AMOUNT_OVER_BALANCE", "REJECTED_ORDER_BALANCE_CHANGED")

    /** H8: la evidencia con la que la terminal dice que NO inició el cobro (nada llegó al procesador). */
    const val EVIDENCIA_SIN_AUTORIZACION = "PRE_AUTHORIZATION"

    /** hz:15ec4b14:D11: el SERVIDOR la dio por no cobrada sólo porque la terminal no contestó en su ventana. Nadie comprobó que no pasó. */
    const val EVIDENCIA_NADIE_CONTESTO = "NO_EVIDENCE_AFTER_WINDOW"
    /** El título de los dos avisos de ese caso: qué hacer, no «no sabemos». */
    const val NADIE_CONTESTO_TITULO = "Revisa la terminal"
    const val NADIE_CONTESTO_MENSAJE = "Este cobro quedó sin confirmar. Si la terminal dice que se aprobó, no lo cobres otra vez."
    /** Lo mismo del cobro que se fue a «Revisar». Sin punto final: quien lo enseña se lo pone. */
    const val ANTERIOR_SIN_CONFIRMAR = "El cobro anterior quedó sin confirmar. Si la terminal dice que se aprobó, no lo cobres otra vez"

    /** H8: el respaldo cuando la terminal no dijo su motivo. «No inició» no es «rechazado». */
    const val NO_INICIADO_RESPALDO = "La terminal no inició el cobro. No se cobró la tarjeta."

    /**
     * Decide con UNA lectura del estado. `isFinalAttempt` marca la última consulta del ciclo:
     * antes de esa, las respuestas ambiguas sólo piden volver a preguntar.
     *
     * @param mensajeDeLaTerminal H8: el motivo que dio la terminal al NO iniciar el cobro. Viaja en la respuesta del POST;
     *   el GET del estado no lo trae (el servidor sólo expone el mensaje de un rechazo del banco).
     */
    fun decide(probe: ChargeStatusProbe, isFinalAttempt: Boolean, mensajeDeLaTerminal: String? = null): ProbeDecision = when (probe) {
        // 🔴 Un 404 NO prueba que no se haya cobrado, aunque lo parezca. El server crea la
        // fila ANTES de emitir a la terminal, pero entre que el request llega y la fila se
        // escribe corren `validateStaffVenue` y la query de `order.paymentStatus`: si el
        // socket murió con el request ya enviado, esa ventana supera los ~2.5 s del sondeo
        // en un backend cargado o recién arrancado. Y aquí sólo se llega tras un final de
        // transporte, o sea que YA hay duda. Ante la duda se dice que hay duda.
        is ChargeStatusProbe.NotFound ->
            if (isFinalAttempt) {
                ProbeDecision.Resolved(CardChargeOutcome.Undetermined(UNDETERMINED_MESSAGE))
            } else {
                ProbeDecision.KeepPolling
            }

        // No pudimos preguntar. Se insiste; si se acaba el ciclo así, es indeterminado.
        is ChargeStatusProbe.Unreachable ->
            if (isFinalAttempt) {
                ProbeDecision.Resolved(CardChargeOutcome.Undetermined(UNDETERMINED_MESSAGE))
            } else {
                ProbeDecision.KeepPolling
            }

        is ChargeStatusProbe.Known ->
            if (probe.status == "COMPLETED" && !probe.paymentId.isNullOrBlank()) ProbeDecision.Resolved(CardChargeOutcome.Charged(probe.paymentId, probe.receiptAccessKey))
            else if (probe.cancelDisposition == "ACTIVE") ProbeDecision.Resolved(fromTerminalStatus(probe, mensajeDeLaTerminal))
            else if (probe.inProgress) ProbeDecision.KeepPolling
            else ProbeDecision.Resolved(fromTerminalStatus(probe, mensajeDeLaTerminal))
    }

    /** Se agotaron las consultas y la solicitud seguía viva: NUNCA "falló" — pudo estar cobrando. */
    fun exhausted(): CardChargeOutcome = CardChargeOutcome.Undetermined(UNDETERMINED_MESSAGE)

    /**
     * El cajero canceló y el desenlace llegó TARDE. ¿Ese cobro sigue pendiente? 🔴 «Cancelé» no es «no se cobró»: sólo un
     * [CardChargeOutcome.NotCharged] COMPROBADO lo cierra (incidente del 2026-08-10). Desde el 25-sep hay varios pendientes
     * a la vez, así que la decisión es sobre ESTE cobro y nunca pisa a otro.
     */
    fun quedaPendienteTrasDesenlaceTardio(outcome: CardChargeOutcome): Boolean = outcome !is CardChargeOutcome.NotCharged

    private fun fromTerminalStatus(probe: ChargeStatusProbe.Known, mensajeDeLaTerminal: String?): CardChargeOutcome =
        when {
            probe.cancelDisposition == "ACTIVE" -> CardChargeOutcome.Undetermined("El cobro sigue activo. Confirma en la terminal. No vuelvas a pasar la tarjeta.")
            probe.status == "COMPLETED" -> CardChargeOutcome.Undetermined(UNDETERMINED_MESSAGE)
            probe.status == "FAILED" && probe.outcomeEvidence == EVIDENCIA_NADIE_CONTESTO ->
                CardChargeOutcome.NotCharged(NADIE_CONTESTO_MENSAJE, sinCobroNiRechazo = true, nadieContesto = true)
            probe.status == "FAILED" && probe.outcomeEvidence == "OPERATOR_RECONCILED" ->
                CardChargeOutcome.NotCharged("Un cajero confirmó que no se cobró. Puedes volver a cobrar.", sinCobroNiRechazo = true)
            // 🔴 El banco lo rechazó y el SERVIDOR lo supo por el webhook del procesador (AngelPay o Blumon),
            // sin que nadie declarara nada. Lo único accionable para el cajero es que PUEDE volver a cobrar:
            // el genérico de abajo lo deja sin saberlo y ahí es donde vuelve a pasar la tarjeta con miedo.
            probe.status == "FAILED" && probe.outcomeEvidence == "PROCESSOR_DECLINED" ->
                // 🔴 El mensaje del SERVIDOR gana: trae el motivo del banco traducido a nuestras palabras. El
                // texto de abajo es el respaldo para un servidor que todavía no lo manda.
                CardChargeOutcome.NotCharged(
                    probe.errorMessage?.takeIf { it.isNotBlank() }
                        ?: "El banco rechazó el cobro. No se cobró la tarjeta: puedes volver a cobrar.",
                )
            // H8 (26-sep): la terminal no inició nada — no es un rechazo. Se dice SU motivo (QA-1: «Ya hay un pago en proceso
            // en el terminal»), recortado; si no lo dio, el respaldo.
            probe.status == "FAILED" && probe.outcomeEvidence == EVIDENCIA_SIN_AUTORIZACION ->
                CardChargeOutcome.NotCharged(mensajeDeLaTerminal?.trim()?.takeIf { it.isNotEmpty() } ?: NO_INICIADO_RESPALDO)
            // D53 (Codex r1 #3): la lápida de una cuenta que cambió (o del «falta $X» de D7) trae el texto del SERVIDOR: si se perdió
            // la respuesta del 412, la cajera lee lo mismo por la consulta en vez de un «rechazado» que suena al banco.
            // hz:bdd815fd:D4: la de D53 lleva a la salida «la cuenta cambió» (relee y vuelve al carrito), traiga texto o no.
            probe.status == "FAILED" && probe.failureCode == LAPIDA_CUENTA_CAMBIO ->
                CardChargeOutcome.NotCharged(
                    probe.errorMessage?.trim()?.takeIf { it.isNotEmpty() } ?: "El cobro fue rechazado. No se cobró la tarjeta.",
                    cuentaCambio = true,
                )
            probe.status == "FAILED" && probe.failureCode in LAPIDAS_DE_SALDO && !probe.errorMessage.isNullOrBlank() ->
                CardChargeOutcome.NotCharged(probe.errorMessage.trim())
            probe.status == "FAILED" -> CardChargeOutcome.NotCharged(
                "El cobro fue rechazado. No se cobró la tarjeta.",
                cuentaNoCobrable = when (probe.failureCode) {
                    "REJECTED_ORDER_PAID", "REJECTED_ORDER_CANCELLED", "REJECTED_ORDER_NOT_FOUND" -> true
                    else -> false
                },
                cuentaInexistente = probe.failureCode == "REJECTED_ORDER_NOT_FOUND",
                cuentaCancelada = probe.failureCode == "REJECTED_ORDER_CANCELLED",
            )
            probe.status == "CANCELLED" && probe.cancelDisposition == "ACCEPTED" -> CardChargeOutcome.NotCharged("El cobro se canceló. No se cobró la tarjeta.", sinCobroNiRechazo = true)
            // TIMED_OUT, UNKNOWN — y cualquier estado que este cliente no conozca todavía.
            // Adivinar aquí es exactamente el bug: se dice que no se sabe.
            else -> CardChargeOutcome.Undetermined(UNDETERMINED_MESSAGE)
        }
}
