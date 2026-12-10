package com.avoqado.pos.dactilar.ajustes

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.bloqueo.PinDeLaSesion
import com.avoqado.pos.bloqueo.SesionDelCandado
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.OverrideResult
import com.avoqado.pos.core.data.network.PermissionOverrideRepository
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.dactilar.AlmacenDactilar
import com.avoqado.pos.dactilar.AlmacenEnMemoria
import com.avoqado.pos.dactilar.AltaEmpezada
import com.avoqado.pos.dactilar.AltaGuardada
import com.avoqado.pos.dactilar.CajitaDePines
import com.avoqado.pos.dactilar.ComparadorDeHuellas
import com.avoqado.pos.dactilar.DactilarRepository
import com.avoqado.pos.dactilar.DedoAPin
import com.avoqado.pos.dactilar.EscuchaDelDedo
import com.avoqado.pos.dactilar.EstadoDeLaCaja
import com.avoqado.pos.dactilar.EstadoDelLector
import com.avoqado.pos.dactilar.HuellaDeLaSucursal
import com.avoqado.pos.dactilar.HuellasDeLaSucursal
import com.avoqado.pos.dactilar.ImagenDeHuella
import com.avoqado.pos.dactilar.LectorDeHuellas
import com.avoqado.pos.dactilar.LlavesDactilares
import com.avoqado.pos.dactilar.PaginaDePersonas
import com.avoqado.pos.dactilar.ParametrosDactilares
import com.avoqado.pos.dactilar.PermisoDeHuella
import com.avoqado.pos.dactilar.PersonaParaRegistrar
import com.avoqado.pos.dactilar.Quitada
import com.avoqado.pos.dactilar.RespuestaDactilar
import com.avoqado.pos.dactilar.RespuestaDactilar.Bien
import com.avoqado.pos.dactilar.RespuestaDactilar.Rechazo
import com.avoqado.pos.dactilar.SincronizadorDeHuellas
import com.avoqado.pos.dactilar.ajustes.PasoDelLector.EligiendoPersona
import com.avoqado.pos.dactilar.ajustes.PasoDelLector.Lista
import com.avoqado.pos.dactilar.ajustes.PasoDelLector.Permiso
import com.avoqado.pos.dactilar.ajustes.PasoDelLector.Tomas
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext

/** «Lector de huellas» en Ajustes: activar la caja, registrar y quitar huellas (hz:45c542ef:D1). */
class PaginaDelLectorViewModelTest {
    /** El hilo de pantalla, con su reloj: la página vuelve a mirar los lectores cada tanto. */
    private val pantalla = UnconfinedTestDispatcher()
    @get:Rule val main = MainDispatcherRule(pantalla)

    /** El dedo que se pone es un número: su toma es ese byte. Cuenta las tomas que pidió la página. */
    private class LectorDePrueba : LectorDeHuellas {
        override val estado = MutableStateFlow<EstadoDelLector>(EstadoDelLector.Listo)
        val dedos = Channel<Int>(Channel.UNLIMITED)
        val tomas = AtomicInteger()
        override suspend fun capturar(timeoutMs: Long): ImagenDeHuella {
            tomas.incrementAndGet()
            return ImagenDeHuella(byteArrayOf(dedos.receive().toByte()), 1, 1)
        }
    }

    /** Dos plantillas se parecen (90) sólo si son del mismo dedo. La toma [MALA] no se reconoce ni a sí misma (no pasa la calidad). */
    private class ComparadorDePrueba : ComparadorDeHuellas {
        override fun plantilla(img: ImagenDeHuella): ByteArray = byteArrayOf(img.pixeles[0])
        override fun contra(sonda: ByteArray): (ByteArray) -> Double = { b -> if (sonda[0] == b[0] && sonda[0] != MALA) 90.0 else 0.0 }
    }

    private val v1 = "v1"
    private val alcance = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val almacen = AlmacenEnMemoria()
    private val comparador = ComparadorDePrueba()
    private val cajita = CajitaDePines(almacen)
    private val huellas = HuellasDeLaSucursal(almacen, comparador, cajita)
    private val lector = LectorDePrueba()
    private val caja = MutableStateFlow<EstadoDeLaCaja>(EstadoDeLaCaja.Activada)
    private val repo = mockk<DactilarRepository>(relaxed = true).also {
        every { it.caja } returns caja
        every { it.estaActivada(any()) } returns true
    }
    private val sinc = mockk<SincronizadorDeHuellas>(relaxed = true)
    private val escucha =
        EscuchaDelDedo(lector, comparador, huellas, sinc, reloj = { 0L }, alcance = alcance, trabajo = EmptyCoroutineContext)
    private var enLinea = true
    /** El aparato tiene red (WiFi o cable), conteste o no el SERVIDOR. */
    private var redDelAparato = true
    private val conectividad = mockk<ConnectivityMonitor>().also {
        every { it.isOnline() } answers { enLinea }
        every { it.isConnected } answers { MutableStateFlow(redDelAparato) }
    }
    private val autorizaciones = mockk<PermissionOverrideRepository>().also {
        coEvery { it.requestToken(any(), any(), any(), any(), any()) } returns OverrideResult.Granted("tok", "Gerente", "sv-gerente")
    }
    private var sesionPuede = true
    private val roles = mockk<RoleManager>().also { every { it.hasVenuePermission("teams:update") } answers { sesionPuede } }
    private val sesion = mockk<SecureStorage>().also {
        every { it.venueId } returns v1
        every { it.pinDeLaSesion } returns null
        every { it.sesionDelCandado } returns null
        every { it.userId } returns null
    }
    private val vm = PaginaDelLectorViewModel(
        repo, sinc, huellas, lector, comparador, escucha, almacen, conectividad, autorizaciones, roles, sesion,
        mockk<DedoAPin>(relaxed = true), EmptyCoroutineContext,
    )

    private val uno = PersonaParaRegistrar("sv-uno", "Uno Prueba", "CASHIER", tieneHuella = false)
    private val permiso = PermisoDeHuella("2026-12-04", "Para entrar con tu huella…", "a".repeat(64))
    private val alta = AltaEmpezada("llave-1", "rev-uno", "2026-12-07T10:10:00.000Z", version = 0)
    private val guardada = AltaGuardada("sv-uno", "st-uno", "rev-uno", cambio = 1, version = 1)

    @After
    fun apagar() = alcance.cancel()

    private fun p(dedo: Int) = Base64.getEncoder().encodeToString(byteArrayOf(dedo.toByte()))

    private fun huella(id: String, nombre: String, dedo: Int, revision: String = "rev-$id") =
        HuellaDeLaSucursal("sv-$id", "st-$id", nombre, "CASHIER", revision, ParametrosDactilares.FORMATO, listOf(p(dedo)))

    /** Lo que trae la lista de la sucursal (como si el SERVIDOR la hubiera repartido). */
    private fun lista(version: Int, vararg h: HuellaDeLaSucursal) =
        assertTrue(huellas.reemplazar(v1, version, h.toList(), h.size, almacen.epoca()))

    /** Cada vez que la página pide la lista al SERVIDOR (forzada), corre lo siguiente de [descargas]; sin más, contesta true. */
    private val descargas = ArrayDeque<() -> Boolean>()

