package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.AvisoDelClienteRow
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.pos.presentation.checkout.AnticipoSinUsar
import com.avoqado.pos.pos.presentation.checkout.CuentaConAnticipo
import com.avoqado.pos.pos.presentation.checkout.IPhoneCartSheet
import com.avoqado.pos.pos.presentation.checkout.textoDeLaCuenta
import com.avoqado.pos.pos.presentation.checkout.textoDelAnticipo
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * hz:0e9fdf20:D1 en WINDOWS, con la app entera: la caja elige al cliente, le avisa de su anticipo, y «Abrir su cita» abre la ficha con
 * «¿Qué pasó en la caja?». El backend de las pruebas es un puerto cerrado: aquí un servidor local contesta por él, como proxy.
 */
@OptIn(ExperimentalTestApi::class)
class AbrirSuCitaEnLaEscenaTest {
    private val banco = BancoDeEscritorio("Avoqado POS abrir su cita")
    /** Lo que contesta por ruta. Va antes que [servidor], que la lee; la prueba cambia una a media escena. */
    private val respuestas = ConcurrentHashMap(
        mapOf(
            "/mobile/venues/venue-a/customers" to
                """{"data":[{"id":"c1","firstName":"Ana","lastName":"López","phone":"5512345678"}],"meta":{"totalCount":1}}""",
            "/customers/c1/unused-deposits" to
                """{"deposits":[{"reservationId":"r1","guestName":"Ana López","startsAt":"2026-04-29T16:00:00.000Z","amount":"300"}]}""",
            SU_CITA to
                """{"id":"r1","venueId":"venue-a","confirmationCode":"RES-ANA","cancelSecret":"s","status":"CONFIRMED","channel":"DASHBOARD",
                "startsAt":"2026-04-29T16:00:00.000Z","endsAt":"2026-04-29T17:00:00.000Z","duration":60,"guestName":"Ana López",
                "createdAt":"2026-04-28T10:00:00.000Z","updatedAt":"2026-04-28T10:05:00.000Z","depositAmount":"300","depositStatus":"PAID",
                "depositRequestedAt":"2026-04-28T09:00:00.000Z",
                "depositQuestion":{"amount":"300","since":"2026-04-28T10:00:00.000Z","orderWithoutDeposit":null}}""",
        ),
    )
    /** Método, ruta y cuerpo de lo que llegó. */
    private val peticiones = ConcurrentLinkedQueue<Triple<String, String, String>>()
    private val servidor: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { intercambio ->
            intercambio.use {
                peticiones += Triple(it.requestMethod, it.requestURI.path, it.requestBody.readBytes().decodeToString())
                val contesta = respuestas.entries.firstOrNull { (ruta) -> it.requestURI.path.endsWith(ruta) }?.value
                val cuerpo = (contesta ?: "{}").toByteArray()
                it.responseHeaders.add("Content-Type", "application/json")
                it.responseHeaders.add("Connection", "close")   // ninguna conexión a este servidor le queda guardada a la prueba que sigue
                it.sendResponseHeaders(if (contesta == null) 404 else 200, cuerpo.size.toLong())
                it.responseBody.write(cuerpo)
            }
        }
        start()
    }

    @BeforeTest fun preparar() {
        // Con propiedades y no con `ProxySelector.setDefault`: `ConexionesCompartidas.base` vive toda la JVM, y si otra prueba ya lo creó se queda con
        // el selector de entonces. El de Java lee éstas en cada petición. Sin «nonProxyHosts» vacío se salta 127.0.0.1.
        System.setProperty("http.proxyHost", servidor.address.hostString)
        System.setProperty("http.proxyPort", servidor.address.port.toString())
        System.setProperty("http.nonProxyHosts", "")
        banco.preparar()
        val almacen = Escritorio.inyector.getInstance(SecureStorage::class.java)
        assertTrue(
            almacen.saveLogin("caja", "caja@prueba.mx", "Caja", "Uno", "venue-a", "Local", "local", "OWNER", "a", "r", venuePermissions = listOf("*:*")),
        )
    }

    @AfterTest fun soltar() {
        banco.soltar()
        listOf("http.proxyHost", "http.proxyPort", "http.nonProxyHosts").forEach(System::clearProperty)
        servidor.stop(0)
    }

    private fun ComposeUiTest.hay(texto: String) =
        runOnUiThread { onAllNodesWithText(texto, substring = true).fetchSemanticsNodes().isNotEmpty() }

    /**
     * El reloj se empuja a mano: con la app entera siempre hay algo dibujándose, y en automático Compose no llega al reposo. Y todo va en el
     * hilo de Swing, como en la caja: la navegación no se deja mover desde otro. Se suelta entre pasos: por ahí entra lo que contesta la red.
     */
    private fun ComposeUiTest.esperar(texto: String, quede: Boolean = true) {
        val hasta = System.nanoTime() + 30_000_000_000
        while (hay(texto) != quede) {
            check(System.nanoTime() < hasta) {
                val sale = runOnUiThread {
                    onAllNodesWithText("", substring = true).fetchSemanticsNodes().map { it.config[SemanticsProperties.Text].joinToString(" ") }
                }
                "${if (quede) "no apareció" else "no se fue"} «$texto»; sale: $sale"
            }
            runOnUiThread { mainClock.advanceTimeBy(100) }
            Thread.sleep(50)
        }
        runOnUiThread { mainClock.advanceTimeBy(800) }   // que termine la transición: a la mitad, el toque cae en la pantalla de antes
    }

    /** El primero: un número también puede salir en un contador, y la pestaña va antes que lo suyo. */
    private fun ComposeUiTest.toca(cual: SemanticsMatcher, como: TouchInjectionScope.() -> Unit = { click() }) = runOnUiThread {
        onAllNodes(cual and hasClickAction()).onFirst().performTouchInput(como)
        mainClock.advanceTimeBy(800)
    }
    private fun ComposeUiTest.toca(texto: String) = toca(hasText(texto))

    /** Una venta de $5.00 con Ana elegida, y el aviso de su anticipo a la vista. */
    private fun ComposeUiTest.venderleAAna() {
        setContent { AppEscritorio() }
        mainClock.advanceTimeBy(1_600)   // el splash tapa los clics
        mainClock.autoAdvance = false

        esperar("Teclado")
        toca("Teclado")
        esperar("+ Nota")
        listOf("5", "0", "0", "+").forEach { toca(it) }
        esperar("Cobrar \$5.00")
        toca("Agregar cliente")
        esperar("Ana López")
        toca("Ana López")
        esperar("Abrir su cita")
        assertTrue(hay("Ana López trae \$300.00 de anticipo de su cita de hoy"))
    }

    /** Lo que contesta el SERVIDOR en cuanto se marca su llegada, y lo que la caja dice con eso. */
    private val yaLlego = """{"deposits":[],"accounts":[{"reservationId":"r1","orderId":"o1",
        "orderNumber":"RES-77","isTableOrder":false,"guestName":"Ana López","startsAt":"2026-04-29T16:00:00.000Z","productIds":["corte"],"remaining":"500"}]}"""
    private val suCuenta = "La cuenta de la cita de Ana López de hoy a las 10:00 a. m. ya está abierta, con su anticipo descontado: faltan \$500.00. " +
        "Cóbrala en Más › Cuentas (RES-77). Si su servicio está en esta venta, quítalo."

    /** Ronda 4, visto en la tablet: CAJERA pide que marquen la llegada y vuelve a elegir a la misma persona; el aviso seguía diciendo lo de antes. */
    @Test fun `P1 elegir otra vez al mismo cliente vuelve a preguntar`() = runDesktopComposeUiTest(1366, 768) {
        venderleAAna()
        respuestas["/customers/c1/unused-deposits"] = yaLlego
        toca("Ana López")
        esperar("Cambiar cliente")
        toca("Cambiar cliente")
        esperar("5512345678")   // sólo sale en la lista: el nombre también está en el carrito, debajo
        toca("5512345678")
        esperar(suCuenta)
        assertTrue(!hay("Abrir su cita"))
    }

    @Test fun `Abrir su cita abre la ficha con la pregunta, y un doble toque la abre una sola vez`() = runDesktopComposeUiTest(1366, 768) {
        venderleAAna()

        toca(hasText("Abrir su cita")) { doubleClick() }
        esperar("Anticipo sin usar: \$300.00 · ¿Qué pasó en la caja?")
        assertTrue(hay("Todavía no le cobramos"))

        // Cerrarla una vez regresa a la venta, con su cliente y su aviso: no quedó otra ficha debajo.
        toca(hasContentDescription("Cerrar"))
        esperar("Abrir su cita")
        assertTrue(!hay("¿Qué pasó en la caja?"))

        // La abre otra vez, la atiende ahí y regresa: su cuenta ya se abrió con el anticipo, y la caja dice cuánto falta y dónde se cobra.
        toca("Abrir su cita")
        esperar("Anticipo sin usar: \$300.00 · ¿Qué pasó en la caja?")
        respuestas["/customers/c1/unused-deposits"] = yaLlego
        toca(hasContentDescription("Cerrar"))
        esperar(suCuenta)
        assertTrue(!hay("Abrir su cita"))
        assertTrue(hay("Cobrar \$5.00"))

        // Otra venta con el mismo cliente vuelve a preguntar, y se entera antes de marcarle nada.
        toca("Guardar carrito")
        esperar("¡Carrito guardado!")
        esperar("¡Carrito guardado!", quede = false)   // tapa la pantalla: el siguiente toque sería para quitarlo
        assertTrue(hay("Agregar cliente"))
        assertTrue(!hay(suCuenta))
        toca("Agregar cliente")
        esperar("Ana López")
        toca("Ana López")
        esperar(suCuenta)
        assertTrue(hay("El carrito está vacío"))
    }

    /** hz:0e9fdf20:D4: la cita se cancela tarde y ya había pagado en línea. Lo que se elige con el mouse viaja en la misma petición, una vez y con la hora de esa cita. */
    @Test fun `P1 cancelar una cita ya pagada pregunta por su dinero, y lo elegido con un clic viaja con la cancelacion`() = runDesktopComposeUiTest(1366, 768) {
        val cita = respuestas.getValue(SU_CITA)
        val decision = """"depositDecision":{"amount":"300","options":[],"onCancel":"ASK","cancelOptions":["REFUND","KEEP"],"noShowOptions":["REFUND","KEEP"]}"""
        respuestas[SU_CITA] = cita.replace("\"depositQuestion\"", "$decision,\"depositQuestion\"")
        venderleAAna()
        toca("Abrir su cita")
        esperar("¿Qué pasó en la caja?")
        toca("Cancelar")
        esperar("¿Qué hacemos con sus \$300.00?")
        toca("Confirmar cancelación")   // sin contestar está apagado: no sale nada
        fun unSegundo() { Thread.sleep(1_100); mainClock.advanceTimeBy(1_100) } // en gris al salir y tras cada toque, con el reloj de la computadora
        unSegundo()
        toca("El negocio se los queda")
        unSegundo()
        respuestas[SU_CITA] = cita.substringBefore(",\n                \"depositRequestedAt\"")
            .replace("CONFIRMED", "CANCELLED").replace("PAID", "FORFEITED") + "}"
        toca("Confirmar cancelación")
        esperar("Confirmar cancelación", quede = false)
        val borradas = peticiones.filter { (metodo) -> metodo == "DELETE" }
        assertEquals(listOf("""{"deposit":"KEEP","expectedStartsAt":"2026-04-29T16:00:00.000Z"}"""), borradas.map { (_, _, cuerpo) -> cuerpo })
        assertTrue(borradas.single().second.endsWith(SU_CITA))
    }

    @Test fun `P1 lo que hay que quitar se lee sin deslizar, en el carrito de un telefono`() = runDesktopComposeUiTest(360, 640) { seLeeQueQuitar() }

    @Test fun `P1 lo que hay que quitar se lee sin deslizar, en el de una ventana de 1366x768`() = runDesktopComposeUiTest(480, 690) { seLeeQueQuitar() }

    /**
     * Los textos más largos de cada aviso, con muchos productos. Si «quítalo» queda bajo el borde de la franja, se cobra dos veces. Aquí y no en
     * `AnticipoDelClientePantallaTest`: allá la letra no mide lo que mide y nada se parte en renglones.
     */
    private fun ComposeUiTest.seLeeQueQuitar() {
        val hora = "10:00 a. m."
        val nombre = "Ana López Hernández"
        val sinUsar = AnticipoSinUsar("r1", nombre, startsAt = "", amount = "1250", isTableOrder = true)
        val conSaldo = CuentaConAnticipo("o1", "RES-10000077", guestName = nombre, startsAt = "", remaining = "1250")
        var aviso by mutableStateOf("")
        val contexto = Escritorio.contexto
        val venta = CartState(items = (1..30).map { CartItem(type = CartItemType.ProductItem("$it"), name = "Producto $it", unitPrice = 50000) })
        setContent {
            CompositionLocalProvider(
                LocalContext provides contexto, LocalConfiguration provides contexto.resources.configuration, LocalView provides View(contexto),
            ) {
                AvoqadoTheme {
                    IPhoneCartSheet(
                        cartState = venta, buscandoCliente = false, saldoSinConfirmar = null, onItemTap = {}, onCharge = {}, onClearCart = {},
                        onSaveCart = {}, onAddCustomAmount = {}, onTarjetaDeRegalo = null, onUsarPuntos = null, onRemoveItem = {}, deshacerVales = null,
                        onDeshacerVales = {}, onDiscountTap = {}, staffName = "Caja", onStaffTap = {}, sucursal = null, onSplitPayment = {},
                        onRemoveStampReward = {}, premioEditable = true, avisoDescuentoDelCliente = null, onQuitarDescuentoDelCliente = {},
                        onAccionDescuentoDelCliente = {}, anticiposDelCliente = { AvisoDelClienteRow(aviso, null) {} }, onCustomerRemove = {},
                        clienteQuitable = true, premioPorVer = null, conTipoSinProductos = false, onDismiss = {},
                    )
                }
            }
        }
        // En un restaurante dicen «reserva», y son más largos (hz:b0318b41:D9).
        for ((cosa, queQuitar) in listOf("cita" to "su servicio", "reserva" to "algo de esa cuenta")) {
            aviso = textoDelAnticipo(sinUsar, hora, puedeAbrir = false, conMesas = false, cosa = cosa)
            waitForIdle()
            seLee(aviso, "quítalo de esta venta")
            for (cuenta in listOf(conSaldo, conSaldo.copy(isTableOrder = true))) {
                aviso = textoDeLaCuenta(cuenta, hora, conMesas = false, cosa = cosa)
                waitForIdle()
                seLee(aviso, "Si $queQuitar está en esta venta, quítalo.")
            }
            aviso = textoDeLaCuenta(conSaldo.copy(remaining = "0"), hora, conMesas = false, cosa = cosa)
            waitForIdle()
            seLee(aviso, "Si se la reembolsaron, cobra sólo lo que le devolvieron.")
        }
    }

    private fun ComposeUiTest.seLee(texto: String, orden: String) {
        val medidas = mutableListOf<TextLayoutResult>()
        val nodo = onNodeWithText(texto, useUnmergedTree = true).fetchSemanticsNode()
        nodo.config[SemanticsActions.GetTextLayoutResult].action!!(medidas)
        val termina = medidas.single().getBoundingBox(texto.indexOf(orden) + orden.length - 1).bottom
        assertTrue(termina <= nodo.boundsInRoot.height, "«$orden» termina en $termina y se ven ${nodo.boundsInRoot.height} de ${nodo.size.height} px")
    }

    private companion object {
        const val SU_CITA = "/dashboard/venues/venue-a/reservations/r1"
    }
}
