package com.avoqado.pos.core.domain.printing

import com.avoqado.pos.printing.data.model.MARCA_NEGRITA_ENCABEZADO

/**
 * hz:15ec4b14:D25 · Cómo le dice la cocina a una cuenta: [etiqueta] («Mesa 5 · Para llevar»; `null` = no se sabe, nunca se adivina) y la nota
 * que escribió el MESERO en «Nombre y notas» («alérgico a la nuez»). Van juntas: quien manda algo a cocina no puede olvidar una.
 */
data class LetreroDeCocina(val etiqueta: String?, val nota: String?, val cuenta: CuentaDeLaNota? = null)

/**
 * De qué cuenta es la nota de una hoja y hasta qué fila de la cola de este aparato se leyó al armarla. Viaja con la hoja: si sale tarde, se vuelve
 * a leer justo antes de imprimirla ([com.avoqado.pos.tables.data.TableServiceRepository.notaDeHoy]) y la cocina nunca lee la de entonces.
 */
@kotlinx.serialization.Serializable
data class CuentaDeLaNota(val id: String, val hasta: Long)

/** Lo que dice la nota ahora; [texto] `null` = la cuenta no tiene. Sin poder saberlo no hay [NotaDeHoy]. */
data class NotaDeHoy(val texto: String?)

/** La nota en un solo renglón; sin texto, `null`. Los saltos se vuelven espacios: la impresora quita los controles y pegaría las palabras. */
fun notaParaCocina(texto: String?): String? = texto?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() }

/** Con esto empieza el renglón de la nota en el encabezado de la hoja. */
const val INICIO_DE_LA_NOTA = MARCA_NEGRITA_ENCABEZADO + "NOTA: "

/** Los renglones de la nota en la hoja de cocina. Vacío sin nota: la hoja sale idéntica a la de siempre. */
fun lineasDeNota(nota: String?): List<String> = listOfNotNull(notaParaCocina(nota)?.let { INICIO_DE_LA_NOTA + it })

/** El encabezado de una hoja que sale tarde: la nota que traía, por la de ahora. */
fun List<String>?.conLaNota(hoy: NotaDeHoy): List<String>? =
    (orEmpty().filterNot { it.startsWith(INICIO_DE_LA_NOTA) } + lineasDeNota(hoy.texto)).ifEmpty { null }

/** En vez de la nota cuando no se pudo leer y este aparato nunca abrió la cuenta: la cocina no puede creer que no hay alergias. */
const val NOTA_SIN_CONFIRMAR = "SIN CONFIRMAR. Pregunta al mesero si hay alergias"

/** Lo que dice en grande la hoja que sale cuando la nota cambió con algo ya enviado. */
fun textoDeNotaCambiada(nota: String?): String = notaParaCocina(nota) ?: "SE QUITÓ LA NOTA"

const val CAMBIO_LA_NOTA = "CAMBIÓ LA NOTA"

/** El renglón de esa hoja se reconoce por su cuenta («nota:<id>»), no por un producto. */
const val RENGLON_DE_NOTA = "nota:"
