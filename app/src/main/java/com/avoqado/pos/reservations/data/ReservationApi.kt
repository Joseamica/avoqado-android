package com.avoqado.pos.reservations.data

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.pos.presentation.checkout.AnticipoSinUsar
import com.avoqado.pos.pos.presentation.checkout.AnticiposDeHoy
import com.avoqado.pos.pos.presentation.checkout.CuentaConAnticipo
import com.avoqado.pos.reservations.data.model.CancelReservationRequest
import com.avoqado.pos.reservations.data.model.CreateReservationRequest
import com.avoqado.pos.reservations.data.model.ProductStaffContract
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationAvailabilitySlot
import com.avoqado.pos.reservations.data.model.ReservationFilters
import com.avoqado.pos.reservations.data.model.ReservationListResponse
import com.avoqado.pos.reservations.data.model.ReservationSettingsContract
import com.avoqado.pos.reservations.data.model.ReservedTablesContract
import com.avoqado.pos.reservations.data.model.RescheduleRequest
import com.avoqado.pos.reservations.data.model.UndoCheckInRequest
import com.avoqado.pos.reservations.data.model.UndoCheckInResult
import com.avoqado.pos.reservations.data.model.UndoNoShowPlan
import com.avoqado.pos.reservations.data.model.UndoNoShowResult
import com.avoqado.pos.reservations.data.model.UpdateReservationRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import com.avoqado.pos.core.data.network.ContextoDelGerente
import com.avoqado.pos.core.data.network.leerCancelable
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

