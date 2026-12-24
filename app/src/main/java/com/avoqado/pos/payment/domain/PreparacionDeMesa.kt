package com.avoqado.pos.payment.domain

sealed interface FormaPreparadaDeMesa {
    data class Efectivo(val recibidoCents: Int? = null) : FormaPreparadaDeMesa
    data class Tarjeta(val terminalId: String, val nombre: String) : FormaPreparadaDeMesa
    data class Otro(val choice: ManualPaymentChoice) : FormaPreparadaDeMesa
}

data class PagoPreparadoDeMesa(
    val numero: Long,
    val montoCents: Int,
    val forma: FormaPreparadaDeMesa,
)

/** La fila autorizada antes del envío. [llave] es la del escritor de dinero, para consultar su desenlace al reentrar. */
data class IntentoDePagoPreparado(
    val numero: Long,
    val llave: String,
    val baseCents: Int,
    val propinaCents: Int,
    val saldoBaseEsperadoCents: Int,
    val pagosAntesIds: Set<String> = emptySet(),
    val operadorId: String,
    val turnoId: String? = null,
) {
    val montoCents: Int get() = baseCents + propinaCents
}

data class PreparacionDeMesa(
    val pagos: List<PagoPreparadoDeMesa> = emptyList(),
    val propinaPendienteCents: Int = 0,
    val revision: Long = 0,
    val siguienteNumero: Long = 1,
    val intento: IntentoDePagoPreparado? = null,
    val saldoBaseEsperadoCents: Int? = null,
    val pagosAntesIds: Set<String> = emptySet(),
    val numerosAutorizados: List<Long> = emptyList(),
    /**
     * hz:0e17ea18:D2: los pagos que la cuenta ya traía cuando este mesero preparó su primera fila, más los suyos y los que
     * revisó («Son otros pagos»). Un pago que aparece después y no está aquí lo registró otro (otro usuario en este aparato,
     * otra caja): antes de cobrar, el mesero revisa que no sea uno de los suyos. Un plan guardado por la versión anterior no
     * lo trae y queda vacío: avisa una vez con los pagos que ya tenga la cuenta (Codex promesa r1 #1).
     */
    val pagosVistosIds: Set<String> = emptySet(),
    /**
     * hz:14c40593:D13: lo que faltaba al elegir la propina, menos lo que este mismo cobro ya abonó. Sin red no hay lista de pagos: si
     * falta menos que eso, otra persona cobró (o la cuenta bajó). null = la guardó una versión anterior.
     */
    val propinaSobreCents: Int? = null,
) {
    private val sePuedeEditar: Boolean get() = intento == null && numerosAutorizados.isEmpty()

    /** Los pagos que otros registraron en la cuenta desde que este mesero preparó (ninguno si no hay filas preparadas). */
    fun pagosDeOtros(pagosDeLaCuenta: List<PagoDeLaCuenta>): List<PagoDeLaCuenta> =
        if (pagos.isEmpty()) emptyList() else pagosDeLaCuenta.filter { it.paymentId !in pagosVistosIds }

    fun cobradoPorOtrosCents(pagosDeLaCuenta: List<PagoDeLaCuenta>): Int = pagosDeOtros(pagosDeLaCuenta).sumOf { it.montoCents }

    fun agregar(montoCents: Int, forma: FormaPreparadaDeMesa): PreparacionDeMesa? {
        if (!sePuedeEditar || montoCents <= 0) return null
        val mayor = maxOf(siguienteNumero - 1, pagos.maxOfOrNull { it.numero } ?: 0)
        if (mayor >= Long.MAX_VALUE - 1) return null
        return copy(pagos = pagos + PagoPreparadoDeMesa(mayor + 1, montoCents, forma), siguienteNumero = mayor + 2)
    }

    fun editar(numero: Long, montoCents: Int, forma: FormaPreparadaDeMesa): PreparacionDeMesa? {
        if (!sePuedeEditar || montoCents <= 0 || pagos.none { it.numero == numero }) return null
        return copy(pagos = pagos.map { if (it.numero == numero) it.copy(montoCents = montoCents, forma = forma) else it })
    }

    fun quitar(numero: Long): PreparacionDeMesa? {
        if (!sePuedeEditar || pagos.none { it.numero == numero }) return null
        return copy(pagos = pagos.filterNot { it.numero == numero })
    }
}

data class PartePreparadaDeMesa(
    val pago: PagoPreparadoDeMesa,
    val baseCents: Int,
    val propinaCents: Int,
    val recibidoCents: Int?,
    val cambioCents: Int,
    val redondeoCents: Int,
) {
    val numero: Long get() = pago.numero
    val forma: FormaPreparadaDeMesa get() = pago.forma
    val montoCents: Int get() = pago.montoCents
}

enum class MotivoPreparacionDeMesa(val mensaje: String) {
    CUENTA_CAMBIO("La cuenta cambió. Revisa el saldo y los pagos preparados."),
    IMPORTE_INVALIDO("Revisa los importes de los pagos preparados."),
    SUPERA_SALDO("Los pagos preparados superan lo que falta por pagar."),
    PROPINA_SIN_MEDIO("Aumenta el importe de una forma que acepte la propina completa o reduce la propina."),
    EFECTIVO_INSUFICIENTE("El efectivo recibido no alcanza. Revisa el billete o el importe."),
}

