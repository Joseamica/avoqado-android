package com.avoqado.pos.payment.data

import kotlinx.serialization.json.*
import java.math.BigDecimal

enum class CanalDelCobro { ORDER, FAST, ACK }

/**
 * hz:14c40593:D4 (A10): lo que la CAJERA vio que debía la cuenta ANTES de su cobro y la versión de esa MISMA lectura. Con las dos el
 * SERVIDOR sabe si ese efectivo ya contaba con lo que otra tablet separó.
 */
data class LoQueVio(val saldoCents: Int, val version: Int?)

/** Evidencia local del importe elegido; no es prueba servidor del precio antiguo (Q16). */
data class CapturaDelCobro(
    val venueId: String, val key: String, val orderId: String? = null,
    val amountCents: Int, val tipCents: Int, val splitType: String? = null,
    val method: String? = null, val tenderTypeId: String? = null, val tenderRevision: Int? = null,
    val cashTenderedCents: Int? = null, val changeCents: Int? = null,
    val customerId: String? = null, val localOrderId: String? = null, val version: Int = 1,
    val orderRequestJson: String? = null, val intentoPayloadJson: String? = null,
    /** hz:f0195707:D2: quien recomendó, sólo en un cobro rápido (en los demás viaja en la orden). Null en capturas viejas. */
    val referralCode: String? = null,
    /** Mesa cobrada sin red (19-oct): el saldo que el aparato esperaba DESPUÉS de este cobro. Null en capturas viejas. */
    val restanteEsperadoCents: Int? = null,
    /** Codex r2/r3 (19-oct): 1¢ por componente de combo de las rondas sin red de la mesa (un combo redondea distinto); 0 lo demás. */
    val toleranciaCents: Int? = null,
    /**
     * 🔴 D2 v7 (24-oct, mismo nombre que iOS): `true` = el apartado lo guardó la app que, si nadie lo resuelve, lo da por COBRADO
     * (`CashPaymentRepository.darPorCobradasLasAbandonadas`). Null en capturas viejas: las filas «sin confirmar» que la app de antes
     * dejó al soltar un rechazo NO se tocan (su billete pudo devolverse o la venta pudo cobrarse con otra llave). No es evidencia del
     * cobro: `evaluar` no lo compara. `version` no cambia (se valida estricto `== 1`).
     */
    val daPorCobradaAlAbandonar: Boolean? = null,
    /**
     * Codex r11 #1: la hora del PRIMER intento de este cobro (epoch ms del aparato). La captura es la primera y manda: un reintento con la
     * misma llave reescribe el `createdAt` de la fila, no esto. Con ella la gemela del servidor de un intento anterior se reconoce
     * (`SalidaDelApartado`). Null en capturas viejas: se usa el `createdAt`. No es evidencia del cobro: `evaluar` no la compara.
     * Mismo nombre que en iOS (`primeraCapturaEn`).
     */
    val primeraCapturaEn: Long? = null,
    /**
     * D15 (QA de WINDOWS, 25-oct): los ids de las ventas DEL SERVIDOR que la caja ya traía al apartar este cobro (la primera captura
     * manda). Existían antes de su POST: no pueden ser su gemela (`SalidaDelApartado`), aunque coincidan importe y hora. Null en capturas
     * viejas: como antes. No es evidencia del cobro: `evaluar` no la compara. Mismo nombre que en iOS.
     */
    val ventasYaEnLaCaja: List<String>? = null,
    /**
     * Codex POS r2 #1: el cambio que se ENSEÑÓ antes de confirmar cuando la fila nace ya con el definitivo (orden nueva con cupón o
     * premio). Campo propio: [changeCents] sigue siendo el de la fila, así la consulta por llave y la revisión no lo excluyen. Sólo
     * alimenta el aviso «CAMBIO»; no es evidencia del cobro: `evaluar` no lo compara. Null = el mismo que [changeCents].
     */
    val cambioEnsenadoCents: Int? = null,
    /** Viaja en el reenvío de `/pay`; no es evidencia del cobro: `evaluar` no lo compara. Null = no hubo lectura, o captura vieja. */
    val loQueVio: LoQueVio? = null,
    /**
     * hz:45c542ef:D4: quién estaba en la pantalla al cobrar, que no siempre es de quien es la venta (`staffId` de la fila). Al reenviar, el cobro
     * sale con la sesión de esa persona si la conserva en esta caja. No es evidencia del cobro: `evaluar` no lo compara. Null = captura vieja.
     */
    val operadorId: String? = null,
    /**
     * hz:15ec4b14:D11: la tarjeta de esta MISMA venta que nadie sabía si había pasado al recibir este cobro. Viaja en el reenvío; no es
     * evidencia del cobro: `evaluar` no la compara. Null = no había, o captura vieja.
     */
    val tarjetaPorConfirmar: String? = null,
)

