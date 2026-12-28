package com.avoqado.pos.cashdrawer.presentation

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import com.avoqado.pos.cashdrawer.FakeCashDrawerDao
import com.avoqado.pos.cashdrawer.cashDrawerClient
import com.avoqado.pos.cashdrawer.cashDrawerRepo
import com.avoqado.pos.cashdrawer.cashDrawerSecureStorageConCola
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.eventoJson
import com.avoqado.pos.cashdrawer.eventoLocal
import com.avoqado.pos.cashdrawer.isoDe
import com.avoqado.pos.cashdrawer.sesionJson
import com.avoqado.pos.cashdrawer.sesionLocal
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.every
import io.mockk.mockk
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:ddb06eb6:D2: una venta en efectivo cobrada sin internet a las 14:30 decía 16:00 en «Movimientos» en cuanto volvía la red, porque el
 * `createdAt` del SERVIDOR es la llegada. La hora real viene aparte (`horaDelCobro`) y sólo se enseña: `createdAt` no se toca.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h2000dp")
class HoraDelCobroEnMovimientosTest {

    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val dao = FakeCashDrawerDao()

    private fun ventaDelServidor(id: String, llave: String, hora: Long?, llegada: Long = a(16, 0), traeElCampo: Boolean = true): String {
        val evento = eventoJson(id, "CASH_SALE", "300.00", localId = "srv-cash-sale:pay-$id", createdAt = llegada, paymentIdempotencyKey = llave)
        return if (!traeElCampo) evento else evento.replace("\"createdAt\"", "\"horaDelCobro\":${hora?.let { "\"${isoDe(it)}\"" }},\"createdAt\"")
    }

    /** La copia que el aparato escribió al cobrar sin internet, con la hora en que se cobró. */
    private fun copiaDelAparato(llave: String, hora: Long) = CashDrawerRepository.idDeLaVentaEnEfectivo(llave).let { id ->
        dao.events[id] = eventoLocal(id, "srv-1", "CASH_SALE", 30_000, createdAt = hora).copy(paymentIdempotencyKey = llave, paymentKeyKnown = true)
    }

    private fun renglones(vararg delServidor: String): List<String> {
        val abrio = a(8, 0)
        dao.sessions["srv-1"] = sesionLocal("srv-1", openedAt = abrio)
        val apertura = eventoJson("srv-ev-open", "OPEN", "5000.00", createdAt = abrio)
        val almacen = cashDrawerSecureStorageConCola()
        val cajon = cashDrawerRepo(dao, cashDrawerClient("/cash-drawer/current" to sesionJson("srv-1", apertura, *delServidor, openedAt = abrio)), secureStorage = almacen)
        runBlocking { cajon.syncFromApi() }
        val vm = CashDrawerViewModel(
            repository = cajon,
            printerService = mockk(relaxed = true),
            roleManager = mockk(relaxed = true) {
                every { puedeOperarCajon } returns true
                every { hasVenuePermission(PERMISO_VER_ESPERADO, any()) } returns true
            },
            tpvSettingsRepository = mockk(relaxed = true),
            conectividad = mockk(relaxed = true),
            permissionOverrideRepository = mockk(relaxed = true),
            comprobantes = mockk(relaxed = true),
            secureStorage = almacen,
        )
        rule.setContent { AvoqadoTheme { CashDrawerScreen(isTablet = true, onDismiss = {}, viewModel = vm) } }
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Movimientos").fetchSemanticsNodes().isNotEmpty() }
        return rule.onAllNodes(hasText(" - Ana Ruiz", substring = true)).fetchSemanticsNodes()
            .sortedBy { it.positionInRoot.y }
            .map { it.config[SemanticsProperties.Text].joinToString("").removeSuffix(" - Ana Ruiz") }
    }

    @Test
    fun `dos ventas que subieron juntas conservan cada una su hora y su orden, y su llegada no se toca`() {
        copiaDelAparato("K1", a(14, 30)); copiaDelAparato("K2", a(14, 47))

        // El SERVIDOR las recibió a las 16:00 al revés de como se cobraron; en medio hubo un retiro de las 15:00.
        val lista = renglones(
            ventaDelServidor("srv-2", "K2", hora = a(14, 47), llegada = a(16, 0)),
            eventoJson("srv-r", "PAY_OUT", "20.00", createdAt = a(15, 0)),
            ventaDelServidor("srv-1a", "K1", hora = a(14, 30), llegada = a(16, 0) + 1_000),
        )

        assertEquals(listOf("15:00", "14:47", "14:30"), lista)
        assertEquals("las reglas de dinero siguen con la llegada", a(16, 0), dao.events["srv-2"]!!.createdAt)
        assertEquals("una sola fila por cobro", 4, dao.events.size)
    }

    @Test
    fun `sin hora conocida (null) o con un SERVIDOR viejo sale la de llegada, como siempre`() {
        val lista = renglones(
            ventaDelServidor("srv-a", "Ka", hora = null, llegada = a(12, 10)),
            ventaDelServidor("srv-b", "Kb", hora = null, llegada = a(12, 5), traeElCampo = false),
        )

        assertEquals(listOf("12:10", "12:05"), lista)
    }

    @Test
    fun `lo que se cobro otro dia dice el dia`() {
        val anoche = VenueTimeZone.at(Instant.ofEpochMilli(a(23, 50))).minusDays(1)

        val lista = renglones(ventaDelServidor("srv-a", "Ka", hora = anoche.toInstant().toEpochMilli(), llegada = a(8, 5)))

        assertEquals(listOf(anoche.format(DateTimeFormatter.ofPattern("dd MMM, HH:mm", Locale("es", "MX")))), lista)
    }

    @Test
    fun `una lectura que no trae el pago no borra la hora que ya se sabia`() {
        dao.events["srv-a"] = eventoLocal("srv-a", "srv-1", "CASH_SALE", 30_000, createdAt = a(16, 0))
            .copy(paymentIdempotencyKey = "Ka", paymentKeyKnown = true, horaDelCobro = a(14, 30))

        val lista = renglones(eventoJson("srv-a", "CASH_SALE", "300.00", localId = "srv-cash-sale:pay-a", createdAt = a(16, 0)))

        assertEquals(listOf("14:30"), lista)
    }

    private companion object {
        /** Ayer a esa hora, en el reloj del negocio. */
        fun a(hora: Int, minuto: Int): Long =
            VenueTimeZone.at(Instant.now()).minusDays(1).withHour(hora).withMinute(minuto).withSecond(0).withNano(0).toInstant().toEpochMilli()
    }
}