    init {
        coEvery { sinc.pedirAhora(v1, true) } coAnswers { descargas.removeFirstOrNull()?.invoke() ?: true }
        coEvery { sinc.pedirAhora(v1, false) } returns false
        coEvery { repo.personas(v1, any(), 1) } returns Bien(PaginaDePersonas(listOf(uno), total = 1, pagina = 1))
        coEvery { repo.permiso(v1, "sv-uno") } returns Bien(permiso)
        coEvery { repo.empezarAlta(v1, "sv-uno", any(), permiso, any()) } returns Bien(alta)
        coEvery { repo.guardarAlta(v1, "llave-1", any(), any()) } returns Bien(guardada)
    }

    private val paso get() = vm.estado.value.paso

    /** Abre la página, elige a «Uno» y acepta el aviso con su PIN: queda en las tomas. */
    private fun hastaLasTomas() {
        vm.abrir()
        vm.registrar()
        assertEquals(listOf(uno), (paso as EligiendoPersona).personas)
        vm.elegir(uno)
        assertEquals(Permiso(uno, permiso.texto), paso)
        vm.aceptar("1234")
        assertEquals(Tomas(uno, llevas = 0), paso)
    }

    private fun seisTomas(dedo: Int = 7) = repeat(ParametrosDactilares.TOMAS) { lector.dedos.trySend(dedo) }

    // -- sin internet --

    @Test fun `sin internet no empieza a registrar, quitar ni activar`() {
        val dos = huella("dos", "Dos Prueba", dedo = 9)
        lista(1, dos)
        enLinea = false
        vm.abrir()
        assertEquals(Lista(listOf(dos)), paso)

        vm.registrar()
        assertEquals(TextosDelLector.SIN_INTERNET, vm.estado.value.aviso)
        assertEquals(
            "Sin conexión: para registrar o quitar huellas se necesita internet. Mientras, entren con su PIN.",
            TextosDelLector.SIN_INTERNET,
        )
        assertTrue(paso is Lista)

        vm.pedirQuitar(dos)
        assertNull("ni pregunta si quitarla", vm.estado.value.porQuitar)

        caja.value = EstadoDeLaCaja.SinActivar
        assertEquals(PasoDelLector.SinActivar, paso)
        vm.activar()
        assertEquals(TextosDelLector.SIN_INTERNET, vm.estado.value.aviso)

        coVerify(exactly = 0) { repo.personas(any(), any(), any()) }
        coVerify(exactly = 0) { repo.quitar(any(), any(), any(), any()) }
        coVerify(exactly = 0) { repo.activarCaja(any(), any()) }

        // Con la red «arriba» pero sin respuesta, la primera petición manda: el mismo aviso.
        enLinea = true
        caja.value = EstadoDeLaCaja.Activada
        coEvery { repo.personas(v1, any(), 1) } returns RespuestaDactilar.SinRed
        vm.registrar()
        assertEquals(TextosDelLector.SIN_INTERNET, vm.estado.value.aviso)
        assertTrue(paso is Lista)
    }

    // -- el alta --

    @Test fun `el alta completa con permiso, PIN y 6 tomas guarda, deja vacia la cajita y pide la lista al SERVIDOR`() {
        descargas += { lista(1, huella("uno", "Uno Prueba", dedo = 7)); true }   // el SERVIDOR ya la trae
        hastaLasTomas()

        lector.dedos.trySend(7)
        assertEquals(Tomas(uno, llevas = 1), paso)
        repeat(ParametrosDactilares.TOMAS - 1) { lector.dedos.trySend(7) }

        assertEquals(PasoDelLector.Listo("Uno Prueba"), paso)
        assertEquals(
            "Huella guardada, Uno. Ya sirve en todas las cajas activadas de la sucursal.",
            TextosDelLector.guardada("Uno Prueba"),
        )
        coVerify { repo.empezarAlta(v1, "sv-uno", "1234", permiso, null) }
        coVerify { repo.guardarAlta(v1, "llave-1", List(ParametrosDactilares.TOMAS) { p(7) }, 0) }
        coVerify { sinc.pedirAhora(v1, true) }
        assertEquals(ParametrosDactilares.TOMAS, lector.tomas.get())
        // r3 #13: el alta no guarda el PIN; la cajita sólo se llena en la «Primera vez».
        assertNull(cajita.pinDe(v1, "sv-uno", "rev-uno"))
        assertNull(almacen.leer("pines:$v1"))
        assertFalse("ni PIN ni plantillas en memoria", vm.algoDeLaAltaEnMemoria())
    }

    @Test fun `con la lista mas vieja que la del alta, primero la pide`() {
        coEvery { repo.empezarAlta(v1, "sv-uno", any(), permiso, any()) } returns Bien(alta.copy(version = 3))
        descargas += { lista(3, huella("dos", "Dos Prueba", dedo = 9)); true }   // alguien se registró en otra caja
        descargas += { lista(4, huella("dos", "Dos Prueba", dedo = 9), huella("uno", "Uno Prueba", dedo = 7)); true }
        hastaLasTomas()

        seisTomas()

        coVerifyOrder {
            sinc.pedirAhora(v1, true)
            repo.guardarAlta(v1, "llave-1", any(), 3)
        }
        assertEquals(PasoDelLector.Listo("Uno Prueba"), paso)
    }

    @Test fun `PIN de la persona equivocado se queda en Permiso y no gasta la autorizacion`() = runBlocking {
        sesionPuede = false
        coEvery { repo.empezarAlta(v1, "sv-uno", "9999", permiso, "tok") } returns
            Rechazo("HUELLA_PIN_DE_LA_PERSONA", "Ese no es el PIN de Uno.")
        vm.abrir()
        vm.registrar()
        vm.elegir(uno)
        vm.aceptar("9999")
        val prompt = vm.estado.value.autorizacion!!
        assertEquals("teams:update", prompt.permission)
        assertEquals(TextosDelLector.REGISTRAR, prompt.actionLabel)
        assertTrue(vm.autorizar("5555", null) is OverrideResult.Granted)

        assertEquals(Permiso(uno, permiso.texto, aviso = "Ese no es el PIN de Uno."), paso)
        assertNull("no pide otra autorización", vm.estado.value.autorizacion)

        vm.aceptar("1234")
        assertEquals(Tomas(uno, llevas = 0), paso)
        coVerify(exactly = 1) { autorizaciones.requestToken(v1, "5555", "teams:update", null, null) }
        coVerify(exactly = 2) { repo.empezarAlta(v1, "sv-uno", any(), permiso, "tok") }
    }

    @Test fun `autorizacion vencida pide otra`() = runBlocking {
        sesionPuede = false
        coEvery { repo.empezarAlta(v1, "sv-uno", any(), permiso, "tok") } returns RespuestaDactilar.SinPermiso
        vm.abrir()
        vm.registrar()
        vm.elegir(uno)

        vm.aceptar("1234")
        vm.autorizar("5555", null)

        assertEquals(
            Permiso(uno, permiso.texto, aviso = "La autorización venció. Pide otra vez que autorice un gerente."),
            paso,
        )
        vm.aceptar("1234")
        assertNotNull("el teclado del gerente otra vez", vm.estado.value.autorizacion)
        coVerify(exactly = 1) { repo.empezarAlta(any(), any(), any(), any(), any()) }
    }

