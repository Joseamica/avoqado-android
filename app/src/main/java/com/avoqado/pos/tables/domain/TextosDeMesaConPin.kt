package com.avoqado.pos.tables.domain

import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.tables.data.ServiceChargeOption
import com.avoqado.pos.tables.data.TableSession

/**
 * Permisos 4e-5 (hz:1c2e2347:D7): los avisos propios del PIN de gerente en Mesas. Los demás ya existen y se reúsan
 * (`TextosPedidosEnLinea.PIN_SIN_RED`, [NO_SE_PUDO_CONFIRMAR]).
 */
object TextosDeMesaConPin {
    const val CAMBIOS_SIN_SUBIR = "Esta mesa tiene cambios sin sincronizar. Pide la autorización cuando terminen de subir."
    const val EFECTIVO_POR_REVISAR = "Esta cuenta tiene un efectivo por revisar. Que un gerente lo revise primero."
    const val CUENTA_CAMBIO = "La cuenta cambió mientras se autorizaba. Revísala y pide el PIN otra vez."

    /** El mismo texto del SERVIDOR: lo lee quien repite una cortesía que sí entró y perdió la respuesta. */
    const val SIN_PRODUCTOS_POR_REGALAR = "La cuenta no tiene productos por dar de cortesía"

    /** Lo que lee el gerente en el teclado al autorizar «+ Abrir cuenta». */
    fun abrirCuenta(nombre: String): String = "Abrir la cuenta «$nombre»"

    /**
     * Lo que lee al autorizar «Cobrar» en la mesa de otro mesero: «… de la Mesa 5», «… de Bar 1» o, en una ficha, «… «Juan»», y lo que
     * falta por cobrar.
     */
    fun cobrarAjena(mesa: TableSession.Active, dueno: String, porPagarCents: Int): String {
        val nombre = mesa.nombreDeCuenta?.trim()?.takeIf { mesa.esFicha && it.isNotEmpty() }
        val cual = nombre?.let { "«$it»" } ?: if (mesa.etiqueta.startsWith("Mesa ")) "de la ${mesa.etiqueta}" else "de ${mesa.etiqueta}"
        return "Cobrar la cuenta $cual (de $dueno): ${formatMoneyFromCents(porPagarCents)}"
    }

    fun darCortesia(centavos: Int): String = "Dar de cortesía la cuenta: ${formatMoneyFromCents(centavos)}"

    /** «Poner «Servicio» de 12.5 % a la cuenta: $56.25»; en uno fijo el importe ya lo dice todo: «Poner «Descorche» a la cuenta: $150.00». */
    fun ponerCargo(cargo: ServiceChargeOption, centavos: Int): String {
        val cuanto = if (cargo.type == "PERCENTAGE") " de ${cargo.valorExacto}" else ""
        return "Poner «${cargo.name}»$cuanto a la cuenta: ${formatMoneyFromCents(centavos)}"
    }
}
