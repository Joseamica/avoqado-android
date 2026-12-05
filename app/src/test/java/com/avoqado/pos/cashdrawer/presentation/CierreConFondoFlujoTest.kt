package com.avoqado.pos.cashdrawer.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.cashdrawer.VENUE_ID
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.CierreConFondo
import com.avoqado.pos.cashdrawer.data.CierreDeLaCaja
import com.avoqado.pos.cashdrawer.data.ComprobantesDeRetiroPorImprimir
import com.avoqado.pos.cashdrawer.data.CuentaDelCierre
import com.avoqado.pos.cashdrawer.data.PreferenciasDelCierre
import com.avoqado.pos.cashdrawer.esperarSuTrabajo
import com.avoqado.pos.cashdrawer.haceMinutos
import com.avoqado.pos.cashdrawer.sesionLocal
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.PermissionOverrideRepository
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.printing.data.PrinterService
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

/** D6, lado del ViewModel: la nota del cierre con fondo y las tres preferencias del aparato. */
@OptIn(ExperimentalCoroutinesApi::class)
class CierreConFondoFlujoTest {

    @get:Rule val main = MainDispatcherRule(UnconfinedTestDispatcher())

    private val caja = sesionLocal("cmsrvcajaA0000000000000001", openedAt = haceMinutos(120))
    private val llave = CierreConFondo.llaveDelCierre(VENUE_ID)
    private val guardado = mutableMapOf<String, String>()
    private var lista = true
    private var conPermiso = false
    private var rol = "CASHIER"

    private val repo = mockk<CashDrawerRepository>(relaxed = true).also {
        every { it.venueName } returns "Un negocio"
        every { it.retirosRechazados(any()) } returns emptySet()
        coEvery { it.getOpenSession() } returns caja
        coEvery { it.tieneCierrePendiente(any()) } returns false
        coEvery { it.getSession(any()) } returns null
        every { it.avisosDeCajaYaCerradaSinVer() } returns emptyList()
        coEvery { it.getEndOfDayDe(any()) } returns null
        // Como el repositorio de verdad: la fila cerrada trae el conteo y la nota que SE GUARDARON.
        coEvery { it.closeSession(any(), any(), any()) } answers {
            CierreDeLaCaja(caja.copy(status = "CLOSED", actualAmountCents = secondArg(), closingNote = thirdArg()), false)
        }
    }
    private val storage = mockk<SecureStorage>(relaxed = true).also {
        every { it.venueId } returns VENUE_ID
        every { it.leerTexto(any()) } answers { guardado[firstArg()] }
        every { it.guardarTexto(any(), any()) } answers {
            val v = secondArg<String?>()
            if (v == null) guardado.remove(firstArg<String>()) else guardado[firstArg()] = v
        }
        every { it.listaDePermisosVigente } answers { lista }
    }
    private val roles = mockk<RoleManager>(relaxed = true).also {
        every { it.hasVenuePermission(PERMISO_RETIRAR) } answers { conPermiso }
        every { it.role } answers { rol }
    }
    private val ajustes = mockk<TpvSettingsRepository>(relaxed = true).also {
        every { it.managerPinOverrideEnabled } returns MutableStateFlow(true)
        every { it.terminalNavigation } returns MutableStateFlow(TerminalNavigationSettings(terminalName = "Caja 1"))
    }
    private val red = mockk<ConnectivityMonitor>(relaxed = true).also {
        every { it.isConnected } returns MutableStateFlow(false)
        every { it.isServerReachable } returns MutableStateFlow(false)
    }
    private val pantallas = mutableListOf<CashDrawerViewModel>()

    private fun vm() = CashDrawerViewModel(
        repo, mockk<PrinterService>(relaxed = true), roles, ajustes, red,
        mockk<PermissionOverrideRepository>(relaxed = true), mockk<ComprobantesDeRetiroPorImprimir>(relaxed = true), storage,
    ).also { pantallas += it; it.esperarSuTrabajo(); it.abrirHojaDeCierre() }

    @After fun fin() = pantallas.forEach { it.esperarSuTrabajo() }

    private fun conPreferencias(p: PreferenciasDelCierre) { guardado[llave] = p.toJson() }

    @Test
    fun `cerrar con fondo manda la nota y guarda las preferencias`() {
        val vm = vm()
        val corte = runBlocking { vm.closeSession(350050, null, 100000) }!!
        coVerify { repo.closeSession(caja.id, 350050, CierreConFondo.notaDelCierre(null, CuentaDelCierre(350050, 100000))) }
        assertEquals(CuentaDelCierre(350050, 100000), corte.cuenta)
        val esperadas = PreferenciasDelCierre(prendido = true, fondoCents = 100000, quedoCents = 100000, quedoDeLaCaja = caja.id)
        assertEquals(esperadas, vm.preferenciasDelCierre.value)
        assertEquals(esperadas, PreferenciasDelCierre.fromJson(guardado[llave]))
    }

