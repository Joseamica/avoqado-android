package com.avoqado.pos.transactions.presentation

import com.avoqado.pos.transactions.data.model.TransactionFilters

/**
 * hz:db9d6bcf:D2: los filtros de Ventas (forma de pago, mesero, importes) se aplican en el aparato sobre lo ya bajado, de 20 en
 * 20. Pedir más dependía de que se viera el último renglón: si un bloque entero no cumplía el filtro, no aparecía nada nuevo,
 * nadie volvía a pedir y la lista se acababa ahí (o salía vacía), aunque hubiera ventas más viejas que sí cumplían.
 *
 * Con un filtro puesto y el final de la lista a la vista, se sigue pidiendo sola mientras lo que llega no enseña nada nuevo,
 * hasta [tope] páginas seguidas; ahí se detiene y ofrece «Buscar en ventas anteriores» (un toque = otras [tope]). Así un
 * negocio con miles de cobros no dispara cientos de peticiones, y nunca se acaba en silencio.
 *
 * ponytail: el filtro sigue en el aparato; si algún día hace falta buscar en todo el historial de un jalón, el filtro va al
 * SERVIDOR (que hoy sólo acepta una forma de pago).
 */
internal class BusquedaConFiltro(private val tope: Int = PAGINAS_POR_TANDA) {
    enum class Paso { PEDIR, OFRECER_MAS, NADA }

    private var pedidasSinNada = 0
    private var visiblesAntes = -1
    private var filtrosAntes: TransactionFilters? = null

    /**
     * Qué hacer ahora, con el final de la lista a la vista (o la lista vacía). [visibles] = ventas que pasan el filtro;
     * [puedeMas] = hay más páginas y ninguna en camino.
     */
    fun siguiente(filtros: TransactionFilters, visibles: Int, puedeMas: Boolean, conRed: Boolean): Paso {
        if (!filtros.hasActiveFilters || !puedeMas || !conRed) return Paso.NADA
        // Apareció algo nuevo, o es otro filtro: empieza otra tanda.
        if (filtros != filtrosAntes || visibles != visiblesAntes) pedidasSinNada = 0
        filtrosAntes = filtros
        visiblesAntes = visibles
        if (pedidasSinNada >= tope) return Paso.OFRECER_MAS
        pedidasSinNada++
        return Paso.PEDIR
    }

    /** La cajera tocó «Buscar en ventas anteriores»: otra tanda. */
    fun otraTanda() {
        pedidasSinNada = 0
    }

    companion object {
        /** 5 páginas de 20 = 100 ventas por tanda. */
        const val PAGINAS_POR_TANDA = 5
        const val BUSCAR_EN_ANTERIORES = "Buscar en ventas anteriores"
    }
}
