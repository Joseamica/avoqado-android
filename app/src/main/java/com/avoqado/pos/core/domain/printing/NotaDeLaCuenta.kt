package com.avoqado.pos.core.domain.printing

import com.avoqado.pos.printing.data.model.MARCA_NEGRITA_ENCABEZADO

/**
 * hz:15ec4b14:D25 · Cómo le dice la cocina a una cuenta: [etiqueta] («Mesa 5 · Para llevar»; `null` = no se sabe, nunca se adivina) y la nota
 * que escribió el MESERO en «Nombre y notas» («alérgico a la nuez»). Van juntas: quien manda algo a cocina no puede olvidar una.
 */
data class LetreroDeCocina(val etiqueta: String?, val nota: String?)

/** La nota en un solo renglón; sin texto, `null`. Los saltos se vuelven espacios: la impresora quita los controles y pegaría las palabras. */
fun notaParaCocina(texto: String?): String? = texto?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() }

/** Los renglones de la nota en la hoja de cocina. Vacío sin nota: la hoja sale idéntica a la de siempre. */
fun lineasDeNota(nota: String?): List<String> = listOfNotNull(notaParaCocina(nota)?.let { "${MARCA_NEGRITA_ENCABEZADO}NOTA: $it" })

/** Lo que dice en grande la hoja que sale cuando la nota cambió con algo ya enviado. */
fun textoDeNotaCambiada(nota: String?): String = notaParaCocina(nota) ?: "SE QUITÓ LA NOTA"

const val CAMBIO_LA_NOTA = "CAMBIÓ LA NOTA"

/** El renglón de esa hoja se reconoce por su cuenta («nota:<id>»), no por un producto. */
const val RENGLON_DE_NOTA = "nota:"