data class EvaluacionDelCobro(
    val aplicado: Boolean, val motivo: String?, val resultadoJson: String?,
    val camposDiferentes: List<String> = emptyList(), val camposNoComprobados: List<String> = emptyList(),
)

object ConciliacionDelCobro {
    const val DIFERENCIA = "DIFERENCIA_DE_COBRO"
    const val RESULTADO_NO_COMPROBADO = "RESULTADO_NO_COMPROBADO"
    const val CAPTURA_SIN_EVIDENCIA = "CAPTURA_SIN_EVIDENCIA"
    const val PRICE_PROOF_PENDING = "PRICE_PROOF_PENDING"

    /**
     * hz:d4a69b04:D1: la espera de precio se suelta sola preguntando al SERVIDOR por el PEDIDO de la venta (`recuperarOrdenRetenidaQ16`), y el
     * cobro de una cuenta que ya existía no tiene por cuál preguntar: no detiene a sus rondas ni frena «Cambiar usuario». Sólo se suelta si
     * el aparato sabe qué id le dio el SERVIDOR a su cuenta (hz:2218efb2:D3, `PaymentSyncService.pasarCobrosDeMesaASuCuenta`).
     */
    fun esperaPrecioParaSiempre(fila: com.avoqado.pos.core.data.local.database.PendingPaymentEntity): Boolean =
        fila.q15Reason == PRICE_PROOF_PENDING && esDeCuentaQueYaExistia(fila)

    /** El cobro no crea ninguna orden: no lleva pedido, o (una parte de la mesa dividida) lleva uno que nadie mandó. */
    fun esDeCuentaQueYaExistia(fila: com.avoqado.pos.core.data.local.database.PendingPaymentEntity): Boolean {
        val pedido = fila.orderRequestJson ?: return true
        // La llave que la cola inventa al guardar el cobro. Con ella se crea la orden de una venta sin red, que nace con esa referencia; si la
        // referencia es otra, la cuenta ya existía y ese pedido no se mandó.
        val sinMandar = "offline-order:${fila.id}"
        return fila.capturedOrderRef != sinMandar && runCatching { text(Json.parseToJsonElement(pedido).jsonObject["externalId"]) }.getOrNull() == sinMandar
    }

    /**
     * hz:52819893:D6 #3: el SERVIDOR contestó «Order is already paid» a un pago de «otra forma» (método manual o del catálogo): no lo
     * registró. No se borra (el cliente pudo pagar por otro lado), pero queda retenido: «Sí se cobró» y el barrido no lo mandan.
     */
    const val CUENTA_YA_PAGADA = "CUENTA_YA_PAGADA"
    /**
     * Lo que dicen de esa fila «Cobros por revisar», «Ventas › Pendientes» y su detalle: el mismo texto en los tres. No dice «devuélveselo»
     * (decisión de la conversación dueña, 30-nov): lo común es que dos cajas registren la MISMA transferencia, y devolver sería quitar el
     * único pago bueno.
     */
    const val AVISO_CUENTA_YA_PAGADA = "La cuenta ya estaba pagada: este pago no se registró. Revisa si el cliente pagó dos veces antes de devolverle algo."

