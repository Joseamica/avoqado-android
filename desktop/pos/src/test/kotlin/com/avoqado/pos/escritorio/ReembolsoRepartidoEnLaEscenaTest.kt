package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.escritorio.Bitacora
import com.avoqado.escritorio.Escritorio
import com.avoqado.escritorio.configuracionDeAndroid
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.transactions.data.RefundRepository
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.transactions.data.model.TransactionItem
import com.avoqado.pos.transactions.presentation.BorradorDelReembolso
import com.avoqado.pos.transactions.presentation.ConexionDeDevolucionViewModel
import com.avoqado.pos.transactions.presentation.IssueRefundSheet
import com.avoqado.pos.transactions.presentation.SaldoAFavorDelReembolsoViewModel
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import okhttp3.OkHttpClient

/**
 * hz:801a9cf9:D2: un producto de $800 pagado $300 en efectivo y $500 por transferencia, en la hoja de verdad y contra un SERVIDOR de
 * mentira: qué ve la cajera, qué se manda, y qué pasa si la respuesta se pierde o la cuenta cambió.
 */
@OptIn(ExperimentalTestApi::class)
class ReembolsoRepartidoEnLaEscenaTest {
    private val enviados = CopyOnWriteArrayList<String>()
    private val preguntas = CopyOnWriteArrayList<String>()

    /** Estado y cuerpo; `null` = el SERVIDOR lo recibió y la respuesta se perdió. */
    @Volatile private var vistaPrevia: Pair<Int, String> = 200 to reparto(30000, 50000)
    private val respuestas = CopyOnWriteArrayList<Pair<Int, String>?>()
    private val hecho = 201 to """{"success":true,"data":{"refundId":"r","amount":800.0,"remainingRefundable":0.0,"status":"COMPLETED"}}"""

