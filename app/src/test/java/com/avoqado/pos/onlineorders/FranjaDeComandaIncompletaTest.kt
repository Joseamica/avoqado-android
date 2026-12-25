package com.avoqado.pos.onlineorders

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import com.avoqado.pos.bloqueo.Armado
import com.avoqado.pos.bloqueo.EstadoDelCandado
import com.avoqado.pos.bloqueo.PantallaDelCandado
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.onlineorders.data.ComandaIncompleta
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.SalidaDeClase
import com.avoqado.pos.onlineorders.presentation.FranjaDeComandaIncompleta
import com.avoqado.pos.onlineorders.presentation.textoDeLasComandasIncompletas
import io.mockk.every
import io.mockk.mockk
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** hz:d97109a2:D7: «El pedido #W-17 no salió en Barra», con sus dos botones del MISMO pedido. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FranjaDeComandaIncompletaTest {

    @get:Rule val rule = createComposeRule()

    private fun aviso(id: String, folio: String, vararg faltan: String) = ComandaIncompleta(
        mockk<OnlineOrder> { every { orderId } returns id; every { orderNumber } returns folio }, "v1", faltan.toList(),
    )

    /** Más que el medio segundo en que sus botones no contestan. */
    private fun dejarPasar() {
        rule.mainClock.advanceTimeBy(600)
        rule.waitForIdle()
    }

    /** hz:76b70307:D1: el siguiente aviso sale en el mismo lugar; el toque repetido lo cerraba sin que nadie lo leyera. */
    @Test
    fun `P1 dos toques en Entendido cierran uno, y el siguiente espera a que lo lean`() {
        var avisos by mutableStateOf(listOf(aviso("p1", "W-17", "Barra"), aviso("p2", "W-18", "Barra")))
        val cerrados = mutableListOf<String>()
        val mandados = mutableListOf<String>()
        rule.setContent {
            FranjaDeComandaIncompleta(avisos, true, { mandados += it.pedido.orderId }, { id -> cerrados += id; avisos = avisos.filterNot { it.pedido.orderId == id } })
        }
        dejarPasar()
        repeat(4) { rule.onNodeWithText("Entendido").performClick(); rule.mainClock.advanceTimeBy(200) }
        rule.waitForIdle()
        assertEquals(listOf("p1"), cerrados)
        rule.onNodeWithText("El pedido #W-18 no salió en Barra. Revisa la impresora.").assertExists()
        // «Reimprimir», al lado: tampoco manda el del que acaba de salir.
        rule.onNodeWithText("Reimprimir").performClick()
        rule.waitForIdle()
        assertEquals(emptyList<String>(), mandados)
        dejarPasar()
        rule.onNodeWithText("Entendido").performClick()
        assertEquals(listOf("p1", "p2"), cerrados)
    }

    @Test
    fun `P1 si se quita una franja de arriba, el toque repetido no cierra esta`() {
        var arriba by mutableStateOf(true)
        val cerrados = mutableListOf<String>()
        rule.setContent {
            Column {
                if (arriba) Box(Modifier.height(48.dp))
                FranjaDeComandaIncompleta(listOf(aviso("p1", "W-17", "Barra")), true, {}, { cerrados += it })
            }
        }
        dejarPasar()
        rule.runOnIdle { arriba = false }
        rule.onNodeWithText("Entendido").performClick()
        assertEquals(emptyList<String>(), cerrados)
        dejarPasar()
        rule.onNodeWithText("Entendido").performClick()
        assertEquals(listOf("p1"), cerrados)
    }

    @Test
    fun `P1 el texto y los botones son del mismo pedido, y dos toques mandan una sola reimpresion`() {
        var avisos by mutableStateOf(listOf(aviso("p1", "W-17", "Barra"), aviso("p2", "W-18", "Cocina", "Barra")))
        val mandados = mutableListOf<String>()
        val papel = CompletableDeferred<Unit>()
        rule.setContent {
            FranjaDeComandaIncompleta(avisos, true, { mandados += it.pedido.orderId; papel.await() }, { id -> avisos = avisos.filterNot { it.pedido.orderId == id } })
        }
        rule.onNodeWithText("El pedido #W-17 no salió en Barra. Revisa la impresora. (1 de 2)").assertExists()
        dejarPasar()
        rule.onNodeWithText("Reimprimir").performClick()
        rule.onNodeWithText("Reimprimiendo…").assertIsNotEnabled().performClick()
        assertEquals(listOf("p1"), mandados)
        papel.complete(Unit)
        rule.waitForIdle()
        dejarPasar()
        rule.onNodeWithText("Entendido").performClick()
        rule.onNodeWithText("El pedido #W-18 no salió en Cocina ni en Barra. Revisa la impresora.").assertExists()
    }

    /**
     * hz:a5bfc2b4:D1: puede ser la tablet de un negocio sin impresora ni cocina: lo prepara quien la lee. Sin «Reimprimir»: el SERVIDOR la sigue
     * pidiendo y sale sola en cuanto una caja pueda; reimprimirla sacaría dos.
     */
    @Test
    fun `P1 si no salio ningun papel dice que lo prepare o avise y solo trae Entendido`() {
        var cerrado: String? = null
        rule.setContent { FranjaDeComandaIncompleta(listOf(aviso("p1", "W-17"), aviso("p2", "W-18", "Barra")), true, {}, { cerrado = it }) }
        rule.onNodeWithText("La comanda del pedido W-17 no salió en esta caja: prepáralo o avísale a quien lo prepara (1 de 2)").assertExists()
        rule.onNodeWithText("Reimprimir").assertDoesNotExist()
        dejarPasar()
        rule.onNodeWithText("Entendido").performClick()
        assertEquals("p1", cerrado)
    }

    /** hz:a5bfc2b4:D1: los de una clase salen juntos: una franja y un toque, no ocho. Lo que faltó en UNA impresora va aparte, con su «Reimprimir». */
    @Test
    fun `P1 las que no salieron van juntas en una franja con un solo Entendido, y la que falto en una impresora aparte`() {
        val enBarra = aviso("b1", "W-20", "Barra")
        var avisos by mutableStateOf((1..8).map { aviso("p$it", "W-$it") } + enBarra)
        val cerrados = mutableListOf<String>()
        rule.setContent { FranjaDeComandaIncompleta(avisos, true, {}, { id -> cerrados += id; avisos = avisos.filterNot { it.pedido.orderId == id } }) }
        rule.onNodeWithText(
            "Las comandas de los pedidos W-1, W-2, W-3, W-4, W-5 y 3 más no salieron en esta caja: prepáralas o avísale a quien las prepara (1 de 2)",
        ).assertExists()
        rule.onNodeWithText("Reimprimir").assertDoesNotExist()
        dejarPasar()
        rule.onNodeWithText("Entendido").performClick()
        assertEquals((1..8).map { "p$it" }, cerrados)
        rule.onNodeWithText("El pedido #W-20 no salió en Barra. Revisa la impresora.").assertExists()

        rule.runOnIdle { avisos = listOf(enBarra, aviso("p1", "W-1"), aviso("p2", "W-2")) }
        rule.onNodeWithText("El pedido #W-20 no salió en Barra. Revisa la impresora. (1 de 2)").assertExists()
        dejarPasar()
        rule.onNodeWithText("Entendido").performClick()
        rule.onNodeWithText("Las comandas de los pedidos W-1 y W-2 no salieron en esta caja: prepáralas o avísale a quien las prepara").assertExists()
    }

    /** hz:a5bfc2b4:D1: dice CUÁLES, que en «Por entregar» nada las distingue. Crece lo que haga falta: ningún folio cortado, ni con la letra más grande. */
    @Test
    @Config(qualifiers = "w360dp-h640dp-xhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `P1 dice los folios hasta seis, y con mas los primeros cinco y cuantas mas, sin cortarse en un telefono`() {
        val folios = listOf("WDY2C", "W6QYG", "WFEGW", "W4K7M", "W8MMW", "WMWM2", "W3HJK", "W9PQR", "WTUVX", "W2ABC")
        val enBarra = aviso("b1", "WBARR", "Barra")
        var avisos by mutableStateOf(emptyList<ComandaIncompleta>())
        var letra by mutableStateOf(1f)
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = letra)) {
                AvoqadoTheme { FranjaDeComandaIncompleta(avisos, true, {}, {}) }
            }
        }
        val dice = mapOf(
            1 to "La comanda del pedido WDY2C no salió en esta caja: prepáralo o avísale a quien lo prepara",
            2 to "Las comandas de los pedidos WDY2C y W6QYG no salieron en esta caja: prepáralas o avísale a quien las prepara",
            3 to "Las comandas de los pedidos WDY2C, W6QYG y WFEGW no salieron en esta caja: prepáralas o avísale a quien las prepara",
            6 to "Las comandas de los pedidos WDY2C, W6QYG, WFEGW, W4K7M, W8MMW y WMWM2 no salieron en esta caja: prepáralas o avísale a quien las prepara",
            7 to "Las comandas de los pedidos WDY2C, W6QYG, WFEGW, W4K7M, W8MMW y 2 más no salieron en esta caja: prepáralas o avísale a quien las prepara",
            10 to "Las comandas de los pedidos WDY2C, W6QYG, WFEGW, W4K7M, W8MMW y 5 más no salieron en esta caja: prepáralas o avísale a quien las prepara",
        )
        for ((cuantas, texto) in dice) for (tamano in listOf(1f, 1.3f, 2f)) {
            rule.runOnIdle { avisos = folios.take(cuantas).mapIndexed { i, folio -> aviso("p$i", folio) } + enBarra; letra = tamano }
            val medido = mutableListOf<TextLayoutResult>()
            rule.onNodeWithText("$texto (1 de 2)").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(medido) }
            assertFalse("$cuantas con letra $tamano: ${medido.single().lineCount} renglones", medido.single().hasVisualOverflow)
        }
    }

    /** Con la caja bloqueada la franja queda tapada: el candado dice lo mismo, palabra por palabra, y nada si no hay avisos. */
    @Test
    fun `P1 la caja bloqueada dice lo mismo que la franja, sin sus botones`() {
        assertNull(textoDeLasComandasIncompletas(emptyList()))
        val ocho = (1..8).map { aviso("p$it", "WDY$it") } + aviso("b1", "WBARR", "Barra")
        val texto = textoDeLasComandasIncompletas(ocho)!!
        var conAviso by mutableStateOf(true)
        rule.setContent {
            AvoqadoTheme {
                PantallaDelCandado(
                    estado = EstadoDelCandado(armado = Armado.ARMADO, tapada = true, nombre = "Ana López"), encabezado = "Pantalla bloqueada · Local",
                    avisoDeSesion = null, onEntrar = { _, _ -> }, onCerrarSesion = {}, onCerrarAviso = {}, avisoDeComanda = texto.takeIf { conAviso },
                )
            }
        }
        rule.onNodeWithText(texto).assertExists()
        rule.onNodeWithText("Escribe tu PIN").assertExists()
        for (boton in listOf("Entendido", "Reimprimir")) rule.onNodeWithText(boton).assertDoesNotExist()
        rule.runOnIdle { conAviso = false }
        rule.onNodeWithText(texto).assertDoesNotExist()
        rule.onNodeWithText("Entra quien lo escriba, con su nombre y sus permisos.").assertExists()
    }

    // MARK: - hz:a5bfc2b4:D1 · Un negocio sin impresora ni pantalla de cocina: no hay comanda que esperar, sólo la hora de prepararlo

    private fun yaEsHora(id: String, folio: String, salida: SalidaDeClase? = SalidaDeClase(Instant.parse("2026-12-24T15:00:00Z"), "Yoga")) =
        aviso(id, folio).let { it.copy(sinCocina = true, pedido = it.pedido.also { p -> every { p.salida } returns salida }) }

    @Test
    fun `P1 sin cocina dice que ya es hora y para que salida es, y varios van juntos`() {
        val zona = VenueTimeZone.current
        VenueTimeZone.set("America/Mexico_City")
        try {
            val folios = listOf("W7K3P", "W2ABC", "W9PQR", "WTUVX", "WDY2C", "W6QYG", "WFEGW", "W4K7M")
            fun dice(cuantos: Int) = textoDeLasComandasIncompletas(folios.take(cuantos).mapIndexed { i, folio -> yaEsHora("p$i", folio) })
            assertEquals("Ya es hora de preparar el pedido W7K3P. Es para la salida de las 09:00.", dice(1))
            assertEquals("Ya es hora de preparar los pedidos W7K3P y W2ABC.", dice(2))
            assertEquals("Ya es hora de preparar los pedidos W7K3P, W2ABC y W9PQR.", dice(3))
            assertEquals("Ya es hora de preparar los pedidos W7K3P, W2ABC, W9PQR, WTUVX, WDY2C y W6QYG.", dice(6))
            assertEquals("Ya es hora de preparar los pedidos W7K3P, W2ABC, W9PQR, WTUVX, WDY2C y 3 más.", dice(8))
            assertEquals("Ya es hora de preparar el pedido W7K3P.", textoDeLasComandasIncompletas(listOf(yaEsHora("p1", "W7K3P", salida = null))))
            assertEquals(
                "si apenas agregaron la impresora, lo de siempre: algo sí debió salir",
                "Las comandas de los pedidos W7K3P y W2ABC no salieron en esta caja: prepáralas o avísale a quien las prepara",
                textoDeLasComandasIncompletas(listOf(yaEsHora("p1", "W7K3P"), aviso("p2", "W2ABC"))),
            )
        } finally {
            VenueTimeZone.set(zona)
        }
    }

    @Test
    fun `P1 sin cocina trae solo Entendido, que los quita todos`() {
        val cerrados = mutableListOf<String>()
        rule.setContent { FranjaDeComandaIncompleta(listOf(yaEsHora("p1", "W7K3P"), yaEsHora("p2", "W2ABC")), true, {}, { cerrados += it }) }
        rule.onNodeWithText("Ya es hora de preparar los pedidos W7K3P y W2ABC.").assertExists()
        rule.onNodeWithText("Reimprimir").assertDoesNotExist()
        dejarPasar()
        rule.onNodeWithText("Entendido").performClick()
        assertEquals(listOf("p1", "p2"), cerrados)
    }

    @Test
    fun `sin permiso se ve el aviso pero no Reimprimir`() {
        rule.setContent { FranjaDeComandaIncompleta(listOf(aviso("p1", "W-17", "Barra")), false, {}, {}) }
        rule.onNodeWithText("El pedido #W-17 no salió en Barra. Revisa la impresora.").assertExists()
        rule.onNodeWithText("Reimprimir").assertDoesNotExist()
    }
}
