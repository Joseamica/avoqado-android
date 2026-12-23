package com.avoqado.pos.customers.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.AutorizacionDeApertura
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.customers.data.ResultadoDeAjuste
import com.avoqado.pos.customers.data.SellosRepository
import com.avoqado.pos.customers.data.TarjetaDeSellos
import com.avoqado.pos.loyalty.data.PremioPorAplicar
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException

class CustomerStampsViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private val repo = mockk<SellosRepository>()
    private val roles = mockk<RoleManager>()
    private val tarjeta = TarjetaDeSellos(
        stampsEarned = 3, stampsRequired = 8, rewardLabel = "Cafe gratis", pendingRewards = 0,
        stampCardId = "card-1", version = 4, stampsEnabled = true,
    )

    private fun vm(puede: Boolean = true): CustomerStampsViewModel {
        every { roles.canAdjustLoyalty } returns puede
        return CustomerStampsViewModel(repo, roles)
    }

    @Test
    fun `P1 sin loyalty-adjust se ve la tarjeta pero no el boton`() {
        coEvery { repo.obtener("c1") } returns Result.success(tarjeta)
        val v = vm(puede = false)
        v.cargar("c1")
        assertEquals(EstadoDeSellos.Listo(tarjeta, puedeAjustar = false), v.estado.value)
    }

    @Test
    fun `P1 el carrito dice los sellos, y sin red lo dice sin inventar un numero`() {
        assertEquals("3 de 8 sellos", sellosEnElCarrito(EstadoDeSellos.Listo(tarjeta, puedeAjustar = false)))
        assertEquals("Sellos: sin conexión", sellosEnElCarrito(EstadoDeSellos.SinRed))
        assertNull(sellosEnElCarrito(EstadoDeSellos.Cargando))
        assertNull(sellosEnElCarrito(EstadoDeSellos.Oculto))
    }

    // hz:797e1cc9:D2: el premio de sellos también al elegir a la clienta por nombre.
    private fun conPremios(n: Int, encendido: Boolean = true) =
        EstadoDeSellos.Listo(tarjeta.copy(stampsEarned = 0, pendingRewards = n, stampsEnabled = encendido), puedeAjustar = false)
    private val cafe = CartItem(
        type = CartItemType.ProductItem("p1"), name = "Cafe", unitPrice = 5000,
    )
    private val otroImporte = CartItem(type = CartItemType.CustomAmount, name = "Otro importe", unitPrice = 5000)

    private fun premios(
        cuantos: Int, cart: CartState = CartState(), yaTieneOrden: Boolean = false, emiteVale: Boolean = false,
    ) = textoDePremiosPorCobrar(cuantos)?.takeIf { ventaAdmitePremio(cart, yaTieneOrden, emiteVale) }

    @Test
    fun `P1 con premios pendientes el carrito dice cuantos, con productos o antes de agregarlos`() {
        assertEquals("🎁 1 premio por cobrar", premios(1, CartState(items = listOf(cafe))))
        assertEquals("🎁 2 premios por cobrar", premios(2))
        assertNull(premios(0))
        assertEquals("0 de 8 sellos", sellosEnElCarrito(conPremios(1)))
    }

    @Test
    fun `P1 al irse la red se queda el ultimo conteo de esa clienta, y no pasa a otra`() {
        coEvery { repo.obtener("c1", aunqueApagado = true) } returns Result.success(tarjeta.copy(pendingRewards = 2))
        coEvery { repo.obtener("c2", aunqueApagado = true) } returns Result.failure(IOException("sin red"))
        val v = vm(puede = false)
        v.cargar("c1", enElCarrito = true)
        assertEquals(2, v.premiosPorCobrar.value)
        coEvery { repo.obtener("c1", aunqueApagado = true) } returns Result.failure(IOException("sin red"))
        v.cargar("c1", enElCarrito = true)
        assertEquals(EstadoDeSellos.SinRed, v.estado.value)
        assertEquals(2, v.premiosPorCobrar.value)
        v.cargar("c2", enElCarrito = true)
        assertEquals(0, v.premiosPorCobrar.value)
    }

    @Test
    fun `P1 con el servidor caido (503) tambien se queda el conteo, y sin el plan (403) no`() {
        coEvery { repo.obtener("c1", aunqueApagado = true) } returns Result.success(tarjeta.copy(pendingRewards = 1))
        val v = vm(puede = false)
        v.cargar("c1", enElCarrito = true)
        coEvery { repo.obtener("c1", aunqueApagado = true) } returns Result.failure(IllegalStateException("HTTP 503"))
        v.cargar("c1", enElCarrito = true)
        assertEquals(1, v.premiosPorCobrar.value)
        coEvery { repo.obtener("c1", aunqueApagado = true) } returns Result.success(null) // así contesta el repositorio un 403
        v.cargar("c1", enElCarrito = true)
        assertEquals(0, v.premiosPorCobrar.value)
    }

    @Test
    fun `P1 al leer su premio el conteo toma el total del servidor, sólo de la clienta de ahora`() {
        coEvery { repo.obtener("c1", aunqueApagado = true) } returns Result.success(tarjeta.copy(pendingRewards = 2))
        val v = vm(puede = false)
        v.cargar("c1", enElCarrito = true)
        v.premiosLeidos("c1", 1) // otra caja usó uno
        assertEquals(1, v.premiosPorCobrar.value)
        v.premiosLeidos("c2", 5) // respuesta de otra clienta
        assertEquals(1, v.premiosPorCobrar.value)
    }

    @Test
    fun `P1 una recarga pedida antes de leer su premio no regresa el conteo viejo, y la siguiente sí manda`() {
        coEvery { repo.obtener("c1", aunqueApagado = true) } returns Result.success(tarjeta.copy(pendingRewards = 2))
        val v = vm(puede = false)
        v.cargar("c1", enElCarrito = true)
        val tarde = CompletableDeferred<Result<TarjetaDeSellos?>>()
        coEvery { repo.obtener("c1", aunqueApagado = true) } coAnswers { tarde.await() }
        v.cargar("c1", enElCarrito = true)
        v.premiosLeidos("c1", 1)
        tarde.complete(Result.success(tarjeta.copy(pendingRewards = 2)))
        assertEquals(1, v.premiosPorCobrar.value)
        coEvery { repo.obtener("c1", aunqueApagado = true) } returns Result.success(tarjeta.copy(pendingRewards = 0))
        v.cargar("c1", enElCarrito = true)
        assertEquals(0, v.premiosPorCobrar.value)
    }

    @Test
    fun `P1 quitar el producto con el aviso abierto deja la venta sin donde usar el premio, aunque el conteo siga`() {
        assertTrue(ventaAdmitePremio(CartState(items = listOf(cafe, otroImporte)), yaTieneOrden = false, emiteVale = false))
        assertFalse(ventaAdmitePremio(CartState(items = listOf(otroImporte)), yaTieneOrden = false, emiteVale = false))
        // Con el conteo en cero el aviso abierto sí se queda: dice el avance y «Listo».
        assertTrue(ventaAdmitePremio(CartState(items = listOf(cafe)), yaTieneOrden = false, emiteVale = false))
    }

    @Test
    fun `P1 el conteo sigue a la ultima respuesta del servidor y se olvida con la clienta`() {
        val v = vm(puede = false)
        coEvery { repo.obtener("c1", aunqueApagado = true) } returns Result.success(tarjeta.copy(pendingRewards = 1))
        v.cargar("c1", enElCarrito = true)
        coEvery { repo.obtener("c1", aunqueApagado = true) } returns Result.success(tarjeta) // lo usó en otra caja
        v.cargar("c1", enElCarrito = true)
        assertEquals(0, v.premiosPorCobrar.value)
        coEvery { repo.obtener("c1", aunqueApagado = true) } returns Result.success(tarjeta.copy(pendingRewards = 1))
        v.cargar("c1", enElCarrito = true)
        assertEquals(1, v.premiosPorCobrar.value)
        v.olvidarCliente()
        assertEquals(0, v.premiosPorCobrar.value)
    }

    @Test
    fun `P1 no se ofrece donde el premio no se puede usar`() {
        val conCafe = CartState(items = listOf(cafe))
        // Uno por venta: con uno ya puesto, su renglón «Premio: …» es el que manda.
        val puesto = conCafe.copy(pendingStampReward = PremioPorAplicar("r1", "Cafe gratis", "FREE_PRODUCT", null))
        assertNull(premios(2, puesto))
        // Una cuenta de mesa o una venta a medio cobrar ya tiene su orden: el premio no viajaría.
        assertNull(premios(1, conCafe, yaTieneOrden = true))
        // Vales leídos, la estación que emite vales y un cobro de puro importe.
        assertNull(premios(1, CartState(items = listOf(cafe.copy(locked = true)))))
        assertNull(premios(1, conCafe, emiteVale = true))
        assertNull(premios(1, CartState(items = listOf(otroImporte))))
    }

    @Test
    fun `P1 con el programa apagado el carrito no dice cero de ocho sellos`() {
        assertNull(sellosEnElCarrito(conPremios(1, encendido = false)))
    }

    @Test
    fun `P1 sólo el carrito pide los premios de un programa apagado`() {
        coEvery { repo.obtener("c1", aunqueApagado = true) } returns Result.success(tarjeta.copy(pendingRewards = 1, stampsEnabled = false))
        coEvery { repo.obtener("c1") } returns Result.success(null)
        val carrito = vm(puede = false).also { it.cargar("c1", enElCarrito = true) }
        val ficha = vm(puede = false).also { it.cargar("c1") }
        assertEquals(1, carrito.premiosPorCobrar.value)
        assertEquals(EstadoDeSellos.Oculto, ficha.estado.value)
    }

    @Test
    fun `P1 al volver a elegir al mismo cliente no ensena los sellos de antes de su venta`() {
        coEvery { repo.obtener("c1") } returns Result.success(tarjeta)
        val v = vm(puede = false)
        v.cargar("c1")
        v.olvidarCliente()
        val respuesta = CompletableDeferred<Result<TarjetaDeSellos?>>()
        coEvery { repo.obtener("c1") } coAnswers { respuesta.await() }
        v.cargar("c1")
        assertEquals(EstadoDeSellos.Cargando, v.estado.value)
        val despues = tarjeta.copy(stampsEarned = 4)
        respuesta.complete(Result.success(despues))
        assertEquals(EstadoDeSellos.Listo(despues, puedeAjustar = false), v.estado.value)
    }

    @Test
    fun `P1 sin plan o sin sellos la seccion se oculta`() {
        coEvery { repo.obtener("c1") } returns Result.success(null)
        val v = vm()
        v.cargar("c1")
        assertEquals(EstadoDeSellos.Oculto, v.estado.value)
    }

    @Test
    fun `P1 sin red dice que se ajusta con internet y no manda nada`() {
        coEvery { repo.obtener("c1") } returns Result.failure(IOException("sin red"))
        val v = vm()
        v.cargar("c1")
        assertEquals(EstadoDeSellos.SinRed, v.estado.value)
        v.abrirAjuste() // sin lectura vigente no abre
        assertNull(v.ajusteAbierto.value)
        v.guardarAjuste(5, "Migracion de sellos")
        coVerify(exactly = 0) { repo.ajustar(any(), any(), any(), any()) }
    }

    @Test
    fun `P1 guardar manda la foto de la apertura, recarga y cierra`() {
        coEvery { repo.obtener("c1") } returns Result.success(tarjeta)
        coEvery { repo.ajustar("c1", 5, "Migracion de sellos", tarjeta) } returns ResultadoDeAjuste.Hecho(5, false)
        val v = vm()
        v.cargar("c1")
        v.abrirAjuste()
        assertEquals("c1", v.ajusteAbierto.value?.customerId)
        assertEquals(tarjeta, v.ajusteAbierto.value?.foto)
        v.guardarAjuste(5, "Migracion de sellos")
        coVerify(exactly = 1) { repo.ajustar("c1", 5, "Migracion de sellos", tarjeta) }
        coVerify(exactly = 2) { repo.obtener("c1") }
        assertEquals(ResultadoDeAjuste.Hecho(5, false), v.resultado.value)
        assertNull(v.ajusteAbierto.value)
    }

    @Test
    fun `P1 un 409 STAMPS_CHANGED avisa el numero nuevo, recarga y cierra el dialogo`() {
        coEvery { repo.obtener("c1") } returns Result.success(tarjeta)
        coEvery { repo.ajustar(any(), any(), any(), any()) } returns ResultadoDeAjuste.Cambio(6)
        val v = vm()
        v.cargar("c1")
        v.abrirAjuste()
        v.guardarAjuste(5, "Migracion de sellos")
        assertEquals(ResultadoDeAjuste.Cambio(6), v.resultado.value)
        coVerify(exactly = 2) { repo.obtener("c1") }
        assertTrue(v.estado.value is EstadoDeSellos.Listo)
        assertFalse(v.estado.value is EstadoDeSellos.Cargando)
        // Decidido: un 409 propio cierra el diálogo; reabrir es un acto nuevo con la lectura nueva.
        assertNull(v.ajusteAbierto.value)
    }

    @Test
    fun `P1 la respuesta tardia de otro cliente no pisa la tarjeta del cliente actual`() {
        val tardiaA = CompletableDeferred<Result<TarjetaDeSellos?>>()
        val tarjetaB = tarjeta.copy(stampsEarned = 7, stampCardId = "card-B")
        coEvery { repo.obtener("A") } coAnswers { tardiaA.await() }
        coEvery { repo.obtener("B") } returns Result.success(tarjetaB)
        val v = vm()
        v.cargar("A")
        v.cargar("B")
        tardiaA.complete(Result.success(tarjeta))
        assertEquals(EstadoDeSellos.Listo(tarjetaB, true), v.estado.value)
    }

    @Test
    fun `P1 dos guardar seguidos mandan un solo POST`() {
        val enVuelo = CompletableDeferred<ResultadoDeAjuste>()
        coEvery { repo.obtener("c1") } returns Result.success(tarjeta)
        coEvery { repo.ajustar(any(), any(), any(), any()) } coAnswers { enVuelo.await() }
        val v = vm()
        v.cargar("c1")
        v.abrirAjuste()
        v.guardarAjuste(5, "Migracion de sellos")
        assertTrue(v.guardando.value)
        v.guardarAjuste(5, "Migracion de sellos")
        enVuelo.complete(ResultadoDeAjuste.Hecho(5, false))
        coVerify(exactly = 1) { repo.ajustar(any(), any(), any(), any()) }
        assertFalse(v.guardando.value)
    }

    // ── Pasada de la familia (24-oct): el ViewModel es dueño de la apertura ─────────────────────────────────────────────

    /** F6: la prueba NO pasa la tarjeta; la foto es la que el ViewModel capturó al abrir. */
    @Test
    fun `P1 abrir, recargar otra tarjeta y guardar manda la foto de la apertura`() {
        val nueva = tarjeta.copy(stampsEarned = 0, stampCardId = "card-2", version = 0)
        coEvery { repo.obtener("c1") } returnsMany listOf(Result.success(tarjeta), Result.success(nueva))
        coEvery { repo.ajustar(any(), any(), any(), any()) } returns ResultadoDeAjuste.Hecho(8, true)
        val v = vm()
        v.cargar("c1")
        v.abrirAjuste()
        v.cargar("c1") // una venta completó la tarjeta y la recarga trae otra en 0
        assertEquals(EstadoDeSellos.Listo(nueva, true), v.estado.value)
        v.guardarAjuste(8, "Migracion de sellos")
        coVerify(exactly = 1) { repo.ajustar("c1", 8, "Migracion de sellos", tarjeta) }
    }

    @Test
    fun `P1 abrir en A, cambiar a B y guardar no manda nada`() {
        val tarjetaB = tarjeta.copy(stampsEarned = 7, stampCardId = "card-B")
        coEvery { repo.obtener("A") } returns Result.success(tarjeta)
        coEvery { repo.obtener("B") } returns Result.success(tarjetaB)
        coEvery { repo.ajustar(any(), any(), any(), any()) } returns ResultadoDeAjuste.Hecho(5, false)
        val v = vm()
        v.cargar("A")
        v.abrirAjuste()
        v.cargar("B")
        v.guardarAjuste(5, "Migracion de sellos")
        coVerify(exactly = 0) { repo.ajustar(any(), any(), any(), any()) }
    }

    /**
     * F6: Guardar en la apertura 1, cerrarla, abrir la 2 y guardar en ella. Cuando por fin llega el desenlace de la 1, la 2
     * sigue abierta con su identidad y su foto, sin resultado, y el `finally` de la 1 no le quita el «guardando».
     */
    private fun cerrarYReabrirIgnora(desenlace: ResultadoDeAjuste) {
        val primera = CompletableDeferred<ResultadoDeAjuste>()
        val segunda = CompletableDeferred<ResultadoDeAjuste>()
        val respuestas = ArrayDeque(listOf(primera, segunda))
        coEvery { repo.obtener("c1") } returns Result.success(tarjeta)
        coEvery { repo.ajustar(any(), any(), any(), any()) } coAnswers { respuestas.removeFirst().await() }
        val v = vm()
        v.cargar("c1")
        v.abrirAjuste()
        val apertura1 = v.ajusteAbierto.value
        v.guardarAjuste(5, "Migracion de sellos")
        v.cerrarAjuste()
        v.abrirAjuste()
        val apertura2 = v.ajusteAbierto.value
        assertNotNull(apertura2)
        assertNotEquals(apertura1?.id, apertura2?.id)
        v.guardarAjuste(6, "Segunda apertura")
        assertTrue(v.guardando.value)

        primera.complete(desenlace)

        assertEquals("$desenlace: la apertura 2 sigue intacta y abierta", apertura2, v.ajusteAbierto.value)
        assertNull("$desenlace: sin resultado de la apertura 1", v.resultado.value)
        assertTrue("$desenlace: el finally de la 1 no libera la 2", v.guardando.value)
        coVerify(exactly = 1) { repo.ajustar("c1", 6, "Segunda apertura", tarjeta) }

        segunda.complete(ResultadoDeAjuste.Hecho(6, false))
        assertFalse(v.guardando.value)
    }

    @Test
    fun `mientras guarda, la X no cierra - el desenlace siempre se ve`() {
        val viaje = CompletableDeferred<ResultadoDeAjuste>()
        coEvery { repo.obtener("c1") } returns Result.success(tarjeta)
        coEvery { repo.ajustar(any(), any(), any(), any()) } coAnswers { viaje.await() }
        val v = vm()
        v.cargar("c1")
        v.abrirAjuste()
        v.guardarAjuste(5, "Migracion de sellos")
        v.descartarAjuste()
        assertNotNull(v.ajusteAbierto.value)
        viaje.complete(ResultadoDeAjuste.SinConfirmar)
        assertEquals(ResultadoDeAjuste.SinConfirmar, v.resultado.value)
        v.descartarAjuste()
        assertNull(v.ajusteAbierto.value)
        assertNull(v.resultado.value)
    }

    @Test fun `P1 cerrar y reabrir ignora el Hecho de la apertura anterior`() = cerrarYReabrirIgnora(ResultadoDeAjuste.Hecho(5, false))

    @Test fun `P1 cerrar y reabrir ignora el Cambio de la apertura anterior`() = cerrarYReabrirIgnora(ResultadoDeAjuste.Cambio(6))

    @Test fun `P1 cerrar y reabrir ignora el Apagado de la apertura anterior`() = cerrarYReabrirIgnora(ResultadoDeAjuste.Apagado)

    @Test fun `P1 cerrar y reabrir ignora el SinRed de la apertura anterior`() = cerrarYReabrirIgnora(ResultadoDeAjuste.SinRed)

    @Test fun `P1 cerrar y reabrir ignora el Error de la apertura anterior`() = cerrarYReabrirIgnora(ResultadoDeAjuste.Error("x"))

    /** F7 (mitad del ViewModel): el aviso del 409 no depende de que la recarga deje la lectura en `Listo`. */
    private fun avisoSigue(recarga: Result<TarjetaDeSellos?>, estadoTrasRecarga: EstadoDeSellos) {
        coEvery { repo.obtener("c1") } returnsMany listOf(Result.success(tarjeta), recarga)
        coEvery { repo.ajustar(any(), any(), any(), any()) } returns ResultadoDeAjuste.Cambio(6)
        val v = vm()
        v.cargar("c1")
        v.abrirAjuste()
        v.guardarAjuste(5, "Migracion de sellos")
        assertEquals(estadoTrasRecarga, v.estado.value)
        assertEquals(ResultadoDeAjuste.Cambio(6), v.resultado.value)
    }

    @Test fun `P1 el aviso de un 409 sigue si la recarga dice que los sellos se apagaron`() =
        avisoSigue(Result.success(null), EstadoDeSellos.Oculto)

    @Test fun `P1 el aviso de un 409 sigue si la recarga no tiene red`() =
        avisoSigue(Result.failure(IOException("sin red")), EstadoDeSellos.SinRed)

    // ── Full-testing en la D3 (24-oct), W4: al volver la red el aviso «Sin conexión» se quedaba pegado ──────────────────

    /** Volver a guardar es un acto nuevo: el aviso viejo se va en cuanto sale el reintento, y el reintento sí se manda. */
    @Test
    fun `W4 tras SinRed, volver a guardar limpia el aviso y manda otra vez`() {
        val enVuelo = CompletableDeferred<ResultadoDeAjuste>()
        coEvery { repo.obtener("c1") } returns Result.success(tarjeta)
        var envios = 0
        coEvery { repo.ajustar(any(), any(), any(), any()) } coAnswers { if (envios++ == 0) ResultadoDeAjuste.SinRed else enVuelo.await() }
        val v = vm()
        v.cargar("c1")
        v.abrirAjuste()
        v.guardarAjuste(5, "Migracion de sellos")
        assertEquals(ResultadoDeAjuste.SinRed, v.resultado.value)
        v.guardarAjuste(5, "Migracion de sellos")
        assertNull(v.resultado.value)
        enVuelo.complete(ResultadoDeAjuste.Hecho(5, false))
        coVerify(exactly = 2) { repo.ajustar(any(), any(), any(), any()) }
        assertEquals(ResultadoDeAjuste.Hecho(5, false), v.resultado.value)
    }

    // ── hz:a3cf9914:D28: «Ajustar sellos» con candado (sin `loyalty:adjust` y con el PIN de gerente prendido) ─────────────

    /** El teclado del PIN sin pantalla: cuenta quién lo pide y con qué sello, y contesta lo que diga la prueba. */
    private class CoordinadorFalso : ManagerOverrideCoordinator(mockk(relaxed = true)) {
        val permisos = mutableListOf<String>()
        val sellos = mutableListOf<Long>()

        /** Teclados a la vista: sube al pedirlo y baja al contestar o al retirarlo (la espera se cancela). */
        var abiertos = 0
        private val respuestas = ArrayDeque<CompletableDeferred<String?>>()

        fun contesta(token: String?) = respuestas.addLast(CompletableDeferred(token))

        fun retiene(): CompletableDeferred<String?> = CompletableDeferred<String?>().also { respuestas.addLast(it) }

        override suspend fun autorizarApertura(permission: String, contexto: String?, sello: Long, sigue: () -> Boolean): String? {
            permisos += permission
            sellos += sello
            abiertos++
            try {
                return respuestas.removeFirst().await()
            } finally {
                abiertos--
            }
        }
    }

    private val coordinador = CoordinadorFalso()
    private val ajustes = mockk<TpvSettingsRepository>()
    private val storage = mockk<SecureStorage>()
    private var generacion = 7L

    /** Reloj falso (nanosegundos) del token de la apertura. */
    private var ahora = 0L
    private val vence = 46_000_000_000L

    /** Lo que llegó al repositorio en cada POST: la autorización con que salió. */
    private val enviadas = mutableListOf<AutorizacionDeApertura?>()

    private fun repoContesta(vararg r: ResultadoDeAjuste) {
        val cola = ArrayDeque(r.toList())
        coEvery { repo.ajustar(any(), any(), any(), any(), any()) } coAnswers {
            enviadas += args[4] as AutorizacionDeApertura?
            cola.removeFirst()
        }
    }

    private fun vmConCandado(pinPrendido: Boolean = true, puede: Boolean = false): CustomerStampsViewModel {
        every { roles.canAdjustLoyalty } returns puede
        every { ajustes.managerPinOverrideEnabled } returns MutableStateFlow(pinPrendido)
        every { storage.generacion } answers { generacion }
        return CustomerStampsViewModel(repo, roles, coordinador, ajustes, storage).also { it.reloj = { ahora } }
    }

    /** Ficha de «c1» abierta con candado y su PIN ya tecleado ([token]). */
    private fun abiertoConCandado(token: String = "tok-1"): CustomerStampsViewModel {
        coEvery { repo.obtener("c1") } returns Result.success(tarjeta)
        val v = vmConCandado()
        v.cargar("c1")
        coordinador.contesta(token)
        v.abrirAjuste()
        assertEquals(token, v.ajusteAbierto.value?.autorizacion?.token)
        return v
    }

    @Test
    fun `sin permiso y con PIN prendido el boton sale con candado`() {
        coEvery { repo.obtener("c1") } returns Result.success(tarjeta)
        val v = vmConCandado()
        v.cargar("c1")
        assertEquals(EstadoDeSellos.Listo(tarjeta, puedeAjustar = false, ajusteConPin = true), v.estado.value)
    }

    @Test
    fun `con PIN apagado queda como hoy`() {
        coEvery { repo.obtener("c1") } returns Result.success(tarjeta)
        val v = vmConCandado(pinPrendido = false)
        v.cargar("c1")
        assertEquals(EstadoDeSellos.Listo(tarjeta, puedeAjustar = false), v.estado.value)
        v.abrirAjuste()
        assertTrue("ningun teclado", coordinador.sellos.isEmpty())
    }

    @Test
    fun `con el permiso no hay candado - abre y guarda como hoy, sin teclado`() {
        coEvery { repo.obtener("c1") } returns Result.success(tarjeta)
        repoContesta(ResultadoDeAjuste.Hecho(5, false))
        val v = vmConCandado(puede = true)
        v.cargar("c1")
        assertEquals(EstadoDeSellos.Listo(tarjeta, puedeAjustar = true), v.estado.value)
        v.abrirAjuste()
        assertNotNull(v.ajusteAbierto.value)
        assertNull(v.ajusteAbierto.value?.autorizacion)
        v.guardarAjuste(5, "Migracion de sellos")
        assertEquals(listOf<AutorizacionDeApertura?>(null), enviadas)
        assertTrue("ningun teclado", coordinador.sellos.isEmpty())
        assertEquals(ResultadoDeAjuste.Hecho(5, false), v.resultado.value)
    }

    @Test
    fun `abrir con candado pide el PIN antes del dialogo`() {
        coEvery { repo.obtener("c1") } returns Result.success(tarjeta)
        val v = vmConCandado()
        v.cargar("c1")
        val teclado = coordinador.retiene()
        v.abrirAjuste()
        assertEquals(listOf("loyalty:adjust"), coordinador.permisos)
        assertEquals(listOf(7L), coordinador.sellos)
        assertNull("el dialogo espera al PIN", v.ajusteAbierto.value)
        teclado.complete("tok-1")
        val a = v.ajusteAbierto.value
        assertNotNull(a)
        assertEquals("c1", a?.customerId)
        assertEquals(tarjeta, a?.foto)
        assertEquals(7L, a?.autorizacion?.sello)
        assertEquals("tok-1", a?.autorizacion?.token)
    }

    @Test
    fun `cancelar el PIN no abre el dialogo`() {
        coEvery { repo.obtener("c1") } returns Result.success(tarjeta)
        val v = vmConCandado()
        v.cargar("c1")
        coordinador.contesta(null)
        v.abrirAjuste()
        assertNull(v.ajusteAbierto.value)
    }

    @Test
    fun `dos toques - un teclado y un trabajo`() {
        coEvery { repo.obtener("c1") } returns Result.success(tarjeta)
        val v = vmConCandado()
        v.cargar("c1")
        val teclado = coordinador.retiene()
        v.abrirAjuste()
        v.abrirAjuste()
        assertEquals(1, coordinador.sellos.size)
        assertEquals(1, coordinador.abiertos)
        teclado.complete("tok-1")
        assertEquals("una sola apertura", 1L, v.ajusteAbierto.value?.id)
    }

    @Test
    fun `cerrar con el teclado abierto - teclado retirado y cero peticiones`() {
        coEvery { repo.obtener("c1") } returns Result.success(tarjeta)
        repoContesta(ResultadoDeAjuste.Hecho(5, false))
        val v = vmConCandado()
        v.cargar("c1")
        val teclado = coordinador.retiene()
        v.abrirAjuste()
        assertEquals(1, coordinador.abiertos)
        v.cerrarAjuste()
        assertEquals("el teclado se retira", 0, coordinador.abiertos)
        teclado.complete("tok-tarde")
        assertNull(v.ajusteAbierto.value)
        v.guardarAjuste(5, "Migracion de sellos")
        assertTrue(enviadas.isEmpty())
    }

    @Test
    fun `cerrar con el segundo teclado abierto - teclado retirado y cero peticiones`() {
        val v = abiertoConCandado()
        repoContesta(ResultadoDeAjuste.Hecho(5, false))
        ahora += vence
        coordinador.retiene()
        v.guardarAjuste(5, "Migracion de sellos")
        assertEquals(1, coordinador.abiertos)
        assertTrue(v.guardando.value)
        v.cerrarAjuste()
        assertEquals("el teclado se retira", 0, coordinador.abiertos)
        assertFalse(v.guardando.value)
        assertTrue(enviadas.isEmpty())
        assertNull("sin aviso", v.resultado.value)
    }

    /**
     * C1: el PIN de renovación ya se entregó y el diálogo se cierra ANTES de que «Guardar» se reanude. Dentro de una corrutina sin
     * despachador lo que se reanuda espera su turno en orden: el teclado entrega el token (y deja «Guardar» en la fila), luego el
     * cierre y luego «Guardar».
     */
    @Test
    fun `el PIN de renovacion llega y el dialogo se cierra antes de seguir - cero POST y sin aviso`() {
        val v = abiertoConCandado()
        repoContesta(ResultadoDeAjuste.Hecho(5, false))
        ahora += vence
        val teclado = coordinador.retiene()
        v.guardarAjuste(5, "Migracion de sellos")
        CoroutineScope(Dispatchers.Unconfined).launch {
            teclado.complete("tok-2")
            launch { v.cerrarAjuste() }
        }
        assertEquals("el de abrir y el de renovar", 2, coordinador.sellos.size)
        assertTrue("ningun POST", enviadas.isEmpty())
        assertNull("sin aviso", v.resultado.value)
        assertFalse(v.guardando.value)
    }

    /** C3: el dueño apagó «PIN de gerente» con la ficha abierta: al tocar no sale teclado y el candado desaparece. */
    @Test
    fun `PIN de gerente apagado al tocar el candado - ningun teclado y el boton sin candado`() {
        coEvery { repo.obtener("c1") } returns Result.success(tarjeta)
        val v = vmConCandado()
        v.cargar("c1")
        assertEquals(EstadoDeSellos.Listo(tarjeta, puedeAjustar = false, ajusteConPin = true), v.estado.value)
        every { ajustes.managerPinOverrideEnabled } returns MutableStateFlow(false)
        coordinador.contesta("tok-1")
        v.abrirAjuste()
        assertTrue("ningun teclado", coordinador.sellos.isEmpty())
        assertNull(v.ajusteAbierto.value)
        assertEquals(EstadoDeSellos.Listo(tarjeta, puedeAjustar = false), v.estado.value)
    }

    @Test
    fun `Guardar, cerrar y llega el 403 renovable - cero teclados y cero POST mas`() {
        val v = abiertoConCandado()
        val enVuelo = CompletableDeferred<ResultadoDeAjuste>()
        coEvery { repo.ajustar(any(), any(), any(), any(), any()) } coAnswers {
            enviadas += args[4] as AutorizacionDeApertura?
            enVuelo.await()
        }
        v.guardarAjuste(5, "Migracion de sellos")
        v.cerrarAjuste()
        enVuelo.complete(ResultadoDeAjuste.PinOtraVez)
        assertEquals("solo el teclado de abrir", 1, coordinador.sellos.size)
        assertEquals(1, enviadas.size)
        assertNull(v.resultado.value)
        assertFalse(v.guardando.value)
    }

    @Test
    fun `cerrar A y abrir B con el mismo ViewModel - B no lleva el token de A`() {
        val tarjetaB = tarjeta.copy(stampsEarned = 7, stampCardId = "card-B")
        coEvery { repo.obtener("A") } returns Result.success(tarjeta)
        coEvery { repo.obtener("B") } returns Result.success(tarjetaB)
        repoContesta(ResultadoDeAjuste.Hecho(5, false))
        val v = vmConCandado()
        v.cargar("A")
        coordinador.contesta("tok-A")
        v.abrirAjuste()
        v.cerrarAjuste()
        v.cargar("B")
        coordinador.contesta("tok-B")
        v.abrirAjuste()
        v.guardarAjuste(5, "Migracion de sellos")
        coVerify(exactly = 1) { repo.ajustar("B", 5, "Migracion de sellos", tarjetaB, any()) }
        assertEquals(listOf("tok-B"), enviadas.map { it?.token })
    }

    @Test
    fun `Guardar tras vencer pide el PIN con el sello de la apertura`() {
        val v = abiertoConCandado()
        repoContesta(ResultadoDeAjuste.Hecho(5, false))
        ahora += vence
        coordinador.contesta("tok-2")
        v.guardarAjuste(5, "Migracion de sellos")
        assertEquals(listOf(7L, 7L), coordinador.sellos)
        assertEquals(listOf("tok-2"), enviadas.map { it?.token })
        assertEquals(7L, enviadas.single()?.sello)
        assertEquals(ResultadoDeAjuste.Hecho(5, false), v.resultado.value)
        assertNull(v.ajusteAbierto.value)
    }

    /** El segundo PIN va con el sello de la APERTURA: si ya entró otra persona, ni teclado ni POST. */
    @Test
    fun `Guardar tras vencer con otra persona adentro no pide el PIN ni manda`() {
        val v = abiertoConCandado()
        repoContesta(ResultadoDeAjuste.Hecho(5, false))
        ahora += vence
        generacion = 8L
        v.guardarAjuste(5, "Migracion de sellos")
        assertEquals("ningun segundo teclado", listOf(7L), coordinador.sellos)
        assertTrue(enviadas.isEmpty())
        assertEquals(ResultadoDeAjuste.SinAutorizar, v.resultado.value)
    }

    @Test
    fun `SinAutorizar deja el dialogo abierto, gris y con Guardar disponible`() {
        val v = abiertoConCandado()
        val apertura = v.ajusteAbierto.value?.id
        ahora += vence
        coordinador.contesta(null)
        v.guardarAjuste(5, "Migracion de sellos")
        assertEquals(ResultadoDeAjuste.SinAutorizar, v.resultado.value)
        assertEquals(apertura, v.ajusteAbierto.value?.id)
        assertFalse(v.guardando.value)
        assertTrue(enviadas.isEmpty())
        // Guardar sigue disponible: el siguiente toque vuelve a pedir el PIN y manda.
        repoContesta(ResultadoDeAjuste.Hecho(5, false))
        coordinador.contesta("tok-3")
        v.guardarAjuste(5, "Migracion de sellos")
        assertEquals(3, coordinador.sellos.size)
        assertEquals(listOf("tok-3"), enviadas.map { it?.token })
        assertEquals(ResultadoDeAjuste.Hecho(5, false), v.resultado.value)
    }

    @Test
    fun `PinOtraVez pide el PIN otra vez una sola vez`() {
        val v = abiertoConCandado()
        repoContesta(ResultadoDeAjuste.PinOtraVez, ResultadoDeAjuste.Hecho(5, false))
        coordinador.contesta("tok-2")
        v.guardarAjuste(5, "Migracion de sellos")
        assertEquals(listOf(7L, 7L), coordinador.sellos)
        assertEquals(listOf("tok-1", "tok-2"), enviadas.map { it?.token })
        assertEquals(ResultadoDeAjuste.Hecho(5, false), v.resultado.value)
    }

    @Test
    fun `PinOtraVez dos veces da SinAutorizar sin bucle`() {
        val v = abiertoConCandado()
        repoContesta(ResultadoDeAjuste.PinOtraVez, ResultadoDeAjuste.PinOtraVez)
        coordinador.contesta("tok-2")
        v.guardarAjuste(5, "Migracion de sellos")
        assertEquals(2, enviadas.size)
        assertEquals(2, coordinador.sellos.size)
        assertEquals(ResultadoDeAjuste.SinAutorizar, v.resultado.value)
        assertNotNull(v.ajusteAbierto.value)
        assertFalse(v.guardando.value)
    }

    /** A lo más UN PIN de renovación por «Guardar»: el del token vencido ya lo gastó, el 403 renovable no pide otro. */
    @Test
    fun `Guardar tras vencer y PinOtraVez da SinAutorizar con un solo teclado mas`() {
        val v = abiertoConCandado()
        repoContesta(ResultadoDeAjuste.PinOtraVez)
        ahora += vence
        coordinador.contesta("tok-2")
        v.guardarAjuste(5, "Migracion de sellos")
        assertEquals("el de abrir y uno mas", listOf(7L, 7L), coordinador.sellos)
        assertEquals(listOf("tok-2"), enviadas.map { it?.token })
        assertEquals(ResultadoDeAjuste.SinAutorizar, v.resultado.value)
        assertNotNull(v.ajusteAbierto.value)
        assertFalse(v.guardando.value)
    }

    @Test
    fun `Error del repositorio sale en rojo con su texto y sin teclado`() {
        val v = abiertoConCandado()
        repoContesta(ResultadoDeAjuste.Error("This venue does not have access to the LOYALTY_PROGRAM feature."))
        v.guardarAjuste(5, "Migracion de sellos")
        assertEquals(ResultadoDeAjuste.Error("This venue does not have access to the LOYALTY_PROGRAM feature."), v.resultado.value)
        assertEquals("solo el teclado de abrir", 1, coordinador.sellos.size)
        assertEquals(listOf("tok-1"), enviadas.map { it?.token })
        // El token ya se gastó: la apertura sigue abierta con su sello y sin token.
        assertNotNull(v.ajusteAbierto.value)
        assertNull(v.ajusteAbierto.value?.autorizacion?.token)
        assertEquals(7L, v.ajusteAbierto.value?.autorizacion?.sello)
    }
}
