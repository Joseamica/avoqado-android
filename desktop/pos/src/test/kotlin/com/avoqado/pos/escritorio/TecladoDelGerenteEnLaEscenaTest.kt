package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.escritorio.Bitacora
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.escritorio.Escritorio
import com.avoqado.escritorio.configuracionDeAndroid
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.network.OverrideResult
import com.avoqado.pos.dactilar.AlmacenDactilar
import com.avoqado.pos.dactilar.CajitaDePines
import com.avoqado.pos.dactilar.ComparadorDeHuellas
import com.avoqado.pos.dactilar.DactilarRepository
import com.avoqado.pos.dactilar.DedoAPin
import com.avoqado.pos.dactilar.EscuchaDelDedo
import com.avoqado.pos.dactilar.EstadoDelLector
import com.avoqado.pos.dactilar.HuellaDeLaSucursal
import com.avoqado.pos.dactilar.HuellasDeLaSucursal
import com.avoqado.pos.dactilar.ImagenDeHuella
import com.avoqado.pos.dactilar.LectorDeHuellas
import com.avoqado.pos.dactilar.LlavesDactilares
import com.avoqado.pos.dactilar.ParametrosDactilares
import com.avoqado.pos.dactilar.QuienEntro
import com.avoqado.pos.dactilar.SincronizadorDeHuellas
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.ManagerOverrideSheet
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * El teclado del PIN del gerente: dos toques en «Autorizar» = una sola petición (retiro con gerente, menor de la auditoría final), y el
 * dedo que se puso para una autorización nunca aprueba la siguiente (hz:45c542ef:D1, Codex windows r1 #1).
 */
@OptIn(ExperimentalTestApi::class)
class TecladoDelGerenteEnLaEscenaTest {
    private val folder = Files.createTempDirectory("teclado-del-gerente")
    private val context = ContextoDeEscritorio(folder)
    private val alcance = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @AfterTest fun cleanup() {
        alcance.cancel()
        folder.toFile().deleteRecursively()
    }

    /** La rama de Android de los diálogos llama `ImmersiveWindow`, que pide el contexto de escritorio, como en Main. */
    @BeforeTest fun contextoDeEscritorio() {
        if (runCatching { Escritorio.contexto }.isSuccess) return
        val carpeta = Files.createTempDirectory("Avoqado POS teclado")
        Bitacora.iniciar(carpeta)
        val actividad = ActividadDeEscritorio(carpeta)
        Escritorio.instalar(actividad, Inyector.crear(actividad))
    }

    @Test fun `dos toques en Autorizar piden la autorizacion una sola vez`() = runComposeUiTest {
        var peticiones = 0
        val enCamino = CompletableDeferred<OverrideResult>()
        setContent {
            CompositionLocalProvider(
                LocalContext provides context, LocalConfiguration provides configuracionDeAndroid(1280.dp, 800.dp, 1f),
                LocalView provides View(context), LocalEsEscritorio provides true,
            ) {
                AvoqadoTheme(darkTheme = false) {
                    ManagerOverrideSheet(
                        prompt = ManagerOverrideCoordinator.Prompt(id = 1L, permission = "cash-drawer:pay-out", actionLabel = "Retiro de $500.00 · Bajada"),
                        onSubmit = { peticiones++; enCamino.await() },
                        onDismiss = {},
                    )
                }
            }
        }
        listOf("1", "2", "3", "4").forEach { onNodeWithText(it).performClick() }

        // Los dos toques en el MISMO cuadro, antes de que el botón se vuelva a pintar deshabilitado (un dedo rápido en la tableta).
        val tocar = onNodeWithText("Autorizar").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        runOnUiThread { tocar(); tocar() }
        waitForIdle()

        assertEquals(1, peticiones, "dos toques pidieron dos autorizaciones")
        enCamino.complete(OverrideResult.WrongPin)
        waitForIdle()
    }

    // MARK: - El dedo del gerente (hz:45c542ef:D1)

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

    /** Cada toma que pide la caja queda en [tomas] y espera a que la prueba diga qué dedo se puso en ELLA. */
    private class LectorConTomas : LectorDeHuellas {
        override val estado = MutableStateFlow<EstadoDelLector>(EstadoDelLector.Listo)
        val tomas = CopyOnWriteArrayList<CompletableDeferred<Int>>()
        override suspend fun capturar(timeoutMs: Long): ImagenDeHuella? {
            val toma = CompletableDeferred<Int>().also { tomas += it }
            return ImagenDeHuella(byteArrayOf(toma.await().toByte()), 1, 1)
        }
    }

    /** El dedo es un número: su plantilla es ese byte. */
    private object ComparadorDeLaPrueba : ComparadorDeHuellas {
        override fun plantilla(img: ImagenDeHuella): ByteArray = byteArrayOf(img.pixeles[0])
        override fun contra(sonda: ByteArray): (ByteArray) -> Double = { b -> if (sonda[0] == b[0]) 90.0 else 0.0 }
    }

    private val sinRed = Proxy.newProxyInstance(ApiService::class.java.classLoader, arrayOf(ApiService::class.java)) { _, metodo, _ ->
        error("sin red en la escena: ${metodo.name}")
    } as ApiService

    private val gerente = HuellaDeLaSucursal(
        "sv-g", "st-g", "Gerente Uno", "MANAGER", "rev-g", ParametrosDactilares.FORMATO,
        listOf(Base64.getEncoder().encodeToString(byteArrayOf(1))),
    )

    /** Una caja activada con la huella del gerente, y su PIN ya en la cajita (su dedo lo manda solo). */
    private inner class CajaConDedo {
        val almacen = AlmacenDeLaPrueba()
        val lector = LectorConTomas()
        val cajita = CajitaDePines(almacen)
        val huellas = HuellasDeLaSucursal(almacen, ComparadorDeLaPrueba, cajita)
        val repo = DactilarRepository(sinRed, almacen) { "v1" }
        val sinc = SincronizadorDeHuellas(repo, huellas, almacen, lector, reloj = { 0L }, alcance = alcance)
        val escucha = EscuchaDelDedo(lector, ComparadorDeLaPrueba, huellas, sinc, reloj = { 0L }, alcance = alcance, trabajo = Dispatchers.Default)
        val dedoAPin = DedoAPin(cajita, sinc, huellas)

        init {
            almacen.escribir(LlavesDactilares.caja("v1"), "secreto-1")
            repo.revisarCaja("v1")
            check(huellas.reemplazar("v1", 1, listOf(gerente), 1, almacen.epoca()))
            cajita.guardarSiEsSuyo("v1", gerente, "4321", QuienEntro.Staff(gerente.staffId), almacen.epoca())
        }
    }

    @Composable
    private fun Escena(contenido: @Composable () -> Unit) {
        CompositionLocalProvider(
            LocalContext provides context, LocalConfiguration provides configuracionDeAndroid(1280.dp, 800.dp, 1f),
            LocalView provides View(context), LocalEsEscritorio provides true,
        ) {
            AvoqadoTheme(darkTheme = false) { contenido() }
        }
    }

    @Test fun `el dedo que se puso para una autorizacion no aprueba la siguiente`() = runComposeUiTest {
        // Codex windows r1 #1: A vence mientras el lector toma el dedo del gerente; en el mismo diálogo aparece B. La toma de A no es de B.
        val caja = CajaConDedo()
        var prompt by mutableStateOf(ManagerOverrideCoordinator.Prompt(id = 1L, permission = "discounts:apply", actionLabel = "aplicar el descuento"))
        val pedidas = CopyOnWriteArrayList<Long>()
        setContent {
            Escena {
                val p = prompt   // como la raíz de la app: el teclado de la acción que está a la vista, con su id
                ManagerOverrideSheet(
                    prompt = p, venueId = "v1", escucha = caja.escucha, dedoAPin = caja.dedoAPin,
                    onSubmit = { _, _ -> pedidas += p.id; OverrideResult.WrongPin },
                    onDismiss = {}, title = "Se necesita autorización", description = "Para ${p.actionLabel}.",
                )
            }
        }
        waitUntil(timeoutMillis = 5_000) { caja.lector.tomas.size == 1 }   // el lector espera el dedo del gerente, con A a la vista

        runOnIdle { prompt = ManagerOverrideCoordinator.Prompt(id = 2L, permission = "cash-drawer:pay-out", actionLabel = "retirar efectivo") }
        waitForIdle()
        caja.lector.tomas[0].complete(1)   // el dedo llega a la toma que empezó con A
        Thread.sleep(500)
        waitForIdle()

        assertEquals(emptyList(), pedidas.toList(), "la toma que empezó con A pidió la autorización de B")
    }
}
