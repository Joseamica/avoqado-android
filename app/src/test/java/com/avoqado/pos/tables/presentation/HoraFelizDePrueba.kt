package com.avoqado.pos.tables.presentation

import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.cashdrawer.data.InstanteMonotonico
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.customers.data.model.GrupoDelCliente
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.AutomaticosGuardados
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ReglaAutomatica
import com.avoqado.pos.pos.domain.PonAutomaticos
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.tpvsettings.data.TerminalNavigationSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import java.time.Duration

/**
 * hz:3d4be3d8:D3 · «Hora feliz» de 18:00 a 19:59 (firma «firma-hora») con el [PonAutomaticos] REAL. Al empezar la prueba son las 18:30 del
 * negocio y rebaja 20 %. Con otras [reglas], son las que baja el catálogo.
 */
internal class HoraFelizDePrueba(
    sucursal: String = "venue-1",
    reglas: List<ReglaAutomatica> = listOf(
        ReglaAutomatica(id = "regla-1", name = "Hora feliz", value = 20.0, scope = "ITEM", timeFrom = "18:00", timeUntil = "19:59", firma = "firma-hora"),
    ),
    emiteVales: Boolean = false,
) {
    private var transcurrido = 0L

    /** Las reglas del catálogo con la hora del SERVIDOR: 00:30 UTC son las 18:30 del negocio. */
    private val bajados = MutableStateFlow<AutomaticosGuardados?>(
        AutomaticosGuardados(sucursal, reglas, "2026-12-29T00:30:00Z", "arranque-a", 0, 0),
    )

    val pon = PonAutomaticos(
        mockk<ProductsRepository>(relaxed = true) { every { automaticos } returns bajados },
        mockk<SecureStorage>(relaxed = true) {
            every { venueId } returns sucursal
            every { venueTimezone } returns "America/Mexico_City"
        },
        mockk<AreaTicketRepository>(relaxed = true) { every { ajustesGuardados(any()) } returns null },
        mockk<TpvSettingsRepository>(relaxed = true) { every { terminalNavigation } returns MutableStateFlow(TerminalNavigationSettings(canIssueAreaTickets = emiteVales)) },
    ).apply {
        instante = { InstanteMonotonico("arranque-a", transcurrido) }
        reloj = { transcurrido }
    }

    fun empieza() { transcurrido = 0 }

    /** Baja otro catálogo: el dueño las cambió. */
    fun cambia(reglas: List<ReglaAutomatica>) { bajados.value = bajados.value?.copy(reglas = reglas) }

    /** Ya son las 20:30: agregar ahora es a precio completo. */
    fun termina() { transcurrido = Duration.ofHours(2).toMillis() }

    companion object {
        /** La hora a la que se agregó, como viaja con su firma. */
        const val AGREGADO = "2026-12-29T00:30:00Z"

        /** hz:2eb4740a:D14 · «$10 menos» por pieza. */
        val DIEZ_MENOS = ReglaAutomatica(id = "regla-diez", name = "Promo de la tarde", montoCents = 1_000, scope = "ITEM", firma = "firma-diez")
    }
}

/** 3 cafés de $50 con «$10 menos», como quedan en el carrito: de $150 bajan $30 y se cobran $120 (hz:2eb4740a:D14). */
internal val tresConDiezMenos = CartItem(
    id = "cafes", type = CartItemType.ProductItem("cafe"), name = "Café", unitPrice = 5_000, quantity = 3,
    automatico = AutomaticoDelRenglon("regla-diez", "Promo de la tarde", firma = "firma-diez", agregadoEn = HoraFelizDePrueba.AGREGADO, montoCents = 1_000),
)

/**
 * 🔴 DINERO (hz:2eb4740a:D14). Una venta de Lupita que sale del carrito y vuelve cuando el dueño ya cambió las reglas: regresa como ella la vio.
 * Con [SUBIERON], volver a decidir mueve los tres renglones; [APAGADAS], también.
 */
internal object VentaQueVuelve {
    private fun deSocias(id: String, porcentaje: Double) = ReglaAutomatica(
        id = id, name = id, porcentaje = porcentaje, customerGroupId = "grupo-a", requiere = listOf("GRUPO"), scope = "ITEM", firma = "firma-$id-$porcentaje",
    )
    private val deTodos = ReglaAutomatica(id = "te-40", name = "te-40", value = 40.0, scope = "ITEM", productIds = listOf("te"), firma = "firma-te-40")

    val ANTES = listOf(deTodos, deSocias("socias", 30.0))

    /** Subió el de las socias y prendió otro. */
    val SUBIERON = listOf(deTodos, deSocias("socias", 60.0), deSocias("socias-nuevo", 50.0))
    val APAGADAS = emptyList<ReglaAutomatica>()

    /** Centavos, nombre del descuento y si se le quitó: el del grupo, el de todos que se quedó porque rebaja más, y el que se quitó a mano. */
    val COMO_LA_VIO = listOf(Triple(3_500, "socias", false), Triple(3_000, "te-40", false), Triple(5_000, null, true))

    val LUPITA = Customer(id = "c-lupita", firstName = "Lupita", customerGroup = GrupoDelCliente("grupo-a", "Socias"))

    fun armar(vm: CartViewModel) {
        listOf("cafe", "te", "pan").forEach { vm.addProduct(Product(id = it, name = it, priceValue = 50.0)) }
        vm.setSelectedCustomer(LUPITA)
        vm.quitarAutomatico(vm.cartState.value.items.last().id)
    }

    fun vista(vm: CartViewModel) = vm.cartState.value.items.map { Triple(it.totalPrice, it.nombreDelDescuento, it.automaticoQuitado) }
}
