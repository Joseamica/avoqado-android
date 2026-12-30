package com.avoqado.pos.areatickets.presentation

import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every

/** hz:fb957f68:D2: la lista de vales por imprimir de un [SecureStorage] simulado. Uno relajado contestaría que el disco no guardó. */
internal class ValesSinPapelDePrueba(private val almacen: SecureStorage) {
    val lista = mutableListOf<String>()

    init {
        every { almacen.valesSinPapel(any()) } answers { lista.toList() }
        every { almacen.valeEmitido(any(), any(), any()) } answers {
            lista += thirdArg<String>()
            almacen.soltarLlaveDeEmisionDeVales(firstArg(), secondArg())
            true
        }
        every { almacen.dejarAlFinalValeSinPapel(any(), any()) } answers { if (lista.remove(secondArg<String>())) lista += secondArg<String>() }
        every { almacen.olvidarValeSinPapel(any(), any()) } answers { lista.remove(secondArg<String>()) }
    }
}
