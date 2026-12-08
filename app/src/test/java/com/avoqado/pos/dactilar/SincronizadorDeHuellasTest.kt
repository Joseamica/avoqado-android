package com.avoqado.pos.dactilar

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** La caja baja la lista de huellas de la sucursal: sola cada minuto con el lector listo, o cuando alguien la pide (hz:45c542ef:D1). */
class SincronizadorDeHuellasTest {
    private val s = ServidorDeHuellas()
    private val almacen = AlmacenEnMemoria()
    private val huellas = HuellasDeLaSucursal(almacen, SinComparar, CajitaDePines(almacen))
    /** La sucursal de la sesión: cambiarla es cambiar de sucursal. */
    @Volatile private var sesion: String? = "v1"
    private val repo = DactilarRepository(s.api(), almacen) { sesion }
    private val lector = LectorDePrueba()
    @Volatile private var t = 1_000_000L
    private val alcance = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** El monitor de la conexión, de mentira: hay red y el SERVIDOR contesta. */
    private val enLinea = MutableStateFlow(true)
    private val sinc = SincronizadorDeHuellas(repo, huellas, almacen, lector, reloj = { t }, alcance = alcance, enLinea = enLinea)
    private val v1 = "v1"

    @After
    fun apagar() {
        sinc.detener()
        alcance.cancel()
        s.apagar()
    }

    private object SinComparar : ComparadorDeHuellas {
        override fun plantilla(img: ImagenDeHuella): ByteArray = error("no se usa")
        override fun contra(sonda: ByteArray): (ByteArray) -> Double = error("no se usa")
    }

    private class LectorDePrueba : LectorDeHuellas {
        override val estado = MutableStateFlow<EstadoDelLector>(EstadoDelLector.SinLector)
        override suspend fun capturar(timeoutMs: Long): ImagenDeHuella? = null
    }

    private fun huella(id: String) =
        HuellaDeLaSucursal("sv-$id", "st-$id", "Persona $id", "CASHIER", "rev-$id", ParametrosDactilares.FORMATO, listOf("AQ=="))

    private fun huellaJson(id: String) =
        """{"staffVenueId":"sv-$id","staffId":"st-$id","nombre":"Persona $id","rol":"CASHIER","revision":"rev-$id",""" +
            """"formato":"${ParametrosDactilares.FORMATO}","plantillas":["AQ=="]}"""

    private fun lista(version: Int, vararg ids: String, total: Int = ids.size) =
        ServidorDeHuellas.bien("""{"version":$version,"total":$total,"huellas":[${ids.joinToString(",") { huellaJson(it) }}]}""")

    /** Una caja activada con la lista [version] ya guardada. */
    private fun cajaCon(version: Int, vararg ids: String) {
        almacen.escribir(LlavesDactilares.caja(v1), "secreto-1")
        assertTrue(huellas.reemplazar(v1, version, ids.map(::huella), ids.size, almacen.epoca()))
    }

    private fun ids() = huellas.foto(v1).huellas.map { it.staffVenueId }

    private val sinCambios get() = ServidorDeHuellas.bien("""{"version":3,"sinCambios":true}""")

    private fun esperar(que: String, condicion: () -> Boolean) {
        val limite = System.currentTimeMillis() + 5_000
        while (!condicion()) {
            if (System.currentTimeMillis() > limite) throw AssertionError("No pasó en 5 s: $que")
            Thread.sleep(5)
        }
    }

    @Test fun `con la misma versión no reemplaza nada`() = runBlocking {
        cajaCon(3, "a")
        val escrituras = almacen.escrituras
        s.contesta(ServidorDeHuellas.bien("""{"version":3,"sinCambios":true}"""))

        assertTrue("la lista de la caja está al día", sinc.pedirAhora(v1))

        val pedido = s.pedido()
        assertEquals("/api/v1/mobile/venues/v1/dactilar?version=3", pedido.path)
        assertEquals("secreto-1", pedido.getHeader(DactilarRepository.ENCABEZADO_CAJA))
        assertEquals(escrituras, almacen.escrituras)
        assertEquals(3, huellas.version(v1))
        assertEquals(EstadoDeLaCaja.Activada, sinc.caja.value)
    }

