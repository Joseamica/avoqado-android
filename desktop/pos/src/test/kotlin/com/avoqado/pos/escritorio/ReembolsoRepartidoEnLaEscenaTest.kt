package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.escritorio.Bitacora
import com.avoqado.escritorio.Escritorio
import com.avoqado.escritorio.configuracionDeAndroid
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.TecladoDelGerente
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.transactions.data.DesenlaceDeReembolso
import com.avoqado.pos.transactions.data.PendingRefund
import com.avoqado.pos.transactions.data.RefundPendingStore
import com.avoqado.pos.transactions.data.RefundRepository
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.transactions.data.model.TransactionItem
import com.avoqado.pos.transactions.presentation.BorradorDelReembolso
import com.avoqado.pos.transactions.presentation.ConexionDeDevolucionViewModel
import com.avoqado.pos.transactions.presentation.IssueRefundSheet
import com.avoqado.pos.transactions.presentation.PantallaDelReembolso
import com.avoqado.pos.transactions.presentation.ReembolsoEnPantalla
import com.avoqado.pos.transactions.presentation.SaldoAFavorDelReembolsoViewModel
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient

/**
 * hz:801a9cf9:D2: un producto de $800 pagado $300 en efectivo y $500 por transferencia, en la hoja de verdad y contra un SERVIDOR de
 * mentira: qué ve la cajera, qué se manda, y qué pasa si la respuesta se pierde o la cuenta cambió.
 */
@OptIn(ExperimentalTestApi::class)
class ReembolsoRepartidoEnLaEscenaTest {
    private val enviados = CopyOnWriteArrayList<String>()
    private val preguntas = CopyOnWriteArrayList<String>()
    private val aLaTerminal = CopyOnWriteArrayList<String>()

    /** Estado y cuerpo; `null` = el SERVIDOR lo recibió y la respuesta se perdió. */
    @Volatile private var vistaPrevia: Pair<Int, String> = 200 to reparto(30000, 50000)
    private val respuestas = CopyOnWriteArrayList<Pair<Int, String>?>()
    /** Qué contesta la terminal al abrirla, y si se hace esperar. */
    @Volatile private var alAbrir: Pair<Int, String> = 200 to "{}"
    @Volatile private var esperaAlAbrir: CountDownLatch? = null
    @Volatile private var terminales = listOf("t1" to "Caja")
    @Volatile private var esperaAlReembolsar: CountDownLatch? = null
    /** La pregunta que ya descuenta lo que volvió de la terminal. */
    @Volatile private var esperaAlDescontar: CountDownLatch? = null
    private val hecho = 201 to """{"success":true,"data":{"refundId":"r","amount":800.0,"remainingRefundable":0.0,"status":"COMPLETED"}}"""

