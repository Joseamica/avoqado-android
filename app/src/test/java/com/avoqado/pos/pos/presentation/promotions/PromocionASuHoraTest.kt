package com.avoqado.pos.pos.presentation.promotions

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.EstadoCatalogo
import com.avoqado.pos.pos.data.model.Promotion
import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:afea9bc6:D13: con el panel a la vista y sin que nadie toque nada, la cuenta avanza cada minuto y, al llegar la hora, el panel pide la
 * lista: quien prende la promoción es el SERVIDOR. Antes se quedaba en «Falta 1 minuto» hasta 5 minutos después de haber empezado.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w800dp-h900dp")
class PromocionASuHoraTest {

    @get:Rule
    val compose = createComposeRule()

    private val happyHour = Promotion(id = "p1", name = "Happy hour", startsAt = "18:00")
    private var vigentes by mutableStateOf(emptyList<Promotion>())
    private var proximas by mutableStateOf(listOf(happyHour))
    private var pedidas = 0

    /** El reloj del negocio avanza lo mismo que el de la prueba. */
    private fun pintar(desde: LocalTime) {
        compose.mainClock.autoAdvance = false
        val arranque = compose.mainClock.currentTime
        compose.setContent {
            AvoqadoTheme {
                PromotionsPanel(
                    vigentes = vigentes,
                    proximas = proximas,
                    estado = EstadoCatalogo.CARGADO,
                    planPermitido = true,
                    puedeAplicar = true,
                    onPromotionTap = {},
                    reloj = { desde.plusNanos((compose.mainClock.currentTime - arranque) * 1_000_000) },
                    onYaEmpezo = { pedidas++ },
                )
            }
        }
        avanzar(100)
    }

    private fun avanzar(ms: Long) {
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    @Test
    fun `la cuenta avanza sola y a su hora pide la lista una vez por minuto hasta que se prende`() {
        pintar(LocalTime.of(17, 57, 30))
        compose.onNodeWithText("Empieza a las 6:00 pm · Faltan 3 minutos").assertIsDisplayed()

        avanzar(60_000)
        compose.onNodeWithText("Empieza a las 6:00 pm · Faltan 2 minutos").assertIsDisplayed()
        avanzar(60_000)
        compose.onNodeWithText("Empieza a las 6:00 pm · Falta 1 minuto").assertIsDisplayed()
        assertEquals("antes de su hora no pide nada", 0, pedidas)

        avanzar(35_000) // 18:00:05
        compose.onNodeWithText("Empezó a las 6:00 pm · Se activa al actualizar").assertIsDisplayed()
        assertEquals("al llegar la hora pide la lista", 1, pedidas)

        avanzar(60_000)
        assertEquals("si no se prendió (sin red, o el reloj de la caja va adelantado), insiste cada minuto", 2, pedidas)

        compose.runOnIdle {
            vigentes = listOf(happyHour.copy(startsAt = null))
            proximas = emptyList()
        }
        avanzar(100) // se repinta con la lista nueva
        avanzar(5 * 60_000)
        compose.onNodeWithText("Happy hour").assertIsDisplayed()
        assertEquals("ya prendida, no pide más", 2, pedidas)
    }

    @Test
    fun `al abrir el panel con una que ya empezo pide la lista en ese momento`() {
        pintar(LocalTime.of(18, 3))
        compose.onNodeWithText("Empezó a las 6:00 pm · Se activa al actualizar").assertIsDisplayed()
        assertEquals(1, pedidas)
    }

    @Test
    fun `sin proximas no pide nada`() {
        proximas = emptyList()
        vigentes = listOf(happyHour)
        pintar(LocalTime.of(18, 3))
        avanzar(10 * 60_000)
        assertEquals(0, pedidas)
    }
}
