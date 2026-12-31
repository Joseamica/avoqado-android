package com.avoqado.pos.dactilar

import com.avoqado.pos.dactilar.AvisoDelDedo.PAUSA_POR_EMPATE
import com.avoqado.pos.dactilar.AvisoDelDedo.PAUSA_POR_FALLOS
import com.avoqado.pos.dactilar.AvisoDelDedo.NO_TE_RECONOCI
import com.avoqado.pos.dactilar.AvisoDelDedo.PON_TU_DEDO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** La caja escucha el lector mientras hay un teclado de PIN en pantalla, y reconoce a la persona contra la lista de la sucursal (hz:45c542ef:D1). */
class EscuchaDelDedoTest {
    /**
     * El dedo que se pone es un número: su toma es ese byte, y se parece (90) sólo a una plantilla con el mismo byte. Cuenta las tomas
     * que empezó ([iniciadas]) y las que siguen esperando un dedo ([capturando]): así la prueba sabe quién tiene el lector.
     */
    private class LectorDePrueba : LectorDeHuellas {
        override val estado = MutableStateFlow<EstadoDelLector>(EstadoDelLector.Listo)
        val dedos = Channel<Int>(Channel.UNLIMITED)
        val iniciadas = AtomicInteger()
        val capturando = MutableStateFlow(0)
        override suspend fun capturar(timeoutMs: Long): ImagenDeHuella? {
            capturando.update { it + 1 } // antes que [iniciadas]: al revés, quien ve la toma nueva cree que la única abierta es ella y era la de antes
            iniciadas.incrementAndGet()
            try {
                return withTimeoutOrNull(timeoutMs) { ImagenDeHuella(byteArrayOf(dedos.receive().toByte()), 1, 1) }
            } finally {
                capturando.update { it - 1 }
            }
        }
    }

    private class ComparadorDePrueba : ComparadorDeHuellas {
        @Volatile var alSacarPlantilla: () -> Unit = {}
        override fun plantilla(img: ImagenDeHuella): ByteArray = byteArrayOf(img.pixeles[0]).also { alSacarPlantilla() }
        override fun contra(sonda: ByteArray): (ByteArray) -> Double = { b -> if (sonda[0] == b[0]) 90.0 else 0.0 }
    }

    /** Lo que oye un teclado: sus avisos y a quién reconoció. */
    private class Oyente(val avisos: Channel<AvisoDelDedo>, val reconocidas: Channel<String>, val job: Job)

    private val s = ServidorDeHuellas()
    private val almacen = AlmacenEnMemoria()
    private val comparador = ComparadorDePrueba()
    private val huellas = HuellasDeLaSucursal(almacen, comparador, CajitaDePines(almacen))
    private val repo = DactilarRepository(s.api(plazoSeg = 30), almacen) { "v1" }   // los 30 s de lectura del cliente de la app
    private val lector = LectorDePrueba()

    @Volatile
    private var t = 1_000_000L
    private val alcance = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sinc = SincronizadorDeHuellas(repo, huellas, almacen, lector, reloj = { t }, alcance = alcance)
    private val v1 = "v1"

    @After
    fun apagar() {
        alcance.cancel()
        s.apagar()
    }

    private fun escucha(trabajo: CoroutineContext = EmptyCoroutineContext) =
        EscuchaDelDedo(lector, comparador, huellas, sinc, reloj = { t }, alcance = alcance, trabajo = trabajo)

    private fun oir(e: EscuchaDelDedo, prioridad: Prioridad = Prioridad.TECLADO): Oyente {
        val avisos = Channel<AvisoDelDedo>(Channel.UNLIMITED)
        val reconocidas = Channel<String>(Channel.UNLIMITED)
        val job = alcance.launch {
            e.escuchar(v1, prioridad) { reconocidas.trySend(it.staffVenueId) }.collect { avisos.trySend(it) }
        }
        return Oyente(avisos, reconocidas, job)
    }

    private fun p(n: Int) = Base64.getEncoder().encodeToString(byteArrayOf(n.toByte()))

    private fun huella(id: String, dedo: Int) =
        HuellaDeLaSucursal("sv-$id", "st-$id", "Persona $id", "CASHIER", "rev-$id", ParametrosDactilares.FORMATO, listOf(p(dedo)))

    private fun huellaJson(id: String, dedo: Int) =
        """{"staffVenueId":"sv-$id","staffId":"st-$id","nombre":"Persona $id","rol":"CASHIER","revision":"rev-$id",""" +
            """"formato":"${ParametrosDactilares.FORMATO}","plantillas":["${p(dedo)}"]}"""

    /** Una caja activada (sin red: con su secreto guardado) con la lista [version] de la sucursal. */
    private fun activadaCon(version: Int, vararg lista: HuellaDeLaSucursal) {
        almacen.escribir(LlavesDactilares.caja(v1), "secreto-1")
        repo.revisarCaja(v1)
        if (lista.isNotEmpty()) assertTrue(huellas.reemplazar(v1, version, lista.toList(), lista.size, almacen.epoca()))
    }

