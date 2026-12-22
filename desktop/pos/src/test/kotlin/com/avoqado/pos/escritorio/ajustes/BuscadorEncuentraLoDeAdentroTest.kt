package com.avoqado.pos.escritorio.ajustes

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.waitUntilDoesNotExist
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.escritorio.ConfiguracionDeAndroid
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.bloqueo.AjusteDelBloqueo
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.escritorio.BancoDeEscritorio
import com.avoqado.pos.escritorio.RaizDeEscritorio
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.PrinterStatus
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.settings.MoreMenuScreen
import com.avoqado.pos.settings.ajustes.ContenidosDelPos
import com.avoqado.pos.settings.ajustes.ContextoDeAjustes
import com.avoqado.pos.settings.ajustes.DestinoDeAjuste
import com.avoqado.pos.settings.ajustes.EntradaDeAjuste
import com.avoqado.pos.settings.ajustes.IdsDeAjustes
import com.avoqado.pos.settings.ajustes.catalogoDelPos
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * El buscador de Ajustes encuentra TODO lo que se lee dentro de cada página (ANDROID y WINDOWS; Codex código r1-r3, F8).
 * Abre el «Más» de verdad, entra a cada página del catálogo en su estado de siempre, junta cada texto de la columna derecha y
 * lo escribe en el buscador: tiene que salir esa página. Así un botón, una opción o un aviso nuevo sin su palabra en el
 * catálogo truena aquí, no en la tableta de una cajera. «Impresoras y cajón» se revisa vacía y con una impresora de recibos
 * y una de cocina guardadas, y «Configurar impresora» con la de recibos. «Bloqueo de pantalla» se revisa prendido a 5 min y con
 * quien puede cambiarlo (dueña), sin nombre en la sesión. «Lector de huellas» se revisa como sale en una PC sin lector ni caja activada.
 *
 * No se rinde: «Comandas del local» y su «Editar en el panel web» (piden impresoras del panel, que vienen del servidor) y la
 * hoja de una impresora de cocina (lo suyo es lo mismo que la de recibos, menos el cajón). Lo que depende de quién mira lo
 * fija `CatalogoDelPosTest` de ANDROID.
 */
@OptIn(ExperimentalTestApi::class)
class BuscadorEncuentraLoDeAdentroTest {
    private val banco = BancoDeEscritorio("Avoqado POS buscador de ajustes")
    @AfterTest fun soltar() = banco.soltar()

    private val recibos = SavedPrinter(
        id = "prueba-recibos", name = "Impresora de prueba 1", connectionType = "usb", address = "usb:prueba-1",
        roles = listOf(PrinterRole.RECEIPT.value),
    )
    private val cocina = SavedPrinter(
        id = "prueba-cocina", name = "Impresora de prueba 2", connectionType = "usb", address = "usb:prueba-2",
        roles = listOf(PrinterRole.KITCHEN.value),
    )
    private val estados = listOf(
        PrinterStatus.Disconnected, PrinterStatus.Connecting, PrinterStatus.Connected, PrinterStatus.Printing,
        PrinterStatus.SinComprobar,
    ).map { it.displayName }

    /**
     * Lo ÚNICO que no se busca: lo que cambia solo. Las impresoras de la prueba y las que encuentre la búsqueda de la red,
     * los estados («Sin comprobar»), los números (corrimiento, copias, porcentajes de propina) y los «-» y «+» de los
     * contadores, que no tienen palabra.
     */
    private fun variable(texto: String, impresoras: PrinterService): Boolean =
        texto in setOf(recibos.name, cocina.name, recibos.displayAddress, cocina.displayAddress) ||
            texto in estados ||
            impresoras.discoveredPrinters.value.any { texto == it.displayName || texto.startsWith(it.connectionType.displayName + " - ") } ||
            texto.matches(Regex("""\d+( %)?""")) ||
            texto.none(Char::isLetterOrDigit)

    /** El candado prendido a 5 min, como lo manda el SERVIDOR a un aparato que ya lo soporta (hz:5e806e4b). */
    private val bloqueo = AjusteDelBloqueo(prendido = true, minutos = 5, soportado = true)

    /** Las páginas del catálogo (sin las ligas al panel) que ve una dueña en WINDOWS, en su orden. */
    private val paginas: List<EntradaDeAjuste> = run {
        val nada = DestinoDeAjuste.Pagina({})
        val ctx = ContextoDeAjustes(
            esEscritorio = true, esAdministrador = true, puedeConfigurarMaquina = true, venueSlug = null,
            impresorasGuardadas = 0, rolesDeImpresoras = emptySet(), hayOtrasImpresoras = false, hayImpresorasDelLocal = false,
            puedeEditarImpresorasEnElPanel = false, pantallaDelClienteDetectada = false, barrasEscondidas = false, modoActual = "",
            bloqueoDePantalla = bloqueo, puedeCambiarBloqueo = true,
        )
        catalogoDelPos(ctx, ContenidosDelPos(nada, nada, nada, nada, nada, nada, nada, nada, nada, nada, nada, nada, nada, nada))
            .filter { it.destino is DestinoDeAjuste.Pagina }
    }

