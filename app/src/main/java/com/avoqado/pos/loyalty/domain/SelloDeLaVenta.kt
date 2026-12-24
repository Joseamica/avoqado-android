package com.avoqado.pos.loyalty.domain

import com.avoqado.pos.loyalty.data.SaleStampOutcome
import com.avoqado.pos.loyalty.data.SaleStampReason
import com.avoqado.pos.loyalty.data.StampThisSale

/**
 * Textos del renglón del sello en «Cobro exitoso». 🔴 Espejo EXACTO de iOS (mismo contrato): cambiar uno aquí sin
 * cambiarlo allá hace que el cajero lea cosas distintas según el aparato.
 */
object TextosDelSello {
    const val PREMIO_POR_COBRAR = "🎁 ¡Completó su tarjeta! Tiene un premio por cobrar"
    const val SELLO_SUMADO_SIN_CUENTA = "✓ +1 sello"
    const val OTRO_CLIENTE = "Esta venta ya sumó su sello a otro cliente"
    const val YA_RECIBIO_HOY = "Ya recibió su sello de hoy"
    const val FUERA_DE_PLAZO = "Pasaron más de 24 h: esta venta no suma sello"
    const val NO_PAGADA = "Esta venta no está pagada completa: no suma sello"
    /** Tarjeta de sellos fase 1: el negocio dijo qué da sello y la venta no trae nada de eso (`NOT_QUALIFYING`). */
    const val NO_SUMA_SELLO = "Esta compra no suma sello"
    const val SE_SUMA_AL_SINCRONIZAR = "El sello se suma al sincronizar"
    const val SIN_RED_AL_AGREGAR_CLIENTE =
        "Sin conexión: agrégalo cuando vuelva la red. Tienes 24 h para que sume el sello."

    /** Venta encolada que aún no sube: sin el id que le dé el servidor no hay a qué pago ligar al cliente. */
    const val VENTA_SIN_SINCRONIZAR =
        "Esta venta aún no se sincroniza. Agrega el cliente cuando aparezca «Venta sincronizada»."

    /**
     * D14: cobro con tarjeta que sí pasó, pero el servidor aún no dice cuál es su pago (la tablet perdió la red al
     * confirmarlo). Sin su pago no se liga a nada: «el último del mismo importe» podía ser otra venta.
     */
    const val COBRO_SIN_CONFIRMAR_AL_AGREGAR_CLIENTE =
        "Este cobro aún no se confirma con el servidor. Vuelve a tocar «Agregar cliente» en un momento."

    fun selloSumado(stampsEarned: Int, stampsRequired: Int): String =
        "✓ +1 sello · $stampsEarned de $stampsRequired"

    // MARK: - Aviso del escaneo de la tarjeta digital (D50, hz:b37dd7ea:D50): va después del avance, «3 de 7 sellos · …».
    const val ESTA_COMPRA_SUMA = "esta compra le suma otro"
    const val ESTA_COMPRA_YA_SELLO_HOY = "ya recibió su sello de hoy"
    const val ESTA_COMPRA_SELLOS_APAGADOS = "la tarjeta de sellos está apagada"
    const val ESTA_COMPRA_NO_SUMA = "esta compra no suma sello"

    /**
     * Lo que el aviso dice de ESTA compra. Sin el dato (servidor viejo), lo de siempre; una razón nueva no promete el sello.
     * `UNCHECKED` (el servidor no pudo comprobar a tiempo) → null: el aviso sólo enseña el avance, sin prometer ni negar.
     * [califica] = la cuenta trae algo de lo que el negocio dijo que da sello (`ventaCalifica`): va después de «sellos apagados» y
     * antes del tope del día, y no depende del pronóstico (la regla se lee aparte, así que vale aunque salga `UNCHECKED`).
     * [puedeQuedarSinSello] = el premio o un descuento de la cuenta puede dejar en $0 lo único que da sello (`puedeDejarSinSello`):
     * se calla la PROMESA «le suma otro» (sólo queda el avance); lo negativo del programa se sigue diciendo.
     */
    fun estaCompra(pronostico: StampThisSale?, califica: Boolean = true, puedeQuedarSinSello: Boolean = false): String? = when {
        pronostico != null && !pronostico.willStamp && pronostico.reason == "STAMPS_DISABLED" -> ESTA_COMPRA_SELLOS_APAGADOS
        !califica -> ESTA_COMPRA_NO_SUMA
        (pronostico == null || pronostico.willStamp) && puedeQuedarSinSello -> null
        pronostico == null || pronostico.willStamp -> ESTA_COMPRA_SUMA
        pronostico.reason == "DAILY_LIMIT_REACHED" -> ESTA_COMPRA_YA_SELLO_HOY
        pronostico.reason == "UNCHECKED" -> null
        else -> ESTA_COMPRA_NO_SUMA
    }

