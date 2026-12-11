package com.avoqado.lector4500

import org.usb4java.BufferUtils
import org.usb4java.Context
import org.usb4java.Device
import org.usb4java.DeviceDescriptor
import org.usb4java.DeviceHandle
import org.usb4java.DeviceList
import org.usb4java.LibUsb

/** No hay ningún lector 05ba:000a conectado. */
class SinLector : Exception()

/** El lector está conectado pero Windows no deja abrirlo: le falta el controlador genérico WinUSB (o lo tiene otro programa). */
class SinControlador : Exception()

/** El cable de verdad: libusb (usb4java). En Windows el lector necesita el controlador genérico WinUSB. */
object TransporteUsb {
    private const val VENDOR: Short = 0x05ba
    private const val PRODUCTO: Short = 0x000a
    private const val MAXIMO_DE_PUERTOS = 8   // la especificación USB deja 7 hubs en cadena

    /**
     * La ruta `bus-puerto` de cada 4500 conectado (por ejemplo `1-4.2`: bus 1, puerto 4, puerto 2 del hub). Se mantiene igual mientras
     * el lector siga en el mismo puerto USB de la PC. Lanza lo que lance libusb si no se puede cargar (ver `LectorUsb.lectores`).
     */
    fun lectores(): List<String> = conLista { lista -> lista.map { it.second } }

    /**
     * Abre un 4500. Sin [ruta] abre el único que haya; con varios y sin ruta lanza [SinLector] (no adivina cuál), igual que con una
     * [ruta] que ya no está. Lanza [SinControlador] si está pero no se puede abrir.
     */
    fun abrir(ruta: String? = null): Transporte {
        val contexto = Context()
        val r = LibUsb.init(contexto)
        check(r == LibUsb.SUCCESS) { "No arrancó libusb: ${LibUsb.errorName(r)}" }
        try {
            return abrirEn(contexto, ruta)
        } catch (e: Throwable) {
            LibUsb.exit(contexto)
            throw e
        }
    }

    /** Cuál de las [rutas] conectadas toca abrir; [SinLector] si no hay una sola respuesta clara. */
    internal fun elegirRuta(rutas: List<String>, pedida: String?): String =
        if (pedida != null) pedida.takeIf { it in rutas } ?: throw SinLector() else rutas.singleOrNull() ?: throw SinLector()

    private fun abrirEn(contexto: Context, ruta: String?): Transporte {
        val lista = DeviceList()
        val r = LibUsb.getDeviceList(contexto, lista)
        check(r >= 0) { "No pude listar los USB: ${LibUsb.errorName(r)}" }
        try {
            val conectados = lectoresEn(lista)
            val cual = elegirRuta(conectados.map { it.second }, ruta)
            val lector = conectados.first { it.second == cual }.first
            val manija = DeviceHandle()
            revisar(LibUsb.open(lector, manija), "abrir")
            val tomar = LibUsb.claimInterface(manija, 0)
            if (tomar != LibUsb.SUCCESS) {
                LibUsb.close(manija)
                revisar(tomar, "tomar")
            }
            return Usb(contexto, manija)
        } finally {
            LibUsb.freeDeviceList(lista, true)
        }
    }

    private fun <T> conLista(bloque: (List<Pair<Device, String>>) -> T): T {
        val contexto = Context()
        val r = LibUsb.init(contexto)
        check(r == LibUsb.SUCCESS) { "No arrancó libusb: ${LibUsb.errorName(r)}" }
        try {
            val lista = DeviceList()
            val n = LibUsb.getDeviceList(contexto, lista)
            check(n >= 0) { "No pude listar los USB: ${LibUsb.errorName(n)}" }
            try {
                return bloque(lectoresEn(lista))
            } finally {
                LibUsb.freeDeviceList(lista, true)
            }
        } finally {
            LibUsb.exit(contexto)
        }
    }

