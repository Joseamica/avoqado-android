package com.avoqado.pos.payment.domain

import org.json.JSONArray
import org.json.JSONObject

/** El diario enlaza con los escritores existentes. Guarda sólo importes, referencias y decisiones de la pantalla. */
internal object PersistenciaPreparacionDeMesa {
    fun leer(crudo: String?): Map<String, PreparacionDeMesa> {
        if (crudo == null) return emptyMap()
        val raiz = JSONObject(crudo)
        require(raiz.getInt("version") == 1)
        val planes = raiz.getJSONObject("operadores")
        return planes.keys().asSequence().associateWith { operador ->
            leerPlan(planes.getJSONObject(operador)).also { require(esValido(operador, it)) }
        }.also { require(it.values.count { plan -> plan.intento != null } <= 1) }
    }

    fun escribir(planes: Map<String, PreparacionDeMesa>): String {
        val datos = JSONObject()
        planes.forEach { (operador, plan) ->
            require(esValido(operador, plan))
            datos.put(operador, guardarPlan(plan))
        }
        return JSONObject().put("version", 1).put("operadores", datos).toString()
    }

    fun esValido(operador: String, plan: PreparacionDeMesa): Boolean {
        val numeros = plan.pagos.map { it.numero }
        if (operador.isBlank() || plan.revision < 0 || plan.siguienteNumero <= 0 ||
            plan.propinaPendienteCents < 0 || (plan.saldoBaseEsperadoCents ?: 0) < 0 ||
            plan.pagos.any { !it.esValido() } || numeros.toSet().size != numeros.size ||
            plan.pagosAntesIds.any { it.isBlank() } || plan.pagosVistosIds.any { it.isBlank() } ||
            numeros.filter { it in plan.numerosAutorizados } != plan.numerosAutorizados
        ) return false
        val intento = plan.intento ?: return true
        val fila = plan.pagos.firstOrNull { it.numero == intento.numero } ?: return false
        return intento.operadorId == operador && intento.llave.isNotBlank() &&
            intento.baseCents in 1..intento.saldoBaseEsperadoCents && intento.propinaCents in 0..plan.propinaPendienteCents &&
            intento.baseCents.toLong() + intento.propinaCents == fila.montoCents.toLong() &&
            intento.pagosAntesIds.none { it.isBlank() } &&
            (plan.numerosAutorizados.isEmpty() || plan.numerosAutorizados.first() == intento.numero)
    }

    private fun guardarPlan(plan: PreparacionDeMesa): JSONObject = JSONObject()
        .put("pagos", JSONArray(plan.pagos.map(::guardarPago)))
        .put("propina", plan.propinaPendienteCents)
        .put("estrellas", plan.calificacionPendiente)
        .put("revision", plan.revision)
        .put("siguiente", plan.siguienteNumero)
        .put("intento", plan.intento?.let(::guardarIntento))
        .put("saldo", plan.saldoBaseEsperadoCents)
        .put("previos", JSONArray(plan.pagosAntesIds.toList()))
        .put("autorizados", JSONArray(plan.numerosAutorizados))
        .put("vistos", JSONArray(plan.pagosVistosIds.toList()))

    private fun leerPlan(o: JSONObject) = PreparacionDeMesa(
        pagos = o.getJSONArray("pagos").let { a -> List(a.length()) { leerPago(a.getJSONObject(it)) } },
        propinaPendienteCents = o.getInt("propina"),
        // Un plan de la versión anterior no las trae, y unas imposibles no dejan ilegible el plan del dinero.
        calificacionPendiente = o.optInt("estrellas").takeIf { it in 1..5 },
        revision = o.getLong("revision"),
        siguienteNumero = o.getLong("siguiente"),
        intento = if (o.isNull("intento")) null else leerIntento(o.getJSONObject("intento")),
        saldoBaseEsperadoCents = if (o.isNull("saldo")) null else o.getInt("saldo"),
        pagosAntesIds = leerIds(o.getJSONArray("previos")),
        numerosAutorizados = o.getJSONArray("autorizados").let { a -> List(a.length()) { a.getLong(it) } },
        // hz:0e17ea18:D2: un plan guardado por la versión anterior no lo trae: vacío, y avisa una vez.
        pagosVistosIds = if (o.isNull("vistos")) emptySet() else leerIds(o.getJSONArray("vistos")),
    )

