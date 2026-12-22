package com.avoqado.pos.cashdrawer.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.cashdrawer.AlmacenDelCierre
import com.avoqado.pos.cashdrawer.FakeCashDrawerDao
import com.avoqado.pos.cashdrawer.LlamadaCapturada
import com.avoqado.pos.cashdrawer.VENUE_ID
import com.avoqado.pos.cashdrawer.clienteDelCierre
import com.avoqado.pos.cashdrawer.conectividadDePrueba
import com.avoqado.pos.cashdrawer.esperarSuTrabajo
import com.avoqado.pos.cashdrawer.eventoJson
import com.avoqado.pos.cashdrawer.haceMinutos
import com.avoqado.pos.cashdrawer.isoDe
import com.avoqado.pos.cashdrawer.sesionJson
import com.avoqado.pos.cashdrawer.sesionLocal
import com.avoqado.pos.cashdrawer.sinCobrosEnCola
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.ComprobantesDeRetiroPorImprimir
import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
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
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import com.avoqado.pos.cashdrawer.data.CajaYaCerrada
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Ronda 5 de la Task 14 (Codex llave r4 #3, #5 y #6; hz:de3ca3e4:D1): el corte de una caja sale de UNA fuente. La hoja que se abre
 * al cerrar, el detalle, la tarjeta del historial y el papel leen lo mismo, con el repositorio de verdad (no un doble).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CashDrawerCorteDeUnaFuenteTest {

    @get:Rule val main = MainDispatcherRule(UnconfinedTestDispatcher())

    private val caja = "cmsrvcajabarra000000000001"
    private val dao = FakeCashDrawerDao()
    private val almacen = AlmacenDelCierre()
    private val llamadas = mutableListOf<LlamadaCapturada>()
    private val rutas = mutableMapOf<String, Pair<Int, String>>()
    private val repo = CashDrawerRepository(
        dao = dao, secureStorage = almacen.st, client = clienteDelCierre(llamadas) { rutas }, pendingCashSales = sinCobrosEnCola(),
        conectividad = conectividadDePrueba(),
    )

    private val ajustes = mockk<TpvSettingsRepository>(relaxed = true).also {
        every { it.managerPinOverrideEnabled } returns MutableStateFlow(true)
        every { it.terminalNavigation } returns MutableStateFlow(TerminalNavigationSettings(terminalName = "Caja 1"))
    }
    private val storage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns VENUE_ID }
    private val red = mockk<ConnectivityMonitor>(relaxed = true).also {
        every { it.isConnected } returns MutableStateFlow(false)
        every { it.isServerReachable } returns MutableStateFlow(false)
    }
    private val papeles = mutableListOf<String>()
    private val impresora = mockk<PrinterService>(relaxed = true).also {
        every { it.getDefaultPrinter(PrinterRole.RECEIPT) } returns SavedPrinter(name = "Recibos", connectionType = "wifi", address = "10.0.0.9", port = 9100)
        coEvery { it.sendPrintData(any(), any()) } coAnswers { papeles += String(firstArg<ByteArray>(), Charsets.ISO_8859_1) }
    }
    private val pantallas = mutableListOf<CashDrawerViewModel>()
    private val colectores = mutableListOf<CoroutineScope>()

    private fun vm() = CashDrawerViewModel(
        repo, impresora, mockk<RoleManager>(relaxed = true), ajustes,
        red, mockk<PermissionOverrideRepository>(relaxed = true),
        mockk<ComprobantesDeRetiroPorImprimir>(relaxed = true), storage,
    ).also { pantallas += it; it.esperarSuTrabajo() }

    @After fun fin() {
        colectores.forEach { it.cancel() }
        pantallas.forEach { it.esperarSuTrabajo() }
    }

    private val ningunaAbierta = 200 to """{"success":true,"data":null}"""

    private fun reintentoCorto() =
        200 to """{"success":true,"data":{"sessionId":"$caja","status":"CLOSED","closedAt":"${isoDe(haceMinutos(1))}","reintento":true}}"""

    private fun yaCerrada() = 409 to """
        {"success":false,"code":"CAJA_YA_CERRADA","message":"Esta caja ya se cerró en otro aparato o desde el panel",
         "corte":{"sessionId":"$caja","closedAt":"${isoDe(haceMinutos(3))}","cierreAutomatico":false}}
    """.trimIndent()

    /** El corte OFICIAL: el GERENTE la cerró en otro aparato con $550 contados; el servidor conoce una entrada de $50 que aquí no. */
    private fun historialOficial() = 200 to """{"success":true,"sessions":[{
        "id":"$caja","venueId":"$VENUE_ID","deviceName":"Otra caja","status":"CLOSED",
        "openedByStaffId":"staff-1","openedByName":"Ana Ruiz","openedAt":"${isoDe(haceMinutos(120))}","startingAmount":500.00,
        "closedByStaffId":"staff-2","closedByName":"Gerente","closedAt":"${isoDe(haceMinutos(5))}",
        "actualAmount":550.00,"overShort":0,"closingNote":null,
        "events":[${eventoJson("srv-entrada-1", "PAY_IN", "50.00", localId = "otro-aparato-1", createdAt = haceMinutos(60))}]}]}"""

    /** La CAJERA abre «Cerrar caja» con su caja abierta y el servidor sano. */
    private fun pantallaConLaCajaAbierta(): CashDrawerViewModel {
        dao.insertSessionBlocking(sesionLocal(caja, openedAt = haceMinutos(120), startingAmountCents = 50_000))
        rutas["/cash-drawer/current"] = 200 to sesionJson(caja, openedAt = haceMinutos(120), startingAmount = 500.00)
        val vm = vm()
        assertEquals(caja, vm.currentSession.value?.id)
        vm.abrirHojaDeCierre()
        rutas["/cash-drawer/current"] = ningunaAbierta
        return vm
    }

    private fun FakeCashDrawerDao.insertSessionBlocking(s: com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity) = runBlocking { insertSession(s) }

    /** Todo lo que la pantalla vio del corte, en orden (el corte es vivo: cambia solo). */
    private class LoQueVe {
        private val vistos = mutableListOf<CashDrawerRepository.CorteDeLaCaja?>()
        fun ver(c: CashDrawerRepository.CorteDeLaCaja?) = synchronized(vistos) { vistos += c }
        /** Copia: el corte se emite desde el hilo de la sincronización. */
        fun todos(): List<CashDrawerRepository.CorteDeLaCaja?> = synchronized(vistos) { vistos.toList() }
        fun ultimo() = todos().last()

        /** Lo último que llegó a la pantalla cuando cumple [listo]; la sincronización emite desde su hilo y puede ir un paso atrás. */
        fun cuando(listo: (CashDrawerRepository.CorteDeLaCaja) -> Boolean): CashDrawerRepository.CorteDeLaCaja {
            val hasta = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < hasta) {
                todos().lastOrNull()?.takeIf(listo)?.let { return it }
                Thread.sleep(10)
            }
            error("la pantalla nunca llegó: ${todos()}")
        }
    }

    private fun loQueVe(vm: CashDrawerViewModel, id: String): LoQueVe {
        val vistos = LoQueVe()
        // Como la pantalla: un colector que siempre recibe lo último. Uno de prueba con su propio reloj deja en su fila (sin correr) lo
        // que llega desde el hilo de la sincronización.
        val alcance = CoroutineScope(Dispatchers.Unconfined)
        colectores += alcance
        alcance.launch { vm.corte(id).collect { vistos.ver(it) } }
        return vistos
    }

    /** r4 #3: el 200 corto del reintento sacó el cierre de la cola, pero el corte oficial no ha llegado: «por confirmar», también al salir. */
    @Test
    fun `r5 el 200 corto al salir de la hoja sigue por confirmar`() {
        val vm = pantallaConLaCajaAbierta()
        rutas["/cash-drawer/close"] = reintentoCorto()

        val cerrada = runBlocking { vm.closeSession(48_000, null) }!!
        val corte = runBlocking { vm.corte(cerrada.sessionId).first() }!!

        assertTrue("el servidor contestó: no es la red", vm.confirmadoConServidor.value)
        assertTrue("la cola ya no tiene el cierre", almacen.laCola().none { it.kind == "CLOSE" })
        assertTrue("la hoja que se abre al cerrar dice «por confirmar»", corte.estado.porConfirmar)
        assertEquals(48_000, corte.caja.actualAmountCents)

        // Sale y vuelve a entrar; el historial no contesta.
        vm.alEntrar()
        vm.esperarSuTrabajo()
        assertTrue("el detalle sigue por confirmar", runBlocking { vm.corte(caja).first() }!!.estado.porConfirmar)
        assertTrue("la tarjeta también", runBlocking { vm.historial().first() }.single { it.caja.id == caja }.estado.porConfirmar)

        vm.printCorte(caja, tenders = emptyList(), venueName = "Un negocio")
        vm.esperarSuTrabajo()
        val papel = papeles.singleOrNull() ?: error("sin papel: ${vm.printCorteResult.value}")
        assertFalse("el papel no acusa sobrante: $papel", papel.contains("Sobrante"))
    }

    /**
     * r4 #5: la CAJERA mira «Corte de caja» tras cerrar sin red; vuelve la red y llega el 409. Sale el aviso, y el corte en pantalla
     * ya no trae su conteo: nunca se ve la marca junto a la cifra descartada.
     */
    @Test
    fun `r5 un 409 con el corte abierto avisa y el corte ya viene corregido`() {
        val vm = pantallaConLaCajaAbierta()

        val cerrada = runBlocking { vm.closeSession(48_000, null) }!! // sin red: no hay ruta de /close
        val vistos = loQueVe(vm, cerrada.sessionId)
        assertEquals(48_000, vistos.ultimo()!!.caja.actualAmountCents)
        assertTrue(vistos.ultimo()!!.estado.porConfirmar)

        rutas["/cash-drawer/close"] = yaCerrada()
        vm.alEntrar()
        vm.esperarSuTrabajo()

        assertEquals(MENSAJE_CAJA_YA_CERRADA, vm.errorMessage.value)
        val ultimo = vistos.cuando { it.estado.textoSinConteo == CorteTicketBuilder.SIN_CONTEO_CERRO_OTRO }
        assertNull("el corte en pantalla ya no trae su conteo", ultimo.caja.actualAmountCents)
        assertTrue("sin el corte oficial sigue por confirmar", ultimo.estado.porConfirmar)
        assertEquals(CorteTicketBuilder.SIN_CONTEO_CERRO_OTRO, ultimo.estado.textoSinConteo)
        assertTrue(
            "nunca se vio la marca con la cifra descartada: ${vistos.todos()}",
            vistos.todos().filterNotNull().none { it.estado.textoSinConteo == CorteTicketBuilder.SIN_CONTEO_CERRO_OTRO && it.caja.actualAmountCents != null },
        )
    }

    /**
     * D6 (hz:7790b122:D6, 1 de 4 en el CI): una relectura del corte que lee la fila ($480) justo antes de que el 409 la deje sin
     * conteo, y las marcas justo después, pintaba «Sin conteo: la cerró otro aparato» junto con los $480. El escritor deja la fila
     * antes que las marcas; el lector lee las marcas antes que la fila. Aquí el 409 «se escribe» entre las dos lecturas.
     */
    @Test
    fun `d6 el 409 escrito a media lectura no junta la marca con la cifra descartada`() {
        val almacenD6 = AlmacenDelCierre()
        var escribirElCierreAlLeerLaFila = false
        val daoD6 = object : FakeCashDrawerDao() {
            override suspend fun getSession(sessionId: String): com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity? {
                val leida = super.getSession(sessionId)
                if (escribirElCierreAlLeerLaFila && leida != null) {
                    escribirElCierreAlLeerLaFila = false
                    // Lo que hace cerradaSinFirmar, en su orden: la fila sin conteo y después la marca.
                    sessions[sessionId] = leida.copy(actualAmountCents = null, overShortCents = null)
                    almacenD6.yaCerradas = Json.encodeToString(ListSerializer(CajaYaCerrada.serializer()), listOf(CajaYaCerrada(sessionId, haceMinutos(0))))
                }
                return leida
            }
        }
        daoD6.insertSessionBlocking(
            sesionLocal(caja, openedAt = haceMinutos(120), startingAmountCents = 50_000, status = "CLOSED")
                .copy(closedAt = haceMinutos(1), actualAmountCents = 48_000),
        )
        val repoD6 = CashDrawerRepository(
            dao = daoD6, secureStorage = almacenD6.st, client = clienteDelCierre(mutableListOf()) { emptyMap() },
            pendingCashSales = sinCobrosEnCola(), conectividad = conectividadDePrueba(),
        )

        escribirElCierreAlLeerLaFila = true
        val aMedias = runBlocking { repoD6.corteDe(caja) }!!
        assertFalse(
            "la marca salió junto con la cifra descartada: $aMedias",
            aMedias.estado.textoSinConteo == CorteTicketBuilder.SIN_CONTEO_CERRO_OTRO && aMedias.caja.actualAmountCents != null,
        )

        val despues = runBlocking { repoD6.corteDe(caja) }!!
        assertEquals(CorteTicketBuilder.SIN_CONTEO_CERRO_OTRO, despues.estado.textoSinConteo)
        assertNull(despues.caja.actualAmountCents)
    }

    /**
     * r4 #6: el corte oficial llega mientras la CAJERA sigue en «Corte de caja». La pantalla cambia sola al oficial, con SUS
     * movimientos, y el papel sale igual: $550 contados contra $550 esperados, sin el «Sobrante $50.00» que salía al mezclar.
     */
    @Test
    fun `r5 imprimir tras llegar el oficial usa su conteo y sus movimientos sin mezclar`() {
        val vm = pantallaConLaCajaAbierta()
        val cerrada = runBlocking { vm.closeSession(50_000, null) }!! // sin red
        val vistos = loQueVe(vm, cerrada.sessionId)

        rutas["/cash-drawer/close"] = yaCerrada()
        rutas["/cash-drawer/history"] = historialOficial()
        vm.alEntrar()
        vm.esperarSuTrabajo()

        // La sincronización escribe la caja y DESPUÉS sus movimientos (el DAO falso no tiene transacción): la pantalla puede ver un
        // paso intermedio. Se espera al corte oficial ya con sus movimientos; lo que no puede pasar nunca lo cuida el papel de abajo.
        val oficial = vistos.cuando { !it.estado.porConfirmar && it.movimientos.any { m -> m.id == "srv-entrada-1" } }
        assertEquals("la pantalla cambió sola al conteo oficial", 55_000, oficial.caja.actualAmountCents)
        assertTrue("con sus movimientos", oficial.movimientos.any { it.id == "srv-entrada-1" })
        assertFalse("ya no está por confirmar", oficial.estado.porConfirmar)
        assertEquals("Tu conteo no se guardó: la cerró otro aparato.", oficial.estado.conteoNoGuardado)

        vm.printCorte(caja, tenders = emptyList(), venueName = "Un negocio")
        vm.esperarSuTrabajo()

        val papel = papeles.singleOrNull() ?: error("sin papel: ${vm.printCorteResult.value}")
        assertTrue(papel, papel.contains("Conteo real"))
        assertTrue(papel, papel.contains("550.00"))
        assertTrue(papel, papel.contains("Tu conteo no se guard"))
        assertFalse("sin mezclar: no inventa un sobrante con los movimientos viejos: $papel", papel.contains("Sobrante"))
        assertFalse(papel, papel.contains("Faltante"))
    }

    /**
     * Codex llave r5 #5: la CAJERA entra a Caja con `/current` caído («Sin conexión» en la caja abierta), cuenta $480 y el SERVIDOR
     * acepta el cierre con su corte completo. El detalle, la tarjeta y el papel salen confirmados («Faltante $20.00»), no «Sin
     * conexión» ni «Diferencia por confirmar» por aquella consulta vieja.
     */
    @Test
    fun `r6 5 un cierre aceptado con el 200 completo sale confirmado aunque antes fallara current`() {
        dao.insertSessionBlocking(sesionLocal(caja, openedAt = haceMinutos(120), startingAmountCents = 50_000))
        val vm = vm() // sin ruta de /current: la consulta falla
        assertFalse("la caja abierta se ve sin confirmar", vm.confirmadoConServidor.value)
        assertEquals(caja, vm.currentSession.value?.id)
        vm.abrirHojaDeCierre()
        rutas["/cash-drawer/close"] = 200 to """{"success":true,"data":{
            "id":"$caja","venueId":"$VENUE_ID","deviceName":"Sunmi D3","status":"CLOSED",
            "openedByStaffId":"staff-1","openedByName":"Ana Ruiz","openedAt":"${isoDe(haceMinutos(120))}","startingAmount":500.00,
            "closedByStaffId":"staff-1","closedByName":"Ana Ruiz","closedAt":"${isoDe(haceMinutos(1))}",
            "actualAmount":480.00,"overShort":-20.00,"closingNote":null,"events":[]}}"""

        val cerrada = runBlocking { vm.closeSession(48_000, null) }!!

        val detalle = runBlocking { vm.corte(cerrada.sessionId).first() }!!
        assertFalse("el detalle sale confirmado", detalle.estado.porConfirmar)
        assertFalse("la tarjeta también", runBlocking { vm.historial().first() }.single { it.caja.id == caja }.estado.porConfirmar)

        vm.printCorte(cerrada.sessionId, tenders = emptyList(), venueName = "Un negocio")
        vm.esperarSuTrabajo()
        val papel = papeles.singleOrNull() ?: error("sin papel: ${vm.printCorteResult.value}")
        assertFalse("el papel no dice sin conexión: $papel", papel.contains("SIN CONEXI"))
        assertFalse(papel, papel.contains("por confirmar"))
        assertTrue(papel, papel.contains("Faltante"))
    }

    /** W1 (prueba en la D3): con el 200 corto el corte oficial se pide en ese momento; sin volver a entrar a «Caja», queda confirmado. */
    @Test
    fun `r7 W1 el 200 corto pide el historial y el corte se confirma solo`() {
        val vm = pantallaConLaCajaAbierta()
        rutas["/cash-drawer/close"] = reintentoCorto()
        rutas["/cash-drawer/history"] = 200 to """{"success":true,"sessions":[{
            "id":"$caja","venueId":"$VENUE_ID","deviceName":"Sunmi D3","status":"CLOSED",
            "openedByStaffId":"staff-1","openedByName":"Ana Ruiz","openedAt":"${isoDe(haceMinutos(120))}","startingAmount":500.00,
            "closedByStaffId":"staff-1","closedByName":"Ana Ruiz","closedAt":"${isoDe(haceMinutos(1))}",
            "actualAmount":480.00,"overShort":-20.00,"closingNote":null,"events":[]}]}"""

        val cerrada = runBlocking { vm.closeSession(48_000, null) }!!

        val corte = runBlocking { vm.corte(cerrada.sessionId).first() }!!
        assertFalse("confirmado sin volver a entrar", corte.estado.porConfirmar)
        assertEquals(48_000, corte.caja.actualAmountCents)
        assertTrue("pidió el historial al recibir el 200 corto", llamadas.any { it.path.endsWith("/cash-drawer/history") })
    }
}
