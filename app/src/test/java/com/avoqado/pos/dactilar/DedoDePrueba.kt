package com.avoqado.pos.dactilar

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.fail

/**
 * Para las pruebas de los lugares con PIN (hz:45c542ef:D1): la cajita real sobre un almacén en memoria y una persona con huella, que
 * está en la lista de la sucursal (la «Primera vez» sólo guarda el PIN de alguien que la lista todavía trae).
 * Pedir la lista se queda colgado a propósito hasta [soltarLaLista]: si el aviso de un rechazo esperara esa descarga, la prueba no
 * terminaría.
 */
internal class DedoDePrueba(
    private val venueId: String,
    val huella: HuellaDeLaSucursal =
        HuellaDeLaSucursal("sv-1", "st-1", "Persona Uno", "MANAGER", "rev-1", ParametrosDactilares.FORMATO, listOf("AQ==")),
) {
    val almacen = AlmacenEnMemoria()
    val cajita = CajitaDePines(almacen)
    private val lista = CompletableDeferred<Boolean>()
    val sinc = mockk<SincronizadorDeHuellas>(relaxed = true).also {
        coEvery { it.pedirAhora(any(), any()) } coAnswers { lista.await() }
    }
    val huellas = HuellasDeLaSucursal(almacen, SinComparar, cajita).also {
        check(it.reemplazar(venueId, 1, listOf(huella), 1, almacen.epoca()))
    }
    val dedoAPin = DedoAPin(cajita, sinc, huellas)

    /** Lo que se le manda al SERVIDOR con el PIN de la cajita de esta persona. */
    val suHuella = HuellaDelPin(huella.staffVenueId, huella.revision)

    /** Puso el dedo y la caja todavía no tiene su PIN. */
    fun primeraVez() = dedoAPin.que(venueId, huella) as DelDedo.PrimeraVez

    /** Puso el dedo y la caja ya tiene su PIN ([pin]). */
    fun conPinGuardado(pin: String = "4321"): DelDedo.MandarPin {
        cajita.guardarSiEsSuyo(venueId, huella, pin, QuienEntro.Staff(huella.staffId), almacen.epoca())
        return dedoAPin.que(venueId, huella) as DelDedo.MandarPin
    }

    /** Nadie compara aquí: el dedo ya viene reconocido. */
    private object SinComparar : ComparadorDeHuellas {
        override fun plantilla(img: ImagenDeHuella): ByteArray = error("no se usa")
        override fun contra(sonda: ByteArray): (ByteArray) -> Double = error("no se usa")
    }

    /** La lista por fin contesta (para que quien espera el trabajo de una pantalla no se quede esperando). */
    fun soltarLaLista() = lista.complete(false)

    fun guardado(): String? = cajita.pinDe(venueId, huella.staffVenueId, huella.revision)

    /** El rechazo corre aparte del aviso: se espera a que quite el PIN. */
    fun esperarQueSeQuite() {
        val limite = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < limite) {
            if (guardado() == null) return
            Thread.sleep(10)
        }
        fail("el PIN rechazado sigue en la cajita")
    }
}