    @Test fun `el aviso cambio mientras lo leia y se enseña otra vez sin gastar la autorizacion`() = runBlocking {
        sesionPuede = false
        val nuevo = permiso.copy(version = "2026-12-05", texto = "Aviso nuevo", sha256 = "b".repeat(64))
        coEvery { repo.permiso(v1, "sv-uno") } returnsMany listOf(Bien(permiso), Bien(nuevo))
        coEvery { repo.empezarAlta(v1, "sv-uno", any(), permiso, "tok") } returns
            Rechazo("HUELLA_PERMISO_CAMBIO", "El aviso cambió. Léelo otra vez.")
        coEvery { repo.empezarAlta(v1, "sv-uno", any(), nuevo, "tok") } returns Bien(alta)
        vm.abrir()
        vm.registrar()
        vm.elegir(uno)

        vm.aceptar("1234")
        vm.autorizar("5555", null)
        assertEquals(Permiso(uno, "Aviso nuevo", aviso = "El aviso cambió. Léelo otra vez."), paso)

        vm.aceptar("1234")
        assertEquals(Tomas(uno, llevas = 0), paso)
        coVerify(exactly = 1) { autorizaciones.requestToken(any(), any(), any(), any(), any()) }
    }

    @Test fun `un dedo ya registrado como otra persona no se manda`() {
        lista(1, huella("dos", "Dos Prueba", dedo = 7))
        hastaLasTomas()

        seisTomas(dedo = 7)

        assertEquals(Tomas(uno, llevas = 0, aviso = "Este dedo ya está registrado como Dos."), paso)
        coVerify(exactly = 0) { repo.guardarAlta(any(), any(), any(), any()) }
    }

    @Test fun `un dedo que se parece a dos personas no se manda`() {
        val dos = huella("dos", "Dos Prueba", dedo = 7)
        lista(1, dos, huella("tres", "Tres Prueba", dedo = 7))
        hastaLasTomas()

        seisTomas(dedo = 7)

        assertEquals(Tomas(uno, llevas = 0, aviso = "Este dedo se parece a otra huella registrada. Usa otro dedo."), paso)
        coVerify(exactly = 0) { repo.guardarAlta(any(), any(), any(), any()) }
    }

    @Test fun `HUELLA_LISTA_VIEJA pide la lista, compara y reintenta sola`() {
        coEvery { repo.guardarAlta(v1, "llave-1", any(), 0) } returns Rechazo("HUELLA_LISTA_VIEJA", "La lista de huellas cambió.")
        coEvery { repo.guardarAlta(v1, "llave-1", any(), 1) } returns Bien(guardada.copy(version = 2))
        descargas += { lista(1, huella("dos", "Dos Prueba", dedo = 9)); true }   // otra caja registró a alguien más
        descargas += { lista(2, huella("dos", "Dos Prueba", dedo = 9), huella("uno", "Uno Prueba", dedo = 7)); true }
        hastaLasTomas()

        seisTomas()

        assertEquals("la persona nunca ve «La lista de huellas cambió.»", PasoDelLector.Listo("Uno Prueba"), paso)
        coVerifyOrder {
            repo.guardarAlta(v1, "llave-1", any(), 0)
            sinc.pedirAhora(v1, true)
            repo.guardarAlta(v1, "llave-1", any(), 1)
        }
    }

    @Test fun `HUELLA_LISTA_VIEJA con el mismo dedo registrado en otra caja avisa y no manda otra vez`() {
        coEvery { repo.guardarAlta(v1, "llave-1", any(), 0) } returns Rechazo("HUELLA_LISTA_VIEJA", "La lista de huellas cambió.")
        descargas += { lista(1, huella("dos", "Dos Prueba", dedo = 7)); true }   // el mismo dedo, registrado como otra persona
        hastaLasTomas()

        seisTomas(dedo = 7)

        assertEquals(Tomas(uno, llevas = 0, aviso = "Este dedo ya está registrado como Dos."), paso)
        coVerify(exactly = 1) { repo.guardarAlta(any(), any(), any(), any()) }
    }

    @Test fun `HUELLA_LISTA_VIEJA una y otra vez se rinde tras los reintentos`() {
        coEvery { repo.guardarAlta(v1, "llave-1", any(), any()) } returns Rechazo("HUELLA_LISTA_VIEJA", "La lista de huellas cambió.")
        hastaLasTomas()

        seisTomas()

        assertEquals(PasoDelLector.Error("No se pudo guardar. Intenta otra vez.", puedeReintentar = false), paso)
        coVerify(exactly = 1 + ParametrosDactilares.REINTENTOS_LISTA_VIEJA) { repo.guardarAlta(any(), any(), any(), any()) }
        assertFalse(vm.algoDeLaAltaEnMemoria())
    }

    @Test fun `sin red al guardar, Reintentar manda la misma llave y plantillas sin pedir el dedo`() {
        redDelAparato = false
        coEvery { repo.guardarAlta(v1, "llave-1", any(), any()) } returnsMany listOf(RespuestaDactilar.SinRed, Bien(guardada))
        descargas += { lista(6, huella("uno", "Uno Prueba", dedo = 7)); true }
        hastaLasTomas()
        seisTomas()
        assertEquals(PasoDelLector.Error("No se pudo guardar: revisa el internet.", puedeReintentar = true), paso)
        assertTrue("la alta sigue en memoria para reintentar", vm.algoDeLaAltaEnMemoria())
        lista(5, huella("dos", "Dos Prueba", dedo = 9))   // mientras tanto el sondeo trajo otra lista: se reusa la versión comparada

        vm.reintentar()

        assertEquals(PasoDelLector.Listo("Uno Prueba"), paso)
        coVerify(exactly = 2) { repo.guardarAlta(v1, "llave-1", List(ParametrosDactilares.TOMAS) { p(7) }, 0) }
        assertEquals("no pidió el dedo otra vez", ParametrosDactilares.TOMAS, lector.tomas.get())
    }

    @Test fun `con la red bien y el SERVIDOR sin contestar dice No se pudo guardar e Intenta otra vez, con Reintentar`() {
        // Sesión del dedo (9-dic, paso 9): con el SERVIDOR colgado y el WiFi bien decía «revisa el internet».
        coEvery { repo.guardarAlta(v1, "llave-1", any(), any()) } returnsMany listOf(RespuestaDactilar.SinRed, Bien(guardada))
        descargas += { lista(6, huella("uno", "Uno Prueba", dedo = 7)); true }
        hastaLasTomas()
        seisTomas()

        assertEquals(PasoDelLector.Error("No se pudo guardar. Intenta otra vez.", puedeReintentar = true), paso)

        vm.reintentar()
        assertEquals(PasoDelLector.Listo("Uno Prueba"), paso)
    }

    @Test fun `doble toque en Reintentar manda un POST`() {
        val enVuelo = CompletableDeferred<RespuestaDactilar<AltaGuardada>>()
        var veces = 0
        coEvery { repo.guardarAlta(v1, "llave-1", any(), any()) } coAnswers {
            if (++veces == 1) RespuestaDactilar.SinRed else enVuelo.await()
        }
        hastaLasTomas()
        seisTomas()
        try {
            vm.reintentar()
            vm.reintentar()
            assertEquals(PasoDelLector.Guardando, paso)
            coVerify(exactly = 2) { repo.guardarAlta(any(), any(), any(), any()) }
        } finally {
            enVuelo.complete(Bien(guardada))
        }
    }

