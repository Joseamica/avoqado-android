package com.avoqado.pos.inventory.waste

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.conUnaSolaSesion
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.RespuestaHttp
import com.avoqado.pos.inventory.data.model.StockItem
import com.avoqado.pos.inventory.waste.data.BloqueoDeMermaPorPlan
import com.avoqado.pos.inventory.waste.data.EstadoMerma
import com.avoqado.pos.inventory.waste.data.MotivoNoRegistrable
import com.avoqado.pos.inventory.waste.data.ProductoNoRegistrable
import com.avoqado.pos.inventory.waste.data.PendingWasteEntity
import com.avoqado.pos.inventory.waste.data.TransporteDeMerma
import com.avoqado.pos.inventory.waste.data.WasteCatalogEntity
import com.avoqado.pos.inventory.waste.data.WasteCatalogItem
import com.avoqado.pos.inventory.waste.data.WasteSyncCoordinator
import com.avoqado.pos.inventory.waste.domain.PinDeMerma
import com.avoqado.pos.inventory.waste.domain.WasteReason
import com.avoqado.pos.inventory.waste.presentation.AccesoDeMerma
import com.avoqado.pos.inventory.waste.presentation.ArticuloPreseleccionado
import com.avoqado.pos.inventory.waste.presentation.AvisoDeMerma
import com.avoqado.pos.inventory.waste.presentation.preseleccionDesdeInventario
import com.avoqado.pos.inventory.waste.presentation.EntradaDeMerma
import com.avoqado.pos.inventory.waste.presentation.LogWasteViewModel
import com.avoqado.pos.inventory.waste.presentation.debePublicarseElAviso
import com.avoqado.pos.inventory.waste.presentation.textoDeRechazos
import com.avoqado.pos.inventory.waste.presentation.entradaDeMerma
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.inventory.presentation.PriceLabelViewModel.AvisoImpresion
import com.avoqado.pos.inventory.waste.domain.TextosMerma
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.printing.data.ComprobanteDeMerma
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/**
 * La captura de una merma: lo que se puede confirmar, lo que se le dice al cajero, y que funcione
 * sin red. La cola corre el SQL real; el catálogo y el servidor son dobles.
 * Espejo exacto de `LogWasteViewModelTests.swift` de avoqado-ios.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LogWasteViewModelTest {

    @get:Rule
    val main = MainDispatcherRule()

    private companion object {
        const val VENUE = "venue-centro"
        const val YO = "yo"
        const val AHORA = 1_000_000_000_000L
        const val HORA = 3_600_000L

        fun articulo(nombre: String = "Aguacate", unidad: String = "KILOGRAM", actualizadoEn: Long = AHORA) =
            WasteCatalogEntity(VENUE, "RAW_MATERIAL", "rm-1", nombre, "AGU-01", unidad, actualizadoEn)
    }

    private val cola = ColaDeMermaSobreSqlite()
    private val conexion = MutableStateFlow(true)
    private val servidor = MutableStateFlow(true)
    private var enDisco: Set<String> = emptySet()
    private val almacen = mockk<SecureStorage> {
        every { venueId } returns VENUE
        every { userId } returns YO
        every { venuesConMermaBloqueada } answers { enDisco }
        every { venuesConMermaBloqueada = any() } answers { enDisco = firstArg() }
        every { userFirstName } returns "Ana"
        every { userLastName } returns "Pérez"
        every { venueDisplayName } returns "Testarudo"
        every { planSnapshot } returns null
        every { generacion } returns 1L
    }.conUnaSolaSesion()
    /** La impresora de recibos: apunta cada comprobante que le llega. */
    private val impresos = mutableListOf<ComprobanteDeMerma>()
    private var desenlaceDeImpresion: PrinterService.PrintOutcome = PrinterService.PrintOutcome.Printed(1)
    private val impresora = mockk<PrinterService> {
        coEvery { printWasteReceipt(any()) } answers { impresos += firstArg<ComprobanteDeMerma>(); desenlaceDeImpresion }
    }
    private val formato = mockk<VenueDateTimeFormatter> { every { formatDateTime(any<Long>()) } returns "23/09/2026 09:30" }
    private val red = mockk<ConnectivityMonitor> {
        every { isConnected } returns conexion
        every { isServerReachable } returns servidor
    }
    private val catalogo = CatalogoDeMermaFalso().apply { porVenue = mapOf(VENUE to listOf(articulo())) }

    /**
     * El servidor. El drenado sólo corre en las pruebas que arrancan el motor; en las demás la fila
     * se queda en disco, que es lo que se mira.
     */
    private var respuestaDelServidor = RespuestaHttp(201, """{"reportId":"r1","declared":"3","deducted":"3","unrecorded":"0"}""")
    /** Si trae algo, se contesta en orden (una por envío); si no, `respuestaDelServidor`. */
    private val respuestas = ArrayDeque<RespuestaHttp>()
    private var retrasoDelServidor = 0L

    /** Lo que le llegó al servidor, en orden. */
    private val enviadas = mutableListOf<PendingWasteEntity>()
    private val transporte = object : TransporteDeMerma {
        override suspend fun enviar(fila: PendingWasteEntity): RespuestaHttp {
            enviadas += fila
            if (retrasoDelServidor > 0) delay(retrasoDelServidor)
            return respuestas.removeFirstOrNull() ?: respuestaDelServidor
        }
        override suspend fun anular(fila: PendingWasteEntity, porStaffId: String) = RespuestaHttp(0, "")
    }
    private val bloqueo = BloqueoDeMermaPorPlan(almacen, red, catalogo)
    private val motor = WasteSyncCoordinator(cola, transporte, almacen, red, bloqueo).apply { reloj = { AHORA } }

    /** Cada apertura explícita del formulario tiene su número (como lo da la pantalla que lo abre). */
    private var aperturas = 0L
    private fun sigApertura() = ++aperturas

    private val productosDelMenu = MutableStateFlow<List<Product>>(emptyList())
    private val productos = mockk<ProductsRepository> {
        every { products } returns productosDelMenu
        coEvery { fetchProducts(any()) } returns Unit
    }

    private fun vm() = LogWasteViewModel(catalogo, motor, bloqueo, almacen, red, impresora, formato, productos).apply { reloj = { AHORA } }

    private fun LogWasteViewModel.capturar(cantidad: String = "3", motivo: WasteReason = WasteReason.SPOILED) {
        elegirArticulo(articulo())
        escribirCantidad(cantidad)
        elegirMotivo(motivo)
    }

    // MARK: - El formulario

    /** Sin artículo, sin una cantidad que el servidor acepte o sin motivo, no se puede confirmar. */
    @Test
    fun `el boton de confirmar solo se enciende con articulo, cantidad y motivo`() = runTest {
        val vm = vm()
        assertFalse(vm.estado.value.puedeConfirmar)
        vm.elegirArticulo(articulo())
        assertFalse(vm.estado.value.puedeConfirmar)
        vm.escribirCantidad("3")
        assertFalse(vm.estado.value.puedeConfirmar)
        vm.elegirMotivo(WasteReason.SPOILED)
        assertTrue(vm.estado.value.puedeConfirmar)
        vm.escribirCantidad("0")
        assertFalse(vm.estado.value.puedeConfirmar)
    }

    /** «Otro» exige nota — en la PANTALLA, no con un 422 permanente sobre una fila ya escrita. */
    @Test
    fun `con Otro, sin nota no se puede confirmar`() = runTest {
        val vm = vm()
        vm.capturar(motivo = WasteReason.OTHER)
        assertFalse(vm.estado.value.puedeConfirmar)
        vm.escribirNota("   ")
        assertFalse(vm.estado.value.puedeConfirmar)
        vm.escribirNota("se derramó al trasvasar")
        assertTrue(vm.estado.value.puedeConfirmar)
    }

    /**
     * 🔴 Spec §5: confirmación SIEMPRE, con el cuánto y el de qué. La cantidad se muestra como la
     * va a registrar el servidor: la coma del teclado ya convertida en punto (Review Focus 1).
     */
    @Test
    fun `la confirmacion dice cuanto y de que, como lo va a registrar el servidor`() = runTest {
        val vm = vm()
        vm.capturar(cantidad = "3,5")

        vm.pedirConfirmacion()

        assertEquals("Vas a registrar 3.5 kg de Aguacate como merma.", vm.estado.value.confirmacion)
    }

    /** La tecla que pasaría del tope del servidor no entra: la nota nunca se corta en silencio. */
    @Test
    fun `la nota que pasaria del tope del servidor no entra`() = runTest {
        val vm = vm()
        vm.escribirNota("x".repeat(280))
        vm.escribirNota("x".repeat(281))
        assertEquals(280, vm.estado.value.nota.length)
    }

    // MARK: - Registrar

    /**
     * 🔴 Un doble toque en «Confirmar» registra UNA merma. La escritura se detiene a propósito a
     * medio camino (como la de Room, que suspende): sin el candado, el segundo toque llegaría con
     * el formulario todavía lleno y escribiría otra fila.
     */
    @Test
    fun `un doble toque registra una sola merma`() = runTest {
        val vm = vm()
        vm.capturar()
        val puerta = CompletableDeferred<Unit>()
        cola.antesDeEncolar = { puerta.await() }

        vm.confirmar()
        vm.confirmar()
        puerta.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, cola.todas().size)
    }

    /**
     * Con red y el plan en regla, el aviso es el del spec — pero SÓLO cuando el servidor lo confirmó
     * (Codex r1): «registrada» es una afirmación sobre el servidor, no sobre el aparato.
     */
    @Test
    fun `con red el aviso es el del spec`() = runTest {
        motor.start(backgroundScope)
        runCurrent()
        val vm = vm()
        vm.capturar()

        vm.confirmar().join()

        assertEquals(AvisoDeMerma("¡Merma registrada!"), vm.estado.value.aviso)
        assertEquals(0, cola.todas().size)
        motor.stop()
    }

    /**
     * 🔴 Codex r1: con red, el artículo borrado o la unidad cambiada hacen que el servidor la
     * rechace. Antes el cajero ya había visto «¡Merma registrada!» y nada lo corregía. Ahora se
     * espera el desenlace, y si queda en revisión se DICE, con dónde verla.
     */
    @Test
    fun `con red, si el servidor la rechaza, el aviso no dice registrada`() = runTest {
        respuestaDelServidor = RespuestaHttp(422, """{"code":"UNIT_MISMATCH"}""")
        motor.start(backgroundScope)
        runCurrent()
        val vm = vm()
        vm.capturar()

        vm.confirmar().join()

        // 🔴 Codex r3: un rechazo NO es un aviso pasajero (y menos el verde de éxito): queda fijo en la pantalla.
        assertNull(vm.estado.value.aviso)
        assertEquals(listOf("Aguacate"), vm.estado.value.rechazos)
        assertEquals(EstadoMerma.NEEDS_REVIEW, cola.todas().single().estado)
    }

    /**
     * 🔴 Codex r3: un rechazo publicado podía taparlo, antes del siguiente dibujo, el éxito de la captura
     * siguiente — o borrarlo el temporizador del aviso anterior. El rechazo vive aparte, fijo, hasta que el
     * cajero lo ve; un éxito posterior no lo toca.
     */
    @Test
    fun `un rechazo queda fijo aunque despues llegue un exito, y solo se va al verlo`() = runTest {
        respuestas += RespuestaHttp(422, """{"code":"UNIT_MISMATCH"}""")
        motor.start(backgroundScope)
        runCurrent()
        val vm = vm()

        vm.capturar()
        vm.confirmar().join()
        vm.capturar()
        vm.confirmar().join()

        assertEquals(listOf("Aguacate"), vm.estado.value.rechazos)
        assertEquals(AvisoDeMerma("¡Merma registrada!"), vm.estado.value.aviso)

        vm.rechazosVistos()
        assertEquals(emptyList<String>(), vm.estado.value.rechazos)
    }

    /**
     * 🔴 Codex r4: el servidor tardó más que la espera del aviso (3 s): el cajero ya vio «Se está subiendo» y,
     * al llegar el rechazo, el letrero seguía vacío aunque siguiera en la pantalla. La captura se sigue hasta su
     * desenlace mientras la pantalla esté abierta.
     */
    @Test
    fun `un rechazo que llega despues del aviso tambien va al letrero`() = runTest {
        retrasoDelServidor = 4_000
        respuestaDelServidor = RespuestaHttp(422, """{"code":"UNIT_MISMATCH"}""")
        motor.start(backgroundScope)
        runCurrent()
        val vm = vm()
        vm.capturar()

        vm.confirmar().join()
        assertEquals(AvisoDeMerma("Merma guardada", "Se está subiendo."), vm.estado.value.aviso)
        assertEquals(emptyList<String>(), vm.estado.value.rechazos)

        advanceTimeBy(10_000)

        assertEquals(listOf("Aguacate"), vm.estado.value.rechazos)
    }

    /**
     * 🔴 Codex r5: el ViewModel vive con el menú «Más», no con el formulario. Al cerrar el formulario el
     * seguimiento se acaba: un desenlace que llega con la pantalla cerrada no se guarda para cuando se reabra.
     */
    @Test
    fun `al cerrar el formulario se deja de seguir la captura`() = runTest {
        retrasoDelServidor = 4_000
        respuestaDelServidor = RespuestaHttp(422, """{"code":"UNIT_MISMATCH"}""")
        motor.start(backgroundScope)
        runCurrent()
        val vm = vm()
        vm.capturar()

        vm.confirmar().join()
        vm.formularioCerrado()
        advanceTimeBy(10_000)

        assertEquals(EstadoMerma.NEEDS_REVIEW, cola.todas().single().estado)
        assertEquals(emptyList<String>(), vm.estado.value.rechazos)
    }

    /** Y si se cierra DURANTE la espera del aviso: nada arranca ni se publica después del cierre. */
    @Test
    fun `al cerrar el formulario durante la espera no queda nada para cuando se reabra`() = runTest {
        retrasoDelServidor = 4_000
        respuestaDelServidor = RespuestaHttp(422, """{"code":"UNIT_MISMATCH"}""")
        motor.start(backgroundScope)
        runCurrent()
        val vm = vm()
        vm.capturar()

        val confirmacion = vm.confirmar()
        advanceTimeBy(1_000)
        vm.formularioCerrado()
        confirmacion.join()
        advanceTimeBy(10_000)

        assertEquals(EstadoMerma.NEEDS_REVIEW, cola.todas().single().estado)
        assertNull(vm.estado.value.aviso)
        assertEquals(emptyList<String>(), vm.estado.value.rechazos)
    }

    /**
     * 🔴 Codex r6: cerrar y REABRIR dentro de la espera. La espera de la apertura anterior no publica ni arranca
     * seguimiento en la nueva: entre medio el cajero pudo descartar esa merma en «Mermas por subir».
     */
    @Test
    fun `al reabrir durante la espera, la captura de la apertura anterior no se sigue`() = runTest {
        retrasoDelServidor = 4_000
        respuestaDelServidor = RespuestaHttp(422, """{"code":"UNIT_MISMATCH"}""")
        motor.start(backgroundScope)
        runCurrent()
        val vm = vm()
        vm.capturar()

        val confirmacion = vm.confirmar()
        advanceTimeBy(1_000)
        vm.formularioCerrado()
        vm.alAbrir()
        confirmacion.join()
        advanceTimeBy(10_000)

        assertEquals(EstadoMerma.NEEDS_REVIEW, cola.todas().single().estado)
        assertNull(vm.estado.value.aviso)
        assertEquals(emptyList<String>(), vm.estado.value.rechazos)
    }

    /**
     * Y «Actualizar» del aviso de plan (llama a `alAbrir`) con el formulario abierto NO es otra apertura: el aviso
     * de la captura en curso sí llega.
     */
    @Test
    fun `actualizar durante la espera no se traga el aviso`() = runTest {
        retrasoDelServidor = 4_000
        motor.start(backgroundScope)
        runCurrent()
        val vm = vm()
        vm.capturar()

        val confirmacion = vm.confirmar()
        advanceTimeBy(1_000)
        vm.alAbrir()
        confirmacion.join()

        assertEquals(AvisoDeMerma("Merma guardada", "Se está subiendo."), vm.estado.value.aviso)
    }

    /** El texto del letrero: uno o varios, en buen español. */
    @Test
    fun `el letrero de rechazos dice cuales, en singular o plural`() {
        assertEquals(
            "No se pudo registrar «Aguacate»: revísala en «Mermas por subir».",
            textoDeRechazos(listOf("Aguacate")),
        )
        assertEquals(
            "No se pudieron registrar «Aguacate», «Leche»: revísalas en «Mermas por subir».",
            textoDeRechazos(listOf("Aguacate", "Leche")),
        )
    }

    /**
     * 🔴 Codex r3: el temporizador de un aviso viejo cerraba el nuevo. Cada aviso trae su identidad y sólo
     * lo cierra el que lo abrió.
     */
    @Test
    fun `el aviso solo lo cierra el que lo abrio`() = runTest {
        conexion.value = false
        val vm = vm()
        vm.capturar()
        vm.confirmar().join()
        val abierto = vm.estado.value.avisoId

        vm.avisoVisto(abierto - 1)
        assertEquals(AvisoDeMerma("Merma guardada", "Se subirá al recuperar la conexión."), vm.estado.value.aviso)

        vm.avisoVisto(abierto)
        assertNull(vm.estado.value.aviso)
    }

    /**
     * 🔴 Codex r2: se confirman A y B seguidas y cada una espera su desenlace; el aviso de A (más vieja) podía
     * llegar al final y tapar el de B. Sólo se publica el aviso de la ÚLTIMA captura (los rechazos no van por
     * aquí: tienen su letrero fijo).
     */
    @Test
    fun `solo el aviso de la ultima captura se publica`() {
        assertTrue(debePublicarseElAviso(turno = 2, ultimo = 2))
        assertFalse(debePublicarseElAviso(turno = 1, ultimo = 2))
    }

    /** Con red pero sin respuesta a tiempo: está en el aparato y va en camino, y así se dice. */
    @Test
    fun `con red pero sin respuesta a tiempo, dice que se esta subiendo`() = runTest {
        val vm = vm()
        vm.capturar()

        vm.confirmar().join()

        assertEquals(AvisoDeMerma("Merma guardada", "Se está subiendo."), vm.estado.value.aviso)
        assertEquals(EstadoMerma.PENDING, cola.todas().single().estado)
    }

    // MARK: - Comprobante impreso (nunca automático)

    /** Registrar NO imprime: el comprobante lo pide el cajero. Lo que sale es lo capturado, con quién y a qué hora del negocio. */
    @Test
    fun `tras registrar se puede imprimir el comprobante, y registrar no imprime solo`() = runTest {
        motor.start(backgroundScope)
        runCurrent()
        val vm = vm()
        vm.capturar(cantidad = "2,5")
        vm.confirmar().join()
        coVerify(exactly = 0) { impresora.printWasteReceipt(any()) }

        val ultima = vm.estado.value.ultima!!
        assertEquals("Aguacate", ultima.articulo)
        assertEquals("2.5", ultima.cantidad)
        assertEquals("Ana Pérez", ultima.registro)
        vm.imprimirComprobante()!!.join()

        val c = impresos.single()
        assertEquals("Testarudo", c.negocio)
        assertEquals("2.5 kg", c.cantidad)
        assertEquals("Se echó a perder", c.motivo)
        assertEquals("23/09/2026 09:30", c.fecha)
        assertFalse(c.pendiente)
        assertEquals(AvisoImpresion.Hecho(TextosMerma.COMPROBANTE_IMPRESO, "Folio ${c.folio}"), vm.estado.value.avisoDeImpresion)
        motor.stop()
    }

    /** 🔴 Guardada sin red: el papel no puede afirmar que ya está en el sistema. */
    @Test
    fun `sin red el comprobante dice pendiente de subir`() = runTest {
        conexion.value = false
        val vm = vm()
        vm.capturar()
        vm.confirmar()
        vm.imprimirComprobante()!!.join()
        assertTrue(impresos.single().pendiente)
    }

    /** Lo que el servidor rechazó NO se registró: no hay comprobante que firmar. */
    @Test
    fun `una merma rechazada no se imprime y se dice por que`() = runTest {
        respuestaDelServidor = RespuestaHttp(422, """{"code":"UNIT_MISMATCH"}""")
        motor.start(backgroundScope)
        runCurrent()
        val vm = vm()
        vm.capturar()
        vm.confirmar().join()
        vm.imprimirComprobante()!!.join()
        assertTrue(impresos.isEmpty())
        assertEquals(AvisoImpresion.Error(TextosMerma.COMPROBANTE_NO_REGISTRADA), vm.estado.value.avisoDeImpresion)
    }

    @Test
    fun `sin impresora o sin papel se dice que hacer`() = runTest {
        conexion.value = false
        val vm = vm()
        vm.capturar()
        vm.confirmar()
        desenlaceDeImpresion = PrinterService.PrintOutcome.NoPrinter
        vm.imprimirComprobante()!!.join()
        assertEquals(AvisoImpresion.Error(TextosMerma.SIN_IMPRESORA), vm.estado.value.avisoDeImpresion)
        desenlaceDeImpresion = PrinterService.PrintOutcome.OutOfPaper
        vm.imprimirComprobante()!!.join()
        assertEquals(AvisoImpresion.Error(TextosMerma.SIN_PAPEL), vm.estado.value.avisoDeImpresion)
    }

    /**
     * Codex (r3, P2): la escritura de A tarda; el cajero cierra y abre para B. Al terminar, A no puede volver a
     * aparecer como «Última merma» ni borrar lo que ya eligió para B. La merma de A sí queda en la cola.
     */
    @Test
    fun `una escritura tardia no revive la ultima merma en la apertura nueva`() = runTest {
        conexion.value = false
        val puerta = CompletableDeferred<Unit>()
        cola.antesDeEncolar = { puerta.await() }
        val vm = vm()
        vm.abrirFormulario(sigApertura(), null).join()
        vm.capturar()
        val registro = vm.confirmar()
        runCurrent()
        vm.formularioCerrado()
        vm.abrirFormulario(sigApertura(), null).join()
        vm.elegirArticulo(articulo("Leche"))

        puerta.complete(Unit)
        registro.join()

        assertNull(vm.estado.value.ultima)
        assertEquals("Leche", vm.estado.value.articulo?.name)
        assertFalse(vm.estado.value.enviando)
        assertEquals(1, cola.todas().size)
    }

    /**
     * Codex (r4, P2): girar la tablet mientras se guarda desmonta y vuelve a montar el MISMO formulario (mismo
     * idApertura). Al terminar, la captura se consume como siempre; si se quedara llena, el cajero la registraría otra vez.
     */
    @Test
    fun `girar durante el guardado no deja la merma lista para registrarse otra vez`() = runTest {
        conexion.value = false
        val puerta = CompletableDeferred<Unit>()
        cola.antesDeEncolar = { puerta.await() }
        val vm = vm()
        val id = sigApertura()
        vm.abrirFormulario(id, null).join()
        vm.capturar()
        val registro = vm.confirmar()
        runCurrent()
        vm.formularioCerrado()
        vm.abrirFormulario(id, null).join()

        puerta.complete(Unit)
        registro.join()

        assertNull(vm.estado.value.articulo)
        assertFalse(vm.estado.value.puedeConfirmar)
        assertEquals("Aguacate", vm.estado.value.ultima?.articulo)
        assertEquals(1, cola.todas().size)
    }

    /** Una apertura nueva del formulario es otra captura: no ofrece el comprobante de la anterior. */
    @Test
    fun `al abrir de nuevo el formulario se olvida la ultima merma`() = runTest {
        conexion.value = false
        val vm = vm()
        vm.abrirFormulario(sigApertura(), null).join()
        vm.capturar()
        vm.confirmar()
        assertTrue(vm.estado.value.ultima != null)
        vm.abrirFormulario(sigApertura(), null).join()
        assertNull(vm.estado.value.ultima)
        assertNull(vm.imprimirComprobante())
    }

    /** Sin red, la merma ya está en disco y la pantalla lo DICE — no pinta un error. */
    @Test
    fun `sin red el aviso es honesto, no un error`() = runTest {
        conexion.value = false
        val vm = vm()
        vm.capturar()

        vm.confirmar()

        assertEquals(AvisoDeMerma("Merma guardada", "Se subirá al recuperar la conexión."), vm.estado.value.aviso)
        assertNull(vm.estado.value.error)
        assertEquals(1, cola.todas().size)
    }

    /**
     * 🔴 Con el plan bloqueado se registra IGUAL: el bloqueo es informativo y la merma espera en
     * la cola; si el negocio activa el plan, sube sola. Apagar el botón trabaría la petición que
     * podría levantarlo (spec §5).
     */
    @Test
    fun `con el plan bloqueado se registra igual y lo dice`() = runTest {
        bloqueo.bloquear(VENUE)
        val vm = vm()
        vm.capturar()
        assertTrue(vm.estado.value.bloqueadaPorPlan)
        assertTrue(vm.estado.value.puedeConfirmar)

        vm.confirmar()

        assertEquals(
            AvisoDeMerma("Merma guardada", "Se subirá cuando tu negocio active el Plan Premium."),
            vm.estado.value.aviso,
        )
        assertEquals(1, cola.todas().size)
    }

    /** Al final del día se registran varias seguidas: tras una, el formulario queda limpio. */
    @Test
    fun `despues de registrar el formulario queda listo para la siguiente`() = runTest {
        val vm = vm()
        vm.capturar(motivo = WasteReason.OTHER)
        vm.escribirNota("se cayó")

        vm.confirmar().join()

        val e = vm.estado.value
        assertNull(e.articulo)
        assertEquals("", e.cantidad)
        assertNull(e.motivo)
        assertEquals("", e.nota)
        assertNull(e.confirmacion)
    }

    // MARK: - El catálogo

    /** Sin red, se busca en el catálogo guardado y se dice de cuándo es. */
    @Test
    fun `sin red el buscador usa el catalogo guardado y dice su antiguedad`() = runTest {
        catalogo.porVenue = mapOf(VENUE to listOf(articulo(actualizadoEn = AHORA - 5 * HORA)))
        conexion.value = false
        val vm = vm()

        vm.alAbrir()
        vm.buscar("agua")

        assertEquals(listOf("Aguacate"), vm.estado.value.resultados.map { it.name })
        assertEquals("Catálogo de hace 5 h", vm.estado.value.antiguedadDelCatalogo)
        assertEquals(0, catalogo.refrescos)
        assertEquals(0, catalogo.consultasDePlan)
    }

    @Test
    fun `sin catalogo guardado y sin red se dice que hace falta conectarse`() = runTest {
        catalogo.porVenue = emptyMap()
        conexion.value = false
        val vm = vm()

        vm.alAbrir()

        assertEquals(
            "Sin catálogo guardado. Conéctate a internet para descargarlo.",
            vm.estado.value.antiguedadDelCatalogo,
        )
    }

    /**
     * Con red, al abrir se le pregunta al servidor por el plan y se baja el catálogo: un bloqueo
     * viejo se levanta solo y lo que se ve ya está al día.
     */
    @Test
    fun `con red, al abrir se revalida el plan y se baja el catalogo`() = runTest {
        bloqueo.bloquear(VENUE)
        catalogo.plan = true
        val vm = vm()

        vm.alAbrir()

        assertFalse(vm.estado.value.bloqueadaPorPlan)
        assertEquals(1, catalogo.refrescos)
        assertNull(vm.estado.value.antiguedadDelCatalogo)
    }

    // MARK: - Entrar desde Inventario (founder, 23-sep: «es parte de inventario»)

    /** Desde la ficha de un artículo en Inventario, el formulario llega con ESE artículo ya elegido. */
    @Test
    fun `al abrir desde la ficha de un articulo, llega con ese articulo elegido`() = runTest {
        val vm = vm()

        vm.abrirFormulario(sigApertura(), ArticuloPreseleccionado("RAW_MATERIAL", "rm-1")).join()

        assertEquals("rm-1", vm.estado.value.articulo?.itemId)
    }

    /** Si el artículo no admite merma (no está en el catálogo), no se elige nada: el cajero busca. */
    @Test
    fun `si el articulo de la ficha no esta en el catalogo, no se elige nada`() = runTest {
        val vm = vm()

        vm.abrirFormulario(sigApertura(), ArticuloPreseleccionado("PRODUCT", "p-receta")).join()

        assertNull(vm.estado.value.articulo)
    }

    /** Si el catálogo del aparato aún no lo trae pero el recién bajado sí, se elige al bajarlo. */
    @Test
    fun `si solo el catalogo recien bajado lo trae, se elige al bajarlo`() = runTest {
        catalogo.porVenue = emptyMap()
        catalogo.alRefrescar = { venueId, ahora -> catalogo.porVenue = mapOf(venueId to listOf(articulo(actualizadoEn = ahora))) }
        val vm = vm()

        vm.abrirFormulario(sigApertura(), ArticuloPreseleccionado("RAW_MATERIAL", "rm-1")).join()

        assertEquals("rm-1", vm.estado.value.articulo?.itemId)
    }

    /** «Actualizar» (el aviso de plan llama a `alAbrir` sin artículo) no le cambia al cajero lo que ya eligió. */
    @Test
    fun `actualizar no cambia el articulo que ya se eligio`() = runTest {
        val leche = WasteCatalogEntity(VENUE, "PRODUCT", "p-leche", "Leche", "LEC-01", "UNIT", AHORA)
        catalogo.porVenue = mapOf(VENUE to listOf(articulo(), leche))
        val vm = vm()
        vm.abrirFormulario(sigApertura(), ArticuloPreseleccionado("RAW_MATERIAL", "rm-1")).join()
        vm.elegirArticulo(leche)

        vm.alAbrir().join()

        assertEquals("p-leche", vm.estado.value.articulo?.itemId)
    }

    /** Si el cajero elige otro artículo MIENTRAS baja el catálogo, el catálogo recién bajado no se lo cambia. */
    @Test
    fun `el catalogo recien bajado no pisa lo que el cajero eligio mientras bajaba`() = runTest {
        val leche = WasteCatalogEntity(VENUE, "PRODUCT", "p-leche", "Leche", "LEC-01", "UNIT", AHORA)
        catalogo.porVenue = mapOf(VENUE to listOf(articulo(), leche))
        val vm = vm()
        catalogo.alRefrescar = { _, _ -> vm.elegirArticulo(leche) }

        vm.abrirFormulario(sigApertura(), ArticuloPreseleccionado("RAW_MATERIAL", "rm-1")).join()

        assertEquals("p-leche", vm.estado.value.articulo?.itemId)
    }

    /**
     * 🔴 Codex r8: el formulario de Inventario reusa su ViewModel. Abrirlo desde OTRO artículo traía la captura
     * abandonada del anterior (y registrarla mermaba el equivocado). Cada apertura empieza limpia.
     */
    @Test
    fun `al abrir desde otro articulo no se arrastra la captura abandonada`() = runTest {
        val leche = WasteCatalogEntity(VENUE, "PRODUCT", "p-leche", "Leche", "LEC-01", "UNIT", AHORA)
        catalogo.porVenue = mapOf(VENUE to listOf(articulo(), leche))
        val vm = vm()
        vm.abrirFormulario(sigApertura(), ArticuloPreseleccionado("RAW_MATERIAL", "rm-1")).join()
        vm.escribirCantidad("3")
        vm.elegirMotivo(WasteReason.SPOILED)
        vm.escribirNota("se cayó")
        vm.formularioCerrado()

        vm.abrirFormulario(sigApertura(), ArticuloPreseleccionado("PRODUCT", "p-leche")).join()

        assertEquals("p-leche", vm.estado.value.articulo?.itemId)
        assertEquals("", vm.estado.value.cantidad)
        assertNull(vm.estado.value.motivo)
        assertEquals("", vm.estado.value.nota)
    }

    /** 🔴 Codex r8: «Cambiar» mientras baja el catálogo no se deshace: la preselección se aplica UNA vez. */
    @Test
    fun `cambiar mientras baja el catalogo no vuelve a elegir el articulo de la ficha`() = runTest {
        val vm = vm()
        catalogo.alRefrescar = { _, _ -> vm.quitarArticulo() }

        vm.abrirFormulario(sigApertura(), ArticuloPreseleccionado("RAW_MATERIAL", "rm-1")).join()

        assertNull(vm.estado.value.articulo)
    }

    /**
     * Si el artículo de la ficha aún no está en el catálogo del aparato y el cajero elige OTRO antes de que baje,
     * la descarga no le cambia su elección.
     */
    @Test
    fun `elegir otro antes de que baje el catalogo cancela el articulo de la ficha`() = runTest {
        val leche = WasteCatalogEntity(VENUE, "PRODUCT", "p-leche", "Leche", "LEC-01", "UNIT", AHORA)
        catalogo.porVenue = mapOf(VENUE to listOf(leche))
        val vm = vm()
        catalogo.alRefrescar = { venueId, _ ->
            vm.elegirArticulo(leche)
            catalogo.porVenue = mapOf(venueId to listOf(articulo(), leche))
        }

        vm.abrirFormulario(sigApertura(), ArticuloPreseleccionado("RAW_MATERIAL", "rm-1")).join()

        assertEquals("p-leche", vm.estado.value.articulo?.itemId)
    }

    /**
     * 🔴 Codex r9: volver a MOSTRAR la misma apertura (girar la tablet, ir a otra pestaña y regresar con el formulario
     * abierto) no es abrirlo de nuevo: la captura en curso se conserva.
     */
    @Test
    fun `volver a mostrar la misma apertura conserva la captura en curso`() = runTest {
        val leche = WasteCatalogEntity(VENUE, "PRODUCT", "p-leche", "Leche", "LEC-01", "UNIT", AHORA)
        catalogo.porVenue = mapOf(VENUE to listOf(articulo(), leche))
        val vm = vm()
        vm.abrirFormulario(7L, ArticuloPreseleccionado("RAW_MATERIAL", "rm-1")).join()
        vm.elegirArticulo(leche)
        vm.escribirCantidad("3")
        vm.elegirMotivo(WasteReason.SPOILED)

        vm.abrirFormulario(7L, ArticuloPreseleccionado("RAW_MATERIAL", "rm-1")).join()

        assertEquals("p-leche", vm.estado.value.articulo?.itemId)
        assertEquals("3", vm.estado.value.cantidad)
        assertEquals(WasteReason.SPOILED, vm.estado.value.motivo)
    }

    /** El tipo sale de la lista de la que vino el artículo; los de receta no admiten merma (spec D2). */
    @Test
    fun `desde inventario se sabe si es insumo o producto, y el de receta no ofrece merma`() {
        val insumo = StockItem(id = "rm-1", name = "Aceite")
        val producto = StockItem(id = "p-1", name = "Agua", inventoryMethod = "QUANTITY")
        val deReceta = StockItem(id = "p-2", name = "Hamburguesa", inventoryMethod = "RECIPE")

        assertEquals(ArticuloPreseleccionado("RAW_MATERIAL", "rm-1"), preseleccionDesdeInventario(insumo, esInsumo = true))
        assertEquals(ArticuloPreseleccionado("PRODUCT", "p-1"), preseleccionDesdeInventario(producto, esInsumo = false))
        assertNull(preseleccionDesdeInventario(deReceta, esInsumo = false))
    }

    /** Con el plan bloqueado no se intenta bajar el catálogo: el servidor contestaría otro 403. */
    @Test
    fun `con red y sin plan no se intenta bajar el catalogo`() = runTest {
        catalogo.plan = false
        val vm = vm()

        vm.alAbrir()

        assertTrue(vm.estado.value.bloqueadaPorPlan)
        assertEquals(0, catalogo.refrescos)
    }

    // MARK: - La entrada en «Más»

    /** Sin el permiso, la entrada se ve APAGADA y dice a quién pedírselo: nunca desaparece. */
    @Test
    fun `sin permiso la entrada aparece apagada y dice a quien pedirselo`() {
        assertEquals(
            EntradaDeMerma(habilitada = false, subtitulo = "Pídele acceso a tu gerente", insignia = null),
            entradaDeMerma(puedeRegistrar = false, bloqueadaPorPlan = false),
        )
    }

    /** Con el plan bloqueado sigue ENCENDIDA y dice qué plan la incluye: informa, no traba. */
    @Test
    fun `con el plan bloqueado la entrada sigue encendida y dice que plan la incluye`() {
        assertEquals(
            EntradaDeMerma(habilitada = true, subtitulo = "Incluido en el Plan Premium", insignia = "Premium"),
            entradaDeMerma(puedeRegistrar = true, bloqueadaPorPlan = true),
        )
    }

    /** El plan sale del servidor: con otro nombre lo dice; si ningún plan la trae, no recomienda ninguno. */
    @Test
    fun `la entrada dice el plan que manda el servidor y nunca uno que no la trae`() {
        assertEquals(
            EntradaDeMerma(habilitada = true, subtitulo = "Incluido en el Plan Plus", insignia = "Plus"),
            entradaDeMerma(puedeRegistrar = true, bloqueadaPorPlan = true, plan = "Plus"),
        )
        assertEquals(
            EntradaDeMerma(habilitada = true, subtitulo = PlanManager.NINGUN_PLAN, insignia = PlanManager.NINGUN_PLAN),
            entradaDeMerma(puedeRegistrar = true, bloqueadaPorPlan = true, plan = PlanManager.NINGUN_PLAN),
        )
    }

    @Test
    fun `con permiso y plan la entrada esta encendida y sin avisos`() {
        assertEquals(
            EntradaDeMerma(habilitada = true, subtitulo = null, insignia = null),
            entradaDeMerma(puedeRegistrar = true, bloqueadaPorPlan = false),
        )
    }

    @Test
    fun `buscar un producto sin inventario lo muestra con su motivo, y limpiar la busqueda lo quita`() = runTest {
        catalogo.porVenue = mapOf(VENUE to listOf(articulo()))
        productosDelMenu.value = listOf(Product(id = "pm", name = "PAN DE MUERTO", trackInventory = false))
        val vm = vm()
        vm.alAbrir().join()
        advanceUntilIdle()

        vm.buscar("muerto")
        assertEquals(
            listOf(ProductoNoRegistrable("pm", "PAN DE MUERTO", MotivoNoRegistrable.SIN_INVENTARIO)),
            vm.estado.value.noRegistrables,
        )

        vm.buscar("")
        assertEquals(emptyList<ProductoNoRegistrable>(), vm.estado.value.noRegistrables)
    }

    @Test
    fun `si los productos llegan despues, la busqueda ya escrita se recalcula sola`() = runTest {
        catalogo.porVenue = mapOf(VENUE to listOf(articulo()))
        val vm = vm()
        vm.alAbrir().join()
        advanceUntilIdle()
        vm.buscar("muerto")
        assertEquals(emptyList<ProductoNoRegistrable>(), vm.estado.value.noRegistrables)

        productosDelMenu.value = listOf(Product(id = "pm", name = "PAN DE MUERTO", trackInventory = false))
        advanceUntilIdle()
        assertEquals(listOf("pm"), vm.estado.value.noRegistrables.map { it.id })
    }

    @Test
    fun `el formulario no pide los productos al repositorio ni con la lista vacia`() = runTest {
        vm()
        advanceUntilIdle()
        coVerify(exactly = 0) { productos.fetchProducts(any()) }
    }

    /** Sin catálogo guardado `enMemoria` está vacío: mostrar todo como «no registrable» mandaría a activar inventario a ciegas. */
    @Test
    fun `sin catalogo guardado no se muestra ningun producto como no registrable`() = runTest {
        catalogo.porVenue = emptyMap()
        productosDelMenu.value = listOf(Product(id = "pm", name = "PAN DE MUERTO", trackInventory = false))
        val vm = vm()
        vm.alAbrir().join()
        advanceUntilIdle()

        vm.buscar("muerto")

        assertEquals(emptyList<ProductoNoRegistrable>(), vm.estado.value.noRegistrables)
    }

    // MARK: - PIN de gerente (Permisos 4e-4, hz:1c2e2347:D7)

    private data class Pedido(val permiso: String, val llave: String?, val contexto: String?) {
        val folio: String get() = llave.orEmpty().removePrefix("merma:")
    }

    /** El teclado del gerente: apunta qué se le pidió y contesta un token distinto cada vez (`tok-1`, `tok-2`…), o nada si cancela. */
    private class Gerente : ManagerOverrideCoordinator(mockk(relaxed = true)) {
        val pedidos = mutableListOf<Pedido>()
        var acepta = true

        /** Lo que pasa mientras el teclado está abierto. */
        var mientras: suspend () -> Unit = {}
        private val tokens = mutableMapOf<String?, String>()

        override suspend fun preauthorize(permission: String, operationKey: String?, contexto: String?): Boolean {
            pedidos += Pedido(permission, operationKey, contexto)
            val token = "tok-${pedidos.size}"
            mientras()
            if (acepta) tokens[operationKey] = token
            return acepta
        }

        override fun tomarPreautorizado(permission: String, operationKey: String?): String? = tokens.remove(operationKey)
    }

    private val gerente = Gerente()
    private val pinPrendido = MutableStateFlow(true)
    private var conPermiso = false
    private var persona = YO
    private var generacion = 7L

    /** El formulario de quien NO tiene el permiso (salvo que la prueba se lo dé), con un gerente a quien pedirle su PIN. */
    private fun vmConGerente(): LogWasteViewModel {
        every { almacen.userId } answers { persona }
        every { almacen.generacion } answers { generacion }
        return LogWasteViewModel(
            catalogo, motor, bloqueo, almacen, red, impresora, formato, productos,
            roles = mockk<RoleManager> { every { canLogWaste } answers { conPermiso } },
            ajustes = mockk<TpvSettingsRepository> { every { managerPinOverrideEnabled } returns pinPrendido },
            coordinador = gerente,
        ).apply { reloj = { AHORA } }
    }

    /** Entra otra persona al aparato: es otra, y es otra sesión. */
    private fun entra(quien: String) {
        persona = quien
        generacion++
    }

    @Test
    fun `con permiso no pide PIN y todo es como hoy`() = runTest {
        conPermiso = true
        val vm = vmConGerente()

        vm.abrirFormulario(sigApertura(), null).join()
        vm.capturar()
        vm.confirmar().join()

        assertTrue(vm.tienePermiso)
        assertEquals(emptyList<Pedido>(), gerente.pedidos)
        assertNull(cola.todas().single().autorizacion)
        assertEquals(listOf<PinDeMerma?>(null, null), catalogo.pines)
    }

    /**
     * El PIN va ANTES del catálogo, y el catálogo baja con ÉL: su folio, su token y el sello de la sesión que lo pidió (sin el sello,
     * la página que falta saldría con la sesión de quien entró después).
     */
    @Test
    fun `sin permiso pide UN PIN al abrir y baja el catalogo con el`() = runTest {
        val vm = vmConGerente()
        var conElTecladoAbierto: Pair<AccesoDeMerma, Int>? = null
        gerente.mientras = { conElTecladoAbierto = vm.estado.value.acceso to catalogo.pines.size }

        vm.abrirFormulario(sigApertura(), null).join()

        assertFalse(vm.tienePermiso)
        assertEquals(AccesoDeMerma.PidiendoPin to 0, conElTecladoAbierto)
        val pedido = gerente.pedidos.single()
        assertEquals(Pedido("inventory:log-waste", "merma:${pedido.folio}", "Registrar una merma"), pedido)
        assertEquals("un UUID en minúsculas", UUID.fromString(pedido.folio).toString(), pedido.folio)
        val pin = PinDeMerma(pedido.folio, "tok-1", sello = 7)
        assertEquals("el plan y el catálogo", listOf<PinDeMerma?>(pin, pin), catalogo.pines)
        assertEquals(AccesoDeMerma.Abierto, vm.estado.value.acceso)
        assertEquals(listOf("Aguacate"), vm.estado.value.resultados.map { it.name })
    }

    @Test
    fun `registra con el folio y el token de esa apertura, sin otro teclado`() = runTest {
        val vm = vmConGerente()
        vm.abrirFormulario(sigApertura(), null).join()
        vm.capturar()

        vm.confirmar().join()

        val fila = cola.todas().single()
        assertEquals(gerente.pedidos.single().folio to "tok-1", fila.idempotencyKey to fila.autorizacion)
    }

    /**
     * 🔴 Review Focus 1: un PIN por merma. Con la primera ya registrada y borrada de la cola nada en el aparato detendría un folio
     * repetido: el SERVIDOR contestaría con la primera y la segunda se perdería en silencio.
     */
    @Test
    fun `dos mermas seguidas, dos PIN, dos folios, dos filas`() = runTest {
        motor.start(backgroundScope)
        runCurrent()
        val vm = vmConGerente()
        vm.abrirFormulario(sigApertura(), null).join()
        vm.capturar()
        vm.confirmar().join()
        assertEquals("la primera ya subió", emptyList<PendingWasteEntity>(), cola.todas())

        vm.capturar(cantidad = "1")
        vm.confirmar().join()

        assertEquals(2, gerente.pedidos.size)
        assertEquals("Vas a registrar 1 kg de Aguacate como merma", gerente.pedidos.last().contexto)
        assertNotEquals(gerente.pedidos[0].folio, gerente.pedidos[1].folio)
        assertEquals(gerente.pedidos.map { it.folio }, enviadas.map { it.idempotencyKey })
        assertEquals(listOf("3" to "tok-1", "1" to "tok-2"), enviadas.map { it.quantity to it.autorizacion })
        motor.stop()
    }

    @Test
    fun `si cancela al abrir se cierra, si cancela en la siguiente, la captura queda igual y no se guarda nada`() = runTest {
        val vm = vmConGerente()
        gerente.acepta = false
        val cancelada = sigApertura()
        vm.abrirFormulario(cancelada, null).join()
        assertEquals(AccesoDeMerma.Cerrado(cancelada, motivo = null), vm.estado.value.acceso)
        assertEquals("sin PIN no se lee nada", emptyList<PinDeMerma?>(), catalogo.pines)

        gerente.acepta = true
        vm.abrirFormulario(sigApertura(), null).join()
        vm.capturar()
        vm.confirmar().join()
        vm.capturar(cantidad = "1")
        val antes = vm.estado.value
        gerente.acepta = false
        vm.confirmar().join()

        assertEquals("ni un aviso de error", antes, vm.estado.value)
        assertTrue(vm.estado.value.puedeConfirmar)
        assertEquals(1, cola.todas().size)
    }

    @Test
    fun `sin red al abrir lo dice y no abre el teclado`() = runTest {
        conexion.value = false
        val vm = vmConGerente()
        val apertura = sigApertura()

        vm.abrirFormulario(apertura, null).join()

        assertEquals(AccesoDeMerma.Cerrado(apertura, "Necesitas conexión para pedir autorización"), vm.estado.value.acceso)
        assertEquals(emptyList<Pedido>(), gerente.pedidos)
    }

    /** Girar la tablet, con el teclado todavía abierto o ya con el formulario a la vista, es la misma apertura. */
    @Test
    fun `volver a mostrar la misma apertura no pide otro PIN ni cambia el folio`() = runTest {
        val teclado = CompletableDeferred<Unit>()
        gerente.mientras = { teclado.await() }
        val vm = vmConGerente()
        val apertura = sigApertura()
        val enCurso = vm.abrirFormulario(apertura, null)

        vm.formularioCerrado()
        assertSame(enCurso, vm.abrirFormulario(apertura, null))
        assertEquals(AccesoDeMerma.PidiendoPin, vm.estado.value.acceso)
        teclado.complete(Unit)
        enCurso.join()

        vm.formularioCerrado()
        vm.abrirFormulario(apertura, null).join()
        vm.capturar()
        vm.confirmar().join()

        assertEquals(gerente.pedidos.single().folio, cola.todas().single().idempotencyKey)
    }

    /** Se gira al pasarle la tablet al gerente: lo que autorizó se dice igual, también si el SERVIDOR lo rechaza. */
    @Test
    fun `giran la tablet con el teclado de la segunda abierto, y sale el aviso de esa merma o su rechazo`() = runTest {
        motor.start(backgroundScope)
        runCurrent()
        val vm = vmConGerente()
        val apertura = sigApertura()
        vm.abrirFormulario(apertura, null).join()
        vm.capturar()
        vm.confirmar().join()
        vm.avisoVisto(vm.estado.value.avisoId)
        gerente.mientras = { vm.formularioCerrado(); vm.abrirFormulario(apertura, null) }

        vm.capturar(cantidad = "1")
        vm.confirmar().join()
        val aviso = vm.estado.value.aviso
        respuestaDelServidor = RespuestaHttp(422, """{"code":"UNIT_MISMATCH"}""")
        vm.capturar(cantidad = "2")
        vm.confirmar().join()

        assertEquals(3, gerente.pedidos.size)
        assertEquals(AvisoDeMerma("¡Merma registrada!") to listOf("Aguacate"), aviso to vm.estado.value.rechazos)
        motor.stop()
    }

    /** 🔴 Review Focus 3: el `Cerrado` de antes trae SU apertura, y la pantalla sólo atiende el de la suya (`LogWasteConPinPantallaTest`). */
    @Test
    fun `reabrir despues de cancelar vuelve a pedir el PIN y el cierre viejo no le toca`() = runTest {
        val vm = vmConGerente()
        gerente.acepta = false
        val vieja = sigApertura()
        vm.abrirFormulario(vieja, null).join()
        vm.abrirFormulario(vieja, null).join()
        assertEquals("mostrarla otra vez la deja como está", AccesoDeMerma.Cerrado(vieja, null), vm.estado.value.acceso)
        assertEquals(1, gerente.pedidos.size)

        val teclado = CompletableDeferred<Unit>()
        gerente.mientras = { teclado.await() }
        gerente.acepta = true
        val nueva = vm.abrirFormulario(sigApertura(), null)
        assertEquals(AccesoDeMerma.PidiendoPin, vm.estado.value.acceso)
        assertNotEquals(gerente.pedidos[0].folio, gerente.pedidos[1].folio)
        teclado.complete(Unit)
        nueva.join()

        assertEquals(AccesoDeMerma.Abierto, vm.estado.value.acceso)
    }

    /** 🔴 Review Focus 4. */
    @Test
    fun `cerrar y abrir mientras se guarda, la nueva conserva su PIN y su folio`() = runTest {
        val puerta = CompletableDeferred<Unit>()
        cola.antesDeEncolar = { puerta.await() }
        val vm = vmConGerente()
        vm.abrirFormulario(sigApertura(), null).join()
        vm.capturar()
        val vieja = vm.confirmar()
        vm.formularioCerrado()
        vm.abrirFormulario(sigApertura(), null).join()
        vm.capturar(cantidad = "1")

        puerta.complete(Unit)
        vieja.join()
        assertNull("el aviso de la vieja no sale en la nueva", vm.estado.value.aviso)
        vm.confirmar().join()

        assertEquals("el suyo sí", AvisoDeMerma("Merma guardada", "Se está subiendo."), vm.estado.value.aviso)
        assertEquals(2, gerente.pedidos.size)
        assertEquals(
            mapOf(gerente.pedidos[0].folio to ("3" to "tok-1"), gerente.pedidos[1].folio to ("1" to "tok-2")),
            cola.todas().associate { it.idempotencyKey to (it.quantity to it.autorizacion) },
        )
    }

    /** 🔴 Review Focus 6. Ni su folio: el SERVIDOR deja descartar una merma a quien pidió su PIN, y la anterior podría descartar ésta. */
    @Test
    fun `si cambio la persona, el PIN de la anterior no se usa`() = runTest {
        val vm = vmConGerente()
        vm.abrirFormulario(sigApertura(), null).join()
        vm.capturar()
        entra("otra")

        vm.confirmar().join()

        assertEquals(2, gerente.pedidos.size)
        val fila = cola.todas().single()
        assertEquals("otra" to "tok-2", fila.staffId to fila.autorizacion)
        assertNotEquals(gerente.pedidos[0].llave, gerente.pedidos[1].llave)
        assertEquals("merma:${fila.idempotencyKey}", gerente.pedidos[1].llave)
    }

    /** Tampoco si el PIN de la anterior nunca se recibió: con el mismo folio, las dos contarían como quien pidió el PIN de ésta. */
    @Test
    fun `entra otra persona con el primer teclado abierto, y su PIN se pide con otro folio`() = runTest {
        conPermiso = true
        val vm = vmConGerente()
        vm.abrirFormulario(sigApertura(), null).join()
        vm.capturar()
        conPermiso = false
        gerente.mientras = { entra("otra") }
        vm.confirmar().join()
        assertEquals("el que pidió la anterior no se manda", 0, cola.todas().size)

        gerente.mientras = {}
        vm.confirmar().join()

        assertEquals(2, gerente.pedidos.size)
        assertNotEquals(gerente.pedidos[0].llave, gerente.pedidos[1].llave)
        assertEquals("otra" to gerente.pedidos[1].folio, cola.todas().single().let { it.staffId to it.idempotencyKey })
    }

    /**
     * Detrás del teclado nada dice que se está guardando: la confirmación ya se cerró, la captura sigue como estaba y «Registrar» va
     * apagado hasta que el teclado se cierra.
     */
    @Test
    fun `doble toque en Confirmar con el teclado abierto, un PIN y una merma`() = runTest {
        val vm = vmConGerente()
        vm.abrirFormulario(sigApertura(), null).join()
        vm.capturar()
        vm.confirmar().join()
        vm.capturar(cantidad = "1")
        val antes = vm.estado.value
        vm.pedirConfirmacion()
        val teclado = CompletableDeferred<Unit>()
        gerente.mientras = { teclado.await() }

        val toque = vm.confirmar()
        vm.confirmar()

        assertEquals(antes.copy(enviando = true), vm.estado.value)
        assertFalse(vm.estado.value.puedeConfirmar)
        teclado.complete(Unit)
        toque.join()
        assertEquals(2, gerente.pedidos.size)
        assertEquals(2, cola.todas().size)
    }

    /** Quien abrió con el permiso y lo perdió: «Actualizar» lee como puede, sin PIN, y nunca abre el teclado por su cuenta. */
    @Test
    fun `Actualizar del aviso de plan no abre el teclado`() = runTest {
        conPermiso = true
        catalogo.plan = false
        val vm = vmConGerente()
        vm.abrirFormulario(sigApertura(), null).join()
        conPermiso = false

        vm.alAbrir().join()

        assertEquals(emptyList<Pedido>(), gerente.pedidos)
        assertEquals(listOf<PinDeMerma?>(null, null), catalogo.pines)
    }

    /** Codex r1 #3: el PIN que ya se gastó en una merma sigue sirviendo para LEER en su apertura. */
    @Test
    fun `despues de registrar con PIN, Actualizar lee con ese PIN, levanta el aviso y baja el catalogo`() = runTest {
        catalogo.plan = false
        val vm = vmConGerente()
        vm.abrirFormulario(sigApertura(), null).join()
        vm.capturar()
        vm.confirmar().join()
        assertTrue(vm.estado.value.bloqueadaPorPlan)
        catalogo.pines.clear()
        catalogo.plan = true

        vm.alAbrir().join()

        val pin = PinDeMerma(gerente.pedidos.single().folio, "tok-1", sello = 7)
        assertEquals(listOf<PinDeMerma?>(pin, pin), catalogo.pines)
        assertFalse(vm.estado.value.bloqueadaPorPlan)
        assertEquals(1, catalogo.refrescos)
    }

    /** Con una captura más: lo que dice el renglón de arriba y lo que contesta «Confirmar» (`null` = la guardó). */
    private suspend fun LogWasteViewModel.renglonYConfirmar(): Pair<String, String?> {
        capturar()
        val filas = cola.todas().size
        val renglon = renglonSinRed
        confirmar().join()
        assertEquals(if (estado.value.error == null) filas + 1 else filas, cola.todas().size)
        return renglon to estado.value.error
    }

    /** La tabla de la decisión 5, con el permiso y el interruptor de ESE momento. */
    @Test
    fun `sin red el renglon dice lo mismo que hara Confirmar`() = runTest {
        val seGuarda = TextosMerma.SIN_RED to null
        val pideConexion = "Necesitas conexión para pedir autorización" to "Necesitas conexión para pedir autorización"
        val vm = vmConGerente()
        vm.abrirFormulario(sigApertura(), null).join()
        conexion.value = false

        assertEquals("caso 2, con el PIN de esta captura", seGuarda, vm.renglonYConfirmar())
        assertEquals("caso 2, la primera ya usó ese PIN", pideConexion, vm.renglonYConfirmar())
        pinPrendido.value = false
        assertEquals("caso 3", TextosMerma.SIN_PERMISO to TextosMerma.SIN_PERMISO, vm.renglonYConfirmar())
        conPermiso = true
        assertEquals("caso 1, aunque abrió con PIN", seGuarda, vm.renglonYConfirmar())

        conPermiso = false
        vm.abrirFormulario(sigApertura(), null).join()
        assertEquals("caso 4: esta apertura nunca recibió un PIN", seGuarda, vm.renglonYConfirmar())

        conPermiso = true
        pinPrendido.value = true
        vm.abrirFormulario(sigApertura(), null).join()
        assertEquals("caso 1", seGuarda, vm.renglonYConfirmar())
        conPermiso = false
        assertEquals("le quitan SÓLO el permiso, sin que vuelva la red", pideConexion, vm.renglonYConfirmar())

        conexion.value = true
        vm.abrirFormulario(sigApertura(), null).join()
        conexion.value = false
        entra("otra")
        entra(YO)
        assertEquals("caso 2, el PIN era de otra sesión aunque regrese la misma persona", pideConexion, vm.renglonYConfirmar())
    }

    @Test
    fun `si apagan el PIN con el formulario abierto por PIN, con token vivo o sin el, no se guarda, dice SIN_PERMISO y la captura queda igual`() = runTest {
        val vm = vmConGerente()
        vm.abrirFormulario(sigApertura(), null).join()
        vm.capturar()
        val conToken = vm.estado.value
        pinPrendido.value = false
        vm.confirmar().join()
        assertEquals(conToken.copy(error = "Pídele acceso a tu gerente"), vm.estado.value)
        assertEquals(0, cola.todas().size)

        pinPrendido.value = true
        vm.confirmar().join()
        vm.capturar()
        val sinToken = vm.estado.value
        pinPrendido.value = false
        vm.confirmar().join()

        assertEquals(sinToken.copy(error = "Pídele acceso a tu gerente"), vm.estado.value)
        assertEquals(1, cola.todas().size)
        assertEquals(1, gerente.pedidos.size)
    }

    @Test
    fun `abre con PIN, le dan el permiso y apagan el PIN, Confirmar guarda una vez, con autorizacion nula`() = runTest {
        val vm = vmConGerente()
        vm.abrirFormulario(sigApertura(), null).join()
        vm.capturar()
        conPermiso = true
        pinPrendido.value = false

        vm.confirmar().join()

        assertEquals("el PIN fue sólo el de abrir", 1, gerente.pedidos.size)
        assertNull(cola.todas().single().autorizacion)

        // También si se lo dan con el teclado ya abierto: el PIN que ponga el gerente sobra.
        conPermiso = false
        pinPrendido.value = true
        gerente.mientras = { conPermiso = true }
        vm.capturar(cantidad = "1")
        vm.confirmar().join()

        assertEquals(2, gerente.pedidos.size)
        assertEquals(listOf<String?>(null, null), cola.todas().map { it.autorizacion })
    }

    /** Lo apagan con el teclado abierto: nada nace y nada se pierde. Al prenderlo otra vez, sale con el PIN que el gerente ya había puesto. */
    private suspend fun LogWasteViewModel.loApaganMientrasTeclea() {
        val antes = estado.value
        val filas = cola.todas().size
        gerente.mientras = { pinPrendido.value = false }
        confirmar().join()
        assertEquals(antes.copy(error = "Pídele acceso a tu gerente"), estado.value)
        assertEquals(filas, cola.todas().size)

        val teclados = gerente.pedidos.size
        pinPrendido.value = true
        confirmar().join()
        assertEquals(filas + 1, cola.todas().size)
        assertEquals(teclados, gerente.pedidos.size)
    }

    @Test
    fun `apagan el PIN mientras el gerente lo teclea, la captura queda igual, no nace fila y se puede reintentar`() = runTest {
        val vm = vmConGerente()
        // La PRIMERA de quien abrió con permiso y lo perdió: el PIN que se acaba de recibir ya cuenta (Codex r3 #1).
        conPermiso = true
        vm.abrirFormulario(sigApertura(), null).join()
        vm.capturar()
        conPermiso = false
        vm.loApaganMientrasTeclea()

        vm.capturar(cantidad = "1")
        vm.loApaganMientrasTeclea()
    }

    /** Codex r2 #3. */
    @Test
    fun `cambia la persona y toca Actualizar antes de registrar, no lee con el PIN de la anterior`() = runTest {
        val vm = vmConGerente()
        vm.abrirFormulario(sigApertura(), null).join()
        catalogo.pines.clear()
        entra("otra")

        vm.alAbrir().join()

        assertEquals(listOf<PinDeMerma?>(null, null), catalogo.pines)
        assertEquals(1, gerente.pedidos.size)
    }

    /**
     * La confirmaron y el gerente la autorizó viendo qué era: se guarda aunque el formulario ya se haya cerrado (y abierto otra vez, que
     * conserva su propio PIN). Si lo que cambió fue la persona, no.
     */
    @Test
    fun `cierran el formulario con el teclado de la segunda abierto, se guarda, y si cambio la persona no`() = runTest {
        val vm = vmConGerente()
        vm.abrirFormulario(sigApertura(), null).join()
        vm.capturar()
        vm.confirmar().join()
        vm.capturar(cantidad = "1")
        val teclado = CompletableDeferred<Unit>()
        gerente.mientras = { teclado.await() }
        val segunda = vm.confirmar()
        vm.formularioCerrado()
        gerente.mientras = {}
        vm.abrirFormulario(sigApertura(), null).join()
        teclado.complete(Unit)
        segunda.join()
        assertEquals("tok-2", cola.porFolio(gerente.pedidos[1].folio)?.autorizacion)
        assertEquals("el PIN de la nueva sigue vivo", TextosMerma.SIN_RED, vm.renglonSinRed)

        vm.capturar(cantidad = "2")
        vm.confirmar().join()
        assertEquals(3, cola.todas().size)
        vm.capturar(cantidad = "4")
        gerente.mientras = { vm.formularioCerrado(); entra("otra") }
        vm.confirmar().join()

        assertEquals(3, cola.todas().size)
    }

    /** El mismo folio chocaría en cada intento: al saberlo se estrena otro, con su PIN, y el siguiente «Confirmar» sí puede. */
    @Test
    fun `si el folio ya estaba en la cola no se guarda, y el siguiente intento lleva otro`() = runTest {
        val vm = vmConGerente()
        vm.abrirFormulario(sigApertura(), null).join()
        val otra = WasteCatalogItem("RAW_MATERIAL", "rm-1", "Aguacate", "AGU-01", "KILOGRAM")
        motor.registrar(VENUE, YO, otra, "9", WasteReason.SPOILED, null, PinDeMerma(gerente.pedidos.single().folio, "otro"))
        vm.capturar()
        val antes = vm.estado.value

        vm.confirmar().join()
        assertEquals(antes.copy(error = "No se pudo guardar la merma. Vuelve a intentarlo."), vm.estado.value)
        assertEquals("9", cola.todas().single().quantity)

        vm.confirmar().join()
        assertNull(vm.estado.value.error)
        assertEquals("3" to "tok-2", cola.porFolio(gerente.pedidos[1].folio)?.let { it.quantity to it.autorizacion })
    }
}
