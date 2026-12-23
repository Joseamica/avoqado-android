package com.avoqado.pos.settings.ajustes

import java.text.Normalizer

private val MARCAS_COMBINANTES = Regex("\\p{M}+")
private val ESPACIOS = Regex("\\s+")

/** Minúsculas y sin acentos («Cajón» → «cajon»). */
fun normalizar(texto: String): String =
    Normalizer.normalize(texto.lowercase(), Normalizer.Form.NFD).replace(MARCAS_COMBINANTES, "")

/**
 * Las entradas en cuyo título, descripción, sección o palabras clave aparece CADA palabra del texto, en cualquier orden y
 * sin acentos ni mayúsculas («cajon impresora» = «Impresoras y cajón»). Texto vacío o en blanco = nada. Conserva el orden
 * del catálogo.
 */
fun buscar(entradas: List<EntradaDeAjuste>, texto: String): List<EntradaDeAjuste> {
    val palabras = normalizar(texto).split(ESPACIOS).filter { it.isNotEmpty() }
    if (palabras.isEmpty()) return emptyList()
    return entradas.filter { e ->
        val todo = normalizar((listOf(e.titulo, e.descripcion, e.seccion.titulo) + e.palabras).joinToString(" "))
        palabras.all { it in todo }
    }
}