sealed interface ResultadoPreparacionDeMesa {
    data class Valida(
        val partes: List<PartePreparadaDeMesa>,
        val saldoBaseSinPrepararCents: Int,
        val propinaSinAsignarCents: Int,
    ) : ResultadoPreparacionDeMesa {
        val faltaSinPrepararCents: Int get() = saldoBaseSinPrepararCents + propinaSinAsignarCents
        val alcanzaParaFinalizar: Boolean get() = partes.isNotEmpty() && faltaSinPrepararCents == 0
    }

    data class Invalida(val motivo: MotivoPreparacionDeMesa) : ResultadoPreparacionDeMesa
}

/** Distribuye el importe preparado sobre el consumo y la propina, sin iniciar ni guardar cobros. */
fun repartirPreparacion(
    preparacion: PreparacionDeMesa,
    saldoBaseCents: Int,
    modoRedondeo: ModoDeRedondeo = ModoDeRedondeo.OFF,
    pagosActualesIds: Set<String>? = null,
): ResultadoPreparacionDeMesa {
    fun invalida(motivo: MotivoPreparacionDeMesa) = ResultadoPreparacionDeMesa.Invalida(motivo)

    val saldoEsperado = preparacion.saldoBaseEsperadoCents
    if ((saldoEsperado != null && saldoBaseCents != saldoEsperado) ||
        (saldoEsperado != null && pagosActualesIds != null && pagosActualesIds != preparacion.pagosAntesIds)
    ) return invalida(MotivoPreparacionDeMesa.CUENTA_CAMBIO)

    val pagos = preparacion.pagos
    val propina = preparacion.propinaPendienteCents
    val deuda = saldoBaseCents.toLong() + propina
    val preparado = pagos.sumOf { it.montoCents.toLong() }
    if (saldoBaseCents < 0 || propina < 0 || deuda > Int.MAX_VALUE || preparado > Int.MAX_VALUE ||
        pagos.any { !it.esValido() } || pagos.map { it.numero }.toSet().size != pagos.size
    ) return invalida(MotivoPreparacionDeMesa.IMPORTE_INVALIDO)
    if (preparado > deuda) return invalida(MotivoPreparacionDeMesa.SUPERA_SALDO)

    // Un parcial que aún deja consumo conserva la propina para después. Si ya cubriría todo el consumo,
    // la propina necesita un medio ahora: jamás dejamos una fila posterior con sólo propina.
    val numeroConPropina = if (propina > 0 && preparado >= saldoBaseCents) {
        pagos.lastOrNull { it.montoCents > propina && it.forma.aceptaPropina() }?.numero
            ?: return invalida(MotivoPreparacionDeMesa.PROPINA_SIN_MEDIO)
    } else null
    var saldoRestante = saldoBaseCents
    val partes = pagos.map { pago ->
        val propinaDeLaParte = propina.takeIf { pago.numero == numeroConPropina } ?: 0
        val base = pago.montoCents - propinaDeLaParte
        if (base <= 0 || base > saldoRestante) return invalida(MotivoPreparacionDeMesa.IMPORTE_INVALIDO)
        saldoRestante -= base
        val efectivo = pago.forma as? FormaPreparadaDeMesa.Efectivo
        val redondeo = if (efectivo != null && saldoRestante == 0) redondearEfectivo(pago.montoCents, modoRedondeo) else 0
        val aRecibir = pago.montoCents + redondeo
        val recibido = efectivo?.let { it.recibidoCents ?: aRecibir }
        if (recibido != null && recibido < aRecibir) return invalida(MotivoPreparacionDeMesa.EFECTIVO_INSUFICIENTE)
        PartePreparadaDeMesa(pago, base, propinaDeLaParte, recibido, recibido?.minus(aRecibir) ?: 0, redondeo)
    }
    return ResultadoPreparacionDeMesa.Valida(partes, saldoRestante, if (numeroConPropina == null) propina else 0)
}

/** Codex v5 r4: lo único que el lápiz de una fila puede romper es lo recibido de un efectivo; los demás motivos son del registro. */
fun ResultadoPreparacionDeMesa.dejaUnEfectivoCorto(): Boolean =
    (this as? ResultadoPreparacionDeMesa.Invalida)?.motivo == MotivoPreparacionDeMesa.EFECTIVO_INSUFICIENTE

private fun FormaPreparadaDeMesa.aceptaPropina(): Boolean =
    ((this as? FormaPreparadaDeMesa.Otro)?.choice as? ManualPaymentChoice.Tender)?.option?.captureTip != false

internal fun PagoPreparadoDeMesa.esValido(): Boolean = numero > 0 && montoCents > 0 && when (val medio = forma) {
    is FormaPreparadaDeMesa.Efectivo -> medio.recibidoCents == null || medio.recibidoCents > 0
    is FormaPreparadaDeMesa.Tarjeta -> medio.terminalId.isNotBlank()
    is FormaPreparadaDeMesa.Otro -> when (val choice = medio.choice) {
        is ManualPaymentChoice.Fixed -> true
        is ManualPaymentChoice.Tender -> choice.option.id.isNotBlank() && choice.option.revision >= 0
    }
}
