package com.avoqado.pos.pos.domain

import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.cashdrawer.data.InstanteMonotonico
import com.avoqado.pos.cashdrawer.data.instanteMonotonicoAhora
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.AutomaticosGuardados
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.catalogAtMasNueva
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import java.time.Instant
import java.time.ZonedDateTime
import java.util.UUID
import javax.inject.Inject

/**
 * Qué descuento automático le toca AHORA a un producto (hz:3d4be3d8:D3), con la hora del SERVIDOR y la zona del negocio. Lo usan igual
 * Cobrar, Mesas y «Agregar productos» de una cita. `null` = precio completo: sin reglas, o las de otra sucursal.
 */
class PonAutomaticos @Inject constructor(
    private val productos: ProductsRepository,
    private val secureStorage: SecureStorage,
    private val vales: AreaTicketRepository,
    private val terminal: TpvSettingsRepository,
) {
    /** Seams de prueba: el reloj monótono con su arranque, y la hora de pared. */
    internal var instante: () -> InstanteMonotonico = ::instanteMonotonicoAhora
    internal var reloj: () -> Long = System::currentTimeMillis

    /**
     * El momento en la zona del negocio, para ofrecer un descuento puesto a mano (hz:2eb4740a:D2). La hora del SERVIDOR baja con cada
     * catálogo aunque no haya ninguna regla; sin ella (un SERVIDOR anterior, otra sucursal), la del aparato.
     */
    fun ahora(): ZonedDateTime = hora(productos.automaticos.value?.takeIf { it.venueId == secureStorage.venueId }).atZone(zona)

    private val zona get() = VenueTimeZone.zoneIdFor(secureStorage.venueTimezone)

    private fun hora(bajados: AutomaticosGuardados?): Instant {
        val ahora = instante()
        return bajados?.let { horaDelServidor(it, ahora.arranque, ahora.ms, reloj()) } ?: Instant.ofEpochMilli(reloj())
    }

    fun para(producto: Product): AutomaticoDelRenglon? = para(producto.id, producto.categoryId ?: producto.category?.id)

    /** Lo que le toca a otra pieza de [renglon], aunque su producto ya no esté en el catálogo. */
    fun para(renglon: CartItem): AutomaticoDelRenglon? =
        (renglon.type as? CartItemType.ProductItem)?.let { para(it.productId, renglon.categoryId) }

    private fun para(productId: String, categoryId: String?): AutomaticoDelRenglon? {
        val sucursal = secureStorage.venueId ?: return null
        val bajados = productos.automaticos.value?.takeIf { it.venueId == sucursal && it.reglas.isNotEmpty() } ?: return null
        if (emiteVales(sucursal)) return null
        val hora = hora(bajados)
        return AutomaticosDeCaja.elegir(bajados.reglas, productId, categoryId, hora, zona)
            ?.let { AutomaticoDelRenglon(it.id, it.name, it.value, it.firma, hora.toString()) }
    }

    /**
     * Un aparato que EMITE vales nunca lo pone: el vale lo puede cobrar otro sistema a su precio. Manda lo que dijo el SERVIDOR (ya cuenta
     * si el negocio tiene los vales prendidos); si no se ha podido preguntar, lo guardado con los ajustes de la terminal.
     */
    private fun emiteVales(sucursal: String): Boolean =
        vales.ajustesGuardados(sucursal)?.terminal?.canIssueAreaTickets ?: terminal.terminalNavigation.value.canIssueAreaTickets
}

/**
 * Si otra pieza igual ([nueva]) se suma a este renglón. Una línea de combo, por peso, de cortesía o rebajada a mano nunca se junta, de
 * ninguno de los dos lados; otro precio, otra nota u otros extras, tampoco. Con el automático: sólo la misma regla, el mismo % y el mismo
 * nombre; si a este renglón se le quitó, la otra pieza sigue sin él.
 */
internal fun CartItem.seJuntaCon(nueva: CartItem): Boolean =
    type is CartItemType.ProductItem && type == nueva.type &&
        selectedModifiers == nueva.selectedModifiers &&
        itemNote.orEmpty().trim() == nueva.itemNote.orEmpty().trim() &&
        !isCortesia && promotionInstanceId == null && weightKg == null &&
        itemDiscountId == null && priceAdjustment == null &&
        nueva.admiteAutomatico && nueva.weightKg == null &&
        unitPrice == nueva.unitPrice &&
        (automaticoQuitado || (!nueva.automaticoQuitado && automatico.esElMismoQue(nueva.automatico)))

private fun AutomaticoDelRenglon?.esElMismoQue(otro: AutomaticoDelRenglon?): Boolean =
    this?.id == otro?.id && this?.porcentaje == otro?.porcentaje && this?.nombre == otro?.nombre

/** Suma [nuevo] al primer renglón igual, que conserva su descuento y su hora, o lo agrega al final. */
fun List<CartItem>.agregarOJuntar(nuevo: CartItem): List<CartItem> = sumarA(firstOrNull { it.seJuntaCon(nuevo) }, nuevo)

private fun List<CartItem>.sumarA(igual: CartItem?, nuevo: CartItem): List<CartItem> {
    if (igual == null) return this + nuevo
    return map {
        if (it !== igual) it
        else it.copy(quantity = it.quantity + nuevo.quantity, catalogAt = catalogAtMasNueva(it.catalogAt, nuevo.catalogAt))
    }
}

/**
 * Cambia la cantidad del renglón [id]. Al SUBIR, si [ahora] (lo que le toca en este momento) no es lo que lleva, las piezas de más van
 * aparte con lo de ahora: lo que el cliente ya vio no cambia. Nunca caen en un renglón de otro tiempo: la cocina las sacaría con ése. Con
 * el automático quitado o algo puesto a mano, sube como siempre; una pesada nunca cambia.
 */
fun List<CartItem>.conCantidad(id: String, cantidad: Int, ahora: AutomaticoDelRenglon?): List<CartItem> {
    val renglon = firstOrNull { it.id == id && it.weightKg == null } ?: return this
    val deMas = cantidad - renglon.quantity
    if (deMas <= 0 || renglon.automaticoQuitado || !renglon.admiteAutomatico || renglon.automatico.esElMismoQue(ahora)) {
        return map { if (it === renglon) it.copy(quantity = cantidad) else it }
    }
    val aparte = renglon.copy(id = UUID.randomUUID().toString(), quantity = deMas, automatico = ahora, piezasEnCocina = 0, notaEnCocina = null)
    return sumarA(firstOrNull { it.serviceCourse == aparte.serviceCourse && it.seJuntaCon(aparte) }, aparte)
}