@Singleton
class ReservationApi @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
    @Named("apiBaseUrl") private val baseUrlProvider: () -> String,
) {
    private val tag = "📅Res"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; isLenient = true }
    private val jsonMedia = "application/json".toMediaType()

    /**
     * D6 · B simplificada: una escritura de una reserva tiene 5 s para conectar y 10 s en total, y se manda una sola vez; su
     * relectura, 5 s en total. Con el SERVIDOR colgado la recepción espera ≈15 s como mucho y nada se reenvía solo.
     * 🔴 Sin `ConnectivityInterceptor` (Codex A2 #9): la bandera compartida de «sin conexión» es de la caja, y una reserva lenta
     * no la baja. Tampoco llevan la marca de `RendirseRapido` (Codex A1 #5).
     */
    private val clienteDeEscritura by lazy { conPlazo(totalSeg = 10) }
    private val clienteDeRelectura by lazy { conPlazo(totalSeg = 5) }

    /** hz:0e9fdf20:D23: el SERVIDOR espera a WhatsApp (10 s) o a que Stripe cierre la liga (15 s) antes de contestar. */
    private val clienteDelAnticipo by lazy { conPlazo(totalSeg = ReservationRepository.PLAZO_DEL_ANTICIPO_MS / 1000) }

    /** El de las escrituras, sin tope total: el PIN de un gerente se pide DENTRO de la llamada y puede tardar 2 min. 10 s sin un byte sí la cortan. */
    private val clienteQueEsperaAlGerente by lazy { clienteDeEscritura.newBuilder().callTimeout(0, java.util.concurrent.TimeUnit.SECONDS).build() }

    /** hz:0e9fdf20:D24: el del anticipo, si además hace falta el PIN de un gerente. */
    private val clienteDelAnticipoConGerente by lazy { clienteDelAnticipo.newBuilder().callTimeout(0, java.util.concurrent.TimeUnit.SECONDS).build() }

    private fun conPlazo(totalSeg: Long): OkHttpClient = client.newBuilder()
        .apply { interceptors().removeAll { it is com.avoqado.pos.core.data.network.ConnectivityInterceptor } }
        .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(totalSeg, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(totalSeg, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(totalSeg, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    /** [venueId] para lo que es de OTRA sucursal (un aviso de la franja); si no, la de la sesión. */
    private fun base(venueId: String? = null): String? {
        val v = venueId ?: secureStorage.venueId ?: return null
        return "${baseUrlProvider()}/dashboard/venues/$v/reservations"
    }

    /**
     * Slots REALMENTE reservables del día (el server aplica horario de
     * operación, intervalo, pacing y aviso mínimo). El picker de Crear cita
     * los consume para no ofrecer horas imposibles.
     */
    suspend fun availability(
        date: String,
        durationMin: Int?,
        productId: String? = null,
        staffId: String? = null,
        includeFull: Boolean = false,
        windowSemantics: String? = null,
    ): Result<List<ReservationAvailabilitySlot>> = call {
        val params = buildList {
            add("date=$date")
            durationMin?.let { add("duration=$it") }
            productId?.let {
                add("productId=$it")
                if (windowSemantics == "base") add("productIds=$it")
            }
            staffId?.let { add("staffId=$it") }
            if (includeFull) add("includeFull=true")
            windowSemantics?.let { add("windowSemantics=$it") }
        }.joinToString("&")
        Request.Builder().url("${base() ?: error("No venue")}/availability?$params").get().build()
    }.mapCatching { body ->
        val obj = json.parseToJsonElement(body) as? JsonObject ?: error("Unexpected availability shape")
        val arr = obj["slots"] as? JsonArray ?: error("Unexpected availability shape")
        json.decodeFromJsonElement(ListSerializer(ReservationAvailabilitySlot.serializer()), arr)
    }

    /**
     * hz:dfe25992:D27: las mesas que otra reserva necesita en ese rato exacto. Al editar basta [reservationId]: el rato es el suyo y ella
     * no cuenta. Sin [durationMin], lo que el negocio aparta por omisión.
     */
    suspend fun reservedTables(
        startsAt: String,
        durationMin: Int?,
        productId: String?,
        reservationId: String?,
    ): Result<ReservedTablesContract> = call(cancelable = true, cliente = clienteDeEscritura) { // 10 s en total, y se corta si cambia la hora
        val params = if (reservationId != null) "reservationId=$reservationId" else listOfNotNull(
            "startsAt=$startsAt",
            durationMin?.let { "duration=$it" },
            productId?.let { "productId=$it" },
        ).joinToString("&")
        Request.Builder().url("${base() ?: error("No venue")}/reserved-tables?$params").get().build()
    }.mapCatching { json.decodeFromString(ReservedTablesContract.serializer(), it) }

    suspend fun settings(): Result<ReservationSettingsContract> = call(cancelable = true) {
        Request.Builder().url("${base() ?: error("No venue")}/settings").get().build()
    }.mapCatching { json.decodeFromString(ReservationSettingsContract.serializer(), it) }

    /**
     * hz:d3f49dab:D1 · «Activar reservas»: el Calendario sale en TODAS las cajas de la sucursal. Pide `reservations:configure`. Repetirlo
     * deja lo mismo, así que no lleva llave.
     */
    suspend fun ponerCalendarioEnLasCajas(): Result<Unit> = escribir(null, clienteQueEsperaAlGerente) {
        Request.Builder().url("${base() ?: error("No venue")}/settings").put("""{"calendarInPos":true}""".toByteArray().toRequestBody(jsonMedia))
            .tag(ContextoDelGerente::class.java, ContextoDelGerente("Activar reservas en todas las cajas de esta sucursal"))
    }.map { }

    suspend fun productStaff(productId: String): Result<ProductStaffContract> = call {
        Request.Builder().url("${base() ?: error("No venue")}/products/$productId/staff").get().build()
    }.mapCatching { json.decodeFromString(ProductStaffContract.serializer(), it) }

    suspend fun list(filters: ReservationFilters, background: Boolean = false): Result<ReservationListResponse> = call(background) {
        val url = "${base() ?: error("No venue")}?${filters.toQueryString()}"
        Request.Builder().url(url).get().build()
    }.mapCatching { json.decodeFromString(ReservationListResponse.serializer(), it) }

    suspend fun calendar(
        dateFrom: String,
        dateTo: String,
        groupBy: String? = null,
        background: Boolean = false,
        /** D26: la marca de la carga del Calendario (reservas + clases comparten UN PIN de gerente). */
        rafaga: String? = null,
        todosLosEstados: Boolean = false,
    ): Result<List<Reservation>> = call(background, cancelable = true) {
        val params = buildList {
            add("dateFrom=$dateFrom"); add("dateTo=$dateTo")
            // hz:0e9fdf20:D4: sin esto no trae la cancelada, la terminada ni la que no vino. Desde media semana pesa el doble: sólo si se van a ver.
            if (todosLosEstados) add("allStatuses=1")
            groupBy?.let { add("groupBy=$it") }
        }.joinToString("&")
        Request.Builder().url("${base() ?: error("No venue")}/calendar?$params").get()
            .apply { if (rafaga != null) header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.RAFAGA_HEADER, rafaga) }
            .build()
    }.mapCatching { body ->
        val element = json.parseToJsonElement(body)
        when (element) {
            is JsonArray -> json.decodeFromJsonElement(ListSerializer(Reservation.serializer()), element)
            is JsonObject -> {
                val arr = element["reservations"] ?: element["data"]
                    ?: error("Unexpected calendar response shape")
                json.decodeFromJsonElement(ListSerializer(Reservation.serializer()), arr)
            }
            else -> error("Unexpected calendar response shape: $body")
        }
    }

    /** [venueId]: la sucursal de un aviso de la franja (null = la de la sesión). */
    suspend fun get(id: String, venueId: String? = null, background: Boolean = false): Result<Reservation> = call(background) {
        Request.Builder().url("${base(venueId) ?: error("No venue")}/$id").get().build()
    }.mapCatching { json.decodeFromString(Reservation.serializer(), it) }

    /** D6: relee la reserva tras no saber si se guardó. Sola (sin el PIN de gerente en un 403), con su plazo corto y cancelable. */
    suspend fun releer(id: String): Result<Reservation> = call(background = true, cancelable = true, cliente = clienteDeRelectura) {
        Request.Builder().url("${base() ?: error("No venue")}/$id").get().build()
    }.mapCatching { json.decodeFromString(Reservation.serializer(), it) }

    /** El nombre de una clienta registrada, para la fila vieja que sólo guardó su `customerId` (Codex A2 #7). */
    suspend fun cliente(customerId: String): Result<com.avoqado.pos.reservations.data.model.CustomerLite> =
        call(background = true, cancelable = true, cliente = clienteDeRelectura) {
            Request.Builder().url("${baseUrlProvider()}/dashboard/venues/${secureStorage.venueId ?: error("No venue")}/customers/$customerId").get().build()
        }.mapCatching { json.decodeFromString(com.avoqado.pos.reservations.data.model.CustomerLite.serializer(), it) }

    /**
     * hz:0e9fdf20:D1: las citas de HOY de este cliente, para avisar en la caja: los anticipos que nadie ha usado y las cuentas que ya lo
     * descuentan (`accounts`; un SERVIDOR anterior no lo trae). De fondo (un 403 no abre el PIN de gerente) y con 5 s en total. Lo que
     * no se puede leer (sin su monto o su hora) se salta: lo demás sí se avisa.
     */
    suspend fun unusedDeposits(customerId: String): Result<AnticiposDeHoy> =
        call(background = true, cancelable = true, cliente = clienteDeRelectura) {
            Request.Builder().url("${baseUrlProvider()}/mobile/venues/${secureStorage.venueId ?: error("No venue")}/customers/$customerId/unused-deposits").get().build()
        }.mapCatching { body ->
            val respuesta = json.parseToJsonElement(body).jsonObject
            fun <T> legibles(lista: JsonArray, tipo: KSerializer<T>, sirve: (T) -> Boolean) =
                lista.mapNotNull { uno -> runCatching { json.decodeFromJsonElement(tipo, uno) }.getOrNull()?.takeIf(sirve) }
            AnticiposDeHoy(
                sinUsar = legibles(respuesta.getValue("deposits").jsonArray, AnticipoSinUsar.serializer()) {
                    it.amount.toBigDecimalOrNull() != null && VenueDateTimeFormatter.parseIso(it.startsAt) != null
                },
                cuentas = legibles(respuesta["accounts"] as? JsonArray ?: JsonArray(emptyList()), CuentaConAnticipo.serializer()) {
                    it.remaining.toBigDecimalOrNull() != null && VenueDateTimeFormatter.parseIso(it.startsAt) != null
                },
            )
        }

    // MARK: - D6 · B: las 8 escrituras llevan la llave del toque ([llave] → `Idempotency-Key`). Con la misma llave, el SERVIDOR
    // aplica una sola vez y repite la primera respuesta. Sin llave (null) va como siempre.

    suspend fun confirm(id: String, llave: String? = null) = stateTransition(id, "confirm", llave)
    /** [contestaElAnticipo]: sale de «¿Qué pasó en la caja?». La barra de botones manda el cuerpo vacío de siempre. */
    suspend fun checkIn(id: String, llave: String? = null, contestaElAnticipo: Boolean = false) =
        stateTransition(id, "check-in", llave, contestaElAnticipo)
    /**
     * «Deshacer llegada»: la reserva como quedó, con `outcome` como en la llegada y el folio de la cuenta cancelada con ella.
     * Sin llave a propósito: con ella el SERVIDOR repetiría «deshecha» aunque la clienta ya hubiera vuelto a llegar; la hora de la
     * llegada ([UndoCheckInRequest.expectedCheckedInAt]) ya impide deshacer dos veces. [contexto]: lo que lee el gerente al poner su PIN.
     */
    suspend fun undoCheckIn(id: String, body: UndoCheckInRequest, contexto: String): Result<Reservation> = escribir(null, clienteQueEsperaAlGerente) {
        val payload = json.encodeToString(UndoCheckInRequest.serializer(), body).toRequestBody(jsonMedia)
        Request.Builder().url("${base() ?: error("No venue")}/$id/check-in/undo").post(payload)
            .tag(ContextoDelGerente::class.java, ContextoDelGerente(contexto))
    }.mapCatching {
        val r = json.decodeFromString(UndoCheckInResult.serializer(), it)
        r.reservation.copy(
            outcome = if (r.outcome == "ALREADY_UNDONE") "already" else "applied",
            cuentaCancelada = r.cancelledOrder?.orderNumber,
        )
    }

    suspend fun complete(id: String, llave: String? = null) = stateTransition(id, "complete", llave)
    /**
     * [deposit]: qué se hace con lo que ya pagó (`REFUND` o `KEEP`). Sin permiso de cancelar, el SERVIDOR contesta 200 y no lo guarda.
     * [expectedStartsAt]: la hora de la cita que se decidió; si la movieron, contesta 409 y no toca nada.
     */
    suspend fun noShow(
        id: String, llave: String? = null, contestaElAnticipo: Boolean = false, deposit: String? = null, expectedStartsAt: String? = null,
    ) = stateTransition(id, "no-show", llave, contestaElAnticipo, deposit, expectedStartsAt)

    /** «Le cobramos sólo lo que faltaba»: la caja ya lo tomó en cuenta. */
    suspend fun depositSettled(id: String, llave: String? = null): Result<Reservation> =
        transicion(id, "deposit-request/settled", llave).mapCatching { json.decodeFromString(ReservaAdentro.serializer(), it).reservation }

    /**
     * «Le cobramos todo»: se devuelve. Un 200 no dice que el banco aceptó: eso lo dice `refundStatus`. Con [contestaElAnticipo] en false es
     * «Se le devuelven» de una cancelada, y ahí sí se le escribe al cliente.
     */
    suspend fun depositRefund(id: String, llave: String? = null, contestaElAnticipo: Boolean = true): Result<Reservation> =
        transicion(id, "deposit-request/refund", llave, contestaElAnticipo)
            .mapCatching { json.decodeFromString(ReservaAdentro.serializer(), it).reservation }

    /** «El negocio se los queda». */
    suspend fun depositKeep(id: String, llave: String? = null): Result<Reservation> =
        transicion(id, "deposit-request/keep", llave).mapCatching { json.decodeFromString(ReservaAdentro.serializer(), it).reservation }

    @Serializable
    private data class ReservaAdentro(val reservation: Reservation)

    /** La ficha como quedó, y si la liga salió por WhatsApp: SENT · NOT_SENT (no se pidió) · FAILED · NO_PHONE. */
    @Serializable
    data class AnticipoPedido(val reservation: Reservation, val whatsapp: String? = null)

    /** Cómo quedó la cita, con la hora en que salió. Null si el SERVIDOR no la pudo releer: el mensaje ya se mandó. */
    @Serializable
    data class LigaMandada(val whatsapp: String? = null, val reservation: Reservation? = null)

    /** hz:0e9fdf20:D23 · «Pedir anticipo». [amount] en pesos. */
    suspend fun requestDeposit(id: String, amount: String, porWhatsApp: Boolean, llave: String? = null): Result<AnticipoPedido> =
        escribir(llave, clienteDelAnticipo) {
            val cuerpo = buildJsonObject {
                put("amount", JsonPrimitive(amount.toBigDecimal()))
                put("sendWhatsApp", JsonPrimitive(porWhatsApp))
            }.toString()
            Request.Builder().url("${base() ?: error("No venue")}/$id/deposit-request").post(cuerpo.toByteArray().toRequestBody(jsonMedia))
        }.mapCatching { json.decodeFromString(AnticipoPedido.serializer(), it) }

    /** «Volver a mandar»: la misma liga, por WhatsApp. Contesta lo mismo que [AnticipoPedido.whatsapp]. */
    suspend fun sendDepositLink(id: String, llave: String? = null, pedidoEl: String? = null): Result<LigaMandada> = escribir(llave, clienteDelAnticipo) {
        Request.Builder().url("${base() ?: error("No venue")}/$id/deposit-request/send").post(elQueSeVio(pedidoEl))
    }.mapCatching { json.decodeFromString(LigaMandada.serializer(), it) }

    /** «Quitar anticipo»: la liga deja de servir. */
    suspend fun removeDepositRequest(id: String, llave: String? = null, pedidoEl: String? = null): Result<Reservation> = escribir(llave, clienteDelAnticipo) {
        Request.Builder().url("${base() ?: error("No venue")}/$id/deposit-request").delete(elQueSeVio(pedidoEl))
    }.mapCatching { json.decodeFromString(ReservaAdentro.serializer(), it).reservation }

    /** hz:0e9fdf20:D24 · Lo dejó en la caja. [pedidoEl]: el que enseñaba la ficha, o null si no había ninguno. Puede vencer su liga: espera a Stripe. */
    suspend fun receiveDeposit(id: String, amount: String, enLaCaja: EnLaCaja, pedidoEl: String?, llave: String? = null): Result<Reservation> =
        enCaja(id, "received", llave, enLaCaja) {
            put("amount", JsonPrimitive(amount.toBigDecimal()))
            put("expectedRequestedAt", JsonPrimitive(pedidoEl))
        }

    /** Se le devuelve de la caja. Un 200 es «entrégalo ahora»: quien llega segundo recibe un 409 que dice quién lo devolvió. */
    suspend fun payBackDeposit(id: String, enLaCaja: EnLaCaja, contestaElAnticipo: Boolean, contexto: String, llave: String? = null): Result<Reservation> =
        enCaja(id, "pay-back", llave, enLaCaja, contexto) { if (contestaElAnticipo) put("answersDepositQuestion", JsonPrimitive(true)) }

    private suspend fun enCaja(
        id: String, que: String, llave: String?, enLaCaja: EnLaCaja,
        /** Lo que lee el gerente al poner su PIN. */
        contexto: String? = null,
        mas: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ): Result<Reservation> = escribir(llave, clienteDelAnticipoConGerente) {
        val cuerpo = buildJsonObject {
            put("paidWith", JsonPrimitive(enLaCaja.paidWith))
            enLaCaja.cashSessionId?.let { put("cashSessionId", JsonPrimitive(it)) }
            mas()
        }.toString()
        Request.Builder().url("${base() ?: error("No venue")}/$id/deposit-request/$que").post(cuerpo.toByteArray().toRequestBody(jsonMedia))
            .apply { contexto?.let { tag(ContextoDelGerente::class.java, ContextoDelGerente(it)) } }
    }.conSuMovimiento()

    /**
     * ¿Quedó registrado ese toque ([intento], su llave)? Sólo pregunta. 409 [INTENTO_DESCARTADO]: no había quedado, y el SERVIDOR lo descartó:
     * tampoco puede quedar después.
     */
    suspend fun comoQuedoEnLaCaja(id: String, recibio: Boolean, intento: String): Result<Reservation> = escribir(null) {
        val cuerpo = buildJsonObject {
            put("movement", JsonPrimitive(if (recibio) "RECEIVED" else "PAID_BACK"))
            put("attemptKey", JsonPrimitive(intento))
        }.toString()
        Request.Builder().url("${base() ?: error("No venue")}/$id/deposit-request/attempt-outcome").post(cuerpo.toByteArray().toRequestBody(jsonMedia))
    }.conSuMovimiento()

    private fun Result<String>.conSuMovimiento() = mapCatching {
        val leida = json.decodeFromString(DineroEnLaCaja.serializer(), it)
        leida.reservation.copy(movimientoDeCaja = leida.cashEvent)
    }

    /** [paidWith]: CASH o TRANSFER. [cashSessionId]: la caja abierta que se vio, como la conoce el SERVIDOR; sólo con efectivo. */
    data class EnLaCaja(val paidWith: String, val cashSessionId: String? = null)

    @Serializable
    private data class DineroEnLaCaja(val reservation: Reservation, val cashEvent: JsonObject? = null)

    /** Cuándo se pidió el anticipo que enseñaba la ficha: si ya es otro, el SERVIDOR contesta 409 y no lo toca. */
    private fun elQueSeVio(pedidoEl: String?) = buildJsonObject {
        pedidoEl?.let { put("expectedRequestedAt", JsonPrimitive(it)) }
    }.toString().toByteArray().toRequestBody(jsonMedia)

    suspend fun reschedule(id: String, body: RescheduleRequest, llave: String? = null): Result<Reservation> = escribir(llave) {
        val payload = json.encodeToString(RescheduleRequest.serializer(), body).toRequestBody(jsonMedia)
        Request.Builder().url("${base() ?: error("No venue")}/$id/reschedule").post(payload)
    }.mapCatching { json.decodeFromString(Reservation.serializer(), it) }

    /** La reserva como quedó, o null si la respuesta no se pudo leer: la cancelación ya quedó, así que nunca es un error. */
    suspend fun cancel(id: String, body: CancelReservationRequest, llave: String? = null): Result<Reservation?> = escribir(llave) {
        val payload = json.encodeToString(CancelReservationRequest.serializer(), body).toRequestBody(jsonMedia)
        Request.Builder().url("${base() ?: error("No venue")}/$id").delete(payload)
    }.map { runCatching { json.decodeFromString(Reservation.serializer(), it) }.getOrNull() }

    suspend fun create(body: CreateReservationRequest, llave: String? = null): Result<Reservation> = escribir(llave) {
        val payload = json.encodeToString(CreateReservationRequest.serializer(), body).toRequestBody(jsonMedia)
        Request.Builder().url(base() ?: error("No venue")).post(payload)
    }.mapCatching { json.decodeFromString(Reservation.serializer(), it) }

    suspend fun update(id: String, body: UpdateReservationRequest, llave: String? = null): Result<Reservation> = escribir(llave) {
        val payload = json.encodeToString(UpdateReservationRequest.serializer(), body).toRequestBody(jsonMedia)
        Request.Builder().url("${base() ?: error("No venue")}/$id").put(payload)
    }.mapCatching { json.decodeFromString(Reservation.serializer(), it) }

    private suspend inline fun escribir(
        llave: String?,
        cliente: OkHttpClient = clienteDeEscritura,
        crossinline builder: () -> Request.Builder,
    ): Result<String> =
        // Cancelable (Codex A3 #7): el tope del repositorio la corta aunque esté renovando la sesión; sin saber si llegó, la
        // respuesta es dudosa y la llave se queda para el siguiente toque.
        call(cancelable = true, cliente = cliente) { builder().apply { if (llave != null) header("Idempotency-Key", llave) }.build() }

    // MARK: - D4 · «Sí llegó» (deshacer un «No asistió»). El `x-device-platform` lo pone el cliente compartido.

    /**
     * Lo que se revertiría, sin tocar nada. 409 `NO_SHOW_UNDO_PASS_BOOKING` / `NO_SHOW_UNDO_NOT_APPLICABLE`.
     * [venueId] en las tres de «Sí llegó»: la sucursal del aviso de la franja (null = la de la sesión).
     */
    suspend fun previewUndoNoShow(id: String, venueId: String? = null): Result<UndoNoShowPlan> = call {
        Request.Builder().url("${base(venueId) ?: error("No venue")}/$id/no-show/undo").get().build()
    }.mapCatching { body ->
        val plan = json.parseToJsonElement(body).jsonObject["plan"] ?: error("Respuesta sin plan")
        json.decodeFromJsonElement(UndoNoShowPlan.serializer(), plan)
    }

    suspend fun undoNoShow(id: String, reason: String? = null, venueId: String? = null): Result<UndoNoShowResult> = call {
        val payload = buildJsonObject { reason?.let { put("reason", JsonPrimitive(it)) } }
        Request.Builder().url("${base(venueId) ?: error("No venue")}/$id/no-show/undo")
            .post(json.encodeToString(JsonObject.serializer(), payload).toRequestBody(jsonMedia)).build()
    }.mapCatching { json.decodeFromString(UndoNoShowResult.serializer(), it) }

    /** «Marcar resuelto» del pendiente. Devuelve `resolvedAt` (idempotente: si ya estaba resuelto, el de entonces). */
    suspend fun resolveNoShowCorrection(id: String, note: String? = null, venueId: String? = null): Result<String?> = call {
        val payload = buildJsonObject { note?.let { put("note", JsonPrimitive(it)) } }
        Request.Builder().url("${base(venueId) ?: error("No venue")}/$id/no-show/undo/resolve")
            .post(json.encodeToString(JsonObject.serializer(), payload).toRequestBody(jsonMedia)).build()
    }.mapCatching { json.parseToJsonElement(it).jsonObject["resolvedAt"]?.jsonPrimitive?.contentOrNull }

    private suspend fun stateTransition(
        id: String, action: String, llave: String?, contestaElAnticipo: Boolean = false, deposit: String? = null, expectedStartsAt: String? = null,
    ): Result<Reservation> =
        transicion(id, action, llave, contestaElAnticipo, deposit, expectedStartsAt).mapCatching { json.decodeFromString(Reservation.serializer(), it) }

    private suspend fun transicion(
        id: String, action: String, llave: String?, contestaElAnticipo: Boolean = false, deposit: String? = null, expectedStartsAt: String? = null,
    ): Result<String> = escribir(llave) {
        val cuerpo = buildJsonObject {
            if (contestaElAnticipo) put("answersDepositQuestion", JsonPrimitive(true))
            deposit?.let { put("deposit", JsonPrimitive(it)) }
            expectedStartsAt?.let { put("expectedStartsAt", JsonPrimitive(it)) }
        }.takeIf { it.isNotEmpty() }?.toString().orEmpty() // sin nada que decir va vacío, como siempre
        Request.Builder().url("${base() ?: error("No venue")}/$id/$action").post(cuerpo.toByteArray().toRequestBody(jsonMedia))
    }

    /**
     * @param background la petición corre SOLA (carga inicial de una pantalla, el
     * tick de 30 s, la recarga tras un cambio ajeno, la relectura tras una respuesta dudosa).
     * Nadie la pidió, así que su 403 no puede saltar como modal encima de lo que
     * el usuario esté haciendo — la pantalla ya tiene su error en línea y los
     * reintentos ya tienen su cuarentena.
     */
    private suspend inline fun call(
        background: Boolean = false,
        /**
         * D26: la petición se corta DE VERDAD si se cancela la corrutina (`leerCancelable`, como Informes desde D22): una
         * carga reemplazada del Calendario ya no abre ni sostiene el PIN de gerente. D6: también las escrituras con llave,
         * para que su tope sea real (cortada a medias es una respuesta dudosa, y la llave la repite sin duplicar).
         */
        cancelable: Boolean = false,
        /** D6: el de las escrituras o la relectura de una reserva, con su plazo propio. */
        cliente: OkHttpClient = client,
        crossinline buildRequest: () -> Request,
    ): Result<String> = runCatching {
        val req = buildRequest().newBuilder().apply {
            if (background) header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER, "1")
        }.build()
        val (code, body) = if (cancelable) {
            cliente.leerCancelable(req)
        } else {
            withContext(Dispatchers.IO) {
                cliente.newCall(req).execute().use { it.code to (it.body?.string() ?: "") }
            }
        }
        if (code in 200..299) {
            body
        } else {
            Log.e(tag, "${req.method} ${req.url} -> $code: ${body.take(300)}")
            throw reservationApiException(code, body)
        }
    }
}

