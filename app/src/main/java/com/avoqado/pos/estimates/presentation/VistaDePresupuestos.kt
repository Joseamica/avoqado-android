package com.avoqado.pos.estimates.presentation

import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.estimates.data.ListaPorPaginas
import com.avoqado.pos.estimates.data.model.Estimate

/** Lo que se pinta: todos, o lo que se busca (hz:0ee8cafa:D4). */
data class VistaDePresupuestos(
    val estimates: List<Estimate>,
    /** De dónde salen las páginas que siguen. */
    val paginas: ListaPorPaginas,
    /** Cuántos hay, o hasta dónde se pudo buscar. */
    val resumen: String?,
    val buscando: Boolean = false,
    val falloAlBuscar: FalloDeLectura? = null,
)

/**
 * Al buscar se enseña de inmediato lo que ya está en el aparato y luego se le suma lo del SERVIDOR. Sin su respuesta se dice hasta dónde
 * se buscó: «No se encontraron» sólo cuando se buscó en todos.
 */
fun vistaDePresupuestos(lista: ListaPorPaginas, busqueda: ListaPorPaginas, tecleado: String): VistaDePresupuestos {
    val texto = tecleado.trim()
    if (texto.isEmpty()) {
        return VistaDePresupuestos(lista.estimates, lista, lista.total?.takeIf { it > 0 }?.let { cuantos(it, "presupuesto") })
    }
    val delServidor = busqueda.takeIf { it.texto == texto } ?: ListaPorPaginas(texto) // todavía no sale, o es de otro texto
    val hallados = (delServidor.estimates + lista.estimates.filter { it.coincideConBusqueda(texto) })
        .distinctBy { it.id }
        .sortedByDescending { it.createdAt }
    val fallo = delServidor.fallo
    val buscando = delServidor.pagina == 0 && fallo == null
    val enElAparato = lista.estimates.size
    return VistaDePresupuestos(
        estimates = hallados,
        paginas = delServidor,
        resumen = when {
            buscando -> "Buscando en todos…"
            fallo != null -> {
                val porque = if (fallo == FalloDeLectura.SIN_RED) "Sin conexión" else "El servidor no respondió bien"
                if (enElAparato == 0) "$porque: no se pudo buscar."
                else "$porque: sólo se buscó en ${if (enElAparato == 1) "el que ya está" else "los $enElAparato que ya están"} en este aparato."
            }
            delServidor.hayMas -> "Más de ${hallados.size} encontrados"
            hallados.isNotEmpty() -> cuantos(hallados.size, "encontrado")
            else -> null
        },
        buscando = buscando,
        falloAlBuscar = fallo,
    )
}

private fun cuantos(n: Int, que: String) = "%,d %s".format(java.util.Locale.US, n, if (n == 1) que else "${que}s")
