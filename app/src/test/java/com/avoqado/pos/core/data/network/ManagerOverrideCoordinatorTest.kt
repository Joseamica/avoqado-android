package com.avoqado.pos.core.data.network

import com.avoqado.pos.dactilar.DedoAPin
import com.avoqado.pos.dactilar.DedoDePrueba
import com.avoqado.pos.dactilar.DelDedo
import com.avoqado.pos.dactilar.HuellaDelPin
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Provider
import kotlin.concurrent.thread

/**
 * Carreras del teclado de autorización.
 *
 * 🔴 Estas son las que la auditoría (2026-08-16) señaló como no cubiertas: el
 * flujo feliz de UNA acción pasaba todos los tests, pero los defectos vivían en
 * la FILA — dos acciones bloqueadas a la vez, con un teclado que se cierra por
 * un camino distinto a "autorizado".
 *
 * `awaitToken` BLOQUEA su hilo a propósito (es lo que permite que el reintento
 * llegue al ViewModel que hizo la llamada), y su timeout corre en tiempo real.
 * Por eso aquí se usan hilos de verdad y un tope de milisegundos, no `runTest`
 * con tiempo virtual: con el scheduler de pruebas esto se deadlockea.
 */
class ManagerOverrideCoordinatorTest {

    /** Tope diminuto: el de producción son 2 minutos. */
    private class TestCoordinator(
        repository: PermissionOverrideRepository,
        override val promptTimeoutMs: Long = 30_000L,
        dedoAPin: DedoAPin? = null,
    ) : ManagerOverrideCoordinator(repository, dedoAPin?.let { d -> Provider { d } })

    private fun repoReturning(vararg results: OverrideResult): PermissionOverrideRepository {
        val repo = mockk<PermissionOverrideRepository>()
        var i = 0
        coEvery { repo.requestToken(any(), any(), any(), any()) } answers {
            results[minOf(i++, results.size - 1)]
        }
        return repo
    }

