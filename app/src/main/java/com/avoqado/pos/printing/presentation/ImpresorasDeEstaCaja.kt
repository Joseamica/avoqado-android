package com.avoqado.pos.printing.presentation

import com.avoqado.pos.printing.data.impresoraDeLaDefault
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.SavedPrinter
import java.net.URLEncoder

/**
 * La pantalla «Impresoras y cajón» separa lo que es de ESTA caja (la de recibos, con su cajón) de lo que es del
 * local (las de cocina y bebidas del panel). Nació en La Galeterie (8-oct): la segunda caja enseñaba en verde las de
 * cocina, el cajero la creyó lista, y no tenía impresora de recibos ni abría el cajón. Espejo de iOS.
 */

/** Las de recibos de esta caja: por ellas sale el ticket y se abre el cajón. */
internal fun impresorasDeRecibos(guardadas: List<SavedPrinter>): List<SavedPrinter> =
    guardadas.filter { PrinterRole.RECEIPT in it.roleEnums }

/**
 * D2 (founder, 28-oct): el negocio no tiene a dónde mandar comandas — ni estaciones activas en el panel ni impresora de
 * cocina encendida en esta caja. Es el mismo caso en que el cobro ya NO avisa «No salió la comanda» (una tienda sin
 * cocina); por eso «Impresoras y cajón» lo dice aquí, donde un restaurante que nunca la configuró se entera.
 */
internal fun sinImpresoraDeCocina(guardadas: List<SavedPrinter>, config: com.avoqado.pos.printing.routing.PrintConfig): Boolean =
    // «No lleva comanda»: una estación sin comanda no es cocina.
    config.stations.none { it.active && it.sendsComanda } && guardadas.none { it.isEnabled && PrinterRole.KITCHEN in it.roleEnums }

/**
 * hz:74e85c6b:D2: ¿esta caja tiene en qué sacar el papel de RESPALDO de una estación «sólo pantalla»? El mismo orden que `ComandaPrinter`: la
 * impresora de la estación default, una de cocina de la caja o la de recibos. Sin ninguna, la banda no puede decir que «salen en papel».
 * ponytail: a la del panel se le cree; una integrada en un aparato sin cabezal se descubre al imprimir, y ahí el aviso ya dice la verdad.
 */
internal fun hayEnQueSacarRespaldo(guardadas: List<SavedPrinter>, config: com.avoqado.pos.printing.routing.PrintConfig): Boolean =
    config.impresoraDeLaDefault() != null ||
        guardadas.any { it.isEnabled && (PrinterRole.KITCHEN in it.roleEnums || PrinterRole.RECEIPT in it.roleEnums) }

/**
 * Las del panel (las de las estaciones) que esta caja no tiene guardadas: la pantalla las enseña en «Comandas de la sucursal», de
 * sólo lectura. La misma regla decide si el buscador de Ajustes ofrece esas palabras.
 */
internal fun impresorasDelLocal(
    config: com.avoqado.pos.printing.routing.PrintConfig,
    guardadas: List<SavedPrinter>,
): List<com.avoqado.pos.printing.routing.PrinterInfo> =
    config.printers.filter { info -> info.active && guardadas.none { it.id == info.id } }

/** Las demás guardadas en esta caja (comandas o etiquetas por USB, Bluetooth o red). */
internal fun otrasDeEstaCaja(guardadas: List<SavedPrinter>): List<SavedPrinter> =
    guardadas.filter { PrinterRole.RECEIPT !in it.roleEnums }

/**
 * Cómo se llama este aparato en el panel («Avoqado Windows 10 (2)»), o null si no se sabe: primera vez sin red, un
 * servidor que no lo manda, o una terminal sin nombre. Con null la pantalla dice «esta computadora» / «este aparato»:
 * nunca se inventa un nombre ni se toma el de otra terminal.
 */
internal fun nombreDelAparato(nombre: String?): String? = nombre?.trim()?.takeIf { it.isNotEmpty() }

/** «esta computadora» en Windows; «este aparato» en Android (tableta o celular). */
internal fun esteAparato(esEscritorio: Boolean): String = if (esEscritorio) "esta computadora" else "este aparato"

internal const val DASHBOARD_URL = "https://dashboard.avoqado.io"

/**
 * La pantalla del panel donde se editan las impresoras del local, o null si no hay sucursal. Quien NO puede editarlas
 * (cajero) no recibe liga: ve «pídele a tu gerente», en vez de una página que le diga que no tiene permiso.
 */
internal fun ligaDeImpresorasDelPanel(venueSlug: String?, puedeEditar: Boolean): String? {
    if (!puedeEditar) return null
    val slug = venueSlug?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    // La ruta sale del directorio de enlaces: escrita a mano aquí apuntaba a /print-stations, que no existe (hz:24296dac:D1).
    return "$DASHBOARD_URL/venues/${URLEncoder.encode(slug, "UTF-8")}/${com.avoqado.pos.settings.domain.EnElPanelWeb.ESTACIONES_DE_IMPRESION.ruta}"
}