    private val servidor: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { x ->
            x.use {
                val cuerpo = it.requestBody.readBytes().decodeToString()
                val ruta = it.requestURI.path
                val contesta = when {
                    ruta.endsWith("/preview") -> {
                        preguntas += cuerpo
                        if ("covers" in cuerpo) esperaAlDescontar?.await(20, TimeUnit.SECONDS)
                        vistaPrevia
                    }
                    ruta.endsWith("/terminals/online") -> 200 to
                        terminales.joinToString(",", """{"success":true,"terminals":[""", "]}") { (id, nombre) -> """{"terminalId":"$id","name":"$nombre"}""" }
                    ruta.endsWith("/refund-request") -> { aLaTerminal += cuerpo; esperaAlAbrir?.await(20, TimeUnit.SECONDS); alAbrir }
                    else -> { enviados += cuerpo; esperaAlReembolsar?.await(20, TimeUnit.SECONDS); if (respuestas.isEmpty()) hecho else respuestas.removeAt(0) }
                }
                if (contesta != null) {
                    // Como el SERVIDOR de verdad: el eco prueba que la respuesta es suya.
                    it.requestHeaders.getFirst("X-Correlation-ID")?.let { id -> it.responseHeaders.add("X-Correlation-ID", id) }
                    val bytes = contesta.second.toByteArray()
                    it.sendResponseHeaders(contesta.first, bytes.size.toLong())
                    it.responseBody.write(bytes)
                }
            }
        }
        executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } } // una terminal que se hace esperar no calla lo demás
        start()
    }

    private fun reparto(efectivo: Int, transferencia: Int, propina: Int = 0) = """{"success":true,"data":{"totalCents":${efectivo + transferencia + propina},
        "tipAvailableCents":$propina,"tipDefault":${propina > 0},"parts":[
        {"paymentId":"venta","saleCents":$efectivo,"tipCents":$propina,"method":"CASH","label":null,"refundToGiftCardBalance":false},
        {"paymentId":"otro","saleCents":$transferencia,"tipCents":0,"method":"BANK_TRANSFER","label":null,"refundToGiftCardBalance":false}]}}"""

    private val venta = Transaction(
        id = "venta", method = "CASH", amount = 300.0, remainingRefundable = 300.0, remainingRefundableSale = 300.0, remainingRefundableTip = 0.0,
        canChooseRefundMethod = true, hasOtherPayments = true, refundOnTerminal = false, devolucionesDelFolio = emptyList(),
        items = listOf(TransactionItem(id = "a1", productName = "Chamarra", unitPrice = 800.0, amount = 800.0, remainingQty = 1, trackInventory = true)),
    )

    @BeforeTest fun inyectorPropio() {
        val carpeta = Files.createTempDirectory("reembolso-repartido")
        Bitacora.iniciar(carpeta)
        val actividad = ActividadDeEscritorio(carpeta)
        Escritorio.instalar(actividad, Inyector.crear(actividad))
    }

    @AfterTest fun soltar() {
        servidor.stop(0)
        ReembolsoEnPantalla.estado.value = null
    }

    private val montaje = mutableIntStateOf(0)
    /** La venta como la relee el detalle después de un «no». */
    private val releida = mutableStateOf<Transaction?>(null)
    private var terminado = 0
    /** La hoja la cierra quien lleva el envío, como el detalle. */
    private val abierta = mutableStateOf(true)
    private var aviso: String? = null
    private var rechazos = 0
    private var cerradas = 0
    private val delGerente get() = Escritorio.inyector.getInstance(ManagerOverrideCoordinator::class.java)
    @Volatile private var sinConfirmar: PendingRefund? = null

    private fun pantalla(ancho: Int = 1007, alto: Int = 601, operacion: Transaction = venta, prueba: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(ancho, alto) {
            val inyector = Escritorio.inyector
            val almacen = inyector.getInstance(SecureStorage::class.java)
            almacen.saveLogin("caja", "caja@prueba.mx", "Caja", "Uno", "venue-a", "Local", "local", "OWNER", "a", "r", venuePermissions = listOf("*:*"))
            val repositorio = RefundRepository(almacen, OkHttpClient.Builder().retryOnConnectionFailure(false).build())
            repositorio.baseUrl = "http://${servidor.address.hostString}:${servidor.address.port}/api/v1"
            val conexion = Escritorio.crearViewModel(ConexionDeDevolucionViewModel::class.java, SavedStateHandle())
            val saldo = Escritorio.crearViewModel(SaldoAFavorDelReembolsoViewModel::class.java, SavedStateHandle())
            BorradorDelReembolso.olvidar("${operacion.id}|${almacen.userId}")
            // El almacén de verdad: se guarda antes de salir. Es uno por proceso: lo que dejó otra prueba se borra.
            val guardados = inyector.getInstance(RefundPendingStore::class.java)
            runBlocking { guardados.pendiente("venue-a", operacion.id)?.let { guardados.borrar(it) } }
            val terminales = TerminalPaymentService(almacen, OkHttpClient.Builder().retryOnConnectionFailure(false).build())
            terminales.baseUrl = repositorio.baseUrl
            setContent {
                CompositionLocalProvider(
                    LocalContext provides Escritorio.contexto,
                    LocalConfiguration provides configuracionDeAndroid(ancho.dp, alto.dp, 1f),
                    LocalView provides View(Escritorio.contexto),
                    LocalEsEscritorio provides true,
                    LocalDensity provides Density(1f, 1f),
                ) {
                    val detalle = rememberCoroutineScope() // como el modelo del detalle: sobrevive a girar y a cerrar la hoja
                    AvoqadoTheme(darkTheme = false) { key(montaje.intValue) {
                        // En la raíz, como en la app
                        PantallaDelReembolso(almacen.generacionDeSesion.collectAsState().value)
                        TecladoDelGerente(delGerente) { null }
                        if (abierta.value) IssueRefundSheet(
                            transaction = releida.value ?: operacion, maxRefundable = operacion.remainingRefundable, refundRepository = repositorio,
                            terminalPaymentService = terminales,
                            puedeDevolverEnEfectivo = true, codigoDeEncargadoActivo = false, onDismiss = { cerradas++ }, releerVenta = { rechazos++ },
                            enviar = { pedido -> detalle.async {
                                ReembolsoEnPantalla.reembolsar(repositorio, guardados, pedido, almacen.generacion, reenvio = false).also {
                                    if (it is DesenlaceDeReembolso.Hecho || it is DesenlaceDeReembolso.Pendiente) abierta.value = false
                                    if (it is DesenlaceDeReembolso.Hecho) { aviso = pedido.aviso; terminado++ }
                                    if (it is DesenlaceDeReembolso.Pendiente) sinConfirmar = guardados.pendiente("venue-a", pedido.paymentId)
                                }
                            } },
                            conexion = conexion, saldo = saldo, esperaDelRepartoMs = 100,
                        )
                    } }
                }
            }
            waitForIdle()
            prueba()
        }

    private fun ComposeUiTest.hay(texto: String) = onAllNodesWithText(texto, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun ComposeUiTest.esperar(texto: String) = hasta("aparece «$texto»") { hay(texto) }

    /** 🔴 Compose 1.7.3 de escritorio arma el aviso de `waitUntil` al vencer, pero no lo lanza: sin este tope, una falla da vueltas para siempre. */
    private fun ComposeUiTest.hasta(que: String, condicion: () -> Boolean) {
        val fin = System.nanoTime() + 20_000_000_000
        waitUntil(timeoutMillis = 30_000) { condicion() || System.nanoTime() > fin }
        if (!condicion()) fail("No pasó: $que. En pantalla: " + onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text))
            .fetchSemanticsNodes().joinToString(" | ") { it.config[SemanticsProperties.Text].joinToString(" ") })
    }

    private fun ComposeUiTest.escoger() {
        onNodeWithText("Chamarra").performClick()
        onNodeWithText("Selecciona un motivo").performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Productos devueltos").performClick()
        waitForIdle()
    }

    /** Lo que no se hizo lo dice la pantalla del reembolso; al quitarla sigue la hoja con lo capturado. */
    private fun ComposeUiTest.entendido() {
        hasta("se puede tocar «Entendido»") { onAllNodes(hasText("Entendido") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Entendido").performClick()
        waitForIdle()
    }

    /** Con algo en camino no cambia qué se devuelve: ni la pestaña ni el producto, aunque los toquen. */
    private fun ComposeUiTest.loElegidoSeQueda(producto: String = "Chamarra") {
        onNodeWithText("Reembolsos por importe").assertIsNotEnabled().performClick()
        // Su nombre sale dos veces: en la lista y, marcado, en «Reabastecer existencias».
        onAllNodesWithText(producto)[0].performScrollTo().assertIsNotEnabled().performClick()
        waitForIdle()
        assertTrue(hay("Selecciona los productos a reembolsar"), "sigue en productos")
    }

    private fun ComposeUiTest.sePuedeAbrirUna() = onAllNodes(hasText("Abrir en la terminal") and isEnabled()).fetchSemanticsNodes().isNotEmpty()

    private fun campo(cuerpo: String, nombre: String) = Regex(""""$nombre":("[^"]*"|\[[^]]*]|[^,}]+)""").find(cuerpo)?.groupValues?.get(1)

    @Test fun `P1 un toque devuelve el producto entero y ensena cuanto sale de cada cobro`() = pantalla {
        assertFalse(hay("Venta máxima reembolsable"), "con otros cobros, lo de éste no es el máximo")
        escoger()
        esperar("Sale de 2 cobros de esta cuenta")
        listOf("Sale de la caja.", "Tú le haces la transferencia.", "$300.00", "$500.00").forEach { assertTrue(hay(it), "falta «$it»") }
        assertFalse(hay("Venta disponible"))
        assertFalse(hay("Reembolsar con"), "cada parte regresa por su medio")
        onNodeWithText("Reembolsar $800.00").assertIsEnabled().performClick()
        hasta("termina") { terminado == 1 }
        assertEquals("""[{"paymentId":"venta","saleCents":30000,"tipCents":0},{"paymentId":"otro","saleCents":50000,"tipCents":0}]""", campo(enviados.single(), "parts"))
        assertEquals("""[{"orderItemId":"a1","quantity":1}]""", campo(enviados.single(), "items"))
        assertEquals(null, campo(enviados.single(), "tipRefundCents"))
        assertEquals(null, aviso)
    }

    @Test fun `P1 si la cuenta cambio no se manda lo viejo - lo dice, vuelve a preguntar y la llave es otra`() {
        respuestas += 409 to """{"success":false,"code":"REFUND_SPLIT_CHANGED","message":"Lo que queda por devolver cambió. Revisa las cantidades y confirma otra vez."}"""
        pantalla {
            escoger()
            esperar("Reembolsar $800.00")
            vistaPrevia = 200 to reparto(10000, 70000)
            onNodeWithText("Reembolsar $800.00").performClick()
            esperar("El reembolso no se hizo")
            entendido()
            assertTrue(hay("Lo que queda por devolver cambió"), "el motivo se queda junto a lo que hay que corregir")
            esperar("$700.00")
            onNodeWithText("Reembolsar $800.00").assertIsEnabled().performClick()
            hasta("termina") { terminado == 1 }
            assertEquals(1, rechazos, "la venta se relee: otra caja pudo devolver este cobro")
            assertTrue(campo(enviados[0], "idempotencyKey") != campo(enviados[1], "idempotencyKey"))
            assertTrue(campo(enviados[1], "parts")!!.contains("70000"))
        }
    }

    @Test fun `lo que otra caja ya devolvio deja de estar marcado y no viaja en cero`() {
        val gorra = TransactionItem(id = "a2", productName = "Gorra", unitPrice = 100.0, amount = 100.0, remainingQty = 1)
        val dos = venta.copy(items = venta.items + gorra)
        respuestas += 409 to """{"success":false,"code":"REFUND_SPLIT_CHANGED","message":"Lo que queda por devolver cambió."}"""
        vistaPrevia = 200 to reparto(30000, 60000)
        pantalla(operacion = dos) {
            onNodeWithText("Gorra").performClick()
            escoger()
            esperar("Reembolsar $900.00")
            onNodeWithText("Reembolsar $900.00").performClick()
            hasta("se relee la venta") { rechazos == 1 }
            entendido()
            vistaPrevia = 200 to reparto(5000, 5000)
            releida.value = dos.copy(items = listOf(venta.items.single().copy(refundedQty = 1, remainingQty = 0), gorra))
            esperar("Reembolsar $100.00")
            onNodeWithText("Reembolsar $100.00").assertIsEnabled().performClick()
            hasta("termina") { terminado == 1 }
            assertEquals("""[{"orderItemId":"a2","quantity":1}]""", campo(enviados.last(), "items"))
        }
    }

    @Test fun `si todo sale de otro cobro lo ensena antes y el detalle se entera despues`() {
        vistaPrevia = 200 to """{"success":true,"data":{"totalCents":80000,"tipAvailableCents":0,"tipDefault":false,"parts":[
            {"paymentId":"otro","saleCents":80000,"tipCents":0,"method":"BANK_TRANSFER","label":null,"refundToGiftCardBalance":false}]}}"""
        pantalla {
            escoger()
            esperar("Sale de otro cobro de esta cuenta")
            onNodeWithText("Reembolsar $800.00").performClick()
            hasta("termina") { terminado == 1 }
            assertEquals("Reembolso emitido. Salió de otro cobro de esta cuenta: Transferencia.", aviso)
        }
    }

    @Test fun `la propina de los cobros que se tocan arranca marcada y quitarla no vuelve a preguntar`() {
        vistaPrevia = 200 to reparto(30000, 50000, propina = 2000)
        pantalla {
            escoger()
            esperar("Reembolsar $820.00")
            assertTrue(hay("$320.00"), "la propina sale del cobro que la trae")
            val antes = preguntas.size
            onNodeWithText("Incluir propina", substring = true).performScrollTo().performClick()
            esperar("Reembolsar $800.00")
            assertTrue(hay("$300.00"))
            assertEquals(antes, preguntas.size)
            onNodeWithText("Reembolsar $800.00").performClick()
            hasta("termina") { terminado == 1 }
            assertFalse(campo(enviados.single(), "parts")!!.contains("2000,") || enviados.single().contains(""""tipCents":2000"""))
            esperar("Reembolso registrado")
            assertTrue(hay("$300.00 · Efectivo. Sale de la caja."), "se entrega lo que se mandó, sin la propina que se quitó")
            assertTrue(hay("$500.00 · Transferencia. Tú le haces la transferencia."))
        }
    }

    /** Codex r7 #3: decía «Reembolso completado» de un dinero que devuelve la app, no el negocio. */
    @Test fun `P1 lo de una app de reparto queda registrado, y dice que lo devuelve ella`() = pantalla(operacion = venta.copy(
        method = "OTHER", tenderLabel = "Uber Eats", refundReturnedBy = "DELIVERY_APP", canChooseRefundMethod = false, hasOtherPayments = false,
        amount = 800.0, remainingRefundable = 800.0, remainingRefundableSale = 800.0)) {
        escoger()
        esperar("Reembolsar $800.00")
        onNodeWithText("Reembolsar $800.00").performClick()
        esperar("Reembolso registrado")
        assertTrue(hay("lo devuelve Uber Eats, no tú"))
        assertFalse(hay("Reembolso completado"))
    }

    /** Codex r8 #7: decía «Otro», y quien entrega el dinero no sabía con qué. */
    @Test fun `el credito de un cambio dice con que se devuelve de verdad`() = pantalla(operacion = venta.copy(
        method = "OTHER", tenderLabel = "Crédito de cambio", tenderSystemKind = "EXCHANGE_CREDIT", chainRefundMethod = "OTHER", chainRefundLabel = "Vales",
        canChooseRefundMethod = false, hasOtherPayments = false, amount = 800.0, remainingRefundable = 800.0, remainingRefundableSale = 800.0)) {
        escoger()
        onNodeWithText("Reembolsar $800.00").assertIsEnabled().performClick()
        hasta("termina") { terminado == 1 }
        esperar("Reembolso registrado")
        assertTrue(hay("Vales\n"), "el nombre del medio, antes de quién lo entrega")
        assertFalse(hay("Otro") || hay("Crédito de cambio\n"))
    }

    @Test fun `si falta una tarjeta de la terminal sigue el aviso y no se puede confirmar`() {
        vistaPrevia = 200 to """{"success":true,"data":{"totalCents":80000,"parts":null,"reason":"NEEDS_TERMINAL","missingCents":50000,"tipAvailableCents":0,"tipDefault":false}}"""
        pantalla {
            escoger()
            esperar("Abrir en la terminal")
            onNodeWithText("Reembolsar $800.00").assertIsNotEnabled()
            assertTrue(enviados.isEmpty())
        }
    }

    private fun tarjeta(estado: String, cabe: Boolean = true) = """{"paymentId":"tarjeta","state":"$estado","saleCents":50000,"tipCents":0,"fits":$cabe,
        "last4":"4242"${if (estado == "RETURNED") ""","refundPaymentId":"r1","returnedAt":"2026-12-24T20:05:00.000Z"""" else ""}}"""
    private fun faltaTarjeta(estado: String) = 200 to """{"success":true,"data":{"totalCents":80000,"coveredCents":0,"parts":null,"reason":"NEEDS_TERMINAL",
        "missingCents":50000,"tipAvailableCents":0,"tipDefault":false,"terminalCards":[${tarjeta(estado)}]}}"""
    private val soloEfectivo = 200 to """{"success":true,"data":{"totalCents":30000,"coveredCents":50000,"tipAvailableCents":0,"tipDefault":false,
        "terminalCards":[${tarjeta("RETURNED")}],"parts":[
        {"paymentId":"venta","saleCents":30000,"tipCents":0,"method":"CASH","label":null,"refundToGiftCardBalance":false}]}}"""

    @Test fun `P1 la tarjeta se reembolsa en la terminal, la hoja se entera sola y pregunta, y con Si solo sale lo que falta`() {
        vistaPrevia = faltaTarjeta("OPEN")
        pantalla {
            escoger()
            esperar("$500.00 se pagaron con la tarjeta •••• 4242")
            assertTrue(hay("Abrir en la terminal"))
            assertTrue(hay("Abre el reembolso de la tarjeta en la terminal."))
            assertFalse(hay("Este cobro fue con tarjeta"), "el cobro abierto es efectivo")
            onNodeWithText("Reembolsar $800.00").assertIsNotEnabled()
            vistaPrevia = faltaTarjeta("RETURNED") // alguien la reembolsó en la terminal: nadie toca nada aquí
            esperar("Ya se reembolsaron $500.00 de la tarjeta •••• 4242")
            assertTrue(hay("¿Fue por este producto?"))
            assertTrue(hay("Contesta si lo que ya se reembolsó de la tarjeta"))
            onNodeWithText("Reembolsar $800.00").assertIsNotEnabled()
            vistaPrevia = soloEfectivo
            onNodeWithText("Sí").performScrollTo().performClick()
            esperar("Ya se reembolsaron $500.00 de lo que elegiste. Falta esto:")
            assertTrue(hay("Sale de este cobro"))
            onNodeWithText("Reembolsar $300.00").assertIsEnabled().performClick()
            hasta("termina") { terminado == 1 }
            assertEquals("""["r1"]""", campo(enviados.single(), "covers"))
            assertEquals("""["r1"]""", campo(preguntas.last(), "covers"))
            assertEquals("""["r1"]""", campo(enviados.single(), "devolucionesDelFolioVistas"), "la que se acaba de ver en la terminal no es «otra»")
            assertEquals("""[{"paymentId":"venta","saleCents":30000,"tipCents":0}]""", campo(enviados.single(), "parts"))
        }
    }

    @Test fun `P1 una tarjeta a la vez, y lo que se mando a la terminal se espera aunque lo demas ya alcance`() {
        fun otra(estado: String) = tarjeta(estado).replace("\"tarjeta\"", "\"segunda\"").replace("4242", "1111")
        fun vista(tarjetas: String, partes: String?) = 200 to """{"success":true,"data":{"totalCents":80000,"coveredCents":0,"tipAvailableCents":0,
            "tipDefault":false,"terminalCards":[$tarjetas],"parts":$partes${if (partes == null) ""","reason":"NEEDS_TERMINAL","missingCents":30000""" else ""}}}"""
        val efectivo = """[{"paymentId":"venta","saleCents":80000,"tipCents":0,"method":"CASH","label":null,"refundToGiftCardBalance":false}]"""
        vistaPrevia = vista("${tarjeta("OPEN")},${otra("OPEN")}", null)
        pantalla(alto = 900) {
            escoger()
            esperar("Faltan $300.00. Abre una tarjeta a la vez")
            onAllNodesWithText("Abrir en la terminal")[0].performScrollTo().performClick()
            esperar("Primero que terminen la que ya mandaste a la terminal.")
            assertEquals("tarjeta", campo(aLaTerminal.single(), "paymentId")?.trim('"'))
            onNodeWithText("Abrir en la terminal").assertIsNotEnabled() // la segunda: abiertas las dos, saldrían $1,000 por $800
            // Otra caja movió la cuenta y el efectivo ya alcanza: el SERVIDOR deja de listar la que sigue abierta allá.
            vistaPrevia = vista("", efectivo)
            esperar("Falta que confirmen el reembolso en la terminal")
            hasta("ya no la lista") { !hay("•••• 1111") }
            onNodeWithText("Reembolsar $800.00").assertIsNotEnabled()
            // Y sigue preguntando sola: al volver, se descuenta sin que nadie la conteste.
            vistaPrevia = soloEfectivo
            esperar("Ya se reembolsaron $500.00 de lo que elegiste. Falta esto:")
            onNodeWithText("Reembolsar $300.00").assertIsEnabled()
            assertEquals(1, aLaTerminal.size)
        }
    }

    /** $500 con la tarjeta abierta y $300 con otra, las dos de la terminal. */
    private val conDosTarjetas = venta.copy(method = "CREDIT_CARD", refundOnTerminal = true, canChooseRefundMethod = false, amount = 500.0,
        remainingRefundable = 500.0, remainingRefundableSale = 500.0)
    private fun dosTarjetas(esta: String, otra: String, falta: Int = 80000) = 200 to """{"success":true,"data":{"totalCents":80000,"coveredCents":0,
        "tipAvailableCents":0,"tipDefault":false,"parts":null,"reason":"NEEDS_TERMINAL","missingCents":$falta,"terminalCards":[
        ${tarjeta(esta).replace("\"tarjeta\"", "\"venta\"")},
        ${tarjeta(otra).replace("\"tarjeta\"", "\"segunda\"").replace("4242", "1111").replace("50000", "30000").replace("\"r1\"", "\"r2\"")}]}}"""
    private val todoDevuelto = 200 to """{"success":true,"data":{"totalCents":80000,"parts":null,"reason":"ALL_RETURNED","terminalCards":[],
        "tipAvailableCents":0,"tipDefault":false}}"""

    @Test fun `P1 con las dos tarjetas ya devueltas nunca dice que no se ha reembolsado nada, y la venta se relee`() {
        vistaPrevia = dosTarjetas("OPEN", "OPEN")
        pantalla(alto = 900, operacion = conDosTarjetas) {
            escoger()
            esperar("Abre una tarjeta a la vez")
            onAllNodesWithText("Abrir en la terminal")[0].performScrollTo().performClick()
            esperar("Primero que terminen la que ya mandaste a la terminal.")
            vistaPrevia = dosTarjetas("RETURNED", "OPEN")
            esperar("Ya se reembolsaron $500.00 de la tarjeta •••• 4242")
            hasta("la venta se relee: a ese cobro ya no le queda") { rechazos == 1 }
            hasta("se sabe si hace falta la otra") { sePuedeAbrirUna() }
            onNodeWithText("Abrir en la terminal").performScrollTo().performClick()
            hasta("salen las dos, una por una") { aLaTerminal.map { campo(it, "paymentId") } == listOf("\"venta\"", "\"segunda\"") }
            vistaPrevia = todoDevuelto
            esperar("Ya se reembolsó toda la venta")
            hasta("se vuelve a leer") { rechazos >= 2 }
            fun ComposeUiTest.nadaMiente() = listOf("no se ha reembolsado nada", "Ábrelo desde aquí", "Esto no reembolsa el dinero", "Falta que confirmen")
                .forEach { assertFalse(hay(it), "sigue diciendo «$it»") }
            nadaMiente()
            assertTrue(hay("Ya se reembolsó en la terminal: no lo reembolses otra vez."))
            onNodeWithText("Reembolsos por importe").assertIsEnabled().performClick()
            waitForIdle()
            nadaMiente()
            assertTrue(hay("Ya se reembolsó en la terminal: no lo reembolses otra vez."))
        }
    }

    @Test fun `P1 con una tarjeta en la terminal no cambia lo elegido, y al volver sigue lo demas`() {
        vistaPrevia = faltaTarjeta("OPEN")
        pantalla(alto = 900) {
            escoger()
            esperar("$500.00 se pagaron con la tarjeta •••• 4242")
            onNodeWithText("Abrir en la terminal").performScrollTo().performClick()
            esperar("Falta que confirmen el reembolso en la terminal")
            // Por importe se confirmaban $300 con los $500 todavía abiertos allá, y la hoja dejaba de preguntar.
            loElegidoSeQueda()
            onAllNodesWithText("Chamarra")[1].assertIsEnabled() // si regresó al inventario sí se marca mientras tanto
            onNodeWithText("Reembolsar $800.00").assertIsNotEnabled()
            vistaPrevia = soloEfectivo
            esperar("Ya se reembolsaron $500.00 de lo que elegiste. Falta esto:")
            onNodeWithText("Reembolsos por importe").assertIsEnabled()
            onNodeWithText("Reembolsar $300.00").assertIsEnabled().performClick()
            hasta("termina") { terminado == 1 }
        }
    }

    @Test fun `P1 abierta por importe tampoco se confirma aqui, y dice que se termina alla`() =
        pantalla(alto = 900, operacion = conDosTarjetas) {
            onNodeWithText("Reembolsos por importe").performClick()
            waitForIdle()
            onNode(hasSetTextAction()).performTextInput("300")
            onNodeWithText("Selecciona un motivo").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Productos devueltos").performClick()
            waitForIdle()
            onNodeWithText("Reembolsar $300.00").assertIsEnabled()
            onNodeWithText("Abrir en la terminal").performClick()
            esperar("Esto se termina en la terminal: ya puedes cerrar esta pantalla.")
            onNodeWithText("Reembolsar $300.00").assertIsNotEnabled()
            onNodeWithText("Reembolsar productos").assertIsNotEnabled()
            assertTrue(enviados.isEmpty())
        }

    @Test fun `P1 vuelta la primera, la segunda no se abre hasta saber si todavia hace falta`() {
        vistaPrevia = dosTarjetas("OPEN", "OPEN")
        val suelta = CountDownLatch(1).also { esperaAlDescontar = it }
        pantalla(alto = 900, operacion = conDosTarjetas) {
            escoger()
            esperar("Abre una tarjeta a la vez")
            onAllNodesWithText("Abrir en la terminal")[0].performScrollTo().performClick()
            esperar("Primero que terminen la que ya mandaste a la terminal.")
            vistaPrevia = dosTarjetas("RETURNED", "OPEN")
            esperar("Ya se reembolsaron $500.00 de la tarjeta •••• 4242")
            hasta("pregunta cuánto falta") { preguntas.any { "covers" in it } }
            // Lo que se ve es del cálculo anterior: con la primera descontada, la segunda puede sobrar y saldría dinero de más.
            onNodeWithText("Abrir en la terminal").assertIsNotEnabled()
            assertTrue(hay("Calculando de qué cobro sale"))
            suelta.countDown()
            hasta("todavía hace falta") { sePuedeAbrirUna() }
            assertEquals(1, aLaTerminal.size)
        }
    }

    @Test fun `P1 si rechazan la pregunta con una tarjeta en la terminal lo dice, y sigue preguntando`() {
        vistaPrevia = faltaTarjeta("OPEN")
        pantalla(alto = 900) {
            escoger()
            esperar("$500.00 se pagaron con la tarjeta •••• 4242")
            hasta("se puede abrir") { sePuedeAbrirUna() }
            onNodeWithText("Abrir en la terminal").performScrollTo().performClick()
            esperar("Falta que confirmen el reembolso en la terminal")
            vistaPrevia = 400 to """{"success":false,"message":"No se pudo leer la cuenta."}"""
            esperar("No se pudo leer la cuenta. Esto se termina en la terminal: ya puedes cerrar esta pantalla.")
            onNodeWithText("Reembolsar $800.00").assertIsNotEnabled()
            vistaPrevia = soloEfectivo
            esperar("Ya se reembolsaron $500.00 de lo que elegiste. Falta esto:")
            hasta("se puede terminar") { onAllNodes(hasText("Reembolsar $300.00") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        }
    }

    /** La terminal devolvió y la hoja ya lo sabe; lo que contesta después «Abrir» no la regresa a «falta que confirmen». */
    private fun contestaTarde(antes: Pair<Int, String>?, tarde: Pair<Int, String>) {
        vistaPrevia = faltaTarjeta("OPEN")
        pantalla(alto = 900) {
            escoger()
            esperar("$500.00 se pagaron con la tarjeta •••• 4242")
            if (antes != null) {
                alAbrir = antes
                onNodeWithText("Abrir en la terminal").performScrollTo().performClick()
                esperar("No se pudo confirmar que el reembolso se abrió")
            }
            alAbrir = tarde
            val suelta = CountDownLatch(1).also { esperaAlAbrir = it }
            onNodeWithText("Abrir en la terminal").performScrollTo().performClick()
            hasta("sale a la terminal") { aLaTerminal.size == if (antes == null) 1 else 2 }
            vistaPrevia = soloEfectivo
            esperar("Ya se reembolsaron $500.00 de lo que elegiste. Falta esto:")
            suelta.countDown()
            hasta("se puede terminar") { onAllNodes(hasText("Reembolsar $300.00") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            assertFalse(hay("Falta que confirmen"))
            assertFalse(hay("No se pudo confirmar que el reembolso se abrió"))
            assertFalse(hay("La terminal está ocupada"))
        }
    }

    @Test fun `P1 la respuesta tardia de Abrir no deshace que la tarjeta ya volvio`() = contestaTarde(antes = null, tarde = 200 to "{}")

    @Test fun `P1 tampoco el no tardio de un segundo intento`() = contestaTarde(
        antes = 504 to """{"success":false,"status":"timeout","errorMessage":"La terminal no respondió."}""",
        tarde = 409 to """{"success":false,"message":"La terminal está ocupada con un cobro."}""",
    )

    @Test fun `P1 con dos tarjetas, abierta una no se abre la otra ni se pasa a por importe`() {
        vistaPrevia = dosTarjetas("OPEN", "OPEN")
        pantalla(alto = 900, operacion = conDosTarjetas) {
            escoger()
            esperar("Abre una tarjeta a la vez")
            onAllNodesWithText("Abrir en la terminal")[1].performScrollTo().performClick()
            esperar("Primero que terminen la que ya mandaste a la terminal.")
            onNodeWithText("Abrir en la terminal").assertIsNotEnabled()
            loElegidoSeQueda()
            assertEquals(1, aLaTerminal.size)
        }
    }

    @Test fun `P1 si la terminal no confirma que abrio, pudo abrirse - solo se ofrece esa misma`() {
        vistaPrevia = dosTarjetas("OPEN", "OPEN")
        alAbrir = 504 to """{"success":false,"status":"timeout","errorMessage":"La terminal no respondió. Revisa que la app esté abierta."}"""
        pantalla(alto = 900, operacion = conDosTarjetas) {
            escoger()
            esperar("Abre una tarjeta a la vez")
            onAllNodesWithText("Abrir en la terminal")[0].performScrollTo().performClick()
            esperar("No se pudo confirmar que el reembolso se abrió")
            onAllNodesWithText("Abrir en la terminal")[0].assertIsEnabled()
            onAllNodesWithText("Abrir en la terminal")[1].assertIsNotEnabled()
            // Un «no» claro del segundo intento no borra la duda del primero.
            alAbrir = 409 to """{"success":false,"message":"La terminal está ocupada con un cobro."}"""
            onAllNodesWithText("Abrir en la terminal")[0].performScrollTo().performClick()
            esperar("La terminal está ocupada con un cobro.")
            onAllNodesWithText("Abrir en la terminal")[1].assertIsNotEnabled()
        }
    }

    @Test fun `un no claro de la terminal deja abrir cualquiera de las dos`() {
        vistaPrevia = dosTarjetas("OPEN", "OPEN")
        alAbrir = 409 to """{"success":false,"message":"La terminal está ocupada con un cobro."}"""
        pantalla(alto = 900, operacion = conDosTarjetas) {
            escoger()
            esperar("Abre una tarjeta a la vez")
            onAllNodesWithText("Abrir en la terminal")[0].performScrollTo().performClick()
            esperar("La terminal está ocupada con un cobro.")
            onAllNodesWithText("Abrir en la terminal")[0].assertIsEnabled()
            onAllNodesWithText("Abrir en la terminal")[1].assertIsEnabled()
        }
    }

    @Test fun `P1 si la tableta gira mientras se abre, la otra sigue esperando`() {
        vistaPrevia = dosTarjetas("OPEN", "OPEN")
        val suelta = CountDownLatch(1).also { esperaAlAbrir = it }
        pantalla(alto = 900, operacion = conDosTarjetas) {
            escoger()
            esperar("Abre una tarjeta a la vez")
            onAllNodesWithText("Abrir en la terminal")[0].performScrollTo().performClick()
            hasta("sale a la terminal") { aLaTerminal.size == 1 }
            montaje.intValue++
            esperar("Primero que terminen la que ya mandaste a la terminal.")
            onAllNodesWithText("Abrir en la terminal")[1].assertIsNotEnabled()
            suelta.countDown()
        }
    }

    @Test fun `D6 abierta desde el aviso de arriba, al volver a montarse la hoja no regresa el boton`() =
        pantalla(operacion = conDosTarjetas.copy(hasOtherPayments = false, amount = 800.0, remainingRefundable = 800.0, remainingRefundableSale = 800.0)) {
            escoger()
            onNodeWithText("Abrir en la terminal").performClick()
            esperar("Abierta en la terminal. Falta que la confirmen ahí")
            montaje.intValue++
            waitForIdle()
            assertTrue(hay("Abierta en la terminal. Falta que la confirmen ahí"))
            assertTrue(onAllNodesWithText("Abrir en la terminal").fetchSemanticsNodes().isEmpty(), "regresó el botón")
            assertEquals(1, aLaTerminal.size)
        }

    @Test fun `P1 si la respuesta se pierde, la hoja se cierra y queda guardado justo lo que salio`() {
        respuestas += null
        pantalla {
            escoger()
            esperar("Reembolsar $800.00")
            onNodeWithText("Reembolsar $800.00").performClick()
            hasta("se cierra") { sinConfirmar != null && !hay("Emitir reembolso") }
            assertEquals(enviados.single(), sinConfirmar!!.body)
            assertEquals("[]", campo(enviados.single(), "devolucionesDelFolioVistas"), "si alguien lo rehace por otro lado, confirmar éste ya no hace otro")
            assertEquals(80000, sinConfirmar!!.importeCents)
            // La siguiente vez que se abra empieza de cero: lo de antes ya no se puede volver a mandar desde aquí.
            abierta.value = true
            esperar("Emitir reembolso")
            assertFalse(hay("Reembolsar $800.00"))
            assertEquals(0, terminado)
        }
    }

    /** Lo que se ve si la tableta gira con el reembolso en camino: sigue esperando ése, y nadie puede mandar otro. */
    private fun girandoAMediaEspera(contesta: Pair<Int, String>?, despues: ComposeUiTest.() -> Unit) {
        val suelta = CountDownLatch(1).also { esperaAlReembolsar = it }
        if (contesta != null) respuestas += contesta
        pantalla {
            escoger()
            esperar("Reembolsar $800.00")
            onNodeWithText("Reembolsar $800.00").performClick()
            hasta("sale") { enviados.size == 1 }
            montaje.intValue++
            esperar("Reembolsando $800.00…")
            loElegidoSeQueda()
            onAllNodesWithText("Chamarra")[1].assertIsNotEnabled()
            assertTrue(onAllNodes(hasText("Reembolsar $800.00") and isEnabled()).fetchSemanticsNodes().isEmpty(), "se pudo mandar otro")
            suelta.countDown()
            despues()
        }
    }

    @Test fun `P1 si gira a media espera sigue esperando ese reembolso y no sale otro`() = girandoAMediaEspera(contesta = null) {
        hasta("termina") { terminado == 1 && !hay("Emitir reembolso") }
        assertEquals(1, enviados.size)
    }

    @Test fun `si gira a media espera y el SERVIDOR dice que no, tambien se entera`() =
        girandoAMediaEspera(contesta = 400 to """{"success":false,"message":"Ese producto ya se devolvió"}""") {
            esperar("Ese producto ya se devolvió")
            assertTrue(hay("El reembolso no se hizo"))
            hasta("se relee la venta") { rechazos == 1 }
            assertEquals(1, enviados.size)
        }

    /** Como Square: la cajera que se iba a otra venta a medio reembolso no se enteraba de que no se hizo. */
    @Test fun `P1 mientras va en camino no se puede salir, el PIN del gerente sale encima, y al contestar se quita sola`() {
        val suelta = CountDownLatch(1).also { esperaAlReembolsar = it }
        respuestas += 400 to """{"success":false,"message":"Ese producto ya se devolvió"}"""
        val gerente = CoroutineScope(Dispatchers.Default)
        pantalla {
            escoger()
            esperar("Reembolsar $800.00")
            onNodeWithText("Reembolsar $800.00").performClick()
            esperar("Reembolsando $800.00…")
            assertTrue(PantallaDelPos.guardandoAlta.value, "ni las pestañas ni la persona cambian")
            repeat(onAllNodesWithContentDescription("Cerrar").fetchSemanticsNodes().size) { onAllNodesWithContentDescription("Cerrar")[it].performClick() }
            onNodeWithText("Cancelar").performClick()
            onNodeWithText("Reembolsando $800.00…").performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            assertEquals(0, cerradas)
            assertTrue(hay("Reembolsando $800.00…"))

            gerente.launch { delGerente.preauthorize("payments:refund") }
            esperar("Se necesita autorización")
            onAllNodes(hasContentDescription("Cerrar") and isEnabled()).onLast().performClick()
            hasta("el PIN se puede tocar") { !hay("Se necesita autorización") }
            assertTrue(hay("Reembolsando $800.00…"))

            // Al achicar la ventana la hoja se vuelve a abrir: lo que va en camino la sigue tapando.
            montaje.intValue++
            waitForIdle()
            esperar("Reembolsando $800.00…")
            assertTrue(PantallaDelPos.guardandoAlta.value)
            onNodeWithText("Cancelar").performClick()
            waitForIdle()
            assertEquals(0, cerradas)

            suelta.countDown()
            esperar("Ese producto ya se devolvió")
            assertFalse(hay("Reembolsando"))
            entendido()
            assertFalse(PantallaDelPos.guardandoAlta.value)
            onNodeWithText("Cancelar").performClick()
            waitForIdle()
            assertEquals(1, cerradas, "ya con la respuesta sí se puede cerrar")
        }
        gerente.cancel()
    }

    @Test fun `un no por permiso suelta la hoja - la cajera puede escoger otra cosa`() {
        respuestas += 403 to """{"success":false,"message":"No tienes permiso"}"""
        pantalla {
            escoger()
            esperar("Reembolsar $800.00")
            onNodeWithText("Reembolsar $800.00").performClick()
            esperar("permiso")
            entendido()
            onNodeWithText("Reembolsos por importe").assertIsEnabled()
            onAllNodesWithText("Chamarra")[0].assertIsEnabled()
            onNodeWithText("Reembolsar $800.00").performClick()
            hasta("termina") { terminado == 1 }
            assertEquals(1, enviados.toSet().size, "lo mismo otra vez sigue llevando la misma llave")
        }
    }

    @Test fun `abierta desde la tarjeta con propina, dice que se va con ella y no ofrece decidirla`() {
        vistaPrevia = faltaTarjeta("OPEN").let { it.first to it.second.replace("\"tipCents\":0", "\"tipCents\":5000") }
        pantalla(operacion = venta.copy(method = "CREDIT_CARD", refundOnTerminal = true, amount = 500.0, tipAmount = 50.0,
            remainingRefundable = 550.0, remainingRefundableSale = 500.0, remainingRefundableTip = 50.0)) {
            escoger()
            esperar("$550.00 se pagaron con la tarjeta •••• 4242")
            assertTrue(hay("con sus $50.00 de propina"))
            assertFalse(hay("Sin tocar la propina"), "la terminal devuelve el cobro con su propina")
            assertFalse(hay("Incluir propina"))
        }
    }

    @Test fun `P1 aunque el efectivo alcance pregunta por lo que ya salio, y con No se devuelve completo`() {
        vistaPrevia = 200 to reparto(30000, 50000).replace("\"parts\"", "\"terminalCards\":[${tarjeta("RETURNED")}],\"parts\"")
        pantalla {
            escoger()
            esperar("¿Fue por este producto?")
            onNodeWithText("Reembolsar $800.00").assertIsNotEnabled()
            onNodeWithText("No").performScrollTo().performClick()
            onNodeWithText("Reembolsar $800.00").assertIsEnabled().performClick()
            hasta("termina") { terminado == 1 }
            assertEquals(null, campo(enviados.single(), "covers"))
        }
    }

    @Test fun `P1 dijo que si fue por esto y el SERVIDOR no contesta cuanto falta, no se confirma el importe completo`() {
        vistaPrevia = 200 to reparto(80000, 0).replace("\"parts\"", "\"terminalCards\":[${tarjeta("RETURNED")}],\"parts\"")
        pantalla(operacion = venta.copy(amount = 800.0, remainingRefundable = 800.0, remainingRefundableSale = 800.0)) {
            escoger()
            esperar("¿Fue por este producto?")
            vistaPrevia = 503 to "{}"
            onNodeWithText("Sí").performScrollTo().performClick()
            esperar("No se pudo calcular de qué cobro sale")
            onNodeWithText("Reembolsar $800.00").assertIsNotEnabled()
            assertTrue(hay("¿Fue por este producto?"), "se puede cambiar la respuesta")
        }
    }

    @Test fun `lo que la terminal devolvio y no cabe solo se avisa, sin frenar`() {
        vistaPrevia = 200 to reparto(30000, 50000).replace("\"parts\"", "\"terminalCards\":[${tarjeta("RETURNED", cabe = false)}],\"parts\"")
        pantalla {
            escoger()
            esperar("Si fue por este producto, ese dinero ya quedó registrado: no lo reembolses otra vez.")
            assertFalse(hay("¿Fue por este producto?"))
            onNodeWithText("Reembolsar $800.00").assertIsEnabled()
        }
    }

    @Test fun `si la terminal ya devolvio toda la venta lo dice y no hay nada que confirmar`() {
        vistaPrevia = 200 to """{"success":true,"data":{"totalCents":80000,"parts":null,"reason":"ALL_RETURNED","terminalCards":[],"tipAvailableCents":0,"tipDefault":false}}"""
        pantalla {
            escoger()
            esperar("Ya se reembolsó toda la venta")
            onNodeWithText("Reembolsar $800.00").assertIsNotEnabled()
        }
    }

    @Test fun `en un celular se alcanza la pregunta de la terminal`() {
        vistaPrevia = faltaTarjeta("RETURNED")
        pantalla(360, 780) {
            escoger()
            esperar("¿Fue por este producto?")
            assertTrue(onNodeWithText("No").performScrollTo().fetchSemanticsNode().boundsInRoot.right <= 360f)
        }
    }

    @Test fun `lo que cabe en el cobro se devuelve como siempre aunque la vista previa no conteste`() {
        vistaPrevia = 503 to "{}"
        pantalla(operacion = venta.copy(items = venta.items.map { it.copy(unitPrice = 200.0, amount = 200.0) })) {
            escoger()
            hasta("se rinde y deja reembolsar") { !hay("Calculando") }
            onNodeWithText("Reembolsar $200.00").assertIsEnabled().performClick()
            hasta("termina") { terminado == 1 }
            assertEquals(null, campo(enviados.single(), "parts"))
        }
    }

    @Test fun `sin respuesta vuelve a preguntar solo, sin que nadie toque nada`() {
        vistaPrevia = 503 to "{}"
        pantalla {
            escoger()
            esperar("Se intenta otra vez solo")
            onNodeWithText("Reembolsar $800.00").assertIsNotEnabled()
            vistaPrevia = 200 to reparto(30000, 50000)
            esperar("Sale de 2 cobros de esta cuenta")
            onNodeWithText("Reembolsar $800.00").assertIsEnabled()
        }
    }

    @Test fun `con un SERVIDOR anterior no pregunta nada y sigue el aviso de siempre`() =
        pantalla(operacion = venta.copy(hasOtherPayments = null)) {
            escoger()
            esperar("de este cobro quedan $300.00")
            assertTrue(preguntas.isEmpty())
        }

    @Test fun `en un celular se leen las partes y se alcanza el boton`() = pantalla(360, 780) {
        escoger()
        esperar("Sale de 2 cobros de esta cuenta")
        onNodeWithText("Tú le haces la transferencia.").performScrollTo()
        assertTrue(onNodeWithText("$500.00").fetchSemanticsNode().boundsInRoot.right <= 360f)
        onNodeWithText("Reembolsar $800.00").performScrollTo().assertIsEnabled()
    }

    // hz:15ec4b14:D7: se escribía $50 y la terminal abría con todo el cobro.
    private val conTarjeta = venta.copy(method = "CREDIT_CARD", refundOnTerminal = true, canChooseRefundMethod = false, hasOtherPayments = false,
        amount = 100.0, tipAmount = 10.0, remainingRefundable = 110.0, remainingRefundableSale = 100.0, remainingRefundableTip = 10.0,
        items = listOf("Taza" to 40.0, "Plato" to 60.0).map { (nombre, precio) ->
            TransactionItem(id = nombre, productName = nombre, unitPrice = precio, amount = precio, remainingQty = 1) })

    private fun ComposeUiTest.escribir(importe: String) {
        onNodeWithText("Reembolsos por importe").performClick()
        waitForIdle()
        onNode(hasSetTextAction()).performTextInput(importe)
        waitForIdle()
    }

    @Test fun `P1 D7 la terminal abre con lo que se escribio y la hoja lo dice antes y despues`() = pantalla(alto = 900, operacion = conTarjeta) {
        alAbrir = 200 to """{"success":true,"status":"opened","openedAmountCents":5000}"""
        escribir("50")
        assertTrue(hay("Ábrelo desde aquí con $50.00"))
        onNodeWithText("Incluir propina", substring = true).performClick()
        waitForIdle()
        onNodeWithText("Abrir en la terminal").performClick()
        esperar("Abierta en la terminal con $50.00.")
        assertEquals("5000" to "0", campo(aLaTerminal.single(), "amountCents") to campo(aLaTerminal.single(), "tipRefundCents"))
        montaje.intValue++ // girar la tableta no lo olvida
        waitForIdle()
        assertTrue(hay("Abierta en la terminal con $50.00."))
    }

    @Test fun `P1 D7 por productos viaja lo marcado, sin tocar la propina`() = pantalla(alto = 900, operacion = conTarjeta) {
        alAbrir = 200 to """{"success":true,"status":"opened","openedAmountCents":4000}"""
        onNodeWithText("Taza").performClick()
        waitForIdle()
        onNodeWithText("Abrir en la terminal").performClick()
        esperar("Abierta en la terminal con $40.00.")
        assertEquals("4000" to "0", campo(aLaTerminal.single(), "amountCents") to campo(aLaTerminal.single(), "tipRefundCents"))
    }

    @Test fun `P1 D7 una terminal vieja abre con el total y la hoja dice que escribir alla`() = pantalla(alto = 900, operacion = conTarjeta) {
        alAbrir = 200 to """{"success":true,"status":"opened"}"""
        escribir("50")
        onNodeWithText("Abrir en la terminal").performClick()
        esperar("Ojo: la terminal no confirmó el importe. Si ahí ves este cobro, antes de confirmar enciende «Reembolso parcial» y escribe $50.00.")
    }

    /** Codex r1 #5: girar la tableta, o perder la respuesta, dejaba a la CAJERA sin saber que allá pudo abrirse con el total. */
    @Test fun `P1 D7 sin respuesta, al girar y tras un no, sigue diciendo con que importe se puede confirmar`() = pantalla(alto = 900, operacion = conTarjeta) {
        val cuidado = "Si ahí está abierto, confírmalo sólo si dice $50.00 y «Es el importe que se eligió en la caja. Incluye la propina.»"
        val suelta = CountDownLatch(1).also { esperaAlAbrir = it }
        alAbrir = 504 to """{"success":false,"status":"timeout","errorMessage":"La terminal no respondió."}"""
        escribir("50")
        onNodeWithText("Abrir en la terminal").performClick()
        hasta("sale a la terminal") { aLaTerminal.size == 1 }
        assertFalse(hay(cuidado), "mientras se espera dice «Abriendo…»")
        montaje.intValue++ // gira a media espera
        esperar(cuidado)
        suelta.countDown()
        alAbrir = 409 to """{"success":false,"message":"La terminal está ocupada con un cobro."}"""
        onNodeWithText("Abrir en la terminal").performClick()
        esperar("La terminal está ocupada con un cobro.")
        assertTrue(hay(cuidado))
        // Codex r2 #4: con dos terminales, cerrar la pregunta sin elegir borraba el cuidado.
        terminales = listOf("t1" to "Caja", "t2" to "Barra")
        onNodeWithText("Abrir en la terminal").performClick()
        esperar("¿En cuál terminal?")
        onAllNodesWithContentDescription("Cerrar").onLast().performClick()
        hasta("se cierra la pregunta") { !hay("¿En cuál terminal?") }
        assertTrue(hay(cuidado))
        assertEquals(2, aLaTerminal.size)
    }

    /** Codex r3 #4: con la propina ya devuelta, la terminal decía «Incluye la propina» y la caja pedía comparar eso. */
    @Test fun `P1 D7 si la propina ya se devolvio, la hoja y la terminal dicen que no va`() = pantalla(
        alto = 900, operacion = conTarjeta.copy(remainingRefundable = 60.0, remainingRefundableSale = 60.0, remainingRefundableTip = 0.0),
    ) {
        alAbrir = 504 to """{"success":false,"status":"timeout","errorMessage":"La terminal no respondió."}"""
        escribir("30")
        // Codex r4 #3: la casilla seguía marcada y junto al botón decía «Incluye la propina».
        assertFalse(hay("Incluir propina") || hay("Incluye la propina"))
        onNodeWithText("Abrir en la terminal").performClick()
        esperar("Si ahí está abierto, confírmalo sólo si dice $30.00 y «Es el importe que se eligió en la caja. La propina no se reembolsa.»")
        assertEquals("3000" to "0", campo(aLaTerminal.single(), "amountCents") to campo(aLaTerminal.single(), "tipRefundCents"))
    }

    /** Codex r1 #7: la tolerancia de 2 centavos del reparto de unidades se llevaba la propina que la CAJERA dejó. */
    @Test fun `P1 D7 todos los productos sin la propina no abren con todo, por chica que sea la propina`() = pantalla(
        alto = 900,
        operacion = conTarjeta.copy(tipAmount = 0.02, remainingRefundable = 100.02, remainingRefundableTip = 0.02),
    ) {
        alAbrir = 200 to """{"success":true,"status":"opened","openedAmountCents":10000}"""
        onNodeWithText("Taza").performClick()
        onNodeWithText("Plato").performClick()
        waitForIdle()
        onNodeWithText("Incluir propina", substring = true).performScrollTo().performClick() // con toda la venta llega marcada
        waitForIdle()
        onNodeWithText("Abrir en la terminal").performScrollTo().performClick()
        esperar("Abierta en la terminal con $100.00.")
        assertEquals("10000" to "0", campo(aLaTerminal.single(), "amountCents") to campo(aLaTerminal.single(), "tipRefundCents"))
    }

    @Test fun `P1 D7 una terminal vieja no sabe devolver un producto con su propina y la hoja lo dice`() = pantalla(alto = 900, operacion = conTarjeta) {
        alAbrir = 200 to """{"success":true,"status":"opened"}"""
        onNodeWithText("Taza").performClick()
        waitForIdle()
        onNodeWithText("Incluir propina", substring = true).performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Abrir en la terminal").performScrollTo().performClick()
        esperar("No confirmes nada ahí: actualiza la app de la terminal")
        assertEquals("5000" to "1000", campo(aLaTerminal.single(), "amountCents") to campo(aLaTerminal.single(), "tipRefundCents"))
    }

    @Test fun `P1 D7 ya abierta en la terminal, la propina por productos no se cambia`() = pantalla(alto = 900, operacion = conTarjeta) {
        alAbrir = 200 to """{"success":true,"status":"opened","openedAmountCents":4000}"""
        onNodeWithText("Taza").performClick()
        waitForIdle()
        onNodeWithText("Abrir en la terminal").performClick()
        esperar("Abierta en la terminal con $40.00.")
        onNodeWithText("Incluir propina", substring = true).performScrollTo().performClick()
        waitForIdle()
        assertTrue(hay("Sin tocar la propina"), "la terminal ya abrió con $40.00")
    }

    @Test fun `P1 D7 un producto que ya no cabe, o una cortesia sola, no abre la terminal con otra cosa`() = pantalla(
        alto = 900,
        operacion = conTarjeta.copy(remainingRefundable = 50.0, remainingRefundableSale = 40.0,
            items = conTarjeta.items + TransactionItem(id = "Galleta", productName = "Galleta", unitPrice = 0.0, amount = 0.0, remainingQty = 1)),
    ) {
        onNodeWithText("Plato").performClick()
        waitForIdle()
        onNodeWithText("Abrir en la terminal").assertIsNotEnabled()
        assertTrue(hay("Lo elegido suma $60.00 y de este cobro quedan $40.00"))
        onNodeWithText("Plato").performClick()
        onNodeWithText("Galleta").performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Abrir en la terminal").performScrollTo().assertIsNotEnabled()
        assertTrue(hay("Lo que elegiste suma $0.00"))
        assertTrue(aLaTerminal.isEmpty())
    }

    @Test fun `P1 D7 lo que no cabe no se abre, y la que solo reembolsa completo lo dice y no queda abierta`() = pantalla(alto = 900, operacion = conTarjeta) {
        val soloCompleto = "Esta terminal sólo reembolsa el cobro completo. Devuelve ese importe de otra forma."
        alAbrir = 422 to """{"success":false,"code":"TERMINAL_FULL_REFUND_ONLY","message":"$soloCompleto"}"""
        escribir("500")
        onNodeWithText("Abrir en la terminal").assertIsNotEnabled()
        onNode(hasSetTextAction()).performTextReplacement("50")
        waitForIdle()
        onNodeWithText("Abrir en la terminal").performClick()
        esperar(soloCompleto)
        onNodeWithText("Abrir en la terminal").assertIsEnabled()
    }

    @Test fun `D7 sin escribir nada, o con todo lo que queda, abre completo como siempre`() = pantalla(alto = 900, operacion = conTarjeta) {
        escribir("110")
        onNodeWithText("Abrir en la terminal").performClick()
        esperar("Abierta en la terminal. Falta que la confirmen ahí")
        assertNull(campo(aLaTerminal.single(), "amountCents"))
    }
}
