package com.avoqado.pos.orders.data

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.ClaseDeFallo
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.conPagadosAlLlegar
import com.avoqado.pos.core.data.network.LecturaFallida
import com.avoqado.pos.orders.data.model.OrderDetail
import com.avoqado.pos.orders.data.model.OrderPage
import com.avoqado.pos.orders.data.model.OrderSummary
import com.avoqado.pos.orders.data.model.comoDetalle
import com.avoqado.pos.orders.data.model.comoEvidencia
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.orders.presentation.OPEN_ORDERS_STATUS_FILTER
import com.avoqado.pos.payment.domain.TextosDeCuentaSinRed
import java.time.Instant
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

private const val TAG = "🧾 OrdersRepo"
private const val POR_PAGINA = 20

/**
 * hz:e255fb63:D12: hasta esta página, «Cargar más» pide la lista de corrido, de la primera cuenta hasta ahí (200 en una petición). Las
 * páginas van por posición: si otra caja cobra o vende en medio, pedir sólo la 2 se salta cuentas o las repite (y repetida cierra la app).
 * ponytail: más abajo se pide sólo la página, sin repetidas; si hace falta, el SERVIDOR pagina con marca en vez de por número.
 */
private const val PAGINAS_DE_CORRIDO = 10

/** D22: un pedido que no se pudo abrir porque nadie contestó. Con «Pedidos» a la vista, [com.avoqado.pos.orders.presentation.OrdersViewModel.reabrirAlVolverLaRed] lo vuelve a pedir. */
internal const val TEXTO_PEDIDO_SIN_RED = "Sin conexión: para ver esta cuenta necesitas internet. Se abre solo al volver la conexión."

/**
 * D12: cuánto prueba una lectura de la lista. Sólo la página 1 SIN búsqueda y con «Todos» o «Abiertas» puede retirar ausentes
 * de la copia; cualquier otra (búsqueda, otro filtro, página siguiente) sólo pone al día lo que trae.
 */
fun lecturaDe(page: Int, append: Boolean, search: String?, status: String?, hasMore: Boolean): Lectura = when {
    page != 1 || append || !search.isNullOrBlank() || (status != null && status != OPEN_ORDERS_STATUS_FILTER) -> Lectura.SUELTA
    hasMore -> Lectura.PRIMERA_PAGINA
    else -> Lectura.LISTA_COMPLETA
}

/** D12 (Review Focus 1): `HH:mm` en la zona del NEGOCIO (`zona` null = la de la sesión), nunca la del aparato. */
fun horaDeLaCopia(vistaEn: Long, zona: String?): String =
    VenueTimeZone.at(Instant.ofEpochMilli(vistaEn), zona).format(DateTimeFormatter.ofPattern("HH:mm"))

