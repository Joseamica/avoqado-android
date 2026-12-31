package com.avoqado.pos.cashdrawer.data

import java.util.Locale

/** Las piezas que circulan en México, de mayor a menor. La moneda de $100 y las bolsas ya contadas van en «Otro importe». */
enum class PiezaDeEfectivo(val cents: Int, val esBillete: Boolean) {
    BILLETE_1000(100_000, true),
    BILLETE_500(50_000, true),
    BILLETE_200(20_000, true),
    BILLETE_100(10_000, true),
    BILLETE_50(5_000, true),
    BILLETE_20(2_000, true),
    MONEDA_20(2_000, false),
    MONEDA_10(1_000, false),
    MONEDA_5(500, false),
    MONEDA_2(200, false),
    MONEDA_1(100, false),
    CENTAVOS_50(50, false),
    CENTAVOS_20(20, false),
    CENTAVOS_10(10, false),
    ;

    val etiqueta: String get() = if (cents < 100) "$cents¢" else "$" + String.format(Locale.US, "%,d", cents / 100)
}

/**
 * Lo que la cajera contó pieza por pieza al abrir o cerrar la caja (hz:1d0a1223:D1). Sólo ayuda a sumar: al corte sale el mismo total de
 * siempre y el desglose no va al SERVIDOR (founder, 26-dic: opcional; docs/decisiones-de-producto/precedentes.md). Al abrir, sale en el
 * papel para firmar si lo piden (founder, 30-dic, hz:308c6202:D1: [PapelDeApertura]); al cerrar no se imprime.
 */
data class ConteoDeEfectivo(
    private val piezas: Map<PiezaDeEfectivo, Int> = emptyMap(),
    /** «Otro importe» en pesos, tal como se teclea. */
    val otro: String = "",
) {
    fun cantidad(pieza: PiezaDeEfectivo): Int = piezas[pieza] ?: 0

    fun con(pieza: PiezaDeEfectivo, cantidad: Int): ConteoDeEfectivo {
        val n = cantidad.coerceIn(0, MAXIMO_DE_PIEZAS)
        return copy(piezas = if (n == 0) piezas - pieza else piezas + (pieza to n))
    }

    /** Lo que no es un importe se ignora, como en los otros campos de la caja: pegar «250,5» no se vuelve $2,505. La coma tecleada no entra: aquí separa miles. */
    fun conOtro(texto: String): ConteoDeEfectivo = if (IMPORTE.matches(texto)) copy(otro = texto) else this

    /** Una tecla de número: se agrega a lo que hay en [pieza] (4 y luego 5 son 45) o, si es null, en «Otro importe». Lo que no cabe se ignora. */
    fun conDigito(pieza: PiezaDeEfectivo?, digito: Int): ConteoDeEfectivo {
        if (pieza == null) return conOtro(if (otro == "0") "$digito" else otro + digito)
        val n = cantidad(pieza) * 10 + digito
        return if (n <= MAXIMO_DE_PIEZAS) con(pieza, n) else this
    }

    /** El punto sólo existe en «Otro importe»: no hay medias piezas. */
    fun conPunto(): ConteoDeEfectivo = conOtro(otro.ifEmpty { "0" } + ".")

    /** Quita la última cifra. */
    fun sinLaUltima(pieza: PiezaDeEfectivo?): ConteoDeEfectivo = if (pieza == null) copy(otro = otro.dropLast(1)) else con(pieza, cantidad(pieza) / 10)

    val otroCents: Int get() = otro.toBigDecimalOrNull()?.movePointRight(2)?.toInt() ?: 0

    /** Con los topes de arriba, lo más que suma cabe en un Int. */
    val totalCents: Int get() = piezas.entries.sumOf { (pieza, n) -> pieza.cents * n } + otroCents

    val vacio: Boolean get() = piezas.isEmpty() && otroCents == 0

    /** El total como lo escribiría la cajera en el campo. */
    val textoDelCampo: String get() = "${totalCents / 100}.${(totalCents % 100).toString().padStart(2, '0')}"

    /** «4 de $500, 3 de $200, 4 de $100 y 4 tipos más»: «tipos», porque «y 1 más» se leía como una moneda más. */
    val resumen: String
        get() {
            val partes = PiezaDeEfectivo.entries.filter { cantidad(it) > 0 }.map { pieza ->
                "${cantidad(pieza)} de ${pieza.etiqueta}" + if (pieza == PiezaDeEfectivo.MONEDA_20) " en moneda" else ""
            } + listOfNotNull(otroCents.takeIf { it > 0 }?.let { "${ConteoSospechoso.pesos(it)} de otro importe" })
            if (partes.size <= PARTES_DEL_RESUMEN + 1) return partes.joinToString(", ")
            return partes.take(PARTES_DEL_RESUMEN).joinToString(", ") + " y ${partes.size - PARTES_DEL_RESUMEN} tipos más"
        }

    /** Para que sobreviva a girar la pantalla. */
    fun guardar(): List<String> = listOf(otro) + piezas.map { (pieza, n) -> "${pieza.name}=$n" }

    companion object {
        const val MAXIMO_DE_PIEZAS = 9_999
        private const val PARTES_DEL_RESUMEN = 3
        private val IMPORTE = Regex("^\\d{0,6}(\\.\\d{0,2})?$")

        fun recuperar(guardado: List<String>): ConteoDeEfectivo = ConteoDeEfectivo(
            piezas = guardado.drop(1).associate { PiezaDeEfectivo.valueOf(it.substringBefore('=')) to it.substringAfter('=').toInt() },
            otro = guardado.first(),
        )
    }
}
