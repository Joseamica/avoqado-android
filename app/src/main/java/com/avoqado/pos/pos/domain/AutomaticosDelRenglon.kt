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
        // Lo primero, si hay reglas: casi ningún negocio tiene, y un toque no debe costar nada de más.
        val bajados = productos.automaticos.value?.takeIf { it.reglas.isNotEmpty() } ?: return null
        if (bajados.venueId != secureStorage.venueId || emiteVales(bajados.venueId)) return null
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
 * nombre; si a este renglón se le quitó, la otra pieza sigue sin él, y «Volver a poner» se lo regresa a las dos.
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
 * aparte con lo de ahora: lo que el cliente ya vio no cambia. También con una cortesía, un precio a mano o «Quitar» encima, que las de más
 * llevan igual: si luego se deshace, cada una vale lo que valía al agregarse. Con un descuento elegido, que no se puede quitar de un renglón,
 * sube como siempre (partir uno de monto fijo lo daría dos veces); una pesada nunca cambia.
 */
fun List<CartItem>.conCantidad(id: String, cantidad: Int, ahora: AutomaticoDelRenglon?): List<CartItem> {
    val renglon = firstOrNull { it.id == id && it.weightKg == null } ?: return this
    val deMas = cantidad - renglon.quantity
    if (deMas <= 0 || !renglon.automaticoPuedeVolver || renglon.automatico.esElMismoQue(ahora)) {
        return map { if (it === renglon) it.copy(quantity = cantidad) else it }
    }
    val aparte = renglon.copy(
        id = UUID.randomUUID().toString(), quantity = deMas, automatico = ahora, automaticoQuitado = renglon.automaticoQuitado && ahora != null,
        piezasEnCocina = 0, notaEnCocina = null,
    )
    return sumarA(firstOrNull { it.esIgualA(aparte) }, aparte)
}

/** Si las piezas de más ([aparte]) caben en este renglón: igual en todo lo que se cobra, se lee y sale en cocina, también en su tiempo. */
private fun CartItem.esIgualA(aparte: CartItem): Boolean =
    automatico.esElMismoQue(aparte.automatico) && aparte == copy(
        id = aparte.id, quantity = aparte.quantity, catalogAt = aparte.catalogAt, automatico = aparte.automatico,
        piezasEnCocina = aparte.piezasEnCocina, notaEnCocina = aparte.notaEnCocina,
    )

/** A qué renglones les llegaron piezas desde [antes], con cuántas. */
internal fun List<CartItem>.deMasQue(antes: List<CartItem>): Map<String, Int> =
    associate { renglon -> renglon.id to renglon.quantity - (antes.find { it.id == renglon.id }?.quantity ?: 0) }.filterValues { it > 0 }

/**
 * 🔴 DINERO. El contador de un detalle abierto en Cobrar: las piezas de ese producto en el orden en que entraron, cada una con la regla con
 * que se vio. Ésa no la pierde mientras el detalle siga abierto, aunque salga y vuelva: teclear «13» pasa por «1», y la segunda, que ya se
 * había visto a $80 cuando la hora terminó, regresa a $80. La lista nunca se acorta; sólo lo que la rebasa se evalúa ahora.
 */
internal class ContadorDePiezas private constructor(
    val id: String,
    private val reglas: List<AutomaticoDelRenglon?>,
    /** En qué renglón quedó cada pieza puesta. Las primeras son del propio [id], así que quitando desde la última nunca se queda sin él. */
    private val enQue: List<String>,
) {
    constructor(renglon: CartItem) : this(renglon.id, List(renglon.quantity) { renglon.automatico }, List(renglon.quantity) { renglon.id })

    val puestas: Int get() = enQue.size

    /** Lo que este contador mandó a otros renglones, con cuántas. */
    val aparte: Map<String, Int> get() = enQue.groupingBy { it }.eachCount() - id

    /** Cuántas de las primeras [total] están en el propio renglón. */
    fun enSuRenglon(total: Int): Int = enQue.take(total).count { it == id }

    /** Si sus piezas siguen donde las dejó. Otro producto, una nota o una cortesía no lo mueven; si cambian por otro lado, se cuenta de nuevo. */
    fun sigueEn(items: List<CartItem>): Boolean {
        val hay = items.associate { it.id to it.quantity }
        return hay[id] == enSuRenglon(puestas) && aparte.all { (renglon, piezas) -> (hay[renglon] ?: 0) >= piezas }
    }

    /** La venta con [total] piezas de este producto, y el contador que las recuerda. [ahora]: el automático para las que nunca se habían visto. */
    fun poner(items: List<CartItem>, total: Int, ahora: AutomaticoDelRenglon?): Pair<List<CartItem>, ContadorDePiezas> {
        val salen = enQue.drop(total).groupingBy { it }.eachCount()
        var venta = if (salen.isEmpty()) items else items.mapNotNull { r ->
            salen[r.id]?.let { r.copy(quantity = r.quantity - it).takeIf { queda -> queda.quantity > 0 } } ?: r.takeIf { it.id !in salen }
        }
        val vistas = reglas + List((total - reglas.size).coerceAtLeast(0)) { ahora }
        val donde = enQue.take(total).toMutableList()
        // ponytail: pieza por pieza; se teclean hasta 999. Si algún día son miles, por tramos de la misma regla.
        while (donde.size < total) {
            val antes = venta
            venta = antes.conCantidad(id, donde.count { it == id } + 1, vistas[donde.size])
            donde += venta.deMasQue(antes).keys.firstOrNull() ?: break // una pesada nunca cambia
        }
        return venta to ContadorDePiezas(id, vistas, donde)
    }
}
