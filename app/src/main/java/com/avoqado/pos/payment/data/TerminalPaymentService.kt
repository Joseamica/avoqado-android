package com.avoqado.pos.payment.data

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.conSello
import com.avoqado.pos.core.data.network.selloDeLaPasadaEnCurso
import com.avoqado.pos.payment.domain.CancelacionDeCobro
import com.avoqado.pos.payment.domain.CardChargeDecision
import com.avoqado.pos.payment.domain.CardChargeOutcome
import com.avoqado.pos.payment.domain.ChargeStatusProbe
import com.avoqado.pos.payment.domain.ChargeWaitEnding
import com.avoqado.pos.payment.domain.CobroPendiente
import com.avoqado.pos.payment.domain.CreationRejection
import com.avoqado.pos.payment.domain.PendientesDeTarjeta
import com.avoqado.pos.payment.domain.ProbeDecision
import com.avoqado.pos.payment.domain.VentasCobradasConTarjeta
import com.avoqado.pos.printing.data.model.ReceiptData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TerminalPaymentService @Inject constructor(
    private val secureStorage: SecureStorage,
    baseClient: OkHttpClient,
    /**
     * D12 (final fix ronda 2, R2-1): la marca «aquí ya se cobró» de la copia de «Pedidos», que deja [quitar]. Hilt (y Guice) siempre la
     * pasan; null sólo en las pruebas que no tratan de la copia (entonces un positivo sale como antes).
     */
    private val cuentasCobradas: com.avoqado.pos.orders.data.CuentasCobradasAqui? = null,
) {
    // Terminal payments need extended timeout since the server waits through TPV retries.
    private val client = baseClient.newBuilder()
        .readTimeout(310, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    /**
     * Cliente APARTE para consultar el estado, con plazos cortos.
     *
     * 🔴 No reusar el de 310 s: ese plazo largo existe porque alguien tiene que llegar a
     * pasar la tarjeta — una CONSULTA no espera a nadie. Con el cliente largo, tres sondeos
     * contra un proxy que acepta la conexión y nunca contesta dan hasta ~15 min de
     * "Consultando…", que es exactamente el modo de falla que el tope de espera vino a matar.
     * `callTimeout` acota la llamada COMPLETA (conexión + cuerpo), no sólo el hueco entre bytes.
     */
    private val statusClient = baseClient.newBuilder()
        .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        .apply {
            // 🔴 Misma regla que `OrderRepository.moneyClient`: NINGUNA llamada
            // corta de la ruta del dinero se queda esperando a que una persona
            // teclee un PIN. La consulta de recuperación pega a una ruta con
            // `payments:read`, así que un 403 overridable abriría el teclado
            // dentro de estos 10 s — reventando el plazo y dejando el cobro en
            // desenlace indeterminado. Posición 0 para que el
            // `ForbiddenInterceptor` copiado la vea ya marcada.
            interceptors().add(0, okhttp3.Interceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.FAIL_FAST_HEADER, "1")
                        .build(),
                )
            })
        }
        .build()

    /**
     * C4 (P7, fix 0 de la duda 3, 22-oct): el cliente de la LISTA de terminales. Corto en la RED —5 s para conectar, 8 s
     * sin recibir un byte—, pero SIN tope de llamada entera (`callTimeout`) y SIN la marca de no esperar un PIN.
     *
     * 🔴 Por qué no [statusClient]: la ruta pide `payments:create`, y un mesero sin él pasa por el override de gerente
     * (`ForbiddenInterceptor` bloquea el hilo de la llamada hasta que el gerente teclea; puede tardar más de 10 s). Con el
     * `callTimeout` de 10 s esa espera mataba la llamada, y con `FAIL_FAST_HEADER` el teclado ni se abría: el mesero veía
     * «No tienes permiso» donde antes listaba con el PIN. Los topes de conexión y de lectura sólo corren mientras se habla
     * con el servidor, nunca mientras se espera a una persona, y el reintento con el token estrena los suyos.
     */
    private val listClient = baseClient.newBuilder()
        .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    /** Seam de pruebas: apuntar a un MockWebServer. En producción es [ApiConstants.BASE_URL]. */
    @androidx.annotation.VisibleForTesting
    internal var baseUrl: String = ApiConstants.BASE_URL

    /**
     * Seam de pruebas: dónde corre cada llamada HTTP. En producción, [Dispatchers.IO]. Las pruebas de pantalla con el
     * servicio REAL lo cambian por uno que corre en el hilo de la prueba: con el reloj virtual de `runTest`, un salto a
     * otro hilo deja vencer el tope de 35 s de la re-consulta antes de que llegue la respuesta.
     */
    @androidx.annotation.VisibleForTesting
    internal var io: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO

    private companion object {
        /**
         * Tope de reloj de pared del ciclo de re-consulta. Con `statusClient` cada llamada ya
         * está acotada a 10 s; esto cierra el caso patológico (3 llamadas lentas + esperas)
         * para que "Consultando…" nunca se vuelva otro cuelgue.
         */
        const val RECONCILE_CEILING_MS = 35_000L

        /** Quien cobra entró sin internet y el SERVIDOR todavía no le abre su sesión (hz:45c542ef:D4). */
        const val SIN_SESION_TODAVIA =
            "Este cobro no se envió: todavía no hay conexión con Avoqado. Vuelve a intentarlo en unos segundos o cobra en efectivo."

        /**
         * Cuántas veces se repite el POST cuando el servidor contesta que la ADMISIÓN está ocupada
         * (503 `TERMINAL_PAYMENT_ADMISSION_RETRY`). Acotado: si no cede, se cae al camino de
         * siempre —consultar el estado— y la llave durable se conserva.
         */
        const val MAX_REINTENTOS_DE_ADMISION = 2
        const val ESPERA_DE_ADMISION_MS = 400L

        /** R100: llaves del contexto durable de un cobro que salió de la bandeja «Pedidos en línea». */
        const val BANDEJA_SALDO = "bandejaSaldoAntesCents"
        const val BANDEJA_FOLIO = "bandejaEsFolio"
        /** D14: el cobro con tarjeta salió de otra pantalla que cobra una cuenta que ya existía; igual deja su marca. */
        const val BANDEJA_FUERA = "bandejaFuera"
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    /** El `code` del cuerpo de un rechazo, si el cuerpo es nuestro y lo trae. */
    private fun codigoDeRechazo(body: String): String? =
        runCatching { json.decodeFromString(TerminalPaymentRejectionDto.serializer(), body).code }.getOrNull()

    // Track current request for cancellation
    private var currentRequestId: String? = null
    private var currentTerminalId: String? = null
    private var currentVenueId: String? = null

    /**
     * El intento que TODAVÍA puede estar moviendo dinero: vive desde antes del POST hasta que el
     * intento entero termina (re-consulta incluida).
     *
     * 🔴 No es lo mismo que [currentRequestId], que se limpia en cuanto el POST vuelve: entre esa
     * limpieza y el final de la reconciliación pasan hasta 35 s en los que la pantalla sigue en
     * «Procesando pago…» y el cajero puede tocar Cancelar. Con `currentRequestId` esa cancelación
     * se quedaba sin solicitud a la que apuntar.
     */
    private var intentoVivo: IntentoDeCobroEnVuelo? = null
    private val attemptLock = Any()
    // Retained only while the bounded POST or recovery cycle is alive.
    private val activePosts = mutableSetOf<String>()
    private val recoveredPosts = mutableMapOf<String, TerminalPaymentResult>()
    private class RecoveryFlight {
        val result = kotlinx.coroutines.CompletableDeferred<TerminalPaymentResult>()
        @Volatile var hasRecoveryConsumer = false
    }
    private val recoveryFlights = mutableMapOf<String, RecoveryFlight>()

    private fun recoveredPost(requestId: String): TerminalPaymentResult? = synchronized(attemptLock) {
        recoveredPosts[requestId]?.let { if (it is TerminalPaymentResult.Success) it.copy(alreadyRecovered = true) else it }
    }

    private fun clearCurrent(requestId: String) = synchronized(attemptLock) {
        if (currentRequestId == requestId) {
            currentRequestId = null
            currentTerminalId = null
            currentVenueId = null
        }
    }

    /**
     * El cobro que sigue vivo en este aparato (POST o re-consulta), si lo hay. Es a quien apunta
     * «Cancelar» desde «Procesando pago…».
     */
    fun intentoEnVuelo(): IntentoDeCobroEnVuelo? = synchronized(attemptLock) { intentoVivo }

    private fun terminarIntento(requestId: String) = synchronized(attemptLock) {
        if (intentoVivo?.requestId == requestId) intentoVivo = null
    }

    /**
     * El cliente de la DECLARACIÓN del cajero.
     *
     * 🔴 MEDIDO EN UNA SUNMI D3 (21-sep) y revertido el mismo día: este cliente llegó a apagar
     * `retryOnConnectionFailure` y a mandar el cuerpo en un solo envío, para que OkHttp no pudiera
     * reenviar la declaración. **Eso dejaba el botón inservible en una red normal.** Son dos cosas
     * distintas que se parecen:
     *
     *  · **reintento de CONEXIÓN** — el socket keep-alive ya estaba cerrado, el servidor NO recibió
     *    nada. Repetir es seguro SIEMPRE, y es lo que hace OkHttp solo.
     *  · **reenvío por RESPUESTA** — el servidor contestó (408, 503 `Retry-After: 0`), o sea que sí
     *    recibió la declaración. Repetir ahí es lo que hay que cuidar.
     *
     * Al apagar el primero, el POST moría con `unexpected end of stream` y **nunca llegaba al
     * servidor** (0 registros), mientras la pantalla culpaba a la red: «Necesitas conexión». El
     * servidor manda `Keep-Alive: timeout=5` y entre dos toques del cajero pasan más de 5 s, así que
     * la conexión rancia es el caso NORMAL, no el raro.
     *
     * Contra el reenvío la protección es la IDEMPOTENCIA, que ya existe y está probada: la
     * declaración viaja con un `resolutionId` determinista y el servidor deduplica por `bodyHash`
     * (replay idempotente). Repetir la MISMA declaración devuelve la MISMA resolución sin re-auditar
     * ni reescribir — o la rechaza si entretanto apareció evidencia de cobro.
     */
    private val clienteDeLaDeclaracion by lazy { statusClient }

    /**
     * C4 (P4): el MISMO cliente de la declaración, sin el registro de cuerpos. Con `supervisorPin` el cuerpo lleva el PIN de
     * un gerente, y el `HttpLoggingInterceptor` del cliente compartido (nivel BODY en las compilaciones de depuración,
     * `NetworkModule`) lo escribiría en logcat. 🔴 El PIN nunca se registra, nunca se guarda y nunca va en la URL.
     * Comparte el pool de conexiones (`newBuilder`): la reconexión de una conexión rancia sigue igual.
     */
    private val clienteDeLaDeclaracionConPin by lazy {
        clienteDeLaDeclaracion.newBuilder()
            .apply { interceptors().removeAll { com.avoqado.pos.core.di.esRegistroDeRed(it) } }
            .build()
    }

    /**
     * Contexto guardado del cobro (su entrada en la lista durable), si corresponde a ESA solicitud.
     *
     * Es lo que permite cancelar desde «Cobro sin confirmar» o desde «Error», cuando el POST ya
     * terminó y el servicio no conserva nada en memoria: terminal, venue y orden salen del disco.
     * Una entrada ya soltada se sigue encontrando en [soltados], como la llave vieja dejaba su
     * contexto en disco al soltarse.
     */
    fun contextoDe(requestId: String): ContextoDeCobro? =
        (pendientes().firstOrNull { it.requestId == requestId } ?: soltado(requestId))?.let(::contextoDeEntrada)

    private fun contextoDeEntrada(entrada: CobroPendiente): ContextoDeCobro? {
        val datos = runCatching { JSONObject(entrada.contexto) }.getOrNull() ?: return null
        if (datos.optString("requestId") != entrada.requestId) return null
        fun texto(llave: String): String? = datos.optString(llave).takeIf { it.isNotBlank() }
        return ContextoDeCobro(
            requestId = entrada.requestId,
            venueId = texto("venueId"),
            terminalId = texto("terminalId"),
            orderId = texto("orderId"),
            amountCents = if (datos.has("amountCents")) datos.optInt("amountCents") else null,
            tipCents = if (datos.has("tipCents")) datos.optInt("tipCents") else null,
            // Ronda 2: la ventana de 10 min arranca en el cobro (`creadoEn`); si no consta, en cuándo se CONFIRMÓ.
            desdeMillis = if (datos.has("creadoEn")) datos.optLong("creadoEn") else entrada.cobradoEn,
            cobrado = entrada.cobrado,
            venta = PendientesDeTarjeta.ventaDe(entrada.contexto),
            deLaBandeja = if (datos.has(BANDEJA_SALDO)) {
                com.avoqado.pos.onlineorders.data.CobroDeLaBandeja(datos.optLong(BANDEJA_SALDO), datos.optBoolean(BANDEJA_FOLIO),
                    fueraDeLaBandeja = datos.optBoolean(BANDEJA_FUERA))
            } else {
                null
            },
        )
    }

    /**
     * Marca, SÍNCRONO, que el cajero pidió cancelar ESTE cobro.
     *
     * 🔴 Se escribe antes de cualquier red a propósito: mientras el POST sigue en vuelo, un 409/504
     * posterior NO se puede leer como «no se cobró» — es exactamente el doble cobro del 2026-08-10.
     */
    fun marcarCancelacionPedida(requestId: String) {
        cancelRequestedFor = requestId
    }

    /**
     * Suelta la entrada durable de ESTA solicitud y sólo la suya; su contexto se recuerda en [soltados].
     *
     * 🔴 H2 (26-sep): un cobro que SÍ pasó no lo suelta un «no se cobró» posterior — el dinero probado manda, jamás al revés.
     * Sale con el «Entendido» de ESE cobro, cuando el flujo que lo mandó lo aplica como su pago ([reconocerCobro]) o al vencer
     * su ventana de 10 min.
     */
    fun soltarLlaveSiEs(requestId: String) {
        synchronized(attemptLock) {
            val entrada = pendientes().firstOrNull { it.requestId == requestId } ?: return
            if (entrada.cobrado) return
            synchronized(soltados) { soltados[requestId] = entrada }
            secureStorage.removePendingCardCharge(requestId)
            _revisionDeTarjetas.update { it + 1 }
        }
    }

    /**
     * H2: el cobro SALE de la lista durable, esté marcado o no: por el «Entendido» de ESE cobro, o porque el flujo que lo
     * mandó lo aplica como SU pago (pantalla de éxito). Si no, un «SÍ pasó» dura su ventana de 10 min y se purga solo.
     */
    fun reconocerCobro(requestId: String) {
        synchronized(attemptLock) {
            reconocidos += requestId
            pendientes().firstOrNull { it.requestId == requestId }?.let(::quitar)
        }
    }

    /**
     * hz:83064746:D5: el carrito aplicó este cobro como SU pago y ya retiró su copia guardada (Codex r4 #4): sale de la lista y su venta
     * deja de constar «ya pagada» ([ventaCobradaEn]), para que el saldo que quede se cobre. Hasta entonces la venta sigue frenada, que es
     * lo correcto si la app muere a la mitad (la tarjeta sí pagó). «Entendido» ([reconocerCobro]) sólo quita el aviso.
     */
    fun adoptarCobro(requestId: String) = synchronized(attemptLock) {
        // Codex r6 #9 y r7 #10: aplicado, ya no hay venta que recordar, pero sale por [quitar] con su positivo (la marca de «Pedidos»
        // y de la bandeja se escribe), también si el disco no lo aceptó.
        adoptados += requestId
        reconocerCobro(requestId)
        ventasSinGuardar.remove(requestId)
        ventasPorSoltar += requestId
        soltarVentas()
    }

    /** hz:83064746:D5 (Codex r7 #9): los cobros que su flujo aplicó como su pago. Su venta ya no se vuelve a anotar como pagada. */
    private val adoptados = mutableSetOf<String>()

    /**
     * hz:83064746:D5 (Codex r3 #3 y #5): lo que el disco no aceptó de la lista de ventas ya pagadas, como N4 con las marcas: las ventas
     * por anotar (frenan aunque «Entendido» quite su aviso) y los cobros ya aplicados por soltar (no frenan el saldo). Cada lectura reintenta
     * soltar. Tras reiniciar con el disco fallando, la venta por anotar no se pierde: su intento se guardó ANTES de mandarse y sigue en duda
     * ([hayDudaDe]), así que la caja lo vuelve a revisar antes de cobrarla (Codex r4 #3).
     */
    private val ventasSinGuardar = mutableMapOf<String, VentasCobradasConTarjeta.Venta>()
    private val ventasPorSoltar = mutableSetOf<String>()

    private fun soltarVentas() {
        ventasPorSoltar.removeAll { secureStorage.olvidarVentaCobrada(it) }
        if (ventasPorSoltar.isNotEmpty()) Log.e("💳", "❌ No se pudo soltar en disco la venta de ${ventasPorSoltar.size} cobro(s): se suelta en memoria")
    }

    /**
     * N2 (Codex r2): lo que ESTE proceso reconoció, adoptó o purgó por vencido. Sólo eso impide que un positivo tardío
     * vuelva a poner el cobro: una entrada AUSENTE por un negativo independiente (declaración, cancelación) no es «Entendido».
     * ponytail: sólo en memoria — tras reiniciar, un positivo tardío puede repetir un «SÍ pasó» ya visto (avisa de más, dura
     * su ventana).
     */
    private val reconocidos = mutableSetOf<String>()

    /** N4 (Codex r2): marcas «SÍ pasó» que el disco no aceptó. Siguen a la vista (en memoria) y la lectura siguiente las reintenta. */
    private val marcasSinGuardar = mutableMapOf<String, CobroPendiente>()

    private fun quitar(entrada: CobroPendiente) {
        // 🔴 DINERO. hz:83064746:D5 (Codex r5 #3): si el disco no dejó anotar que su venta ya se pagó, este intento guardado es lo único
        // que la recuerda tras reiniciar: no se borra hasta que la marca entre. «Entendido» lo vuelve a intentar.
        if (entrada.requestId !in adoptados && entrada.requestId in ventasSinGuardar && !guardarMarca(marcasSinGuardar[entrada.requestId] ?: entrada.copy(cobrado = true))) {
            reconocidos += entrada.requestId
            return
        }
        reconocidos += entrada.requestId
        marcasSinGuardar.remove(entrada.requestId)
        synchronized(soltados) { soltados[entrada.requestId] = entrada }
        val marca = marcaDeLaBandeja(entrada)
        // D12 (final fix ronda 2, R2-1): un positivo con orden deja, en el MISMO commit, la marca «aquí ya se cobró» de la copia de
        // «Pedidos» (la bandeja ya tiene la suya; sus pedidos nunca se cobran desde la copia).
        val cuenta = if (marca == null) cuentaCobradaAqui(entrada) else null
        when {
            marca != null -> if (!secureStorage.quitarCobroYAnotarFolio(entrada.requestId) { com.avoqado.pos.onlineorders.data.FoliosCobradosConTarjeta.agregar(it, marca) }) {
                Log.e("💳", "❌ No se pudo guardar en disco que ${entrada.orderId} se cobró con tarjeta (${entrada.requestId})")
            }
            cuenta != null && cuentasCobradas != null -> if (!cuentasCobradas.quitarTarjetaYAnotar(entrada.requestId, cuenta)) {
                // Sigue en la lista (también gris para la copia) y se reintenta al vencer su ventana.
                Log.e("💳", "❌ No se pudo guardar en disco que la cuenta ${cuenta.orderId} se cobró con tarjeta (${entrada.requestId})")
            }
            else -> secureStorage.removePendingCardCharge(entrada.requestId)
        }
    }

    /** R2-1: la marca de la copia de «Pedidos» de un positivo con orden (null = no era un positivo o no se sabe de qué orden). */
    private fun cuentaCobradaAqui(entrada: CobroPendiente): com.avoqado.pos.orders.data.CuentaCobradaAqui? {
        if (!entrada.cobrado) return null
        val contexto = contextoDeEntrada(entrada)
        val orden = contexto?.orderId ?: entrada.orderId ?: return null
        return com.avoqado.pos.orders.data.CuentaCobradaAqui(llave = "tarjeta:${entrada.requestId}", venueId = contexto?.venueId, orderId = orden)
    }

    /**
     * 🔴 R100: el ÚNICO punto donde un positivo sale de la lista durable es [quitar] (adopción del flujo que lo mandó, «Entendido» o
     * vencimiento de su ventana), y los tres caminos que lo traen —respuesta directa, desenlace tardío y conciliación— lo MARCAN antes
     * de entregarlo ([marcarCobrado]). Si el cobro salió de la bandeja de «Pedidos en línea», al salir deja su marca «aquí ya se
     * cobró» en el MISMO commit: la bandeja nunca vuelve a ofrecer efectivo sobre él con una lista vieja. null = no era un positivo,
     * o no era de la bandeja, o su contexto no dice de qué negocio y orden es.
     */
    private fun marcaDeLaBandeja(entrada: CobroPendiente): com.avoqado.pos.onlineorders.data.FolioCobradoConTarjeta? {
        if (!entrada.cobrado) return null
        val contexto = contextoDeEntrada(entrada) ?: return null
        val bandeja = contexto.deLaBandeja ?: return null
        val orden = contexto.orderId ?: return null
        return com.avoqado.pos.onlineorders.data.FolioCobradoConTarjeta(
            orderId = orden,
            montoCents = (contexto.amountCents ?: 0).toLong(),
            saldoAntesCents = bandeja.saldoAntesCents,
            enMs = entrada.cobradoEn ?: System.currentTimeMillis(),
            venueId = contexto.venueId,
            requestId = entrada.requestId,
            esFolio = bandeja.esFolio,
            fueraDeLaBandeja = bandeja.fueraDeLaBandeja,
        )
    }

    /**
     * R100, fuentes (b) y (d) de `dineroSinConfirmar`: los cobros con tarjeta de este aparato que siguen en la lista durable y pueden
     * ser del negocio [venueId] (un contexto ilegible o sin negocio cuenta: falla cerrado). `cobrado` = consta que SÍ pasó (por
     * cualquier camino); si no, sigue en duda. Las dudas ya declaradas sin cobro no salen.
     */
    fun cobrosConTarjetaDelNegocio(venueId: String?): List<ContextoDeCobro> = vigentes()
        .map { contextoDeEntrada(it) ?: ContextoDeCobro(it.requestId, venueId = null, terminalId = null, orderId = it.orderId, cobrado = it.cobrado) }
        .filter { venueId == null || it.venueId == null || it.venueId == venueId }

    /**
     * H2: consta que ese cobro SÍ pasó: se MARCA (no se borra), también si ya no estaba — N2: ausencia no es «Entendido»;
     * sólo lo reconocido/adoptado/purgado por ESTE proceso ([reconocidos]) no vuelve.
     *
     * @return `false` si el disco no aceptó la marca: N4 la conserva en memoria y la reintenta en la lectura siguiente.
     */
    private fun marcarCobrado(requestId: String): Boolean = synchronized(attemptLock) {
        if (requestId.isBlank()) return true
        val entrada = pendientes().firstOrNull { it.requestId == requestId } // la lectura ya reintentó las marcas pendientes (N4)
        if (requestId in marcasSinGuardar) return false
        // Codex r7 #9: ya aplicado, y su intento no se pudo borrar: sale ahora como positivo (con sus marcas), sin anotar su venta.
        if (requestId in adoptados) return true.also { entrada?.let { quitar(it.copy(cobrado = true, cobradoEn = it.cobradoEn ?: System.currentTimeMillis())) } }
        if (entrada?.cobrado == true || (entrada == null && requestId in reconocidos)) return true
        val previo = entrada ?: soltado(requestId)
        guardarMarca(
            CobroPendiente(
                requestId,
                previo?.orderId,
                previo?.contexto ?: JSONObject().put("requestId", requestId).toString(),
                cobrado = true,
                cobradoEn = System.currentTimeMillis(),
            ),
        ).also { _revisionDeTarjetas.update { it + 1 } }
    }

    private fun guardarMarca(marca: CobroPendiente): Boolean =
        secureStorage.persistCobroQueSiPaso(marca.requestId, marca.orderId, marca.contexto, marca.cobradoEn ?: System.currentTimeMillis())
            .also { guardada ->
                if (guardada) {
                    marcasSinGuardar.remove(marca.requestId)
                    ventasSinGuardar.remove(marca.requestId)
                } else {
                    marcasSinGuardar[marca.requestId] = marca
                    PendientesDeTarjeta.ventaDe(marca.contexto)?.let {
                        ventasSinGuardar[marca.requestId] = VentasCobradasConTarjeta.Venta(marca.requestId, it,
                            PendientesDeTarjeta.creadoEn(marca.contexto) ?: marca.cobradoEn ?: System.currentTimeMillis())
                    }
                    Log.e("💳", "❌ No se pudo marcar en disco que el cobro ${marca.requestId} SÍ pasó: se conserva en memoria y se reintenta")
                }
            }

    /**
     * Deja este cobro en la lista durable, para que la próxima venta lo muestre. Cada cobro conserva
     * su entrada (25-sep): ya no hay «ranura ocupada por otro cobro» que obligue a esperar.
     *
     * @return `false` sólo si el disco no aceptó la escritura: quien llama conserva su aviso y lo
     *   reintenta (la llave vieja, en ese caso, reventaba con un `check`).
     */
    fun armarLlave(requestId: String): Boolean = synchronized(attemptLock) {
        // Ya declarado sin cobro: su desenlace consta, no vuelve a la lista (P2 Codex). Y una llave EN BLANCO no es una
        // referencia: el GET del estado iría sin id y la venta siguiente cargaría un aviso que nadie puede resolver.
        if (requestId.isBlank() || yaDeclaradoSinCobro(requestId) || requestId in reconocidos) return true
        if (pendientes().any { it.requestId == requestId }) return true
        // Se re-arma con SU contexto (orden, importe, venue) si este proceso lo soltó antes: sin él, la misma venta ya no
        // reconocería el cobro como suyo y no esperaría.
        val previo = soltado(requestId)
        secureStorage.persistPendingCardCharge(
            requestId,
            previo?.orderId,
            previo?.contexto ?: JSONObject().put("requestId", requestId).toString(),
        ).also { _revisionDeTarjetas.update { n -> n + 1 } }.also { if (!it) Log.e("💳", "❌ No se pudo guardar el cobro pendiente $requestId en disco") }
    }

    /**
     * Los cobros con tarjeta que quedaron SIN resolver, sin los que el cajero ya declaró sin cobro ni los que ya constan
     * como cobrados (ésos siguen en disco su ventana de 10 min, pero su desenlace ya consta).
     * Son la llave para volver a preguntarle al server cómo terminaron, en vez de cobrar otra vez a ciegas.
     *
     * 🔴 **Viven en DISCO** (`SecureStorage`), no en memoria. La pantalla "Cobro sin confirmar"
     * no basta: el cajero que la ve se va a Transacciones a comprobar si el pago entró, y ese
     * solo cambio de pestaña —o la muerte del proceso— evaporaba toda la ceremonia de la
     * advertencia. Se limpian SÓLO cuando el desenlace consta para la misma identidad.
     */
    val unresolvedRequestIds: List<String> get() = vigentes().filterNot { it.cobrado }.map { it.requestId }

    /**
     * El cobro pendiente de ESTA venta, si lo hay. 🔴 Founder, 25-sep: sólo la MISMA venta espera. Sin orden (cobro rápido)
     * no hay venta que cercar: `null`, y el aviso de la pantalla cubre el resto. Incluye uno que ya consta que SÍ pasó
     * ([yaCobrado]): la misma venta no se vuelve a mandar a la terminal en silencio.
     */
    fun pendienteDeLaVenta(orderId: String?): String? {
        val orden = orderId?.takeIf { it.isNotBlank() } ?: return null
        return vigentes().lastOrNull { it.orderId == orden }?.requestId
    }

    /**
     * Los pendientes de las DEMÁS ventas, el más nuevo primero, para avisar sin frenar. Una entrada cuyo contexto no se
     * pudo leer sale igual, con lo que se sabe: nada se descarta en silencio. Los que ya constan como cobrados salen
     * marcados: toda venta nueva los sigue recibiendo durante su ventana de 10 min (o hasta su «Entendido»).
     */
    fun pendientesDeOtrasVentas(orderId: String?): List<ContextoDeCobro> {
        val orden = orderId?.takeIf { it.isNotBlank() }
        return vigentes().filter { orden == null || it.orderId != orden }
            .map {
                contextoDeEntrada(it)
                    ?: ContextoDeCobro(
                        it.requestId, venueId = null, terminalId = null, orderId = it.orderId, desdeMillis = it.cobradoEn, cobrado = it.cobrado,
                    )
            }
            .reversed()
    }

    /** H2: ¿consta que este cobro SÍ pasó (sigue en la lista, marcado, esperando su «Entendido»)? */
    fun yaCobrado(requestId: String): Boolean = pendientes().any { it.requestId == requestId && it.cobrado }

    /** H6: el turno en que la revisión de fondo consultó cada pendiente por última vez. */
    private val revisadoEn = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val turnoDeRevision = java.util.concurrent.atomic.AtomicLong()

    private fun dudasDe(ventas: Set<String>): List<String> = vigentes()
        .filter { !it.cobrado && PendientesDeTarjeta.ventaDe(it.contexto) in ventas }.map { it.requestId }

    /** hz:83064746:D5: ¿algún cobro con tarjeta de esa [venta] de mostrador sigue sin respuesta? También los de [nadieContesto]. */
    fun hayDudaDe(venta: String): Boolean = dudasDe(setOf(venta)).isNotEmpty() || nadieContestoDe(venta).isNotEmpty()

    /**
     * hz:15ec4b14:D11: los cobros que el SERVIDOR dio por no cobrados sólo porque nadie contestó en su ventana: la terminal sin conexión pudo
     * aprobarlos, y el registro llega cuando la recupera. Se sueltan como siempre (ni frenan la terminal ni salen como duda de otras ventas);
     * sólo su MISMA venta vuelve a preguntar por ellos antes de cobrarse otra vez. Se guarda la entrada entera porque [soltados] tiene tope.
     * ponytail: en memoria. Si la app se reinicia y se retoma el carrito guardado, no pregunta; la terminal lo sigue diciendo y, si pasó, el
     * SERVIDOR les avisa al dueño y a los gerentes («El banco aprobó tarde un cobro»). Guardarlo en disco si algún día pasa.
     */
    private val nadieContesto = LinkedHashMap<String, CobroPendiente>()

    private val _revisionDeTarjetas = MutableStateFlow(0)

    /**
     * Sube cada vez que esta caja sabe algo nuevo de un cobro con tarjeta (pasó, no pasó, nadie contestó, quedó en duda), lo haya preguntado
     * quien lo haya preguntado: el cobro, el carrito o la cancelación en segundo plano. Quien enseña un aviso vuelve a leerlo.
     * 🔴 Nunca desde una lectura ([pendientes], [vigentes]): con el disco lleno se quedaría repintando sin fin.
     */
    val revisionDeTarjetas: StateFlow<Int> = _revisionDeTarjetas.asStateFlow()

    /**
     * El único lugar que anota lo que el SERVIDOR contestó de un cobro. Lo llaman los dos caminos por los que llega su estado: la consulta y
     * la respuesta de «cancelar», también la que se reenvía sola en segundo plano y nadie lee (Codex caja r6 #1).
     *
     * 🔴 DINERO. hz:83064746:D5 (Codex r3 #2): quien pregunte (la cola de paquetes, la cancelación, el cobro) y sepa así que un cobro que
     * ESTE aparato tenía en duda SÍ pasó deja su marca, y con ella la de su venta, aunque el SERVIDOR ya no conteste. También uno que este
     * proceso ya había soltado por un «no se cobró» (Codex r4 #2: un cobro que consta nunca lo esconde un negativo); lo que se reconoció o
     * adoptó no vuelve ([marcarCobrado]). Uno ajeno no está en la lista: no entra.
     */
    private fun anotarLoQueContesto(requestId: String, estado: ChargeStatusProbe) {
        val desenlace = (CardChargeDecision.decide(estado, isFinalAttempt = true) as? ProbeDecision.Resolved)?.outcome
        synchronized(attemptLock) {
            if (desenlace is CardChargeOutcome.Charged &&
                (pendientes().any { it.requestId == requestId && !it.cobrado } || soltado(requestId) != null)
            ) marcarCobrado(requestId)
            if (desenlace is CardChargeOutcome.NotCharged && desenlace.nadieContesto) {
                (pendientes().firstOrNull { it.requestId == requestId } ?: soltado(requestId))?.takeIf { !it.cobrado }?.let { nadieContesto[requestId] = it }
            } else if (desenlace != null && desenlace !is CardChargeOutcome.Undetermined) {
                nadieContesto.remove(requestId) // ya consta: se cobró o no
            }
            if (desenlace != null) _revisionDeTarjetas.update { it + 1 }
        }
    }

    private fun nadieContestoDe(venta: String): List<String> = synchronized(attemptLock) {
        nadieContesto.values.filter { PendientesDeTarjeta.ventaDe(it.contexto) == venta }.map { it.requestId }
    }

    /** Las tarjetas de esa [venta] de las que nadie sabe si pasaron: las que siguen en duda y las de [nadieContesto]. La última, la más nueva. */
    fun porConfirmarDe(venta: String): List<ContextoDeCobro> = synchronized(attemptLock) {
        (dudasDe(setOf(venta)) + nadieContestoDe(venta)).distinct().mapNotNull(::contextoDe).sortedBy { it.desdeMillis ?: 0 }
    }

    /** 🔴 DINERO. hz:83064746:D5: cuándo salió la tarjeta que YA pagó esa [venta] sin que su cobro lo aplicara; null = se puede cobrar. */
    fun ventaCobradaEn(venta: String): Long? = synchronized(attemptLock) {
        soltarVentas()
        (VentasCobradasConTarjeta.leer(secureStorage.ventasCobradasConTarjetaJson).filter { it.requestId !in ventasPorSoltar } + ventasSinGuardar.values)
            .firstOrNull { it.venta == venta }?.en
    }

    /** Lo mismo como sí o no: es lo que consulta quien va a recibir un pago (y lo que contesta «no» en un doble de prueba relajado). */
    fun ventaYaCobrada(venta: String): Boolean = ventaCobradaEn(venta) != null

    /**
     * 🔴 DINERO. hz:83064746:D5: le pregunta al SERVIDOR cómo terminaron los cobros de esas [ventas], ANTES de volver a cobrarlas. Quien salió
     * con «queda pendiente» ya no tiene pantalla que pregunte: sin esto la caja no se enteraba de que la terminal aprobó y ofrecía cobrar
     * otra vez en efectivo (visto en la tableta, 17-dic). Lo que sí pasó marca su venta; lo que no, se suelta; sin respuesta, sigue en duda.
     */
    suspend fun revisarDudasDe(ventas: Set<String>): Unit = kotlinx.coroutines.coroutineScope {
        dudasDe(ventas).forEach { launch { resolveOutcome(it, enSegundoPlano = true) } }
        // Las que nadie contestó sólo se consultan: `resolveOutcome` sin red las volvería a poner como duda en el disco.
        ventas.flatMap(::nadieContestoDe).forEach { launch { consultarEstado(it, venueId = null, enSegundoPlano = true) } }
    }

    /**
     * H6 (Codex, 26-sep): hasta [cuantos] pendientes para la revisión de fondo — los consultados hace más tiempo primero
     * (nunca = primero; empate, el más nuevo, como antes). Tomaba siempre los 3 más nuevos, y el 4º no tenía turno mientras
     * ésos siguieran en duda: su «SÍ pasó» podía no llegar nunca.
     * ponytail: memoria del singleton — un reinicio la olvida (todos vuelven a «nunca») y crece un renglón por cobro
     * consultado; persistirla en la lista sólo si alguna vez importa entre reinicios.
     */
    fun loteDeRevision(pendientes: List<ContextoDeCobro>, cuantos: Int = 3): List<ContextoDeCobro> {
        val lote = pendientes.sortedBy { revisadoEn[it.requestId] ?: 0L }.take(cuantos)
        val turno = turnoDeRevision.incrementAndGet()
        lote.forEach { revisadoEn[it.requestId] = turno }
        return lote
    }

    /**
     * La lista durable, más las marcas que el disco todavía no aceptó (N4), que esta misma lectura reintenta.
     * 🔴 Un texto que no decodifica se lee como vacío, pero se DICE (nunca su contenido).
     */
    private fun pendientes(): List<CobroPendiente> = synchronized(attemptLock) {
        marcasSinGuardar.values.toList().forEach(::guardarMarca)
        val crudo = secureStorage.pendingCardChargesJson
        val enDisco = PendientesDeTarjeta.leer(crudo).also {
            if (it.isEmpty() && crudo != null && crudo != "[]") {
                Log.w("💳", "⚠️ No se pudo leer la lista de cobros pendientes (${crudo.length} caracteres): se trata como vacía")
            }
        }
        if (marcasSinGuardar.isEmpty()) return enDisco
        enDisco.map { marcasSinGuardar[it.requestId] ?: it } + marcasSinGuardar.values.filter { m -> enDisco.none { it.requestId == m.requestId } }
    }

    /**
     * Los que cuentan: sin las dudas que el cajero declaró sin cobro. N3 (Codex r2): un cobro que ya consta como cobrado no lo
     * esconde ningún negativo. Founder (26-sep): un «SÍ pasó» dura 10 min desde el cobro, como las dudas — al vencer se PURGA
     * del disco (nunca pegajoso). Una duda nunca se purga: sigue frenando su venta.
     */
    private fun vigentes(): List<CobroPendiente> = synchronized(attemptLock) {
        val ahora = System.currentTimeMillis()
        pendientes().filter { entrada ->
            when {
                !entrada.cobrado -> !yaDeclaradoSinCobro(entrada.requestId)
                ahora - (contextoDeEntrada(entrada)?.desdeMillis ?: entrada.cobradoEn ?: 0L) <
                    com.avoqado.pos.payment.presentation.PaymentFlowViewModel.VENTANA_AVISO_MS -> true
                else -> { quitar(entrada); false }
            }
        }
    }

    /**
     * Las entradas que este proceso soltó, con su contexto. La llave vieja dejaba el contexto en disco al soltarse; la lista
     * lo borra junto con la entrada, y dos caminos lo siguen necesitando DESPUÉS: el éxito tardío que se re-arma (el cobro
     * sí pasó tras cancelar) y cancelar desde «Error».
     * ponytail: sólo en memoria y tope de 20; un reinicio lo olvida — esos dos caminos viven en el mismo proceso.
     */
    private val soltados = object : LinkedHashMap<String, CobroPendiente>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CobroPendiente>?) = size > PendientesDeTarjeta.TOPE
    }

    private fun soltado(requestId: String): CobroPendiente? =
        synchronized(soltados) { soltados[requestId] } ?: synchronized(attemptLock) { nadieContesto[requestId] }

    /** ¿Este proceso ya lo soltó por un «no se cobró» y nada lo desmintió después? Lo que sí pasó y ya se aplicó o se reconoció no cuenta. */
    private fun constaSinCobro(requestId: String): Boolean = synchronized(attemptLock) {
        soltado(requestId) != null && requestId !in reconocidos && pendientes().none { it.requestId == requestId }
    }

    /** Compatibilidad con callers antiguos: una advertencia no resuelve el dinero. */
    fun forgetUnresolvedCharge() { /* Financial uncertainty cannot be dismissed. */ }

    /**
     * Cobros que el CAJERO ya declaró como no cobrados y el servidor acreditó. Su desenlace CONSTA:
     * ninguna consulta anterior puede volver a ponerlos como pendientes.
     *
     * 🔴 P2 de la auditoría de Codex (19-sep): con el POST original todavía vivo, la secuencia
     * «declarar → llega el desenlace viejo que dice UNKNOWN» re-armaba la llave y la siguiente
     * venta volvía a bloquearse por el cobro que se acababa de liberar. El cajero quedaba en el
     * mismo callejón del que esta función existe para sacarlo.
     *
     * 🔑 NO tapa las señales POSITIVAS: un `Success` tardío sigue mandando (ver
     * [aplicarDesenlaceTardio]). Lo único que se bloquea es volver a declarar INCIERTO algo cuyo
     * desenlace ya consta.
     */
    private val declaradosSinCobro = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /**
     * El SERVIDOR acreditó que [requestId] no se cobró: se RECUERDA y se suelta, bajo el mismo candado. Lo usan la declaración aceptada y
     * la mesa que se entera al reabrir (hz:736a17d8:D6, Codex r3 #1: sin recordarlo, una consulta vieja lo volvía a poner pendiente).
     */
    fun soltarSinCobro(requestId: String) = synchronized(attemptLock) {
        // N3 (Codex r2): un cobro que ya consta como cobrado no lo marca ningún negativo.
        if (!yaCobrado(requestId)) declaradosSinCobro.add(requestId)
        clearMatching(requestId)
    }

    /** ¿Este cobro ya lo declaró el cajero y el servidor lo acreditó? */
    fun yaDeclaradoSinCobro(requestId: String): Boolean = declaradosSinCobro.contains(requestId)

    private fun clearMatching(requestId: String) = soltarLlaveSiEs(requestId)

    /**
     * `requestId` para el que el cajero pidió cancelar. Lo lee el hilo del cobro, que sigue en
     * vuelo, para no concluir nada por su cuenta — ver [CardChargeDecision.mustReconcile].
     *
     * 🔴 `@Volatile` y escrito ANTES de disparar el cancel: el cancel es fire-and-forget en otro
     * hilo, así que si se marcara desde ahí llegaría tarde justo en la carrera que importa.
     * Se guarda el id, no un booleano, porque un cancel viejo no debe contaminar el cobro
     * siguiente — la bandera sólo aplica al cobro que se canceló.
     */
    @Volatile
    private var cancelRequestedFor: String? = null

    /**
     * El desenlace de un cobro llegó TARDE (el cajero ya canceló y se fue de esa pantalla): lo deja
     * pendiente o lo suelta. Decide SÓLO sobre ESE cobro — desde el 25-sep hay varios pendientes a la
     * vez y un rezagado nunca toca la entrada de otro.
     *
     * Existe porque el éxito suelta la entrada al llegar, y si ese éxito era de un cobro que el
     * cajero YA canceló, la venta se quedaba sin nadie que supiera del cargo.
     *
     * @param aunSiFueDeclarado el desenlace PRUEBA dinero de este mismo cobro: manda sobre una
     *   declaración de «no se cobró» ya aceptada.
     * @return `true` si la lista refleja el desenlace; `false` sólo si el disco no aceptó la escritura.
     *   Si hubo una cancelación registrada, su intención durable (que con dinero probado pasa a
     *   SE_COBRO y reintenta) es el respaldo que lo vuelve a entregar.
     */
    fun aplicarDesenlaceTardio(requestId: String, outcome: CardChargeOutcome, aunSiFueDeclarado: Boolean = false): Boolean =
        // Bajo el mismo candado que la declaración: «olvidarla + re-armar» y «recordarla + soltar» son
        // atómicos entre sí. No decide cuál afirmación del servidor gana; sólo quita la carrera propia.
        synchronized(attemptLock) {
            // 🔴 P2 de Codex (20-sep): ésta es la ruta REAL del resultado obsoleto. Un `Undetermined` viejo
            // reponía la entrada que la declaración acababa de soltar, y la venta siguiente volvía a
            // bloquearse por el cobro recién liberado: el callejón sin salida otra vez.
            if (!aunSiFueDeclarado && yaDeclaradoSinCobro(requestId)) {
                Log.i("💳", "🧾 Desenlace tardío IGNORADO: $requestId ya se declaró sin cobro (resultado obsoleto)")
                return true
            }
            if (outcome is CardChargeOutcome.Charged) {
                // 🔴 Pero un ÉXITO tardío manda sobre la declaración: si el cobro sí pasó, la afirmación del
                // cajero no puede silenciarlo. Sin olvidarla, la lista lo escondería — dinero real sin que
                // nadie busque esa venta para dar el recibo. Y vuelve MARCADO (H2): dura su ventana de 10 min o hasta «Entendido».
                if (aunSiFueDeclarado) declaradosSinCobro.remove(requestId)
                marcarCobrado(requestId)
            } else if (CardChargeDecision.quedaPendienteTrasDesenlaceTardio(outcome)) {
                armarLlave(requestId)
            } else {
                soltarLlaveSiEs(requestId)
                true
            }
        }

    /**
     * GET /mobile/venues/{venueId}/terminals/online
     * Returns terminals currently connected via Socket.IO.
     *
     * @param background la consulta corre SOLA (la sonda que precalienta la
     * pantalla de cobro), nadie la pidió. Esa ruta exige `tpv:read` —el permiso
     * de ADMINISTRAR terminales— que un CASHIER no tiene aunque su trabajo sea
     * cobrar: medido el 2026-08-16, el modal global "no tienes permiso" saltaba
     * encima de la pantalla de PROPINA a media venta. Marcada así, el 403 cae en
     * el mismo camino de siempre ([TerminalListResult.Error] → fail-open) sin
     * interrumpir a nadie. En `false` —el usuario eligió "Cobrar con terminal"—
     * el "no" SÍ tiene que verse: es justo lo que pidió.
     * @param sinOpinar la búsqueda que se repite sola: no dice si hay conexión ([com.avoqado.pos.core.data.network.SinOpinar]).
     */
    suspend fun fetchOnlineTerminals(background: Boolean = false, sinOpinar: Boolean = false): TerminalListResult {
        val venueId = secureStorage.venueId ?: return TerminalListResult.Error("No venue selected")
        val token = secureStorage.accessToken ?: return TerminalListResult.Error("Not authenticated")

        return try {
            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/$venueId/terminals/online")
                .header("Authorization", "Bearer $token")
                .apply {
                    if (background) {
                        header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER, "1")
                    }
                    if (sinOpinar) tag(com.avoqado.pos.core.data.network.SinOpinar::class.java, com.avoqado.pos.core.data.network.SinOpinar)
                }
                .get()
                .build()

            // C4 (P7, 22-oct): el cliente CORTO EN LA RED. El de 310 s existe porque alguien tiene que pasar la tarjeta; con
            // él, un servidor que acepta la conexión y no contesta dejaba «Buscando terminales…» minutos. El override de
            // gerente de esta ruta sigue igual que antes (fix 0): ver [listClient].
            val (responseCode, body) = withContext(io) {
                listClient.newCall(request).execute().use { response ->
                    // N6 (Codex r2): llegaron las cabeceras, el servidor SÍ contestó: su estado se conserva aunque el cuerpo se corte.
                    response.code to (try { response.body?.string() } catch (_: java.io.IOException) { null } ?: "")
                }
            }

            if (responseCode in 200..299) {
                val response = json.decodeFromString(OnlineTerminalsResponse.serializer(), body)
                Log.d("💳", "Found ${response.terminals.size} online terminals")
                TerminalListResult.Success(response.terminals)
            } else {
                Log.e("💳", "Failed to fetch terminals: $responseCode - $body")
                TerminalListResult.Error("Error al buscar terminales ($responseCode)")
            }
        } catch (e: Exception) {
            Log.e("💳", "Error fetching terminals: ${e.message}")
            // B7b-5: sin red NO es un error: el flujo lo dice como estado normal y ofrece «Reintentar».
            // hz:15ec4b14:D12: toda IOException de aquí es de antes de la respuesta (el cuerpo cortado se atrapa arriba): también el corte
            // sin contestar («unexpected end of stream»), que [ServerErrorText.isOffline] no reconoce. Una respuesta mal formada no es la red.
            TerminalListResult.Error("Error de conexión", sinRed = e is java.io.IOException && e !is java.net.ProtocolException)
        }
    }

    /**
     * POST /mobile/venues/{venueId}/terminal-payment
     * Sends payment to a specific terminal. Server long-polls until terminal succeeds, is cancelled, or times out.
     */
    /**
     * D4 (5-nov): se corre UNA vez, con el `requestId`, antes de que el próximo cobro salga: lo que depende de este cobro lo anota en
     * disco para poder preguntar después por él (`PendingGrantQueue`). false = no se pudo guardar y el cobro no se envía. Quien lo pone
     * llama a [sendPaymentToTerminal] sin suspender de por medio.
     */
    @Volatile
    var antesDelProximoEnvio: ((String) -> Boolean)? = null

    /**
     * 🔴 hz:83064746:D5: la venta de mostrador que cobra el próximo envío (la llave del carrito; se usa una vez, igual que
     * [antesDelProximoEnvio]). Viaja en su contexto: si la tarjeta pasa, aunque sea tarde, esa venta ya no se cobra otra vez.
     */
    @Volatile
    var ventaDelProximoEnvio: String? = null

    suspend fun sendPaymentToTerminal(
        terminalId: String,
        amountCents: Int,
        tipCents: Int = 0,
        rating: Int? = null,
        orderId: String? = null,
        processedByStaffId: String? = null,
        /**
         * Cliente CONGELADO de la venta (nunca el vivo del carrito). En el cobro rápido
         * —importe suelto, sin productos— no nace orden, así que éste es el único
         * camino por el que el cliente puede llegar a la venta `FAST-*`.
         */
        customerId: String? = null,
        /** R100: el cobro sale de la bandeja «Pedidos en línea» (lo que debía la orden y si es folio). null = cualquier otro cobro. */
        deLaBandeja: com.avoqado.pos.onlineorders.data.CobroDeLaBandeja? = null,
        /**
         * 🔴 D53 (hz:e9ce0be7): lo que debía la orden de vales cuando ESTE cobro la armó, según el SERVIDOR. Si un abono entró en medio,
         * el SERVIDOR contesta 412 `ORDER_BALANCE_CHANGED` sin tocar la terminal. null = cualquier otro cobro (el cuerpo sale igual).
         */
        expectedBalanceBeforeCents: Int? = null,
        /**
         * 🔴 hz:bdd815fd:D5: lo que faltaba de la cuenta según la pantalla que abrió este cobro («Pedidos → Cobrar»,
         * `preBillBalance.remainingBalanceCents`). El SERVIDOR lo compara con lo que falta calculado con la MISMA cuenta; si un abono
         * entró en medio, contesta 412 `ORDER_BALANCE_CHANGED` sin tocar la terminal. null = cualquier otro cobro (el cuerpo sale igual).
         */
        expectedRemainingCents: Int? = null,
        requestIdPreparado: String? = null,
        /** hz:736a17d8:D1: true = la calificación es cosa de esta caja y la terminal no la pide. null = decide la terminal, como siempre. */
        posHandlesReview: Boolean? = null,
        /** hz:f0195707:D2: quien recomendó a esa clienta, sólo en un cobro sin orden (con orden viaja en ella). La terminal no lo conoce. */
        referralCode: String? = null,
    ): TerminalPaymentResult {
        val antesDeEnviar = antesDelProximoEnvio
        antesDelProximoEnvio = null
        val ventaLocal = ventaDelProximoEnvio
        ventaDelProximoEnvio = null
        // 🔴 Founder, 25-sep: sólo espera la MISMA venta. El pendiente de OTRA venta ya no frena este cobro
        // (la pantalla lo avisa); al de esta venta, sí: consultar y declarar, como siempre.
        pendienteDeLaVenta(orderId)?.let { return TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, it, inherited = true) }
        val venueId = secureStorage.venueId ?: return TerminalPaymentResult.Error("No venue selected")
        val token = secureStorage.accessToken ?: return TerminalPaymentResult.Error("Not authenticated")

        val requestId = requestIdPreparado ?: UUID.randomUUID().toString()
        // Desde este instante la tarjeta PUEDE cobrarse. Hasta que el desenlace conste,
        // este id es lo único que permite preguntar "¿cómo quedó?" en vez de cobrar de nuevo.
        val context = JSONObject().put("requestId", requestId).put("venueId", venueId)
            .put("terminalId", terminalId).put("orderId", orderId)
            .put("amountCents", amountCents).put("tipCents", tipCents)
            .put("creadoEn", System.currentTimeMillis())
            .apply {
                ventaLocal?.let { put("ventaLocal", it) }
                deLaBandeja?.let {
                    put(BANDEJA_SALDO, it.saldoAntesCents).put(BANDEJA_FOLIO, it.esFolio)
                    if (it.fueraDeLaBandeja) put(BANDEJA_FUERA, true)
                }
            }
        synchronized(attemptLock) {
            // Otra vez BAJO EL CANDADO, junto con la escritura: dos «Cobrar» de la misma venta a la vez no
            // salen los dos. La llave única lo impedía con su «ya hay llave»; la lista acepta varias.
            pendienteDeLaVenta(orderId)?.let { return TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, it, inherited = true) }
            if (antesDeEnviar?.invoke(requestId) == false || !secureStorage.persistPendingCardCharge(requestId, orderId, context.toString())) {
                return TerminalPaymentResult.Error("No se pudo guardar el intento. No se envió el cobro.")
            }
            activePosts.add(requestId)
            currentRequestId = requestId
            currentVenueId = venueId
            currentTerminalId = terminalId
            intentoVivo = IntentoDeCobroEnVuelo(requestId, terminalId, venueId)
        }
        // Cobro nuevo, carrera nueva: el cancel del anterior no gobierna a éste.
        cancelRequestedFor = null
        // El watchdog corre en OTRO hilo: un `var` local capturado no garantiza visibilidad.
        val ceilingExceeded = java.util.concurrent.atomic.AtomicBoolean(false)

        Log.d("💳", "Sending payment to terminal: $terminalId, amount: $amountCents, tip: $tipCents, requestId: $requestId")

        return try {
            val requestBody = json.encodeToString(
                TerminalPaymentRequest.serializer(),
                TerminalPaymentRequest(
                    terminalId = terminalId,
                    amountCents = amountCents,
                    tipCents = tipCents,
                    rating = rating,
                    skipReview = true, // Android already collected tip/rating
                    posHandlesReview = posHandlesReview,
                    orderId = orderId,
                    processedByStaffId = processedByStaffId,
                    requestId = requestId,
                    // Un id en blanco NO es un cliente: se descarta aquí para que el cuerpo
                    // quede idéntico al de una venta anónima.
                    customerId = customerId?.trim()?.takeIf { it.isNotEmpty() },
                    referralCode = referralCode?.takeIf { it.isNotBlank() },
                    expectedBalanceBeforeCents = expectedBalanceBeforeCents,
                    expectedRemainingCents = expectedRemainingCents,
                ),
            ).toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/$venueId/terminal-payment")
                .header("Authorization", "Bearer $token")
                .post(requestBody)
                .build()

            // Tope de reloj de pared sobre la espera. Sin esto, un aviso que NUNCA llega
            // (terminal apagada, sin batería, cancelada desde su propia pantalla) deja al
            // cajero en "Procesando pago…" para siempre, sin salida y con fila enfrente.
            suspend fun enviar(): Pair<Int, String> = withContext(io) {
                val call = client.newCall(request)
                val watchdog = launch {
                    delay(CardChargeDecision.WAIT_CEILING_MS)
                    ceilingExceeded.set(true)
                    Log.w("💳", "⏱️ Plazo máximo de espera vencido — se corta la espera y se consulta el estado")
                    call.cancel() // cierra el socket → execute() sale de inmediato
                }
                try {
                    val response = call.execute()
                    response.code to (response.body?.string() ?: "")
                } finally {
                    watchdog.cancel()
                }
            }

            var (responseCode, body) = enviar()
            // 🔴 El servidor pidió reintentar la ADMISIÓN (503): no pudo decidir ahora y NO creó
            // la solicitud. Se reintenta con el MISMO `requestId` —la unicidad del id es el candado
            // del servidor, así que una copia nunca crea un segundo cobro— y la llave durable se
            // conserva. Estrenar identidad aquí sería pedir un cobro nuevo sobre el mismo carrito.
            var reintentosDeAdmision = 0
            while (
                responseCode == 503 &&
                codigoDeRechazo(body) == CancelacionDeCobro.ADMISSION_RETRY &&
                reintentosDeAdmision < MAX_REINTENTOS_DE_ADMISION &&
                cancelRequestedFor != requestId
            ) {
                reintentosDeAdmision++
                Log.w("💳", "⏳ Admisión ocupada (503): reintento $reintentosDeAdmision con el MISMO requestId $requestId")
                delay(ESPERA_DE_ADMISION_MS * reintentosDeAdmision)
                val reintento = enviar()
                responseCode = reintento.first
                body = reintento.second
            }

            clearCurrent(requestId)

            // 🔴 P1 de Codex (21-sep), el hermano del de iOS: el ganador cacheado se consultaba AQUÍ,
            // ANTES de leer la respuesta. Mientras este POST viajaba, una consulta concurrente pudo ver
            // la fila ya declarada y guardar un `Error` en `recoveredPosts` — y entonces un POST que
            // vuelve con `success` + `paymentId` se descartaba antes de decodificarlo. El dinero se
            // perdía ANTES de llegar a `staleOutcome`, así que aquel arreglo no alcanzaba.
            //
            // La regla es la misma en las dos apps: el ganador manda sobre la DUDA, nunca sobre un
            // cobro ACREDITADO. Por eso se consulta en cada rama que no sea ese éxito.
            when (responseCode) {
                in 200..299 -> {
                    val response = json.decodeFromString(TerminalPaymentResponse.serializer(), body)
                    if (response.status != "success" || response.paymentId.isNullOrBlank() || (response.requestId != null && response.requestId != requestId)) {
                        recoveredPost(requestId)?.let { return it }
                        return resolveOutcome(requestId, fromPost = true)
                    }
                    // N1 (Codex r2): se MARCA, no se borra. La quita la adopción del flujo que lo mandó (`applyCardCharged`) o
                    // «Entendido»; borrarla antes de devolver el resultado perdía el aviso si el flujo ya no estaba o el proceso moría.
                    marcarCobrado(requestId)
                    Log.d("💳", "✅ Terminal payment success: ${response.status}")
                    TerminalPaymentResult.Success(
                        transactionId = response.transactionId,
                        cardLastFour = response.cardDetails?.lastFour,
                        cardBrand = response.cardDetails?.brand,
                        paymentId = response.paymentId ?: response.transactionId,
                        receiptAccessKey = response.receipt?.receiptAccessKey,
                        // El backend ya manda la URL del recibo ARMADA y apuntando al
                        // dashboard (la página con calificación + autofactura). Antes se
                        // descartaba aquí y más adelante se reconstruía desde la base del
                        // API → todo ticket salía con el QR viejo, sin facturación.
                        receiptUrl = response.receipt?.receiptUrl,
                        requestId = requestId,
                    ).let { result ->
                        synchronized(attemptLock) {
                            // 🔴 P2 de Codex (21-sep), espejo de iOS: si el ganador cacheado YA es este
                            // MISMO cobro, se devuelve ÉL —con su `alreadyRecovered`—, no el recién
                            // decodificado. Si no, el consumidor vuelve a armar una llave ya resuelta.
                            val ganador = recoveredPosts[requestId]
                            if (ganador is TerminalPaymentResult.Success && ganador.paymentId == result.paymentId) {
                                return@let ganador.copy(alreadyRecovered = true)
                            }
                            // Un ganador CONTRARIO queda sustituido: nadie puede taparlo después.
                            if (requestId in recoveryFlights || recoveredPosts.containsKey(requestId)) {
                                recoveredPosts[requestId] = result
                            }
                            result
                        }
                    }
                }
                else -> {
                    recoveredPost(requestId)?.let { return it }
                    // 🔴 Un fallo de TRANSPORTE (5xx, 408) no es un fallo de COBRO: la terminal
                    // pudo haber cobrado y sólo se perdió el aviso. Fue exactamente el 503 de
                    // ngrok reiniciando el backend lo que produjo el doble cobro del 2026-08-10.
                    // Los 4xx sí son respuestas de negocio y se propagan tal cual.
                    val rejectionDto = try {
                        json.decodeFromString(TerminalPaymentRejectionDto.serializer(), body)
                    } catch (_: Exception) { null }
                    val errorMsg = rejectionDto?.errorMessage ?: rejectionDto?.message
                    val rejection = rejectionDto?.let {
                        CreationRejection(
                            code = it.code,
                            blockingRequestId = it.blockingRequest?.requestId,
                            amountCents = it.blockingRequest?.amountCents,
                            ageSeconds = it.blockingRequest?.ageSeconds,
                            senderDevice = it.blockingRequest?.senderDevice,
                            // C1: opcional; un servidor viejo no lo manda y se ve como hoy.
                            scope = it.details?.scope,
                        )
                    }
                    // 🔴 La UNA excepción del 409: el server se negó a CREAR este intento porque
                    // OTRA solicitud ocupa la terminal. Nada viajó a la terminal, así que no hay
                    // nada que preguntar ni llave que conservar — ver CardChargeDecision.
                    val busyByAnother = rejection?.takeIf {
                        responseCode == 409 && CardChargeDecision.refusedForAnotherRequest(it, requestId)
                    }
                    if (busyByAnother != null) {
                        Log.w("💳", "🔒 Terminal ocupada por OTRA solicitud (${busyByAnother.blockingRequestId}): este intento nunca se creó — se libera la llave")
                        clearMatching(requestId)
                        return TerminalPaymentResult.Error(
                            CardChargeDecision.busyMessage(busyByAnother, errorMsg),
                            requestId = requestId,
                            noSeCreo = true,
                            // C1 (22-oct): QUIÉN ocupa, para que la pantalla ofrezca «Revisar ese cobro». Es OTRA solicitud
                            // —quizá de otro aparato—: se puede consultar, nunca se hace propia (ver `resolveOutcome(ajeno)`).
                            bloqueador = busyByAnother.blockingRequestId?.let { BloqueadorDeCobro(it, busyByAnother.scope) },
                        )
                    }
                    // 🔴 hz:bdd815fd:D4: «la cuenta cambió mientras se cobraba» (D53). La admisión lo rechazó nombrando a ESTA solicitud,
                    // así que consta que no se creó (misma garantía que abajo); viaja marcado para que la caja vuelva al
                    // carrito con lo que de verdad falta (lo relee el flujo). Sin la correlación se queda como antes (el texto, sin «no se creó»).
                    if (responseCode == 412 && rejectionDto?.code == CardChargeDecision.CODIGO_CUENTA_CAMBIO &&
                        rejectionDto.details?.requestId?.trim() == requestId
                    ) {
                        Log.w("💳", "🔁 La cuenta cambió para $requestId: este cobro NO se envió")
                        clearMatching(requestId)
                        return TerminalPaymentResult.Error(
                            errorMsg?.takeIf { it.isNotBlank() } ?: CardChargeDecision.CUENTA_CAMBIO_RESPALDO,
                            requestId = requestId,
                            noSeCreo = true,
                            cuentaCambio = true,
                            remainingCents = rejectionDto.details?.remainingCents?.takeIf { it >= 0 },
                        )
                    }
                    // 🔴 Misma familia que el 409 de arriba y la MISMA garantía: la CORRELACIÓN.
                    // El servidor rechazó la admisión nombrando a ESTA solicitud (deja lápida por
                    // `requestId`), así que consta que no se creó el cobro: se suelta la llave y se
                    // dice, con todas sus letras, que este cobro no se envió.
                    val rechazoQueNoSeCreo = rejectionDto
                        ?.takeIf { responseCode in 400..499 }
                        ?.let { CancelacionDeCobro.rechazoQueProbaNoSeCreo(it.code, it.details?.requestId, requestId, it.details?.juntada == true) }
                    if (rechazoQueNoSeCreo != null) {
                        Log.w("💳", "🚫 Admisión rechazada (${rejectionDto?.code}) para $requestId: este cobro NO se envió")
                        clearMatching(requestId)
                        return TerminalPaymentResult.Error(
                            rechazoQueNoSeCreo, requestId = requestId, noSeCreo = true,
                            cuentaNoCobrable = when (rejectionDto?.code) {
                                "ORDER_ALREADY_PAID", "ORDER_CANCELLED_NO_NEW_CHARGE", "ORDER_NOT_FOUND" -> true
                                else -> false
                            },
                            cuentaInexistente = rejectionDto?.code == "ORDER_NOT_FOUND",
                            cuentaCancelada = rejectionDto?.code == "ORDER_CANCELLED_NO_NEW_CHARGE",
                        )
                    }
                    if (CardChargeDecision.mustReconcile(
                            ChargeWaitEnding.Http(responseCode),
                            cancelRequested = cancelRequestedFor == requestId,
                        )
                    ) {
                        Log.e("💳", "⏳ Desenlace no consta ($responseCode): se consulta el estado durable")
                        // H8: el motivo de la terminal que NO inició el cobro sólo viaja aquí (el GET no lo trae). Es sólo
                        // texto: el desenlace lo sigue decidiendo el estado durable.
                        val mensajeDeLaTerminal = rejectionDto
                            ?.takeIf { it.outcomeEvidence == CardChargeDecision.EVIDENCIA_SIN_AUTORIZACION }
                            ?.errorMessage
                        resolveOutcome(requestId, fromPost = true, mensajeDeLaTerminal = mensajeDeLaTerminal)
                    } else {
                        Log.e("💳", "❌ Terminal payment failed: $responseCode - $body")
                        clearMatching(requestId)
                        TerminalPaymentResult.Error(errorMsg ?: "Error al procesar pago ($responseCode)", requestId = requestId)
                    }
                }
            }
        } catch (e: Exception) {
            clearCurrent(requestId)
            recoveredPost(requestId)?.let { return it }
            // hz:45c542ef:D4: quien cobra entró sin internet y el SERVIDOR todavía no le abre su sesión: esta petición nunca llevó una llave
            // que él conozca, así que no pudo crear el cobro. No hay duda que resolver.
            if (e is com.avoqado.pos.core.data.network.SesionSinRenovar && token.startsWith(SecureStorage.SIN_ABRIR)) {
                Log.w("💳", "La sesión de quien cobra todavía no se abre: el cobro NO se envió")
                clearMatching(requestId)
                return TerminalPaymentResult.Error(SIN_SESION_TODAVIA, requestId = requestId, noSeCreo = true)
            }
            // Corte de red / timeout del cliente / plazo vencido = desenlace DESCONOCIDO.
            // Se le pregunta al server qué pasó de verdad antes de rendirse — es lo que evita
            // el falso "falló" (y el doble cobro que provocaría un reintento a ciegas).
            val ending = if (ceilingExceeded.get()) ChargeWaitEnding.CeilingExceeded else ChargeWaitEnding.NetworkError
            Log.e("💳", "⚠️ Espera terminada sin resultado ($ending): se consulta el estado durable: ${e.message}")
            if (CardChargeDecision.mustReconcile(ending, cancelRequested = cancelRequestedFor == requestId)) {
                resolveOutcome(requestId, fromPost = true)
            } else {
                clearMatching(requestId)
                TerminalPaymentResult.Error(e.message ?: "Error al procesar pago", requestId = requestId)
            }
        } finally {
            clearCurrent(requestId)
            terminarIntento(requestId)
            synchronized(attemptLock) {
                activePosts.remove(requestId)
                if (requestId !in recoveryFlights) recoveredPosts.remove(requestId)
            }
        }
    }

    // MARK: - Status Recovery

    /**
     * GET /mobile/venues/{venueId}/terminal-payment/{requestId}
     * Estado durable de una solicitud de cobro — es lo que permite recuperar el desenlace REAL
     * después de una espera larga que murió, un plazo vencido o un corte de red.
     *
     * 🔴 Distingue `NotFound` (404: nunca se persistió → nadie pasó una tarjeta) de `Unreachable`
     * (no se pudo preguntar). Colapsarlos en un solo "null" era lo que hacía que un server
     * inalcanzable pareciera un "no se cobró" y habilitara un reintento a ciegas.
     */
    suspend fun getPaymentStatus(requestId: String): ChargeStatusProbe = consultarEstado(requestId, venueId = null).probe

    /**
     * La misma consulta, diciendo además si HUBO respuesta del servidor.
     *
     * 🔴 «No se pudo preguntar» tiene dos causas distintas y la pantalla no las puede confundir: un
     * 5xx o un 403 son una respuesta (el servidor está ahí), y sólo la ausencia de respuesta es
     * falta de red — que es lo único que autoriza a decirle al cajero «sin conexión en esta tablet».
     *
     * @param venueId el venue del COBRO. La cancelación durable sobrevive a un cambio de sucursal,
     *   así que no puede preguntar por el venue activo.
     * @param enSegundoPlano la consulta corre sola (el coordinador): un 403 no puede sacar el modal
     *   de permisos encima de la pantalla en la que esté el cajero.
     */
    suspend fun consultarEstado(
        requestId: String,
        venueId: String?,
        enSegundoPlano: Boolean = false,
    ): ConsultaDeEstado {
        val storedVenue = contextoDe(requestId)?.venueId
        val venue = venueId ?: storedVenue ?: secureStorage.venueId
            ?: return ConsultaDeEstado(ChargeStatusProbe.Unreachable, sinRespuesta = true)
        val token = secureStorage.accessToken
            ?: return ConsultaDeEstado(ChargeStatusProbe.Unreachable, sinRespuesta = true)

        val consulta = try {
            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/$venue/terminal-payment/$requestId")
                .header("Authorization", "Bearer $token")
                .apply {
                    if (enSegundoPlano) header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER, "1")
                }
                .conSello(selloDeLaPasadaEnCurso())   // hz:7f6c365e:D1: dentro de una cancelación, el de quien canceló; fuera, como siempre
                .get()
                .build()

            val (responseCode, body) = withContext(io) {
                val response = statusClient.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            val probe = when {
                responseCode in 200..299 -> {
                    val dto = json.decodeFromString(TerminalPaymentStatusDto.serializer(), body)
                    Log.d("💳", "Payment status $requestId → ${dto.status} (inProgress=${dto.inProgress}, outcome=${dto.outcome})")
                    dto.aProbe()
                }
                responseCode == 404 -> {
                    Log.d("💳", "Payment status $requestId → 404 NOT_FOUND (no acredita ausencia de cargo)")
                    ChargeStatusProbe.NotFound
                }
                else -> {
                    // 5xx / 401 / lo que sea: NO se sabe nada. Nunca asumir que no se cobró.
                    Log.d("💳", "Payment status $requestId → $responseCode (no se pudo determinar)")
                    ChargeStatusProbe.Unreachable
                }
            }
            ConsultaDeEstado(probe, sinRespuesta = false)
        } catch (e: Exception) {
            Log.e("💳", "Error fetching payment status: ${e.message}")
            ConsultaDeEstado(ChargeStatusProbe.Unreachable, sinRespuesta = true)
        }
        anotarLoQueContesto(requestId, consulta.probe)
        return consulta
    }

    /**
     * Averigua cómo terminó de verdad un cobro cuyo desenlace no consta, consultando el estado
     * durable hasta 3 veces. La decisión (cobró / no cobró / no se sabe) es de
     * [CardChargeDecision] — aquí sólo se hace la red y se traduce al resultado del flujo.
     *
     * Público a propósito: `retry()` lo usa para re-consultar ANTES de ofrecer cobrar otra vez.
     *
     * @param enSegundoPlano D2 (mesas40): la consulta automática de «Cobro sin confirmar», que corre sola cada 5 s. Sus
     *   GET van marcados: un 403 no saca el aviso global de permisos encima de la pantalla del cajero.
     * @param ajeno C1 (22-oct): el cobro que OCUPA la terminal según un 409 («Revisar ese cobro»). Es de otra solicitud,
     *   casi siempre de otro aparato: se consulta y se muestra, pero su desenlace NO entra a la lista durable de este
     *   aparato (ni se arma su llave ni se marca «SÍ pasó»). Su aparato lo cuida y el servidor lo concilia; guardarlo aquí
     *   pondría en el aviso de cada venta de ESTE POS un cobro que nunca fue suyo.
     */
    suspend fun resolveOutcome(requestId: String, enSegundoPlano: Boolean = false, ajeno: Boolean = false): TerminalPaymentResult =
        resolveOutcome(requestId, fromPost = false, enSegundoPlano = enSegundoPlano, ajeno = ajeno)

    private suspend fun resolveOutcome(
        requestId: String,
        fromPost: Boolean,
        mensajeDeLaTerminal: String? = null,
        enSegundoPlano: Boolean = false,
        ajeno: Boolean = false,
    ): TerminalPaymentResult {
        val (flight, owner) = synchronized(attemptLock) {
            val selected = recoveryFlights[requestId]?.let { it to false } ?: RecoveryFlight().let {
                recoveryFlights[requestId] = it
                it to true
            }
            if (!fromPost) selected.first.hasRecoveryConsumer = true
            selected
        }
        fun forConsumer(consultado: TerminalPaymentResult): TerminalPaymentResult {
            // R3-1 (Codex r3): un cobro que YA consta como cobrado —otro canal lo marcó, en disco o en memoria (N4)— no lo niega
            // la respuesta de esta consulta, aunque haya salido antes que la marca: gana el positivo vigente, para quien abrió la
            // consulta y para quien se unió a ella («Revisar»). También sobre un «no se sabe».
            val result = if (consultado !is TerminalPaymentResult.Success && yaCobrado(requestId)) {
                TerminalPaymentResult.Success(requestId = requestId)
            } else {
                consultado
            }
            return if (fromPost && flight.hasRecoveryConsumer && result is TerminalPaymentResult.Success) result.copy(alreadyRecovered = true) else result
        }
        if (!owner) return forConsumer(flight.result.await())
        try {
            // C1: la consulta en vuelo es UNA por `requestId` y la decide quien la abrió. Un cobro ajeno sólo lo abre
            // «Revisar ese cobro»; la revisión de fondo sólo consulta cobros que ya están en la lista de este aparato.
            val result = resolveOutcomeOnce(requestId, mensajeDeLaTerminal, enSegundoPlano, ajeno)
            synchronized(attemptLock) {
                if (requestId in activePosts && result !is TerminalPaymentResult.Undetermined) recoveredPosts[requestId] = result
            }
            flight.result.complete(result)
            return forConsumer(result)
        } catch (error: Throwable) {
            flight.result.completeExceptionally(error)
            throw error
        } finally {
            synchronized(attemptLock) {
                if (recoveryFlights[requestId] === flight) recoveryFlights.remove(requestId)
                if (requestId !in activePosts) recoveredPosts.remove(requestId)
            }
        }
    }

    private suspend fun resolveOutcomeOnce(
        requestId: String,
        mensajeDeLaTerminal: String?,
        enSegundoPlano: Boolean,
        ajeno: Boolean = false,
    ): TerminalPaymentResult {
        // Tope de reloj de pared también AQUÍ: `statusClient` acota cada llamada, pero un
        // "Consultando…" que nunca termina es el mismo pecado que el "Procesando pago…" eterno.
        // O1 (fix round 1 de C1): ¿ALGUNA consulta recibió respuesta? Si ninguna, la duda es por falta de red.
        var huboRespuesta = false
        var terminalLibreVentaEnDuda = false
        val resolved = kotlinx.coroutines.withTimeoutOrNull(RECONCILE_CEILING_MS) {
            val attempts = 3
            repeat(attempts) { attempt ->
                // Respiro entre consultas (500ms → 2s): darle un momento a la terminal para asentarse.
                if (attempt > 0) delay(if (attempt == 1) 500L else 2000L)

                val consulta = consultarEstado(requestId, venueId = null, enSegundoPlano)
                if (!consulta.sinRespuesta) huboRespuesta = true
                val probe = consulta.probe
                terminalLibreVentaEnDuda = CardChargeDecision.terminalLibreVentaEnDuda(probe)
                when (val decision = CardChargeDecision.decide(probe, isFinalAttempt = attempt == attempts - 1, mensajeDeLaTerminal)) {
                    is ProbeDecision.Resolved -> return@withTimeoutOrNull decision.outcome
                    ProbeDecision.KeepPolling -> Unit // seguir preguntando
                }
            }
            // Se agotaron las consultas y seguía en curso: indeterminado, NUNCA "falló".
            CardChargeDecision.exhausted()
        }
        return synchronized(attemptLock) {
            // 🔴 Misma regla que en el POST (Codex, 21-sep): el ganador cacheado manda sobre la duda,
            // NUNCA sobre un cobro acreditado. Si esta consulta acaba de confirmar que el dinero salió,
            // una declaración de «no se cobró» guardada antes no puede taparlo.
            val desenlace = resolved ?: CardChargeDecision.exhausted()
            val resultado = if (desenlace is CardChargeOutcome.Charged) desenlace.toResult(requestId, ajeno)
            else recoveredPosts[requestId] ?: desenlace.toResult(requestId, ajeno)
            // O1: sólo dice POR QUÉ sigue la duda; el desenlace no cambia.
            if (resultado is TerminalPaymentResult.Undetermined) resultado.copy(
                sinRed = !huboRespuesta,
                terminalLibreVentaEnDuda = terminalLibreVentaEnDuda,
            ) else resultado
        }
    }

    /**
     * El desenlace, traducido al resultado que consume el flujo de pago.
     *
     * @param ajeno C1: el cobro que ocupa la terminal, de otra solicitud. No se arma su llave ni se marca «SÍ pasó»: la
     *   lista durable es de los cobros que mandó ESTE aparato. Un «no se cobró» sí suelta lo que hubiera (nada, si es ajeno).
     */
    private fun CardChargeOutcome.toResult(requestId: String, ajeno: Boolean = false): TerminalPaymentResult = when (this) {
        is CardChargeOutcome.Charged -> {
            // Consta que se cobró (H2): la entrada se MARCA, no se borra. Sale con el «Entendido» de ESE cobro o cuando el
            // flujo que lo mandó lo aplica como su pago; una consulta de fondo no revive lo que alguien ya reconoció.
            if (ajeno) {
                Log.d("💳", "🔎 El cobro que ocupaba la terminal ($requestId) SÍ pasó: es ajeno, no entra a la lista de este aparato")
            } else {
                marcarCobrado(requestId)
            }
            Log.d("💳", "✅ Cobro confirmado por estado durable (paymentId=$paymentId)")
            TerminalPaymentResult.Success(paymentId = paymentId, receiptAccessKey = receiptAccessKey, requestId = requestId).also {
                if (requestId in activePosts) recoveredPosts[requestId] = it
            }
        }
        is CardChargeOutcome.NotCharged -> {
            // Consta que NO se cobró: reintentar es seguro.
            clearMatching(requestId)
            Log.d("💳", "🚫 Consta que no se cobró: $message")
            TerminalPaymentResult.Error(
                message, requestId = requestId, sinCobroNiRechazo = sinCobroNiRechazo,
                cuentaCambio = cuentaCambio, cuentaNoCobrable = cuentaNoCobrable, cuentaInexistente = cuentaInexistente,
                cuentaCancelada = cuentaCancelada, nadieContesto = nadieContesto,
            ).also {
                if (requestId in activePosts) recoveredPosts[requestId] = it
            }
        }
        is CardChargeOutcome.Undetermined -> if (!ajeno && constaSinCobro(requestId)) {
            // hz:15ec4b14:D11: mientras esta consulta esperaba, otra respuesta (la cancelación, el cobro) ya dijo cómo terminó: vale ésa.
            // Ni vuelve a la lista ni se le dice a la cajera que no se sabe.
            Log.i("💳", "🧾 Desenlace indeterminado IGNORADO: de $requestId ya consta cómo terminó")
            val sinContestar = requestId in nadieContesto
            CardChargeOutcome.NotCharged(
                if (sinContestar) CardChargeDecision.NADIE_CONTESTO_MENSAJE else CardChargeDecision.CANCEL_ALREADY_RESOLVED_MESSAGE,
                sinCobroNiRechazo = true, nadieContesto = sinContestar,
            ).toResult(requestId)
        } else {
            // Sigue sin saberse: se conserva el requestId para poder volver a preguntar.
            if (ajeno) {
                // C1 (Review Focus #5): la duda de OTRO aparato se muestra, pero no se guarda: no frena ninguna venta de
                // éste ni sale en su aviso. «Volver a consultar» la vuelve a preguntar por la misma revisión.
                Log.i("💳", "🔎 El cobro que ocupa la terminal ($requestId) sigue en duda: es ajeno, no entra a la lista de este aparato")
            } else if (yaDeclaradoSinCobro(requestId)) {
                // Su desenlace ya consta por la declaración del cajero: no se re-arma (P2 Codex).
                Log.i("💳", "🧾 Desenlace indeterminado IGNORADO: $requestId ya se declaró sin cobro")
            } else {
                // Cada cobro conserva su entrada (25-sep): ya no hay otro cobro que le gane «la ranura».
                armarLlave(requestId)
            }
            Log.w("💳", "❓ Desenlace indeterminado — el cajero debe revisar la terminal")
            TerminalPaymentResult.Undetermined(message, requestId)
        }
    }

    /**
     * POST /mobile/venues/{venueId}/terminal-payment/cancel — y se LEE la respuesta.
     *
     * 🔴 Antes esto era un `Thread` que disparaba el POST con el cliente de 310 s y tiraba lo que
     * contestara el servidor. Nadie podía saber si la cancelación quedó registrada, y el cajero se
     * iba de la pantalla creyendo que sí. Ahora va por el cliente CORTO (10 s, `FAIL_FAST`: una
     * llamada de este plazo no se queda esperando a que alguien teclee un PIN) y su respuesta
     * gobierna el paso siguiente de la cancelación durable.
     *
     * `cancelRequestedFor` se escribe ANTES de suspender: el cobro sigue en vuelo y, en cuanto el
     * servidor procese este cancel, le contestará 409/504 — leer eso como «no se cobró» es
     * exactamente el doble cobro medido con tarjeta real el 2026-08-10.
     */
    suspend fun pedirCancelacion(
        requestId: String,
        terminalId: String,
        venueId: String,
        reason: String? = null,
    ): RespuestaDeCancelacion {
        cancelRequestedFor = requestId
        val token = secureStorage.accessToken ?: return RespuestaDeCancelacion(http = null)

        return try {
            val cancelBody = json.encodeToString(
                CancelPaymentRequest.serializer(),
                CancelPaymentRequest(terminalId = terminalId, requestId = requestId, reason = reason),
            ).toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/$venueId/terminal-payment/cancel")
                .header("Authorization", "Bearer $token")
                .header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1")
                .conSello(selloDeLaPasadaEnCurso())
                .post(cancelBody)
                .build()

            val (code, body) = withContext(io) {
                statusClient.newCall(request).execute().use { it.code to (it.body?.string() ?: "") }
            }
            val dto = runCatching { json.decodeFromString(CancelPaymentResponseDto.serializer(), body) }.getOrNull()
            Log.d("💳", "Cancel payment response: $code (intent=${dto?.cancelIntent}, emitido=${dto?.cancelEmitted})")
            // D11: ANTES de que la cancelación suelte la llave: quien canceló vuelve al carrito, y esa venta también se puede volver a cobrar.
            val estado = dto?.payment?.aProbe()
            if (estado != null) anotarLoQueContesto(requestId, estado)
            RespuestaDeCancelacion(
                http = code,
                success = dto?.success,
                cancelIntent = dto?.cancelIntent,
                cancelEmitted = dto?.cancelEmitted,
                // El servidor nuevo devuelve el estado ya releído: una consulta menos.
                estado = estado,
                mensaje = dto?.message,
            )
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e("💳", "Cancel payment error: ${e.message}")
            RespuestaDeCancelacion(http = null)
        }
    }

    /**
     * La declaración del cajero: «ya revisé la terminal y ese cobro no pasó». El servidor libera
     * la VENTA y la RANURA de la terminal de una sola vez — es la salida que faltaba el 18-sep,
     * cuando Testarudo estuvo 26 minutos sin poder cobrar y hubo que escribir SQL en producción.
     *
     * 🔴 ONLINE-ONLY A PROPÓSITO: un fallo de red devuelve [ResultadoDeDeclaracion.SinConexion] y
     * NO se encola nada. El cajero afirma lo que ve AHORA en la pantalla de la terminal, y esa
     * afirmación CADUCA: reproducida diez minutos después caería sobre una venta que entretanto sí
     * se cobró. Es la excepción declarada a `todo-funciona-sin-red.md`, no un olvido.
     *
     * 🔴 El `resolutionId` es DETERMINISTA por solicitud, no un UUID nuevo por intento: si la
     * respuesta se pierde y el cajero vuelve a tocar, el servidor reconoce la MISMA declaración y
     * la retransmite en vez de contestar `RESOLUTION_CONFLICT`.
     *
     * 🔴 El mensaje de un rechazo viaja tal cual desde el servidor: cada código tiene el suyo
     * («tiene señales de haber pasado», «sigue en curso», «no tienes permiso»…) y uno local
     * mentiría en los otros casos.
     *
     * @param supervisorPin C4 (P4, 22-oct): el PIN del gerente cuando el servidor lo pidió (`SUPERVISOR_AUTHORIZATION_REQUIRED`:
     *   quien opera la tablet no tiene `payments:reconcile-uncharged`). Viaja SÓLO en el cuerpo y sólo si no es `null`; nunca
     *   se registra (va por [clienteDeLaDeclaracionConPin]) ni se guarda. Es la misma declaración, igual de online-only.
     */
    suspend fun declararNoCobrado(
        requestId: String,
        venueId: String? = null,
        supervisorPin: String? = null,
    ): ResultadoDeDeclaracion {
        // 🔴 Codex (etapa 2, P2-5): el venue del COBRO, no el de la SESIÓN. Un usuario con acceso a
        // dos sucursales que deja un pendiente en A y cambia a B mandaría `/venues/B/…/requestA/`,
        // el servidor rechazaría —con razón, es una fila ajena— y el pendiente quedaría
        // irrecuperable. La llave es durable y sobrevive al cambio de venue; el contexto también.
        val venueId = venueId ?: contextoDe(requestId)?.venueId ?: secureStorage.venueId
            ?: return ResultadoDeDeclaracion.SinConexion
        val token = secureStorage.accessToken ?: return ResultadoDeDeclaracion.SinConexion

        return try {
            val cuerpo = json.encodeToString(
                DeclaracionSinCobroDto.serializer(),
                DeclaracionSinCobroDto(resolutionId = resolutionIdDe(requestId), supervisorPin = supervisorPin),
            ).toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/$venueId/terminal-payment/$requestId/release")
                .header("Authorization", "Bearer $token")
                .header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1")
                // 🔴 P1 de Codex (19-sep): con el access vencido, el Authenticator refrescaba la
                // sesión y REENVIABA este POST solo. Una afirmación humana que el producto definió
                // online-only no se puede repetir sin que nadie la vuelva a hacer. La sesión se
                // refresca igual; lo que no se hace es reenviar.
                .header(com.avoqado.pos.core.data.network.TokenRefreshAuthenticator.NO_AUTO_RETRY_HEADER, "1")
                .post(cuerpo)
                .build()

            val cliente = if (supervisorPin != null) clienteDeLaDeclaracionConPin else clienteDeLaDeclaracion
            val (code, body) = withContext(io) {
                cliente.newCall(request).execute().use { it.code to (it.body?.string() ?: "") }
            }
            val dto = runCatching { json.decodeFromString(RespuestaDeDeclaracionDto.serializer(), body) }.getOrNull()
            Log.d("💳", "Declaracion no-cobrado: $code (released=${dto?.released}, code=${dto?.code})")

            // La sesión venció y NO se reenvió (a propósito): el cajero vuelve a confirmar, con la
            // sesión ya renovada. Decir «sin conexión» aquí sería falso — la red funcionó.
            if (code == 401) return ResultadoDeDeclaracion.SesionRenovada

            if (code in 200..299 && dto?.released == true) {
                // El desenlace CONSTA para esta identidad: el servidor dice que no se cobró. Es la
                // única condición bajo la que se suelta la llave durable. Y se RECUERDA, para que
                // una consulta anterior que siga en vuelo no la vuelva a poner (P2 de Codex). Bajo el
                // candado de `aplicarDesenlaceTardio`: «recordar + soltar» no se intercala con un re-armado.
                soltarSinCobro(requestId)
                ResultadoDeDeclaracion.Liberada
            } else {
                ResultadoDeDeclaracion.Rechazada(
                    mensaje = dto?.message?.takeIf { it.isNotBlank() } ?: CancelacionDeCobro.DECLARACION_RECHAZO_GENERICO,
                    code = dto?.code,
                )
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e("💳", "Declaracion no-cobrado error: ${e.message}")
            // 🔴 Aquí NO se encola. Ver el porqué arriba.
            ResultadoDeDeclaracion.SinConexion
        }
    }

    /**
     * El id de la declaración, derivado del propio cobro: el MISMO en cada reintento.
     * `nameUUIDFromBytes` da un UUID válido (v3) y determinista, que es justo lo que pide el
     * servidor (`z.string().uuid()`) para poder reconocer un reenvío.
     */
    private fun resolutionIdDe(requestId: String): String =
        UUID.nameUUIDFromBytes("uncharged:$requestId".toByteArray()).toString()

    /** Cancela el cobro que sigue vivo en este aparato, si lo hay. */
    suspend fun cancelCurrentPayment(): RespuestaDeCancelacion? {
        val intento = intentoEnVuelo() ?: return null
        return pedirCancelacion(intento.requestId, intento.terminalId, intento.venueId)
    }

    suspend fun printReceiptOnTerminal(
        terminalId: String,
        receipt: ReceiptData,
        paymentId: String? = null,
        receiptAccessKey: String? = null,
    ): Result<Unit> {
        val venueId = secureStorage.venueId ?: return Result.failure(Exception("No venue selected"))
        val token = secureStorage.accessToken ?: return Result.failure(Exception("Not authenticated"))
        val requestId = UUID.randomUUID().toString()

        return try {
            val receiptJson = JSONObject().apply {
                put("orderNumber", receipt.orderNumber)
                put("orderType", receipt.orderType)
                put("items", JSONArray().apply {
                    com.avoqado.pos.printing.data.model.ComboPrintLines.paraLaTerminal(receipt.items).forEach { item ->
                        put(JSONObject().apply {
                            put("name", item.name)
                            put("quantity", item.quantity)
                            put("unitPrice", item.unitPrice)
                            put("totalPrice", item.totalPrice)
                            item.modifiers?.let { put("modifiers", JSONArray(it)) }
                            // La terminal no tiene renglón de peso y la PAX corta el nombre a 16 letras: los kilos van en la nota, que
                            // sale entera en su renglón.
                            listOfNotNull(item.weightSummary?.substringBefore(" × "), item.note).joinToString(", ")
                                .takeIf { it.isNotBlank() }?.let { put("note", it) }
                        })
                    }
                })
                put("subtotal", receipt.subtotal)
                put("taxAmount", receipt.taxAmount)
                receipt.tipAmount?.let { put("tipAmount", it) }
                receipt.discountAmount?.let { put("discountAmount", it) }
                // hz:eee2741e:D3: con qué nombre sale cada descuento, en centavos. Una terminal vieja no lo lee y sigue diciendo «Descuento».
                receipt.discounts?.takeIf { it.isNotEmpty() }?.let { descuentos ->
                    put("discounts", JSONArray(descuentos.map { JSONObject().put("name", it.name).put("amount", it.cents) }))
                }
                receipt.serviceChargeAmount?.let { put("serviceChargeAmount", it) }
                put("total", receipt.total)
                receipt.paymentMethod?.let { put("paymentMethod", it) }
                receipt.cardLastFour?.let { put("cardLastFour", it) }
                put("venueName", receipt.venueName)
                receipt.venueAddress?.let { put("venueAddress", it) }
                receipt.venuePhone?.let { put("venuePhone", it) }
                receipt.cashierName?.let { put("cashierName", it) }
                receipt.customerName?.let { put("customerName", it) }
                receipt.transactionId?.let { put("transactionId", it) }
                receipt.cashTendered?.let { put("cashTendered", it) }
                receipt.changeAmount?.let { put("changeAmount", it) }
                paymentId?.takeIf { it.isNotBlank() }?.let { put("paymentId", it) }
                receiptAccessKey?.takeIf { it.isNotBlank() }?.let { put("receiptAccessKey", it) }
                // 🔴 La terminal dibuja el QR con `receiptUrl` — la llave sola no le sirve, porque
                // ella no arma la URL. Sin estos dos campos el ticket impreso EN la terminal desde
                // esta app salía sin QR de facturación, aunque la propia terminal sepa dibujarlo.
                receipt.receiptUrl?.takeIf { it.isNotBlank() }?.let { put("receiptUrl", it) }
                put("autofacturaAvailable", receipt.autofacturaAvailable)
            }

            val bodyJson = JSONObject()
                .put("requestId", requestId)
                .put("receipt", receiptJson)
                .toString()
                .toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/$venueId/terminals/$terminalId/print-receipt")
                .header("Authorization", "Bearer $token")
                .post(bodyJson)
                .build()

            val (code, body) = withContext(io) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            if (code in 200..299) {
                Log.d("🖨️", "✅ Receipt printed on TPV $terminalId")
                Result.success(Unit)
            } else {
                Log.e("🖨️", "❌ TPV receipt print failed ($code): $body")
                val message = runCatching {
                    JSONObject(body).optString("errorMessage")
                        .ifBlank { JSONObject(body).optString("message") }
                }.getOrNull()?.takeIf { it.isNotBlank() }
                Result.failure(Exception(message ?: "Error al imprimir en TPV ($code)"))
            }
        } catch (e: Exception) {
            Log.e("🖨️", "❌ TPV receipt print error: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * Abrir en una terminal la devolución de un cobro con tarjeta.
     *
     * 🔴 Devolver éxito significa "la terminal ABRIÓ la pantalla", NUNCA "el
     * dinero se devolvió": eso lo confirma una persona en el aparato —en Blumon
     * hay que volver a pasar la tarjeta— y la propia TPV registra el reembolso
     * cuando ocurre. Por eso quien llama a esto NO debe registrar además un
     * reembolso en Avoqado: sería contarlo dos veces.
     *
     * Devuelve con cuánto abrió, en centavos; `null` si el SERVIDOR no lo dice (uno anterior: abrió con todo lo que queda).
     */
    suspend fun requestRefundOnTerminal(
        terminalId: String,
        paymentId: String,
        reason: String? = null,
        /**
         * «Sólo saldo a favor» (spec §5.5): la excepción que invoca la cajera (DEFECTIVE, ACCIDENTAL_CHARGE, FRAUDULENT_CHARGE,
         * CANCELLED_ORDER; `excepcionDeSoloSaldo`). `null` = no viaja y el cuerpo queda como siempre.
         */
        storeCreditOnlyException: String? = null,
        /** Lo que se eligió en la caja. `null` = todo lo que queda, y el cuerpo queda como siempre. */
        importe: com.avoqado.pos.transactions.data.model.ImporteParaLaTerminal? = null,
    ): Result<Int?> {
        val venueId = secureStorage.venueId ?: return Result.failure(Exception("No venue selected"))
        val token = secureStorage.accessToken ?: return Result.failure(Exception("Not authenticated"))
        val requestId = UUID.randomUUID().toString()

        return try {
            val bodyJson = JSONObject()
                .put("requestId", requestId)
                .put("paymentId", paymentId)
                .apply { reason?.takeIf { it.isNotBlank() }?.let { put("reason", it) } }
                .apply { storeCreditOnlyException?.let { put("storeCreditOnlyException", it) } }
                .apply { importe?.let { put("amountCents", it.amountCents); it.tipRefundCents?.let { propina -> put("tipRefundCents", propina) } } }
                .toString()
                .toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/$venueId/terminals/$terminalId/refund-request")
                .header("Authorization", "Bearer $token")
                .post(bodyJson)
                .build()

            val (code, body) = withContext(io) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            if (code in 200..299) {
                Log.d("↩️", "✅ Devolución abierta en la TPV $terminalId (pago $paymentId)")
                Result.success(runCatching { JSONObject(body).optInt("openedAmountCents") }.getOrNull()?.takeIf { it > 0 })
            } else {
                Log.e("↩️", "❌ No se pudo abrir la devolución en la TPV ($code): $body")
                val message = runCatching {
                    JSONObject(body).optString("message")
                        .ifBlank { JSONObject(body).optString("errorMessage") }
                }.getOrNull()?.takeIf { it.isNotBlank() }
                // Un 5xx no prueba que no se abrió: con 504 la terminal no confirmó, y pudo abrirla (hz:801a9cf9:D2).
                val texto = message ?: "No se pudo abrir el reembolso en la terminal ($code)"
                Result.failure(if (code >= 500) java.io.IOException(texto) else Exception(texto))
            }
        } catch (e: Exception) {
            Log.e("↩️", "❌ Error abriendo devolución en TPV: ${e.message}")
            Result.failure(e)
        }
    }
}

// MARK: - Results

sealed class TerminalPaymentResult {
    data class Success(
        val transactionId: String? = null,
        val cardLastFour: String? = null,
        val cardBrand: String? = null,
        val paymentId: String? = null,
        val receiptAccessKey: String? = null,
        /** URL del recibo ya armada por el backend (dashboard). Preferirla sobre armarla a mano. */
        val receiptUrl: String? = null,
        /**
         * La solicitud que produjo este cobro. Viaja incluso en el ÉXITO porque un éxito que
         * llega TARDE —después de que el cajero canceló— tiene que poder re-armarse como
         * pendiente: sin esta llave, un cobro real desaparecía sin dejar rastro.
         */
        val requestId: String? = null,
        val alreadyRecovered: Boolean = false,
    ) : TerminalPaymentResult()

    /**
     * Consta que NO se cobró (rechazo, cancelación, terminal desconectada): reintentar es seguro.
     *
     * @param requestId la solicitud que produjo este error, cuando llegó a existir. La cancelación
     *   durable la necesita para preguntar por ella en vez de borrar la orden a ciegas.
     * @param noSeCreo el servidor rechazó la ADMISIÓN nombrando a esta solicitud: consta que el
     *   cobro no se envió a la terminal, así que no hay nada que preguntarle.
     * @param bloqueador C1: el 409 `TERMINAL_BUSY` nombró a OTRA solicitud que ocupa la terminal (o la venta). Sólo dice
     *   quién es, para poder revisarla; no resuelve nada de ella.
     */
    data class Error(
        val message: String,
        val requestId: String? = null,
        val noSeCreo: Boolean = false,
        val bloqueador: BloqueadorDeCobro? = null,
        /** D58: consta que no se cobró y no fue un rechazo (ver [CardChargeOutcome.NotCharged.sinCobroNiRechazo]). */
        val sinCobroNiRechazo: Boolean = false,
        /**
         * hz:bdd815fd:D4: el SERVIDOR no cobró porque la cuenta cambió mientras se cobraba (412 `ORDER_BALANCE_CHANGED` o su lápida).
         * El flujo no pinta un error: relee los vales y vuelve al carrito con el saldo nuevo.
         */
        val cuentaCambio: Boolean = false,
        val remainingCents: Int? = null,
        val cuentaNoCobrable: Boolean = false,
        val cuentaInexistente: Boolean = false,
        /** Fase 2 (hz:ca384958:D3): la venta ya estaba cancelada (`ORDER_CANCELLED_NO_NEW_CHARGE` o la lápida `REJECTED_ORDER_CANCELLED`). */
        val cuentaCancelada: Boolean = false,
        /** hz:15ec4b14:D11: ver [CardChargeOutcome.NotCharged.nadieContesto]. */
        val nadieContesto: Boolean = false,
    ) : TerminalPaymentResult()

    /**
     * 🔴 No se pudo determinar si la tarjeta se cobró. NI éxito NI fracaso — es el tercer
     * desenlace, el que faltaba. Nunca se pinta como pantalla de Error, y nunca habilita un
     * reintento a ciegas: `requestId` es la llave para volver a preguntar.
     */
    data class Undetermined(
        val message: String,
        val requestId: String,
        val inherited: Boolean = false,
        /**
         * Fix round 1 de C1 (O1): NINGUNA consulta de esta revisión recibió respuesta del servidor. Es el criterio de
         * siempre ([ConsultaDeEstado.sinRespuesta]): un 5xx o un 403 SÍ son respuesta. No resuelve nada del cobro; sólo
         * deja a la pantalla decir por qué no se supo.
         */
        val sinRed: Boolean = false,
        /** Sólo presentación; la venta sigue pendiente hasta evidencia o declaración. */
        val terminalLibreVentaEnDuda: Boolean = false,
    ) : TerminalPaymentResult()
}

/**
 * C1 (22-oct): el cobro que ocupa la terminal según el 409 `TERMINAL_BUSY` (`blockingRequest.requestId`), y su alcance.
 *
 * @param requestId puede ser `"unknown"`: una lápida del servidor que no guardó quién ocupaba. Ahí no hay a quién
 *   preguntar ([revisable] es `null`).
 * @param scope `TERMINAL` = el aparato está ocupado; `ORDER` = ESTA venta tiene un cobro pendiente, en cualquier terminal.
 *   Opcional: un servidor anterior al 20-oct no lo manda (`null`) y todo se ve como hoy.
 */
data class BloqueadorDeCobro(val requestId: String, val scope: String?) {
    /** El id que se puede consultar con «Revisar ese cobro»; `null` si el servidor no sabe cuál es. */
    val revisable: String? get() = requestId.trim().takeIf { it.isNotEmpty() && it != SIN_ID }

    companion object {
        /** Lo que manda el servidor cuando no guardó el bloqueador (`terminal-payment.service.ts`). */
        const val SIN_ID = "unknown"
    }
}

/**
 * El desenlace de la declaración del cajero, ya traducido a lo que la pantalla necesita decidir.
 * Son TRES y no dos: «no se pudo hablar con el servidor» NO es lo mismo que «el servidor dijo que
 * no» — el primero se reintenta, el segundo conserva el pendiente y explica por qué.
 */
sealed class ResultadoDeDeclaracion {
    /** El servidor liberó la venta y la ranura: se puede volver a cobrar. */
    object Liberada : ResultadoDeDeclaracion()

    /** El servidor la RECHAZÓ. [mensaje] viene de él, nunca de aquí. */
    data class Rechazada(val mensaje: String, val code: String?) : ResultadoDeDeclaracion()

    /** No se pudo hablar con el servidor. La declaración NO se guarda: se pide de nuevo. */
    object SinConexion : ResultadoDeDeclaracion()

    /**
     * La sesión estaba vencida. Se renovó, pero la declaración NO se reenvió sola: la vuelve a
     * hacer el cajero. Es distinto de [SinConexion] — la red funcionó — y por eso tiene su texto.
     */
    object SesionRenovada : ResultadoDeDeclaracion()
}

@Serializable
private data class DeclaracionSinCobroDto(
    val resolutionId: String,
    val statement: String = "UNCHARGED_VERIFIED",
    val statementVersion: Int = 1,
    /**
     * C4 (P4): el PIN del gerente cuando quien declara —el mesero— no tiene `payments:reconcile-uncharged`. `null` NO viaja
     * (`explicitNulls = false`): sin PIN el cuerpo es el de siempre, byte por byte. El servidor lo separa antes de calcular
     * la huella (`bodyHash`), así que la declaración con PIN es la MISMA que sin él.
     */
    val supervisorPin: String? = null,
)

@Serializable
private data class RespuestaDeDeclaracionDto(
    val success: Boolean? = null,
    val released: Boolean? = null,
    val code: String? = null,
    val message: String? = null,
)

sealed class TerminalListResult {
    data class Success(val terminals: List<OnlineTerminal>) : TerminalListResult()
    data class Error(val message: String, val sinRed: Boolean = false) : TerminalListResult()
}

// MARK: - Request/Response models

@Serializable
private data class TerminalPaymentRequest(
    val terminalId: String,
    val amountCents: Int,
    val tipCents: Int = 0,
    val rating: Int? = null,
    val skipReview: Boolean = true,
    val orderId: String? = null,
    val processedByStaffId: String? = null,
    val requestId: String,
    /**
     * 🔴 EL CLIENTE DE LA VENTA, congelado al abrir el cobro.
     *
     * Es ADITIVO: el `Json` de este archivo va con `explicitNulls = false`, así que una
     * venta anónima produce **el mismo cuerpo byte a byte** de siempre — la llave ni
     * aparece. Sin él, el cobro rápido con tarjeta nacía anónimo aunque el cajero sí
     * hubiera elegido cliente (el de efectivo sí lo mandaba desde su propio fix).
     */
    val customerId: String? = null,
    /** hz:f0195707:D2: quien recomendó; con `explicitNulls = false` la llave no aparece en los demás cobros. */
    val referralCode: String? = null,
    /** D53: sólo en el cobro de vales; con `explicitNulls = false` la llave no aparece en los demás. */
    val expectedBalanceBeforeCents: Int? = null,
    /** hz:bdd815fd:D5: sólo en «Pedidos → Cobrar» de una cuenta abierta; con `explicitNulls = false` la llave no aparece en los demás. */
    val expectedRemainingCents: Int? = null,
    /** hz:736a17d8:D1: sólo cuando la caja se encarga de la calificación; con `explicitNulls = false` la llave no aparece en los demás. */
    val posHandlesReview: Boolean? = null,
)

@Serializable
private data class CancelPaymentRequest(
    val terminalId: String,
    val requestId: String? = null,
    /** Por qué se canceló. ADITIVO: el servidor lo guarda en la bitácora; un server viejo lo ignora. */
    val reason: String? = null,
)

/**
 * Respuesta del POST de cancelación. `requestId`, `cancelIntent`, `cancelEmitted` y `payment` son
 * del contrato nuevo (§C.2) y todavía no los manda producción: se leen si vienen y el cliente
 * funciona igual sin ellos.
 *
 * 🔴 `cancelEmitted` NO prueba recepción — sólo que el servidor lo emitió a un socket del registro.
 */
@Serializable
private data class CancelPaymentResponseDto(
    val success: Boolean? = null,
    val message: String? = null,
    val requestId: String? = null,
    val cancelIntent: String? = null,
    val cancelEmitted: Boolean? = null,
    val payment: TerminalPaymentStatusDto? = null,
)

/** El cobro que todavía puede estar moviendo dinero en este aparato. */
data class IntentoDeCobroEnVuelo(
    val requestId: String,
    val terminalId: String,
    val venueId: String,
)

/** El contexto con el que salió un cobro, releído de la lista durable. */
data class ContextoDeCobro(
    val requestId: String,
    val venueId: String?,
    val terminalId: String?,
    val orderId: String?,
    val amountCents: Int? = null,
    val tipCents: Int? = null,
    /** Cuándo salió (`creadoEn` del contexto). `null` en los cobros guardados antes del 25-sep. */
    val desdeMillis: Long? = null,
    /** H2: consta que SÍ pasó: no se vuelve a consultar y dura 10 min desde el cobro (o hasta su «Entendido»). */
    val cobrado: Boolean = false,
    /** La venta de mostrador (la llave del carrito) que cobraba; null en mesas o en uno de una versión anterior. */
    val venta: String? = null,
    /** R100: salió de la bandeja «Pedidos en línea» (lo que debía la orden y si es folio); null = cualquier otro cobro. */
    val deLaBandeja: com.avoqado.pos.onlineorders.data.CobroDeLaBandeja? = null,
)

/**
 * Lo que contestó el POST de cancelación.
 *
 * @param http `null` = no hubo respuesta (sin red). Es lo único que autoriza a decir «sin conexión».
 */
data class RespuestaDeCancelacion(
    val http: Int?,
    val success: Boolean? = null,
    val cancelIntent: String? = null,
    val cancelEmitted: Boolean? = null,
    val estado: ChargeStatusProbe.Known? = null,
    val mensaje: String? = null,
) {
    /**
     * Ni aceptada ni rechazada: no dice NADA del cobro y se vuelve a intentar.
     *
     * Un 401 entra aquí a propósito (token vencido: transitorio, se resuelve al refrescar la
     * sesión), igual que los 5xx y los plazos agotados. Un 4xx de negocio NO: ahí el servidor
     * contestó, y quien decide es el estado durable del cobro.
     */
    val esTransitoria: Boolean get() = http == null || http >= 500 || http == 408 || http == 429 || http == 401
}

/**
 * El estado del cobro y si HUBO respuesta del servidor.
 *
 * @param sinRespuesta `true` sólo cuando no llegó nada (sin red). Un 5xx o un 403 SON respuesta:
 *   confundirlos hacía que la pantalla dijera «sin conexión» con la red perfecta.
 */
data class ConsultaDeEstado(
    val probe: ChargeStatusProbe,
    val sinRespuesta: Boolean,
)

@Serializable
data class TerminalPaymentResponse(
    val success: Boolean = false,
    val status: String? = null,
    val requestId: String? = null,
    val transactionId: String? = null,
    val paymentId: String? = null,
    val cardDetails: CardDetails? = null,
    val errorMessage: String? = null,
    val message: String? = null,
    val receipt: ReceiptInfo? = null,
)

/**
 * Cuerpo con el que el server RECHAZA crear el intento (4xx del POST). Sólo lo que el cliente usa.
 * Espejo del 409 de `terminal-payment.mobile.controller.ts` (`code` + `blockingRequest` en la raíz).
 */
@Serializable
data class TerminalPaymentRejectionDto(
    val code: String? = null,
    val message: String? = null,
    val errorMessage: String? = null,
    /** H8: `PRE_AUTHORIZATION` = la terminal NO inició el cobro; su `errorMessage` es el motivo que se le dice al cajero. */
    val outcomeEvidence: String? = null,
    val blockingRequest: BlockingRequestDto? = null,
    /**
     * Datos del rechazo. `details.requestId` es la CORRELACIÓN: sin ella, un rechazo de admisión
     * no prueba nada de ESTA solicitud (el servidor lo manda desde la pieza §C.3/H.5).
     */
    val details: RejectionDetailsDto? = null,
)

@Serializable
data class RejectionDetailsDto(
    val requestId: String? = null,
    /**
     * C1: en el 409 `TERMINAL_BUSY`, `TERMINAL` (el aparato está ocupado) u `ORDER` (la venta tiene un cobro pendiente).
     * Texto libre y opcional: un servidor viejo no lo manda.
     */
    val scope: String? = null,
    val remainingCents: Int? = null,
    /** hz:14c40593:D4, aditivo: la cuenta no se canceló: se juntó con otra. */
    val juntada: Boolean = false,
)

@Serializable
data class BlockingRequestDto(
    val requestId: String? = null,
    val amountCents: Int? = null,
    val senderDevice: String? = null,
    val ageSeconds: Int? = null,
)

@Serializable
data class CardDetails(
    val lastFour: String? = null,
    val brand: String? = null,
    val entryMode: String? = null,
)

@Serializable
data class ReceiptInfo(
    val receiptUrl: String? = null,
    val receiptAccessKey: String? = null,
)

/**
 * Response of GET /mobile/venues/:venueId/terminal-payment/:requestId — the durable status of a
 * charge request, used to recover the real outcome after a dropped long-poll / timeout / network
 * error. `inProgress` is true for PENDING/SENT/CANCEL_REQUESTED; terminal (final) otherwise.
 */
@Serializable
data class TerminalPaymentStatusDto(
    val cancelDisposition: String? = null,
    val status: String = "",
    val inProgress: Boolean = false,
    val paymentId: String? = null,
    val receiptAccessKey: String? = null,
    /**
     * Desenlace CANÓNICO del servidor (§C.1). Opcionales: un servidor que no los manda deja `null`
     * y el cliente decide con lo de siempre. Se leen como texto libre, nunca como enum estricto —
     * un valor nuevo no puede tumbar la lectura del estado de un cobro.
     */
    val outcome: String? = null,
    val outcomeEvidence: String? = null,
    val evidenceClass: String? = null,
    val failureCode: String? = null,
    val reconciliationRequired: Boolean? = null,
    val orderId: String? = null,
    val terminalId: String? = null,
    /**
     * El texto que escribio el SERVIDOR (hoy solo con `BANK_DECLINED`): trae el motivo del banco ya
     * traducido a nuestras palabras. Sin mapearlo aqui, la rama que lo prefiere en `CardChargeOutcome`
     * seria CODIGO MUERTO — que es exactamente el defecto que Codex encontro el 21-sep en el servidor.
     */
    val errorMessage: String? = null,
) {
    fun aProbe(): ChargeStatusProbe.Known = ChargeStatusProbe.Known(
        status = status,
        inProgress = inProgress,
        paymentId = paymentId,
        receiptAccessKey = receiptAccessKey,
        cancelDisposition = cancelDisposition,
        outcome = outcome,
        outcomeEvidence = outcomeEvidence,
        evidenceClass = evidenceClass,
        failureCode = failureCode,
        reconciliationRequired = reconciliationRequired,
        orderId = orderId,
        terminalId = terminalId,
        errorMessage = errorMessage,
    )
}

@Serializable
data class OnlineTerminalsResponse(
    val success: Boolean = true,
    val terminals: List<OnlineTerminal> = emptyList(),
)

@Serializable
data class OnlineTerminal(
    val terminalId: String,
    val name: String = "",
    val isOnline: Boolean = true,
    val hasSocket: Boolean = false,
)
