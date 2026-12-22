package com.avoqado.pos.cashdrawer.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.cashdrawer.VENUE_ID
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.CierreDeLaCaja
import com.avoqado.pos.cashdrawer.data.ComprobantesDeRetiroPorImprimir
import com.avoqado.pos.cashdrawer.esperarSuTrabajo
import com.avoqado.pos.cashdrawer.haceMinutos
import com.avoqado.pos.cashdrawer.sesionLocal
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.PermissionOverrideRepository
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.tpvsettings.data.TerminalNavigationSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Task 14 (hz:de3ca3e4:D1), lado de la pantalla: la hoja de cierre fija el id de la caja al abrirse y el ViewModel cierra ESA,
 * aunque el sondeo cambie la caja mostrada mientras se cuenta. Y si el servidor dice que ya la había cerrado otro aparato, la
 * pantalla lo dice con su texto exacto.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CashDrawerCierreDeLaCajaContadaTest {

    @get:Rule val main = MainDispatcherRule(UnconfinedTestDispatcher())

    private val cajaA = sesionLocal("cmsrvcajaA0000000000000001", openedAt = haceMinutos(120))
    private val cajaB = sesionLocal("cmsrvcajaB0000000000000001", openedAt = haceMinutos(1))
    private var mostrada = cajaA
    /** Las marcas durables de «otro aparato ya la cerró» que nadie ha visto (como el repositorio: leerlas no las marca). */
    private val sinVer = mutableListOf<String>()

    private val repo = mockk<CashDrawerRepository>(relaxed = true).also {
        every { it.venueName } returns "Un negocio"
        every { it.retirosRechazados(any()) } returns emptySet()
        coEvery { it.getOpenSession() } answers { mostrada }
        coEvery { it.tieneCierrePendiente(any()) } returns false
        coEvery { it.getSession(any()) } returns null
        every { it.avisosDeCajaYaCerradaSinVer() } answers { sinVer.toList() }
        every { it.marcarAvisoVisto(any()) } answers { sinVer.remove(firstArg<String>()); Unit }
        coEvery { it.getEndOfDayDe(any()) } returns null
    }
    private val ajustes = mockk<TpvSettingsRepository>(relaxed = true).also {
        every { it.managerPinOverrideEnabled } returns MutableStateFlow(true)
        every { it.terminalNavigation } returns MutableStateFlow(TerminalNavigationSettings(terminalName = "Caja 1"))
    }
    private val storage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns VENUE_ID }
    private val pantallas = mutableListOf<CashDrawerViewModel>()

    /** Sin red: el corte no espera la sección de vales (un `StateFlow` relajado de mockk no da un `Boolean`). */
    private val red = mockk<ConnectivityMonitor>(relaxed = true).also {
        every { it.isConnected } returns MutableStateFlow(false)
        every { it.isServerReachable } returns MutableStateFlow(false)
    }
    private val papeles = mutableListOf<String>()
    private val impresora = mockk<PrinterService>(relaxed = true).also {
        every { it.getDefaultPrinter(PrinterRole.RECEIPT) } returns SavedPrinter(name = "Recibos", connectionType = "wifi", address = "10.0.0.9", port = 9100)
        coEvery { it.sendPrintData(any(), any()) } coAnswers { papeles += String(firstArg<ByteArray>(), Charsets.ISO_8859_1) }
    }

    private fun vm() = CashDrawerViewModel(
        repo, impresora, mockk<RoleManager>(relaxed = true), ajustes,
        red, mockk<PermissionOverrideRepository>(relaxed = true),
        mockk<ComprobantesDeRetiroPorImprimir>(relaxed = true), storage,
    ).also { pantallas += it; it.esperarSuTrabajo() }

    @After fun fin() = pantallas.forEach { it.esperarSuTrabajo() }

    @Test
    fun `se cierra la caja que se conto aunque la caja mostrada cambie`() {
        val vm = vm()
        assertEquals(cajaA.id, vm.currentSession.value?.id)
        vm.abrirHojaDeCierre()
        // A media hoja el sondeo trae otra caja.
        mostrada = cajaB
        vm.alEntrar()
        vm.esperarSuTrabajo()
        assertEquals(cajaB.id, vm.currentSession.value?.id)
        coEvery { repo.closeSession(any(), any(), any()) } answers { CierreDeLaCaja(cajaA.copy(status = "CLOSED", actualAmountCents = secondArg()), false) }

        val corte = runBlocking { vm.closeSession(450_000, null) }

        coVerify { repo.closeSession(cajaA.id, 450_000, null) }
        assertEquals(cajaA.id, corte?.sessionId)
        assertEquals("la caja que se ve ahora no se borra de la pantalla", cajaB.id, vm.currentSession.value?.id)
    }

    @Test
    fun `si otro aparato ya la habia cerrado la pantalla dice que el conteo no se guardo`() {
        val vm = vm()
        vm.abrirHojaDeCierre()
        sinVer += "otra-caja"
        coEvery { repo.closeSession(any(), any(), any()) } answers { sinVer.add(0, cajaA.id); CierreDeLaCaja(cajaA.copy(status = "CLOSED"), true) }

        val corte = runBlocking { vm.closeSession(450_000, null) }!!

        assertTrue(corte.yaLaHabiaCerradoOtroAparato)
        assertEquals("Esta caja ya la había cerrado otro aparato. Tu conteo no se guardó.", vm.errorMessage.value)
        assertTrue("enseñarlo no lo marca visto", cajaA.id in sinVer)

        vm.cerrarAviso()
        assertEquals("«Entendido» marca vista SÓLO esa caja", listOf("otra-caja"), sinVer)
        assertEquals("y sale la siguiente pendiente", "Esta caja ya la había cerrado otro aparato. Tu conteo no se guardó.", vm.errorMessage.value)
        vm.cerrarAviso()
        assertTrue(sinVer.isEmpty())
        vm.alEntrar()
        vm.esperarSuTrabajo()
        assertEquals("al volver a entrar no se repite", null, vm.errorMessage.value)
    }

    /** Ronda 3: el 409 trae `cierreAutomatico` ⇒ la cerró el SERVIDOR solo, no otro aparato (Codex t14 r2 #7). */
    @Test
    fun `si la caja se cerro sola el aviso lo dice y el corte dice sin conteo a secas`() {
        val vm = vm()
        vm.abrirHojaDeCierre()
        every { repo.seCerroSola(cajaA.id) } returns true
        every { repo.laCerroOtroAparato(cajaA.id) } returns true
        coEvery { repo.closeSession(any(), any(), any()) } answers { sinVer.add(0, cajaA.id); CierreDeLaCaja(cajaA.copy(status = "CLOSED"), true) }

        runBlocking { vm.closeSession(450_000, null) }

        assertEquals("Esta caja ya se había cerrado sola. Tu conteo no se guardó.", vm.errorMessage.value)
        vm.cerrarAviso()
        assertTrue("«Entendido» también la marca vista", sinVer.isEmpty())
    }

    /** D9 o alias: el SERVIDOR contestó 409 a su cierre; el repositorio devuelve la caja y la hoja se cierra con el aviso. */
    @Test
    fun `si el sondeo ya la habia visto cerrada la hoja se cierra con el aviso`() {
        val vm = vm()
        vm.abrirHojaDeCierre()
        coEvery { repo.closeSession(any(), any(), any()) } answers { CierreDeLaCaja(cajaA.copy(status = "CLOSED", closingNote = "Cerrada en otro aparato"), true) }

        val corte = runBlocking { vm.closeSession(450_000, null) }

        assertTrue("con corte la pantalla cierra la hoja", corte != null)
        assertTrue(corte!!.yaLaHabiaCerradoOtroAparato)
        assertEquals("Esta caja ya la había cerrado otro aparato. Tu conteo no se guardó.", vm.errorMessage.value)
    }

    /**
     * Sin red el cajero cerró y se fue; el 409 llegó después. Al entrar a Caja se le dice, y sigue pendiente hasta que toque
     * «Entendido»: si la app se cierra antes (otra pantalla, ViewModel nuevo), vuelve a salir. Después, ya no.
     */
    @Test
    fun `el aviso de un cierre sin red se ve al entrar a Caja hasta tocar Entendido`() {
        sinVer += cajaA.id
        val primera = vm()
        assertEquals("Esta caja ya la había cerrado otro aparato. Tu conteo no se guardó.", primera.errorMessage.value)
        assertEquals("nadie lo ha cerrado: sigue pendiente", listOf(cajaA.id), sinVer)

        val trasReiniciar = vm()
        assertEquals("vuelve a salir", "Esta caja ya la había cerrado otro aparato. Tu conteo no se guardó.", trasReiniciar.errorMessage.value)

        trasReiniciar.cerrarAviso()
        assertTrue(sinVer.isEmpty())
        val otraVez = vm()
        assertEquals("ya no vuelve a aparecer", null, otraVez.errorMessage.value)
    }

    /** Si otro error tapó el aviso, el cajero no lo vio: cerrar ese error no lo marca visto. */
    @Test
    fun `un error que tapa el aviso no lo marca visto`() {
        sinVer += cajaA.id
        val vm = vm()
        vm.errorMessage.value = "No se pudo registrar la entrada de efectivo."

        vm.cerrarAviso()

        assertEquals(listOf(cajaA.id), sinVer)
    }

    // MARK: - Ronda 5 (Codex llave r4)

    /** #4: la cola no guardó el cierre: se dice, no se cierra nada y la hoja puede intentarlo otra vez con la misma caja. */
    @Test
    fun `r5 4 si la cola no guarda el cierre se dice y se puede reintentar`() {
        val vm = vm()
        vm.abrirHojaDeCierre()
        coEvery { repo.closeSession(any(), any(), any()) } throws CashDrawerRepository.CierreNoGuardado()

        val corte = runBlocking { vm.closeSession(450_000, null) }

        assertNull(corte)
        assertEquals("No se pudo guardar el cierre. Intenta de nuevo.", vm.errorMessage.value)
        assertEquals("la caja sigue en pantalla", cajaA.id, vm.currentSession.value?.id)

        vm.cerrarAviso()
        coEvery { repo.closeSession(any(), any(), any()) } answers { CierreDeLaCaja(cajaA.copy(status = "CLOSED"), false) }
        assertEquals("el reintento cierra la misma caja", cajaA.id, runBlocking { vm.closeSession(450_000, null) }?.sessionId)
        coVerify(exactly = 2) { repo.closeSession(cajaA.id, 450_000, null) }
    }

    /** Codex llave r5 #4: con el cierre en vuelo el botón se apaga y un segundo toque no manda otro; si la cola falla, se prende otra vez. */
    @Test
    fun `r6 4 el boton se apaga mientras cierra y vuelve a prenderse si la cola no guardo`() {
        val vm = vm()
        vm.abrirHojaDeCierre()
        val suelta = CompletableDeferred<Unit>()
        coEvery { repo.closeSession(any(), any(), any()) } coAnswers { suelta.await(); throw CashDrawerRepository.CierreNoGuardado() }

        runBlocking {
            val primero = async(Dispatchers.Unconfined) { vm.closeSession(450_000, null) }
            assertTrue("el botón se apaga mientras cierra", vm.cerrandoCaja.value)
            assertNull("un segundo toque no manda otro cierre", vm.closeSession(450_000, null))
            suelta.complete(Unit)
            assertNull(primero.await())
        }

        assertFalse("la hoja vuelve a prender «Cerrar caja»", vm.cerrandoCaja.value)
        assertEquals("No se pudo guardar el cierre. Intenta de nuevo.", vm.errorMessage.value)
        coVerify(exactly = 1) { repo.closeSession(cajaA.id, 450_000, null) }
    }

    /** La hoja apaga su botón con [CashDrawerViewModel.cerrandoCaja] y no con una bandera propia que nunca se reinicia. */
    @Test
    fun `r6 4 la hoja usa el estado del viewmodel y sigue abierta con su importe si el cierre falla`() {
        val hoja = java.io.File("src/main/java/com/avoqado/pos/cashdrawer/presentation/CloseDrawerSheet.kt").readText()
        val pantalla = java.io.File("src/main/java/com/avoqado/pos/cashdrawer/presentation/CashDrawerScreen.kt").readText()
        assertTrue("el botón se apaga con cerrando (D6: la regla vive en CierreConFondo.puedeCerrar)", hoja.contains("enabled = CierreConFondo.puedeCerrar(") && hoja.contains(", cerrando)"))
        assertFalse("sin bandera local que se queda apagada", hoja.contains("var closed"))
        assertEquals("los dos diseños comparten UNA hoja, que vive arriba de ellos", 1, Regex("""CerrarCajaDesdeCaja\(viewModel, onCerrar""").findAll(pantalla).count())
        assertTrue("que pasa el estado", pantalla.contains("cerrando = viewModel.cerrandoCaja.collectAsState().value"))
        assertTrue("la hoja sólo se cierra con un corte", pantalla.contains("val cerrada = corte ?: return@LaunchedEffect"))
        assertEquals("Guardando el cierre…", GUARDANDO_EL_CIERRE)
        assertTrue("W2: el aviso sale con el botón gris", hoja.contains("if (cerrando) {") && hoja.contains("text = GUARDANDO_EL_CIERRE"))
    }
}