    @Test fun `con otra versión reemplaza la lista`() = runBlocking {
        cajaCon(3, "a")
        s.contesta(lista(4, "a", "b"))

        assertTrue(sinc.pedirAhora(v1))

        assertEquals(4, huellas.version(v1))
        assertEquals(listOf("sv-a", "sv-b"), ids())
    }

    @Test fun `una lista que no trae todas las que contó el SERVIDOR no se sella`() = runBlocking {
        cajaCon(3, "a")
        s.contesta(lista(5, "a", total = 2))

        assertFalse(sinc.pedirAhora(v1))

        assertEquals("se queda con la que tenía y la vuelve a pedir", 3, huellas.version(v1))
    }

    @Test fun `pedirAhora no pregunta dos veces en 30 s salvo forzar`() = runBlocking {
        cajaCon(3, "a")
        repeat(3) { s.contesta(ServidorDeHuellas.bien("""{"version":3,"sinCambios":true}""")) }

        assertTrue(sinc.pedirAhora(v1))
        t += ParametrosDactilares.REFRESCO_AL_FALLAR_MS - 1
        assertFalse(sinc.pedirAhora(v1))
        assertEquals(1, s.servidor.requestCount)

        assertTrue("forzar sí pregunta", sinc.pedirAhora(v1, forzar = true))
        assertEquals(2, s.servidor.requestCount)

        t += ParametrosDactilares.REFRESCO_AL_FALLAR_MS
        assertTrue(sinc.pedirAhora(v1))
        assertEquals(3, s.servidor.requestCount)
    }

    @Test fun `sin red se queda con lo que tenía`() = runBlocking {
        cajaCon(3, "a")
        repo.revisarCaja(v1)   // como al arrancar la sesión: activada con su lista guardada
        s.contesta(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))

        assertFalse("no contestó", sinc.pedirAhora(v1))

