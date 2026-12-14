package com.avoqado.pos.dactilar

import com.avoqado.lector4500.SinControlador
import com.avoqado.lector4500.SinLector
import com.avoqado.lector4500.Transporte
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** El lector 4500 de la PC visto desde la caja: nunca lanza, dice si está y suelta el USB si se va (hz:45c542ef:D1). */
class LectorUsbTest {
    private val reloj = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @AfterTest fun parar() = reloj.cancel()

    /** El almacén del aparato, en memoria: lo único que la prueba usa es la ruta del lector que eligió el gerente. */
    private class AlmacenDeLaPrueba : AlmacenDactilar {
        val datos = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun leer(llave: String): String? = datos[llave]
        override fun escribir(llave: String, valor: String?): Boolean {
            if (valor == null) datos.remove(llave) else datos[llave] = valor
            return true
        }
        override fun epoca(): Long = 0
        override fun vaciar() = Unit
    }

    private val almacen = AlmacenDeLaPrueba()

    /** Los USB de una PC: [conectados] son las rutas de sus lectores; abrir sin ruta sólo vale con uno solo. */
    private class Equipo(vararg rutas: String) {
        @Volatile var conectados = rutas.toList()
        val pedidas = CopyOnWriteArrayList<String?>()
        val abiertos = CopyOnWriteArrayList<TransporteFalso>()

        fun abrir(ruta: String?): Transporte {
            pedidas += ruta
            val cual = ruta ?: conectados.singleOrNull() ?: throw SinLector()
            if (cual !in conectados) throw SinLector()
            return TransporteFalso(ruta = cual).also { abiertos += it }
        }
    }

    /**
     * Un 4500 que enciende a la primera (registros en cero y la interrupción de encendido 56aa). Con
     * [desconectarAlEsperarDedo], en cuanto le piden esperar un dedo (modo 0x10) se va, como un cable que se jala.
     */
    private class TransporteFalso(private val desconectarAlEsperarDedo: Boolean = false, val ruta: String? = null) : Transporte {
        @Volatile var desconectado = false
        @Volatile var esperasDeDedo = 0
        @Volatile var cerrado = false
        @Volatile private var encendido = false

        override fun leerRegistros(registro: Int, cuantos: Int): ByteArray = sigue().let { ByteArray(cuantos) }

        override fun escribirRegistros(registro: Int, valores: ByteArray) {
            sigue()
            if (registro == 0x4e && valores.contentEquals(byteArrayOf(0x10))) esperasDeDedo++
            if (desconectarAlEsperarDedo && registro == 0x4e && valores.contentEquals(byteArrayOf(0x10))) desconectado = true
        }

        override fun leerInterrupcion(ms: Int): ByteArray? {
            sigue()
            if (!encendido) return byteArrayOf(0x56, 0xaa.toByte()).also { encendido = true }
            Thread.sleep(minOf(ms, 10).toLong())
            return null
        }

        override fun leerImagen(largoMaximo: Int, ms: Int): ByteArray = fail("no se llega a la imagen")

        override fun close() { cerrado = true }

        private fun sigue() = check(!desconectado) { "LIBUSB_ERROR_NO_DEVICE" }
    }

    private fun esperarHasta(que: String, condicion: () -> Boolean) {
        val limite = System.currentTimeMillis() + 5_000
        while (!condicion()) {
            if (System.currentTimeMillis() > limite) fail("No pasó en 5 s: $que")
            Thread.sleep(5)
        }
    }

    @Test fun `sin aparato dice SinLector`() {
        val revisiones = AtomicInteger()
        val lector = LectorUsb(abrir = { revisiones.incrementAndGet(); throw SinLector() }, almacen = almacen, reloj = reloj, cadaMs = 10)

        esperarHasta("dos revisiones") { revisiones.get() >= 2 }
        assertEquals(EstadoDelLector.SinLector, lector.estado.value)
    }