    private suspend fun <T> Channel<T>.siguiente(): T = withTimeout(5_000) { receive() }

    private suspend fun <T> Channel<T>.nada(ms: Long = 300) = assertNull(withTimeoutOrNull(ms) { receive() })

    /**
     * Espera a que el lector se quede quieto: una sola toma abierta y ninguna nueva en 300 ms. Un dedo mandado mientras la toma se
     * cancela y se vuelve a abrir se pierde en el lector de prueba (la recepción cancelada lo tira): con la caja cargada, la espera
     * fija de 200 ms a veces no alcanzaba y la prueba vencía a los 5 s (CI y nube, 9 y 10-dic).
     */
    private suspend fun lectorQuieto() = withTimeout(5_000) {
        while (true) {
            val n = lector.iniciadas.get()
            delay(300)
            if (lector.iniciadas.get() == n && lector.capturando.value == 1) break
        }
    }

    /** Espera a que sólo una toma esté abierta y sea una que empezó después de [despuesDe]: la del teclado que tiene el turno. */
    private suspend fun unaTomaNueva(despuesDe: Int) = withTimeout(5_000) {
        while (lector.iniciadas.get() <= despuesDe || lector.capturando.value != 1) delay(10)
    }

    @Test fun `no reconocida pide la lista y reconoce a la recién registrada`() = runBlocking {
        activadaCon(1, huella("a", 1))
        s.contesta(ServidorDeHuellas.bien("""{"version":2,"total":2,"huellas":[${huellaJson("a", 1)},${huellaJson("b", 2)}]}"""))
        val teclado = oir(escucha())
        assertEquals(PON_TU_DEDO, teclado.avisos.siguiente())

        lector.dedos.send(2)   // la registraron hace un momento en otra caja

        assertEquals("sv-b", teclado.reconocidas.siguiente())
        assertEquals("/api/v1/mobile/venues/v1/dactilar?version=1", s.pedido().path)
        teclado.avisos.nada()   // nunca vio «No reconocí»
    }

    @Test fun `con el SERVIDOR colgado una no reconocida avisa y vuelve a escuchar en 2 s`() = runBlocking {
        activadaCon(1, huella("a", 1))
        s.contesta(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))   // recibe la pregunta y nunca contesta
        val teclado = oir(escucha())
        assertEquals(PON_TU_DEDO, teclado.avisos.siguiente())

        lector.dedos.send(9)   // un dedo mal puesto
        assertEquals("/api/v1/mobile/venues/v1/dactilar?version=1", s.pedido().path)
        val desde = System.nanoTime()
        assertEquals(NO_TE_RECONOCI, withTimeout(3_500) { teclado.avisos.receive() })
        val tardo = (System.nanoTime() - desde) / 1_000_000
        assertTrue("«No reconocí» a los $tardo ms", tardo < 3_000)

