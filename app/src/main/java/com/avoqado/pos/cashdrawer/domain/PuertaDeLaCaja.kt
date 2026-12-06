package com.avoqado.pos.cashdrawer.domain

import com.avoqado.pos.cashdrawer.data.CajaDelAparato
import com.avoqado.pos.core.util.formatMoneyFromCents
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Qué hace un cobro que empieza el POS con la caja de este aparato (Task 16, hz:de3ca3e4:D1). */
sealed interface DecisionDeCaja {
    /** Cobra como siempre: la caja está abierta, el aparato está en «Ninguna» o no se sabe nada de su caja (SERVIDOR viejo). */
    data object Pasa : DecisionDeCaja

    /** La caja está cerrada y quien cobra puede abrirla: sale «Abrir caja «X»» y la venta sigue sola al abrir. */
    data class PedirAbrir(val nombre: String, val fondoSugeridoCents: Int? = null) : DecisionDeCaja

    /** La caja está cerrada y quien cobra no puede abrirla: aviso y no se cobra (el carrito no se pierde). */
    data class AvisarCerrada(val nombre: String) : DecisionDeCaja {
        val texto: String get() = PuertaDeLaCaja.textoCajaCerrada(nombre)
    }
}

/**
 * 🔴 LA PUERTA DEL COBRO (Task 16). Pura: sin red, sin Room, sin reloj. Decide con lo que el aparato ya tiene —el sondeo, la caja
 * guardada y Room— y nunca espera a la red.
 */
object PuertaDeLaCaja {

    fun tituloAbrir(nombre: String) = "Abrir caja «$nombre»"

    fun textoCajaCerrada(nombre: String) = "La caja «$nombre» está cerrada. Pide a un gerente o a la cajera que la abra."

    /**
     * @param caja la caja del aparato (null = no se sabe: SERVIDOR viejo o aparato sin varias cajas ⇒ como hoy, sin puerta).
     * @param abierta lo que dice [sesionVigente] de ESA caja.
     * @param puedeAbrir `RoleManager.canManageCashDrawer` (la misma regla que enseña «Caja» en «Más»; vc-r1 #14).
     */
    fun decidir(caja: CajaDelAparato?, abierta: Boolean, puedeAbrir: Boolean): DecisionDeCaja = when {
        caja == null -> DecisionDeCaja.Pasa
        caja.ninguna -> DecisionDeCaja.Pasa
        abierta -> DecisionDeCaja.Pasa
        puedeAbrir -> DecisionDeCaja.PedirAbrir(nombreDe(caja), fondoSugeridoCents = null)
        else -> DecisionDeCaja.AvisarCerrada(nombreDe(caja))
    }

    private fun nombreDe(caja: CajaDelAparato) = caja.nombre.takeIf { it.isNotBlank() } ?: "Caja principal"

    /**
     * La sesión (gaveta) vigente de la caja [cajaId] (null = la principal), vc-r2 #8, vc-r3 #1 y #6:
     * - una apertura de ESTE aparato guardada después de la última respuesta del sondeo, o todavía en la cola, gana
     *   ([aperturaLocalGana]) hasta la siguiente respuesta que llegue después de subirla;
     * - si no, manda el sondeo cuando ya contestó y habla de ESA caja: su `abierta` (la de Room sólo si es la misma: [esLaDeRoom]);
     * - si el sondeo no ha contestado o habla de otra caja, Room;
     * - vc-r3-final #1: si este aparato cerró la gaveta que el sondeo dice abierta DESPUÉS de esa respuesta (cierre en la cola, o
     *   subido sin respuesta nueva: [cierreLocalGana]), ese «abierta» ya no vale y manda Room.
     */
    fun sesionVigente(
        cajaId: String?,
        sondeo: CajaDelAparato?,
        sesionEnRoom: String?,
        aperturaLocalGana: Boolean,
        cierreLocalGana: Boolean = false,
        esLaDeRoom: (String) -> Boolean = { it == sesionEnRoom },
    ): String? {
        if (sesionEnRoom != null && aperturaLocalGana) return sesionEnRoom
        if (sondeo == null || sondeo.ninguna || normal(sondeo.id) != normal(cajaId)) return sesionEnRoom
        val delSondeo = sondeo.abierta?.sesionId?.takeIf { it.isNotBlank() } ?: return null
        if (cierreLocalGana) return sesionEnRoom
        return if (sesionEnRoom != null && esLaDeRoom(delSondeo)) sesionEnRoom else delSondeo
    }

    private fun normal(id: String?) = id?.takeIf { it.isNotBlank() }

    // MARK: - La línea «antes de abrir» de la hoja

    /** La línea de la hoja, o null si no hay nada cobrado antes de abrir. */
    fun lineaAntesDeAbrir(antes: EfectivoAntesDeAbrir?, zona: ZoneId = ZoneId.systemDefault()): String? {
        if (antes == null || antes.cents <= 0) return null
        val monto = formatMoneyFromCents(antes.cents)
        val hora = horaCorta(antes.desdeMillis, zona)
        // vc-r3-final #2 (D): «se suman solos» sólo si el SERVIDOR ya los tiene; lo que sigue en la cola se suma al subir.
        return when {
            antes.deEsteAparato ->
                "Este aparato ya cobró $monto en efectivo antes de abrir (desde las $hora). Se suman a la caja al subir y no cambian tu fondo: cuéntalo sin esos $monto."
            antes.enLaColaCents > 0 ->
                "Hoy ya se cobraron $monto en efectivo en esta caja antes de abrir (desde las $hora); ${formatMoneyFromCents(antes.enLaColaCents)} de este aparato se suman al subir. No cambian tu fondo: cuéntalo sin esos $monto."
            else ->
                "Hoy ya se cobraron $monto en efectivo en esta caja antes de abrir (desde las $hora). Se suman solos: cuenta el fondo sin esos $monto."
        }
    }

    /** El nombre del campo del fondo: «Fondo (sin los $X)» si hay algo antes de abrir; si no, null (la hoja deja el suyo). */
    fun etiquetaDelFondo(antes: EfectivoAntesDeAbrir?): String? =
        antes?.takeIf { it.cents > 0 }?.let { "Fondo (sin los ${formatMoneyFromCents(it.cents)})" }

    private val HORA = DateTimeFormatter.ofPattern("H:mm")

    internal fun horaCorta(millis: Long, zona: ZoneId): String = HORA.format(Instant.ofEpochMilli(millis).atZone(zona))
}

/**
 * Lo cobrado en efectivo en esta caja antes de abrirla hoy: del SERVIDOR (`/current.efectivoAntesDeAbrir`) más lo que este aparato aún
 * tiene en la cola. [deEsteAparato]: todo viene de la cola (el SERVIDOR no contestó o no tenía nada). [enLaColaCents]: con respuesta
 * del SERVIDOR, la parte de [cents] que todavía no sube (vc-r3-final #2).
 */
data class EfectivoAntesDeAbrir(val cents: Int, val desdeMillis: Long, val deEsteAparato: Boolean, val enLaColaCents: Int = 0)
