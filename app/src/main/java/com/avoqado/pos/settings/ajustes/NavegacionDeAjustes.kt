package com.avoqado.pos.settings.ajustes

/** Un paso de la pila de navegación de Ajustes: secciones → renglones de una sección → una página. */
sealed interface Nivel {
    data object Secciones : Nivel
    data class Seccion(val seccion: SeccionDeAjustes) : Nivel
    data class Pagina(val id: String) : Nivel
}

/** Lo que se dibuja en cada columna. */
sealed interface Columna {
    data class ListaDeSecciones(val seleccionada: SeccionDeAjustes?) : Columna
    data class RenglonesDe(val seccion: SeccionDeAjustes, val seleccionado: String?) : Columna
    data class Pagina(val id: String) : Columna
}

/** `izquierda` es null en pantalla estrecha: sólo se ve el último nivel. */
data class Distribucion(val izquierda: Columna?, val derecha: Columna)

sealed interface AccionDeAjuste {
    data class Navegar(val pila: List<Nivel>) : AccionDeAjuste
    data class AbrirEnlace(val url: String) : AccionDeAjuste
    data object Nada : AccionDeAjuste
}

private const val ANCHO_DOS_COLUMNAS_DP = 840

fun anchaPara(screenWidthDp: Int): Boolean = screenWidthDp >= ANCHO_DOS_COLUMNAS_DP

fun pilaHacia(entrada: EntradaDeAjuste): List<Nivel> =
    listOf(Nivel.Secciones, Nivel.Seccion(entrada.seccion), Nivel.Pagina(entrada.id))

/** Quita el último nivel; desde la raíz (`[Secciones]`) devuelve null: se sale de Ajustes a «Más». */
fun List<Nivel>.regresar(): List<Nivel>? = if (size <= 1) null else dropLast(1)

/** Cambia la página abierta por otra de la misma sección. */
fun List<Nivel>.irAHermana(id: String): List<Nivel> = filterNot { it is Nivel.Pagina } + Nivel.Pagina(id)

/**
 * Qué pasa al tocar un renglón. (F7)
 * No disponible → nada; liga al panel → abrir el enlace, desde donde sea; página desde la columna de vecinos → cambia de
 * página sin apilar otra; página desde cualquier otro lugar → camino completo.
 */
fun accionAlTocar(entrada: EntradaDeAjuste, pila: List<Nivel>, deVecinos: Boolean): AccionDeAjuste = when {
    entrada.razonNoDisponible != null -> AccionDeAjuste.Nada
    entrada.destino is DestinoDeAjuste.Panel -> AccionDeAjuste.AbrirEnlace(entrada.destino.url)
    deVecinos -> AccionDeAjuste.Navegar(pila.irAHermana(entrada.id))
    else -> AccionDeAjuste.Navegar(pilaHacia(entrada))
}

fun distribucion(pila: List<Nivel>, ancha: Boolean, primera: SeccionDeAjustes): Distribucion {
    val ultimo = pila.lastOrNull() ?: Nivel.Secciones
    if (!ancha) {
        return Distribucion(
            izquierda = null,
            derecha = when (ultimo) {
                is Nivel.Secciones -> Columna.ListaDeSecciones(null)
                is Nivel.Seccion -> Columna.RenglonesDe(ultimo.seccion, null)
                is Nivel.Pagina -> Columna.Pagina(ultimo.id)
            },
        )
    }
    return when (ultimo) {
        is Nivel.Secciones -> Distribucion(Columna.ListaDeSecciones(primera), Columna.RenglonesDe(primera, null))
        is Nivel.Seccion -> Distribucion(Columna.ListaDeSecciones(ultimo.seccion), Columna.RenglonesDe(ultimo.seccion, null))
        is Nivel.Pagina -> {
            val seccion = pila.filterIsInstance<Nivel.Seccion>().lastOrNull()?.seccion ?: primera
            Distribucion(Columna.RenglonesDe(seccion, ultimo.id), Columna.Pagina(ultimo.id))
        }
    }
}

private const val TEXTO_SECCIONES = "S"
private const val PREFIJO_SECCION = "sec:"
private const val PREFIJO_PAGINA = "pag:"

/** Para guardar la pila en `rememberSaveable`. */
fun List<Nivel>.aTexto(): List<String> = map {
    when (it) {
        is Nivel.Secciones -> TEXTO_SECCIONES
        is Nivel.Seccion -> PREFIJO_SECCION + it.seccion.name
        is Nivel.Pagina -> PREFIJO_PAGINA + it.id
    }
}

/** Lo contrario de [aTexto]; null si el texto no es una pila válida (`[S]`, `[S, Sec]` o `[S, Sec, Pag]`). */
fun pilaDesdeTexto(texto: List<String>): List<Nivel>? {
    val pila = texto.map { t ->
        when {
            t == TEXTO_SECCIONES -> Nivel.Secciones
            t.startsWith(PREFIJO_SECCION) ->
                SeccionDeAjustes.entries.firstOrNull { it.name == t.removePrefix(PREFIJO_SECCION) }?.let { Nivel.Seccion(it) }
            t.startsWith(PREFIJO_PAGINA) ->
                t.removePrefix(PREFIJO_PAGINA).takeIf { it.isNotBlank() }?.let { Nivel.Pagina(it) }
            else -> null
        } ?: return null
    }
    val formaValida = pila.size in 1..3 &&
        pila[0] is Nivel.Secciones &&
        (pila.size < 2 || pila[1] is Nivel.Seccion) &&
        (pila.size < 3 || pila[2] is Nivel.Pagina)
    return pila.takeIf { formaValida }
}