    // MARK: - Tarjetita de sellos (21-oct)
    /** «+1 sello» / «+2 sellos». */
    fun sellos(n: Int): String = if (n == 1) "+1 sello" else "+$n sellos"

    /** Servidor nuevo (manda `stampsAdded`): «✓ +2 sellos · Buen Fin sello doble». */
    fun selloSumadoConPromo(n: Int, promo: String?, earned: Int, required: Int): String =
        "✓ ${sellos(n)}" + (promo?.trim()?.takeIf { it.isNotEmpty() }?.let { " · $it" } ?: "") +
            (if (earned > 0 && required > 0) " · $earned de $required" else "")
    const val TITULO_COMPLETA = "¡Completó su tarjeta!"

    fun cuenta(llenos: Int, total: Int): String = "$llenos de $total"

    fun faltan(faltan: Int, premio: String?): String {
        val verbo = if (faltan == 1) "Falta" else "Faltan"
        return if (premio.isNullOrBlank()) "$verbo $faltan para el premio" else "$verbo $faltan para: $premio"
    }

    fun premioPorCobrar(premio: String?): String =
        if (premio.isNullOrBlank()) "Tiene un premio por cobrar" else "Tiene un premio por cobrar: $premio"

    /** Completó, pero el premio ya se cobró (p. ej. desde otro aparato): no se promete «por cobrar». */
    fun premioGanado(premio: String?): String = if (premio.isNullOrBlank()) "Ganó su premio" else "Ganó: $premio"
}

/**
 * La tarjetita de «Cobro exitoso» cuando la venta SÍ sumó: [llenos] de [total] de SU cartilla y el premio. [completa] =
 * esa cartilla ya está llena; [porCobrar] = y el premio sigue sin cobrar.
 */
data class TarjetaDelSello(
    val llenos: Int,
    val total: Int,
    val completa: Boolean,
    val premio: String?,
    val porCobrar: Boolean = false,
    /** Sellos que dio ESTA venta (para animar los últimos N círculos); 1 si el servidor no lo dice. */
    val sellosNuevos: Int = 1,
    /** Nombre de la promoción que dio estos sellos («Buen Fin sello doble»), si el servidor lo manda. */
    val promocion: String? = null,
) {
    val titulo: String
        get() = (if (completa) TextosDelSello.TITULO_COMPLETA else TextosDelSello.sellos(sellosNuevos)) +
            (promocion?.let { " · $it" } ?: "")
    val cuenta: String get() = TextosDelSello.cuenta(llenos, total)
    val pie: String
        get() = when {
            !completa -> TextosDelSello.faltan(total - llenos, premio)
            porCobrar -> TextosDelSello.premioPorCobrar(premio)
            else -> TextosDelSello.premioGanado(premio)
        }

    /** Lo que lee TalkBack, en una sola frase. */
    val descripcion: String get() = "$titulo. $cuenta sellos. $pie"
}

/**
 * null = no se pinta tarjetita y queda el renglón de texto: no sumó, sellos apagados, servidor viejo sin `saleCard`, o
 * una cartilla sin tamaño. 🔴 Nunca se deduce de `stampsEarned` (es la cartilla abierta HOY, no la de la venta).
 */
fun tarjetaDelSello(outcome: SaleStampOutcome?): TarjetaDelSello? {
    if (outcome == null || !outcome.stampsEnabled || !outcome.stamped) return null
    val cartilla = outcome.saleCard ?: return null
    val total = cartilla.stampsRequired
    if (total < 1) return null
    val completa = cartilla.completed
    return TarjetaDelSello(
        llenos = if (completa) total else cartilla.stampsEarned.coerceIn(0, total),
        total = total,
        completa = completa,
        premio = cartilla.rewardLabel?.trim()?.takeIf { it.isNotEmpty() },
        porCobrar = completa && cartilla.rewardPending,
        sellosNuevos = (outcome.stampsAdded ?: 1).coerceAtLeast(1),
        promocion = outcome.promotionName?.trim()?.takeIf { it.isNotEmpty() },
    )
}