    @Test fun `HUELLA_CAMBIO muestra su texto y borra el PIN de la memoria`() {
        coEvery { repo.guardarAlta(v1, "llave-1", any(), any()) } returns
            Rechazo("HUELLA_CAMBIO", "La huella de Uno cambió mientras tanto. Empieza otra vez.")
        hastaLasTomas()

        seisTomas()

        assertEquals(PasoDelLector.Error("La huella de Uno cambió mientras tanto. Empieza otra vez.", puedeReintentar = false), paso)
        assertFalse(vm.algoDeLaAltaEnMemoria())
        vm.reintentar()
        coVerify(exactly = 1) { repo.guardarAlta(any(), any(), any(), any()) }
    }

    @Test fun `Huella guardada sale solo si la lista la trae con esa revision`() {
        descargas += { lista(1, huella("uno", "Uno Prueba", dedo = 7, revision = "rev-otra")); true }   // otra caja la volvió a registrar
        hastaLasTomas()

        seisTomas()

        assertEquals(PasoDelLector.Error("La huella de Uno cambió mientras tanto.", puedeReintentar = false), paso)
    }

    @Test fun `si la lista no se pudo bajar, Huella guardada sin Ya sirve en todas las cajas`() {
        descargas += { false }
        hastaLasTomas()

        seisTomas()

        assertEquals(PasoDelLector.Listo("Uno Prueba", enTodasLasCajas = false), paso)
    }

    @Test fun `salir a media alta borra el PIN de la memoria`() {
        val enVuelo = CompletableDeferred<RespuestaDactilar<AltaEmpezada>>()
        coEvery { repo.empezarAlta(v1, "sv-uno", any(), permiso, any()) } coAnswers { enVuelo.await() }
        vm.abrir()
        vm.registrar()
        vm.elegir(uno)
        vm.aceptar("1234")
        assertEquals(PasoDelLector.Empezando, paso)
        assertTrue(vm.algoDeLaAltaEnMemoria())

        vm.salir()   // también si el candado tapa la página

        assertFalse(vm.algoDeLaAltaEnMemoria())
        enVuelo.complete(Bien(alta))
        assertEquals("la respuesta tardía no reanuda nada", Lista(emptyList()), paso)
        assertEquals(0, lector.tomas.get())
    }

    @Test fun `salir a media toma suelta las plantillas y el lector`() {
        hastaLasTomas()
        repeat(3) { lector.dedos.trySend(7) }
        assertEquals(Tomas(uno, llevas = 3), paso)

        vm.salir()

        assertFalse(vm.algoDeLaAltaEnMemoria())
        lector.dedos.trySend(7)
        assertEquals("ya nadie toma", 4, lector.tomas.get())
        coVerify(exactly = 0) { repo.guardarAlta(any(), any(), any(), any()) }
    }

    // -- quitar y activar --

    @Test fun `Quitar con quitada false dice que ya habia cambiado`() {
        val dos = huella("dos", "Dos Prueba", dedo = 9)
        lista(1, dos)
        coEvery { repo.quitar(v1, "sv-dos", "rev-dos", null) } returns Bien(Quitada(quitada = false, motivo = "cambio"))
        vm.abrir()

        vm.pedirQuitar(dos)
        assertEquals(dos, vm.estado.value.porQuitar)
        assertEquals("¿Quitar la huella de Dos?", TextosDelLector.quitarLaHuellaDe(dos.nombre))
        vm.confirmarQuitar()

        assertEquals("La huella ya había cambiado.", vm.estado.value.aviso)
        assertFalse(vm.estado.value.quitada)
        coVerify { sinc.pedirAhora(v1, true) }

        coEvery { repo.quitar(v1, "sv-dos", "rev-dos", null) } returns Bien(Quitada(quitada = true))
        vm.pedirQuitar(dos)
        vm.confirmarQuitar()
        assertTrue("«Huella quitada»", vm.estado.value.quitada)
        assertNull(vm.estado.value.aviso)
    }

    @Test fun `Activar en esta caja pide la lista`() {
        caja.value = EstadoDeLaCaja.SinActivar
        coEvery { repo.activarCaja(v1, null) } coAnswers {
            caja.value = EstadoDeLaCaja.Activada
            Bien(Unit)
        }
        vm.abrir()
        assertEquals(PasoDelLector.SinActivar, paso)

        vm.activar()

        coVerify { sinc.pedirAhora(v1, true) }
        assertEquals(Lista(emptyList()), paso)
    }

    @Test fun `sin huellas en el SERVIDOR tambien ofrece Activar en esta caja`() {
        caja.value = EstadoDeLaCaja.NoDisponible
        vm.abrir()
        assertEquals(PasoDelLector.SinActivar, paso)
    }

    // -- el lector --

