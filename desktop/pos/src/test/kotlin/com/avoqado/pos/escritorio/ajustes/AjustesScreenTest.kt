package com.avoqado.pos.escritorio.ajustes

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ConfiguracionDeAndroid
import com.avoqado.pos.bloqueo.AjusteDelBloqueo
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.escritorio.BancoDeEscritorio
import com.avoqado.pos.settings.ajustes.AjustesScreen
import com.avoqado.pos.settings.ajustes.AlRegresar
import com.avoqado.pos.maquina.TEXTO_SIN_PERMISO
import com.avoqado.pos.settings.ajustes.AlSalir
import com.avoqado.pos.settings.ajustes.ConTitulo
import com.avoqado.pos.settings.ajustes.ContenidosDelPos
import com.avoqado.pos.settings.ajustes.ContextoDeAjustes
import com.avoqado.pos.settings.ajustes.DestinoDeAjuste
import com.avoqado.pos.settings.ajustes.EntradaDeAjuste
import com.avoqado.pos.settings.ajustes.FuenteDeAjuste
import com.avoqado.pos.settings.ajustes.IdsDeAjustes
import com.avoqado.pos.settings.ajustes.SeccionDeAjustes
import com.avoqado.pos.settings.ajustes.VentanaDeAjustes
import com.avoqado.pos.settings.ajustes.anchaPara
import com.avoqado.pos.settings.ajustes.catalogoDelPos
import com.avoqado.pos.settings.ajustes.combinar
import com.avoqado.pos.settings.ajustes.entradasDe
import com.avoqado.pos.settings.ajustes.rememberEstadoDeAjustes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * La pantalla de Ajustes en dos columnas (ANDROID y WINDOWS), con un catálogo falso: «Propinas» en Cobro; «Pantalla» (con un
 * campo y algo que vive mientras está abierta), «Impresoras y cajón» (con un nivel interno, «Configurar») y la liga «Panel X»
 * en Hardware; «Modo», «Bloqueada» (que veta la salida mientras [ocupado]) y «Sin permiso» en Este aparato.
 */
@OptIn(ExperimentalTestApi::class)
class AjustesScreenTest {
    private val banco = BancoDeEscritorio("Avoqado POS ajustes")
    @AfterTest fun soltar() = banco.soltar()

    private var ocupado = false
    private var cierres = 0
    private val enlaces = mutableListOf<String>()
    private var altasDeImpresoras = 0
    private var bajasDeImpresoras = 0
    private var altasMientras = 0
    private var bajasMientras = 0

    private fun pagina(texto: String) = DestinoDeAjuste.Pagina(contenido = { Text(texto) })

    private fun entrada(id: String, seccion: SeccionDeAjustes, titulo: String, descripcion: String, destino: DestinoDeAjuste,
        valor: String? = null, razon: String? = null) =
        EntradaDeAjuste(id, seccion, titulo, descripcion, Icons.Outlined.Settings, destino, valor = valor, razonNoDisponible = razon)