    @Test
    fun `con nota tecleada van las dos`() {
        val vm = vm()
        runBlocking { vm.closeSession(350050, "faltó cambio", 100000) }
        coVerify { repo.closeSession(caja.id, 350050, CierreConFondo.notaDelCierre("faltó cambio", CuentaDelCierre(350050, 100000))) }
    }

    @Test
    fun `sin fondo cierra como hoy y olvida lo que quedo`() {
        conPreferencias(PreferenciasDelCierre(true, 100000, 100000))
        val vm = vm()
        val corte = runBlocking { vm.closeSession(350050, "x", null) }!!
        coVerify { repo.closeSession(caja.id, 350050, "x") }
        assertNull(corte.cuenta)
        val esperadas = PreferenciasDelCierre(prendido = false, fondoCents = 100000, quedoCents = null)
        assertEquals(esperadas, vm.preferenciasDelCierre.value)
        assertEquals(esperadas, PreferenciasDelCierre.fromJson(guardado[llave]))
    }

    @Test
    fun `cierre fallido no toca las preferencias`() {
        val antes = PreferenciasDelCierre(true, 100000, 100000)
        conPreferencias(antes)
        coEvery { repo.closeSession(any(), any(), any()) } returns null
        val vm = vm()
        assertNull(runBlocking { vm.closeSession(350050, null, 50000) })
        assertEquals(antes, vm.preferenciasDelCierre.value)
        assertEquals(antes, PreferenciasDelCierre.fromJson(guardado[llave]))
    }

    @Test
    fun `no alcanza guarda lo contado como lo que quedo`() {
        val vm = vm()
        runBlocking { vm.closeSession(85025, null, 100000) }
        val p = vm.preferenciasDelCierre.value
        assertEquals(85025, p.quedoCents)
        assertEquals(100000, p.fondoCents)
        assertEquals(p, PreferenciasDelCierre.fromJson(guardado[llave]))
    }

    @Test
    fun `abrir caja no toca las preferencias`() {
        val antes = PreferenciasDelCierre(true, 100000, 100000)
        conPreferencias(antes)
        val vm = vm()
        vm.openSession(100000)
        vm.esperarSuTrabajo()
        assertEquals(antes, vm.preferenciasDelCierre.value)
        assertEquals(antes, PreferenciasDelCierre.fromJson(guardado[llave]))
    }

    @Test
    fun `fondo en cero retira todo`() {
        val vm = vm()
        runBlocking { vm.closeSession(350050, null, 0) }
        coVerify { repo.closeSession(caja.id, 350050, CierreConFondo.notaDelCierre(null, CuentaDelCierre(350050, 0))) }
        assertEquals(0, vm.preferenciasDelCierre.value.quedoCents)
        assertEquals(0, PreferenciasDelCierre.fromJson(guardado[llave]).quedoCents)
    }

    @Test
    fun `caja que ya cerro otro aparato no toca las preferencias ni trae cuenta`() {
        val antes = PreferenciasDelCierre(false, 50000, 50000)
        conPreferencias(antes)
        coEvery { repo.closeSession(any(), any(), any()) } returns CierreDeLaCaja(caja.copy(status = "CLOSED"), true)
        val vm = vm()
        val corte = runBlocking { vm.closeSession(350050, null, 100000) }!!
        assertTrue(corte.yaLaHabiaCerradoOtroAparato)
        assertNull(corte.cuenta)
        assertEquals(antes, vm.preferenciasDelCierre.value)
        assertEquals(antes, PreferenciasDelCierre.fromJson(guardado[llave]))
    }

    @Test
    fun `si la cola no guarda el cierre las preferencias quedan igual`() {
        val antes = PreferenciasDelCierre(true, 100000, 100000)
        conPreferencias(antes)
        coEvery { repo.closeSession(any(), any(), any()) } throws CashDrawerRepository.CierreNoGuardado()
        val vm = vm()
        assertNull(runBlocking { vm.closeSession(350050, null, 50000) })
        assertEquals(antes, vm.preferenciasDelCierre.value)
        assertEquals(antes, PreferenciasDelCierre.fromJson(guardado[llave]))
    }

    @Test
    fun `si el aparato no puede guardar las preferencias el cierre bueno sigue siendo bueno`() {
        every { storage.guardarTexto(any(), any()) } throws RuntimeException("keystore")
        val vm = vm()
        val corte = runBlocking { vm.closeSession(350050, null, 100000) }
        assertEquals(CuentaDelCierre(350050, 100000), corte?.cuenta)
        assertNull(vm.errorMessage.value)
    }

    @Test
    fun `cierre rechazado por el servidor no trae cuenta ni toca las preferencias`() {
        val antes = PreferenciasDelCierre(false, 50000, 50000)
        conPreferencias(antes)
        every { repo.cierreRechazado(caja.id) } returns true
        val vm = vm()
        val corte = runBlocking { vm.closeSession(350050, null, 100000) }!!
        assertNull(corte.cuenta)
        assertEquals(antes, vm.preferenciasDelCierre.value)
        assertEquals(antes, PreferenciasDelCierre.fromJson(guardado[llave]))
        every { repo.cierreRechazado(caja.id) } returns false
        assertFalse(vm.cierreRechazado(caja.id))
        every { repo.cierreRechazado(caja.id) } returns true
        assertTrue(vm.cierreRechazado(caja.id))
    }

