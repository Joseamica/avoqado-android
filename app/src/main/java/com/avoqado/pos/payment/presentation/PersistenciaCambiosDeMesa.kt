package com.avoqado.pos.payment.presentation

import com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CambioDeMesa
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * D2/D4 de Mesas: los avisos «Entrega el cambio» que el cajero no ha cerrado con «Listo», por cuenta (sucursal + orden),
 * en un solo almacén del aparato. Son sólo el recordatorio: el dinero ya quedó en su pago. Lo ilegible vale como vacío y
 * lo de más de [VIGENCIA_MS] (o con el reloj movido) se descarta al leer y desaparece en la siguiente escritura.
 */
internal object PersistenciaCambiosDeMesa {
    const val VIGENCIA_MS = 12 * 60 * 60 * 1000L

    fun deLaCuenta(crudo: String?, venueId: String, orderId: String, ahoraMs: Long): List<CambioDeMesa> =
        vigentes(crudo, ahoraMs)[venueId to orderId].orEmpty()

    /** El almacén con la lista de esa cuenta cambiada por [cambiar] (vacía = se quita) y sin nada vencido de ninguna. */
    fun conLaCuenta(
        crudo: String?,
        venueId: String,
        orderId: String,
        ahoraMs: Long,
        cambiar: (List<CambioDeMesa>) -> List<CambioDeMesa>,
    ): String {
        val cuentas = vigentes(crudo, ahoraMs).toMutableMap()
        val propios = cambiar(cuentas[venueId to orderId].orEmpty()).filter { vigente(it, ahoraMs) }
        if (propios.isEmpty()) cuentas.remove(venueId to orderId) else cuentas[venueId to orderId] = propios
        val lista = JSONArray()
        cuentas.forEach { (cuenta, avisos) ->
            lista.put(JSONObject().put("venue", cuenta.first).put("orden", cuenta.second)
                .put("cambios", JSONArray(avisos.map(::guardar))))
        }
        return JSONObject().put("version", 1).put("cuentas", lista).toString()
    }

    private fun vigentes(crudo: String?, ahoraMs: Long): Map<Pair<String, String>, List<CambioDeMesa>> {
        if (crudo == null) return emptyMap()
        return runCatching { leerTodo(JSONObject(crudo), ahoraMs) }.getOrDefault(emptyMap())
    }

    private fun leerTodo(raiz: JSONObject, ahoraMs: Long): Map<Pair<String, String>, List<CambioDeMesa>> {
        require(raiz.getInt("version") == 1)
        val cuentas = raiz.getJSONArray("cuentas")
        return List(cuentas.length()) { cuentas.getJSONObject(it) }.associate { o ->
            val avisos = o.getJSONArray("cambios")
            (o.getString("venue") to o.getString("orden")) to
                List(avisos.length()) { leer(avisos.getJSONObject(it)) }.filter { vigente(it, ahoraMs) }
        }.filterValues { it.isNotEmpty() }
    }

    private fun vigente(cambio: CambioDeMesa, ahoraMs: Long) = abs(ahoraMs - cambio.anotadoEnMs) <= VIGENCIA_MS

    private fun guardar(c: CambioDeMesa) = JSONObject()
        .put("pago", c.paymentId).put("cambio", c.cents).put("pagado", c.pagadoCents)
        .put("recibido", c.recibidoCents).put("en", c.anotadoEnMs)

    private fun leer(o: JSONObject) = CambioDeMesa(
        paymentId = o.getString("pago"),
        cents = o.getInt("cambio"),
        pagadoCents = o.getInt("pagado"),
        recibidoCents = o.getInt("recibido"),
        anotadoEnMs = o.getLong("en"),
    ).also { require(it.paymentId.isNotBlank() && it.cents > 0) }
}