    private fun guardarIntento(i: IntentoDePagoPreparado): JSONObject = JSONObject()
        .put("numero", i.numero)
        .put("llave", i.llave)
        .put("base", i.baseCents)
        .put("propina", i.propinaCents)
        .put("saldo", i.saldoBaseEsperadoCents)
        .put("previos", JSONArray(i.pagosAntesIds.toList()))
        .put("operador", i.operadorId)
        .put("turno", i.turnoId)

    private fun leerIntento(o: JSONObject) = IntentoDePagoPreparado(
        numero = o.getLong("numero"),
        llave = o.getString("llave"),
        baseCents = o.getInt("base"),
        propinaCents = o.getInt("propina"),
        saldoBaseEsperadoCents = o.getInt("saldo"),
        pagosAntesIds = leerIds(o.getJSONArray("previos")),
        operadorId = o.getString("operador"),
        turnoId = if (o.isNull("turno")) null else o.getString("turno"),
    )

    private fun leerIds(a: JSONArray): Set<String> =
        List(a.length()) { a.getString(it) }.toSet().also { require(it.size == a.length()) }

    private fun guardarPago(pago: PagoPreparadoDeMesa): JSONObject {
        val o = JSONObject().put("numero", pago.numero).put("monto", pago.montoCents)
        return when (val forma = pago.forma) {
            is FormaPreparadaDeMesa.Efectivo -> o.put("medio", "efectivo").put("recibido", forma.recibidoCents)
            is FormaPreparadaDeMesa.Tarjeta -> o.put("medio", "tarjeta").put("terminal", forma.terminalId).put("nombre", forma.nombre)
            is FormaPreparadaDeMesa.Otro -> when (val choice = forma.choice) {
                is ManualPaymentChoice.Fixed -> o.put("medio", "fijo").put("tipo", choice.method.name)
                is ManualPaymentChoice.Tender -> o.put("medio", "catalogo").put("tipo", guardarTender(choice.option))
            }
        }
    }

    private fun leerPago(o: JSONObject) = PagoPreparadoDeMesa(
        numero = o.getLong("numero"),
        montoCents = o.getInt("monto"),
        forma = when (o.getString("medio")) {
            "efectivo" -> FormaPreparadaDeMesa.Efectivo(if (o.isNull("recibido")) null else o.getInt("recibido"))
            "tarjeta" -> FormaPreparadaDeMesa.Tarjeta(o.getString("terminal"), o.getString("nombre"))
            "fijo" -> FormaPreparadaDeMesa.Otro(ManualPaymentChoice.Fixed(ManualPaymentMethod.valueOf(o.getString("tipo"))))
            "catalogo" -> FormaPreparadaDeMesa.Otro(ManualPaymentChoice.Tender(leerTender(o.getJSONObject("tipo"))))
            else -> error("Forma de pago desconocida")
        },
    )

    private fun guardarTender(t: TenderTypeOption): JSONObject = JSONObject()
        .put("id", t.id)
        .put("revision", t.revision)
        .put("nombre", t.name)
        .put("sistema", t.isSystem)
        .put("base", t.baseMethod)
        .put("propina", t.captureTip)
        .put("seccion", t.posSection)
        .put("orden", t.displayOrder)
        .put("cajon", t.opensCashDrawer)

    private fun leerTender(o: JSONObject) = TenderTypeOption(
        id = o.getString("id"),
        revision = o.getInt("revision"),
        name = o.getString("nombre"),
        isSystem = o.getBoolean("sistema"),
        baseMethod = o.getString("base"),
        captureTip = o.getBoolean("propina"),
        posSection = o.getString("seccion"),
        displayOrder = o.getInt("orden"),
        opensCashDrawer = if (o.isNull("cajon")) null else o.getBoolean("cajon"),
    )
}
