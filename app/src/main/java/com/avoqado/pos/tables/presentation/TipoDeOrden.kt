package com.avoqado.pos.tables.presentation

import com.avoqado.pos.orders.presentation.FUENTES_DEL_POS
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.domain.etiquetaDeMesa

// Vive fuera de TableOrderScreen.kt a propósito (4-nov-2026): los recibos la usan, y cargar la clase
// de la pantalla de mesa sólo para leer esta etiqueta tumbó la 2.25.30 cuando R8 dejó esa clase rota.

/**
 * hz:7192648a:D3: la venta que se entrega ahí mismo. Le queda a una tienda, una estética, un consultorio, un gimnasio y un restaurante:
 * «En tienda» y «Para comer aquí» sólo le quedaban a uno.
 */
internal const val EN_EL_LOCAL = "En el local"

internal const val PARA_LLEVAR = "Para llevar"

internal val FULFILLMENT_OPTIONS = listOf(
    "DINE_IN" to EN_EL_LOCAL,
    "TAKEOUT" to PARA_LLEVAR,
    "DELIVERY" to "Entrega",
    "PICKUP" to "Recoger",
)

/** hz:0dc01bdd:D3: el botón de Acciones y la ventana donde se elige cómo se entrega la cuenta (antes «Cumplimiento»). */
internal const val TIPO_DE_PEDIDO = "Tipo de pedido"

/** Los giros de `Venue.type` que con seguridad no venden comida preparada. Una tienda de conveniencia, un súper o un cine sí pueden. */
private val GIROS_SIN_COMIDA = setOf(
    "SALON", "SPA", "FITNESS", "FITNESS_STUDIO", "CLINIC", "VETERINARY", "PHARMACY", "AUTO_SERVICE", "LAUNDRY", "REPAIR_SHOP",
    "RETAIL_STORE", "JEWELRY", "CLOTHING", "ELECTRONICS", "FURNITURE", "HARDWARE", "BOOKSTORE", "PET_STORE", "TELECOMUNICACIONES",
)

/** hz:0dc01bdd:D3: sólo quita ruido en Cobrar. Con la duda («OTHER», sin giro, uno que esta versión no conoce) se ofrece. */
internal fun giroSinComida(venueType: String?): Boolean = venueType?.trim()?.uppercase() in GIROS_SIN_COMIDA

/** El «Tipo» del ticket (D4, mesas40): «Mesa N» si la venta es de una mesa; si no, la etiqueta del cumplimiento; si no, [EN_EL_LOCAL]. */
internal fun etiquetaDelTipoDeOrden(mesa: String?, orderType: String?): String =
    mesa?.takeIf { it.isNotBlank() }?.let { etiquetaDeMesa(it) }
        ?: FULFILLMENT_OPTIONS.firstOrNull { it.first == orderType }?.second
        ?: EN_EL_LOCAL

/** hz:0dc01bdd:D1: cómo lee la cocina una mesa que no se queda ahí: «Mesa 5 · Para llevar». Lo que se entrega ahí mismo no lo dice. */
internal fun etiquetaConTipo(etiqueta: String, orderType: String?): String =
    listOfNotNull(etiqueta, etiquetaDelTipoDeOrden(null, orderType).takeIf { it != EN_EL_LOCAL }).joinToString(" · ")

/**
 * hz:0dc01bdd:D14: ¿su tipo lo eligió una persona? Una mesa nace «En el local», así que sí. Sin mesa, TAKEOUT es lo que el SERVIDOR pone solo en
 * lo de la terminal y en las ventas con vales: sólo vale en una del POS que se sabe sin ellos (la misma regla que al reimprimir desde Cuentas).
 */
internal fun OrderDetail.alguienEligioSuTipo(): Boolean =
    esDeMesa == true || source in FUENTES_DEL_POS && (orderType != "TAKEOUT" || source != "TPV" && esDeVales == false)