    private fun catalogo(): List<EntradaDeAjuste> = listOf(
        entrada("propinas", SeccionDeAjustes.COBRO, "Propinas", "Sobre qué base se calcula", pagina("PÁGINA PROPINAS")),
        entrada(
            "pantalla", SeccionDeAjustes.HARDWARE, "Pantalla", "Una página simple",
            DestinoDeAjuste.Pagina(
                contenido = {
                    var ip by remember { mutableStateOf("") }
                    Column {
                        Text("PÁGINA PANTALLA")
                        BasicTextField(ip, { ip = it }, Modifier.testTag("campo"))
                    }
                },
                mientrasEstaAbierta = { DisposableEffect(Unit) { altasMientras++; onDispose { bajasMientras++ } } },
            ),
        ),
        entrada(
            IdsDeAjustes.IMPRESORAS, SeccionDeAjustes.HARDWARE, "Impresoras y cajón", "Tickets y comandas",
            DestinoDeAjuste.Pagina(contenido = { control ->
                var configurando by remember { mutableStateOf(false) }
                control.AlRegresar { if (configurando) { configurando = false; true } else false }
                DisposableEffect(Unit) { altasDeImpresoras++; onDispose { bajasDeImpresoras++ } }
                if (configurando) {
                    control.ConTitulo("CONFIG 1")
                    Text("NIVEL INTERNO")
                } else {
                    Column {
                        Text("LISTA DE IMPRESORAS")
                        Button(onClick = { configurando = true }) { Text("Configurar") }
                    }
                }
            }),
            valor = "1 guardada",
        ),
        entrada("panelx", SeccionDeAjustes.HARDWARE, "Panel X", "En el panel web", DestinoDeAjuste.Panel("https://x")),
        entrada(IdsDeAjustes.MODO, SeccionDeAjustes.ESTE_APARATO, "Modo", "Mostrador o Mesas", pagina("PÁGINA MODO"), valor = "Mostrador"),
        entrada(
            "bloqueada", SeccionDeAjustes.ESTE_APARATO, "Bloqueada", "No deja salir mientras trabaja",
            DestinoDeAjuste.Pagina(contenido = { control ->
                control.AlSalir { !ocupado }
                Column {
                    Text("PÁGINA BLOQUEADA")
                    Button(onClick = control::cerrarAjustes) { Text("Cerrar todo") }
                }
            }),
        ),
        entrada("sinpermiso", SeccionDeAjustes.ESTE_APARATO, "Sin permiso", "Algo de gerentes", pagina("PÁGINA SIN PERMISO"),
            razon = "Pide a un gerente"),
    )

    /** La pantalla sola, como la pone «Más»; devuelve el ancho para cambiarlo a media prueba. */
    private fun ComposeUiTest.montar(
        ancho: Dp = 1280.dp,
        idInicial: String? = null,
        fuentes: List<FuenteDeAjuste> = emptyList(),
        base: List<EntradaDeAjuste> = catalogo(),
    ): MutableState<Dp> {
        banco.preparar()
        val anchoActual = mutableStateOf(ancho)
        setContent {
            ConfiguracionDeAndroid(anchoActual.value, 800.dp) {
                AvoqadoTheme(darkTheme = false) {
                    val entradas = combinar(base, entradasDe(fuentes))
                    AjustesScreen(
                        estado = rememberEstadoDeAjustes(entradas, idInicial),
                        entradas = entradas,
                        ancha = anchaPara(LocalConfiguration.current.screenWidthDp),
                        alCerrar = { cierres++ },
                        abrirEnlace = { enlaces += it },
                    )
                }
            }
        }
        return anchoActual
    }

    private fun ComposeUiTest.izquierda(m: SemanticsMatcher) = onNode(m and hasAnyAncestor(hasTestTag("ajustes-izquierda")))
    private fun ComposeUiTest.derecha(m: SemanticsMatcher) = onNode(m and hasAnyAncestor(hasTestTag("ajustes-derecha")))
    private fun ComposeUiTest.titulo() = onNodeWithTag("ajustes-titulo")
    private fun ComposeUiTest.buscar(texto: String) = onNodeWithTag("ajustes-buscador").performTextInput(texto)
    private fun ComposeUiTest.regresar() = onNodeWithContentDescription("Regresar").performClick()

    private fun ComposeUiTest.abrirImpresoras() {
        izquierda(hasText("Hardware y aparatos")).performClick()
        derecha(hasTestTag("ajuste:impresoras")).performClick()
        onNodeWithText("LISTA DE IMPRESORAS").assertExists()
    }

    private fun ComposeUiTest.abrirBloqueada() {
        izquierda(hasText("Este aparato")).performClick()
        derecha(hasTestTag("ajuste:bloqueada")).performClick()
        onNodeWithText("PÁGINA BLOQUEADA").assertExists()
    }

    // MARK: - Dos columnas y navegación

    @Test fun `en 1280 hay dos columnas y la primera seccion abierta`() = runComposeUiTest {
        montar()
        onNodeWithTag("ajustes-izquierda").assertExists()
        onNodeWithTag("ajustes-derecha").assertExists()
        derecha(hasText("Propinas")).assertExists()
        titulo().assertTextEquals("Cobro")
    }

