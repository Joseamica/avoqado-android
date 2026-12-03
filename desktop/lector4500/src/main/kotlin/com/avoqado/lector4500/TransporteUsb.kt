package com.avoqado.lector4500

import org.usb4java.BufferUtils
import org.usb4java.Context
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

    /** Abre el primer 4500 conectado. Lanza [SinLector] si no está y [SinControlador] si está pero no se puede abrir. */
    fun abrir(): Transporte {
        val contexto = Context()
        val r = LibUsb.init(contexto)
        check(r == LibUsb.SUCCESS) { "No arrancó libusb: ${LibUsb.errorName(r)}" }
        try {
            return abrirEn(contexto)
        } catch (e: Throwable) {
            LibUsb.exit(contexto)
            throw e
        }
    }

    private fun abrirEn(contexto: Context): Transporte {
        val lista = DeviceList()
        val r = LibUsb.getDeviceList(contexto, lista)
        check(r >= 0) { "No pude listar los USB: ${LibUsb.errorName(r)}" }
        try {
            val lector = lista.firstOrNull {
                val desc = DeviceDescriptor()
                LibUsb.getDeviceDescriptor(it, desc) == LibUsb.SUCCESS && desc.idVendor() == VENDOR && desc.idProduct() == PRODUCTO
            } ?: throw SinLector()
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
