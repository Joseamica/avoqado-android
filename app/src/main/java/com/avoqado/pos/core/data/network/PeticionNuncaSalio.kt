package com.avoqado.pos.core.data.network

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * La petición seguro NO salió del aparato: no conectó. Si OkHttp ya había intentado antes con otra conexión (`suppressed`), ese
 * intento pudo llegar: entonces es dudosa. Lo usan las reservas y el alta de la orden de compra (hz:99a60f18:D1).
 */
internal fun peticionNuncaSalio(e: Throwable): Boolean = e.suppressed.isEmpty() && (
    e is ConnectException || e is UnknownHostException || e is NoRouteToHostException ||
        e is SSLHandshakeException || e is SSLPeerUnverifiedException
    )