    @Test fun `tocar una seccion y un ajuste deja a los vecinos a la izquierda`() = runComposeUiTest {
        montar()
        abrirImpresoras()
        titulo().assertTextEquals("Impresoras y cajón")
        izquierda(hasTestTag("ajuste:panelx")).assertExists()
        izquierda(hasTestTag("ajuste:impresoras")).assertIsSelected()
    }

    @Test fun `regresar cierra primero el nivel interno de la pagina`() = runComposeUiTest {
        montar()
        abrirImpresoras()
        onNodeWithText("Configurar").performClick()
        onNodeWithText("NIVEL INTERNO").assertExists()
        regresar()
        onNodeWithText("LISTA DE IMPRESORAS").assertExists()
        regresar()
        onNodeWithText("LISTA DE IMPRESORAS").assertDoesNotExist()
        titulo().assertTextEquals("Hardware y aparatos")
        derecha(hasTestTag("ajuste:impresoras")).assertExists()
    }

    @Test fun `Esc en la ventana real de WINDOWS hace lo mismo que regresar`() = runComposeUiTest {
        banco.preparar()
        val base = catalogo()
        var abierta by mutableStateOf(true)
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                ConfiguracionDeAndroid(1280.dp, 800.dp) {
                    AvoqadoTheme(darkTheme = false) {
                        if (abierta) {
                            VentanaDeAjustes(
                                entradas = base,
                                ancha = true,
                                alCerrar = { cierres++; abierta = false },
                                abrirEnlace = { enlaces += it },
                                idInicial = IdsDeAjustes.IMPRESORAS,
                            )
                        }
                    }
                }
            }
        }
        fun esc() = onNodeWithTag("ajustes-derecha").performKeyInput { pressKey(Key.Escape) }

        onNodeWithText("Configurar").performClick()
        titulo().assertTextEquals("CONFIG 1")
        esc()
        onNodeWithText("LISTA DE IMPRESORAS").assertIsDisplayed()   // la ventana no se escondió
        assertEquals(0, cierres)

        izquierda(hasText("Hardware y aparatos")).performClick()
        abrirBloqueada()
        ocupado = true
        esc()
        onNodeWithText("PÁGINA BLOQUEADA").assertIsDisplayed()
        assertEquals(0, cierres)

        ocupado = false
        esc()
        titulo().assertTextEquals("Este aparato")
        esc()   // a la raíz
        assertEquals(0, cierres)
        esc()   // en la raíz, sale de Ajustes
        assertEquals(1, cierres)
        onNodeWithTag("ajustes-derecha").assertDoesNotExist()
    }

    @Test fun `el nivel interno pone su titulo en la cabecera`() = runComposeUiTest {
        montar()
        abrirImpresoras()
        onNodeWithText("Configurar").performClick()
        titulo().assertTextEquals("CONFIG 1")
        regresar()
        titulo().assertTextEquals("Impresoras y cajón")
    }

    @Test fun `el regreso de una pagina que ya salio no se usa`() = runComposeUiTest {
        montar()
        abrirImpresoras()
        onNodeWithText("Configurar").performClick()
        izquierda(hasTestTag("ajuste:pantalla")).performClick()
        onNodeWithText("PÁGINA PANTALLA").assertExists()
        regresar()
        onNodeWithText("LISTA DE IMPRESORAS").assertDoesNotExist()
        titulo().assertTextEquals("Hardware y aparatos")
    }

    @Test fun `en 400 hay una sola columna con regresar en cada nivel`() = runComposeUiTest {
        montar(400.dp)
        onNodeWithTag("ajustes-izquierda").assertDoesNotExist()
        titulo().assertTextEquals("Ajustes")
        onNodeWithContentDescription("Regresar").assertDoesNotExist()   // la raíz sólo tiene ✕

        onNodeWithText("Hardware y aparatos").performClick()
        titulo().assertTextEquals("Hardware y aparatos")
        regresar()
        titulo().assertTextEquals("Ajustes")
        onNodeWithText("Cobro").assertExists()

        onNodeWithText("Hardware y aparatos").performClick()
        onNodeWithTag("ajuste:impresoras").performClick()
        onNodeWithText("LISTA DE IMPRESORAS").assertExists()
        onNodeWithContentDescription("Regresar").assert(hasText("Hardware y aparatos"))   // «← <nivel anterior>»
        regresar()
        onNodeWithText("LISTA DE IMPRESORAS").assertDoesNotExist()
        titulo().assertTextEquals("Hardware y aparatos")
    }

    @Test fun `en 400 el regresar de un nivel interno dice el titulo de su pagina`() = runComposeUiTest {
        montar(400.dp)
        onNodeWithText("Hardware y aparatos").performClick()
        onNodeWithTag("ajuste:impresoras").performClick()
        onNodeWithText("Configurar").performClick()
        titulo().assertTextEquals("CONFIG 1")
        onNodeWithContentDescription("Regresar").assert(hasText("Impresoras y cajón"))   // regresa a la página, no a la sección
        regresar()
        onNodeWithText("LISTA DE IMPRESORAS").assertExists()
        titulo().assertTextEquals("Impresoras y cajón")
        onNodeWithContentDescription("Regresar").assert(hasText("Hardware y aparatos"))
    }

    // MARK: - Buscador

    @Test fun `escribir en el buscador no quita la pagina`() = runComposeUiTest {
        montar()
        ocupado = true
        abrirBloqueada()
        buscar("caj")
        onNodeWithText("PÁGINA BLOQUEADA").assertExists()
        izquierda(hasTestTag("ajuste:impresoras")).performClick()
        onNodeWithText("PÁGINA BLOQUEADA").assertExists()
        onNodeWithText("LISTA DE IMPRESORAS").assertDoesNotExist()
    }

    @Test fun `cruzar 840 no borra lo escrito`() = runComposeUiTest {
        val ancho = montar()
        izquierda(hasText("Hardware y aparatos")).performClick()
        derecha(hasTestTag("ajuste:pantalla")).performClick()
        onNodeWithTag("campo").performTextInput("192.168.1.50")
        runOnIdle { ancho.value = 700.dp }
        onNodeWithTag("ajustes-izquierda").assertDoesNotExist()
        onNodeWithTag("campo").assertTextEquals("192.168.1.50")
        runOnIdle { ancho.value = 1280.dp }
        onNodeWithTag("ajustes-izquierda").assertExists()
        onNodeWithTag("campo").assertTextEquals("192.168.1.50")
    }

    @Test fun `buscar cajon abre impresoras`() = runComposeUiTest {
        montar()
        buscar("cajon")
        izquierda(hasTestTag("ajuste:impresoras")).performClick()
        onNodeWithText("LISTA DE IMPRESORAS").assertExists()
        onNodeWithTag("ajustes-buscador").assertTextEquals("")
    }

    @Test fun `sin resultados lo dice`() = runComposeUiTest {
        montar()
        buscar("zzz")
        onNodeWithText("No hay ajustes con «zzz»").assertExists()
    }

    // MARK: - Ligas, permisos y veto

    @Test fun `una liga al panel abre el navegador y no navega`() = runComposeUiTest {
        montar()
        izquierda(hasText("Hardware y aparatos")).performClick()
        derecha(hasTestTag("ajuste:panelx")).performClick()
        assertEquals(listOf("https://x"), enlaces)
        titulo().assertTextEquals("Hardware y aparatos")
    }

    @Test fun `sin permiso no se abre y dice por que`() = runComposeUiTest {
        montar()
        izquierda(hasText("Este aparato")).performClick()
        derecha(hasText("Pide a un gerente")).assertExists()
        derecha(hasTestTag("ajuste:sinpermiso")).assertIsNotEnabled().performClick()
        onNodeWithText("PÁGINA SIN PERMISO").assertDoesNotExist()
        titulo().assertTextEquals("Este aparato")
    }

    @Test fun `una pagina ocupada no deja salir y se pregunta al momento`() = runComposeUiTest {
        montar()
        abrirBloqueada()
        ocupado = true
        onNodeWithContentDescription("Cerrar ajustes").performClick()
        regresar()
        izquierda(hasTestTag("ajuste:modo")).performClick()
        onNodeWithTag("ajustes-tarjeta").performClick()
        onNodeWithText("Cerrar todo").performClick()
        onNodeWithText("PÁGINA BLOQUEADA").assertExists()
        onNodeWithText("PÁGINA MODO").assertDoesNotExist()
        assertEquals(0, cierres)

        ocupado = false   // sin recomponer: se pregunta en el momento del toque
        regresar()
        onNodeWithText("PÁGINA BLOQUEADA").assertDoesNotExist()
        titulo().assertTextEquals("Este aparato")
    }

    @Test fun `la pagina vive toda la visita`() = runComposeUiTest {
        montar()
        abrirImpresoras()
        assertEquals(1, altasDeImpresoras)
        onNodeWithText("Configurar").performClick()
        regresar()
        onNodeWithText("LISTA DE IMPRESORAS").assertExists()
        assertEquals(1, altasDeImpresoras)
        assertEquals(0, bajasDeImpresoras)

        buscar("Propinas")
        izquierda(hasTestTag("ajuste:propinas")).performClick()
        onNodeWithText("PÁGINA PROPINAS").assertExists()
        assertEquals(1, altasDeImpresoras)
        assertEquals(1, bajasDeImpresoras)
    }

    @Test fun `una liga abre el navegador desde el buscador y desde los vecinos`() = runComposeUiTest {
        montar()
        abrirImpresoras()
        buscar("Panel")
        izquierda(hasTestTag("ajuste:panelx")).performClick()
        assertEquals(listOf("https://x"), enlaces)
        onNodeWithText("LISTA DE IMPRESORAS").assertExists()

        onNodeWithTag("ajustes-buscador").performTextClearance()
        izquierda(hasTestTag("ajuste:panelx")).performClick()
        assertEquals(listOf("https://x", "https://x"), enlaces)
        onNodeWithText("LISTA DE IMPRESORAS").assertExists()
    }

    @Test fun `con la pagina ocupada una liga no abre el navegador ni desde el buscador ni desde los vecinos`() = runComposeUiTest {
        // «Bloqueada» no tiene ligas vecinas: para los vecinos, una página que veta igual, en Hardware junto a «Panel X».
        val fuente = object : FuenteDeAjuste {
            @Composable override fun entradas() = listOf(
                entrada("ocupada", SeccionDeAjustes.HARDWARE, "Ocupada", "Veta la salida",
                    DestinoDeAjuste.Pagina(contenido = { control -> control.AlSalir { !ocupado }; Text("PÁGINA OCUPADA") })),
            )
        }
        montar(fuentes = listOf(fuente))
        abrirBloqueada()
        ocupado = true
        buscar("Panel")
        izquierda(hasTestTag("ajuste:panelx")).performClick()   // resultado del buscador
        assertEquals(emptyList<String>(), enlaces)
        onNodeWithText("PÁGINA BLOQUEADA").assertExists()

        onNodeWithTag("ajustes-buscador").performTextClearance()
        ocupado = false
        izquierda(hasText("Este aparato")).performClick()
        izquierda(hasText("Hardware y aparatos")).performClick()
        derecha(hasTestTag("ajuste:ocupada")).performClick()
        ocupado = true
        izquierda(hasTestTag("ajuste:panelx")).performClick()   // vecino
        assertEquals(emptyList<String>(), enlaces)
        onNodeWithText("PÁGINA OCUPADA").assertExists()

        ocupado = false   // sin recomponer: se pregunta en el momento del toque
        izquierda(hasTestTag("ajuste:panelx")).performClick()
        assertEquals(listOf("https://x"), enlaces)
    }

    @Test fun `lo gris dice por que tambien en la lista de vecinos`() = runComposeUiTest {
        montar()
        izquierda(hasText("Este aparato")).performClick()
        derecha(hasTestTag("ajuste:modo")).performClick()
        onNodeWithText("PÁGINA MODO").assertExists()
        izquierda(hasText("Pide a un gerente")).assertExists()
    }

    @Test fun `un cajero de WINDOWS que busca quickpay ve por que esta en gris`() = runComposeUiTest {
        val pagina = DestinoDeAjuste.Pagina({})
        val ctx = ContextoDeAjustes(
            esEscritorio = true, esAdministrador = false, puedeConfigurarMaquina = false, venueSlug = "x",
            impresorasGuardadas = 0, rolesDeImpresoras = emptySet(), hayOtrasImpresoras = false, hayImpresorasDelLocal = false,
            puedeEditarImpresorasEnElPanel = false, pantallaDelClienteDetectada = false, barrasEscondidas = false, modoActual = "Mostrador",
            bloqueoDePantalla = AjusteDelBloqueo(), puedeCambiarBloqueo = false,
        )
        montar(base = catalogoDelPos(ctx, ContenidosDelPos(pagina, pagina, pagina, pagina, pagina, pagina, pagina, pagina, pagina, pagina, pagina, pagina, pagina, pagina)))
        buscar("quickpay")
        izquierda(hasTestTag("ajuste:${IdsDeAjustes.MAQUINA_DE_EFECTIVO}")).assertIsNotEnabled()
        izquierda(hasText(TEXTO_SIN_PERMISO)).assertExists()
    }

    @Test fun `una fuente nueva aparece sin tocar nada mas`() = runComposeUiTest {
        val fuente = object : FuenteDeAjuste {
            @Composable override fun entradas() = listOf(
                entrada("bloqueo", SeccionDeAjustes.HARDWARE, "Bloqueo de pantalla", "Pide el PIN al volver", pagina("PÁGINA BLOQUEO"),
                    razon = "Sólo administradores"),
            )
        }
        montar(fuentes = listOf(fuente))
        izquierda(hasText("Hardware y aparatos")).performClick()
        derecha(hasTestTag("ajuste:bloqueo")).assertIsNotEnabled()
        derecha(hasText("Sólo administradores")).assertExists()
        derecha(hasTestTag("ajuste:impresoras")).assertExists()
    }

    @Test fun `idInicial abre directo y regresar camina hacia arriba`() = runComposeUiTest {
        montar(idInicial = IdsDeAjustes.IMPRESORAS)
        onNodeWithText("LISTA DE IMPRESORAS").assertExists()
        regresar()
        titulo().assertTextEquals("Hardware y aparatos")
        derecha(hasTestTag("ajuste:impresoras")).assertExists()
    }

    @Test fun `mientrasEstaAbierta vive mientras la pagina este abierta`() = runComposeUiTest {
        val ancho = montar()
        izquierda(hasText("Hardware y aparatos")).performClick()
        derecha(hasTestTag("ajuste:pantalla")).performClick()
        onNodeWithText("PÁGINA PANTALLA").assertExists()
        assertEquals(1, altasMientras)
        runOnIdle { ancho.value = 700.dp }
        onNodeWithTag("ajustes-izquierda").assertDoesNotExist()
        runOnIdle { ancho.value = 1280.dp }
        onNodeWithTag("ajustes-izquierda").assertExists()
        assertEquals(1, altasMientras)
        assertEquals(0, bajasMientras)
        regresar()
        onNodeWithText("PÁGINA PANTALLA").assertDoesNotExist()
        assertEquals(1, bajasMientras)
    }

    @Test fun `la tarjeta del modo dice el modo y abre su pagina`() = runComposeUiTest {
        montar()
        onNodeWithTag("ajustes-tarjeta").assert(hasText("Modo: Mostrador")).performClick()
        onNodeWithText("PÁGINA MODO").assertExists()
    }

    @Test fun `cerrar llama alCerrar`() = runComposeUiTest {
        montar()
        onNodeWithContentDescription("Cerrar ajustes").performClick()
        assertEquals(1, cierres)
    }
}
