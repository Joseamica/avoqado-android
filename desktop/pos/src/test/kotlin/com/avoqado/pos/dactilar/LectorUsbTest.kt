package com.avoqado.pos.dactilar

import com.avoqado.lector4500.SinControlador
import com.avoqado.lector4500.SinLector
import com.avoqado.lector4500.Transporte
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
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

    /**
     * Un 4500 que enciende a la primera (registros en cero y la interrupción de encendido 56aa). Con
     * [desconectarAlEsperarDedo], en cuanto le piden esperar un dedo (modo 0x10) se va, como un cable que se jala.
     */
    private class TransporteFalso(private val desconectarAlEsperarDedo: Boolean = false) : Transporte {
        @Volatile var desconectado = false
        @Volatile var cerrado = false
        @Volatile private var encendido = false

        override fun leerRegistros(registro: Int, cuantos: Int): ByteArray = sigue().let { ByteArray(cuantos) }

        override fun escribirRegistros(registro: Int, valores: ByteArray) {
            sigue()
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
        val lector = LectorUsb(abrir = { revisiones.incrementAndGet(); throw SinLector() }, reloj = reloj, cadaMs = 10)

        esperarHasta("dos revisiones") { revisiones.get() >= 2 }
        assertEquals(EstadoDelLector.SinLector, lector.estado.value)
    }

    @Test fun `sin controlador dice SinControlador`() {
        val lector = LectorUsb(abrir = { throw SinControlador() }, reloj = reloj, cadaMs = 10)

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
            reloj = reloj,
            cadaMs = 10,
        )

        esperarHasta("que siga revisando") { revisiones.get() >= 3 }
        assertEquals(EstadoDelLector.SinLector, lector.estado.value)
        assertNull(runBlocking { lector.capturar(10) })
    }

    @Test fun `con aparato dice Listo`() {
        val lector = LectorUsb(abrir = { TransporteFalso() }, reloj = reloj, cadaMs = 10)

        esperarHasta("Listo") { lector.estado.value == EstadoDelLector.Listo }
    }

    @Test fun `si se desconecta a media captura devuelve null y pasa a SinLector`() {
        val transporte = TransporteFalso(desconectarAlEsperarDedo = true)
        val primera = AtomicBoolean(true)
        val lector = LectorUsb(abrir = { if (primera.getAndSet(false)) transporte else throw SinLector() }, reloj = reloj, cadaMs = 10)
        esperarHasta("Listo") { lector.estado.value == EstadoDelLector.Listo }

        val imagen = runBlocking { lector.capturar(5_000) }

        assertNull(imagen)
        assertTrue(transporte.desconectado, "la captura sí llegó a esperar el dedo")
        assertEquals(EstadoDelLector.SinLector, lector.estado.value)
        assertTrue(transporte.cerrado, "suelta el USB")
    }
}