class ReservationApiException(
    val status: Int,
    override val message: String,
    val code: String? = null,
    val preview: String? = null,
    /** hz:fa9494ad:D9: la cita que ya existe, en el 409 POSSIBLE_DUPLICATE_RESERVATION. */
    val existing: CitaQueYaExiste? = null,
    /** hz:d4b40380:D7: el permiso que faltó, si el «no» es de `checkPermission` (sólo ése lo trae). */
    val required: String? = null,
    /** ¿El SERVIDOR ofrece el PIN de gerente para ese permiso? Lo mismo que lee `ForbiddenInterceptor`. */
    val overridable: Boolean = false,
    /** hz:4088e050:D6: el horario que tiene hoy la reserva, en el 409 APPOINTMENT_TIME_CHANGED. */
    val horarioDeHoy: HorarioDeHoy? = null,
    /** hz:c4dc4b15:D3: cuánto dura hoy el servicio, en el 409 APPOINTMENT_WINDOW_CHANGED. */
    val duracionCorrecta: Int? = null,
) : Exception(message)

/** [updatedAt]: de cuándo es, para no ponerlo sobre una lectura más nueva. */
data class HorarioDeHoy(val startsAt: String, val endsAt: String, val updatedAt: String)

/** hz:fa9494ad:D9: la cita activa de la misma persona, a la misma hora y con el mismo servicio. */
data class CitaQueYaExiste(val id: String, val confirmationCode: String, val startsAt: String, val nombre: String?)

