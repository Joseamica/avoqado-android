package com.avoqado.pos.dactilar

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.escritorio.configuracionDeAndroid
import com.avoqado.pos.bloqueo.Armado
import com.avoqado.pos.bloqueo.EstadoDelCandado
import com.avoqado.pos.bloqueo.PantallaDelCandado
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.timeclock.presentation.PinPadView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Los teclados de PIN con el lector de huellas de la PC (hz:45c542ef:D1): con lector y huellas en la sucursal piden el dedo arriba
 * del teclado; sin lector se ven exactamente como hoy.
 */
@OptIn(ExperimentalTestApi::class)
class TecladoConHuellaEnLaEscenaTest {
    private val folder = Files.createTempDirectory("teclado-con-huella")
    private val context = ContextoDeEscritorio(folder)
    private val alcance = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @AfterTest fun cleanup() {
        alcance.cancel()
        folder.toFile().deleteRecursively()
    }

    private class AlmacenDeLaPrueba : AlmacenDactilar {
        val datos = ConcurrentHashMap<String, String>()
        override fun leer(llave: String): String? = datos[llave]
        override fun escribir(llave: String, valor: String?): Boolean {
            if (valor == null) datos.remove(llave) else datos[llave] = valor
            return true
        }
        override fun epoca(): Long = 0
        override fun vaciar() = Unit
    }

    /** El dedo es un número: su toma es ese byte. Espera sin plazo (la escena no gira relojes). */
    private class LectorDeLaPrueba(estado: EstadoDelLector) : LectorDeHuellas {
        override val estado = MutableStateFlow(estado)
        val dedos = Channel<Int>(Channel.UNLIMITED)
        override suspend fun capturar(timeoutMs: Long): ImagenDeHuella? = ImagenDeHuella(byteArrayOf(dedos.receive().toByte()), 1, 1)
    }

    private object ComparadorDeLaPrueba : ComparadorDeHuellas {
        override fun plantilla(img: ImagenDeHuella): ByteArray = byteArrayOf(img.pixeles[0])
        override fun contra(sonda: ByteArray): (ByteArray) -> Double = { b -> if (sonda[0] == b[0]) 90.0 else 0.0 }
    }

    /** La escena no tiene SERVIDOR: cualquier petición es «sin red». */
    private val sinRed = Proxy.newProxyInstance(ApiService::class.java.classLoader, arrayOf(ApiService::class.java)) { _, metodo, _ ->
        error("sin red en la escena: ${metodo.name}")
    } as ApiService

    private val persona = HuellaDeLaSucursal(
        "sv-1", "st-1", "Persona Uno", "CASHIER", "rev-1", ParametrosDactilares.FORMATO,
        listOf(Base64.getEncoder().encodeToString(byteArrayOf(1))),
    )

    private inner class Caja(estadoDelLector: EstadoDelLector) {
        val almacen = AlmacenDeLaPrueba()
        val lector = LectorDeLaPrueba(estadoDelLector)
        val cajita = CajitaDePines(almacen)
        val huellas = HuellasDeLaSucursal(almacen, ComparadorDeLaPrueba, cajita)
        val repo = DactilarRepository(sinRed, almacen) { "v1" }
        val sinc = SincronizadorDeHuellas(repo, huellas, almacen, lector, reloj = { 0L }, alcance = alcance)
        val escucha = EscuchaDelDedo(lector, ComparadorDeLaPrueba, huellas, sinc, reloj = { 0L }, alcance = alcance, trabajo = Dispatchers.Default)
        val dedoAPin = DedoAPin(cajita, sinc, huellas)

        init {   // activada, con la lista de la sucursal guardada: como al abrir sin red
            almacen.escribir(LlavesDactilares.caja("v1"), "secreto-1")
            repo.revisarCaja("v1")
            check(huellas.reemplazar("v1", 1, listOf(persona), 1, almacen.epoca()))
        }
    }