// MARK: - ¿Caben los círculos? (espejo EXACTO de iOS: mismos números)
const val MAX_CIRCULOS_DE_SELLO = 12
const val SEPARACION_DE_SELLOS = 4f
const val SELLO_MINIMO = 22f
const val SELLO_MAXIMO = 30f

/**
 * Tamaño de cada círculo (en dp/pt) si los [total] sellos más el premio caben en [ancho]; null = no caben y va la
 * barra. Con más de [MAX_CIRCULOS_DE_SELLO] siempre barra: 20 puntitos no se leen aunque quepan.
 */
fun tamanoDeSello(ancho: Float, total: Int): Float? {
    if (total < 1 || total > MAX_CIRCULOS_DE_SELLO) return null
    val tamano = (ancho - SEPARACION_DE_SELLOS * total) / (total + 1)
    return if (tamano < SELLO_MINIMO) null else tamano.coerceAtMost(SELLO_MAXIMO)
}

/**
 * Qué texto se pinta para el sello de una venta. null = NADA: programa de sellos apagado, servidor viejo sin el campo,
 * o un motivo que no le dice nada al cajero (PENDING tras el reintento, ERROR, o uno que esta versión no conoce).
 */
fun textoDelSello(outcome: SaleStampOutcome?): String? {
    if (outcome == null || !outcome.stampsEnabled) return null
    if (outcome.stamped) {
        // Servidor nuevo: dice cuántos sellos dio la venta y `saleCard.completed` decide «Completó» (con un sello que
        // pasa a la cartilla nueva, la abierta arranca en 1, no en 0).
        outcome.stampsAdded?.let { n ->
            val llena = outcome.saleCard?.takeIf { it.completed }
            return if (llena != null) {
                // Premio ya cobrado en otro aparato: no se promete «por cobrar» (Codex r2, 21-oct).
                if (llena.rewardPending) TextosDelSello.PREMIO_POR_COBRAR
                else TextosDelSello.premioGanado(llena.rewardLabel?.trim())
            } else TextosDelSello.selloSumadoConPromo(n, outcome.promotionName, outcome.stampsEarned, outcome.stampsRequired)
        }
        // Resuelto por el coordinador: la cartilla recién COMPLETADA deja abierta la nueva en 0 (sólo pasa al completar).
        // `rewardReady` puede venir de un premio viejo sin cobrar, así que no decide el texto cuando hay cuenta. Pero con
        // 0 y SIN premio pendiente no se promete premio (Codex r2 #1, 21-oct): otra venta llenó la cartilla y su premio
        // ya se cobró. Ahí sólo se dice que sumó.
        return if (outcome.stampsEarned == 0) {
            if (outcome.rewardReady) TextosDelSello.PREMIO_POR_COBRAR else TextosDelSello.SELLO_SUMADO_SIN_CUENTA
        } else {
            TextosDelSello.selloSumado(outcome.stampsEarned, outcome.stampsRequired)
        }
    }
    return when (outcome.reasonCode) {
        SaleStampReason.OTHER_CUSTOMER -> TextosDelSello.OTRO_CLIENTE
        SaleStampReason.DAILY_LIMIT -> TextosDelSello.YA_RECIBIO_HOY
        SaleStampReason.WINDOW_EXPIRED -> TextosDelSello.FUERA_DE_PLAZO
        SaleStampReason.NOT_PAID -> TextosDelSello.NO_PAGADA
        SaleStampReason.NOT_QUALIFYING -> TextosDelSello.NO_SUMA_SELLO
        SaleStampReason.PENDING, SaleStampReason.ERROR, null -> null
    }
}

/** El renglón listo para pintar. [positivo] = sí sumó (verde); un motivo es información, no éxito (neutro). */
data class RenglonDelSello(val texto: String, val positivo: Boolean, val tarjeta: TarjetaDelSello? = null) {
    companion object {
        fun desde(outcome: SaleStampOutcome?): RenglonDelSello? =
            textoDelSello(outcome)?.let {
                RenglonDelSello(it, positivo = outcome?.stamped == true, tarjeta = tarjetaDelSello(outcome))
            }

        /** Venta en efectivo encolada sin red, con cliente: el servidor da el sello al reproducirla. */
        val SE_SUMA_AL_SINCRONIZAR = RenglonDelSello(TextosDelSello.SE_SUMA_AL_SINCRONIZAR, positivo = false)

        /** hz:797e1cc9:D4: venta encolada sin red que no cobró nada: el servidor no la sella (D3), no se promete. */
        val NO_SUMA_SELLO = RenglonDelSello(TextosDelSello.NO_SUMA_SELLO, positivo = false)
    }
}
