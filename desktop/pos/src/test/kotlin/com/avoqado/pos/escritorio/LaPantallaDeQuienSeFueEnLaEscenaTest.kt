package com.avoqado.pos.escritorio

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.auth.presentation.AppState
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.EnCamino
import com.avoqado.pos.navigation.PestanasAbiertas
import com.avoqado.pos.payment.domain.PaymentOverlayState
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * hz:7f6c365e:D4 con la app entera: entra otra persona y lo que tenían abierto las pestañas de quien se fue se cierra. Las reglas (algo en
 * camino, un cobro abierto, girar la tablet) están en `LaPantallaDeQuienSeFueSeCierraTest`; aquí, que la app de verdad las use.
 */
@OptIn(ExperimentalTestApi::class)
class LaPantallaDeQuienSeFueEnLaEscenaTest {
    private val banco = BancoDeEscritorio("Avoqado POS pantalla de quien se fue")

    @AfterTest fun soltar() = banco.soltar()

    private fun entra(quien: String, puesto: String) = assertTrue(
        Escritorio.inyector.getInstance(SecureStorage::class.java)
            .saveLogin(quien, "$quien@prueba.mx", quien, "Prueba", "venue-a", "Local", "local", puesto, "a", "r", venuePermissions = listOf("*:*")),
    )

    /** El reloj se empuja a mano, como en `AbrirSuCitaEnLaEscenaTest`: con la app entera siempre hay algo dibujándose. */
    private fun ComposeUiTest.esperar(que: String, segundos: Int, listo: () -> Boolean) {
        val hasta = System.nanoTime() + segundos * 1_000_000_000L
        while (!runOnUiThread(listo)) {
            check(System.nanoTime() < hasta) {
                val sale = runOnUiThread {
                    onAllNodesWithText("", substring = true).fetchSemanticsNodes().map { it.config[SemanticsProperties.Text].joinToString(" ") }
                }
                "no pasó: $que · en camino ${EnCamino.hay} · cobro ${PantallaDelPos.cobroAbierto.value}/${PaymentOverlayState.isPaying.value}/" +
                    "${PantallaDelPos.haciendoUnCambio.value} · alta ${PantallaDelPos.guardandoAlta.value} · sale: $sale"
            }
            runOnUiThread { mainClock.advanceTimeBy(100) }
            Thread.sleep(50)
        }
    }

    private inline fun <reified T : ViewModel> deLaRaiz(): T =
        androidx.lifecycle.ViewModelProvider.create(RaizDeEscritorio, androidx.lifecycle.viewmodel.viewModelFactory { })[T::class]

    @Test
    fun `al entrar otra persona se cierra lo que tenian abierto las pestanas de quien se fue`() = runDesktopComposeUiTest(1366, 768) {
        banco.preparar()
        // Son de toda la JVM: lo que dejó prendido otra prueba no es de ésta.
        listOf(PantallaDelPos.cobroAbierto, PantallaDelPos.haciendoUnCambio, PantallaDelPos.guardandoAlta).forEach { it.value = false }
        PaymentOverlayState.setPaying(false)
        entra("ana", "OWNER")
        setContent { AppEscritorio() }
        mainClock.advanceTimeBy(1_600)
        mainClock.autoAdvance = false
        esperar("se ve «Cobrar»", 30) { onAllNodesWithText("Teclado").fetchSemanticsNodes().isNotEmpty() }
        val llaveDeAna = deLaRaiz<AppState>().mainNavigation.value.contentKey
        val deAna: ViewModelStore = deLaRaiz<PestanasAbiertas>().almacenDe(llaveDeAna)
        assertTrue(deAna.keys().isNotEmpty(), "las pestañas no usan el almacén de su llave")

        esperar("la app terminó de mandar lo suyo al abrir", 30) { !EnCamino.hay }

        runOnUiThread { entra("beto", "KITCHEN") }

        val desde = System.nanoTime()
        esperar("se cerró lo de Ana", 75) { deAna.keys().isEmpty() }
        println("Se cerró a los ${(System.nanoTime() - desde) / 1_000_000} ms")
        val llaveDeBeto = deLaRaiz<AppState>().mainNavigation.value.contentKey
        assertTrue(llaveDeBeto != llaveDeAna)
        assertTrue(deLaRaiz<PestanasAbiertas>().almacenDe(llaveDeBeto).keys().isNotEmpty(), "quien entró se quedó sin pantalla")
    }
}
