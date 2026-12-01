package com.avoqado.pos.settings.ajustes

import java.text.Normalizer

private val MARCAS_COMBINANTES = Regex("\\p{M}+")

/** Minúsculas y sin acentos («Cajón» → «cajon»). */
fun normalizar(texto: String): String =
    Normalizer.normalize(texto.lowercase(), Normalizer.Form.NFD).replace(MARCAS_COMBINANTES, "")

/**
 * Las entradas cuyo título, descripción, sección o palabras clave contienen el texto, sin acentos ni mayúsculas.
 * Texto vacío o en blanco = nada. Conserva el orden del catálogo.
 */
fun buscar(entradas: List<EntradaDeAjuste>, texto: String): List<EntradaDeAjuste> {
    val q = normalizar(texto).trim()
    if (q.isEmpty()) return emptyList()
    return entradas.filter { e ->
        (listOf(e.titulo, e.descripcion, e.seccion.titulo) + e.palabras).any { q in normalizar(it) }
    }
}