    @Test fun `sin controlador dice SinControlador`() {
        val lector = LectorUsb(abrir = { throw SinControlador() }, almacen = almacen, reloj = reloj, cadaMs = 10)

        esperarHasta("SinControlador") { lector.estado.value == EstadoDelLector.SinControlador }
    }

    @Test fun `una excepción cualquiera al abrir no lanza`() {
        // En la Mac no hay libusb: la primera vez falla al cargarla y las siguientes ya ni encuentran la clase.
        val revisiones = AtomicInteger()
        val lector = LectorUsb(
            abrir = {
                if (revisiones.incrementAndGet() == 1) throw UnsatisfiedLinkError("sin libusb")
                throw NoClassDefFoundError("org/usb4java/LibUsb")
            },
            almacen = almacen, reloj = reloj,
            cadaMs = 10,
        )

        esperarHasta("que siga revisando") { revisiones.get() >= 3 }
        assertEquals(EstadoDelLector.SinLector, lector.estado.value)
        assertNull(runBlocking { lector.capturar(10) })
    }

    @Test fun `con aparato dice Listo`() {
        val lector = LectorUsb(abrir = { TransporteFalso() }, almacen = almacen, reloj = reloj, cadaMs = 10)

        esperarHasta("Listo") { lector.estado.value == EstadoDelLector.Listo }
    }

    @Test fun `si se desconecta a media captura devuelve null y pasa a SinLector`() {
        val transporte = TransporteFalso(desconectarAlEsperarDedo = true)
        val primera = AtomicBoolean(true)
        val lector = LectorUsb(abrir = { if (primera.getAndSet(false)) transporte else throw SinLector() }, almacen = almacen, reloj = reloj, cadaMs = 10)
        esperarHasta("Listo") { lector.estado.value == EstadoDelLector.Listo }

        val imagen = runBlocking { lector.capturar(5_000) }

        assertNull(imagen)
        assertTrue(transporte.desconectado, "la captura sí llegó a esperar el dedo")
        assertEquals(EstadoDelLector.SinLector, lector.estado.value)
        assertTrue(transporte.cerrado, "suelta el USB")
    }

    @Test fun `con dos lectores y una ruta abre ese`() {
        val pc = Equipo("1-2", "1-4")
        almacen.escribir(LlavesDactilares.LECTOR_RUTA, "1-4")
        val lector = LectorUsb(abrir = pc::abrir, lectores = { pc.conectados }, almacen = almacen, reloj = reloj, cadaMs = 10)

        esperarHasta("Listo") { lector.estado.value == EstadoDelLector.Listo }
        assertEquals(listOf("1-4"), pc.abiertos.map { it.ruta })
        assertEquals("1-4", pc.pedidas.first())
    }

    @Test fun `con dos y sin ruta dice SinLector`() {
        val pc = Equipo("1-2", "1-4")
        val lector = LectorUsb(abrir = pc::abrir, lectores = { pc.conectados }, almacen = almacen, reloj = reloj, cadaMs = 10)

        esperarHasta("dos revisiones") { pc.pedidas.size >= 2 }
        assertEquals(EstadoDelLector.SinLector, lector.estado.value)
        assertTrue(pc.abiertos.isEmpty(), "no adivina cuál de los dos")
        assertEquals(listOf("1-2", "1-4"), lector.lectores(), "la página de ajustes distingue «hay varios» por lectores().size > 1")
    }

    @Test fun `conectar un segundo lector sin ruta elegida suelta el abierto y pide elegir`() {
        // Codex windows r1 #10: con uno abierto, conectar otro no obligaba a elegir y la caja seguía tomando del primero.
        val pc = Equipo("1-2")
        val lector = LectorUsb(abrir = pc::abrir, lectores = { pc.conectados }, almacen = almacen, reloj = reloj, cadaMs = 10)
        esperarHasta("Listo con uno") { lector.estado.value == EstadoDelLector.Listo }
        val a = pc.abiertos.single()

        pc.conectados = listOf("1-2", "1-4")

        esperarHasta("SinLector, como al arrancar con dos") { lector.estado.value == EstadoDelLector.SinLector }
        assertTrue(a.cerrado, "suelta el que tenía")
        assertEquals(2, lector.lectores().size)
        Thread.sleep(100)
        assertEquals(1, pc.abiertos.size, "no adivina cuál de los dos")
    }

