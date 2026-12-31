package com.avoqado.pos.core.data.network

import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Interceptor

/**
 * Lo que la app está mandando en este momento: escrituras al SERVIDOR y papel a las impresoras. La pantalla que lo pidió es la que hace lo
 * que sigue (la comanda, el ticket, quitar el borrador), así que al rehacerse no se cierra hasta que termine
 * ([com.avoqado.pos.navigation.PestanasAbiertas]). Las lecturas no cuentan: ésas sí se cortan (hz:7f6c365e:D4).
 */
internal object EnCamino {
    private val cuantos = AtomicInteger()
    val hay: Boolean get() = cuantos.get() > 0

    inline fun <T> contar(mandar: () -> T): T {
        cuantos.incrementAndGet()
        try {
            return mandar()
        } finally {
            cuantos.decrementAndGet()
        }
    }

    val escrituras = Interceptor { cadena ->
        val peticion = cadena.request()
        if (peticion.method == "GET" || peticion.method == "HEAD") cadena.proceed(peticion) else contar { cadena.proceed(peticion) }
    }
}
