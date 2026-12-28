package com.avoqado.pos.cashdrawer.presentation

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import com.avoqado.pos.cashdrawer.FakeCashDrawerDao
import com.avoqado.pos.cashdrawer.cashDrawerRepo
import com.avoqado.pos.cashdrawer.cashDrawerSecureStorageConCola
import com.avoqado.pos.cashdrawer.eventoLocal
import com.avoqado.pos.cashdrawer.llamadaFalsa
import com.avoqado.pos.cashdrawer.sesionLocal
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:99e19f75:D28: se cobraron $450 en efectivo, se reembolsaron y se cobraron otra vez. Quien cuenta a ciegas sólo veía
 * «-$450.00» en «Movimientos» y creyó que el cobro nuevo se había perdido.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h1600dp")
class VentaSinImporteEnConteoCiegoTest {

    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun abrirCaja(puedeVerEsperado: Boolean, conMovimientos: Boolean = true) {
        val dao = FakeCashDrawerDao()
        runBlocking {
            dao.insertSession(sesionLocal("srv-1", System.currentTimeMillis()))
            dao.insertEvent(eventoLocal("abre", "srv-1", "OPEN", 50_000))
            if (conMovimientos) {
                dao.insertEvent(eventoLocal("v1", "srv-1", "CASH_SALE", 45_000, createdAt = AYER_A_LAS_9).copy(staffName = "Ana"))
                dao.insertEvent(eventoLocal("r1", "srv-1", "PAY_OUT", 45_000, note = "Reembolso: cobro equivocado"))
                dao.insertEvent(eventoLocal("v2", "srv-1", "CASH_SALE", 45_000, createdAt = AYER_A_LAS_9).copy(staffName = "Luis"))
            }
        }
        val almacen = cashDrawerSecureStorageConCola()
        val sinRed = mockk<OkHttpClient> {
            every { newCall(any()) } answers { llamadaFalsa().also { c -> every { c.execute() } throws IOException("sin red") } }
        }
        val vm = CashDrawerViewModel(
            repository = cashDrawerRepo(dao = dao, client = sinRed, secureStorage = almacen),
            printerService = mockk(relaxed = true),
            roleManager = mockk(relaxed = true) {
                every { puedeOperarCajon } returns true
                every { hasVenuePermission(PERMISO_VER_ESPERADO, any()) } returns puedeVerEsperado
            },
            tpvSettingsRepository = mockk(relaxed = true),
            conectividad = mockk(relaxed = true),
            permissionOverrideRepository = mockk(relaxed = true),
            comprobantes = mockk(relaxed = true),
            secureStorage = almacen,
        )
        rule.setContent { AvoqadoTheme { CashDrawerScreen(isTablet = true, onDismiss = {}, viewModel = vm) } }
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Movimientos").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `quien cuenta a ciegas ve las dos ventas sin su importe`() {
        abrirCaja(puedeVerEsperado = false)

        rule.onAllNodesWithText("Venta en efectivo").assertCountEquals(2)
        rule.onAllNodesWithText("Se revela al cerrar la caja").assertCountEquals(2)
        rule.onNodeWithText("+$450.00").assertDoesNotExist()
        rule.onNodeWithText("-$450.00").assertExists() // el reembolso se queda como estaba
        rule.onNodeWithText("$HORA - Ana").assertExists() // con su hora y de quién es
        rule.onNodeWithText("$HORA - Luis").assertExists()
        rule.onNodeWithText("Ventas").assertDoesNotExist()
        rule.onNodeWithText("Efectivo esperado").assertDoesNotExist()
    }

    @Test
    fun `con permiso cada venta lleva su importe como siempre`() {
        abrirCaja(puedeVerEsperado = true)

        rule.onAllNodesWithText("+$450.00").assertCountEquals(2)
        rule.onNodeWithText("Se revela al cerrar la caja").assertDoesNotExist()
        rule.onNodeWithText("Efectivo esperado").assertExists()
    }

    @Test
    fun `sin movimientos dice lo mismo a ciegas`() {
        abrirCaja(puedeVerEsperado = false, conMovimientos = false)
        rule.onNodeWithText(SIN_MOVIMIENTOS).assertExists()
    }

    @Test
    fun `sin movimientos dice lo mismo con permiso`() {
        abrirCaja(puedeVerEsperado = true, conMovimientos = false)
        rule.onNodeWithText(SIN_MOVIMIENTOS).assertExists()
    }

    private companion object {
        val AYER_A_LAS_9 = VenueTimeZone.at(Instant.now()).minusDays(1).withHour(9).withMinute(5).toInstant().toEpochMilli()
        const val HORA = "09:05"
        const val SIN_MOVIMIENTOS = "Todavía no hay movimientos. Los cobros en efectivo, entradas y retiros aparecerán aquí."
    }
}