        lector.dedos.send(1)   // lo vuelve a poner bien: el lector ya escucha otra vez
        assertEquals("sv-a", withTimeout(1_500) { teclado.reconocidas.receive() })
    }

    @Test fun `dos fallos de hace rato no cuentan con el siguiente`() = runBlocking {
        activadaCon(1, huella("a", 1))
        repeat(2) { s.contesta(ServidorDeHuellas.bien("""{"version":1,"sinCambios":true}""")) }
        val teclado = oir(escucha())
        assertEquals(PON_TU_DEDO, teclado.avisos.siguiente())

        repeat(2) { lector.dedos.send(9) }
        assertEquals(NO_TE_RECONOCI, teclado.avisos.siguiente())
        assertEquals(NO_TE_RECONOCI, teclado.avisos.siguiente())

        t += ParametrosDactilares.PAUSA_TRAS_FALLOS_MS + 1   // horas después, en la práctica
        lector.dedos.send(9)
        assertEquals("un solo fallo no pide el PIN", NO_TE_RECONOCI, teclado.avisos.siguiente())

        repeat(2) { lector.dedos.send(9) }   // la cuenta empezó otra vez en ése: dos más seguidos son tres
        assertEquals(NO_TE_RECONOCI, teclado.avisos.siguiente())
        assertEquals(PAUSA_POR_FALLOS, teclado.avisos.siguiente())
    }

    @Test fun `3 fallos piden el PIN 30 s`() = runBlocking {
        activadaCon(1, huella("a", 1))
        s.contesta(ServidorDeHuellas.bien("""{"version":1,"sinCambios":true}"""))   // sólo el primero pregunta (máx. 1 cada 30 s)
        val teclado = oir(escucha())
        assertEquals(PON_TU_DEDO, teclado.avisos.siguiente())

        repeat(3) { lector.dedos.send(9) }

        assertEquals(NO_TE_RECONOCI, teclado.avisos.siguiente())
        assertEquals(NO_TE_RECONOCI, teclado.avisos.siguiente())
        assertEquals(PAUSA_POR_FALLOS, teclado.avisos.siguiente())
        assertEquals(1, s.servidor.requestCount)

        lector.dedos.send(1)   // su dedo, en plena pausa: no se lee
        teclado.reconocidas.nada(1_300)
        t += ParametrosDactilares.PAUSA_TRAS_FALLOS_MS - 1
        teclado.reconocidas.nada(1_300)
        teclado.avisos.nada(50)

        t += 1
        assertEquals(PON_TU_DEDO, teclado.avisos.siguiente())
        assertEquals("pasados los 30 s el dedo vuelve a servir", "sv-a", teclado.reconocidas.siguiente())
    }

    @Test fun `un empate pide el PIN de inmediato`() = runBlocking {
        activadaCon(1, huella("a", 1), huella("c", 5), huella("d", 5))
        val teclado = oir(escucha())
        assertEquals(PON_TU_DEDO, teclado.avisos.siguiente())

        lector.dedos.send(5)

        assertEquals(PAUSA_POR_EMPATE, teclado.avisos.siguiente())
        teclado.reconocidas.nada()
        assertNull("un empate no pide la lista", s.servidor.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun `la pausa dice su causa con el texto de la sesion del dedo`() {
        // Sesión del dedo (9-dic, paso 13): «Escribe tu PIN» a secas no se entendía.
        assertEquals("No reconocí tu huella. Escribe tu PIN (el dedo vuelve en 30 s)", PAUSA_POR_FALLOS.texto)
        assertEquals("No pude distinguir tu huella. Escribe tu PIN", PAUSA_POR_EMPATE.texto)
    }

    @Test fun `un teclado que se abre en plena pausa por empate dice la causa del empate`() = runBlocking {
        activadaCon(1, huella("a", 1), huella("c", 5), huella("d", 5))
        val e = escucha()
        val primero = oir(e)
        assertEquals(PON_TU_DEDO, primero.avisos.siguiente())
        lector.dedos.send(5)
        assertEquals(PAUSA_POR_EMPATE, primero.avisos.siguiente())
        primero.job.cancelAndJoin()

        val otro = oir(e)   // la pausa es de la caja: el teclado nuevo dice lo mismo, no la de los fallos
        assertEquals(PAUSA_POR_EMPATE, otro.avisos.siguiente())
    }

    @Test fun `el candado le quita el dedo al teclado y se lo devuelve`() = runBlocking {
        var paso = "inicio"
        try {
            paso = "1"; activadaCon(1, huella("a", 1))
            paso = "2"; val e = escucha()
            paso = "3"; val teclado = oir(e)
            paso = "4"; assertEquals(PON_TU_DEDO, teclado.avisos.siguiente())

            // El aviso sale ANTES de abrir la toma: sin esperarla, «antes» podía leerse en 0 y la toma del teclado pasaba por la del
            // candado; el dedo le llegaba al teclado, que ya no era dueño, y se tiraba (CI 11-dic: paso 10, iniciadas=2 capturando=1).
            paso = "5"; unaTomaNueva(0)
            val antes = lector.iniciadas.get()
            paso = "6"; val candado = oir(e, Prioridad.CANDADO)
            paso = "7"; assertEquals(PON_TU_DEDO, candado.avisos.siguiente())
            paso = "8"; unaTomaNueva(antes)   // el teclado soltó su toma y el candado abrió la suya
            paso = "9"; lector.dedos.send(1)

            paso = "10"; assertEquals("sv-a", candado.reconocidas.siguiente())
            paso = "11"; teclado.reconocidas.nada()

            paso = "12"; val otroTeclado = oir(e)   // uno más reciente, pero de menor prioridad: tampoco le quita el dedo al candado
            paso = "13"; withTimeout(5_000) { while (e.cuantosEscuchan < 3) delay(10) }   // ya pidió su turno (Codex r8): sin esto la prueba podía pasar sin competencia
            paso = "14"; lectorQuieto()
            paso = "15"; lector.dedos.send(1)
            paso = "16"; assertEquals("sv-a", candado.reconocidas.siguiente())
            paso = "17"; otroTeclado.reconocidas.nada(50)
            paso = "18"; otroTeclado.job.cancelAndJoin()

            paso = "19"; val conCandado = lector.iniciadas.get()
            paso = "20"; candado.job.cancelAndJoin()   // se quita el candado
            paso = "21"; unaTomaNueva(conCandado)
            paso = "22"; lector.dedos.send(1)

            paso = "23"; assertEquals("sv-a", teclado.reconocidas.siguiente())
        } catch (t: Throwable) {
            throw AssertionError("se atoró en el paso $paso (lector: iniciadas=${lector.iniciadas.get()} capturando=${lector.capturando.value})", t)
        }
    }

    @Test fun `mientras se registra un dedo ningun teclado escucha el lector, ni el candado`() = runBlocking {
        activadaCon(1, huella("a", 1))
        val e = escucha()
        val candado = oir(e, Prioridad.CANDADO)
        assertEquals(PON_TU_DEDO, candado.avisos.siguiente())
        withTimeout(5_000) { while (lector.capturando.value != 1) delay(10) }   // el candado ya espera un dedo

        var conElRegistro = 0
        val tomada = e.conElLector {
            withTimeout(5_000) { while (lector.capturando.value != 0) delay(10) }   // soltó su toma al momento
            lector.dedos.send(1)
            lector.capturar(5_000).also { conElRegistro = lector.iniciadas.get() }   // el candado no toma hasta que esto termine
        }

        assertEquals("el dedo fue de quien registra", 1, tomada?.pixeles?.get(0)?.toInt())
        unaTomaNueva(conElRegistro)   // al terminar, el candado vuelve a escuchar
        candado.reconocidas.nada(50)
        lector.dedos.send(1)
        assertEquals("sv-a", candado.reconocidas.siguiente())
    }

    @Test fun `el lector se desconecta y disponible pasa a falso sin lanzar`() = runBlocking {
        activadaCon(1, huella("a", 1))
        val e = escucha()
        val disponible = e.disponible(v1)
        withTimeout(5_000) { disponible.first { it } }
        val teclado = oir(e)
        assertEquals(PON_TU_DEDO, teclado.avisos.siguiente())

        // El aviso sale ANTES de abrir la toma: sin esperarla, «capturando == 0» se cumplía porque aún no empezaba; después se abría y
        // el lector de prueba (que no mira su estado) entregaba el dedo ya desconectado (CI 23-dic).
        lectorQuieto()
        lector.estado.value = EstadoDelLector.SinLector
        withTimeout(5_000) { disponible.first { !it } }
        withTimeout(5_000) { lector.capturando.first { it == 0 } }   // sin lector no se espera ningún dedo
        lector.dedos.send(1)
        teclado.reconocidas.nada()
        assertTrue("el teclado sigue vivo: el PIN sigue", teclado.job.isActive)

        lector.estado.value = EstadoDelLector.Listo   // se vuelve a conectar
        withTimeout(5_000) { disponible.first { it } }
        assertEquals("sv-a", teclado.reconocidas.siguiente())
    }

    @Test fun `disponible pide la caja activada y al menos una huella`() = runBlocking<Unit> {
        val e = escucha()
        val disponible = e.disponible(v1)
        delay(200)
        assertFalse("caja sin activar", disponible.value)

        activadaCon(0)
        delay(200)
        assertFalse("activada pero sin huellas", disponible.value)

        assertTrue(huellas.reemplazar(v1, 1, listOf(huella("a", 1)), 1, almacen.epoca()))
        withTimeout(5_000) { disponible.first { it } }   // llegó la lista: la línea del dedo aparece sin cerrar el teclado

        almacen.vaciar()   // se cerró la sesión del aparato
        repo.revisarCaja(v1)
        huellas.de(v1)
        withTimeout(5_000) { disponible.first { !it } }
    }

    @Test fun `avisa que lee el dedo antes de reconocerlo y que termino despues`() = runBlocking {
        // Sesión del dedo (9-dic, T4): la huella se llena mientras se compara.
        activadaCon(1, huella("a", 1))
        val pasos = Channel<String>(Channel.UNLIMITED)
        val job = alcance.launch {
            escucha().escuchar(v1, Prioridad.TECLADO, alLeer = { pasos.trySend("leyendo:$it") }) { pasos.trySend(it.staffVenueId) }
                .collect {}
        }
        lector.dedos.send(1)

        assertEquals("leyendo:true", pasos.siguiente())
        assertEquals("sv-a", pasos.siguiente())
        assertEquals("leyendo:false", pasos.siguiente())
        job.cancelAndJoin()
    }

    @Test fun `una toma cuyo teclado ya cerró se descarta`() = runBlocking {
        activadaCon(1, huella("a", 1))
        val entro = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        comparador.alSacarPlantilla = { entro.countDown(); soltar.await(5, TimeUnit.SECONDS) }
        val teclado = oir(escucha(trabajo = Dispatchers.IO))
        assertEquals(PON_TU_DEDO, teclado.avisos.siguiente())

        lector.dedos.send(1)
        assertTrue(entro.await(5, TimeUnit.SECONDS))
        teclado.job.cancel()   // el teclado se cerró mientras se comparaba
        soltar.countDown()
        teclado.job.join()

        teclado.reconocidas.nada()
    }
}