    private fun izquierda(id: String) =
        hasTestTag("ajuste:$id") and hasAnyAncestor(hasTestTag("ajustes-izquierda"))

    private fun ComposeUiTest.escribir(texto: String) {
        val campo = onNodeWithTag("ajustes-buscador")
        campo.performTextClearance()
        if (texto.isNotEmpty()) campo.performTextInput(texto)
    }

    private fun ComposeUiTest.abrir(entrada: EntradaDeAjuste) {
        escribir(entrada.titulo)
        onNode(izquierda(entrada.id)).performClick()
        onNodeWithTag("ajustes-titulo").assertTextEquals(entrada.titulo)
    }

    private fun ComposeUiTest.textosDeLaPagina(): List<String> =
        onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and hasAnyAncestor(hasTestTag("ajustes-derecha")),
            useUnmergedTree = true,
        ).fetchSemanticsNodes()
            .flatMap { nodo -> nodo.config[SemanticsProperties.Text].map { it.text.trim() } }
            .filter { it.isNotEmpty() }
            .distinct()

    /** Escribe en el buscador cada texto de la página abierta; devuelve los que no la traen. */
    private fun ComposeUiTest.revisar(donde: String, id: String, impresoras: PrinterService): List<String> {
        // «Máquina de efectivo» abre diciendo «Revisando…» mientras lee lo guardado: es de paso y nadie lo busca. Con la máquina
        // lenta (el CI) la prueba la leía antes de tiempo (hz:83064746:D2). Si nunca se quita, truena aquí.
        waitUntilDoesNotExist(hasText("Revisando…"), timeoutMillis = 30_000)
        val vistos = textosDeLaPagina().filterNot { variable(it, impresoras) }
        assertTrue(vistos.isNotEmpty(), "$donde: la página no pintó nada, la prueba no prueba nada")
        val faltan = vistos.filterNot { texto ->
            escribir(texto)
            onAllNodes(izquierda(id)).fetchSemanticsNodes().isNotEmpty()
        }
        escribir("")
        return faltan.map { "$donde: «$it»" }
    }

    @Test fun `todo texto de cada pagina se encuentra con el buscador y lleva a su pagina`() = runComposeUiTest {
        banco.preparar()
        // Dueña: ve todas las páginas, también la máquina de efectivo (pide permiso).
        Escritorio.inyector.getInstance(SecureStorage::class.java).userRole = "OWNER"
        // «Bloqueo de pantalla» sólo sale si el SERVIDOR ya lo manda: sin servidor en la prueba, se pone el ajuste que traería.
        @Suppress("UNCHECKED_CAST")
        val ajusteDelBloqueo = TpvSettingsRepository::class.java.getDeclaredField("_bloqueoDePantalla").apply { isAccessible = true }
            .get(Escritorio.inyector.getInstance(TpvSettingsRepository::class.java)) as MutableStateFlow<AjusteDelBloqueo>
        ajusteDelBloqueo.value = bloqueo
        val impresoras = Escritorio.inyector.getInstance(PrinterService::class.java)
        setContent {
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides RaizDeEscritorio,
                LocalLifecycleOwner provides RaizDeEscritorio,
                LocalEsEscritorio provides true,
            ) {
                ConfiguracionDeAndroid(1280.dp, 800.dp) { AvoqadoTheme(darkTheme = false) { MoreMenuScreen(onLogout = {}) } }
            }
        }
        onNodeWithText("Ajustes").performScrollTo().performClick()

        val faltan = mutableListOf<String>()
        paginas.forEach { pagina ->
            abrir(pagina)
            faltan += revisar(pagina.titulo, pagina.id, impresoras)
        }

        val lista = paginas.first { it.id == IdsDeAjustes.IMPRESORAS }
        impresoras.savePrinter(recibos)
        impresoras.savePrinter(cocina)
        abrir(lista)
        faltan += revisar("${lista.titulo} (con impresoras)", lista.id, impresoras)
        onNodeWithText(recibos.name).performScrollTo().performClick()
        onNodeWithTag("ajustes-titulo").assertTextEquals("Configurar impresora")
        faltan += revisar("Configurar impresora", lista.id, impresoras)

        assertTrue(
            faltan.isEmpty(),
            "El buscador no encuentra ${faltan.size} textos que se leen en su página (agrégalos a `palabras` en " +
                "CatalogoDelPos.kt; una opción que sale de una lista, desde esa lista):\n" + faltan.joinToString("\n"),
        )
    }
}
