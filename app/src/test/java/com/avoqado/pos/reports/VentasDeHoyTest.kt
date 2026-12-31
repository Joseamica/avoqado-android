package com.avoqado.pos.reports

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.CargaDeFondo
import com.avoqado.pos.core.data.network.ClaseDeFallo
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.core.data.network.LecturaFallida
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.onlineorders.data.VentanaALaVista
import com.avoqado.pos.reports.data.ReportsRepository
import com.avoqado.pos.reports.data.model.VentasDeHoy
import com.avoqado.pos.reports.presentation.VentasDeHoyViewModel
import com.avoqado.pos.reports.presentation.diaCorto
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:e255fb63:D1, fase 6 · «Ventas de hoy» en el POS. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class VentasDeHoyTest {
    private val scheduler = TestCoroutineScheduler()

    @get:Rule val principal = MainDispatcherRule(UnconfinedTestDispatcher(scheduler))

    private val fin = Instant.parse("2026-12-31T09:59:59.999Z")
    private fun ventas(cobrado: Double, dia: String = "2026-12-30", hasta: Instant = fin) =
        VentasDeHoy(dia, hasta.toString(), cobrado, 3, 1100.0, listOf(VentasDeHoy.Forma("CASH", cobrado)))

    private var sucursal = "a"
    private var contesta: suspend () -> Result<VentasDeHoy> = { Result.success(ventas(900.0)) }
    private val pedidas = mutableListOf<Boolean>()
    private val red = MutableStateFlow(true)
    private val ajustes = mockk<TpvSettingsRepository>(relaxed = true)
    private var inicio = Instant.parse("2026-12-31T04:00:00Z")

    private fun vm() = VentasDeHoyViewModel(
        repository = mockk<ReportsRepository> {
            every { sucursalActiva() } answers { sucursal }
            coEvery { ventasDeHoy(any()) } coAnswers { pedidas += CargaDeFondo.activa(); contesta() }
        },
        red = mockk<ConnectivityMonitor>(relaxed = true) { every { isConnected } returns red },
        ajustes = ajustes,
    ).also { it.ahora = { inicio.plusMillis(scheduler.currentTime) } }

    private fun prueba(cuerpo: suspend TestScope.() -> Unit) = runTest(scheduler) { cuerpo() }

    private fun TestScope.abrir(vm: VentasDeHoyViewModel): LifecycleRegistry {
        val ciclo = LifecycleRegistry.createUnsafe(mockk<LifecycleOwner>(relaxed = true)).apply { currentState = Lifecycle.State.RESUMED }
        val owner = object : LifecycleOwner { override val lifecycle = ciclo }
        backgroundScope.launch { vm.leerMientrasSeVe(owner) }
        runCurrent()
        return ciclo
    }

    @Test fun `lee al abrir, sin abrir el PIN de gerente, y vuelve a pedir cada hora y al terminar el día`() = prueba {
        val vm = vm(); abrir(vm)
        assertEquals(900.0, vm.vista.value.ventas!!.cobrado, 0.0)
        assertEquals(listOf(true), pedidas) // de fondo: un 403 no abre el PIN
        advanceTimeBy(59 * 60_000L); runCurrent()
        assertEquals(1, pedidas.size)
        advanceTimeBy(5 * 3_600_000L); runCurrent()
        assertEquals(6, pedidas.size) // a la vista, una por hora
        contesta = { Result.success(ventas(0.0, "2026-12-31", fin.plusSeconds(86_400))) }
        advanceTimeBy(61_500L); runCurrent() // las 4:00
        assertEquals("2026-12-31", vm.vista.value.ventas!!.dia)
        assertEquals(7, pedidas.size)
    }

    @Test fun `P1 con el reloj del aparato adelantado un día no se pide sin parar`() = prueba {
        inicio = inicio.plusSeconds(86_400)
        val vm = vm(); abrir(vm)
        advanceTimeBy(10 * 60_000L); runCurrent()
        assertEquals(11, pedidas.size) // una por minuto
        assertEquals(900.0, vm.vista.value.ventas!!.cobrado, 0.0) // y lo recién leído sí se enseña
    }

    @Test fun `sin red lo dice sin cifras, y al volver la red se lee solo`() = prueba {
        contesta = { Result.failure(LecturaFallida(FalloDeLectura.SIN_RED)) }
        red.value = false
        val vm = vm(); abrir(vm)
        assertNull(vm.vista.value.ventas)
        assertEquals(FalloDeLectura.SIN_RED, vm.vista.value.fallo)
        contesta = { Result.success(ventas(900.0)) }
        red.value = true; runCurrent()
        assertEquals(900.0, vm.vista.value.ventas!!.cobrado, 0.0)
        assertNull(vm.vista.value.fallo)
    }

    @Test fun `si se cae la red con cifras a la vista, siguen con su hora y el aviso`() = prueba {
        val vm = vm(); abrir(vm)
        val leido = vm.vista.value.leidoA
        contesta = { Result.failure(LecturaFallida(FalloDeLectura.SIN_RED)) }
        advanceTimeBy(5_000); red.value = false; runCurrent()
        assertEquals(900.0, vm.vista.value.ventas!!.cobrado, 0.0)
        assertEquals(leido, vm.vista.value.leidoA)
        assertEquals(FalloDeLectura.SIN_RED, vm.vista.value.fallo)
    }

    @Test fun `P1 si «Actualizar» falla con el WiFi prendido, se vuelve a leer solo al minuto`() = prueba {
        val vm = vm(); abrir(vm)
        advanceTimeBy(5 * 60_000L)
        contesta = { Result.failure(LecturaFallida(FalloDeLectura.SIN_RED)) } // el SERVIDOR se cuelga; el aparato sigue con red
        vm.actualizar(); runCurrent()
        assertEquals(FalloDeLectura.SIN_RED, vm.vista.value.fallo)
        contesta = { Result.success(ventas(950.0)) }
        advanceTimeBy(61_000L); runCurrent()
        assertEquals(950.0, vm.vista.value.ventas!!.cobrado, 0.0)
        assertNull(vm.vista.value.fallo)
    }

    @Test fun `P1 si le quitan la casilla con la pantalla abierta, se van las cifras, no insiste y pide los ajustes`() = prueba {
        val vm = vm(); abrir(vm)
        contesta = { Result.failure(LecturaFallida(FalloDeLectura.SERVIDOR, clases = listOf(ClaseDeFallo.DENEGACION_PROPIA))) }
        advanceTimeBy(3_600_000L); runCurrent()
        assertNull(vm.vista.value.ventas)
        assertTrue(vm.vista.value.sinPermiso)
        assertNull(vm.vista.value.fallo)
        coVerify(exactly = 1) { ajustes.refreshSettings() }
        advanceTimeBy(30 * 60_000L); runCurrent()
        assertEquals(2, pedidas.size)
        contesta = { Result.success(ventas(900.0)) } // se la regresan
        vm.actualizar(); runCurrent()
        assertEquals(900.0, vm.vista.value.ventas!!.cobrado, 0.0)
        assertEquals(false, vm.vista.value.sinPermiso)
    }

    @Test fun `P1 una PC que durmió toda la noche no se queda con lo de ayer`() = prueba {
        val vm = vm(); abrir(vm)
        inicio = inicio.plusSeconds(9 * 3_600) // despierta en la mañana: el reloj avanzó, la espera no
        contesta = { Result.success(ventas(0.0, "2026-12-31", fin.plusSeconds(86_400))) }
        advanceTimeBy(61_000L); runCurrent()
        assertEquals("2026-12-31", vm.vista.value.ventas!!.dia)
        assertEquals(2, pedidas.size)
    }

    @Test fun `con la ventana minimizada no se pide nada, y al volver se lee`() = prueba {
        val vm = vm(); abrir(vm)
        try {
            VentanaALaVista.publicar(false); runCurrent()
            advanceTimeBy(5 * 3_600_000L); runCurrent()
            assertEquals(1, pedidas.size)
        } finally { VentanaALaVista.publicar(true) }
        runCurrent()
        assertEquals(2, pedidas.size)
    }

    @Test fun `P1 lo de ayer no se queda a la vista como «hoy», aunque hoy no haya red`() = prueba {
        val vm = vm(); val ciclo = abrir(vm)
        ciclo.currentState = Lifecycle.State.STARTED; runCurrent() // la tablet se duerme
        contesta = { Result.failure(LecturaFallida(FalloDeLectura.SIN_RED)) }
        advanceTimeBy(12 * 3_600_000L)
        ciclo.currentState = Lifecycle.State.RESUMED; runCurrent()
        assertNull(vm.vista.value.ventas)
        assertEquals(FalloDeLectura.SIN_RED, vm.vista.value.fallo)
    }

    @Test fun `P1 al cambiar de sucursal no se enseñan las de la otra mientras llegan`() = prueba {
        val vm = vm(); vm.leer()
        sucursal = "b"
        val puerta = CompletableDeferred<Unit>()
        contesta = { puerta.await(); Result.success(ventas(50.0)) }
        val lectura = launch { vm.leer() }; runCurrent()
        assertNull(vm.vista.value.ventas)
        assertTrue(vm.vista.value.leyendo)
        vm.actualizar(); runCurrent() // toques repetidos: una sola petición
        assertEquals(2, pedidas.size)
        puerta.complete(Unit); lectura.join()
        assertEquals(50.0, vm.vista.value.ventas!!.cobrado, 0.0)
    }

    @Test fun `la petición no lleva fechas y una respuesta sin cifras es un fallo, nunca cero`() = prueba {
        var cuerpo = """{"success":true,"data":{"dia":"2026-12-30","desde":"x","hasta":"$fin","cobrado":-300.5,"cobros":1,"devoluciones":800,
            "formasDePago":[{"clave":"CARD","importe":-300.5},{"clave":"QR_LEGACY","importe":0}],"legacyUnavailable":true,"nuevo":1}}"""
        val urls = mutableListOf<String>()
        val cliente = OkHttpClient.Builder().addInterceptor { c ->
            urls += c.request().url.encodedPath + "?" + c.request().url.encodedQuery
            Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(cuerpo.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val repo = ReportsRepository(mockk<SecureStorage>(relaxed = true), cliente)
        val v = repo.ventasDeHoy("a").getOrThrow()
        assertTrue(urls.single().endsWith("/mobile/venues/a/ventas-de-hoy?null"))
        assertEquals(listOf("Tarjeta", "QR"), v.formasDePago.map { it.nombre })
        assertEquals(-300.5, v.cobrado, 0.0)
        assertTrue(v.legacyUnavailable)
        cuerpo = """{"success":true,"data":{"dia":"2026-12-30"}}"""
        assertEquals(FalloDeLectura.SERVIDOR, (repo.ventasDeHoy("a").exceptionOrNull() as LecturaFallida).tipo)
    }

    @Test fun `la fecha sale corta`() = assertEquals("mié 30 dic", diaCorto("2026-12-30"))
}
