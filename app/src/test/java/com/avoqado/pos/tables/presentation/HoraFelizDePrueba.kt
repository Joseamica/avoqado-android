package com.avoqado.pos.tables.presentation

import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.cashdrawer.data.InstanteMonotonico
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.AutomaticosGuardados
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.ReglaAutomatica
import com.avoqado.pos.pos.domain.PonAutomaticos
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
