package com.avoqado.pos.bloqueo

import com.avoqado.pos.core.di.nivelDeRegistro
import com.avoqado.pos.pos.data.LectorHidBus
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.logging.HttpLoggingInterceptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Bloqueo de pantalla con PIN (hz:5e806e4b): lo que no se puede probar sin un aparato se fija en el CÓDIGO, como
 * `RedSoloPorElClientePrincipalTest`. La ventana no se cancela con «Atrás»; los avisos que se abren solos esperan a que se
 * destape; el lector descarta lo que llega con la caja tapada; los PIN no van al registro de depuración.
 */
class FuenteDelCandadoTest {
    private val raiz = listOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.isDirectory }
        ?: error("No encontré src/main/java desde ${File(".").absolutePath}")
    private fun fuente(ruta: String) = File(raiz, ruta).readText()

    @After fun soltar() = PantallaDelPos.soltarTapada()

    @Test fun `P1 la ventana del candado no se cancela con Atras ni tocando afuera`() {
        val ventana = fuente("com/avoqado/pos/bloqueo/VentanaDelCandado.kt")
        assertTrue("setCancelable(false)", ventana.contains("setCancelable(false)"))
        assertTrue("setCanceledOnTouchOutside(false)", ventana.contains("setCanceledOnTouchOutside(false)"))
        assertTrue("Atrás se traga en el despachador de la ventana", ventana.contains("onBackPressedDispatcher.addCallback"))
    }

    @Test fun `P1 los avisos que se abren solos revisan el candado`() {
        // hz:d1835da2:D1: los avisos con dinero (y el anuncio) esperan con la caja tapada Y en el arranque, hasta que el candado decide.
        // Se exige la línea que de verdad los detiene, no sólo que lean la señal (Codex r1 #6).
        val espera = "PantallaDelPos.avisosEsperan.collectAsState()\n    if (avisosEsperan) return"
        for (ruta in listOf(
            "com/avoqado/pos/announcements/presentation/AnnouncementGate.kt",
            "com/avoqado/pos/giftcards/presentation/VentaPorRecuperar.kt",
        )) {
            assertTrue("$ruta no se abre mientras los avisos esperan", fuente(ruta).contains(espera))
        }
        val navegacion = fuente("com/avoqado/pos/navigation/AvoqadoNavGraph.kt")
        assertTrue("El resultado de la tarjeta de regalo espera",
            navegacion.contains("if (avisosEsperan) return@LaunchedEffect"))
        assertTrue("El aviso de los vales que vencieron espera (hz:4683c57c:D1)",
            fuente("com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt").contains("cartState.valesVencidos?.takeUnless { avisosEsperan }"))
        assertTrue("El cobro recuperado espera", navegacion.contains("otraPantallaAbierta = avisosEsperan ||"))
        // Que espere a que se destape lo prueba `VentanaDeRechazoTest`; aquí, que la raíz le diga cuándo está tapada.
        assertTrue("El aviso global de 403 sabe si está tapada", Regex("""VentanaDeRechazo\(.*, sesionActual, tapada\)""").containsMatchIn(navegacion))
    }

    /** hz:a5bfc2b4:D1: la franja del POS queda debajo del candado. Sólo lo de la sucursal de ahora, igual que ella. */
    @Test fun `P1 la caja bloqueada recibe el aviso de la comanda que no salio`() {
        val raizDelPos = fuente("com/avoqado/pos/navigation/AvoqadoNavGraph.kt")
        assertTrue(Regex("""PantallaDelCandado\([\s\S]*?avisoDeComanda = \S*textoDeLasComandasIncompletas\(\s*comandasIncompletas\.filter\(impresionDePedidos::esDeAqui\)""")
            .containsMatchIn(raizDelPos))
        assertTrue("val comandasIncompletas by impresionDePedidos.incompletas.collectAsState()" in raizDelPos)
    }

    @Test fun `P1 el cuerpo de screen-unlock learn y switch-user no va al registro`() {
        for (ruta in listOf(
            "/api/v1/mobile/venues/v1/auth/screen-unlock",
            "/api/v1/mobile/venues/v1/auth/screen-lock/learn",
            "/api/v1/mobile/venues/v1/auth/switch-user",
        )) {
            assertEquals(ruta, HttpLoggingInterceptor.Level.HEADERS, nivelDeRegistro(ruta, debug = true))
        }
        assertEquals(HttpLoggingInterceptor.Level.BODY, nivelDeRegistro("/api/v1/mobile/venues/v1/settings", debug = true))
    }

    @Test fun `P1 el lector integrado descarta lo que llega con la caja tapada`() = runTest(UnconfinedTestDispatcher()) {
        val bus = LectorHidBus()
        PantallaDelPos.marcarTapada(true)
        val leido = async(start = CoroutineStart.UNDISPATCHED) { withTimeoutOrNull(50) { bus.leidos.first() } }
        bus.recibirDelLectorIntegrado("7501234567890")
        assertNull("Con la caja tapada el escaneo no llega a la venta", leido.await())

        PantallaDelPos.marcarTapada(false)
        val otro = async(start = CoroutineStart.UNDISPATCHED) { withTimeoutOrNull(50) { bus.leidos.first() } }
        bus.recibirDelLectorIntegrado("7501234567890")
        assertEquals("7501234567890", otro.await()?.texto)
    }
}
