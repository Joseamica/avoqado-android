package com.avoqado.pos.pos.domain

import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.pos.data.model.AutomaticosGuardados
import java.time.Instant

/**
 * Instante del SERVIDOR: `catalogAt` + lo transcurrido en el reloj monótono, que mover la hora del aparato no cambia. Tras reiniciar, o
 * con el arranque de respaldo «t…» (siempre en WINDOWS, cuyo monótono puede no contar la suspensión), lo transcurrido sale del reloj del
 * aparato contra su lectura al bajar, así que un reloj que ya iba mal no influye. Nunca antes de `catalogAt`.
 */
fun horaDelServidor(g: AutomaticosGuardados, arranqueAhora: String, transcurridoAhora: Long, relojAhora: Long): Instant {
    val catalogo = VenueDateTimeFormatter.parseIso(g.catalogAt) ?: return Instant.ofEpochMilli(relojAhora)
    val monotono = transcurridoAhora - g.transcurridoAlBajar
    val mismoArranque = g.arranque == arranqueAhora && !arranqueAhora.startsWith("t") && monotono >= 0
    val transcurrido = if (mismoArranque) monotono else relojAhora - g.relojDelAparatoAlBajar
    return catalogo.plusMillis(transcurrido.coerceAtLeast(0))
}
