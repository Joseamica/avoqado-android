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
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
        assertEquals(cajaA.id, corte?.session?.id)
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
        assertFalse("no es un cierre confirmado", corte.confirmado)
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
        assertEquals("Sin conteo", vm.textoSinConteo(cajaA.id))
        vm.cerrarAviso()
        assertTrue("«Entendido» también la marca vista", sinVer.isEmpty())
    }

    /** Codex t14 r2 #7: «la cerró otro aparato» sólo con la marca durable; una caja sin marca dice «Sin conteo» a secas. */
    @Test
    fun `sin conteo nombra a otro aparato solo con la marca`() {
        val vm = vm()
        every { repo.laCerroOtroAparato("con-marca") } returns true
        every { repo.seCerroSola("con-marca") } returns false
        every { repo.laCerroOtroAparato("sin-marca") } returns false

        assertEquals("Sin conteo: la cerró otro aparato", vm.textoSinConteo("con-marca"))
        assertEquals("Sin conteo", vm.textoSinConteo("sin-marca"))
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
     * Sin red el cajero cerró y se fue; el 404 llegó después. Al entrar a Caja se le dice, y sigue pendiente hasta que toque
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

    // MARK: - Ronda 4 (Codex llave r3)

    /** #2: el cierre ya salió con el 200 corto, pero el historial no trae su corte: la pantalla sigue diciendo «por confirmar». */
    @Test
    fun `r4 2 el corte sin verificar sigue por confirmar en la pantalla`() {
        every { repo.cortePorVerificar(cajaA.id) } returns true
        every { repo.cierresPendientes() } returns emptySet()
        every { repo.cortesPorVerificar() } returns setOf(cajaA.id)
        val vm = vm()

        assertTrue(vm.cierrePorConfirmar(cajaA.id))
        assertTrue(cajaA.id in vm.cierresPorConfirmar()!!)
        assertFalse(vm.cierrePorConfirmar(cajaB.id))
    }

    /**
     * #5: la marca nace con la cajera en «Corte de caja» de esa caja (la sincronización recibió el 409). El aviso sale en ese
     * momento, sin volver a entrar, y su copia ya no se imprime como corte: el papel sale de la fila actual, «Sin conteo…».
     */
    @Test
    fun `r4 5 la marca que nace con el corte abierto avisa y no deja imprimir su copia`() {
        val marcas = MutableStateFlow(0)
        every { repo.cambiosEnCajasYaCerradas } returns marcas
        val vm = vm()
        assertNull(vm.errorMessage.value)
        val suCopia = cajaA.copy(status = "CLOSED", closedAt = haceMinutos(1), actualAmountCents = 450_000, overShortCents = 0)

        // La sincronización recibe el 409 mientras el corte está en pantalla.
        sinVer += cajaA.id
        every { repo.laCerroOtroAparato(cajaA.id) } returns true
        every { repo.seCerroSola(cajaA.id) } returns false
        coEvery { repo.getSession(cajaA.id) } returns suCopia.copy(actualAmountCents = null, overShortCents = null, closingNote = "Cerrada en otro aparato")
        marcas.value++
        assertEquals("la pantalla observa la marca", 1, vm.cambiosEnCajasYaCerradas.value)
        vm.alCambiarLasMarcas()

        assertEquals("Esta caja ya la había cerrado otro aparato. Tu conteo no se guardó.", vm.errorMessage.value)
        assertNull("el corte en pantalla se relee sin su conteo", runBlocking { vm.filaActual(cajaA.id) }?.actualAmountCents)

        vm.printCorte(session = suCopia, events = emptyList(), tenders = emptyList(), venueName = "Un negocio")
        vm.esperarSuTrabajo()

        val papel = papeles.singleOrNull() ?: error("sin papel: ${vm.printCorteResult.value}")
        assertTrue(papel, papel.contains("Sin conteo: la cerr"))
        assertFalse("su conteo no sale como corte", papel.contains("Conteo real"))
    }

    /** #6: el historial trajo el corte oficial: se enseña ese conteo y debajo, que el de la cajera no se guardó. */
    @Test
    fun `r4 6 el conteo oficial lleva la linea de que el tuyo no se guardo`() {
        every { repo.laCerroOtroAparato(cajaA.id) } returns true
        every { repo.seCerroSola(cajaA.id) } returns false
        every { repo.laCerroOtroAparato(cajaB.id) } returns true
        every { repo.seCerroSola(cajaB.id) } returns true
        every { repo.laCerroOtroAparato("sin-marca") } returns false
        val oficial = cajaA.copy(status = "CLOSED", closedAt = haceMinutos(1), actualAmountCents = 475_000, overShortCents = 0, closedByName = "Otro")
        coEvery { repo.getSession(cajaA.id) } returns oficial
        val vm = vm()

        assertEquals("Tu conteo no se guardó: la cerró otro aparato.", vm.conteoNoGuardado(cajaA.id))
        assertEquals("Tu conteo no se guardó: se cerró sola.", vm.conteoNoGuardado(cajaB.id))
        assertNull(vm.conteoNoGuardado("sin-marca"))

        vm.printCorte(session = oficial, events = emptyList(), tenders = emptyList(), venueName = "Un negocio")
        vm.esperarSuTrabajo()

        val papel = papeles.singleOrNull() ?: error("sin papel: ${vm.printCorteResult.value}")
        assertTrue(papel, papel.contains("Conteo real"))
        assertTrue(papel, papel.contains("Tu conteo no se guard"))
        assertTrue(papel, papel.contains("la cerr"))
    }
}
