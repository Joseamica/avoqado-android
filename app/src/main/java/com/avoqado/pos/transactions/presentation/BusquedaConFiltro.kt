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

    // Codex r1 #2: cuenta páginas que LLEGARON (no pedidos) desde la última vez que cambió lo que se ve, la consulta o la
    // búsqueda. Un pedido que falla no cuenta; una recarga a la página 1 o una búsqueda nueva empiezan otra tanda.
    private var desdePagina = -1
    private var visiblesAntes = -1
    private var consultaAntes: Any? = null

    // Codex r3: una página que falla (sin red, error del SERVIDOR, corte a media respuesta) detiene la tanda y ofrece el botón.
    // Adivinar cuándo reintentar solo según la red dejaba bucles y pausas heredadas; el botón es el reintento. Sólo se reanuda
    // sola si no se pidió por falta de red (ver [siguiente]). La borra lo mismo que reinicia la tanda.
    private var fallo = false

    /** [consulta]: filtros + texto buscado; [paginas]: las que ya están en la lista. */
    fun siguiente(filtros: TransactionFilters, consulta: Any, visibles: Int, paginas: Int, puedeMas: Boolean, conRed: Boolean): Paso {
        if (!filtros.hasActiveFilters) return Paso.NADA
        if (consulta != consultaAntes || visibles != visiblesAntes || paginas < desdePagina) {
            desdePagina = paginas
            fallo = false
        }
        consultaAntes = consulta; visiblesAntes = visibles
        if (!puedeMas) return Paso.NADA
        if (fallo) return Paso.OFRECER_MAS
        if (!conRed) return Paso.NADA
        return if (paginas - desdePagina >= tope) Paso.OFRECER_MAS else Paso.PEDIR
    }

    /** «Buscar en ventas anteriores»: cuenta otra vez desde aquí. */
    fun otraTanda(paginas: Int) {
        desdePagina = paginas
        fallo = false
    }

    /** La página pedida no llegó: se detiene hasta el botón, otra consulta o una recarga. */
    fun falloLaPagina() { fallo = true }

    /** Recarga a mano (jalar la lista): empieza otra tanda. */
    fun reiniciar() {
        consultaAntes = null
        fallo = false
    }

    companion object {
        const val PAGINAS_POR_TANDA = 5
        const val BUSCAR_EN_ANTERIORES = "Buscar en ventas anteriores"
        const val BUSCANDO_EN_ANTERIORES = "Buscando en ventas anteriores…"
    }
}
