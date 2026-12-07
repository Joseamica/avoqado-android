package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.escritorio.configuracionDeAndroid
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.inventory.data.model.StockCount
import com.avoqado.pos.inventory.presentation.ListaDeConteos
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * hz:a66e7173:D6 — el encargado confirma un conteo y vuelve a «Conteos»: la lista se relee y el conteo nuevo llega como PRIMERA
 * fila. Sin el arreglo quedaba ARRIBA de la ventana (el anclaje por clave de LazyColumn dejaba como primera fila a la que ya
 * estaba) y parecía que no se había guardado. Se prueba la LISTA de verdad (`ListaDeConteos`), como la bandeja de pedidos.
 */
@OptIn(ExperimentalTestApi::class)
class ListaDeConteosEnLaEscenaTest {
    private val folder = Files.createTempDirectory("lista-de-conteos")
    private val context = ContextoDeEscritorio(folder)
    @AfterTest fun cleanup() { folder.toFile().deleteRecursively() }

    private fun conteo(n: Int) = StockCount(id = "c$n", status = "COMPLETED", itemCount = 1, createdAt = "2026-12-02T18:${"%02d".format(n)}:00.000Z")

    /** Del más nuevo al más viejo, como los manda el servidor. Son más de los que caben en la ventana. */
    private fun conteos(hasta: Int) = (hasta downTo 1).map(::conteo)

    private class Pantalla {
        var conteos by mutableStateOf(emptyList<StockCount>())
        lateinit var estado: LazyListState
        lateinit var alcance: CoroutineScope

        /** La clave de la primera fila VISIBLE (la que Compose cuenta como tal). */
        fun primeraClave(): Any? = estado.layoutInfo.visibleItemsInfo.first { it.index == estado.firstVisibleItemIndex }.key
    }

    @Composable private fun escena(contenido: @Composable () -> Unit) {
        CompositionLocalProvider(
            LocalContext provides context, LocalConfiguration provides configuracionDeAndroid(1280.dp, 800.dp, 1f),
            LocalView provides View(context), LocalEsEscritorio provides true,
        ) { AvoqadoTheme(darkTheme = false, content = contenido) }
    }

    private fun ComposeUiTest.montar(inicial: List<StockCount>): Pantalla {
        val p = Pantalla().apply { conteos = inicial }
        setContent {
            escena {
                p.estado = rememberLazyListState()
                p.alcance = rememberCoroutineScope()
                Box(Modifier.width(720.dp).height(400.dp)) {
                    ListaDeConteos(counts = p.conteos, onTap = {}, estadoLista = p.estado)
                }
            }
        }
        waitForIdle()
        return p
    }

    @Test fun `a count confirmed while the list is at the top shows up as the first row`() = runComposeUiTest {
        val p = montar(conteos(30))
        assertEquals("c30", p.primeraClave())

        p.conteos = conteos(31) // la relectura tras «Confirmar»: el c31 llega arriba
        waitForIdle()

        assertEquals("c31", p.primeraClave())
        assertEquals(0, p.estado.firstVisibleItemIndex)
        assertEquals(0, p.estado.firstVisibleItemScrollOffset)
    }

    @Test fun `reading further down, a new count does not move the list`() = runComposeUiTest {
        val p = montar(conteos(30))
        p.alcance.launch { p.estado.scrollToItem(10) }
        waitForIdle()
        val leyendo = p.primeraClave()

        p.conteos = conteos(31)
        waitForIdle()

        assertEquals(leyendo, p.primeraClave())
    }

    @Test fun `the same list read again leaves the list where it was`() = runComposeUiTest {
        val p = montar(conteos(30))

        p.conteos = conteos(30).map { it.copy(note = "releído") }
        waitForIdle()

        assertEquals("c30", p.primeraClave())
        assertEquals(0, p.estado.firstVisibleItemIndex)
    }
}
