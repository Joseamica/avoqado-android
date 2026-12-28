package com.avoqado.pos.cashdrawer.presentation

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.cashdrawer.FakeCashDrawerDao
import com.avoqado.pos.cashdrawer.cashDrawerRepo
import com.avoqado.pos.cashdrawer.cashDrawerSecureStorageConCola
import com.avoqado.pos.cashdrawer.llamadaFalsa
import com.avoqado.pos.cashdrawer.sesionJson
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.job
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:ddb06eb6:D3 (visto en la D3, 27-dic, con 3 s por respuesta): la caja la abrió otro aparato y éste todavía no la conoce. Mientras el
 * SERVIDOR contestaba, y luego mientras mandaba el historial, Más › Caja decía «No hay caja abierta» y ofrecía abrir otra.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h900dp")
class CajaCargandoMientrasPreguntaTest {

    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val contestaLaCaja = CountDownLatch(1)
    private val contestaElHistorial = CountDownLatch(1)
    @Volatile private var preguntas = 0

    private lateinit var vm: CashDrawerViewModel

    @After
    fun soltar() {
        contestaLaCaja.countDown()
        contestaElHistorial.countDown()
        // Lo que quedó en camino termina aquí, no en la prueba que sigue. Su hilo principal es éste: hay que hacerlo avanzar.
        hasta("termine lo que quedó en camino") { vm.viewModelScope.coroutineContext.job.children.none { it.isActive } }
    }

    /** [caja]: lo que contesta `/current`; lo demás (el historial) no contesta hasta el final de la prueba. */
    private fun pantalla(caja: () -> String = { SIN_CAJA }, enLinea: Boolean = true): CashDrawerViewModel {
        val almacen = cashDrawerSecureStorageConCola()
        val cliente = mockk<OkHttpClient> {
            every { newCall(any()) } answers {
                val request = firstArg<Request>()
                llamadaFalsa().also { call ->
                    every { call.execute() } answers {
                        if (!enLinea) throw IOException("sin red")
                        if (!request.url.encodedPath.endsWith("/current")) {
                            contestaElHistorial.await(20, TimeUnit.SECONDS)
                            throw IOException("sin historial")
                        }
                        preguntas++
                        contestaLaCaja.await(20, TimeUnit.SECONDS)
                        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body(caja().toResponseBody("application/json".toMediaType())).build()
                    }
                }
            }
        }
        return CashDrawerViewModel(
            repository = cashDrawerRepo(dao = FakeCashDrawerDao(), client = cliente, secureStorage = almacen),
            printerService = mockk(relaxed = true),
            roleManager = mockk<RoleManager>(relaxed = true) { every { puedeOperarCajon } returns true },
            tpvSettingsRepository = mockk(relaxed = true),
            conectividad = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns enLinea },
            permissionOverrideRepository = mockk(relaxed = true),
            comprobantes = mockk(relaxed = true),
            secureStorage = almacen,
        ).also { vm = it }
    }

    private fun hasta(que: String, listo: () -> Boolean) = rule.waitUntil(que, 10_000) { rule.waitForIdle(); listo() }
    private fun cuantos(texto: String) = rule.onAllNodes(hasText(texto)).fetchSemanticsNodes().size

    private fun entraYEspera(vm: CashDrawerViewModel) {
        rule.caja(vm)
        hasta("le pregunte al SERVIDOR") { preguntas > 0 && vm.cajaLeida.value }
        assertEquals("todavía no se sabe si hay caja", 0, cuantos("No hay caja abierta"))
        assertEquals("se podría abrir otra", 0, cuantos("Abrir caja"))
        assertEquals(1, cuantos("Cargando la caja…"))
    }

    @Test
    fun `mientras el SERVIDOR contesta dice Cargando y la caja sale sin esperar al historial`() {
        entraYEspera(pantalla(caja = { sesionJson("srv-1", startingAmount = 500.00) }))
        contestaLaCaja.countDown()
        hasta("salga la caja de otro aparato") { cuantos("Caja abierta") > 0 }
        assertEquals("el historial no había contestado", 1L, contestaElHistorial.count)
        assertEquals(0, cuantos("Cargando la caja…"))
    }

    @Test
    fun `si el SERVIDOR dice que no hay caja se ofrece abrirla sin esperar al historial`() {
        entraYEspera(pantalla())
        contestaLaCaja.countDown()
        hasta("ofrezca abrir la caja") { cuantos("No hay caja abierta") > 0 && cuantos("Abrir caja") > 0 }
        assertEquals("el historial no había contestado", 1L, contestaElHistorial.count)
    }

    @Test
    fun `si el SERVIDOR no contesta la espera tiene tope`() {
        entraYEspera(pantalla())
        hasta("ofrezca abrir la caja") { cuantos("No hay caja abierta") > 0 && cuantos("Abrir caja") > 0 }
        assertEquals("el SERVIDOR seguía sin contestar", 1L, contestaLaCaja.count)
    }

    @Test
    fun `sin conexion no se queda cargando`() {
        val vm = pantalla(enLinea = false)
        rule.caja(vm)
        hasta("ofrezca abrir la caja") { cuantos("No hay caja abierta") > 0 && cuantos("Abrir caja") > 0 }
        assertEquals(0, cuantos("Cargando la caja…"))
    }

    /** Visto en la CPAD, 28-dic: el ViewModel vive días, y de la segunda visita en adelante el primer cuadro decía «No hay caja abierta». */
    @Test
    fun `al volver a entrar tampoco parpadea No hay caja abierta`() {
        val vm = pantalla()
        entraYEspera(vm)
        contestaLaCaja.countDown()
        hasta("ofrezca abrir la caja") { cuantos("No hay caja abierta") > 0 }
        vm.cajaSeVa(gira = false)
        assertEquals("la siguiente visita empieza sin saber", false, vm.cajaLeida.value)
        rule.runOnIdle { vm.alEntrar() }
        hasta("vuelva a decir si hay caja") { vm.cajaLeida.value && cuantos("No hay caja abierta") > 0 }
    }

    private companion object {
        const val SIN_CAJA = """{"success":true,"data":null}"""
    }
}