    private val servidor: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { x ->
            x.use {
                val cuerpo = it.requestBody.readBytes().decodeToString()
                val contesta = if (it.requestURI.path.endsWith("/preview")) vistaPrevia.also { preguntas += cuerpo } else {
                    enviados += cuerpo
                    if (respuestas.isEmpty()) hecho else respuestas.removeAt(0)
                }
                if (contesta != null) {
                    val bytes = contesta.second.toByteArray()
                    it.sendResponseHeaders(contesta.first, bytes.size.toLong())
                    it.responseBody.write(bytes)
                }
            }
        }
        start()
    }

    private fun reparto(efectivo: Int, transferencia: Int, propina: Int = 0) = """{"success":true,"data":{"totalCents":${efectivo + transferencia + propina},
        "tipAvailableCents":$propina,"tipDefault":${propina > 0},"parts":[
        {"paymentId":"venta","saleCents":$efectivo,"tipCents":$propina,"method":"CASH","label":null,"refundToGiftCardBalance":false},
        {"paymentId":"otro","saleCents":$transferencia,"tipCents":0,"method":"BANK_TRANSFER","label":null,"refundToGiftCardBalance":false}]}}"""

    private val venta = Transaction(
        id = "venta", method = "CASH", amount = 300.0, remainingRefundable = 300.0, remainingRefundableSale = 300.0, remainingRefundableTip = 0.0,
        canChooseRefundMethod = true, hasOtherPayments = true, refundOnTerminal = false,
        items = listOf(TransactionItem(id = "a1", productName = "Chamarra", unitPrice = 800.0, amount = 800.0, remainingQty = 1, trackInventory = true)),
    )

    @BeforeTest fun inyectorPropio() {
        val carpeta = Files.createTempDirectory("reembolso-repartido")
        Bitacora.iniciar(carpeta)
        val actividad = ActividadDeEscritorio(carpeta)
        Escritorio.instalar(actividad, Inyector.crear(actividad))
    }

    @AfterTest fun soltar() = servidor.stop(0)

    private val montaje = mutableIntStateOf(0)
    private var terminado = 0
    private var aviso: String? = null
    private var rechazos = 0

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
            setContent {
                CompositionLocalProvider(
                    LocalContext provides Escritorio.contexto,
                    LocalConfiguration provides configuracionDeAndroid(ancho.dp, alto.dp, 1f),
                    LocalView provides View(Escritorio.contexto),
                    LocalEsEscritorio provides true,
                    LocalDensity provides Density(1f, 1f),
                ) {
                    AvoqadoTheme(darkTheme = false) { key(montaje.intValue) {
                        IssueRefundSheet(
                            transaction = operacion, maxRefundable = operacion.remainingRefundable, refundRepository = repositorio,
                            terminalPaymentService = inyector.getInstance(TerminalPaymentService::class.java),
                            puedeDevolverEnEfectivo = true, codigoDeEncargadoActivo = false, onDismiss = {}, onRefunded = { terminado++; aviso = it }, alRechazar = { rechazos++ },
                            conexion = conexion, saldo = saldo,
                        )
                    } }
                }
            }
            waitForIdle()
            prueba()
        }

    private fun ComposeUiTest.hay(texto: String) = onAllNodesWithText(texto, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun ComposeUiTest.esperar(texto: String) = waitUntil("aparece «$texto»", 20_000) { hay(texto) }

    private fun ComposeUiTest.escoger() {
        onNodeWithText("Chamarra").performClick()
        onNodeWithText("Selecciona un motivo").performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Productos devueltos").performClick()
        waitForIdle()
    }

    private fun campo(cuerpo: String, nombre: String) = Regex(""""$nombre":("[^"]*"|\[[^]]*]|[^,}]+)""").find(cuerpo)?.groupValues?.get(1)

    @Test fun `P1 un toque devuelve el producto entero y ensena cuanto sale de cada cobro`() = pantalla {
        assertFalse(hay("Venta máxima reembolsable"), "con otros cobros, lo de éste no es el máximo")
        escoger()
        esperar("Sale de 2 cobros de esta cuenta")
        listOf("Sale de la caja.", "Tú le haces la transferencia.", "$300.00", "$500.00").forEach { assertTrue(hay(it), "falta «$it»") }
        assertFalse(hay("Venta disponible"))
        assertFalse(hay("Reembolsar con"), "cada parte regresa por su medio")
        onNodeWithText("Reembolsar $800.00").assertIsEnabled().performClick()
        waitUntil("termina", 20_000) { terminado == 1 }
        assertEquals("""[{"paymentId":"venta","saleCents":30000,"tipCents":0},{"paymentId":"otro","saleCents":50000,"tipCents":0}]""", campo(enviados.single(), "parts"))
        assertEquals("""[{"orderItemId":"a1","quantity":1}]""", campo(enviados.single(), "items"))
        assertEquals(null, campo(enviados.single(), "tipRefundCents"))
        assertEquals(null, aviso)
    }

    @Test fun `P1 si la respuesta se pierde, el segundo toque lleva la misma llave y las mismas partes, aun tras girar`() {
        respuestas += null
        pantalla {
            escoger()
            esperar("Reembolsar $800.00")
            onNodeWithText("Reembolsar $800.00").performClick()
            esperar("Antes de repetirlo, revisa en Ventas")
            // El SERVIDOR ya lo hizo: si la hoja preguntara otra vez, le dirían que no queda nada y se perdería el reenvío.
            vistaPrevia = 400 to """{"success":false,"message":"Ese producto ya se devolvió"}"""
            montaje.intValue++
            waitForIdle()
            onNodeWithText("Reembolsar $800.00").assertIsEnabled().performClick()
            waitUntil("termina", 20_000) { terminado == 1 }
            assertEquals(2, enviados.size)
            assertEquals(enviados[0], enviados[1], "mismo cuerpo: misma llave y mismas partes")
        }
    }

    @Test fun `P1 si la cuenta cambio no se manda lo viejo - lo dice, vuelve a preguntar y la llave es otra`() {
        respuestas += 409 to """{"success":false,"code":"REFUND_SPLIT_CHANGED","message":"Lo que queda por devolver cambió. Revisa las cantidades y confirma otra vez."}"""
        pantalla {
            escoger()
            esperar("Reembolsar $800.00")
            vistaPrevia = 200 to reparto(10000, 70000)
            onNodeWithText("Reembolsar $800.00").performClick()
            esperar("Lo que queda por devolver cambió")
            esperar("$700.00")
            onNodeWithText("Reembolsar $800.00").assertIsEnabled().performClick()
            waitUntil("termina", 20_000) { terminado == 1 }
            assertEquals(1, rechazos, "la venta se relee: otra caja pudo devolver este cobro")
            assertTrue(campo(enviados[0], "idempotencyKey") != campo(enviados[1], "idempotencyKey"))
            assertTrue(campo(enviados[1], "parts")!!.contains("70000"))
        }
    }

    @Test fun `si todo sale de otro cobro lo ensena antes y el detalle se entera despues`() {
        vistaPrevia = 200 to """{"success":true,"data":{"totalCents":80000,"tipAvailableCents":0,"tipDefault":false,"parts":[
            {"paymentId":"otro","saleCents":80000,"tipCents":0,"method":"BANK_TRANSFER","label":null,"refundToGiftCardBalance":false}]}}"""
        pantalla {
            escoger()
            esperar("Sale de otro cobro de esta cuenta")
            onNodeWithText("Reembolsar $800.00").performClick()
            waitUntil("termina", 20_000) { terminado == 1 }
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
            waitUntil("termina", 20_000) { terminado == 1 }
            assertFalse(campo(enviados.single(), "parts")!!.contains("2000,") || enviados.single().contains(""""tipCents":2000"""))
        }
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

    @Test fun `lo que cabe en el cobro se devuelve como siempre aunque la vista previa no conteste`() {
        vistaPrevia = 503 to "{}"
        pantalla(operacion = venta.copy(items = venta.items.map { it.copy(unitPrice = 200.0, amount = 200.0) })) {
            escoger()
            waitUntil("se rinde y deja reembolsar", 20_000) { !hay("Calculando") }
            onNodeWithText("Reembolsar $200.00").assertIsEnabled().performClick()
            waitUntil("termina", 20_000) { terminado == 1 }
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
}