    fun guardarCaptura(c: CapturaDelCobro): String {
        require(c.version == 1 && c.venueId.isNotBlank() && c.key.isNotBlank()) { "No se pudo guardar la captura del cobro" }
        require(c.amountCents >= 0 && c.tipCents >= 0 && c.amountCents.toLong() + c.tipCents <= Int.MAX_VALUE) { "Importe del cobro fuera de rango" }
        require(c.cashTenderedCents == null || c.cashTenderedCents >= 0) { "Efectivo recibido fuera de rango" }
        require(c.changeCents == null || c.changeCents >= 0) { "Cambio fuera de rango" }
        require(c.cambioEnsenadoCents == null || c.cambioEnsenadoCents >= 0) { "Cambio enseñado fuera de rango" }
        require(c.restanteEsperadoCents == null || c.restanteEsperadoCents >= 0) { "Saldo esperado fuera de rango" }
        require(c.toleranciaCents == null || c.toleranciaCents >= 0) { "Tolerancia fuera de rango" }
        require(c.tenderTypeId == null || c.tenderTypeId.isNotBlank() && c.tenderRevision != null && c.tenderRevision >= 0) { "Tipo de cobro sin revisión" }
        return buildJsonObject {
            put("version", c.version); put("venueId", c.venueId); put("key", c.key)
            c.orderId?.let { put("orderId", it) }; c.localOrderId?.let { put("localOrderId", it) }
            put("amountCents", c.amountCents); put("tipCents", c.tipCents)
            c.splitType?.let { put("splitType", it) }; c.method?.let { put("method", it) }
            c.tenderTypeId?.let { put("tenderTypeId", it) }; c.tenderRevision?.let { put("tenderRevision", it) }
            c.cashTenderedCents?.let { put("cashTenderedCents", it) }; c.changeCents?.let { put("changeCents", it) }
            c.customerId?.let { put("customerId", it) }
            c.orderRequestJson?.let { put("orderRequestJson", it) }; c.intentoPayloadJson?.let { put("intentoPayloadJson", it) }
            c.restanteEsperadoCents?.let { put("restanteEsperadoCents", it) }; c.toleranciaCents?.let { put("toleranciaCents", it) }
            c.daPorCobradaAlAbandonar?.let { put("daPorCobradaAlAbandonar", it) }
            c.primeraCapturaEn?.let { put("primeraCapturaEn", it) }
            c.ventasYaEnLaCaja?.let { put("ventasYaEnLaCaja", JsonArray(it.map(::JsonPrimitive))) }
            c.cambioEnsenadoCents?.let { put("cambioEnsenadoCents", it) }
            c.referralCode?.let { put("referralCode", it) }
            c.operadorId?.let { put("operadorId", it) }
            c.tarjetaPorConfirmar?.let { put("tarjetaPorConfirmar", it) }
            c.loQueVio?.let { vio -> put("expectedBalanceBeforeCents", vio.saldoCents); vio.version?.let { put("versionVista", it) } }
        }.toString()
    }

    fun capturarIntent(venueId: String, key: String, payloadJson: String,
        cashTenderedCents: Int? = null, changeCents: Int? = null, splitType: String? = null, restanteEsperadoCents: Int? = null,
        toleranciaCents: Int? = null): String? {
        val p = runCatching { Json.parseToJsonElement(payloadJson).jsonObject }.getOrNull() ?: return null
        val local = text(p["localOrderId"])?.takeIf { it.isNotBlank() }
        val order = text(p["orderId"])?.takeIf { it.isNotBlank() }
        if (local == null && order == null) return null
        val amount = integer(p["amountCents"]) ?: return null
        val tip = integer(p["tipCents"]) ?: return null
        val tender = text(p["tenderTypeId"])
        return guardarCaptura(CapturaDelCobro(venueId, key, order, amount, tip, splitType,
            if (tender == null) text(p["method"]) ?: "CASH" else null,
            tender, integer(p["tenderRevision"]), cashTenderedCents, changeCents,
            text(p["customerId"]), local, intentoPayloadJson = payloadJson, restanteEsperadoCents = restanteEsperadoCents,
            toleranciaCents = toleranciaCents))
    }