private fun reservationApiException(status: Int, body: String): ReservationApiException {
    val payload = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
    val details = payload?.get("details") as? JsonObject
    val previewElement = details?.get("preview")
    val preview = when (previewElement) {
        is kotlinx.serialization.json.JsonPrimitive -> previewElement.contentOrNull
        is JsonObject -> {
            val occupancy = previewElement["occupancy"]?.jsonPrimitive?.intOrNull
            val limit = previewElement["limit"]?.jsonPrimitive?.intOrNull
            if (occupancy != null && limit != null) "$occupancy de $limit" else null
        }
        else -> null
    }
    return ReservationApiException(
        status = status,
        message = apiErrorMessage(status, body),
        // D6 · B: los avisos de la llave (`IDEMPOTENCY_IN_FLIGHT`, `…_REUSED_WITH_DIFFERENT_BODY`) vienen en `error`, sin `code`.
        code = payload?.get("code")?.jsonPrimitive?.contentOrNull
            ?: (payload?.get("error") as? JsonPrimitive)?.contentOrNull?.takeIf { it.startsWith("IDEMPOTENCY_") },
        preview = preview,
        horarioDeHoy = listOf("startsAt", "endsAt", "updatedAt").mapNotNull { (details?.get(it) as? JsonPrimitive)?.contentOrNull }
            .takeIf { it.size == 3 }?.let { (inicio, fin, desde) -> HorarioDeHoy(inicio, fin, desde) },
        existing = (details?.get("existing") as? JsonObject)?.let { e ->
            val id = e["id"]?.jsonPrimitive?.contentOrNull
            val folio = e["confirmationCode"]?.jsonPrimitive?.contentOrNull
            val startsAt = e["startsAt"]?.jsonPrimitive?.contentOrNull
            if (id != null && folio != null && startsAt != null) {
                CitaQueYaExiste(id, folio, startsAt, e["nombre"]?.jsonPrimitive?.contentOrNull)
            } else {
                null
            }
        },
        duracionCorrecta = (details?.get("expectedBaseDurationMin") as? JsonPrimitive)?.intOrNull,
        required = (payload?.get("required") as? JsonPrimitive)?.contentOrNull,
        overridable = (payload?.get("overridable") as? JsonPrimitive)?.booleanOrNull == true,
    )
}
