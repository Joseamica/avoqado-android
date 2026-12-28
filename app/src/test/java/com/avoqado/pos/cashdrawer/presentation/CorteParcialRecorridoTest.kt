package com.avoqado.pos.cashdrawer.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.cashdrawer.VENUE_ID
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.ComprobantesDeRetiroPorImprimir
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.cashdrawer.esperarSuTrabajo
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.PermissionOverrideRepository
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.Collections

/**
 * 🔴 D7 (hz:ddfcd1d0:D7, Codex r3 #7): el recorrido completo de «Corte parcial» con el SERVIDOR colgado.
 *
 * **CAJERA** entra a Caja (la tablet le pregunta al SERVIDOR) → abre «Corte parcial» (otra pregunta) → toca «Imprimir corte»
 * (otra más) antes de que conteste → antes se formaban en fila: hasta tres topes seguidos antes de pedir el desglose. Ahora se
 * espera la que ya iba: si el SERVIDOR no contestó, no se pregunta otra vez y el papel lo dice; si contestó, se pregunta de
 * nuevo para que el papel traiga lo que entró mientras tanto (Codex r4 #2).
 *
 * El ViewModel es el de verdad; el repositorio y la impresora son falsos.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CorteParcialRecorridoTest {

    private val despachador = UnconfinedTestDispatcher()

    @get:Rule val main = MainDispatcherRule(despachador)

    private val ahora = System.currentTimeMillis()

    private val abierta = CashDrawerSessionEntity(
        id = "s1",
        venueId = VENUE_ID,
        deviceName = "Caja 1",
        openedByStaffId = "st1",
        openedByName = "Ana Ruiz",
        openedAt = ahora - 1_800_000,
        startingAmountCents = 50_000,
    )

    private val red = mockk<ConnectivityMonitor>(relaxed = true).also {
        every { it.isConnected } returns MutableStateFlow(true)
        every { it.isServerReachable } returns MutableStateFlow(true)
    }

    private val papeles: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val printer = mockk<PrinterService>(relaxed = true).also {
        every { it.getDefaultPrinter(PrinterRole.RECEIPT) } returns
            SavedPrinter(name = "Recibos", connectionType = "wifi", address = "10.0.0.9", port = 9100)
        coEvery { it.sendPrintData(any(), any()) } coAnswers { papeles += String(firstArg<ByteArray>(), Charsets.ISO_8859_1) }
    }

    private val repo = mockk<CashDrawerRepository>(relaxed = true).also {
        every { it.venueName } returns "Un negocio"
        coEvery { it.getEvents(any()) } returns emptyList()
        coEvery { it.getTenderBreakdown(any(), any()) } returns null
        coEvery { it.getEndOfDayDe(any()) } returns null
    }

    private val storage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns VENUE_ID }
    private val roles = mockk<RoleManager>(relaxed = true).also { every { it.hasVenuePermission(any(), any()) } returns true }

    private val pantallas = mutableListOf<CashDrawerViewModel>()

    @After fun fin() = pantallas.forEach { it.esperarSuTrabajo() }

    private fun vm() = CashDrawerViewModel(
        repo, printer, roles, mockk<TpvSettingsRepository>(relaxed = true), red, mockk<PermissionOverrideRepository>(),
        mockk<ComprobantesDeRetiroPorImprimir>(relaxed = true).also { coEvery { it.pendientes(any()) } returns emptyList() }, storage,
    ).also { pantallas += it }

    @Test
    fun `corte parcial tocado mientras se pregunta al entrar usa esa respuesta y no pregunta otra vez`() {
        val alEntrar = CompletableDeferred<Boolean>()
        coEvery { repo.syncFromApi(any()) } coAnswers { alEntrar.await() }
        val vm = vm() // al abrir Caja ya se le pregunta al SERVIDOR

        vm.printPartialCorte(abierta, emptyList())
        assertTrue("mientras el SERVIDOR no contesta todavía no hay papel", papeles.isEmpty())

        alEntrar.complete(false) // se venció el tope: el SERVIDOR no contestó

        assertEquals("un papel", 1, papeles.size)
        assertTrue("el papel dice que no se pudo confirmar", papeles[0].contains("SIN CONEXI"))
        coVerify(exactly = 1) { repo.syncFromApi(any()) }
    }

    @Test
    fun `entrar a Caja, abrir el parcial e imprimir con el servidor colgado es una sola pregunta`() {
        val alEntrar = CompletableDeferred<Boolean>()
        coEvery { repo.syncFromApi(any()) } coAnswers { alEntrar.await() }
        val vm = vm() // entrar a Caja

        vm.alEntrar() // abrir «Corte parcial»
        vm.printPartialCorte(abierta, emptyList()) // «Imprimir corte»
        alEntrar.complete(false)

        assertEquals("un papel", 1, papeles.size)
        assertTrue(papeles[0].contains("SIN CONEXI"))
        coVerify(exactly = 1) { repo.syncFromApi(any()) }
    }

    @Test
    fun `si la pregunta en camino si contesto, imprimir pregunta otra vez para traer lo que entro mientras`() {
        val alEntrar = CompletableDeferred<Boolean>()
        coEvery { repo.syncFromApi(any()) } coAnswers { alEntrar.await() }
        val vm = vm()

        vm.printPartialCorte(abierta, emptyList())
        alEntrar.complete(true)

        assertEquals("un papel", 1, papeles.size)
        assertFalse(papeles[0].contains("SIN CONEXI"))
        coVerify(exactly = 2) { repo.syncFromApi(any()) }
    }

    @Test
    fun `corte parcial tocado con la caja ya cargada pregunta otra vez y con respuesta no dice sin conexion`() {
        coEvery { repo.syncFromApi(any()) } returns true
        val vm = vm()

        vm.printPartialCorte(abierta, emptyList())

        assertEquals("un papel", 1, papeles.size)
        assertFalse("con respuesta del SERVIDOR no se marca sin conexión", papeles[0].contains("SIN CONEXI"))
        coVerify(exactly = 2) { repo.syncFromApi(any()) }
    }
}