    @Test fun `con dos lectores se elige uno y una ruta de respaldo avisa que puede cambiar`() {
        val lectores = object : LectorDeHuellas by lector {
            override fun lectores() = listOf("1-4.2", "1-d7")
        }
        val vm = PaginaDelLectorViewModel(
            repo, sinc, huellas, lectores, comparador, escucha, almacen, conectividad, autorizaciones, roles, sesion,
            mockk(relaxed = true), EmptyCoroutineContext,
        )
        vm.abrir()
        assertTrue(vm.estado.value.eligeLector)
        assertFalse(vm.estado.value.rutaCambiante)

        vm.elegirLector("1-d7")

        assertEquals("1-d7", almacen.leer("lector:ruta"))
        assertTrue(vm.estado.value.rutaCambiante)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun `con la página abierta, conectar un segundo lector pide elegir aunque el lector no cambie de estado`() {
        // Codex windows r1 #10: la página sólo volvía a mirar los lectores al cambiar el estado del lector.
        var conectados = listOf("1-2")
        val lectores = object : LectorDeHuellas by lector {
            override fun lectores() = conectados
        }
        val vm = PaginaDelLectorViewModel(
            repo, sinc, huellas, lectores, comparador, escucha, almacen, conectividad, autorizaciones, roles, sesion,
            mockk(relaxed = true), EmptyCoroutineContext,
        )
        vm.abrir()
        assertFalse(vm.estado.value.eligeLector)

        conectados = listOf("1-2", "1-4")
        pantalla.scheduler.advanceTimeBy(5_000)
        pantalla.scheduler.runCurrent()

        assertTrue(vm.estado.value.eligeLector)
    }

    // -- ola de arreglos B (hz:45c542ef:D1) --

    private fun pasaElTiempo(ms: Long) {
        pantalla.scheduler.advanceTimeBy(ms)
        pantalla.scheduler.runCurrent()
    }

    @Test fun `salir con Activar en vuelo no suelta el boton y al volver no se activa dos veces`() {
        // Codex windows r1 #8: salir soltaba «ocupado»; al volver, otro «Activar» salía con el primero en vuelo.
        caja.value = EstadoDeLaCaja.SinActivar
        val enVuelo = CompletableDeferred<RespuestaDactilar<Unit>>()
        coEvery { repo.activarCaja(v1, null) } coAnswers { enVuelo.await() }
        vm.abrir()
        vm.activar()
        assertTrue(vm.estado.value.ocupado)

        vm.salir()
        assertTrue("Activar sigue en vuelo", vm.estado.value.ocupado)
        vm.abrir()
        vm.activar()

        coVerify(exactly = 1) { repo.activarCaja(any(), any()) }
        enVuelo.complete(Bien(Unit))
        assertFalse(vm.estado.value.ocupado)
    }

    @Test fun `al vencer la llave en las tomas suelta el lector, borra todo y dice que empiece otra vez`() {
        // Codex windows r1 #9: la llave del SERVIDOR vale 3 min desde «empezar»; la página seguía tomando y con el lector apartado.
        hastaLasTomas()
        lector.dedos.trySend(7)
        assertEquals(Tomas(uno, llevas = 1), paso)
        pasaElTiempo(2 * 60_000L)
        assertEquals("antes del plazo sigue tomando", Tomas(uno, llevas = 1), paso)

        pasaElTiempo(60_000L)

        assertEquals(PasoDelLector.Error("Se venció el registro. Empieza otra vez.", puedeReintentar = false), paso)
        assertFalse("ni PIN ni plantillas en memoria", vm.algoDeLaAltaEnMemoria())
        val tomas = lector.tomas.get()
        lector.dedos.trySend(7)
        assertEquals("ya nadie toma: el lector está suelto", tomas, lector.tomas.get())
        coVerify(exactly = 0) { repo.guardarAlta(any(), any(), any(), any()) }
    }

    @Test fun `las tomas que no pasan la prueba de calidad cuentan para el tope de toques`() {
        hastaLasTomas()
        lector.dedos.trySend(7)
        assertEquals(Tomas(uno, llevas = 1), paso)

        repeat(ParametrosDactilares.TOQUES_MAXIMOS - 1) { lector.dedos.trySend(MALA.toInt()) }

        assertEquals("al toque 12 sin juntar 6 se empieza otra vez", Tomas(uno, llevas = 0, aviso = TextosDelLector.NO_PUDE_REGISTRAR), paso)
    }

    @Test fun `cada toma que no coincide cuenta, para que la huella tiemble cada vez`() {
        hastaLasTomas()
        lector.dedos.trySend(7)
        assertEquals(Tomas(uno, llevas = 1), paso)

        lector.dedos.trySend(MALA.toInt())
        assertEquals(Tomas(uno, llevas = 1, aviso = TextosDelLector.NO_PUDE_REGISTRAR, fallos = 1), paso)
        lector.dedos.trySend(MALA.toInt())
        assertEquals(Tomas(uno, llevas = 1, aviso = TextosDelLector.NO_PUDE_REGISTRAR, fallos = 2), paso)
        lector.dedos.trySend(7)
        assertEquals(Tomas(uno, llevas = 2, fallos = 2), paso)
    }

    @Test fun `una busqueda que llega despues de elegir no regresa a la lista de personas`() {
        vm.abrir()
        vm.registrar()
        vm.buscar("Un")   // sale tras la pausa de la búsqueda
        vm.elegir(uno)
        assertEquals(Permiso(uno, permiso.texto), paso)

        pasaElTiempo(1_000L)

        assertEquals(Permiso(uno, permiso.texto), paso)
        coVerify(exactly = 1) { repo.personas(any(), any(), any()) }
    }

    @Test fun `Esc en Empezando o Guardando no corta lo que ya va al SERVIDOR`() {
        val empezando = CompletableDeferred<RespuestaDactilar<AltaEmpezada>>()
        coEvery { repo.empezarAlta(v1, "sv-uno", any(), permiso, any()) } coAnswers { empezando.await() }
        val guardando = CompletableDeferred<RespuestaDactilar<AltaGuardada>>()
        coEvery { repo.guardarAlta(v1, "llave-1", any(), any()) } coAnswers { guardando.await() }
        descargas += { lista(1, huella("uno", "Uno Prueba", dedo = 7)); true }
        vm.abrir()
        vm.registrar()
        vm.elegir(uno)
        vm.aceptar("1234")
        assertEquals(PasoDelLector.Empezando, paso)

        assertTrue("Esc no sale de la página", vm.regresar())
        assertEquals(PasoDelLector.Empezando, paso)
        empezando.complete(Bien(alta))
        assertEquals(Tomas(uno, llevas = 0), paso)

        seisTomas()
        assertEquals(PasoDelLector.Guardando, paso)
        assertTrue(vm.regresar())
        assertEquals(PasoDelLector.Guardando, paso)
        guardando.complete(Bien(guardada))

        assertEquals(PasoDelLector.Listo("Uno Prueba"), paso)
    }

    @Test fun `sin internet no se pinta como error y un error de verdad si`() {
        assertFalse(TextosDelLector.esUnError(TextosDelLector.SIN_INTERNET))
        assertTrue(TextosDelLector.esUnError(TextosDelLector.AUTORIZACION_VENCIDA))
        assertTrue(TextosDelLector.esUnError("Ese no es el PIN de Uno."))
    }

    @Test fun `al volver a abrir la pagina ya no se fuerza la autorizacion`() {
        caja.value = EstadoDeLaCaja.SinActivar
        coEvery { repo.activarCaja(v1, null) } returnsMany listOf(RespuestaDactilar.SinPermiso, Bien(Unit))
        vm.abrir()
        vm.activar()
        assertEquals(TextosDelLector.AUTORIZACION_VENCIDA, vm.estado.value.aviso)
        vm.activar()
        assertNotNull("mientras sigue abierta, se pide al gerente", vm.estado.value.autorizacion)
        vm.cancelarAutorizacion()

        vm.salir()
        vm.abrir()
        vm.activar()

        assertNull(vm.estado.value.autorizacion)
        coVerify(exactly = 2) { repo.activarCaja(v1, null) }
    }

    @Test fun `al volver a abrir la pagina no reaparece Huella quitada`() {
        val dos = huella("dos", "Dos Prueba", dedo = 9)
        lista(1, dos)
        coEvery { repo.quitar(v1, "sv-dos", "rev-dos", null) } returns Bien(Quitada(quitada = true))
        vm.abrir()
        vm.pedirQuitar(dos)
        vm.confirmarQuitar()
        assertTrue(vm.estado.value.quitada)

        vm.salir()   // antes de que el aviso se fuera solo
        vm.abrir()

        assertFalse(vm.estado.value.quitada)
    }

    @Test fun `sin teams update la autorizacion se pide al tocar Aceptar y no al elegir persona`() = runBlocking {
        sesionPuede = false
        vm.abrir()
        vm.registrar()

        vm.elegir(uno)

        assertNull("elegir no abre el teclado del gerente", vm.estado.value.autorizacion)
        assertEquals(Permiso(uno, permiso.texto), paso)
        vm.aceptar("1234")
        assertEquals(TextosDelLector.REGISTRAR, vm.estado.value.autorizacion?.actionLabel)
        coVerify(exactly = 0) { repo.empezarAlta(any(), any(), any(), any(), any()) }
        vm.autorizar("5555", null)
        assertEquals(Tomas(uno, llevas = 0), paso)
        coVerify { repo.empezarAlta(v1, "sv-uno", "1234", permiso, "tok") }
    }

    @Test fun `abrir y elegir el lector leen y escriben el almacen fuera del hilo de pantalla`() {
        // Ola A, inquietud 4: en WINDOWS el almacén es DPAPI.
        val enTrabajo = ThreadLocal<Boolean>()
        val enPantalla = mutableListOf<String>()
        every { repo.revisarCaja(v1) } answers { if (enTrabajo.get() != true) enPantalla += "revisarCaja" }
        every { repo.estaActivada(v1) } answers {
            if (enTrabajo.get() != true) enPantalla += "estaActivada"
            true
        }
        val vigilado = object : AlmacenDactilar by almacen {
            override fun escribir(llave: String, valor: String?): Boolean {
                if (enTrabajo.get() != true) enPantalla += "escribir $llave"
                return almacen.escribir(llave, valor)
            }
        }
        val vm = PaginaDelLectorViewModel(
            repo, sinc, huellas, lector, comparador, escucha, vigilado, conectividad, autorizaciones, roles, sesion,
            mockk(relaxed = true), enTrabajo.asContextElement(true),
        )

        vm.abrir()
        vm.elegirLector("1-2")

        assertEquals(emptyList<String>(), enPantalla)
        assertEquals("1-2", almacen.leer("lector:ruta"))
        assertEquals("1-2", vm.estado.value.rutaElegida)
        verify { repo.revisarCaja(v1) }
    }

    // -- ola C (hz:45c542ef:D1) --

    @Test fun `dos elecciones de lector seguidas dejan la última aunque la primera escritura tarde`() {
        // Codex windows r2 #7: cada toque lanzaba su escritura; la primera, lenta, terminaba al final y dejaba activo el lector A.
        val entro = java.util.concurrent.CountDownLatch(1)
        val soltar = java.util.concurrent.CountDownLatch(1)
        val escritas = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val lento = object : AlmacenDactilar by almacen {
            override fun escribir(llave: String, valor: String?): Boolean {
                if (llave != LlavesDactilares.LECTOR_RUTA) return almacen.escribir(llave, valor)
                if (valor == "1-2") {
                    entro.countDown()
                    soltar.await(5, java.util.concurrent.TimeUnit.SECONDS)   // DPAPI ocupado
                }
                return almacen.escribir(llave, valor).also { escritas += valor }
            }
        }
        val vm = PaginaDelLectorViewModel(
            repo, sinc, huellas, lector, comparador, escucha, lento, conectividad, autorizaciones, roles, sesion,
            mockk(relaxed = true), Dispatchers.IO,
        )

        vm.elegirLector("1-2")
        assertTrue(entro.await(5, java.util.concurrent.TimeUnit.SECONDS))
        vm.elegirLector("1-4")
        val limite = System.currentTimeMillis() + 500
        while (escritas.isEmpty() && System.currentTimeMillis() < limite) Thread.sleep(5)   // la segunda puede ganarle a la primera
        soltar.countDown()
        val fin = System.currentTimeMillis() + 5_000
        while (escritas.size < 2 && System.currentTimeMillis() < fin) Thread.sleep(5)

        assertEquals("1-4", escritas.last())
        assertEquals("1-4", almacen.leer(LlavesDactilares.LECTOR_RUTA))
        assertEquals("1-4", vm.estado.value.rutaElegida)
    }

    @Test fun `el plazo del alta cuenta desde que sale empezar y no desde que llega la respuesta`() {
        // Codex windows r2 #8: la llave del SERVIDOR vale desde que la emitió; con una respuesta lenta la caja seguía pidiendo tomas.
        coEvery { repo.empezarAlta(v1, "sv-uno", any(), permiso, any()) } coAnswers {
            kotlinx.coroutines.delay(60_000L)
            Bien(alta)
        }
        vm.abrir()
        vm.registrar()
        vm.elegir(uno)
        vm.aceptar("1234")
        assertEquals(PasoDelLector.Empezando, paso)
        pasaElTiempo(60_000L)
        assertEquals(Tomas(uno, llevas = 0), paso)

        pasaElTiempo(ParametrosDactilares.PLAZO_DEL_ALTA_MS - 60_000L)

        assertEquals(PasoDelLector.Error(TextosDelLector.SE_VENCIO, puedeReintentar = false), paso)
        assertFalse("ni PIN ni plantillas en memoria", vm.algoDeLaAltaEnMemoria())
    }

    @Test fun `vencido el plazo con Reintentar en pantalla se borra todo y Reintentar ya no manda nada`() {
        // Codex windows r2 #8: tras un corte en «Guardando», «Reintentar» seguía disponible después del plazo, con las tomas en memoria.
        coEvery { repo.guardarAlta(v1, "llave-1", any(), any()) } returns RespuestaDactilar.SinRed
        hastaLasTomas()
        seisTomas()
        assertEquals(PasoDelLector.Error(TextosDelLector.NO_SE_PUDO_GUARDAR, puedeReintentar = true), paso)

        pasaElTiempo(ParametrosDactilares.PLAZO_DEL_ALTA_MS)
        vm.reintentar()

        assertEquals(PasoDelLector.Error("Se venció el registro. Empieza otra vez.", puedeReintentar = false), paso)
        assertFalse("ni PIN ni plantillas en memoria", vm.algoDeLaAltaEnMemoria())
        coVerify(exactly = 1) { repo.guardarAlta(any(), any(), any(), any()) }
    }

    @Test fun `si el plazo vence mientras se guarda y luego no hay red, no ofrece Reintentar`() {
        coEvery { repo.guardarAlta(v1, "llave-1", any(), any()) } coAnswers {
            kotlinx.coroutines.delay(ParametrosDactilares.PLAZO_DEL_ALTA_MS + 1_000L)
            RespuestaDactilar.SinRed
        }
        hastaLasTomas()
        seisTomas()
        assertEquals(PasoDelLector.Guardando, paso)

        pasaElTiempo(ParametrosDactilares.PLAZO_DEL_ALTA_MS + 1_000L)

        assertEquals(PasoDelLector.Error(TextosDelLector.SE_VENCIO, puedeReintentar = false), paso)
        assertFalse(vm.algoDeLaAltaEnMemoria())
    }

    // -- ola E (hz:45c542ef:D1) --

    @Test fun `vencido el plazo tras un guardar sin respuesta, si la lista ya la trae dice Huella guardada`() {
        // Codex windows r3 #4: el SERVIDOR guardó, la respuesta se perdió y al vencer el plazo local la caja decía «Se venció…».
        coEvery { repo.guardarAlta(v1, "llave-1", any(), any()) } returns RespuestaDactilar.SinRed
        hastaLasTomas()
        seisTomas()
        assertEquals(PasoDelLector.Error(TextosDelLector.NO_SE_PUDO_GUARDAR, puedeReintentar = true), paso)
        descargas += {
            assertFalse("PIN y plantillas fuera antes de preguntar", vm.algoDeLaAltaEnMemoria())
            lista(1, huella("uno", "Uno Prueba", dedo = 7))   // con «rev-uno», la revisión de la llave
            true
        }

        pasaElTiempo(ParametrosDactilares.PLAZO_DEL_ALTA_MS)

        assertEquals(PasoDelLector.Listo("Uno Prueba"), paso)
        assertFalse(vm.algoDeLaAltaEnMemoria())
        assertTrue("la lista se pidió", descargas.isEmpty())
        coVerify(exactly = 1) { repo.guardarAlta(any(), any(), any(), any()) }
    }

    @Test fun `vencido el plazo tras un guardar sin respuesta, sin esa revision en la lista dice que se vencio`() {
        coEvery { repo.guardarAlta(v1, "llave-1", any(), any()) } returns RespuestaDactilar.SinRed
        hastaLasTomas()
        seisTomas()
        descargas += { lista(1, huella("uno", "Uno Prueba", dedo = 7, revision = "rev-otra")); true }   // otra caja la registró

        pasaElTiempo(ParametrosDactilares.PLAZO_DEL_ALTA_MS)

        assertEquals(PasoDelLector.Error(TextosDelLector.SE_VENCIO, puedeReintentar = false), paso)
        assertFalse(vm.algoDeLaAltaEnMemoria())
        assertTrue("la lista se pidió", descargas.isEmpty())
    }

    // -- W4' (hz:45c542ef:D1, Codex windows arreglos r2 #4 y #8): UN plazo total de 15 s para todo «Guardando…» --

    private val plazoDeGuardando = DactilarRepository.PLAZO_DE_GUARDAR_MS

    @Test fun `guardado bueno y la lista colgada dice Huella guardada sin Ya sirve en todas las cajas`() {
        // Codex r2 #8: el plazo de la lista tomaba la rama de éxito completo, aunque la huella la hubieran quitado en otra caja.
        descargas.clear()
        coEvery { sinc.pedirAhora(v1, true) } coAnswers { kotlinx.coroutines.delay(10 * 60_000L); true }
        hastaLasTomas()
        seisTomas()
        assertEquals(PasoDelLector.Guardando, paso)

        pasaElTiempo(plazoDeGuardando)

        assertEquals(PasoDelLector.Listo("Uno Prueba", enTodasLasCajas = false), paso)
        assertEquals("Huella guardada, Uno.", TextosDelLector.guardada("Uno Prueba", enTodasLasCajas = false))
    }

    @Test fun `el guardar que contesta cerca de los 15 s no alarga Guardando con la lista`() {
        coEvery { repo.guardarAlta(v1, "llave-1", any(), any()) } coAnswers { kotlinx.coroutines.delay(14_000L); Bien(guardada) }
        descargas += { lista(1, huella("uno", "Uno Prueba", dedo = 7)); true }
        coEvery { sinc.pedirAhora(v1, true) } coAnswers { kotlinx.coroutines.delay(5_000L); descargas.removeFirstOrNull()?.invoke() ?: true }
        hastaLasTomas()
        seisTomas()

        pasaElTiempo(plazoDeGuardando - 1)
        assertEquals(PasoDelLector.Guardando, paso)
        pasaElTiempo(1)

        assertEquals("15 s en total, no 15 + 5", PasoDelLector.Listo("Uno Prueba", enTodasLasCajas = false), paso)
    }

    @Test fun `la lista de antes y el guardar comparten los 15 s y al acabarse ofrece Reintentar`() {
        // La lista del alta es más nueva que la de esta caja: primero se baja.
        coEvery { repo.empezarAlta(v1, "sv-uno", any(), permiso, any()) } returns Bien(alta.copy(version = 2))
        coEvery { sinc.pedirAhora(v1, true) } coAnswers { kotlinx.coroutines.delay(10_000L); true }
        coEvery { repo.guardarAlta(v1, "llave-1", any(), any()) } coAnswers { kotlinx.coroutines.delay(10_000L); Bien(guardada) }
        hastaLasTomas()
        seisTomas()

        pasaElTiempo(plazoDeGuardando)

        assertEquals(PasoDelLector.Error(TextosDelLector.NO_SE_PUDO_GUARDAR, puedeReintentar = true), paso)
        assertTrue("Reintentar con la misma llave", vm.algoDeLaAltaEnMemoria())
    }

    @Test fun `al vencer tras un guardar sin respuesta, la lista colgada no deja Guardando mas de 15 s`() {
        coEvery { repo.guardarAlta(v1, "llave-1", any(), any()) } returns RespuestaDactilar.SinRed
        hastaLasTomas()
        seisTomas()
        assertEquals(PasoDelLector.Error(TextosDelLector.NO_SE_PUDO_GUARDAR, puedeReintentar = true), paso)
        coEvery { sinc.pedirAhora(v1, true) } coAnswers { kotlinx.coroutines.delay(10 * 60_000L); true }

        pasaElTiempo(ParametrosDactilares.PLAZO_DEL_ALTA_MS)
        assertEquals(PasoDelLector.Guardando, paso)
        pasaElTiempo(DactilarRepository.PLAZO_DE_GUARDAR_MS)

        assertEquals(PasoDelLector.Error(TextosDelLector.SE_VENCIO, puedeReintentar = false), paso)
    }

    @Test fun `HUELLA_LLAVE en Reintentar con la persona en la lista dice Huella guardada`() {
        coEvery { repo.guardarAlta(v1, "llave-1", any(), any()) } returnsMany
            listOf(RespuestaDactilar.SinRed, Rechazo("HUELLA_LLAVE", TextosDelLector.SE_VENCIO))
        hastaLasTomas()
        seisTomas()
        descargas += {
            assertFalse("PIN y plantillas fuera antes de preguntar", vm.algoDeLaAltaEnMemoria())
            lista(1, huella("uno", "Uno Prueba", dedo = 7))
            true
        }

        vm.reintentar()

        assertEquals(PasoDelLector.Listo("Uno Prueba"), paso)
        assertFalse(vm.algoDeLaAltaEnMemoria())
    }

    @Test fun `HUELLA_LLAVE en Reintentar sin poder bajar la lista dice que se vencio`() {
        coEvery { repo.guardarAlta(v1, "llave-1", any(), any()) } returnsMany
            listOf(RespuestaDactilar.SinRed, Rechazo("HUELLA_LLAVE", TextosDelLector.SE_VENCIO))
        hastaLasTomas()
        seisTomas()
        descargas += { false }

        vm.reintentar()

        assertEquals(PasoDelLector.Error(TextosDelLector.SE_VENCIO, puedeReintentar = false), paso)
        assertFalse(vm.algoDeLaAltaEnMemoria())
        assertTrue("la lista se pidió", descargas.isEmpty())
    }

    @Test fun `la última elección de lector se guarda aunque el gerente salga de Ajustes en seguida`() {
        // Re-revisión C6: al destruirse la página, la escritura que esperaba su turno se cancelaba y quedaba el lector anterior.
        val entro = java.util.concurrent.CountDownLatch(1)
        val soltar = java.util.concurrent.CountDownLatch(1)
        val escritas = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val lento = object : AlmacenDactilar by almacen {
            override fun escribir(llave: String, valor: String?): Boolean {
                if (llave != LlavesDactilares.LECTOR_RUTA) return almacen.escribir(llave, valor)
                if (valor == "1-2") {
                    entro.countDown()
                    soltar.await(5, java.util.concurrent.TimeUnit.SECONDS)   // DPAPI ocupado
                }
                return almacen.escribir(llave, valor).also { escritas += valor }
            }
        }
        val vm = PaginaDelLectorViewModel(
            repo, sinc, huellas, lector, comparador, escucha, lento, conectividad, autorizaciones, roles, sesion,
            mockk(relaxed = true), Dispatchers.IO,
        )
        vm.elegirLector("1-2")
        assertTrue(entro.await(5, java.util.concurrent.TimeUnit.SECONDS))
        vm.elegirLector("1-4")

        androidx.lifecycle.ViewModelStore().apply { put("pagina", vm); clear() }   // salió de Ajustes
        soltar.countDown()
        val fin = System.currentTimeMillis() + 3_000
        while (escritas.size < 2 && System.currentTimeMillis() < fin) Thread.sleep(5)

        assertEquals("1-4", almacen.leer(LlavesDactilares.LECTOR_RUTA))
    }

    // -- T3 de la sesión del dedo: registrarte a ti mismo (hz:45c542ef:D1) --

    @Test fun `registrarte a ti mismo pide a otro gerente al Aceptar aunque la sesion tenga teams update`() = runBlocking {
        every { sesion.sesionDelCandado } returns SesionDelCandado("st-uno", v1, "sid-1")
        every { sesion.pinDeLaSesion } returns PinDeLaSesion("sid-1", "sv-uno:3", tienePin = true)
        vm.abrir()
        vm.registrar()
        assertEquals("sv-uno", (paso as EligiendoPersona).tu)
        assertEquals("Cajero · Tú · otro gerente autoriza", TextosDelLector.detalle("Cajero", tieneHuella = false, esTu = true))
        assertEquals("Cajero · Ya tiene huella · Tú · otro gerente autoriza", TextosDelLector.detalle("Cajero", tieneHuella = true, esTu = true))
        assertEquals("Cajero", TextosDelLector.detalle("Cajero", tieneHuella = false, esTu = false))

        vm.elegir(uno)
        vm.aceptar("1234")

        assertNotNull("el teclado de otro gerente", vm.estado.value.autorizacion)
        coVerify(exactly = 0) { repo.empezarAlta(any(), any(), any(), any(), any()) }
        vm.autorizar("5555", null)
        assertEquals(Tomas(uno, llevas = 0), paso)
        coVerify { repo.empezarAlta(v1, "sv-uno", "1234", permiso, "tok") }
    }

    @Test fun `la sesion de otra persona no se marca como Tu`() {
        every { sesion.sesionDelCandado } returns SesionDelCandado("st-otro", v1, "sid-2")
        every { sesion.pinDeLaSesion } returns PinDeLaSesion("sid-1", "sv-uno:3", tienePin = true)   // de una sesión anterior
        vm.abrir()
        vm.registrar()
        assertNull((paso as EligiendoPersona).tu)
    }

    @Test fun `si aun asi llega HUELLA_TU_MISMO abre la autorizacion y, si autoriza la misma persona, deja reintentar con otro`() =
        runBlocking {
            val tuMismo = "Pide a otro gerente que registre tu huella."
            coEvery { autorizaciones.requestToken(any(), any(), any(), any(), any()) } returnsMany listOf(
                OverrideResult.Granted("tok-yo", "Uno", "sv-uno"),
                OverrideResult.Granted("tok", "Gerente", "sv-gerente"),
            )
            coEvery { repo.empezarAlta(v1, "sv-uno", any(), permiso, null) } returns Rechazo("HUELLA_TU_MISMO", tuMismo)
            coEvery { repo.empezarAlta(v1, "sv-uno", any(), permiso, "tok-yo") } returns Rechazo("HUELLA_TU_MISMO", tuMismo)
            vm.abrir()
            vm.registrar()
            vm.elegir(uno)

            vm.aceptar("1234")   // la caja no sabía que era la sesión: lo dice el SERVIDOR
            assertEquals(Permiso(uno, permiso.texto, aviso = tuMismo), paso)
            val primero = vm.estado.value.autorizacion
            assertNotNull("el teclado de otro gerente", primero)

            vm.autorizar("1111", null)   // autorizó ella misma: el SERVIDOR lo rechaza igual
            assertEquals(Permiso(uno, permiso.texto, aviso = tuMismo), paso)
            val segundo = vm.estado.value.autorizacion
            assertNotNull("otra vez el teclado del gerente", segundo)
            assertTrue(segundo!!.id != primero!!.id)

            vm.autorizar("5555", null)   // otro gerente
            assertEquals(Tomas(uno, llevas = 0), paso)
            coVerify(exactly = 3) { repo.empezarAlta(v1, "sv-uno", "1234", permiso, any()) }
        }

    @Test fun `con la autorizacion apagada en el negocio se cierra la ventana y dice que entre otro gerente`() = runBlocking {
        val apagada = "Este negocio no tiene activada la autorización con código de encargado"
        coEvery { autorizaciones.requestToken(any(), any(), any(), any(), any()) } returns
            OverrideResult.Failed(apagada, PaginaDelLectorViewModel.OVERRIDE_DISABLED)
        coEvery { repo.empezarAlta(v1, "sv-uno", any(), permiso, null) } returns
            Rechazo("HUELLA_TU_MISMO", "Pide a otro gerente que registre tu huella.")
        vm.abrir()
        vm.registrar()
        vm.elegir(uno)
        vm.aceptar("1234")
        assertNotNull(vm.estado.value.autorizacion)

        vm.autorizar("5555", null)

        assertNull("no se queda el teclado que nunca va a servir", vm.estado.value.autorizacion)
        assertEquals(PasoDelLector.Error(TextosDelLector.AUTORIZACION_APAGADA_TU, puedeReintentar = false), paso)
        coVerify(exactly = 1) { repo.empezarAlta(any(), any(), any(), any(), any()) }
    }

    @Test fun `con la autorizacion apagada y sin permiso dice que lo haga un gerente`() = runBlocking {
        sesionPuede = false
        coEvery { autorizaciones.requestToken(any(), any(), any(), any(), any()) } returns
            OverrideResult.Failed("apagada", PaginaDelLectorViewModel.OVERRIDE_DISABLED)
        vm.abrir()
        vm.registrar()
        vm.elegir(uno)
        vm.aceptar("1234")

        vm.autorizar("5555", null)

        assertNull(vm.estado.value.autorizacion)
        assertEquals(PasoDelLector.Error(TextosDelLector.AUTORIZACION_APAGADA, puedeReintentar = false), paso)
        coVerify(exactly = 0) { repo.empezarAlta(any(), any(), any(), any(), any()) }
    }

    @Test fun `tras HUELLA_TU_MISMO, si luego elige a otra persona con la autorizacion apagada no le dice tu huella`() = runBlocking {
        val dos = uno.copy(staffVenueId = "sv-dos", nombre = "Dos Prueba")
        coEvery { autorizaciones.requestToken(any(), any(), any(), any(), any()) } returns
            OverrideResult.Failed("apagada", PaginaDelLectorViewModel.OVERRIDE_DISABLED)
        coEvery { repo.permiso(v1, "sv-dos") } returns Bien(permiso)
        coEvery { repo.empezarAlta(v1, "sv-uno", any(), permiso, null) } returns
            Rechazo("HUELLA_TU_MISMO", "Pide a otro gerente que registre tu huella.")
        vm.abrir()
        vm.registrar()
        vm.elegir(uno)
        vm.aceptar("1234")
        vm.autorizar("5555", null)
        assertEquals(PasoDelLector.Error(TextosDelLector.AUTORIZACION_APAGADA_TU, puedeReintentar = false), paso)

        vm.cancelarAlta()   // «Entendido»
        vm.registrar()   // la misma página, ahora a otra persona: `forzarAutorizacion` sigue y vuelve a pedir autorización
        vm.elegir(dos)
        vm.aceptar("4321")
        vm.autorizar("5555", null)

        assertEquals(PasoDelLector.Error(TextosDelLector.AUTORIZACION_APAGADA, puedeReintentar = false), paso)
    }

    private companion object {
        const val MALA: Byte = 99
    }
}