    fun leerCaptura(json: String?, venueId: String, key: String): CapturaDelCobro? = runCatching {
        val o = Json.parseToJsonElement(json ?: return null).jsonObject
        if (integer(o["version"]) != 1 || text(o["venueId"]) != venueId || text(o["key"]) != key) return null
        CapturaDelCobro(venueId, key, text(o["orderId"]), integer(o["amountCents"]) ?: return null,
            integer(o["tipCents"]) ?: return null, text(o["splitType"]), text(o["method"]),
            text(o["tenderTypeId"]), integer(o["tenderRevision"]), integer(o["cashTenderedCents"]),
            integer(o["changeCents"]), text(o["customerId"]), text(o["localOrderId"]),
            orderRequestJson = text(o["orderRequestJson"]), intentoPayloadJson = text(o["intentoPayloadJson"]),
            restanteEsperadoCents = integer(o["restanteEsperadoCents"]), toleranciaCents = integer(o["toleranciaCents"]),
            daPorCobradaAlAbandonar = (o["daPorCobradaAlAbandonar"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull,
            primeraCapturaEn = (o["primeraCapturaEn"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull,
            ventasYaEnLaCaja = (o["ventasYaEnLaCaja"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content },
            cambioEnsenadoCents = integer(o["cambioEnsenadoCents"]),
            referralCode = text(o["referralCode"]),
            operadorId = text(o["operadorId"]),
            tarjetaPorConfirmar = text(o["tarjetaPorConfirmar"]),
            loQueVio = integer(o["expectedBalanceBeforeCents"])?.let { LoQueVio(it, integer(o["versionVista"])) })
            .also { guardarCaptura(it) }
    }.getOrNull()

    fun evaluar(captureJson: String?, venueId: String, key: String, canal: CanalDelCobro, body: String, aliasComprobado: Pair<String, String>? = null,
        /** Q16: la cola sin red creó ESTA orden desde el pedido de la fila (`PaymentSyncService`). false = como antes. */
        ordenNacidaEnLaCola: Boolean = false,
        /**
         * Redondeo de efectivo (r7 #2): el ajuste de caja FIRMADO en la fila final (columna `cashRoundingCents`, o el `PAY_CASH` del
         * intento). Se compara contra el `cashRoundingCents` del SERVIDOR y contra lo retenido; los dos quedan en el resultado. 0 y un
         * servidor que no lo dice = como antes.
         */
        redondeoFirmadoCents: Int = 0,
        /**
         * r5 #5: el importe de la FILA FINAL cuando el SERVIDOR corrigió el precio al crear la orden (`actualizarApartado`) y el cobro
         * se comprueba después (reenvío de la cola, consulta por llave). La captura original no se toca: queda para auditoría. null = la
         * captura, como antes.
         */
        importeFinalCents: Int? = null): EvaluacionDelCobro {
        val c = leerCaptura(captureJson, venueId, key)?.let { original -> importeFinalCents?.let { original.copy(amountCents = it) } ?: original }
            ?: return EvaluacionDelCobro(false, CAPTURA_SIN_EVIDENCIA, null)
        val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: return EvaluacionDelCobro(false, RESULTADO_NO_COMPROBADO, null)
        val payment = when (canal) {
            CanalDelCobro.ACK -> root
            CanalDelCobro.ORDER -> if ((root["success"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == true) root["payment"] as? JsonObject else null
            CanalDelCobro.FAST -> if ((root["success"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == true) root["data"] as? JsonObject else null
        } ?: return EvaluacionDelCobro(false, RESULTADO_NO_COMPROBADO, null)
        val paymentId = text(payment[if (canal == CanalDelCobro.FAST) "id" else "paymentId"])
        val orderId = text(payment["orderId"])
        val validIdentity = !paymentId.isNullOrBlank() && !orderId.isNullOrBlank() &&
            (c.orderId == null || c.orderId == orderId || (aliasComprobado?.first == c.orderId && aliasComprobado?.second == orderId)) &&
            (text(payment["venueId"]) == null || text(payment["venueId"]) == venueId) &&
            (canal == CanalDelCobro.ACK || text(payment["status"]) == "COMPLETED")
        if (!validIdentity) return EvaluacionDelCobro(false, RESULTADO_NO_COMPROBADO, null)

        val amount = if (canal == CanalDelCobro.FAST) pesos(payment["amount"]) else integer(payment["amount"])
        val tip = if (canal == CanalDelCobro.FAST) pesos(payment["tipAmount"]) else integer(payment["tipAmount"])
        val missing = mutableListOf<String>()
        val different = mutableListOf<String>()
        fun compare(field: String, original: Any?, actual: Any?) {
            if (original == null) return
            if (actual == null) missing.add(field) else if (original != actual) different.add(field)
        }
        // Rappi 2b (Codex plan r1 #2): en un pedido de plataforma en efectivo el SERVIDOR reparte lo recibido (terceros → propina →
        // venta) y lo dice en `deliveryCashAllocation`: se compara lo que se quedó en el cajón con lo capturado, no cada parte.
        if (canal == CanalDelCobro.ORDER && payment["deliveryCashAllocation"] is JsonObject) {
            compare("cashRetainedCents", c.amountCents + c.tipCents, integer(payment["cashRetainedCents"]))
        } else {
            compare("amountCents", c.amountCents, amount); compare("tipCents", c.tipCents, tip)
        }
        // Redondeo de efectivo (Codex r3 #1, r7 #2): la venta exacta se compara arriba como hoy; lo retenido y el ajuste, aparte. Una
        // respuesta coherente consigo misma pero con otro ajuste (0 y 3992 en vez de 8 y 4000) queda «diferente».
        val redondeoDelServidor = conSigno(payment["cashRoundingCents"])
        if (redondeoFirmadoCents != 0 || redondeoDelServidor.let { it != null && it != 0 }) {
            compare("cashRoundingCents", redondeoFirmadoCents, redondeoDelServidor)
            if (payment["deliveryCashAllocation"] !is JsonObject) {
                compare("cashRetainedCents", c.amountCents + c.tipCents + redondeoFirmadoCents, integer(payment["cashRetainedCents"]))
            }
        }
        compare("method", c.method, text(payment["method"]))
        // D2 (25-oct): `/fast` guarda siempre FULLPAYMENT (SERVIDOR), así que el reparto de una venta rápida dividida no se puede
        // comprobar: queda «sin confirmar», nunca como diferencia (era la alarma falsa «reparto»). Los demás canales, igual.
        if (canal == CanalDelCobro.FAST) { if (c.splitType != null && c.splitType != "FULLPAYMENT") missing.add("splitType") }
        else compare("splitType", c.splitType, text(payment["splitType"]))
        compare("tenderTypeId", c.tenderTypeId, text(payment["tenderTypeId"]))
        compare("tenderRevision", c.tenderRevision, integer(payment["tenderRevision"]))
        // 🔴 Q16 (2.24.1): la venta se cobró sin red y su orden nació al sincronizar, desde el pedido de ESTA captura. El
        // servidor la valoró con su precio de AHORA: si no es el que se cobró (subió, bajó y dio cambio), el gerente lo ve.
        // Sin propina en los dos lados: `orderTotalCents` la incluye (avoqado-server `orderBalance.ts`). Falta uno ⇒ como antes.
        // Sólo la cola sin red (`ordenNacidaEnLaCola`); el cobro en línea y una orden previa (Mesas, cuenta abierta), no.
        val totalDeLaOrden = if (ordenNacidaEnLaCola && canal == CanalDelCobro.ORDER && c.orderId == null && tip != null) {
            val pedido = runCatching { Json.parseToJsonElement(c.orderRequestJson ?: "").jsonObject }.getOrNull()
            val alCobrar = pedido?.let { p -> integer(p["total"])?.let { total -> integer(p["tip"])?.let { total - it } } }
            val enServidor = integer(payment["orderTotalCents"])?.let { it - tip }
            if (pedido != null && alCobrar != null && enServidor != null &&
                kotlin.math.abs(alCobrar.toLong() - enServidor) > toleranciaCents(pedido)) alCobrar to enServidor else null
        } else null
        if (totalDeLaOrden != null) different.add("totalDeLaOrden")
        // 19-oct (mesa sin red retenida, founder «a»): la mesa cobrada sin red ya no espera a comprobar el precio; el servidor la
        // valora con el de HOY. Si el saldo que dejó no es el que el aparato esperaba, o el cobro sobró (pagado > total: el saldo
        // queda en 0 en los dos lados), el gerente lo ve. Propinas fuera: se cancelan entre total y pagado (`orderBalance.ts`).
        // hz:14c40593:D4 (A10): entró a la cuenta donde están sus productos y el saldo que contesta es el de ÉSA: no se compara con el de la
        // pedida. Lo cobrado de más sí se avisa.
        val enOtraCuenta = payment["cuentaAparte"] is JsonObject
        fun saldo(campo: String, tolerancia: Long, enServidor: Int? = integer(payment["remainingBalanceCents"])): Triple<Int, Int, Long?>? {
            val deMas = integer(payment["totalPaidCents"])?.let { pagado -> integer(payment["orderTotalCents"])?.let { pagado.toLong() - it } }
                ?.takeIf { it > tolerancia }
            return when {
                enOtraCuenta && deMas == null -> null
                enServidor == null -> { missing.add(campo); null }
                c.restanteEsperadoCents == null -> { missing.add(campo); null }
                kotlin.math.abs(enServidor.toLong() - c.restanteEsperadoCents) > tolerancia || deMas != null -> {
                    different.add(campo); Triple(c.restanteEsperadoCents, enServidor, deMas)
                }
                else -> null
            }
        }
        val saldoDeLaMesa = if (canal == CanalDelCobro.ACK && (c.localOrderId != null || c.orderId != null)) {
            saldo("saldoDeLaMesa", (c.toleranciaCents ?: 0).toLong())
        } else null
        // D12 (Codex r1 #1): la cuenta abierta cobrada con la copia, sin red. Si creció en otra caja antes del apagón, el cobro sube
        // bien pero la cuenta quedó debiendo (o se cobró de más): el gerente lo ve. Sólo con saldo esperado (lo lleva el cobro hecho
        // con la copia); sin él, como antes. La misma regla que la mesa, sin tolerancia: el servidor ya valoró esa cuenta. Ronda 1: el
        // SERVIDOR da por PAGADA una cuenta con 1¢ pendiente (`orderBalance.ts:56`) y aun así responde ese centavo: con PAID cuenta como 0.
        val saldoDeLaCuenta = if (canal == CanalDelCobro.ORDER && c.orderId != null && c.localOrderId == null && c.restanteEsperadoCents != null) {
            val pagada = text(payment["orderPaymentStatus"]) == "PAID"
            saldo("saldoDeLaCuenta", 0, integer(payment["remainingBalanceCents"])?.let { if (pagada && it <= 1) 0 else it })
        } else null
        val result = buildJsonObject {
            put("paymentId", paymentId); put("orderId", orderId)
            // D1 (26-oct): lo que la orden quedó debiendo tras ESTE pago. La parte 2 de una venta dividida que esperó a esta
            // parte guardada sin red se cobra contra ese saldo, no contra el del carrito (el servidor valora al subir).
            if (!enOtraCuenta) integer(payment["remainingBalanceCents"])?.let { put("saldoCents", it) }
            // …y si la orden quedó PAGADA: el servidor perdona un centavo y aun así dice PAID (Codex D1 código r1 #3).
            if (!enOtraCuenta) text(payment["orderPaymentStatus"])?.let { put("estadoDeLaOrden", it) }
            amount?.let { put("amountCents", it) }; tip?.let { put("tipCents", it) }
            for (field in listOf("method", "splitType", "tenderTypeId")) text(payment[field])?.let { put(field, it) }
            integer(payment["tenderRevision"])?.let { put("tenderRevision", it) }
            // Los dos ajustes (el del SERVIDOR y el firmado en la fila) y lo retenido: el gerente ve «cobrado +$0.08 · registrado $0.00».
            if (redondeoFirmadoCents != 0 || redondeoDelServidor != null) {
                redondeoDelServidor?.let { put("cashRoundingCents", it) }
                put("cashRoundingFirmadoCents", redondeoFirmadoCents)
                integer(payment["cashRetainedCents"])?.let { put("cashRetainedCents", it) }
            }
            put("camposDiferentes", JsonArray(different.map(::JsonPrimitive)))
            put("camposNoComprobados", JsonArray(missing.map(::JsonPrimitive)))
            totalDeLaOrden?.let { (alCobrar, enServidor) -> put("totalAlCobrarCents", alCobrar); put("totalEnElServidorCents", enServidor) }
            (saldoDeLaMesa ?: saldoDeLaCuenta)?.let { (esperado, enServidor, deMas) ->
                put("saldoEsperadoCents", esperado); put("saldoEnElServidorCents", enServidor); deMas?.let { put("cobradoDeMasCents", it) }
            }
        }.toString()
        // Sólo importe/propina son obligatorios en el contrato económico común.
        // Los campos opcionales ausentes quedan explícitos; jamás se certifica su igualdad.
        val motivo = when {
            amount == null || tip == null || amount.toLong() + tip > Int.MAX_VALUE -> RESULTADO_NO_COMPROBADO
            different.isNotEmpty() -> DIFERENCIA
            // Captura vieja de una mesa (sin el saldo esperado) y el servidor sí dio su saldo: no se certifica que cuadra.
            "saldoDeLaMesa" in missing && integer(payment["remainingBalanceCents"]) != null -> RESULTADO_NO_COMPROBADO
            else -> null
        }
        return EvaluacionDelCobro(true, motivo, result, different, missing)
    }

    /** Q16 (Codex P2-6): 1 centavo por pieza del pedido capturado; mínimo 1 por renglón (promoción y peso cuentan 1). */
    private fun toleranciaCents(pedido: JsonObject): Long {
        val renglones = pedido["items"] as? JsonArray ?: return 1
        // ponytail: tolerancia = 1¢ por pieza, porque carrito y servidor redondean distinto (promoción 3 × $33.33, % por línea,
        // peso). Techo: varias unidades por renglón con redondeo por unidad pueden pasar de la cota, y un cambio real de precio
        // menor que la tolerancia no avisa. Salida: alinear las fórmulas del carrito con las del servidor (Codex P2-6).
        return renglones.sumOf { r -> (r as? JsonObject ?: return 1).let { integer(it["quantity"])?.toLong() ?: 1L }.coerceAtLeast(1L) }
            .coerceAtLeast(1L)
    }

    private fun text(value: JsonElement?): String? = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun integer(value: JsonElement?): Int? = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content?.let {
        runCatching { BigDecimal(it).intValueExact() }.getOrNull()?.takeIf { n -> n >= 0 }
    }
    /** Un entero con signo (el ajuste de caja puede ser negativo); null si no es un número entero. */
    private fun conSigno(value: JsonElement?): Int? = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content?.let {
        runCatching { BigDecimal(it).intValueExact() }.getOrNull()
    }
    private fun pesos(value: JsonElement?): Int? = (value as? JsonPrimitive)?.content?.let {
        runCatching { BigDecimal(it).movePointRight(2).intValueExact() }.getOrNull()?.takeIf { n -> n >= 0 }
    }
}
