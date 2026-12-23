package com.avoqado.pos.core.data.network

import okhttp3.Interceptor
import okhttp3.Response

/** Dice qué hora trae el aparato AL ENVIAR: con ella el SERVIDOR sabe cuánto esperó lo que se hizo sin internet, aunque el reloj esté corrido. */
internal class InterceptorDeHoraDelAparato(private val ahora: () -> Long = System::currentTimeMillis) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response =
        chain.proceed(chain.request().newBuilder().header("x-device-time", ahora().toString()).build())
}