    private fun lectoresEn(lista: DeviceList): List<Pair<Device, String>> = lista.mapNotNull {
        val desc = DeviceDescriptor()
        if (LibUsb.getDeviceDescriptor(it, desc) == LibUsb.SUCCESS && desc.idVendor() == VENDOR && desc.idProduct() == PRODUCTO) it to ruta(it) else null
    }

    /** `bus-puerto[.puerto…]`; si libusb no sabe los puertos (raro), cae a la dirección, que sólo dura hasta que lo desconecten. */
    private fun ruta(dispositivo: Device): String {
        val puertos = BufferUtils.allocateByteBuffer(MAXIMO_DE_PUERTOS)
        val n = LibUsb.getPortNumbers(dispositivo, puertos)
        val camino = if (n > 0) (0 until n).joinToString(".") { (puertos.get(it).toInt() and 0xff).toString() } else "d${LibUsb.getDeviceAddress(dispositivo)}"
        return "${LibUsb.getBusNumber(dispositivo)}-$camino"
    }

    private fun revisar(r: Int, paso: String) {
        when (r) {
            LibUsb.SUCCESS -> Unit
            LibUsb.ERROR_NOT_SUPPORTED, LibUsb.ERROR_ACCESS -> throw SinControlador()
            LibUsb.ERROR_NO_DEVICE -> throw SinLector() // lo desconectaron entre la lista y abrirlo
            else -> throw IllegalStateException("No se pudo $paso el lector: ${LibUsb.errorName(r)}")
        }
    }

    private class Usb(private val contexto: Context, private val manija: DeviceHandle) : Transporte {
        override fun leerRegistros(registro: Int, cuantos: Int): ByteArray {
            val buf = BufferUtils.allocateByteBuffer(cuantos)
            val r = LibUsb.controlTransfer(manija, VENDOR_IN, PETICION, registro.toShort(), 0, buf, 5_000)
            check(r >= 0) { "Leer registro ${Integer.toHexString(registro)}: ${LibUsb.errorName(r)}" }
            return ByteArray(r).also { buf.get(it) }
        }

        override fun escribirRegistros(registro: Int, valores: ByteArray) {
            val buf = BufferUtils.allocateByteBuffer(valores.size).put(valores)
            buf.rewind()
            val r = LibUsb.controlTransfer(manija, VENDOR_OUT, PETICION, registro.toShort(), 0, buf, 5_000)
            check(r >= 0) { "Escribir registro ${Integer.toHexString(registro)}: ${LibUsb.errorName(r)}" }
        }

        override fun leerInterrupcion(ms: Int): ByteArray? {
            val buf = BufferUtils.allocateByteBuffer(64)
            val leidos = BufferUtils.allocateIntBuffer()
            val r = LibUsb.interruptTransfer(manija, EP_INTERRUPCION, buf, leidos, ms.toLong())
            if (r == LibUsb.ERROR_TIMEOUT) return null
            check(r >= 0) { "Interrupción: ${LibUsb.errorName(r)}" }
            return ByteArray(leidos.get(0)).also { buf.get(it) }
        }

        override fun leerImagen(largoMaximo: Int, ms: Int): ByteArray {
            val buf = BufferUtils.allocateByteBuffer(largoMaximo)
            val leidos = BufferUtils.allocateIntBuffer()
            val r = LibUsb.bulkTransfer(manija, EP_IMAGEN, buf, leidos, ms.toLong())
            check(r >= 0) { "Imagen: ${LibUsb.errorName(r)} (${leidos.get(0)} bytes)" }
            return ByteArray(leidos.get(0)).also { buf.get(it) }
        }

        override fun close() {
            LibUsb.releaseInterface(manija, 0)
            LibUsb.close(manija)
            LibUsb.exit(contexto)
        }

        private companion object {
            const val VENDOR_OUT: Byte = 0x40
            const val VENDOR_IN: Byte = 0xc0.toByte()
            const val PETICION: Byte = 0x04
            const val EP_INTERRUPCION: Byte = 0x81.toByte()
            const val EP_IMAGEN: Byte = 0x82.toByte()
        }
    }
}
