package com.avoqado.pos.cashdrawer.presentation

import com.avoqado.pos.cashdrawer.data.EndOfDaySummary
import com.avoqado.pos.core.util.DiaDeNegocio
import com.avoqado.pos.core.util.Plurales
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.core.util.formatMoneyFromCents
import java.time.Instant
import java.time.format.DateTimeFormatter

/** Un renglón de la tabla «Debe haber · Contado · Diferencia» del «Cierre del día», ya en texto. */
data class FilaDelCierre(
    val caja: String,
    val debeHaber: String,
    val contado: String,
    val diferencia: String,
    val esTotal: Boolean = false,
    /** Un renglón que cuelga de la caja de arriba («Llegó después del corte»): se pinta tenue y con sangría. */
    val esDetalle: Boolean = false,
)

/** Sin red: la caja de ESTE aparato, con lo que Room sabe (Task 17). [debeHaberCents] null = no se enseña (conteo ciego). */
data class CierreLocal(val nombreDeLaCaja: String, val debeHaberCents: Int?)

/**
 * 🔴 «Cierre del día» por caja (varias cajas, hz:de3ca3e4:D1, Task 17, decisión 15). Pura: la pantalla sólo pinta lo que sale de aquí.
 *
 * - Con un SERVIDOR nuevo (`porCaja`): una fila por caja, «Sin caja» como fila (si no es cero) y «Total».
 * - Sin `cash-drawer:view-expected` (conteo ciego): «Debe haber» y «Diferencia» dicen [SE_REVELA].
 * - Una caja abierta ya no frena el día: es un aviso amarillo que lleva a «Caja»; el letrero de arriba sale de `listoParaCerrar`.
 * - Con un SERVIDOR viejo (sin `porCaja`): [tabla] es null y la pantalla pinta lo de hoy.
 */
object CierreDelDiaPorCaja {
    const val DEBE_HABER = "Debe haber"
    const val CONTADO = "Contado"
    const val DIFERENCIA = "Diferencia"
    const val TOTAL = "Total"
    const val SIN_CAJA = "Sin caja"
    const val SE_REVELA = "Se revela al cerrar la caja"
    const val SIN_DATO = "—"
    const val ABIERTA = " (abierta)"
    const val NOMBRE_DE_LA_PRINCIPAL = "Caja principal"
    const val LLEGO_DESPUES = "Llegó después del corte"

    /** Aviso sin red: lo de este aparato se ve, lo de los demás llega al reconectar. */
    const val AVISO_SIN_RED =
        "Sin conexión: sólo se ve la caja de este aparato. Las ventas del día y las demás cajas aparecen al recuperar la conexión."

    private val HORA = DateTimeFormatter.ofPattern("H:mm")

    /**
     * «Desde las 4:00 · todos los aparatos»: la hora REAL desde la que cuenta el SERVIDOR (el `from` del resumen; el día de negocio
     * empieza a las 4:00, y un SERVIDOR que todavía corta a medianoche da 0:00). Sin `from` legible, la hora de corte (4:00).
     */
    fun encabezado(from: String?, zona: String? = null): String {
        val hora = from?.let { f -> runCatching { VenueTimeZone.at(Instant.parse(f), zona).format(HORA) }.getOrNull() }
            ?: "${DiaDeNegocio.HORA_DE_CORTE}:00"
        return "Desde las $hora · todos los aparatos"
    }

    /** El letrero de arriba: `listoParaCerrar` (las cajas abiertas no cuentan) si vino; si no, `readyToClose` como hoy. */
    fun listoParaCerrar(s: EndOfDaySummary): Boolean = s.listoParaCerrar ?: s.readyToClose

    /** ¿Es un SERVIDOR que ya habla de cajas? Sin `porCaja`, la pantalla sigue como hoy (renglón de cajas abiertas que frena). */
    fun hablaDeCajas(s: EndOfDaySummary): Boolean = s.porCaja != null