    @Test fun `elegir otro lector con el POS abierto cambia el que captura`() {
        val pc = Equipo("1-2", "1-4")
        almacen.escribir(LlavesDactilares.LECTOR_RUTA, "1-2")
        val lector = LectorUsb(abrir = pc::abrir, lectores = { pc.conectados }, almacen = almacen, reloj = reloj, cadaMs = 10)
        esperarHasta("Listo con A") { lector.estado.value == EstadoDelLector.Listo }
        val a = pc.abiertos.single()

        almacen.escribir(LlavesDactilares.LECTOR_RUTA, "1-4")

        esperarHasta("abre B") { pc.abiertos.size == 2 && lector.estado.value == EstadoDelLector.Listo }
        val b = pc.abiertos.last()
        assertEquals("1-4", b.ruta)
        assertTrue(a.cerrado, "suelta el A")
        assertNull(runBlocking { lector.capturar(100) })
        assertEquals(1, b.esperasDeDedo, "la captura salió de B")
        assertEquals(0, a.esperasDeDedo)
    }

    @Test fun `cambiar la ruta no interrumpe una captura en curso`() {
        val pc = Equipo("1-2", "1-4")
        almacen.escribir(LlavesDactilares.LECTOR_RUTA, "1-2")
        val lector = LectorUsb(abrir = pc::abrir, lectores = { pc.conectados }, almacen = almacen, reloj = reloj, cadaMs = 10)
        esperarHasta("Listo con A") { lector.estado.value == EstadoDelLector.Listo }
        val a = pc.abiertos.single()

        val captura = reloj.async { lector.capturar(1_500) }
        esperarHasta("la captura espera el dedo") { a.esperasDeDedo >= 1 }
        almacen.escribir(LlavesDactilares.LECTOR_RUTA, "1-4")
        Thread.sleep(300)
        assertTrue(!a.cerrado, "no lo suelta a media captura")

        runBlocking { captura.await() }
        esperarHasta("abre B al terminar") { pc.abiertos.size == 2 && a.cerrado }
    }

    @Test fun `una ruta guardada que ya no está dice SinLector`() {
        val pc = Equipo("1-2", "1-4")
        almacen.escribir(LlavesDactilares.LECTOR_RUTA, "1-2")
        val lector = LectorUsb(abrir = pc::abrir, lectores = { pc.conectados }, almacen = almacen, reloj = reloj, cadaMs = 10)
        esperarHasta("Listo") { lector.estado.value == EstadoDelLector.Listo }
        val a = pc.abiertos.single()

        almacen.escribir(LlavesDactilares.LECTOR_RUTA, "7-7")

        esperarHasta("SinLector") { lector.estado.value == EstadoDelLector.SinLector }
        assertTrue(a.cerrado, "suelta el que tenía")
        assertEquals(1, pc.abiertos.size, "no abre ningún otro «por si acaso»")
    }

    @Test fun `lectores delega y nunca lanza`() {
        val bien = LectorUsb(abrir = { throw SinLector() }, lectores = { listOf("1-2", "1-4") }, almacen = almacen, reloj = reloj, cadaMs = 10_000)
        assertEquals(listOf("1-2", "1-4"), bien.lectores())

        val sinLibusb = LectorUsb(abrir = { throw SinLector() }, lectores = { throw UnsatisfiedLinkError("sin libusb") }, almacen = almacen, reloj = reloj, cadaMs = 10_000)
        assertEquals(emptyList(), sinLibusb.lectores())
    }
}