    @Test
    fun `si el repositorio reusa un cierre anterior con otro conteo no hay cuenta ni preferencias`() {
        val antes = PreferenciasDelCierre(false, 50000, 50000)
        conPreferencias(antes)
        val anterior = CuentaDelCierre(100000, 100000)
        coEvery { repo.closeSession(any(), any(), any()) } returns CierreDeLaCaja(
            caja.copy(status = "CLOSED", actualAmountCents = 100000, closingNote = CierreConFondo.notaDelCierre(null, anterior)), false,
        )
        val vm = vm()
        val corte = runBlocking { vm.closeSession(350050, null, 100000) }!!
        assertNull(corte.cuenta)
        assertEquals(antes, vm.preferenciasDelCierre.value)
        assertEquals(antes, PreferenciasDelCierre.fromJson(guardado[llave]))
    }

    @Test
    fun `cierre rechazado con el interruptor apagado no borra lo recordado`() {
        val antes = PreferenciasDelCierre(true, 100000, 100000, "caja-previa")
        conPreferencias(antes)
        every { repo.cierreRechazado(caja.id) } returns true
        val vm = vm()
        runBlocking { vm.closeSession(350050, "x", null) }
        assertEquals(antes, vm.preferenciasDelCierre.value)
        assertEquals(antes, PreferenciasDelCierre.fromJson(guardado[llave]))
    }

    @Test
    fun `cierre bueno con fondo recuerda de que caja salio`() {
        val vm = vm()
        runBlocking { vm.closeSession(350050, null, 100000) }
        assertEquals(caja.id, vm.preferenciasDelCierre.value.quedoDeLaCaja)
        assertEquals(caja.id, PreferenciasDelCierre.fromJson(guardado[llave]).quedoDeLaCaja)
        assertEquals(100000, vm.recordatorioDeApertura())
    }

    @Test
    fun `cierre bueno sin fondo olvida lo que quedo y de que caja`() {
        conPreferencias(PreferenciasDelCierre(true, 100000, 100000, "caja-previa"))
        val vm = vm()
        runBlocking { vm.closeSession(350050, null, null) }
        assertEquals(PreferenciasDelCierre(false, 100000, null, null), PreferenciasDelCierre.fromJson(guardado[llave]))
    }

    @Test
    fun `el recordatorio se descarta y se borra si su caja se rechazo despues`() {
        val vm = vm()
        runBlocking { vm.closeSession(350050, null, 100000) }
        every { repo.cierreRechazado(caja.id) } returns true
        assertNull(vm.recordatorioDeApertura())
        val p = PreferenciasDelCierre.fromJson(guardado[llave])
        assertNull(p.quedoCents)
        assertNull(p.quedoDeLaCaja)
        assertEquals(100000, p.fondoCents)
    }

    @Test
    fun `el recordatorio se descarta si la caja la cerro otro aparato o sola`() {
        conPreferencias(PreferenciasDelCierre(true, 100000, 100000, "caja-previa"))
        every { repo.laCerroOtroAparato("caja-previa") } returns true
        val vm = vm()
        assertNull(vm.recordatorioDeApertura())
        assertNull(PreferenciasDelCierre.fromJson(guardado[llave]).quedoCents)
        conPreferencias(PreferenciasDelCierre(true, 100000, 100000, "caja-sola"))
        every { repo.seCerroSola("caja-sola") } returns true
        val vm2 = vm()
        assertNull(vm2.recordatorioDeApertura())
    }

    @Test
    fun `puede retirar usa la regla de Retirar`() {
        lista = true; conPermiso = false; rol = "MANAGER"
        assertFalse(vm().puedeRetirarAhora())
        lista = false; rol = ROLES_RETIRAR.first()
        assertTrue(vm().puedeRetirarAhora())
    }

    @Test
    fun `las dos pantallas capturan la cuenta al cerrar y la borran en el historial`() {
        val pantalla = java.io.File("src/main/java/com/avoqado/pos/cashdrawer/presentation/CashDrawerScreen.kt").readText()
        fun veces(texto: String) = Regex(Regex.escape(texto)).findAll(pantalla).count()
        assertEquals(2, veces("reportCuenta = corte.cuenta"))
        assertEquals(2, veces("reportPuedeRetirar = viewModel.puedeRetirarAhora()"))
        // En el historial: la cuenta y el permiso se limpian junto con el id de la caja tocada.
        val tocadas = Regex("reportId = session\\.id\\s+reportCuenta = null\\s+reportPuedeRetirar = true").findAll(pantalla).count()
        assertEquals(2, tocadas)
        assertFalse(pantalla.contains("puedeRetirar = viewModel.puedeRetirarAhora()"))
    }
}
