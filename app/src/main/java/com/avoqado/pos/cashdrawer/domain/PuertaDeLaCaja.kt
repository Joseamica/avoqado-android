package com.avoqado.pos.cashdrawer.domain

import com.avoqado.pos.cashdrawer.data.CajaDelAparato
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.core.util.formatMoney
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
     * La sesión (gaveta) vigente de la caja [cajaId] (null = la principal). Salida A (hz:de3ca3e4:D1):
     * - la gaveta propia de Room gana SÓLO mientras su apertura sigue sin confirmar en la cola, o se confirmó SIN foto y todavía no
     *   llega una foto con su n.º ([propiaGana]);
     * - si no, manda la última foto aplicada cuando habla de ESA caja: su `abierta` (la de Room sólo si es la misma: [esLaDeRoom]);
     * - si no hay foto o habla de otra caja, Room;
     * - si este aparato cerró la gaveta que la foto dice abierta y ese cierre sigue en la cola ([cierrePropioGana]), manda Room.
     */
    fun sesionVigente(
        cajaId: String?,
        foto: CajaDelAparato?,
        sesionEnRoom: String?,
        propiaGana: Boolean,
        cierrePropioGana: Boolean = false,
        esLaDeRoom: (String) -> Boolean = { it == sesionEnRoom },
    ): String? {
        if (sesionEnRoom != null && propiaGana) return sesionEnRoom
        if (foto == null || foto.ninguna || normal(foto.id) != normal(cajaId)) return sesionEnRoom
        val deLaFoto = foto.abierta?.sesionId?.takeIf { it.isNotBlank() } ?: return null
        if (cierrePropioGana) return sesionEnRoom
        return if (sesionEnRoom != null && esLaDeRoom(deLaFoto)) sesionEnRoom else deLaFoto
    }

    private fun normal(id: String?) = id?.takeIf { it.isNotBlank() }

    // MARK: - La línea «antes de abrir» de la hoja

    /**
     * La línea de la hoja, o null si no hay nada cobrado antes de abrir. Dice de qué hora a qué hora cuenta, en la zona del negocio (no la del
     * aparato): lo que se cobre después de esa hora todavía no está en la cifra (hz:nube0000:nadb8e1e).
     */
    fun lineaAntesDeAbrir(antes: EfectivoAntesDeAbrir?, zona: ZoneId = VenueTimeZone.zoneId()): String? {
        if (antes == null || antes.cents <= 0) return null
        val monto = formatMoneyFromCents(antes.cents)
        val horas = "de ${horaCorta(antes.desdeMillis, zona)} a ${horaCorta(antes.hastaMillis, zona)}"
        return "Hoy ya se cobraron $monto en efectivo en esta caja antes de abrir ($horas). Se suman solos: cuenta el fondo sin esos $monto."
    }

    /** El nombre del campo del fondo: «Fondo (sin los $X)» si hay algo antes de abrir; si no, null (la hoja deja el suyo). */
    fun etiquetaDelFondo(antes: EfectivoAntesDeAbrir?): String? =
        antes?.takeIf { it.cents > 0 }?.let { "Fondo (sin los ${formatMoneyFromCents(it.cents)})" }

    /**
     * hz:nube0000:nadb8e1e: con cuánto empieza la caja (el fondo más lo ya cobrado), debajo del campo: quien tecleó TODO el cajón ve que
     * se pasó antes de abrir, no en el corte. null si no hay nada cobrado antes.
     */
    fun conCuantoEmpieza(fondoCents: Int, antes: EfectivoAntesDeAbrir?): String? =
        antes?.takeIf { it.cents > 0 }?.let {
            "Con esos ${formatMoneyFromCents(it.cents)}, la caja empieza con ${formatMoney((fondoCents.toLong() + it.cents) / 100.0)}."
        }

    private val HORA = DateTimeFormatter.ofPattern("H:mm")

    internal fun horaCorta(millis: Long, zona: ZoneId): String = HORA.format(Instant.ofEpochMilli(millis).atZone(zona))
}

/**
 * Lo cobrado en efectivo en esta caja antes de abrirla hoy, tal como lo dice el SERVIDOR (`/current.efectivoAntesDeAbrir`). La app no
 * le suma lo de su cola (vc-r4 #4, founder: opción C).
 */
data class EfectivoAntesDeAbrir(
    val cents: Int,
    val desdeMillis: Long,
    /** Cuándo se le preguntó, con la hora de este aparato. Sin default: sin esta hora, un importe viejo se lee como si fuera de ahora. */
    val hastaMillis: Long,
)
