package com.avoqado.pos.pos.domain

import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.cashdrawer.data.InstanteMonotonico
import com.avoqado.pos.cashdrawer.data.instanteMonotonicoAhora
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.core.util.aCentavosLong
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

    fun para(producto: Product): AutomaticoDelRenglon? = para(producto.id, producto.categoryId ?: producto.category?.id, producto.priceValue.aCentavosLong())

    /** Lo que le toca ahora a un renglón que se repite, aunque su producto ya no esté en el catálogo. */
    fun para(renglon: CartItem): AutomaticoDelRenglon? =
        (renglon.type as? CartItemType.ProductItem)?.let { para(it.productId, renglon.categoryId, renglon.unitPrice.toLong()) }

    private fun para(productId: String, categoryId: String?, precioCents: Long): AutomaticoDelRenglon? {
        // Lo primero, si hay reglas: casi ningún negocio tiene, y un toque no debe costar nada de más.
        val bajados = productos.automaticos.value?.takeIf { it.reglas.isNotEmpty() } ?: return null
        if (bajados.venueId != secureStorage.venueId || emiteVales(bajados.venueId)) return null
        val hora = hora(bajados)
        return AutomaticosDeCaja.elegir(bajados.reglas, productId, categoryId, precioCents, hora, zona)
            ?.let { AutomaticoDelRenglon(it.id, it.name, it.value ?: 0.0, it.firma, hora.toString(), it.montoCents) }
    }

    /**
     * Un aparato que EMITE vales nunca lo pone: el vale lo puede cobrar otro sistema a su precio. Manda lo que dijo el SERVIDOR (ya cuenta
     * si el negocio tiene los vales prendidos); si no se ha podido preguntar, lo guardado con los ajustes de la terminal.
     */
    private fun emiteVales(sucursal: String): Boolean =
        vales.ajustesGuardados(sucursal)?.terminal?.canIssueAreaTickets ?: terminal.terminalNavigation.value.canIssueAreaTickets
}

/**
 * Si otra pieza igual ([nueva]) se suma a este renglón. El descuento es del RENGLÓN: «+», «−» y la cantidad tecleada nunca lo cambian ni lo
 * parten; sólo agregar otra vez (tocar, escanear, la ficha) mira la hora de ese momento. Una línea de combo, por peso, de cortesía o rebajada a mano nunca se junta, de
 * ninguno de los dos lados; otro precio, otra nota u otros extras, tampoco. Con el automático: sólo la misma regla, el mismo % o monto y el
 * mismo nombre; si a este renglón se le quitó, la otra pieza sigue sin él, y «Volver a poner» se lo regresa a las dos.
 */
internal fun CartItem.seJuntaCon(nueva: CartItem): Boolean =
    type is CartItemType.ProductItem && type == nueva.type &&
        selectedModifiers == nueva.selectedModifiers &&
        itemNote.orEmpty().trim() == nueva.itemNote.orEmpty().trim() &&
        !isCortesia && promotionInstanceId == null && weightKg == null &&
        itemDiscountId == null && priceAdjustment == null &&
        nueva.admiteAutomatico && nueva.weightKg == null &&
        unitPrice == nueva.unitPrice &&
        automatico.esElMismoQue(nueva.automatico) && (automaticoQuitado || !nueva.automaticoQuitado)

private fun AutomaticoDelRenglon?.esElMismoQue(otro: AutomaticoDelRenglon?): Boolean =
    this?.id == otro?.id && this?.porcentaje == otro?.porcentaje && this?.montoCents == otro?.montoCents &&
        this?.nombre == otro?.nombre

/** Suma [nuevo] al primer renglón igual, que conserva su descuento y su hora, o lo agrega al final. */
fun List<CartItem>.agregarOJuntar(nuevo: CartItem): List<CartItem> {
    val igual = firstOrNull { it.seJuntaCon(nuevo) } ?: return this + nuevo
    return map { if (it === igual) it.mas(nuevo) else it }
}

internal fun CartItem.mas(nuevo: CartItem) = copy(quantity = quantity + nuevo.quantity, catalogAt = catalogAtMasNueva(catalogAt, nuevo.catalogAt))
