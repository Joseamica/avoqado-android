package com.avoqado.pos.giftcards.data

import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.pos.data.model.CambioDePrecio
import kotlinx.serialization.json.*

/** Contrato 1b: los lectores reciben data; sólo clasificar recibe el sobre HTTP completo. */
object GiftCardsApi {
    internal val json = Json { ignoreUnknownKeys = true }
    fun parsearAjustes(body: String): AjustesDeTarjetas = json.decodeFromString(body)
    fun parsearVenta(body: String): VentaDeTarjetas = json.decodeFromString(body)
    fun parsearConsulta(body: String): ConsultaDeSaldo = json.decodeFromString(body)
    fun parsearCuenta(body: String): CuentaDeTarjetas = json.decodeFromString(body)
    fun parsearTelefono(body: String): VerificacionPorTelefono = json.decodeFromString(body)
    fun parsearReenvio(body: String): ResultadoDeReenvio = json.decodeFromString(body)
    fun parsearRevelado(body: String): CodigoRevelado {
        val root = json.parseToJsonElement(body).jsonObject
        // La revelación por cuenta llama id al mismo identificador; la individual no lo devuelve.
        val normalized = root["id"]?.let { JsonObject(root + ("giftCardId" to it)) } ?: root
        return json.decodeFromJsonElement(normalized)
    }
    fun parsearCobro(body: String): CobroConSaldo {
        val root = json.parseToJsonElement(body).jsonObject
        val receipt = root["digitalReceipt"] as? JsonObject
        val estado = root.getValue("orderPaymentStatus").jsonPrimitive.content
        return CobroConSaldo(
            paymentId = root.getValue("paymentId").jsonPrimitive.content,
            orderId = root.getValue("orderId").jsonPrimitive.content,
            orderNumber = root.getValue("orderNumber").jsonPrimitive.content,
            amount = root.getValue("amount").jsonPrimitive.double,
            tipAmount = root.getValue("tipAmount").jsonPrimitive.double,
            redeemed = json.decodeFromJsonElement<List<Redimido>>(root.getValue("redeemed")),
            // hz:a5bfa5e4:D6 (Codex r3 #2): si el SERVIDOR dice PAID, no se debe nada: su tolerancia de un centavo deja «faltan $0.01» en
            // una venta ya pagada, y con eso la caja la trataba como abono (sin ticket ni comanda).
            orderRemaining = if (estado == "PAID") 0.0 else root.getValue("orderRemaining").jsonPrimitive.double,
            orderPaymentStatus = estado,
            receiptAccessKey = receipt?.texto("accessKey"), receiptUrl = receipt?.texto("receiptUrl"),
            replay = (root["replay"] as? JsonPrimitive)?.booleanOrNull ?: false,
            priceChanges = root["priceChanges"]?.takeUnless { it is JsonNull }?.let { json.decodeFromJsonElement<List<CambioDePrecio>>(it) },
        )
    }
    fun parsearRecuperacion(body: String): CobroConSaldo? {
        val root = json.parseToJsonElement(body).jsonObject
        // hz:a5bfa5e4:D6 (Codex r3 #1): la consulta por llave SIEMPRE es una respuesta repetida (trae el saldo de AHORA, no el de cuando se
        // cobró), aunque el SERVIDOR no mande `replay` ahí.
        return if (root.getValue("found").jsonPrimitive.boolean) parsearCobro(root.getValue("payment").toString()).copy(replay = true) else null
    }
    /** hz:a029cb6b:D26: el cobro si ya se hizo; null SÓLO si el SERVIDOR cerró la llave. Otra cosa truena (= sin respuesta). */
    fun parsearCierre(body: String): CobroConSaldo? = parsearRecuperacion(body)
        ?: null.also { check(json.parseToJsonElement(body).jsonObject.getValue("closed").jsonPrimitive.boolean) }
    fun cuerpoDeConsulta(prueba: PruebaDeTarjeta): String = buildJsonObject {
        when (prueba) {
            is PruebaDeTarjeta.Codigo -> put("code", prueba.code)
            is PruebaDeTarjeta.PageToken -> put("pageToken", prueba.pageToken)
            is PruebaDeTarjeta.Telefono -> error("La consulta por teléfono usa phone/verify")
        }
    }.toString()
    fun leerFallo(http: Int, body: String): FalloDeTarjeta {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
        val details = root?.get("details") as? JsonObject
        return FalloDeTarjeta(http, root?.texto("code"), ServerErrorText.sinAcceso(body) ?: root?.texto("message"),
            (root?.get("retryAfter") as? JsonPrimitive)?.intOrNull ?: (details?.get("retryAfter") as? JsonPrimitive)?.intOrNull,
            (root?.get("saldoDisponible") as? JsonPrimitive)?.doubleOrNull ?: (details?.get("saldoDisponible") as? JsonPrimitive)?.doubleOrNull,
            premioAhora = if (root?.texto("code") == "STAMP_REWARD_AMOUNT_CHANGED") (details?.get("discount") as? JsonPrimitive)?.doubleOrNull else null)
    }
    fun clasificar(http: Int, contentType: String?, ngrokError: String?, body: String): Respuesta<JsonObject> {
        if (http >= 500 || http == 0) return Respuesta.SinRespuesta
        val fallo = leerFallo(http, body)
        val propio429 = http == 429 && fallo.code != null && ngrokError.isNullOrBlank() && contentType?.contains("text/html", ignoreCase = true) != true
        if (OrderRepository.isTransient4xx(http, contentType, ngrokError, body) && !propio429) return Respuesta.SinRespuesta
        if (http !in 200..299) return Respuesta.Rechazo(fallo)
        return runCatching<Respuesta<JsonObject>> {
            val root = json.parseToJsonElement(body).jsonObject
            check(root.getValue("success").jsonPrimitive.boolean)
            Respuesta.Ok(root.getValue("data").jsonObject)
        }.getOrDefault(Respuesta.SinRespuesta)
    }
    private fun JsonObject.texto(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
