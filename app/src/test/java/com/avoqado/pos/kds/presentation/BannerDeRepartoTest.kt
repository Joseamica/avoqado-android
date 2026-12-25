package com.avoqado.pos.kds.presentation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.avoqado.pos.kds.data.ComandaImpresa
import com.avoqado.pos.kds.data.VigilanteDeReparto
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BannerDeRepartoTest {

    @get:Rule val rule = createComposeRule()

    private val enLaFranja = MutableStateFlow(emptyList<ComandaImpresa>())
    private val vigilante = mockk<VigilanteDeReparto> {
        every { avisos } returns enLaFranja
        every { proveedor } returns MutableStateFlow("Rappi")
        every { entendido(any()) } answers { val ids = firstArg<Collection<String>>(); enLaFranja.value = enLaFranja.value.filterNot { it.kdsId in ids } }
    }

    /** Más que el medio segundo en que sus botones no contestan. */
    private fun dejarPasar() {
        rule.mainClock.advanceTimeBy(600)
        rule.waitForIdle()
    }

    /** hz:76b70307:D1: dos que no salieron en papel; el toque repetido cerraba también el segundo, sin que nadie lo leyera. */
    @Test
    fun `P1 dos toques en Entendido cierran uno, y el siguiente espera a que lo lean`() {
        enLaFranja.value = listOf(aviso("k1", "101", 1, salio = false), aviso("k2", "102", 2, salio = false))
        rule.setContent { BannerDeReparto(vigilante) }
        dejarPasar()
        repeat(4) { rule.onNodeWithText("Entendido").performClick(); rule.mainClock.advanceTimeBy(200) }
        rule.waitForIdle()
        assertEquals(listOf("k1"), enLaFranja.value.map { it.kdsId })
        dejarPasar()
        rule.onNodeWithText("Entendido").performClick()
        rule.waitForIdle()
        assertEquals(emptyList<ComandaImpresa>(), enLaFranja.value)
    }

    /** La franja de «no salió en Barra» va arriba: al cerrarla, ésta sube a su lugar y el toque repetido le caía. */
    @Test
    fun `P1 si se quita la franja de arriba, el toque repetido no cierra esta`() {
        enLaFranja.value = listOf(aviso("k1", "101", 1, salio = false))
        var arriba by mutableStateOf(true)
        rule.setContent { Column { if (arriba) Box(Modifier.height(48.dp)); BannerDeReparto(vigilante) } }
        dejarPasar()
        rule.runOnIdle { arriba = false }
        rule.onNodeWithText("Entendido").performClick()
        rule.waitForIdle()
        assertEquals(1, enLaFranja.value.size)
        dejarPasar()
        rule.onNodeWithText("Entendido").performClick()
        rule.waitForIdle()
        assertEquals(0, enLaFranja.value.size)
    }

    private fun aviso(id: String, folio: String, createdAt: Long, salio: Boolean = true, proveedor: String? = null) =
        ComandaImpresa(kdsId = id, orderNumber = folio, createdAt = createdAt, salioEnPapel = salio, proveedor = proveedor)

    @Test
    fun `sin avisos no hay texto`() {
        assertEquals("", textoDeLaFranjaDeReparto(emptyList(), "Rappi"))
    }

    @Test
    fun `un pedido impreso`() {
        assertEquals("Nuevo pedido de Rappi #101", textoDeLaFranjaDeReparto(listOf(aviso("k1", "101", 1)), "Rappi"))
    }

    @Test
    fun `varios pedidos dicen el mas reciente y cuantos son`() {
        val avisos = listOf(aviso("k2", "102", 2), aviso("k1", "101", 1))
        assertEquals("Nuevo pedido de Rappi #102 (2 nuevos)", textoDeLaFranjaDeReparto(avisos, "Rappi"))
    }

    @Test
    fun `el que no salio en papel lo dice`() {
        assertEquals(
            "Nuevo pedido de Rappi #101 · no salió en papel, revisa la impresora",
            textoDeLaFranjaDeReparto(listOf(aviso("k1", "101", 1, salio = false)), "Rappi"),
        )
    }

    /** hz:d97109a2:D7 (Codex r1 #9). */
    @Test
    fun `si salio en una impresora y en otra no, dice en cual`() {
        val parcial = aviso("k1", "101", 1, salio = false).copy(faltaron = listOf("Barra"), sinReimprimir = listOf("Barra"))
        assertEquals(
            "Nuevo pedido de Rappi #101 · no salió en Barra, revisa la impresora",
            textoDeLaFranjaDeReparto(listOf(parcial), "Rappi"),
        )
        // Con otro que no salió en ninguna, el aviso de siempre: es el más grave.
        assertEquals(
            "Nuevo pedido de Rappi #102 (2 nuevos) · no salió en papel, revisa la impresora",
            textoDeLaFranjaDeReparto(listOf(parcial, aviso("k2", "102", 2, salio = false).copy(faltaron = listOf("Cocina", "Barra"))), "Rappi"),
        )
    }

    /** hz:d97109a2:D7 (Codex r2 #11): el folio salía de un pedido y la impresora de otro. */
    @Test
    fun `P1 si entra otro pedido despues de una falla, la franja sigue hablando del que fallo`() {
        val falla = aviso("k1", "9", 1, salio = false, proveedor = "UBER_EATS").copy(faltaron = listOf("Barra"), sinReimprimir = listOf("Barra"))
        val bien = aviso("k2", "102", 2, proveedor = "RAPPI")
        assertEquals("Nuevo pedido de Uber Eats #9 (2 nuevos) · no salió en Barra, revisa la impresora", textoDeLaFranjaDeReparto(listOf(falla, bien), "Rappi"))
        assertEquals("k1", avisoConFalla(listOf(falla, bien))?.kdsId)
    }

    @Test
    fun `dice el proveedor del pedido mas reciente aunque haya dos canales`() {
        val avisos = listOf(aviso("k1", "101", 1, proveedor = "RAPPI"), aviso("k2", "12", 2, proveedor = "UBER_EATS"))
        assertEquals("Nuevo pedido de Uber Eats #12 (2 nuevos)", textoDeLaFranjaDeReparto(avisos, "delivery"))
    }

    @Test
    fun `sin proveedor en el aviso usa el de los canales`() {
        assertEquals("Nuevo pedido de Rappi #101", textoDeLaFranjaDeReparto(listOf(aviso("k1", "101", 1)), "Rappi"))
    }
}