    /** Espera a que el teclado aparezca; falla rápido si no llega. */
    private fun ManagerOverrideCoordinator.esperarTeclado(): ManagerOverrideCoordinator.Prompt {
        val limite = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < limite) {
            prompt.value?.let { return it }
            Thread.sleep(5)
        }
        error("El teclado nunca apareció")
    }

    /**
     * El defecto original: `submitPin` leía el deferred y el permiso por
     * separado, así que el token pedido para una acción podía completar la
     * espera de otra. Con la captura única, el permiso que viaja al server es
     * SIEMPRE el del teclado que se está mostrando.
     */
    @Test
    fun `el permiso que se pide es el del teclado vivo`() {
        val repo = mockk<PermissionOverrideRepository>()
        val pedidos = mutableListOf<String>()
        coEvery { repo.requestToken(any(), any(), any()) } answers {
            pedidos.add(thirdArg())
            OverrideResult.Granted("tok", "Laura")
        }
        val coordinator = TestCoordinator(repo)

        var token: String? = null
        val listo = CountDownLatch(1)
        thread { token = coordinator.awaitToken("orders:merge"); listo.countDown() }

        coordinator.esperarTeclado()
        runBlocking { coordinator.submitPin("venue_1", "1234") }

        assertTrue(listo.await(3, TimeUnit.SECONDS))
        assertEquals("tok", token)
        assertEquals(listOf("orders:merge"), pedidos)
    }

    /**
     * Una cancelación que llega TARDE —su teclado ya se cerró— no puede tumbar
     * la espera de la acción que venía en la fila.
     */
    @Test
    fun `cancelar con un id viejo no afecta al teclado siguiente`() {
        val coordinator = TestCoordinator(repoReturning(OverrideResult.Granted("tok_a", "Laura")))

        val listoA = CountDownLatch(1)
        thread { coordinator.awaitToken("orders:merge"); listoA.countDown() }
        val idA = coordinator.esperarTeclado().id

        runBlocking { coordinator.submitPin("venue_1", "1234") }
        assertTrue(listoA.await(3, TimeUnit.SECONDS))

        // B toma el turno.
        var tokenB: String? = "sin-resolver"
        val listoB = CountDownLatch(1)
        thread { tokenB = coordinator.awaitToken("payments:refund"); listoB.countDown() }
        val idB = coordinator.esperarTeclado().id
        assertNotEquals(idA, idB)

        // Llega la cancelación tardía de A: B no se entera.
        coordinator.cancel(idA)
        Thread.sleep(100)
        assertEquals(1, listoB.count)
        assertEquals(idB, coordinator.prompt.value?.id)

        // Y la cancelación de B sí la resuelve.
        coordinator.cancel(idB)
        assertTrue(listoB.await(3, TimeUnit.SECONDS))
        assertNull(tokenB)
    }

    /**
     * Sin tope, un teclado que nadie contesta dejaba el hilo de red bloqueado
     * PARA SIEMPRE con el Mutex tomado, y todo 403 posterior se encolaba detrás.
     */
    @Test
    fun `la espera vence sola y libera la fila`() {
        val coordinator = TestCoordinator(repoReturning(OverrideResult.Granted("tok_b", "Laura")), promptTimeoutMs = 150L)

        var tokenA: String? = "sin-resolver"
        val listoA = CountDownLatch(1)
        thread { tokenA = coordinator.awaitToken("orders:merge"); listoA.countDown() }

        // Nadie contesta.
        assertTrue("la espera debió vencer sola", listoA.await(3, TimeUnit.SECONDS))
        assertNull(tokenA)
        assertNull(coordinator.prompt.value)

        // La fila quedó libre: la siguiente acción SÍ consigue su teclado.
        var tokenB: String? = null
        val listoB = CountDownLatch(1)
        thread { tokenB = coordinator.awaitToken("payments:refund"); listoB.countDown() }
        assertEquals("payments:refund", coordinator.esperarTeclado().permission)

        runBlocking { coordinator.submitPin("venue_1", "1234") }
        assertTrue(listoB.await(3, TimeUnit.SECONDS))
        assertEquals("tok_b", tokenB)
    }

    // MARK: - El PIN pedido POR ADELANTADO (al TOCAR el botón con candado)
    //
    // 🔴 Antes el teclado sólo salía cuando el server rechazaba: o sea después
    // de que el cajero llenó importe, motivo y propina. Si el encargado no
    // estaba cerca, todo ese trabajo se perdía.

    @Test
    fun `preauthorize muestra el teclado y devuelve true al autorizar`() {
        val coordinator = TestCoordinator(repoReturning(OverrideResult.Granted("tok", "Laura")))

        var autorizado: Boolean? = null
        val listo = CountDownLatch(1)
        thread {
            autorizado = runBlocking { coordinator.preauthorize("payments:refund") }
            listo.countDown()
        }

        assertEquals("payments:refund", coordinator.esperarTeclado().permission)
        runBlocking { coordinator.submitPin("venue_1", "1234") }

        assertTrue(listo.await(3, TimeUnit.SECONDS))
        assertEquals(true, autorizado)
    }

    /** Autoriza el teclado que esté a la vista y devuelve lo que preauthorize respondió. */
    private fun preautorizar(
        coordinator: ManagerOverrideCoordinator,
        permiso: String,
        llave: String? = null,
        contexto: String? = null,
    ): Boolean? {
        var autorizado: Boolean? = null
        val listo = CountDownLatch(1)
        thread { autorizado = runBlocking { coordinator.preauthorize(permiso, llave, contexto) }; listo.countDown() }
        coordinator.esperarTeclado()
        runBlocking { coordinator.submitPin("venue_1", "1234") }
        assertTrue(listo.await(3, TimeUnit.SECONDS))
        return autorizado
    }

    @Test
    fun `5b el operationKey viaja al servidor y la preautorizacion se guarda con su llave`() {
        val repo = mockk<PermissionOverrideRepository>()
        val llaves = mutableListOf<String?>()
        coEvery { repo.requestToken(any(), any(), any(), any()) } answers {
            llaves.add(arg<String?>(3))
            OverrideResult.Granted("tok${llaves.size}", "Laura")
        }
        val coordinator = TestCoordinator(repo)

        assertEquals(true, preautorizar(coordinator, "discounts:apply", "descuento-cliente:c:d:1000"))
        assertEquals(listOf<String?>("descuento-cliente:c:d:1000"), llaves)

        // Otra llave (otro monto) no reusa la anterior: pide su propio PIN y su propio token.
        assertNull(coordinator.tomarPreautorizado("discounts:apply", "descuento-cliente:c:d:1200"))
        assertEquals(true, preautorizar(coordinator, "discounts:apply", "descuento-cliente:c:d:1200"))
        assertEquals(2, llaves.size)

        // La de :1000 fue reemplazada por la de :1200 (una sola preautorización viva), y se entrega una vez.
        assertEquals("tok2", coordinator.tomarPreautorizado("discounts:apply", "descuento-cliente:c:d:1200"))
        assertNull(coordinator.tomarPreautorizado("discounts:apply", "descuento-cliente:c:d:1200"))
    }

    @Test
    fun `5b preauthorize con la misma llave viva no vuelve a pedir PIN`() {
        val coordinator = TestCoordinator(repoReturning(OverrideResult.Granted("tok", "Laura")))
        preautorizar(coordinator, "discounts:apply", "k1")

        assertEquals(true, runBlocking { coordinator.preauthorize("discounts:apply", "k1") })
        assertNull(coordinator.prompt.value)
    }

    @Test
    fun `5c cortesia sin operationKey funciona igual`() {
        val repo = mockk<PermissionOverrideRepository>()
        val llaves = mutableListOf<String?>()
        coEvery { repo.requestToken(any(), any(), any(), any()) } answers {
            llaves.add(arg<String?>(3))
            OverrideResult.Granted("tok", "Laura")
        }
        val coordinator = TestCoordinator(repo)

        assertEquals(true, preautorizar(coordinator, "orders:comp"))
        assertEquals(listOf<String?>(null), llaves)
        assertEquals("tok", coordinator.tomarPreautorizado("orders:comp"))
    }

    @Test
    fun `5d el contexto llega al teclado, y sin contexto queda el texto de hoy`() {
        val coordinator = TestCoordinator(repoReturning(OverrideResult.Granted("tok", "Laura")))
        var visto: ManagerOverrideCoordinator.Prompt? = null
        val listo = CountDownLatch(1)
        thread {
            runBlocking { coordinator.preauthorize("discounts:apply", "k", "Descuento de Cecilia −\$10.00") }
            listo.countDown()
        }
        visto = coordinator.esperarTeclado()
        runBlocking { coordinator.submitPin("venue_1", "1234") }
        assertTrue(listo.await(3, TimeUnit.SECONDS))
        assertEquals("Descuento de Cecilia −\$10.00", visto?.contexto)

        val otro = TestCoordinator(repoReturning(OverrideResult.Granted("tok", "Laura")))
        val l2 = CountDownLatch(1)
        thread { runBlocking { otro.preauthorize("payments:refund") }; l2.countDown() }
        assertNull(otro.esperarTeclado().contexto)
        runBlocking { otro.submitPin("venue_1", "1234") }
        assertTrue(l2.await(3, TimeUnit.SECONDS))
    }

    /** Si canceló, quien llamó tiene que poder NO abrir el formulario. */
    @Test
    fun `preauthorize devuelve false si el usuario cancela`() {
        val coordinator = TestCoordinator(repoReturning(OverrideResult.Granted("tok", "Laura")))

        var autorizado: Boolean? = null
        val listo = CountDownLatch(1)
        thread {
            autorizado = runBlocking { coordinator.preauthorize("payments:refund") }
            listo.countDown()
        }

        coordinator.cancel(coordinator.esperarTeclado().id)

        assertTrue(listo.await(3, TimeUnit.SECONDS))
        assertEquals(false, autorizado)
    }

    /**
     * 🔴 El PIN se pide UNA vez por acción. Sin reusar el token adelantado, el
     * 403 de la petición real sacaría un SEGUNDO teclado por el mismo reembolso.
     */
    @Test
    fun `el token adelantado lo consume el 403 sin sacar otro teclado`() {
        val coordinator = TestCoordinator(repoReturning(OverrideResult.Granted("tok_pre", "Laura")))

        val listo = CountDownLatch(1)
        thread { runBlocking { coordinator.preauthorize("payments:refund") }; listo.countDown() }
        coordinator.esperarTeclado()
        runBlocking { coordinator.submitPin("venue_1", "1234") }
        assertTrue(listo.await(3, TimeUnit.SECONDS))

        // El interceptor pide el token: sale el MISMO, y sin teclado.
        val token = coordinator.awaitToken("payments:refund")

        assertEquals("tok_pre", token)
        assertNull("no debió aparecer un segundo teclado", coordinator.prompt.value)
    }

    /** Y de un solo uso: el segundo 403 vuelve a pedir PIN. */
    @Test
    fun `el token adelantado sirve UNA vez`() {
        val coordinator = TestCoordinator(repoReturning(OverrideResult.Granted("tok_pre", "Laura")))

        val listo = CountDownLatch(1)
        thread { runBlocking { coordinator.preauthorize("payments:refund") }; listo.countDown() }
        coordinator.esperarTeclado()
        runBlocking { coordinator.submitPin("venue_1", "1234") }
        assertTrue(listo.await(3, TimeUnit.SECONDS))

        assertEquals("tok_pre", coordinator.awaitToken("payments:refund"))

        // El segundo intento ya no tiene token guardado: teclado.
        val segundo = CountDownLatch(1)
        thread { coordinator.awaitToken("payments:refund"); segundo.countDown() }
        assertEquals("payments:refund", coordinator.esperarTeclado().permission)
        coordinator.cancel()
        assertTrue(segundo.await(3, TimeUnit.SECONDS))
    }

    /**
     * 🔴 Un token de UN permiso no puede saldar el 403 de OTRO. En el server es
     * de un solo uso y de un solo permiso: reusarlo cruzado sólo lo quemaría y
     * dejaría la acción real sin autorizar.
     */
    @Test
    fun `el token adelantado no sirve para otro permiso`() {
        val coordinator = TestCoordinator(repoReturning(OverrideResult.Granted("tok_pre", "Laura")))

        val listo = CountDownLatch(1)
        thread { runBlocking { coordinator.preauthorize("payments:refund") }; listo.countDown() }
        coordinator.esperarTeclado()
        runBlocking { coordinator.submitPin("venue_1", "1234") }
        assertTrue(listo.await(3, TimeUnit.SECONDS))

        val otro = CountDownLatch(1)
        thread { coordinator.awaitToken("orders:merge"); otro.countDown() }

        assertEquals("orders:merge", coordinator.esperarTeclado().permission)
        coordinator.cancel()
        assertTrue(otro.await(3, TimeUnit.SECONDS))
    }

    /**
     * 🔴 El token del server vive 60 s. Mandar uno vencido es PEOR que no mandar
     * ninguno: la petición saldría CON el header y el guard del interceptor
     * apagaría el teclado justo cuando hacía falta.
     */
    @Test
    fun `un token adelantado vencido se descarta y el teclado vuelve a salir`() {
        val coordinator = object : ManagerOverrideCoordinator(
            repoReturning(OverrideResult.Granted("tok_viejo", "Laura")),
        ) {
            override val promptTimeoutMs: Long = 30_000L
            override val preauthTtlMs: Long = 1L
        }

        val listo = CountDownLatch(1)
        thread { runBlocking { coordinator.preauthorize("payments:refund") }; listo.countDown() }
        coordinator.esperarTeclado()
        runBlocking { coordinator.submitPin("venue_1", "1234") }
        assertTrue(listo.await(3, TimeUnit.SECONDS))

        Thread.sleep(20) // se pasa del TTL

        val otro = CountDownLatch(1)
        thread { coordinator.awaitToken("payments:refund"); otro.countDown() }
        assertEquals("payments:refund", coordinator.esperarTeclado().permission)
        coordinator.cancel()
        assertTrue(otro.await(3, TimeUnit.SECONDS))
    }

    /**
     * Codex D24 r1 #2: el teclado A vence y la acción B de la fila instala el suyo; antes de que la pantalla se redibuje,
     * el encargado toca «Autorizar» en A. Sin el id, ese PIN sacaba un token para B (quizá un reembolso) que nadie vio.
     */
    @Test
    fun `un envio con el id de un teclado ya cerrado no autoriza al siguiente`() {
        val repo = mockk<PermissionOverrideRepository>()
        val pedidos = mutableListOf<String>()
        coEvery { repo.requestToken(any(), any(), any()) } answers {
            pedidos.add(thirdArg())
            OverrideResult.Granted("tok", "Laura")
        }
        val coordinator = TestCoordinator(repo, promptTimeoutMs = 150L)

        val listoA = CountDownLatch(1)
        thread { coordinator.awaitToken("orders:merge"); listoA.countDown() }
        val idA = coordinator.esperarTeclado().id
        assertTrue("A vence solo", listoA.await(3, TimeUnit.SECONDS))

        var tokenB: String? = "sin-resolver"
        val listoB = CountDownLatch(1)
        thread { tokenB = coordinator.awaitToken("payments:refund"); listoB.countDown() }
        val limite = System.currentTimeMillis() + 3_000
        while (coordinator.prompt.value?.permission != "payments:refund" && System.currentTimeMillis() < limite) Thread.sleep(5)
        val idB = coordinator.prompt.value?.id
        assertNotEquals(idA, idB)

        val tardio = runBlocking { coordinator.submitPin("venue_1", "1234", idA) }

        assertEquals(OverrideResult.Failed("La acción ya no está esperando autorización."), tardio)
        assertEquals("no se pidió ningún token", emptyList<String>(), pedidos)
        assertEquals(1, listoB.count)
        assertEquals(idB, coordinator.prompt.value?.id)

        runBlocking { coordinator.submitPin("venue_1", "1234", idB) }
        assertTrue(listoB.await(3, TimeUnit.SECONDS))
        assertEquals("tok", tokenB)
        assertEquals(listOf("payments:refund"), pedidos)
    }

    /** Sin teclado vivo, teclear no puede resolverle a nadie. */
    @Test
    fun `enviar sin teclado vivo falla con mensaje, sin tocar la red`() {
        val coordinator = TestCoordinator(repoReturning(OverrideResult.Granted("tok", "Laura")))

        val result = runBlocking { coordinator.submitPin("venue_1", "1234") }

        assertEquals(
            OverrideResult.Failed("La acción ya no está esperando autorización."),
            result,
        )
    }

    // MARK: - La autorización de una apertura (hz:a3cf9914:D28)
    //
    // El formulario con candado pide el PIN al tocar y el token es SUYO: no pasa por el almacén global, y el PIN sale con el
    // sello de la sesión de esa apertura.

    /** Como [repoReturning], pero casa también con la huella y el sello (los stubs viejos sólo casan con `null`). */
    private fun repoDeApertura(vararg results: OverrideResult): PermissionOverrideRepository {
        val repo = mockk<PermissionOverrideRepository>()
        var i = 0
        coEvery { repo.requestToken(any(), any(), any(), any(), any(), any()) } answers {
            results[minOf(i++, results.size - 1)]
        }
        return repo
    }

    /** Lanza [autorizarApertura] en su hilo; el resultado queda en [Apertura.token] al soltarse [Apertura.listo]. */
    private class Apertura {
        @Volatile var token: String? = "sin-resolver"
        val listo = CountDownLatch(1)
    }

    private fun abrir(
        coordinator: ManagerOverrideCoordinator,
        permiso: String = "customers:create",
        sello: Long = 7L,
        sigue: () -> Boolean = { true },
    ): Apertura = Apertura().also { a ->
        thread {
            a.token = runBlocking { coordinator.autorizarApertura(permiso, sello = sello, sigue = sigue) }
            a.listo.countDown()
        }
    }

    @Test
    fun `autorizarApertura entrega el token a quien lo pidio y no lo guarda`() {
        val coordinator = TestCoordinator(repoDeApertura(OverrideResult.Granted("tok", "Laura")))

        val apertura = abrir(coordinator)
        coordinator.esperarTeclado()
        runBlocking { coordinator.submitPin("venue_1", "1234") }

        assertTrue(apertura.listo.await(3, TimeUnit.SECONDS))
        assertEquals("tok", apertura.token)
        assertNull("el teclado se cierra al entregar", coordinator.prompt.value)
        assertNull("no queda en el almacén global", coordinator.tomarPreautorizado("customers:create"))
    }

    @Test
    fun `autorizarApertura se retira si la sesion cambia con el teclado abierto`() {
        val repo = repoDeApertura(OverrideResult.Granted("tok", "Laura"))
        val coordinator = TestCoordinator(repo)
        val sigue = AtomicBoolean(true)

        val apertura = abrir(coordinator, sigue = { sigue.get() })
        coordinator.esperarTeclado()
        sigue.set(false)

        assertTrue("se retira en menos de 1 s", apertura.listo.await(1, TimeUnit.SECONDS))
        assertNull(apertura.token)
        assertNull(coordinator.prompt.value)
        assertEquals(
            "un PIN tardío no autoriza a nadie",
            OverrideResult.Failed("La acción ya no está esperando autorización."),
            runBlocking { coordinator.submitPin("venue_1", "1234") },
        )
        coVerify(exactly = 0) { repo.requestToken(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `autorizarApertura cancelada por la pantalla retira el teclado`() {
        val repo = repoDeApertura(OverrideResult.Granted("tok", "Laura"))
        val coordinator = TestCoordinator(repo)
        val alcance = CoroutineScope(Dispatchers.Default)

        val espera = alcance.launch { coordinator.autorizarApertura("customers:create", sello = 7L, sigue = { true }) }
        coordinator.esperarTeclado()
        espera.cancel()
        runBlocking { withTimeout(1_000) { espera.join() } }

        assertNull(coordinator.prompt.value)
        assertEquals(
            OverrideResult.Failed("La acción ya no está esperando autorización."),
            runBlocking { coordinator.submitPin("venue_1", "1234") },
        )
        coVerify(exactly = 0) { repo.requestToken(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `autorizarApertura manda el PIN con el sello de la apertura`() {
        val repo = repoDeApertura(OverrideResult.Granted("tok", "Laura"))
        val coordinator = TestCoordinator(repo)

        val apertura = abrir(coordinator, sello = 7L)
        coordinator.esperarTeclado()
        runBlocking { coordinator.submitPin("venue_1", "1234") }

        assertTrue(apertura.listo.await(3, TimeUnit.SECONDS))
        coVerify(exactly = 1) { repo.requestToken(any(), any(), "customers:create", any(), any(), selloEsperado = 7L) }
    }

    // MARK: - El dedo en la autorización (hz:45c542ef:D1)

    private val dedo = DedoDePrueba("venue_1")
    private val suMensaje = "No pude usar tu huella: escribe tu PIN"

    /** Abre el teclado con [permiso] (y su [llave]), manda [pin] con [d] y lo cierra si no autorizó. */
    private fun autorizarCon(
        coordinator: ManagerOverrideCoordinator,
        pin: String,
        d: DelDedo?,
        permiso: String = "orders:merge",
        llave: String? = null,
    ): OverrideResult {
        val listo = CountDownLatch(1)
        thread { runBlocking { coordinator.preauthorize(permiso, llave) }; listo.countDown() }
        val id = coordinator.esperarTeclado().id
        val r = runBlocking { coordinator.submitPin("venue_1", pin, id, d) }
        if (r !is OverrideResult.Granted) coordinator.cancel(id)
        assertTrue(listo.await(3, TimeUnit.SECONDS))
        return r
    }

    private fun repoQueContesta(vararg r: OverrideResult): Pair<PermissionOverrideRepository, MutableList<HuellaDelPin?>> {
        val repo = mockk<PermissionOverrideRepository>()
        val huellas = mutableListOf<HuellaDelPin?>()
        var i = 0
        coEvery { repo.requestToken(any(), any(), any(), any(), any()) } answers {
            huellas.add(arg(4))
            r[minOf(i++, r.size - 1)]
        }
        return repo to huellas
    }

    @Test
    fun `PrimeraVez con el PIN de otra persona entra esa persona y no guarda`() {
        val (repo, huellas) = repoQueContesta(OverrideResult.Granted("tok", "Otra", "sv-otra"))
        val primera = dedo.primeraVez()

        val r = autorizarCon(TestCoordinator(repo, dedoAPin = dedo.dedoAPin), "5555", primera)

        assertTrue(r is OverrideResult.Granted)
        assertEquals("lo tecleado va sin huella: autoriza quien diga el PIN", listOf<HuellaDelPin?>(null), huellas)
        assertNull(dedo.guardado())
    }

    @Test
    fun `PrimeraVez con su PIN guarda`() {
        val (repo, _) = repoQueContesta(OverrideResult.Granted("tok", "Persona", "sv-1"))

        autorizarCon(TestCoordinator(repo, dedoAPin = dedo.dedoAPin), "1234", dedo.primeraVez())

        assertEquals("1234", dedo.guardado())
    }

    /** Un SERVIDOR viejo no dice quién autorizó: no se sabe si el PIN es de la persona del dedo, así que no se guarda. */
    @Test
    fun `PrimeraVez sin authorizedById no guarda`() {
        val (repo, _) = repoQueContesta(OverrideResult.Granted("tok", "Persona"))

        autorizarCon(TestCoordinator(repo, dedoAPin = dedo.dedoAPin), "1234", dedo.primeraVez())

        assertNull(dedo.guardado())
    }

    /** Con el mismo grupo y la misma llave de operación que un PIN tecleado; sólo cambia de quién es el PIN. */
    @Test
    fun `MandarPin manda la huella con su revisión`() {
        val repo = mockk<PermissionOverrideRepository>()
        coEvery { repo.requestToken(any(), any(), any(), any(), any()) } returns OverrideResult.Granted("tok", "Persona", "sv-1")
        val mandar = dedo.conPinGuardado("4321")

        val r = autorizarCon(TestCoordinator(repo, dedoAPin = dedo.dedoAPin), mandar.pin, mandar, "discounts:apply", "descuento:c:d:1000")

        coVerify(exactly = 1) { repo.requestToken("venue_1", "4321", "discounts:apply", "descuento:c:d:1000", dedo.suHuella) }
        assertEquals("sv-1", (r as OverrideResult.Granted).authorizedById)
    }

    /** El aviso sale sin esperar la lista de la sucursal (que aquí no contesta nunca). */
    @Test
    fun `MandarPin con HUELLA_PIN_VIEJO quita de la cajita y avisa`() {
        val (repo, _) = repoQueContesta(OverrideResult.Failed(suMensaje, DedoAPin.HUELLA_PIN_VIEJO))
        val mandar = dedo.conPinGuardado("4321")

        val r = autorizarCon(TestCoordinator(repo, dedoAPin = dedo.dedoAPin), mandar.pin, mandar)

        assertEquals(OverrideResult.Failed(suMensaje, DedoAPin.HUELLA_PIN_VIEJO), r)
        dedo.esperarQueSeQuite()
        coVerify(timeout = 5_000) { dedo.sinc.pedirAhora("venue_1", true) }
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
            val (repo, _) = repoQueContesta(fallo)

            assertEquals(fallo, autorizarCon(TestCoordinator(repo, dedoAPin = dedo.dedoAPin), mandar.pin, mandar))
        }

        assertEquals("4321", dedo.guardado())
        coVerify(exactly = 0) { dedo.sinc.pedirAhora(any(), any()) }
    }

    @Test
    fun `con paraStaffVenueId lo manda al repositorio y el Granted trae authorizedById`() {
        val repo = mockk<PermissionOverrideRepository>()
        val huellas = mutableListOf<com.avoqado.pos.dactilar.HuellaDelPin?>()
        coEvery { repo.requestToken(any(), any(), any(), any(), any()) } answers {
            huellas.add(arg(4))
            OverrideResult.Granted("tok", "Laura", "sv-7")
        }
        val coordinator = TestCoordinator(repo)
        val mandar = dedo.conPinGuardado("1234")
        val listo = CountDownLatch(1)
        thread { coordinator.awaitToken("orders:merge"); listo.countDown() }
        coordinator.esperarTeclado()
        val resultado = runBlocking { coordinator.submitPin("venue_1", "1234", dedo = mandar) }
        assertTrue(listo.await(3, TimeUnit.SECONDS))

        assertEquals(listOf<HuellaDelPin?>(dedo.suHuella), huellas)
        assertEquals("sv-7", (resultado as OverrideResult.Granted).authorizedById)
    }
}