/** Uno por sesión: lo arma y lo entrega [PedidosDeLaSesion] (por eso no es `@Singleton` ni lleva `@Inject`). */
class OrdersRepository(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
    /** D12: la copia en disco de las cuentas abiertas. Hilt (y Guice) siempre la pasan; null sólo en pruebas viejas. */
    private val copia: CopiaDeCuentas? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }

    // MARK: - State Flows

    private val _orders = MutableStateFlow<List<OrderSummary>>(emptyList())
    val orders: StateFlow<List<OrderSummary>> = _orders.asStateFlow()


    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _isLoadingMore = MutableStateFlow(false)

    /** «Cargar más» falló con internet: sin decirlo, la lista se quedaba a medias al fondo como si no hubiera más. */
    private val _falloAlCargarMas = MutableStateFlow(false)
    val falloAlCargarMas: StateFlow<Boolean> = _falloAlCargarMas.asStateFlow()
    val isLoadingMore: StateFlow<Boolean> = _isLoadingMore.asStateFlow()


    private val _currentPage = MutableStateFlow(1)
    val currentPage: StateFlow<Int> = _currentPage.asStateFlow()

    private val _hasMore = MutableStateFlow(false)
    val hasMore: StateFlow<Boolean> = _hasMore.asStateFlow()

    // MARK: - D12: la copia sin red

    private val _copiaVistaA = MutableStateFlow<Long?>(null)
    /** Hora de lo que se ve en la lista cuando NO hay red (la de la copia, o la de la última lectura buena); null = con red. */
    val copiaVistaA: StateFlow<Long?> = _copiaVistaA.asStateFlow()

    private val _lecturaDelServidorEn = MutableStateFlow<Long?>(null)

    /**
     * D12 · frescura (Codex r5 #2): a qué hora se LEYÓ del SERVIDOR lo que se ve en la lista (la página 1 de la consulta a la vista); null =
     * la lista es la copia sin red, o está vacía por otra razón. Un refresco que falla (5xx, 403) NO la mueve: las filas siguen siendo las de
     * esa lectura. La etiqueta «Cobrada en <caja>» la compara con la de la entrada CERRADA del registro: gana lo más nuevo.
     */
    val lecturaDelServidorEn: StateFlow<Long?> = _lecturaDelServidorEn.asStateFlow()

    private val _avisoDeLaLista = MutableStateFlow<String?>(null)
    /** T12b: el aviso gris de la lista cuando no es la respuesta del servidor a lo que se pidió (null = sí lo es). */
    val avisoDeLaLista: StateFlow<String?> = _avisoDeLaLista.asStateFlow()

    private val _listaSinRed = MutableStateFlow(false)
    /** D6: lo mismo que [listaEsperaLaRed], como flujo de sólo lectura (la regla de lo que se pinta sólo aplica sin red). */
    val listaSinRed: StateFlow<Boolean> = _listaSinRed.asStateFlow()

    /** T12b: la lista enseña algo SIN RED (la copia, la última lectura o «buscar necesita internet»): al volver la red se pide otra vez. */
    var listaEsperaLaRed = false
        private set(value) {
            field = value
            _listaSinRed.value = value
        }

    /** Final fix (F1): la lista a la vista contesta una búsqueda o un filtro (no «Todos»/«Abiertas»): sin red nunca se cambia por la copia. */
    private var listaConBusqueda = false

    /**
     * Final fix ronda 2 (R2-3): cada lectura de la página 1 (otra búsqueda, otro filtro o una recarga) abre una consulta nueva; «Cargar
     * más» sigue la que estaba. Una respuesta cuya consulta ya no es la vigente sólo pone la copia al día: no pinta filas, ni aviso, ni
     * «Cargar más» (un «Cargar más» viejo ya no pisa una búsqueda nueva con toda la copia).
     */
    private var consultaVigente = 0L

    /**
     * T12b: la lista es de [vistaA] (null = al día, o no hay nada guardado). Su aviso dice la razón real: nadie contestó, o el servidor
     * contestó mal. Ronda 1 (M1): sin red y sin nada guardado, también lo dice.
     */
    private fun listaDeLas(vistaA: Long?, sinRed: Boolean) {
        _copiaVistaA.value = vistaA
        _avisoDeLaLista.value = vistaA?.let {
            val hora = horaDeLaCopia(it, secureStorage.venueTimezone)
            if (sinRed) TextosDeCuentaSinRed.copiaDeLas(hora) else TextosDeCuentaSinRed.noSeCargaronDeLas(hora)
        } ?: TextosDeCuentaSinRed.SIN_CUENTAS_GUARDADAS.takeIf { sinRed }
        listaEsperaLaRed = sinRed
    }


    /** De qué sucursal es lo que hay en [orders], y a qué hora se leyó (o la de la copia que se enseña). */
    private var venueDeLaLista: String? = null

    /** La búsqueda y el filtro que contestan las filas del SERVIDOR a la vista. */
    private var consultaDeLaLista: Pair<String, String?>? = null
    private var listaVistaA: Long? = null

    private fun ahora(): Long = copia?.ahora?.invoke() ?: System.currentTimeMillis()

    private fun avisoDeLaCopia(g: CuentaGuardada) =
        TextosDeCuentaSinRed.copiaDeLas(horaDeLaCopia(g.vistaEn, secureStorage.venueTimezone))

    // MARK: - Helpers

    private fun baseUrl(): String? {
        val venueId = secureStorage.venueId ?: return null
        return "${ApiConstants.BASE_URL}/mobile/venues/$venueId"
    }

    private suspend fun executeRequest(request: Request): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            val response = client.newCall(request).execute()
            response.code to (response.body?.string() ?: "")
        }

    // MARK: - Fetch Orders (paginated)

    suspend fun fetchOrders(
        page: Int = 1,
        pageSize: Int = POR_PAGINA,
        search: String? = null,
        status: String? = null,
        enFondo: Boolean = false,
    ): Result<OrderPage> {
        val base = baseUrl() ?: return Result.failure(IllegalStateException("Sin sucursal activa"))

        val urlBuilder = StringBuilder("$base/orders?page=$page&pageSize=$pageSize")
        if (!search.isNullOrBlank()) {
            val encoded = java.net.URLEncoder.encode(search.trim(), "UTF-8")
            urlBuilder.append("&search=$encoded")
        }
        if (!status.isNullOrBlank()) {
            urlBuilder.append("&status=$status")
        }

        return try {
            val request = Request.Builder()
                .url(urlBuilder.toString())
                .conPagadosAlLlegar()
                .get()
                .apply { if (enFondo) header(ForbiddenInterceptor.BACKGROUND_HEADER, "1") }
                .build()

            val (code, body) = executeRequest(request)
            if (code in 200..299 && body.isNotEmpty()) {
                val root = json.parseToJsonElement(body).jsonObject
                val dataArray = root["data"]?.jsonArray
                    ?: return Result.failure(Exception("Orders: respuesta sin data"))
                val meta = root["meta"]?.jsonObject

                val orders = dataArray.map {
                    json.decodeFromJsonElement<OrderSummary>(it)
                }
                // `intOrNull`: `int` sobre un JSON null convierte el TEXTO "null"
                // y revienta el parseo entero — la lista de pedidos saldría vacía
                // por un campo de paginación ausente. Mismo defecto que tenía la
                // sesión de caja en curso.
                val total = meta?.get("total")?.jsonPrimitive?.intOrNull ?: orders.size
                val currentPage = meta?.get("page")?.jsonPrimitive?.intOrNull ?: page
                val pageCount = meta?.get("pageCount")?.jsonPrimitive?.intOrNull ?: 1

                Log.d(TAG, "✅ Loaded ${orders.size} orders (page $currentPage/$pageCount)")
                Result.success(
                    OrderPage(
                        orders = orders,
                        total = total,
                        page = currentPage,
                        pageCount = pageCount,
                    ),
                )
            } else {
                // Fallo TIPADO: nunca una página vacía que pise datos buenos
                // (spec estrategia-de-refresco §4.1 — era el bug rojo de la
                // auditoría: entrar sin red borraba visualmente los pedidos).
                Log.e(TAG, "❌ fetchOrders error: HTTP $code")
                Result.failure(LecturaFallida(FalloDeLectura.SERVIDOR, Exception("Orders HTTP $code"), listOf(ClaseDeFallo.deRespuesta(code, body))))
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ fetchOrders exception: ${e.message}", e)
            Result.failure(e)
        }
    }

    // MARK: - Fetch Order Detail

    /**
     * `null` sólo cuando el servidor dice que el pedido no existe (404). Si no se pudo saber (sin red, el servidor contestó
     * mal, un 2xx sin `order` o un cuerpo que no se lee), lanza, y [FalloDeLectura.de] dice cuál fue. D22 (9-nov): antes todo
     * era `null`, y sin red la pantalla decía «No se encontró la orden» de un pedido que sí existe.
     */
    suspend fun fetchOrderDetail(orderId: String): OrderDetail? {
        val base = baseUrl() ?: return null
        val request = Request.Builder()
            .url("$base/orders/$orderId")
            .conPagadosAlLlegar()
            .get()
            .build()

        // Cancelable de verdad: cerrar «Pedidos» corta la consulta y no deja que su respuesta (un 403 con su aviso) salga encima
        // de otra pantalla (Codex r2 #3). El cuerpo sólo se lee con un 2xx: un error ya contestó, y un corte al leer su cuerpo
        // no lo vuelve «Sin conexión» (Codex r1 #1).
        val (code, body) = suspendCancellableCoroutine<Pair<Int, String>> { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val leida = runCatching { response.use { it.code to if (it.isSuccessful) it.body?.string().orEmpty() else "" } }
                    if (cont.isActive) cont.resumeWith(leida)
                }
            })
        }
        if (code == 404) {
            Log.e(TAG, "❌ fetchOrderDetail: el pedido $orderId no existe (404)")
            return null
        }
        val orderObj = if (code in 200..299 && body.isNotEmpty()) json.parseToJsonElement(body).jsonObject["order"] else null
        if (orderObj == null) {
            Log.e(TAG, "❌ fetchOrderDetail error: HTTP $code sin pedido")
            throw LecturaFallida(FalloDeLectura.SERVIDOR)
        }
        val detail = json.decodeFromJsonElement<OrderDetail>(orderObj)
        Log.d(TAG, "✅ Loaded order detail ${detail.id}")
        return detail
    }

    // MARK: - State-Mutating Methods

    suspend fun loadOrders(
        page: Int,
        search: String?,
        status: String?,
        append: Boolean = false,
        /** La pidió la recarga automática (D22, hz:6745134d:D2): un 403 no abre el PIN de gerente ni el aviso de permisos. */
        enFondo: Boolean = false,
    ): Result<Unit> {
        // hz:6745134d:D3: a la lista sólo se le pega la página que sigue de lo que se ve: misma búsqueda, mismo filtro y la siguiente. Se
        // revisa al pedirla y al llegar: en medio pudo cambiar la lista, o pegarse ya esa página (mezclaba dos listas o repetía folios).
        // `trim`: así viaja la búsqueda.
        val pedida = search?.trim().orEmpty() to status
        fun sigueDeLoQueSeVe() = (consultaDeLaLista ?: pedida) == pedida && page == _currentPage.value + 1
        if (append && !sigueDeLoQueSeVe()) return Result.success(Unit)
        if (!append) quitarLasDeOtraConsulta(search, status)
        val consulta = if (append) consultaVigente else ++consultaVigente
        _falloAlCargarMas.value = false
        if (append) {
            _isLoadingMore.value = true
        } else {
            _isLoadingMore.value = false // R2-3: un «Cargar más» de la consulta anterior ya no cuenta
            // Refresh de fondo silencioso: sin skeleton encima de datos buenos.
            _isLoading.value = _orders.value.isEmpty()
        }
        // D22 (Codex r4 #3): la lista ya no toca `_errorMessage`, que es el aviso del DETALLE. Nada lo pintaba en la lista y
        // un refresco borraba el «Sin conexión…» del pedido seleccionado (quedaba «No se pudo cargar el pedido»).

        // D12: la sucursal y el turno se toman cuando la petición SALE (una respuesta atrasada no se mete en otra sucursal).
        val venueId = secureStorage.venueId
        val turno = copia?.abrirLectura()
        // Revisión r1: la copia sólo sin búsqueda ni otro filtro (no es el resultado de lo que se buscó).
        val conBusqueda = lecturaDe(1, false, search, status, hasMore = false) == Lectura.SUELTA
        val deCorrido = append && page <= PAGINAS_DE_CORRIDO
        val result = if (deCorrido) {
            fetchOrders(page = 1, pageSize = page * POR_PAGINA, search = search, status = status, enFondo = enFondo)
                .map { it.copy(page = page, pageCount = (it.total + POR_PAGINA - 1) / POR_PAGINA) }
        } else {
            fetchOrders(page = page, search = search, status = status, enFondo = enFondo)
        }
        // Codex r6 #2: la lectura lleva la hora en que LLEGÓ la respuesta, no la de después de guardar la copia (su candado y su disco): un
        // «cobrada» que la dueña supo mientras tanto es más nuevo que esta lista.
        val llegoEn = ahora()
        val pageData = result.getOrNull()
        if (pageData != null) {
            if (copia != null && venueId != null && turno != null) {
                copia.alLeer(venueId, pageData.orders, lecturaDe(page, append, search, status, pageData.hasMore), turno)
            }
            if (consulta != consultaVigente) return result.map { } // R2-3: otra consulta manda; la copia ya se puso al día
            // D6 (hz:e255fb63:D6): una página («Cargar más») que llega cuando la lista ya pasó a las guardadas no se pega a ellas ni les
            // borra el aviso: se vuelve a enseñar la copia, que arriba ya tomó lo que la página agregó o quitó (Codex pedidos D6/D9/D7 #2).
            if (append && _copiaVistaA.value != null && _lecturaDelServidorEn.value == null) {
                _isLoadingMore.value = false
                if (venueId != null && secureStorage.venueId == venueId) ensenarLaCopia(venueId) { consulta == consultaVigente }
                return result.map { }
            }
            if (append && !sigueDeLoQueSeVe()) {
                _isLoadingMore.value = false
                return result.map { }
            }
            if (secureStorage.venueId == venueId) {
                if (append && !deCorrido) {
                    // Si otra caja vendió en medio, el servidor repite las últimas: una cuenta dos veces en la lista cierra la app.
                    _orders.value = (_orders.value + pageData.orders).distinctBy { it.id }
                } else {
                    _orders.value = pageData.orders
                    consultaDeLaLista = pedida
                    listaVistaA = llegoEn
                    _lecturaDelServidorEn.value = listaVistaA
                    listaConBusqueda = conBusqueda
                }
                venueDeLaLista = venueId
                _currentPage.value = pageData.page
                _hasMore.value = pageData.hasMore
                listaDeLas(null, sinRed = false)
            }
        } else {
            // Datos previos INTACTOS (spec §4.1), salvo que no haya nada o sean de otra sucursal (D12).
            val error = result.exceptionOrNull()
            Log.e(TAG, "❌ loadOrders: ${error?.message}")
            if (consulta != consultaVigente) return result.map { } // R2-3: el fallo de una consulta que ya no está a la vista no pinta nada
            if (append && !sigueDeLoQueSeVe()) {
                _isLoadingMore.value = false
                return result.map { }
            }
            val actual = secureStorage.venueId
            val sinRed = error != null && FalloDeLectura.de(error) == FalloDeLectura.SIN_RED
            if (actual != null && sinRed && !conBusqueda && copia != null) {
                // Final fix (F1, Codex #5): sin red, la lista ES la copia vigente entera, también con filas a la vista o al pedir «más»:
                // una cuenta guardada de la página 2 no se queda fuera porque en memoria sólo estaba la página 1.
                ensenarLaCopia(actual) { consulta == consultaVigente }
                // Leer el disco suspende: si mientras tanto salió otra consulta, ésta ya no toca la lista ni los «cargando» (hz:6745134d:D3).
                if (consulta != consultaVigente) return result.map { }
            } else if (actual != null && sinRed && conBusqueda && !append) {
                // T12b: sin red, una búsqueda o un filtro no se contesta. Nunca la copia entera ni la lista de otra consulta como su
                // resultado: la lista se vacía y lo dice.
                _orders.value = emptyList()
                venueDeLaLista = actual
                listaVistaA = null
                _lecturaDelServidorEn.value = null
                listaConBusqueda = true
                _currentPage.value = 1
                _hasMore.value = false
                listaDeLas(null, sinRed = true)
                _avisoDeLaLista.value = TextosDeCuentaSinRed.BUSQUEDA_SIN_RED
            } else if (actual != null && sinRed && append) {
                // Final fix (F1): «Cargar más» de una búsqueda sin red no se puede contestar: lo que se ve se queda «como estaba» y el
                // botón se va hasta que vuelva la red (nunca un toque que no hace nada).
                if (secureStorage.venueId == actual) {
                    _hasMore.value = false
                    listaDeLas(listaVistaA, sinRed = true)
                }
            } else if (actual != null && (_orders.value.isEmpty() || venueDeLaLista != actual)) {
                // Revisión r1: un 5xx o un 403 no es «sin conexión» (y un 403 niega esas cuentas): sin la copia. Las filas de otra
                // sucursal se quitan.
                if (venueDeLaLista != actual) {
                    _orders.value = emptyList()
                    venueDeLaLista = actual
                    listaVistaA = null
                    _lecturaDelServidorEn.value = null
                    listaConBusqueda = conBusqueda
                    listaDeLas(null, sinRed = false)
                    _currentPage.value = 1
                    _hasMore.value = false
                } else {
                    listaDeLas(null, sinRed) // T12b: un aviso de antes (la búsqueda sin red) no se queda con otra razón
                }
            } else if (!append && conBusqueda && _lecturaDelServidorEn.value == null) {
                // Las filas son las guardadas (abiertas) y lo elegido es otro filtro: nunca bajo él, tampoco si el servidor contestó mal
                // (hz:6745134d:D3, Codex r6 #2). Abajo se dice que no se cargaron.
                _orders.value = emptyList()
                listaConBusqueda = true
                _hasMore.value = false
                listaDeLas(null, sinRed = false)
            } else if (!append && _copiaVistaA.value != null) {
                // T12b (punto 2): lo que se ve ya era «como estaba»; el aviso dice la razón de ESTA lectura (un 5xx no es «Sin conexión»).
                listaDeLas(_copiaVistaA.value, sinRed)
            }
            // T12b ronda 1 (I1): el servidor contestó mal y no hay nada que enseñar: la razón, nunca «No hay pedidos». No se repite solo.
            if (append && !sinRed) _falloAlCargarMas.value = _hasMore.value
            if (actual != null && !append && !sinRed && _orders.value.isEmpty() && _avisoDeLaLista.value == null &&
                secureStorage.venueId == actual) {
                _avisoDeLaLista.value = TextosDeCuentaSinRed.NO_SE_CARGARON
            }
        }
        _isLoading.value = false
        _isLoadingMore.value = false
        return result.map { }
    }

    /** Final fix (F1, Codex #5): sin red y sin búsqueda ni filtro, la lista es la copia VIGENTE de la sucursal, con su hora. */
    private suspend fun ensenarLaCopia(venueId: String, sigue: () -> Boolean = { true }) {
        // hz:15ec4b14:D22: sin red se enseñan las que falta cobrar; la que su paquete ya pagó no es una de ellas, como en «Abiertas» del SERVIDOR.
        val guardadas = copia?.cuentas(venueId).orEmpty().filter { it.cuenta.pagadaConPaquete != true }
        if (secureStorage.venueId != venueId || !sigue()) return // leer el disco suspende: D9 revisa que la lista siga sin red
        _orders.value = guardadas.map { it.cuenta }
        venueDeLaLista = venueId
        listaConBusqueda = false
        listaVistaA = guardadas.minOfOrNull { it.vistaEn }
        _lecturaDelServidorEn.value = null // la copia no es una lectura del SERVIDOR
        listaDeLas(listaVistaA, sinRed = true)
        _currentPage.value = 1
        _hasMore.value = false // la copia es todo lo que hay: nada que pedir «más» encima
    }


    /**
     * hz:6745134d:D3: las cuentas de «Todos» no se quedan a la vista bajo «Abiertas» mientras llega lo elegido ni si el servidor falla:
     * se ve el indicador, como en Ventas y en Square. Lo guardado sin red no se toca: tiene su propia regla (D6/D9).
     */
    fun quitarLasDeOtraConsulta(search: String?, status: String?) {
        val elegida = search?.trim().orEmpty() to status
        // Si se va la red, ¿lo elegido lo contestan las guardadas? También si ya no había filas que quitar (Codex r7).
        val conBusqueda = lecturaDe(1, false, search, status, hasMore = false) == Lectura.SUELTA
        if (_orders.value.isEmpty()) listaConBusqueda = conBusqueda
        if (_lecturaDelServidorEn.value == null || (consultaDeLaLista ?: elegida) == elegida) return
        _orders.value = emptyList()
        _lecturaDelServidorEn.value = null
        listaConBusqueda = conBusqueda
        consultaDeLaLista = elegida // una página de la de antes que venga en camino ya no se pega
        _hasMore.value = false
        _isLoading.value = true
        if (!listaEsperaLaRed) listaDeLas(null, sinRed = false)
    }

    /** La compuerta se saltó la consulta (en su espera tras un fallo): sin filas, se dice; nunca el indicador para siempre. */
    fun noSePidio() {
        _isLoading.value = false
        if (_orders.value.isEmpty() && _avisoDeLaLista.value == null) _avisoDeLaLista.value = TextosDeCuentaSinRed.NO_SE_CARGARON
    }

    /**
     * D9 (hz:e255fb63:D9): la persona eligió «Todos» o «Abiertas», o borró el texto, con la lista SIN RED: se enseñan las guardadas sin
     * pedirle nada al servidor ni pasar por la compuerta (que, tras el fallo de otro filtro, se saltaría la consulta). Si mientras se leía
     * el disco contestó el servidor (la lista ya no espera la red), manda lo del servidor.
     */
    suspend fun ensenarLoGuardadoSinRed() {
        val actual = secureStorage.venueId ?: return
        if (!listaEsperaLaRed || copia == null) return
        ensenarLaCopia(actual) { listaEsperaLaRed }
    }

    /**
     * D12 (Codex r3 H4): se fue la red DE VERDAD con «Pedidos» a la vista (nadie contesta: lo decide
     * [com.avoqado.pos.orders.presentation.OrdersViewModel.copiaAlPerderLaRed], final fix F3). Sin otra consulta ni desmontar nada: la
     * lista es la copia (final fix F1, Codex #5: también las cuentas de páginas que ya no estaban en memoria) o, si contesta una búsqueda,
     * se queda «como estaba» sin «Cargar más»; y si el detalle a la vista vino del servidor, se respalda con su cuenta de la copia
     * VIGENTE de la sucursal ACTUAL (con su hora en el aviso). Copia vencida, ausente o de otra sucursal: el detalle no cambia.
     */
    suspend fun alPerderLaRed() {
        val actual = secureStorage.venueId ?: return
        if (venueDeLaLista == actual) {
            if (!listaConBusqueda && copia != null) {
                ensenarLaCopia(actual)
            } else if (_orders.value.isNotEmpty() && _avisoDeLaLista.value == null) {
                // T12b: un aviso que ya está (la búsqueda sin red) no se pisa, llegue esto antes o después de la lectura.
                _hasMore.value = false
                listaDeLas(listaVistaA, sinRed = true)
            } else if (_avisoDeLaLista.value == TextosDeCuentaSinRed.NO_SE_CARGARON) {
                // El filtro no se cargó y además se fue la red: se dice, y al volver se pide solo (hz:6745134d:D3, Codex r6 #1).
                listaDeLas(null, sinRed = true)
                _avisoDeLaLista.value = TextosDeCuentaSinRed.BUSQUEDA_SIN_RED
            }
        }
        respaldarConLaCopia(principal, actual)
    }

    // MARK: - El detalle a la vista (D39 C1: una libreta por pantalla)

    /**
     * D39 C1 (founder, «memoria propia», 26-nov): la cuenta abierta, su carga, su aviso y su respaldo sin red. Pedidos usa [principal]; la
     * cuenta que abre el atajo «Usar puntos» encima de Cobrar pide la suya ([lectorPropio]), así una no pisa a la otra (Codex v3-r2 #2).
     */
    class LectorDeCuenta internal constructor(private val repo: OrdersRepository) {
        internal val _selectedOrder = MutableStateFlow<OrderDetail?>(null)
        val selectedOrder: StateFlow<OrderDetail?> = _selectedOrder.asStateFlow()
        internal var detalleSolicitado: Pair<String, Any>? = null

        internal val _isLoadingDetail = MutableStateFlow(false)
        val isLoadingDetail: StateFlow<Boolean> = _isLoadingDetail.asStateFlow()

        internal val _errorMessage = MutableStateFlow<String?>(null)
        val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

        internal val _detalleSinRed = MutableStateFlow<String?>(null)
        /** D22: el pedido cuyo detalle no abrió porque nadie contestó, o `null`. Lo deja cada carga vigente al terminar. */
        val detalleSinRed: StateFlow<String?> = _detalleSinRed.asStateFlow()

        internal val _detalleDeLaCopia = MutableStateFlow<CuentaGuardada?>(null)
        /** La cuenta de la copia que respalda el detalle a la vista sin red, o null. */
        val detalleDeLaCopia: StateFlow<CuentaGuardada?> = _detalleDeLaCopia.asStateFlow()

        suspend fun loadOrderDetail(orderId: String, silencioso: Boolean = false, reintento: Boolean = false) =
            repo.cargarEn(this, orderId, silencioso, reintento)
        fun clearSelectedOrder() = repo.limpiar(this)
        suspend fun alPerderLaRed(actual: String) = repo.respaldarConLaCopia(this, actual)
    }

    /**
     * @param silencioso actualiza el pedido que ya se ve: sin círculo de carga, y si falla se queda lo que hay en pantalla.
     * @param reintento D22: vuelve a pedir un pedido que no abrió por falta de red. Su «Sin conexión…» se queda a la vista
     *   mientras consulta (sin círculo), y si la consulta se corta (otra selección, se fue la red, se cerró «Pedidos») no
     *   cambia nada (Codex r3 #3). Al terminar dice lo que toque, igual que un toque.
     * @return lo que contestó el servidor, aunque ya no se pinte porque la selección cambió; `null` si no contestó o no existe.
     */
    internal suspend fun cargarEn(l: LectorDeCuenta, orderId: String, silencioso: Boolean = false, reintento: Boolean = false): OrderDetail? {
        val solicitud = orderId to Any()
        l.detalleSolicitado = solicitud
        val venueId = secureStorage.venueId
        val turno = copia?.abrirLectura() // D12 (Codex r3 H1): lo que diga este detalle pone la copia al día
        if (!silencioso && !reintento) {
            l._isLoadingDetail.value = true
            l._errorMessage.value = null
            l._detalleSinRed.value = null // un toque manda: corta la reapertura automática en curso (Codex r4 #1)
        }

        try {
            val detail = fetchOrderDetail(orderId)
            if (copia != null && venueId != null && turno != null) {
                copia.alLeerDetalle(venueId, orderId, detail?.comoEvidencia() ?: EvidenciaDelDetalle.NoExiste, turno)
            }
            if (l.detalleSolicitado != solicitud || (silencioso && detail == null)) return detail
            if (l._detalleDeLaCopia.value != null) l._errorMessage.value = null // su «Sin conexión · como estaba…»
            l._detalleDeLaCopia.value = null
            l._selectedOrder.value = detail
            l._detalleSinRed.value = null
            if (detail == null) {
                l._errorMessage.value = "No se encontró la cuenta"
            } else if (reintento) {
                l._errorMessage.value = null // el «Sin conexión…» que se quedó a la vista mientras consultaba
            }
            return detail
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (l.detalleSolicitado != solicitud || silencioso) return null
            Log.e(TAG, "❌ loadOrderDetail exception: ${e.message}", e)
            val sinRed = FalloDeLectura.de(e) == FalloDeLectura.SIN_RED
            // Final fix (F3, I-1): la reapertura del pedido que se VE y el servidor contesta mal (5xx): se queda a la vista con la razón
            // real, deja de estar sin red (la copia ya no cobra: `copiaParaCobrar`) y no se repite solo (D22). Antes de D12 nada lo recargaba.
            val respaldo = l._detalleDeLaCopia.value
            if (reintento && !sinRed && respaldo != null && l._selectedOrder.value?.id == orderId) {
                l._errorMessage.value = TextosDeCuentaSinRed.pedidoNoSeCargoDeLas(horaDeLaCopia(respaldo.vistaEn, secureStorage.venueTimezone))
                l._detalleSinRed.value = null
                return null
            }
            // D12: sin red, la cuenta de la copia VIGENTE de la sucursal ACTUAL se enseña con su hora; la reapertura sigue.
            val actual = secureStorage.venueId
            val guardada = if (sinRed && copia != null && actual != null) copia.cuenta(actual, orderId) else null
            if (l.detalleSolicitado != solicitud) return null
            if (guardada != null) {
                // Una reapertura que falla no desmonta lo que ya se ve de esa cuenta (Codex r3 #3).
                if (!reintento || l._selectedOrder.value?.id != orderId) l._selectedOrder.value = guardada.cuenta.comoDetalle()
                l._detalleDeLaCopia.value = guardada
                l._errorMessage.value = avisoDeLaCopia(guardada)
                l._detalleSinRed.value = orderId
                return null
            }
            l._detalleDeLaCopia.value = null
            // Como antes de D22 (ahí el fallo llegaba como `null`): volver a pedir el pedido que se ve y fallar enseña el
            // fallo, no la foto anterior sin aviso (Codex r5).
            l._selectedOrder.value = null
            l._errorMessage.value = if (sinRed) TEXTO_PEDIDO_SIN_RED else "No se pudo cargar la cuenta"
            l._detalleSinRed.value = orderId.takeIf { sinRed }
            return null
        } finally {
            if (l.detalleSolicitado == solicitud) l._isLoadingDetail.value = false
        }
    }

    internal fun limpiar(l: LectorDeCuenta) {
        l.detalleSolicitado = null
        l._detalleSinRed.value = null
        l._detalleDeLaCopia.value = null
        l._selectedOrder.value = null
        l._isLoadingDetail.value = false
    }

    /** La parte del detalle de [alPerderLaRed]: si el detalle a la vista vino del servidor, se respalda con la copia. */
    internal suspend fun respaldarConLaCopia(l: LectorDeCuenta, actual: String) {
        val visto = l._selectedOrder.value ?: return
        // Ya está sin red (lo dejó su lectura): nada que hacer. Un pedido respaldado que dejó de estarlo (final fix F3: el servidor
        // contestó mal al volver) sí vuelve a estar sin red.
        if (copia == null || l._detalleSinRed.value == visto.id) return
        val solicitud = l.detalleSolicitado
        val guardada = copia.cuenta(actual, visto.id) ?: return
        if (l.detalleSolicitado !== solicitud || l._selectedOrder.value !== visto || secureStorage.venueId != actual) return
        l._detalleDeLaCopia.value = guardada
        l._errorMessage.value = avisoDeLaCopia(guardada)
        l._detalleSinRed.value = visto.id // al volver la red, la reapertura de D22 lo pide y quita el aviso
    }

    /** La libreta de Pedidos. */
    val principal = LectorDeCuenta(this)

    /** Una libreta aparte (la cuenta del atajo encima de Cobrar). */
    fun lectorPropio() = LectorDeCuenta(this)

    val selectedOrder: StateFlow<OrderDetail?> get() = principal.selectedOrder
    val isLoadingDetail: StateFlow<Boolean> get() = principal.isLoadingDetail
    val errorMessage: StateFlow<String?> get() = principal.errorMessage
    /** D22: el pedido cuyo detalle no abrió porque nadie contestó, o `null`. Lo deja cada carga vigente al terminar. */
    val detalleSinRed: StateFlow<String?> get() = principal.detalleSinRed
    /** La cuenta de la copia que respalda el detalle a la vista sin red, o null. */
    val detalleDeLaCopia: StateFlow<CuentaGuardada?> get() = principal.detalleDeLaCopia

    // La carga corre AQUÍ (no en la libreta): las pruebas que espían el repositorio (spyk) ven sus llamadas.
    suspend fun loadOrderDetail(orderId: String, silencioso: Boolean = false, reintento: Boolean = false) =
        cargarEn(principal, orderId, silencioso, reintento)

    fun clearSelectedOrder() = limpiar(principal)
}
