package com.avoqado.pos.cashdrawer.presentation

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.cashdrawer.VENUE_ID
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.ComprobanteDeRetiro
import com.avoqado.pos.cashdrawer.data.ComprobantesDeRetiroPorImprimir
import com.avoqado.pos.cashdrawer.data.ResultadoDelRetiro
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventType
import com.avoqado.pos.cashdrawer.esperarSuTrabajo
import com.avoqado.pos.cashdrawer.llamadaFalsa
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.OverrideResult
import com.avoqado.pos.core.data.network.PermissionOverrideRepository
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.dactilar.DedoAPin
import com.avoqado.pos.dactilar.DedoDePrueba
import com.avoqado.pos.dactilar.DelDedo
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.tpvsettings.data.TerminalNavigationSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.Collections

/**
 * Task 11 del retiro con gerente: lo que ven el cajero y el gerente, y el papel. El repositorio, el teclado, la impresora y el
 * almacén de comprobantes son falsos (salvo en la recuperación, que usa el almacén real); el ViewModel es el de verdad.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CashDrawerRetiroFlujoTest {

    @get:Rule val main = MainDispatcherRule(UnconfinedTestDispatcher())
    @get:Rule val temporal = TemporaryFolder()

    // MARK: - Andamio

    private var nombre = "Ana"
    private var rol = "CASHIER"
    private var conPermiso = false
    private var pinActivo = true
    private var hayRed = true

    private val storage = mockk<SecureStorage>(relaxed = true).also {
        every { it.venueId } returns VENUE_ID
        every { it.userFirstName } answers { nombre }
        every { it.userLastName } returns "Ruiz"
        every { it.userRole } answers { rol }
        every { it.nombreDelPuesto } returns "Encargado"
        every { it.listaDePermisosVigente } returns true
    }
    private val roles = mockk<RoleManager>(relaxed = true).also {
        every { it.hasVenuePermission(any(), any()) } returns true
        every { it.hasVenuePermission(PERMISO_RETIRAR) } answers { conPermiso }
        every { it.role } answers { rol }
    }
    private val ajustes = mockk<TpvSettingsRepository>(relaxed = true).also {
        every { it.managerPinOverrideEnabled } answers { MutableStateFlow(pinActivo) }
        every { it.terminalNavigation } returns MutableStateFlow(TerminalNavigationSettings(terminalName = "Caja 1"))
    }
    private val red = mockk<ConnectivityMonitor>(relaxed = true).also { every { it.isOnline() } answers { hayRed } }
    private val override = mockk<PermissionOverrideRepository>()
    private val store = mockk<ComprobantesDeRetiroPorImprimir>(relaxed = true).also {
        coEvery { it.pendientes(any()) } returns emptyList()
    }

    private val papeles: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private var impresora: SavedPrinter? = SavedPrinter(name = "Recibos", connectionType = "wifi", address = "10.0.0.9", port = 9100)
    private var impresoraFalla = false
    /** Sin impresora de recibos configurada, pero con la integrada del aparato (H10, caso B). */
    private var soloIntegrada = false
    /** Si está puesta, la impresora no termina hasta que la prueba la abra: así un toque llega mientras el papel sale. */
    @Volatile private var compuerta: CompletableDeferred<Unit>? = null
    private val printer = mockk<PrinterService>(relaxed = true).also {
        every { it.getDefaultPrinter(PrinterRole.RECEIPT) } answers { if (soloIntegrada) null else impresora }
        coEvery { it.getDefaultPrinterWithHardwareFallback(PrinterRole.RECEIPT) } answers { impresora }
        coEvery { it.sendPrintData(any(), any()) } coAnswers {
            compuerta?.await()
            if (impresoraFalla) throw IOException("sin papel")
            papeles += String(firstArg<ByteArray>(), Charsets.ISO_8859_1)
        }
    }

    private var resultado: ResultadoDelRetiro = ResultadoDelRetiro.Hecho(mockk(relaxed = true), "Daniel", confirmado = true)
    private val comprobanteEnviado = slot<ComprobanteDeRetiro>()
    private val repo = mockk<CashDrawerRepository>(relaxed = true).also {
        every { it.venueName } returns "Testarudo Cafe"
        every { it.retirosRechazados(any()) } returns emptySet()
        coEvery { it.addPayOut(any(), any(), any(), any(), capture(comprobanteEnviado)) } coAnswers { resultado }
    }

    private val pantallas = mutableListOf<CashDrawerViewModel>()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After fun fin() {
        pantallas.forEach { it.esperarSuTrabajo() }
        scope.cancel()
    }

    private fun vm(comprobantes: ComprobantesDeRetiroPorImprimir = store, dedoAPin: DedoAPin? = null) =
        CashDrawerViewModel(repo, printer, roles, ajustes, red, override, comprobantes, storage, dedoAPin).also { pantallas += it }

    private fun gerente() { conPermiso = true; rol = "MANAGER"; nombre = "Daniel" }

    private fun hoja(vm: CashDrawerViewModel): RetiroUi.Hoja =
        vm.retiro.value as? RetiroUi.Hoja ?: throw AssertionError("no se abrió la hoja: ${vm.retiro.value}")

    private fun esperar(que: String, cond: () -> Boolean) {
        val limite = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < limite) {
            if (cond()) return
            Thread.sleep(10)
        }
        fail(que)
    }

    private fun almacenReal() = ComprobantesDeRetiroPorImprimir(
        PreferenceDataStoreFactory.create(scope = scope, produceFile = { temporal.root.resolve("retiro_comprobantes.preferences_pb") }),
    )

    private fun comprobante(venueId: String, localId: String, hizo: String, concepto: String) = ComprobanteDeRetiro(
        venueId = venueId, localId = localId, venueName = "Testarudo Cafe", nombreDelAparato = "Caja 2",
        fechaTexto = "09/11/2026", horaTexto = "18:40", concepto = concepto, amountCents = 120_000,
        hizo = hizo, rolDeQuienHizo = "CASHIER", autorizadoPor = "Daniel",
    )

    // MARK: - El camino directo (quien tiene el permiso)

    @Test
    fun `el gerente retira sin PIN, con o sin red, y el papel dice que lo autorizó él mismo`() {
        gerente()
        for (conRed in listOf(true, false)) {
            hayRed = conRed
            papeles.clear()
            resultado = ResultadoDelRetiro.Hecho(mockk(relaxed = true), null, confirmado = conRed)
            val vm = vm()

            vm.tocarRetiro()
            val h = hoja(vm)
            assertFalse("el gerente no necesita PIN", h.conPin)
            vm.confirmarRetiro(500_000, "Bajada")

            coVerify { repo.addPayOut(500_000, "Bajada", h.localId, null, any()) }
            val c = comprobanteEnviado.captured
            assertEquals("Daniel Ruiz", c.hizo)
            assertEquals("lo autorizó él mismo", "Daniel Ruiz", c.autorizadoPor)
            assertEquals(h.localId, c.localId)
            assertEquals(VENUE_ID, c.venueId)
            assertEquals("Caja 1", c.nombreDelAparato)
            assertEquals(RetiroUi.Cerrado, vm.retiro.value)
            assertEquals(1, papeles.size)
            assertTrue("el puesto como lo llama el negocio (hz:2d212ea6:D3)", papeles[0].contains("Daniel Ruiz (Encargado)"))
            assertEquals(
                if (conRed) null else "Retiro registrado. Falta sincronizarlo: se envía solo, no lo repitas.",
                vm.avisoDelRetiro.value,
            )
        }
        coVerify(exactly = 0) { override.requestToken(any(), any(), any(), any()) }
    }

    @Test
    fun `el cajero sin red ve el aviso y no se abre nada`() {
        hayRed = false
        val vm = vm()

        vm.tocarRetiro()

        assertEquals(
            RetiroUi.Aviso("Sin conexión. Para retirar necesitas el PIN de un gerente, y eso requiere internet. El efectivo se queda en la caja."),
            vm.retiro.value,
        )
        vm.cerrarRetiro()
        assertEquals(RetiroUi.Cerrado, vm.retiro.value)
        coVerify(exactly = 0) { repo.addPayOut(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `con el PIN apagado ve que sólo un gerente puede`() {
        pinActivo = false
        val vm = vm()

        vm.tocarRetiro()

        assertEquals(
            RetiroUi.Aviso("Sólo un gerente puede retirar efectivo. Pídele que lo haga con su usuario, o que el dueño active el PIN de gerente en el panel."),
            vm.retiro.value,
        )
    }

    // MARK: - El camino con PIN (el cajero)

    @Test
    fun `el cajero confirma, el gerente teclea su PIN viendo el importe, se guarda con la autorización atada e imprime con su nombre`() {
        coEvery { override.requestToken(any(), any(), any(), any()) } returns OverrideResult.Granted("tok-1", "Daniel")
        val vm = vm()

        vm.tocarRetiro()
        val h = hoja(vm)
        assertTrue(h.conPin)
        vm.confirmarRetiro(500_000, "Bajada")

        val pin = vm.retiro.value as RetiroUi.PidiendoPin
        assertEquals("Retiro de $5,000.00 · Bajada", pin.etiqueta)
        coVerify(exactly = 0) { repo.addPayOut(any(), any(), any(), any(), any()) }

        val r = runBlocking { vm.teclearPinDelRetiro("1234") }

        assertTrue(r is OverrideResult.Granted)
        coVerify { override.requestToken(VENUE_ID, "1234", "cash-drawer:pay-out", "pay-out:${h.localId}:500000") }
        coVerify { repo.addPayOut(500_000, "Bajada", h.localId, "tok-1", any()) }
        assertEquals("Ana Ruiz", comprobanteEnviado.captured.hizo)
        assertEquals("Daniel", comprobanteEnviado.captured.autorizadoPor)
        assertEquals(RetiroUi.Cerrado, vm.retiro.value)
        assertEquals(1, papeles.size)
        assertTrue(papeles[0].contains("Daniel"))
        assertNull(vm.avisoDelRetiro.value)
    }

    /** hz:f6af617a:D1: un rollo de 58 mm en una impresora de 80; sin su margen el papel sale mocho de la izquierda. */
    @Test
    fun `el comprobante sale con el margen que el negocio le puso a su impresora`() {
        gerente()
        impresora = impresora!!.copy(paperWidthMm = 58, leftMarginChars = 5)
        val vm = vm()
        vm.tocarRetiro()
        vm.confirmarRetiro(500_000, "Bajada")
        esperar("no salió el papel") { papeles.isNotEmpty() }
        assertTrue(papeles.single().contains("\u001DL\u003C\u0000")) // GS L, 5 columnas de 12 puntos
    }

    @Test
    fun `PIN malo, el teclado lo dice y no se manda nada`() {
        coEvery { override.requestToken(any(), any(), any(), any()) } returns OverrideResult.WrongPin
        val vm = vm()
        vm.tocarRetiro()
        vm.confirmarRetiro(500_000, "Bajada")
        val pin = vm.retiro.value

        val r = runBlocking { vm.teclearPinDelRetiro("0000") }

        assertEquals(OverrideResult.WrongPin, r)
        assertEquals("el teclado sigue abierto", pin, vm.retiro.value)
        coVerify(exactly = 0) { repo.addPayOut(any(), any(), any(), any(), any()) }
        assertTrue(papeles.isEmpty())
    }

    @Test
    fun `el gerente cancela, la hoja sigue con lo escrito`() {
        val vm = vm()
        vm.tocarRetiro()
        val h = hoja(vm)
        vm.confirmarRetiro(500_000, "Bajada")

        vm.cancelarPin()

        assertEquals("vuelve la MISMA hoja (mismo retiro)", h, vm.retiro.value)
        coVerify(exactly = 0) { repo.addPayOut(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { override.requestToken(any(), any(), any(), any()) }
    }

    @Test
    fun `si cancelan mientras viaja el PIN, no se manda nada`() {
        val vm = vm()
        coEvery { override.requestToken(any(), any(), any(), any()) } coAnswers {
            vm.cancelarPin() // el gerente se arrepintió con el PIN en camino
            OverrideResult.Granted("tok-1", "Daniel")
        }
        vm.tocarRetiro()
        vm.confirmarRetiro(500_000, "Bajada")

        runBlocking { vm.teclearPinDelRetiro("1234") }

        coVerify(exactly = 0) { repo.addPayOut(any(), any(), any(), any(), any()) }
        assertTrue(vm.retiro.value is RetiroUi.Hoja)
    }

    @Test
    fun `cambiar el importe pide PIN otra vez con la llave nueva`() {
        coEvery { override.requestToken(any(), any(), any(), any()) } returns OverrideResult.Granted("tok-2", "Daniel")
        val vm = vm()
        vm.tocarRetiro()
        val h = hoja(vm)
        vm.confirmarRetiro(500_000, "Bajada")
        vm.cancelarPin()

        vm.confirmarRetiro(600_000, "Bajada")

        assertEquals("Retiro de $6,000.00 · Bajada", (vm.retiro.value as RetiroUi.PidiendoPin).etiqueta)
        runBlocking { vm.teclearPinDelRetiro("1234") }
        coVerify(exactly = 1) { override.requestToken(any(), any(), any(), any()) }
        coVerify { override.requestToken(VENUE_ID, "1234", PERMISO_RETIRAR, "pay-out:${h.localId}:600000") }
        coVerify { repo.addPayOut(600_000, "Bajada", h.localId, "tok-2", any()) }
    }

    @Test
    fun `rechazado tras el PIN, volver a confirmar pide PIN otra vez`() {
        coEvery { override.requestToken(any(), any(), any(), any()) } returns OverrideResult.Granted("tok-1", "Daniel")
        resultado = ResultadoDelRetiro.Rechazado("La autorización ya no es válida.")
        val vm = vm()
        vm.tocarRetiro()
        val h = hoja(vm)
        vm.confirmarRetiro(500_000, "Bajada")
        runBlocking { vm.teclearPinDelRetiro("1234") }

        vm.confirmarRetiro(500_000, "Bajada")

        assertTrue("con PIN siempre se vuelve a pedir", vm.retiro.value is RetiroUi.PidiendoPin)
        assertEquals(h.localId, (vm.retiro.value as RetiroUi.PidiendoPin).hoja.localId)
    }

    @Test
    fun `doble toque en Confirmar = un teclado, un envío`() {
        coEvery { override.requestToken(any(), any(), any(), any()) } returns OverrideResult.Granted("tok-1", "Daniel")
        val vm = vm()
        vm.tocarRetiro()

        vm.confirmarRetiro(500_000, "Bajada")
        val primero = vm.retiro.value
        vm.confirmarRetiro(500_000, "Bajada")

        assertEquals("un solo teclado", primero, vm.retiro.value)
        runBlocking { vm.teclearPinDelRetiro("1234") }
        runBlocking { vm.teclearPinDelRetiro("1234") }
        coVerify(exactly = 1) { override.requestToken(any(), any(), any(), any()) }
        coVerify(exactly = 1) { repo.addPayOut(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `doble toque en Confirmar del gerente con el envío en camino = un envío`() {
        gerente()
        val enCamino = CompletableDeferred<Unit>()
        coEvery { repo.addPayOut(any(), any(), any(), any(), any()) } coAnswers { enCamino.await(); resultado }
        val vm = vm()
        vm.tocarRetiro()

        vm.confirmarRetiro(500_000, "Bajada")
        assertEquals("ocupada mientras se registra", true, (vm.retiro.value as RetiroUi.Hoja).ocupado)
        vm.confirmarRetiro(500_000, "Bajada")
        vm.cerrarRetiro()
        assertTrue("ocupada no se cierra", vm.retiro.value is RetiroUi.Hoja)
        enCamino.complete(Unit)

        esperar("no terminó el retiro") { vm.retiro.value == RetiroUi.Cerrado }
        coVerify(exactly = 1) { repo.addPayOut(any(), any(), any(), any(), any()) }
        assertEquals(1, papeles.size)
    }

    @Test
    fun `se cae la red después del PIN, queda registrado, se avisa en tono normal e imprime`() {
        coEvery { override.requestToken(any(), any(), any(), any()) } returns OverrideResult.Granted("tok-1", "Daniel")
        resultado = ResultadoDelRetiro.Hecho(mockk(relaxed = true), null, confirmado = false)
        val vm = vm()
        vm.tocarRetiro()
        val h = hoja(vm)
        vm.confirmarRetiro(500_000, "Bajada")

        runBlocking { vm.teclearPinDelRetiro("1234") }

        assertEquals(RetiroUi.Cerrado, vm.retiro.value)
        assertEquals("Retiro registrado. Falta sincronizarlo: se envía solo, no lo repitas.", vm.avisoDelRetiro.value)
        assertEquals(1, papeles.size)
        assertTrue("el nombre del teclado, aunque el servidor no contestó", papeles[0].contains("Daniel"))
        coVerify { store.marcarImpreso(match { it.localId == h.localId }, any()) }
        vm.descartarAvisoDelRetiro()
        assertNull(vm.avisoDelRetiro.value)
    }

    /** hz:ae1ef5f1:D1: con la impresora lenta, la hoja se cerraba y la cajera no sabía si el retiro había quedado hasta que saliera el papel. */
    @Test
    fun `el aviso de guardado no espera al papel, y si el papel falla se agrega`() {
        gerente()
        resultado = ResultadoDelRetiro.Hecho(mockk(relaxed = true), null, confirmado = false)
        val papel = CompletableDeferred<Unit>().also { compuerta = it }
        val vm = vm()
        vm.tocarRetiro()
        vm.confirmarRetiro(500_000, "Bajada")

        val conElPapelSaliendo = vm.avisoDelRetiro.value
        impresoraFalla = true
        papel.complete(Unit)

        assertEquals("Retiro registrado. Falta sincronizarlo: se envía solo, no lo repitas.", conElPapelSaliendo)
        esperar("no dijo que el papel falló") {
            vm.avisoDelRetiro.value == "Retiro registrado. Falta sincronizarlo: se envía solo, no lo repitas.\n\n" +
                "El retiro quedó registrado, pero no se imprimió el comprobante."
        }
    }

    /**
     * hz:ae1ef5f1:D1 (auditoría r1 #1): sin WiFi se callan a la vez Avoqado y la impresora. El papel de un retiro VIEJO que vuelve a fallar
     * no puede tapar «Falta sincronizarlo…» del que se acaba de hacer: va debajo, y una sola vez aunque al entrar a Caja se intente dos.
     */
    @Test
    fun `el papel viejo que falla no tapa el aviso del retiro nuevo`() {
        val real = almacenReal()
        runBlocking { real.anotar(comprobante(VENUE_ID, "loc-viejo", hizo = "Beatriz Luna", concepto = "Bajada vieja")) }
        val papel = CompletableDeferred<Unit>().also { compuerta = it }
        impresoraFalla = true
        gerente()
        resultado = ResultadoDelRetiro.Hecho(mockk(relaxed = true), null, confirmado = false)
        val vm = vm(real)
        vm.alEntrar()

        vm.tocarRetiro()
        vm.confirmarRetiro(500_000, "Bajada")
        esperar("no dijo que se subirá") { vm.avisoDelRetiro.value != null }
        papel.complete(Unit)
        vm.esperarSuTrabajo()

        assertEquals(
            "Retiro registrado. Falta sincronizarlo: se envía solo, no lo repitas.\n\n" +
                "No salió el papel del retiro de \$1,200.00 de las 18:40 (Bajada vieja). Revisa la impresora: se vuelve a intentar al entrar a Caja.\n\n" +
                "El retiro quedó registrado, pero no se imprimió el comprobante.",
            vm.avisoDelRetiro.value,
        )
    }

    @Test
    fun `el servidor lo rechaza al momento, no se imprime y se dice`() {
        gerente()
        resultado = ResultadoDelRetiro.Rechazado("Permission 'cash-drawer:pay-out' required")
        val vm = vm()
        vm.tocarRetiro()
        val h = hoja(vm)

        vm.confirmarRetiro(500_000, "Bajada")

        val despues = vm.retiro.value as RetiroUi.Hoja
        assertEquals(h.localId, despues.localId)
        assertFalse(despues.ocupado)
        val error = despues.error ?: throw AssertionError("sin error en la hoja")
        assertTrue(error, error.startsWith("No se registró el retiro: "))
        assertFalse("el texto técnico del servidor no llega a la pantalla: $error", error.contains("Permission '"))
        assertTrue(papeles.isEmpty())
        coVerify(exactly = 0) { store.quitar(any(), any()) }
        coVerify(exactly = 0) { store.marcarImpreso(any(), any()) }
    }

    @Test
    fun `el VM pasa el comprobante con los datos de antes de enviar`() {
        coEvery { repo.addPayOut(any(), any(), any(), any(), capture(comprobanteEnviado)) } coAnswers {
            nombre = "Beatriz" // otra persona entra mientras viaja el retiro
            resultado
        }
        gerente()
        nombre = "Ana"
        val vm = vm()
        vm.tocarRetiro()

        vm.confirmarRetiro(500_000, "Bajada")

        assertEquals("Ana Ruiz", comprobanteEnviado.captured.hizo)
        assertEquals(1, papeles.size)
        assertTrue(papeles[0].contains("Ana Ruiz"))
        assertFalse(papeles[0].contains("Beatriz"))
    }

    /** H10: el comprobante sólo se quita cuando el papel salió. Sin impresora o con error, se queda para la siguiente entrada a Caja. */
    @Test
    fun `el comprobante deja de estar pendiente sólo si salió el papel`() {
        gerente()
        val vm = vm()
        vm.tocarRetiro()
        val bien = hoja(vm).localId
        vm.confirmarRetiro(500_000, "Bajada")
        coVerifyOrder {
            printer.sendPrintData(any(), any())
            store.marcarImpreso(match { it.localId == bien }, any())
        }
        assertNull(vm.avisoDelRetiro.value)

        impresoraFalla = true
        vm.tocarRetiro()
        val falla = hoja(vm).localId
        vm.confirmarRetiro(500_000, "Bajada")
        coVerify(exactly = 0) { store.marcarImpreso(match { it.localId == falla }, any()) }
        assertEquals("El retiro quedó registrado, pero no se imprimió el comprobante.", vm.avisoDelRetiro.value)
        vm.descartarAvisoDelRetiro()

        impresora = null
        vm.tocarRetiro()
        val sinImpresora = hoja(vm).localId
        vm.confirmarRetiro(500_000, "Bajada")
        coVerify(exactly = 0) { store.marcarImpreso(match { it.localId == sinImpresora }, any()) }
        assertEquals("El retiro quedó registrado, pero no hay impresora de tickets en esta caja.", vm.avisoDelRetiro.value)
    }

    /** H10: el papel que no salió (impresora apagada) sale al volver a Caja con la impresora buena, como REIMPRESIÓN, y entonces se quita. */
    @Test
    fun `si la impresora falla el comprobante se queda y al volver a Caja sale como REIMPRESION`() {
        val real = almacenReal()
        coEvery { repo.addPayOut(any(), any(), any(), any(), capture(comprobanteEnviado)) } coAnswers {
            real.anotar(comprobanteEnviado.captured) // el repositorio de verdad lo anota antes de mandar
            resultado
        }
        gerente()
        impresoraFalla = true
        val vm = vm(real)
        vm.tocarRetiro()
        val id = hoja(vm).localId
        vm.confirmarRetiro(500_000, "Bajada")
        vm.esperarSuTrabajo()

        assertEquals("El retiro quedó registrado, pero no se imprimió el comprobante.", vm.avisoDelRetiro.value)
        assertTrue(papeles.isEmpty())
        runBlocking { assertEquals("el comprobante se perdió", listOf(id), real.pendientes(VENUE_ID).map { it.localId }) }

        impresoraFalla = false
        vm.descartarAvisoDelRetiro()
        vm.alEntrar()
        esperar("no salió el papel pendiente") { papeles.isNotEmpty() }
        vm.esperarSuTrabajo()

        assertEquals(1, papeles.size)
        assertTrue(papeles[0].contains("REIMPRESI"))
        assertTrue(papeles[0].contains("Daniel Ruiz"))
        runBlocking { assertTrue(real.pendientes(VENUE_ID).isEmpty()) }
        assertNull(vm.avisoDelRetiro.value)
    }

    /**
     * hz:45c542ef:D5: en una caja sin impresora la cajera se fue sin tocar «Entendido» y, horas después, al volver a Caja le salía
     * otra vez «El retiro quedó registrado…» y creía que se había registrado otro retiro. El aviso de una visita no sale en la
     * siguiente, y reintentar el papel sin impresora no vuelve a avisar: ya se le dijo al hacerlo. El papel sigue pendiente.
     */
    @Test
    fun `al volver a Caja sin impresora no sale otra vez el aviso de un retiro viejo`() {
        val real = almacenReal()
        coEvery { repo.addPayOut(any(), any(), any(), any(), capture(comprobanteEnviado)) } coAnswers {
            real.anotar(comprobanteEnviado.captured)
            resultado
        }
        gerente()
        impresora = null
        val vm = vm(real)
        vm.tocarRetiro()
        val id = hoja(vm).localId
        vm.confirmarRetiro(500_000, "Bajada")
        vm.esperarSuTrabajo()
        assertEquals("El retiro quedó registrado, pero no hay impresora de tickets en esta caja.", vm.avisoDelRetiro.value)

        // Se fue a otra pantalla sin tocar «Entendido» y volvió a Caja.
        vm.alEntrar()
        vm.esperarSuTrabajo()

        assertNull(vm.avisoDelRetiro.value)
        runBlocking { assertEquals("el papel sigue pendiente", listOf(id), real.pendientes(VENUE_ID).map { it.localId }) }
    }

    /** hz:45c542ef:D5: si hay impresora y el papel viejo vuelve a fallar al entrar, el aviso dice CUÁL retiro, no «quedó registrado». */
    @Test
    fun `al volver a Caja con la impresora fallando el aviso nombra el retiro viejo`() {
        val real = almacenReal()
        runBlocking { real.anotar(comprobante(VENUE_ID, "loc-viejo", hizo = "Beatriz Luna", concepto = "Bajada vieja")) }
        impresoraFalla = true
        val vm = vm(real)

        vm.alEntrar()
        esperar("no salió el aviso") { vm.avisoDelRetiro.value != null }
        vm.esperarSuTrabajo()

        assertEquals(
            "No salió el papel del retiro de \$1,200.00 de las 18:40 (Bajada vieja). Revisa la impresora: se vuelve a intentar al entrar a Caja.",
            vm.avisoDelRetiro.value,
        )
    }

    /** H10 (caso B): sin impresora de recibos configurada, sale por la integrada del aparato, como los demás recibos. */
    @Test
    fun `sin impresora de recibos configurada usa la integrada del aparato`() {
        gerente()
        soloIntegrada = true
        val vm = vm()
        vm.tocarRetiro()
        val id = hoja(vm).localId

        vm.confirmarRetiro(500_000, "Bajada")

        assertEquals(1, papeles.size)
        assertNull(vm.avisoDelRetiro.value)
        coVerify { store.marcarImpreso(match { it.localId == id }, any()) }
    }

    /** H9: un comprobante cuyo retiro quedó RECHAZADO en la cola no se imprime al entrar a Caja: se quita. */
    @Test
    fun `al abrir Caja no imprime el comprobante de un retiro rechazado y lo quita`() {
        val real = almacenReal()
        runBlocking {
            real.anotar(comprobante(VENUE_ID, "loc-rechazado", hizo = "Beatriz Luna", concepto = "Bajada"))
            real.anotar(comprobante(VENUE_ID, "loc-bueno", hizo = "Beatriz Luna", concepto = "Proveedor"))
        }
        every { repo.retirosRechazados(VENUE_ID) } returns setOf("loc-rechazado")

        val vm = vm(real)
        esperar("no salió el papel del retiro bueno") { papeles.isNotEmpty() }
        vm.esperarSuTrabajo()

        assertEquals("sólo el del retiro que sí se hizo", 1, papeles.size)
        assertTrue(papeles[0].contains("Proveedor"))
        runBlocking { assertTrue(real.pendientes(VENUE_ID).isEmpty()) }
    }

    /**
     * Re-revisión (Importante 1), de punta a punta con el repositorio de verdad: el papel quedó pendiente, el replay recibe un 403,
     * el cajero toca «Ya lo vi» y vuelve a Caja con una impresora que sí funciona ⇒ no sale ningún papel.
     */
    @Test
    fun `un retiro rechazado por el replay y descartado no imprime su papel al volver a Caja`() {
        val real = almacenReal()
        val dao = com.avoqado.pos.cashdrawer.FakeCashDrawerDao().apply {
            runBlocking { insertSession(com.avoqado.pos.cashdrawer.sesionLocal("srv-1", openedAt = com.avoqado.pos.cashdrawer.haceMinutos(60))) }
        }
        var payOut: Pair<Int, String>? = null // null = sin red
        val cliente = mockk<okhttp3.OkHttpClient> {
            every { newCall(any()) } answers {
                val peticion = firstArg<okhttp3.Request>()
                llamadaFalsa {
                    every { execute() } answers {
                        val r = payOut?.takeIf { peticion.url.encodedPath.endsWith("/pay-out") } ?: throw IOException("sin red")
                        okhttp3.Response.Builder().request(peticion).protocol(okhttp3.Protocol.HTTP_1_1).code(r.first).message("x")
                            .body(r.second.toResponseBody()).build()
                    }
                }
            }
        }
        val cajon = CashDrawerRepository(
            dao, com.avoqado.pos.cashdrawer.cashDrawerSecureStorageConCola(), cliente, com.avoqado.pos.cashdrawer.sinCobrosEnCola(),
            com.avoqado.pos.cashdrawer.conectividadDePrueba(), database = null, comprobantes = real,
        )
        runBlocking {
            cajon.addPayOut(120_000, "Bajada", "loc-1", "tok-1", comprobante(VENUE_ID, "loc-1", hizo = "Ana Ruiz", concepto = "Bajada"))
            payOut = 403 to """{"message":"La autorización ya no es válida."}"""
            cajon.reproducirPendientes()
            cajon.descartarRechazada(cajon.operacionesRechazadas().single().localKey)
        }

        val vm = CashDrawerViewModel(cajon, printer, roles, ajustes, red, override, real, storage).also { pantallas += it }
        vm.esperarSuTrabajo()

        assertTrue("salió el papel de un retiro rechazado: $papeles", papeles.isEmpty())
        runBlocking { assertTrue(real.pendientes(VENUE_ID).isEmpty()) }
    }

    /** Re-revisión (Menor 2): con la impresora fallando, la recuperación para en el primer papel; los demás esperan a la siguiente entrada. */
    @Test
    fun `si el primer papel pendiente no sale, no se intentan los demas`() {
        val real = almacenReal()
        runBlocking {
            listOf("loc-a", "loc-b", "loc-c").forEach { real.anotar(comprobante(VENUE_ID, it, hizo = "Beatriz Luna", concepto = "Bajada")) }
        }
        impresoraFalla = true

        val vm = vm(real)
        vm.esperarSuTrabajo()

        coVerify(exactly = 1) { printer.sendPrintData(any(), any()) }
        // hz:45c542ef:D5: el papel viejo que no sale nombra SU retiro, nunca «quedó registrado» (sonaba a uno nuevo).
        assertEquals(
            "No salió el papel del retiro de \$1,200.00 de las 18:40 (Bajada). Revisa la impresora: se vuelve a intentar al entrar a Caja.",
            vm.avisoDelRetiro.value,
        )
        runBlocking { assertEquals("los tres se quedan", 3, real.pendientes(VENUE_ID).size) }
    }

    /** H11: un retiro ya registrado nunca vuelve a una hoja editable, aunque algo truene después (aquí, la impresora). */
    @Test
    fun `si algo truena después de Hecho, la hoja no vuelve`() {
        gerente()
        every { printer.getDefaultPrinter(PrinterRole.RECEIPT) } throws IllegalStateException("servicio de impresión caído")
        coEvery { printer.getDefaultPrinterWithHardwareFallback(PrinterRole.RECEIPT) } throws IllegalStateException("servicio de impresión caído")
        val vm = vm()
        vm.tocarRetiro()

        vm.confirmarRetiro(500_000, "Bajada")

        assertEquals(RetiroUi.Cerrado, vm.retiro.value)
        assertEquals("El retiro quedó registrado, pero no se imprimió el comprobante.", vm.avisoDelRetiro.value)
        coVerify(exactly = 1) { repo.addPayOut(any(), any(), any(), any(), any()) }
    }

    /** H3 (B): la hoja se abrió con el permiso y, mientras estaba abierta, llegó la lista vigente que se lo quita. */
    @Test
    fun `si le quitan el permiso con la hoja abierta, confirmar ya no va directo`() {
        gerente()
        for (conRed in listOf(true, false)) {
            conPermiso = true
            hayRed = true
            val vm = vm()
            vm.tocarRetiro()
            assertFalse(hoja(vm).conPin)

            conPermiso = false // llegó la lista vigente
            hayRed = conRed
            vm.confirmarRetiro(500_000, "Bajada")

            if (conRed) {
                val p = vm.retiro.value as? RetiroUi.PidiendoPin ?: throw AssertionError("esperaba el teclado del gerente: ${vm.retiro.value}")
                assertEquals("Retiro de $5,000.00 · Bajada", p.etiqueta)
                assertTrue(p.hoja.conPin)
            } else {
                assertEquals(
                    RetiroUi.Aviso("Sin conexión. Para retirar necesitas el PIN de un gerente, y eso requiere internet. El efectivo se queda en la caja."),
                    vm.retiro.value,
                )
            }
        }
        coVerify(exactly = 0) { repo.addPayOut(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `al abrir Caja imprime lo que quedó pendiente con SUS datos y la leyenda REIMPRESIÓN, y nunca el de otro venue`() {
        val real = almacenReal()
        runBlocking {
            real.anotar(comprobante(VENUE_ID, "loc-viejo", hizo = "Beatriz Luna", concepto = "Bajada vieja"))
            real.anotar(comprobante("venue-otro", "loc-ajeno", hizo = "Otro Negocio", concepto = "Ajeno"))
        }

        val vm = vm(real)
        vm.alEntrar() // la pantalla también entra al abrirse: el papel no puede salir dos veces

        esperar("no salió el papel pendiente") { papeles.isNotEmpty() }
        vm.esperarSuTrabajo()
        assertEquals("un papel, una vez", 1, papeles.size)
        val papel = papeles[0]
        assertTrue(papel.contains("REIMPRESI"))
        assertTrue("con SUS datos, no los de la sesión", papel.contains("Beatriz Luna") && papel.contains("Bajada vieja"))
        assertFalse(papel.contains("Ana Ruiz"))
        runBlocking {
            assertTrue(real.pendientes(VENUE_ID).isEmpty())
            assertEquals("el de otro negocio se queda", 1, real.pendientes("venue-otro").size)
        }
    }

    // MARK: - Reimprimir un retiro (La Galeterie, 27-nov)

    private fun movimiento(id: String, tipo: CashDrawerEventType = CashDrawerEventType.PAY_OUT) = CashDrawerEventEntity(
        id = id, sessionId = "caja-1", venueId = VENUE_ID, type = tipo.name, amountCents = 300_000, note = "Bajada",
        staffId = "staff-luis", staffName = "Luis Garcia", createdAt = 1_795_000_000_000L,
    )

    /** Un retiro hecho aquí: imprime su papel y lo deja guardado en el almacén real. Devuelve su id local. */
    private fun retiroImpreso(real: ComprobantesDeRetiroPorImprimir): Pair<CashDrawerViewModel, String> {
        coEvery { repo.addPayOut(any(), any(), any(), any(), capture(comprobanteEnviado)) } coAnswers {
            real.anotar(comprobanteEnviado.captured)
            resultado
        }
        gerente()
        val vm = vm(real)
        vm.tocarRetiro()
        val id = hoja(vm).localId
        vm.confirmarRetiro(300_000, "Bajada")
        vm.esperarSuTrabajo()
        assertEquals(1, papeles.size)
        return vm to id
    }

    @Test
    fun `reimprimir saca el mismo papel guardado, con quien lo autorizo y la leyenda REIMPRESION`() {
        val real = almacenReal()
        val (vm, id) = retiroImpreso(real)

        vm.reimprimirRetiro(movimiento(id))
        esperar("no salió la reimpresión") { papeles.size == 2 }
        vm.esperarSuTrabajo()

        val papel = papeles[1]
        assertTrue(papel.contains("REIMPRESI"))
        assertTrue("el autorizador guardado", papel.contains("Autorizado por") && papel.contains("Daniel Ruiz"))
        assertTrue("la caja donde se hizo", papel.contains("Caja 1"))
        assertTrue(vm.retiroReimpreso.value)
        assertNull(vm.avisoDelRetiro.value)
        runBlocking { assertTrue("no vuelve a salir solo al entrar a Caja", real.pendientes(VENUE_ID).isEmpty()) }
    }

    @Test
    fun `reimprimir encuentra el papel con el id que le dio el servidor`() {
        val real = almacenReal()
        val (vm, id) = retiroImpreso(real)
        runBlocking { real.ligarAlServidor(VENUE_ID, id, "srv-retiro-1") } // la fila de Caja ya se llama como en el servidor

        vm.reimprimirRetiro(movimiento("srv-retiro-1"))
        esperar("no salió la reimpresión") { papeles.size == 2 }

        assertTrue("usó el papel guardado", papeles[1].contains("Caja 1") && papeles[1].contains("Daniel Ruiz"))
    }

    @Test
    fun `sin papel guardado se arma con el movimiento y no inventa quien lo autorizo`() {
        val real = almacenReal()
        val vm = vm(real)

        vm.reimprimirRetiro(movimiento("srv-de-otra-caja"))
        esperar("no salió la reimpresión") { papeles.size == 1 }

        val papel = papeles[0]
        assertTrue(papel.contains("REIMPRESI"))
        assertTrue(papel.contains("Luis Garcia") && papel.contains("Bajada") && papel.contains("3,000.00"))
        assertFalse("no se inventa", papel.contains("Autorizado por"))
        runBlocking { assertTrue("no deja nada pendiente", real.pendientes(VENUE_ID).isEmpty()) }
    }

    @Test
    fun `doble toque en Reimprimir saca un solo papel, y sólo los retiros se reimprimen`() {
        val real = almacenReal()
        val vm = vm(real)
        // El papel no termina hasta abrir la compuerta: el segundo toque llega con el primero todavía imprimiendo,
        // sin depender de qué tan rápido corra la máquina (antes fallaba a veces con la suite completa en paralelo).
        compuerta = CompletableDeferred()

        vm.reimprimirRetiro(movimiento("srv-1"))
        vm.reimprimirRetiro(movimiento("srv-1"))
        vm.reimprimirRetiro(movimiento("srv-2", CashDrawerEventType.PAY_IN))
        compuerta?.complete(Unit)
        esperar("no salió la reimpresión") { papeles.isNotEmpty() }
        vm.esperarSuTrabajo()

        assertEquals(1, papeles.size)
        assertFalse(vm.reimprimiendoRetiro.value)
    }

    @Test
    fun `si la reimpresion no sale se dice, sin festejar`() {
        val vm = vm(almacenReal())
        impresora = null
        vm.reimprimirRetiro(movimiento("srv-1"))
        esperar("sin aviso") { vm.avisoDelRetiro.value != null }
        assertEquals("No se pudo reimprimir el retiro: no hay impresora de tickets en esta caja.", vm.avisoDelRetiro.value)

        vm.descartarAvisoDelRetiro()
        impresora = SavedPrinter(name = "Recibos", connectionType = "wifi", address = "10.0.0.9", port = 9100)
        impresoraFalla = true
        vm.reimprimirRetiro(movimiento("srv-1"))
        esperar("sin aviso") { vm.avisoDelRetiro.value != null }
        assertEquals("No se pudo reimprimir el retiro. Revisa la impresora y vuelve a intentarlo.", vm.avisoDelRetiro.value)
        assertFalse(vm.retiroReimpreso.value)
    }

    // MARK: - El dedo en «Autorizar retiro» (hz:45c542ef:D1)

    private val dedo = DedoDePrueba(VENUE_ID)
    private val suMensaje = "No pude usar tu huella: escribe tu PIN"

    /** El cajero confirma un retiro de $5,000.00 y el gerente pone su dedo (y, si es «Primera vez», teclea [pin]). */
    private fun autorizarCon(pin: String, d: DelDedo, contesta: OverrideResult): Pair<CashDrawerViewModel, OverrideResult> {
        coEvery { override.requestToken(any(), any(), any(), any(), any()) } returns contesta
        val vm = vm(dedoAPin = dedo.dedoAPin)
        vm.tocarRetiro()
        vm.confirmarRetiro(500_000, "Bajada")
        return vm to runBlocking { vm.teclearPinDelRetiro(pin, d) }
    }

    @Test
    fun `PrimeraVez con el PIN de otra persona entra esa persona y no guarda`() {
        val (_, r) = autorizarCon("5555", dedo.primeraVez(), OverrideResult.Granted("tok-1", "Otra persona", "sv-otra"))

        assertTrue(r is OverrideResult.Granted)
        coVerify { override.requestToken(VENUE_ID, "5555", "cash-drawer:pay-out", any(), null) }   // lo tecleado va sin huella
        coVerify { repo.addPayOut(500_000, "Bajada", any(), "tok-1", any()) }
        assertNull(dedo.guardado())
    }

    @Test
    fun `PrimeraVez con su PIN guarda`() {
        autorizarCon("1234", dedo.primeraVez(), OverrideResult.Granted("tok-1", "Persona", "sv-1"))

        assertEquals("1234", dedo.guardado())
    }

    /** El aviso sale sin esperar la lista de la sucursal (que aquí no contesta nunca), y el retiro no sale. */
    @Test
    fun `MandarPin con HUELLA_PIN_VIEJO quita de la cajita y avisa`() {
        val mandar = dedo.conPinGuardado("4321")

        val (vm, r) = autorizarCon(mandar.pin, mandar, OverrideResult.Failed(suMensaje, DedoAPin.HUELLA_PIN_VIEJO))

        assertEquals(OverrideResult.Failed(suMensaje, DedoAPin.HUELLA_PIN_VIEJO), r)
        assertTrue("el teclado sigue abierto", vm.retiro.value is RetiroUi.PidiendoPin)
        dedo.esperarQueSeQuite()
        coVerify(timeout = 5_000) { dedo.sinc.pedirAhora(VENUE_ID, true) }
        coVerify(exactly = 0) { repo.addPayOut(any(), any(), any(), any(), any()) }
        dedo.soltarLaLista()
    }

    @Test
    fun `401, 403, 429 y sin red no tocan la cajita`() {
        val mandar = dedo.conPinGuardado("4321")
        for (fallo in listOf(
            OverrideResult.WrongPin,
            OverrideResult.Insufficient,
            OverrideResult.TooManyAttempts,
            OverrideResult.Failed("Sin conexión"),
        )) {
            assertEquals(fallo, autorizarCon(mandar.pin, mandar, fallo).second)
        }

        assertEquals("4321", dedo.guardado())
        coVerify(exactly = 0) { dedo.sinc.pedirAhora(any(), any()) }
    }

    @Test
    fun `MandarPin manda la huella con su revisión, sin dedo el retiro pide el PIN como hoy`() {
        coEvery { override.requestToken(any(), any(), any(), any(), any()) } returns OverrideResult.Granted("tok-1", "Daniel", "sv-9")
        val vm = vm(dedoAPin = dedo.dedoAPin)
        vm.tocarRetiro()
        val h = hoja(vm)
        vm.confirmarRetiro(500_000, "Bajada")
        val mandar = dedo.conPinGuardado("1234")

        runBlocking { vm.teclearPinDelRetiro(mandar.pin, mandar) }

        coVerify { override.requestToken(VENUE_ID, "1234", "cash-drawer:pay-out", "pay-out:${h.localId}:500000", dedo.suHuella) }
        val vm2 = vm()
        vm2.tocarRetiro()
        val h2 = hoja(vm2)
        vm2.confirmarRetiro(600_000, "Otra")
        runBlocking { vm2.teclearPinDelRetiro("1234") }
        coVerify { override.requestToken(VENUE_ID, "1234", "cash-drawer:pay-out", "pay-out:${h2.localId}:600000", null) }
    }
}