        assertEquals("se queda con su versión", 3, huellas.version(v1))
        assertEquals("y con su lista", listOf("sv-a"), ids())
        assertEquals("sin red sigue activada: reconoce con su lista", EstadoDeLaCaja.Activada, sinc.caja.value)
    }

    @Test fun `una caja sin activar no pregunta`() = runBlocking {
        assertFalse(sinc.pedirAhora(v1))

        assertNull(s.servidor.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    @Test fun `HUELLA_APARATO borra lista y cajita en ese momento`() = runBlocking {
        cajaCon(3, "a")
        CajitaDePines(almacen).guardarSiEsSuyo(v1, huella("a"), "1234", QuienEntro.Staff("st-a"), almacen.epoca())
        s.contesta(ServidorDeHuellas.rechazo("HUELLA_APARATO", ServidorDeHuellas.APARATO))

        assertFalse(sinc.pedirAhora(v1))

        assertEquals(emptyList<String>(), ids())
        assertNull(CajitaDePines(almacen).pinDe(v1, "sv-a", "rev-a"))
        assertEquals("la línea del dedo ya no se enseña", EstadoDeLaCaja.SinActivar, sinc.caja.value)
    }

    @Test fun `HUELLA_NO_DISPONIBLE deja la caja sin huellas y conserva el secreto`() = runBlocking {
        cajaCon(3, "a")
        s.contesta(ServidorDeHuellas.rechazo("HUELLA_NO_DISPONIBLE", ServidorDeHuellas.NO_DISPONIBLE))

        assertFalse(sinc.pedirAhora(v1))

        assertEquals(emptyList<String>(), ids())
        assertEquals(EstadoDeLaCaja.NoDisponible, sinc.caja.value)
        assertEquals("secreto-1", almacen.leer(LlavesDactilares.caja(v1)))

        s.contesta(lista(4, "a"))
        assertTrue("al volver la llave del SERVIDOR baja la lista sin reactivar", sinc.pedirAhora(v1, forzar = true))
        assertEquals(listOf("sv-a"), ids())
        assertEquals(EstadoDeLaCaja.Activada, sinc.caja.value)
    }

    @Test fun `una descarga que termina después de cambiar de sucursal no escribe`() = runBlocking {
        cajaCon(3, "a")
        s.contesta {
            almacen.vaciar()   // se cambió de sucursal mientras bajaba
            lista(4, "a", "b")
        }

        assertFalse(sinc.pedirAhora(v1))

        assertNull(almacen.leer(LlavesDactilares.lista(v1)))
        assertEquals(emptyList<String>(), ids())
    }

    @Test fun `nunca dos descargas a la vez`() = runBlocking {
        cajaCon(3, "a")
        val enVuelo = AtomicInteger()
        val maximo = AtomicInteger()
        val soltar = CountDownLatch(1)
        repeat(2) {
            s.contesta {
                maximo.accumulateAndGet(enVuelo.incrementAndGet()) { a, b -> maxOf(a, b) }
                soltar.await(5, TimeUnit.SECONDS)
                enVuelo.decrementAndGet()
                lista(4, "a", "b")
            }
        }

        val dos = List(2) { async(Dispatchers.IO) { sinc.pedirAhora(v1, forzar = true) } }
        assertNotNull(s.servidor.takeRequest(5, TimeUnit.SECONDS))
        assertNull("la segunda espera a que termine la primera", s.servidor.takeRequest(300, TimeUnit.MILLISECONDS))
        soltar.countDown()
        dos.awaitAll()

        assertEquals(2, s.servidor.requestCount)
        assertEquals(1, maximo.get())
        assertEquals(4, huellas.version(v1))
    }

    @Test fun `al arrancar pregunta una vez aunque el lector no esté`() = runBlocking {
        // Revisión final, menor 3: sin lector la caja nunca preguntaba, y no se enteraba de un HUELLA_APARATO ni podaba la cajita.
        cajaCon(3, "a")
        s.contesta(sinCambios)

        sinc.arrancar(v1)

        assertNotNull("pregunta al arrancar", s.servidor.takeRequest(5, TimeUnit.SECONDS))
        assertNull("y sin lector no sigue preguntando", s.servidor.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    @Test fun `con el lector listo sondea solo`() = runBlocking {
        cajaCon(3, "a")
        repeat(2) { s.contesta(sinCambios) }
        sinc.arrancar(v1)
        esperar("al arrancar usa su lista guardada: activada aun sin red") { sinc.caja.value == EstadoDeLaCaja.Activada }
        s.pedido()   // la del arranque
        t += ParametrosDactilares.REFRESCO_AL_FALLAR_MS

        lector.estado.value = EstadoDelLector.Listo
        assertNotNull("con el lector listo, pregunta enseguida", s.servidor.takeRequest(5, TimeUnit.SECONDS))

        sinc.arrancar(v1)   // otra vez la misma sucursal: no vuelve a empezar
        assertNull(s.servidor.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    @Test fun `al volver la red pide la lista, con su piso de 30 s`() = runBlocking {
        // Codex windows r1 #3: una caja que se quedó sin red no se enteraba de una baja hasta el siguiente minuto del sondeo.
        cajaCon(3, "a")
        repeat(5) { s.contesta(sinCambios) }
        enLinea.value = false
        sinc.arrancar(v1)
        Thread.sleep(300)
        val alArrancar = s.servidor.requestCount
        t += ParametrosDactilares.REFRESCO_AL_FALLAR_MS

        enLinea.value = true

        esperar("pide la lista al volver la red") { s.servidor.requestCount == alArrancar + 1 }
        enLinea.value = false
        Thread.sleep(100)
        enLinea.value = true   // otra vez, antes de 30 s
        Thread.sleep(300)
        assertEquals("respeta el piso de 30 s", alArrancar + 1, s.servidor.requestCount)
    }

    @Test fun `un tic de la sucursal anterior que sale después de cambiar de sucursal no escribe ni cambia la caja`() = runBlocking {
        // Codex windows r1 #4: el sondeo de A pregunta DESPUÉS de vaciar y de cambiar a B: ya tiene la época nueva.
        cajaCon(3, "a")
        sesion = "v2"
        almacen.vaciar()
        repo.revisarCaja("v2")
        assertEquals(EstadoDeLaCaja.SinActivar, sinc.caja.value)
        s.contesta(lista(4, "a", "b"))

        sinc.pedirAhora(v1)

        assertNull("la lista de A no vuelve a la caja", almacen.leer(LlavesDactilares.lista(v1)))
        assertEquals("la caja de B no dice «Activada» por el secreto de A", EstadoDeLaCaja.SinActivar, sinc.caja.value)
    }

    @Test fun `detener olvida la última pregunta`() = runBlocking {
        // Tras cerrar sesión y volver a entrar en menos de 30 s, la sesión nueva pregunta enseguida.
        cajaCon(3, "a")
        repeat(2) { s.contesta(sinCambios) }
        assertTrue(sinc.pedirAhora(v1))

        sinc.detener()

        assertTrue("sin esperar el piso de 30 s", sinc.pedirAhora(v1))
        assertEquals(2, s.servidor.requestCount)
    }

    @Test fun `arrancar no abre el almacén en el hilo que lo llama`() {
        // Revisión final, menor 4: en ANDROID el que llama es el hilo de pantalla y abrir el archivo cifrado tarda.
        cajaCon(3, "a")
        almacen.hilosQueLeyeron.clear()
        s.contesta(sinCambios)

        sinc.arrancar(v1)

        esperar("la caja se revisa") { sinc.caja.value == EstadoDeLaCaja.Activada }
        assertFalse("se abrió en el hilo que llamó", Thread.currentThread() in almacen.hilosQueLeyeron)
    }

    // -- ola C (hz:45c542ef:D1) --

    @Test fun `HUELLA_SESION en el sondeo no vacía ni borra el secreto ni cambia la caja`() = runBlocking {
        // Codex windows r2 #3: la sesión es de otra sucursal (cambió sin red); la activación de esta caja sigue valiendo.
        cajaCon(3, "a")
        repo.revisarCaja(v1)
        s.contesta(ServidorDeHuellas.rechazo("HUELLA_SESION", "Esta sesión es de otra sucursal: vuelve a entrar."))

        assertFalse(sinc.pedirAhora(v1))

        assertEquals(listOf("sv-a"), ids())
        assertEquals("secreto-1", almacen.leer(LlavesDactilares.caja(v1)))
        assertEquals(EstadoDeLaCaja.Activada, sinc.caja.value)
    }

    @Test fun `un vaciado que no llegó al disco se termina en el sondeo y la lista se pide`() = runBlocking {
        // Codex windows r2 #4: el archivo estaba ocupado al vaciar y luego ya no; el sondeo se rendía hasta reiniciar.
        val p = PreferenciasFalsas().apply { restauraAlFallar = true }
        val cifrado = AlmacenDactilarCifrado { p.prefs }
        cifrado.escribir(LlavesDactilares.caja(v1), "secreto-1")
        cifrado.escribir(LlavesDactilares.lista(v1), "lista vieja")
        p.commitFalla = true
        cifrado.vaciar()
        assertFalse(cifrado.disponible)
        p.commitFalla = false   // el disco ya contesta
        val conElDisco = HuellasDeLaSucursal(cifrado, SinComparar, CajitaDePines(cifrado))
        val sincConElDisco = SincronizadorDeHuellas(
            DactilarRepository(s.api(), cifrado) { sesion }, conElDisco, cifrado, lector, reloj = { t }, alcance = alcance,
        )
        s.contesta(lista(4, "a"))

        assertTrue(sincConElDisco.pedirAhora(v1))

        assertTrue(cifrado.disponible)
        assertEquals(listOf("sv-a"), conElDisco.foto(v1).huellas.map { it.staffVenueId })
        assertEquals(EstadoDeLaLista.Bien, conElDisco.estado.value)
    }

    @Test fun `al arrancar se sueltan la lista y la cajita de otras sucursales y se quedan el lector y los secretos`() {
        // Codex windows r2 #6: un apagón entre guardar la sesión de la sucursal nueva y vaciar dejaba las huellas de la anterior.
        almacen.escribir(LlavesDactilares.lista("v0"), "lista de v0")
        almacen.escribir(LlavesDactilares.pines("v0"), "pines de v0")
        almacen.escribir(LlavesDactilares.caja("v0"), "secreto-0")
        almacen.escribir(LlavesDactilares.LECTOR_RUTA, "1-2")
        almacen.escribir(LlavesDactilares.lista(v1), "lista de v1")

        sinc.arrancar(v1)

        esperar("se sueltan las de otra sucursal") { almacen.leer(LlavesDactilares.lista("v0")) == null }
        assertNull(almacen.leer(LlavesDactilares.pines("v0")))
        assertEquals("secreto-0", almacen.leer(LlavesDactilares.caja("v0")))
        assertEquals("1-2", almacen.leer(LlavesDactilares.LECTOR_RUTA))
        assertEquals("lista de v1", almacen.leer(LlavesDactilares.lista(v1)))
    }
}