    /** La tabla, o null con un SERVIDOR viejo. Vacía si en el día no hubo cajas ni efectivo sin caja. */
    fun tabla(s: EndOfDaySummary, puedeVerEsperado: Boolean): List<FilaDelCierre>? {
        val filas = s.porCaja ?: return null
        val sinCaja = s.sinCajaCents?.takeIf { it != 0 }
        if (filas.isEmpty() && sinCaja == null) return emptyList()
        fun esperado(cents: Int?) = if (!puedeVerEsperado) SE_REVELA else cents?.let(::dinero) ?: SIN_DATO
        val cajas = filas.flatMap { f ->
            val caja = FilaDelCierre(
                caja = (f.nombre.takeIf { it.isNotBlank() } ?: NOMBRE_DE_LA_PRINCIPAL) + if (f.abierta) ABIERTA else "",
                debeHaber = esperado(f.debeHaberCents),
                contado = f.contadoCents?.let(::dinero) ?: SIN_DATO,
                diferencia = esperado(f.diferenciaCents),
            )
            // hz:e442c30d:D2: el SERVIDOR ya lo suma al «Debe haber» del Total; sin su renglón la columna no cuadra. En conteo ciego no
            // se enseña (revelaría el esperado), igual que el resto de la columna.
            val llego = f.llegoDespuesCents?.takeIf { it != 0 && puedeVerEsperado }
                ?.let { FilaDelCierre(LLEGO_DESPUES, (if (it > 0) "+" else "") + dinero(it), SIN_DATO, SIN_DATO, esDetalle = true) }
            listOfNotNull(caja, llego)
        }
        // «Sin caja» no es una gaveta: no revela el esperado de ninguna, así que se enseña también en conteo ciego.
        val filaSinCaja = sinCaja?.let { FilaDelCierre(SIN_CAJA, dinero(it), SIN_DATO, SIN_DATO) }
        val total = s.porCajaTotal
        val contados = filas.mapNotNull { it.contadoCents }
        val filaTotal = FilaDelCierre(
            caja = TOTAL,
            debeHaber = esperado(total?.debeHaberCents),
            contado = if (contados.isEmpty()) SIN_DATO else dinero(total?.contadoCents ?: contados.sum()),
            diferencia = esperado(total?.diferenciaCents ?: filas.mapNotNull { it.diferenciaCents }.takeIf { it.isNotEmpty() }?.sum()),
            esTotal = true,
        )
        return cajas + listOfNotNull(filaSinCaja) + filaTotal
    }

    /**
     * El aviso que NO frena: «1 caja sin cerrar · Barra · Ir a Caja». null = ninguna abierta, o SERVIDOR viejo (ahí sigue el renglón
     * de hoy). Cuenta cajas, no sesiones.
     */
    fun avisoDeCajasSinCerrar(s: EndOfDaySummary): String? {
        val abiertas = s.porCaja?.filter { it.abierta } ?: return null
        if (abiertas.isEmpty()) return null
        val nombres = abiertas.map { it.nombre.takeIf { n -> n.isNotBlank() } ?: NOMBRE_DE_LA_PRINCIPAL }.distinct()
        return "${Plurales.contar(nombres.size, "caja sin cerrar", "cajas sin cerrar")} · ${nombres.joinToString(", ")} · Ir a Caja"
    }

    /** Sin red: la fila de la caja de este aparato (sin contado ni diferencia: sigue abierta). */
    fun tablaLocal(local: CierreLocal): List<FilaDelCierre> = listOf(
        FilaDelCierre(
            caja = local.nombreDeLaCaja + ABIERTA,
            debeHaber = local.debeHaberCents?.let(::dinero) ?: SE_REVELA,
            contado = SIN_DATO,
            diferencia = SIN_DATO,
        ),
    )

    private fun dinero(cents: Int) = formatMoneyFromCents(cents)
}