    @Composable
    private fun Escena(contenido: @Composable () -> Unit) {
        CompositionLocalProvider(
            LocalContext provides context, LocalConfiguration provides configuracionDeAndroid(1280.dp, 800.dp, 1f),
            LocalView provides View(context),
        ) {
            AvoqadoTheme(darkTheme = false) { contenido() }
        }
    }

    private val ponTuDedo = "Pon tu dedo o escribe tu PIN"

    @Test fun `con huellas dice «Pon tu dedo o escribe tu PIN»`() = runComposeUiTest {
        val caja = Caja(EstadoDelLector.Listo)
        val pin = mutableStateOf("")
        setContent {
            Escena {
                TecladoConHuella(
                    escucha = caja.escucha, dedoAPin = caja.dedoAPin, venueId = "v1", alDedo = {}, aviso = null,
                    pin = pin.value, onPinChange = { pin.value = it }, leerPin = { pin.value },
                )
            }
        }

        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(ponTuDedo).fetchSemanticsNodes().isNotEmpty() }
        listOf("1", "2", "3", "4").forEach { onNodeWithText(it).performClick() }
        assertEquals("1234", pin.value, "el PIN se sigue tecleando")
    }

    @Test fun `sin lector se ve el teclado de hoy`() = runComposeUiTest {
        val caja = Caja(EstadoDelLector.SinLector)
        val pinDeHoy = mutableStateOf("")
        val pin = mutableStateOf("")
        setContent {
            Escena {
                // Uno debajo del otro y sin tope de alto: los dos reciben el mismo espacio (el teclado ocupa el 70 % del ancho que le den).
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Box(Modifier.testTag("hoy")) {
                        PinPadView(pin = pinDeHoy.value, onPinChange = { pinDeHoy.value = it }, leerPin = { pinDeHoy.value }, aviso = "PIN incorrecto")
                    }
                    Box(Modifier.testTag("con huella")) {
                        TecladoConHuella(
                            escucha = caja.escucha, dedoAPin = caja.dedoAPin, venueId = "v1", alDedo = {}, aviso = "PIN incorrecto",
                            pin = pin.value, onPinChange = { pin.value = it }, leerPin = { pin.value },
                        )
                    }
                }
            }
        }
        waitForIdle()
        Thread.sleep(300)   // por si la línea del dedo fuera a llegar tarde
        waitForIdle()

        onAllNodesWithText(ponTuDedo).assertCountEquals(0)
        onAllNodesWithText("PIN incorrecto").assertCountEquals(2)
        val hoy = onNodeWithTag("hoy").getUnclippedBoundsInRoot()
        val conHuella = onNodeWithTag("con huella").getUnclippedBoundsInRoot()
        assertEquals(hoy.right - hoy.left, conHuella.right - conHuella.left, "mide lo mismo que el teclado de hoy (ancho)")
        assertEquals(hoy.bottom - hoy.top, conHuella.bottom - conHuella.top, "mide lo mismo que el teclado de hoy (alto)")
    }

    @Test fun `la primera vez con su dedo dice «Hola» y deja teclear`() = runComposeUiTest {
        val caja = Caja(EstadoDelLector.Listo)
        val pin = mutableStateOf("")
        val dedos = CopyOnWriteArrayList<DelDedo>()
        setContent {
            Escena {
                TecladoConHuella(
                    escucha = caja.escucha, dedoAPin = caja.dedoAPin, venueId = "v1", alDedo = { dedos += it }, aviso = null,
                    pin = pin.value, onPinChange = { pin.value = it }, leerPin = { pin.value },
                )
            }
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(ponTuDedo).fetchSemanticsNodes().isNotEmpty() }

        caja.lector.dedos.trySend(1)

        val hola = "Hola, Persona. Primera vez con tu huella en esta caja: escribe tu PIN"
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(hola).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf<DelDedo>(DelDedo.PrimeraVez(persona, caja.almacen.epoca())), dedos.toList())
        listOf("4", "3", "2", "1").forEach { onNodeWithText(it).performClick() }
        assertEquals("4321", pin.value)
        assertTrue(onAllNodesWithText(ponTuDedo).fetchSemanticsNodes().isEmpty(), "el «Hola» reemplaza a «Pon tu dedo»")
    }

    @Test fun `en el candado la primera vez borra el aviso del intento anterior`() = runComposeUiTest {
        // Revisión de 6c (SE VE): las hojas de «Cambiar usuario» y del gerente ya lo borraban; el candado lo dejaba bajo el «Hola».
        val caja = Caja(EstadoDelLector.Listo)
        setContent {
            Escena {
                CompositionLocalProvider(LocalEsEscritorio provides true) {
                    PantallaDelCandado(
                        estado = EstadoDelCandado(armado = Armado.ARMADO, tapada = true, nombre = "Ana López", error = "PIN incorrecto"),
                        encabezado = "Pantalla bloqueada · Local", avisoDeSesion = null, onEntrar = { _, _ -> },
                        onCerrarSesion = {}, onCerrarAviso = {}, venueId = "v1", escucha = caja.escucha, dedoAPin = caja.dedoAPin,
                    )
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(ponTuDedo).fetchSemanticsNodes().isNotEmpty() }
        onAllNodesWithText("PIN incorrecto").assertCountEquals(1)

        caja.lector.dedos.trySend(1)   // Persona Uno, sin su PIN en esta caja: su «Primera vez»

        val hola = "Hola, Persona. Primera vez con tu huella en esta caja: escribe tu PIN"
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(hola).fetchSemanticsNodes().isNotEmpty() }
        onAllNodesWithText("PIN incorrecto").assertCountEquals(0)
    }

    @Test fun `con el PIN cambiado dice «Tu PIN cambió» y no «Primera vez»`() = runComposeUiTest {
        // Sesión del dedo (9-dic, paso 14): le cambiaron el PIN, el SERVIDOR rechazó el de la cajita y el dedo decía «Primera vez…».
        val caja = Caja(EstadoDelLector.Listo)
        caja.cajita.guardarSiEsSuyo("v1", persona, "7330", QuienEntro.Staff(persona.staffId), caja.almacen.epoca())
        caja.cajita.quitar("v1", persona.staffVenueId, persona.revision)   // lo que hace `HUELLA_PIN_VIEJO`
        val pin = mutableStateOf("")
        setContent {
            Escena {
                TecladoConHuella(
                    escucha = caja.escucha, dedoAPin = caja.dedoAPin, venueId = "v1", alDedo = {}, aviso = null,
                    pin = pin.value, onPinChange = { pin.value = it }, leerPin = { pin.value },
                )
            }
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(ponTuDedo).fetchSemanticsNodes().isNotEmpty() }

        caja.lector.dedos.trySend(1)

        val cambio = "Hola, Persona. Tu PIN cambió: escríbelo una vez"
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(cambio).fetchSemanticsNodes().isNotEmpty() }
        onAllNodesWithText("Primera vez", substring = true).assertCountEquals(0)
    }

    @Test fun `con su PIN en la caja dice «Hola» mientras el SERVIDOR contesta y, si lo rechaza, vuelve a pedir el dedo`() = runComposeUiTest {
        // Sesión del dedo (9-dic, T4): con la red lenta se veían ~3 s el botón girando y «Pon tu dedo o escribe tu PIN».
        val caja = Caja(EstadoDelLector.Listo)
        caja.cajita.guardarSiEsSuyo("v1", persona, "7330", QuienEntro.Staff(persona.staffId), caja.almacen.epoca())
        val pin = mutableStateOf("")
        val aviso = mutableStateOf<String?>(null)
        val dedos = CopyOnWriteArrayList<DelDedo>()
        setContent {
            Escena {
                TecladoConHuella(
                    escucha = caja.escucha, dedoAPin = caja.dedoAPin, venueId = "v1", alDedo = { dedos += it }, aviso = aviso.value,
                    pin = pin.value, onPinChange = { pin.value = it }, leerPin = { pin.value },
                )
            }
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(ponTuDedo).fetchSemanticsNodes().isNotEmpty() }

        caja.lector.dedos.trySend(1)

        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Hola, Persona").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(dedos.single() is DelDedo.MandarPin)
        onAllNodesWithText(ponTuDedo).assertCountEquals(0)

        aviso.value = "PIN incorrecto"   // el SERVIDOR lo rechazó
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(ponTuDedo).fetchSemanticsNodes().isNotEmpty() }
        onAllNodesWithText("Hola, Persona").assertCountEquals(0)
    }

    @Test fun `mientras se manda el PIN de un dedo, otro dedo no cambia el «Hola» ni se manda`() = runComposeUiTest {
        // Codex windows arreglos r1 #5 (hz:45c542ef:D1): con red lenta, el dedo de B mientras entraba A pintaba «Hola, B».
        val caja = Caja(EstadoDelLector.Listo)
        val otra = HuellaDeLaSucursal(
            "sv-2", "st-2", "Otra Dos", "CASHIER", "rev-2", ParametrosDactilares.FORMATO,
            listOf(Base64.getEncoder().encodeToString(byteArrayOf(2))),
        )
        check(caja.huellas.reemplazar("v1", 2, listOf(persona, otra), 2, caja.almacen.epoca()))
        caja.cajita.guardarSiEsSuyo("v1", persona, "7330", QuienEntro.Staff(persona.staffId), caja.almacen.epoca())
        caja.cajita.guardarSiEsSuyo("v1", otra, "8441", QuienEntro.Staff(otra.staffId), caja.almacen.epoca())
        val pin = mutableStateOf("")
        val mandados = CopyOnWriteArrayList<DelDedo>()
        var enviando = false   // como cada hoja: se marca al mandar y nadie contesta en la escena
        setContent {
            Escena {
                TecladoConHuella(
                    escucha = caja.escucha, dedoAPin = caja.dedoAPin, venueId = "v1",
                    alDedo = { if (!enviando && it is DelDedo.MandarPin) { enviando = true; mandados += it } },
                    aviso = null, pin = pin.value, onPinChange = { pin.value = it }, leerPin = { pin.value },
                    ocupado = { enviando },
                )
            }
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(ponTuDedo).fetchSemanticsNodes().isNotEmpty() }

        caja.lector.dedos.trySend(1)
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Hola, Persona").fetchSemanticsNodes().isNotEmpty() }
        caja.lector.dedos.trySend(2)   // B, mientras A espera al SERVIDOR
        caja.lector.dedos.trySend(9)   // y un dedo que nadie tiene
        Thread.sleep(1_000)   // la escena no tiene a quién esperar: se da tiempo a que lea y compare los dos dedos
        waitForIdle()

        onAllNodesWithText("Hola, Otra").assertCountEquals(0)
        onAllNodesWithText("No reconocí", substring = true).assertCountEquals(0)
        onAllNodesWithText("Hola, Persona").assertCountEquals(1)
        assertEquals(listOf(persona.staffVenueId), mandados.map { (it as DelDedo.MandarPin).huella.staffVenueId })
    }

    @Test fun `en el candado, mientras se manda el PIN de un dedo, otro dedo no cambia el «Hola» ni se manda`() = runComposeUiTest {
        // Codex windows arreglos r2 #5 (hz:45c542ef:D1): el candado leía `ocupado` del último cuadro; el dedo de B, antes de que la
        // pantalla supiera que A ya se mandaba, pintaba «Hola, B».
        val caja = Caja(EstadoDelLector.Listo)
        val otra = HuellaDeLaSucursal(
            "sv-2", "st-2", "Otra Dos", "CASHIER", "rev-2", ParametrosDactilares.FORMATO,
            listOf(Base64.getEncoder().encodeToString(byteArrayOf(2))),
        )
        check(caja.huellas.reemplazar("v1", 2, listOf(persona, otra), 2, caja.almacen.epoca()))
        caja.cajita.guardarSiEsSuyo("v1", persona, "7330", QuienEntro.Staff(persona.staffId), caja.almacen.epoca())
        caja.cajita.guardarSiEsSuyo("v1", otra, "8441", QuienEntro.Staff(otra.staffId), caja.almacen.epoca())
        val mandados = CopyOnWriteArrayList<DelDedo?>()
        setContent {
            Escena {
                CompositionLocalProvider(LocalEsEscritorio provides true) {
                    PantallaDelCandado(
                        // El candado de la escena nunca pasa a «enviando»: es la ventana antes de que la pantalla se entere.
                        estado = EstadoDelCandado(armado = Armado.ARMADO, tapada = true, nombre = "Ana López"),
                        encabezado = "Pantalla bloqueada · Local", avisoDeSesion = null,
                        onEntrar = { _, dedo -> mandados += dedo; kotlinx.coroutines.awaitCancellation() },
                        onCerrarSesion = {}, onCerrarAviso = {}, venueId = "v1", escucha = caja.escucha, dedoAPin = caja.dedoAPin,
                    )
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(ponTuDedo).fetchSemanticsNodes().isNotEmpty() }

        caja.lector.dedos.trySend(1)
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Hola, Persona").fetchSemanticsNodes().isNotEmpty() }
        caja.lector.dedos.trySend(2)   // B, mientras A espera al SERVIDOR
        Thread.sleep(1_000)
        waitForIdle()

        onAllNodesWithText("Hola, Otra").assertCountEquals(0)
        onAllNodesWithText("Hola, Persona").assertCountEquals(1)
        assertEquals(listOf(persona.staffVenueId), mandados.map { (it as DelDedo.MandarPin).huella.staffVenueId })
    }

    @Composable
    private fun Candado(caja: Caja) {
        CompositionLocalProvider(LocalEsEscritorio provides true) {
            PantallaDelCandado(
                estado = EstadoDelCandado(armado = Armado.ARMADO, tapada = true, nombre = "Ana López"),
                encabezado = "Pantalla bloqueada · Local", avisoDeSesion = null, onEntrar = { _, _ -> },
                onCerrarSesion = {}, onCerrarAviso = {}, venueId = "v1", escucha = caja.escucha, dedoAPin = caja.dedoAPin,
            )
        }
    }

    @Test fun `el candado con dedo dice una sola vez «Pon tu dedo o escribe tu PIN»`() = runComposeUiTest {
        // Sesión del dedo (9-dic, paso 5): título «Escribe tu PIN» y, abajo, «Pon tu dedo o escribe tu PIN»: la misma idea dos veces.
        val caja = Caja(EstadoDelLector.Listo)
        setContent { Escena { Candado(caja) } }

        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(ponTuDedo).fetchSemanticsNodes().isNotEmpty() }
        Thread.sleep(300)
        waitForIdle()
        onAllNodesWithText(ponTuDedo).assertCountEquals(1)
        onAllNodesWithText("Escribe tu PIN").assertCountEquals(0)
    }

    @Test fun `el candado sin lector dice «Escribe tu PIN»`() = runComposeUiTest {
        val caja = Caja(EstadoDelLector.SinLector)
        setContent { Escena { Candado(caja) } }
        waitForIdle()
        Thread.sleep(300)   // por si la línea del dedo fuera a llegar tarde
        waitForIdle()

        onAllNodesWithText("Escribe tu PIN").assertCountEquals(1)
        onAllNodesWithText(ponTuDedo).assertCountEquals(0)
    }
}
