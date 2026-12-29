package com.avoqado.pos.pos.domain

import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.pos.data.model.AutomaticosGuardados
import java.time.Instant

/**
 * Instante del SERVIDOR: `catalogAt` + lo transcurrido en el reloj monótono, que mover la hora del aparato no cambia. Tras reiniciar, lo
 * transcurrido sale del reloj del aparato contra su lectura al bajar, así que un reloj que ya iba mal no influye. Con el arranque de respaldo
 * «t…» (siempre en WINDOWS) el monótono puede no contar la suspensión, pero nunca cuenta de más: vale el que diga que pasó más tiempo. Nunca
 * antes de `catalogAt`.
 */
fun horaDelServidor(g: AutomaticosGuardados, arranqueAhora: String, transcurridoAhora: Long, relojAhora: Long): Instant {
    val catalogo = VenueDateTimeFormatter.parseIso(g.catalogAt) ?: return Instant.ofEpochMilli(relojAhora)
    val monotono = transcurridoAhora - g.transcurridoAlBajar
    val pared = relojAhora - g.relojDelAparatoAlBajar
    val transcurrido = when {
        g.arranque != arranqueAhora || monotono < 0 -> pared
        arranqueAhora.startsWith("t") -> maxOf(monotono, pared)
        else -> monotono
    }
    return catalogo.plusMillis(transcurrido.coerceAtLeast(0))
}
