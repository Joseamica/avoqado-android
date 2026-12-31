package com.avoqado.pos.auth.data

import com.avoqado.pos.auth.data.model.UserData
import com.avoqado.pos.auth.data.model.VenueData
import com.avoqado.pos.bloqueo.VerificadorDePinTest
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.AuthInterceptor
import com.avoqado.pos.core.data.network.RefrescoExclusivo
import com.avoqado.pos.core.data.network.TokenRefreshAuthenticator
import com.avoqado.pos.core.data.network.conSello
import com.avoqado.pos.core.di.NetworkModule
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Una caja con varias personas y un SERVIDOR que sabe de quién es cada llave ([Servidor]): el almacén real y la cadena real ([AuthInterceptor] +
 * [TokenRefreshAuthenticator]). La usan [CadaQuienConSuSesionTest] y las pruebas de cada cola (hz:45c542ef:D4).
 */
abstract class CajaConVariasSesiones {

    protected val server = MockWebServer()
    protected val hilos = Executors.newCachedThreadPool()
    protected val ahora = System.currentTimeMillis() / 1000

    protected val servidor = Servidor()
    /** La respuesta a esta ruta se queda en camino hasta soltarla: el SERVIDOR ya la decidió y llega tarde. */
    protected val retenidas = Collections.synchronizedMap(mutableMapOf<String, CountDownLatch>())
    protected val llego = Collections.synchronizedMap(mutableMapOf<String, CountDownLatch>())

    protected lateinit var almacen: SecureStorage
    protected lateinit var valores: MutableMap<String, String?>
    protected lateinit var cliente: OkHttpClient
    protected var fallaElDisco = false
    /** El disco de una PC con WINDOWS: si falla, la memoria no cambia. En ANDROID sí. */
    protected var enWindows = false
    protected var hora = 0L
    protected var hayRed = true

    /** Las sesiones como las ve el SERVIDOR. */
    protected inner class Servidor {
        private val deQuienEsElAccess = mutableMapOf<String, String>()
        private val deQuienEsElRefresh = mutableMapOf<String, String>()
        private var vueltas = 0
        val cerradas = mutableSetOf<String>()
        val credencialesMalas = mutableSetOf<String>()
        /** No puede renovar ni abrir sesiones (un despliegue): contesta 503. */
        var caido = false
        /** Tropieza (503) sólo al renovar la de estas personas. */
        val tropiezaCon = mutableSetOf<String>()
        /** Con la sesión de estas personas no se abre la de nadie, y con qué código lo dice (403: no es de esta sucursal). */
        val noAbreCon = mutableMapOf<String, Int>()
        /** Renueva, pero al abrir la de alguien su base no contesta: 401 del token, aunque la llave sirva. */
        var baseTropieza = false
        /** La sucursal se suspendió y ya se nota al renovar. */
        var suspendida = false
        /** Su sesión es de otra sucursal del dueño; con [suspendida], la suspendida es ésa. */
        val esDeOtraSucursal = mutableSetOf<String>()
        /** El `code` con que `switch-user` dice que en esta sucursal ya no entra nadie. */
        var sucursalCerrada: String? = null
        /** En qué sucursal dijo la caja que estaba cada sesión, en cada renovación (hz:4c6cc82a:D19). */
        val renovoEn: MutableList<String?> = Collections.synchronizedList(mutableListOf())
        /** Las sucursales que ya le quitaron a Ana. */
        val yaNoSonDeAna = mutableSetOf<String>()
        /** Qué contesta a lo que sí atiende. */
        var respuesta: (ruta: String, quien: String, cuerpo: String) -> MockResponse = { _, _, _ -> MockResponse().setBody("{}") }
        /** Lo que sí se atendió: «ruta persona». */
        val atendidas: MutableList<String> = Collections.synchronizedList(mutableListOf())
        /** Las que salieron marcadas de fondo: su «no» no abre ventana. */
        val deFondo: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val aperturas: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val renovaciones: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val llavesRepetidas: MutableList<String> = Collections.synchronizedList(mutableListOf())
        /** El PIN de cada quien, para «Cambiar usuario» y para destapar la pantalla. */
        val pines = Collections.synchronizedMap(mutableMapOf("1234" to "ana", "2468" to "beto", "1357" to "carla"))
        /** De quién eran las sesiones que la caja mandó cerrar. */
        val cierres: MutableList<String> = Collections.synchronizedList(mutableListOf())
        /** El de antes de D4: acepta el PIN sin dar credencial ni conservar, y cierra a quien sale en cuanto se usa la sesión nueva. */
        var deAntes = false
        private val salenAlUsarse = mutableMapOf<String, String>()

        /** La llave de [quien] llegó, también para cerrarse: es su primer uso. */
        private fun seUso(quien: String?) { if (quien != null) salenAlUsarse.remove(quien)?.let { cerrarLaDe(it) } }

        private fun cerrarLaDe(quien: String) {
            deQuienEsElAccess.values.removeAll { it == quien }
            deQuienEsElRefresh.values.removeAll { it == quien }
        }

        @Synchronized fun abrir(quien: String): Pair<String, String> {
            val n = ++vueltas
            val access = VerificadorDePinTest.jwt("""{"sub":"staff-$quien","sid":"sid-$quien","venueId":"${if (quien in esDeOtraSucursal) "v2" else "v1"}","n":$n,"exp":${ahora + 3_600}}""")
            val refresh = "r-$quien-$n"
            deQuienEsElAccess[access] = quien
            deQuienEsElRefresh[refresh] = quien
            return access to refresh
        }

        @Synchronized fun vence(quien: String) { deQuienEsElAccess.values.removeAll { it == quien } }

        @Synchronized fun contestar(ruta: String, llave: String?, cuerpo: String): MockResponse {
            if (caido && "/auth/" in ruta) return MockResponse().setResponseCode(503)
            val quien = llave?.let(deQuienEsElAccess::get)?.takeIf { it !in cerradas }
            seUso(quien)
            return when {
                ruta.endsWith("/auth/refresh") -> {
                    val refresh = Regex(""""refreshToken":"([^"]+)"""").find(cuerpo)!!.groupValues[1]
                    val en = Regex(""""sucursalDeLaCaja":"([^"]+)"""").find(cuerpo)?.groupValues?.get(1).also { renovoEn += it }
                    if (deQuienEsElRefresh[refresh] == "ana" && en in yaNoSonDeAna) return no(401, """{"code":"VENUE_ACCESS_REVOKED","message":"Ya no tienes acceso a esta sucursal."}""")
                    if (deQuienEsElRefresh[refresh] in tropiezaCon) return no(503, "{}")
                    if (suspendida && (esDeOtraSucursal.isEmpty() || deQuienEsElRefresh[refresh] in esDeOtraSucursal)) return no(401, """{"code":"VENUE_NOT_OPERATIONAL","message":"Tu sucursal está suspendida."}""")
                    val de = deQuienEsElRefresh.remove(refresh)
                    if (de == null) llavesRepetidas += refresh else renovaciones += de
                    if (de == null || de in cerradas) no(401, """{"message":"Sesión cerrada"}""")
                    else abrir(de).let { (a, r) -> MockResponse().setBody("""{"accessToken":"$a","refreshToken":"$r"}""") }
                }
                ruta.endsWith("/auth/logout") -> {
                    deQuienEsElRefresh.remove(Regex(""""refreshToken":"([^"]+)"""").find(cuerpo)!!.groupValues[1])?.let { seUso(it); cierres += it }
                    MockResponse().setBody("{}")
                }
                ruta.endsWith("/auth/login") -> conSuCorreo(Regex(""""email":"([^@]+)@""").find(cuerpo)!!.groupValues[1])
                quien == null || baseTropieza -> no(401, """{"error":"Unauthorized","message":"Token has expired"}""")
                "\"pin\":" in cuerpo && (ruta.endsWith("/auth/switch-user") || ruta.endsWith("/auth/screen-unlock")) -> conSuPin(ruta, quien, cuerpo)
                ruta.endsWith("/auth/switch-user") -> {
                    val entra = Regex(""""credencial":"credencial-([^"]+)"""").find(cuerpo)!!.groupValues[1]
                    noAbreCon[quien]?.let { return no(it, """{"message":"No tienes acceso a este establecimiento"}""") }
                    sucursalCerrada?.let { return no(403, """{"code":"$it","message":"Tu sucursal está suspendida."}""") }
                    if (entra in credencialesMalas) return no(422, """{"code":"CREDENCIAL_YA_NO_VALE","message":"Vuelve a poner tu PIN."}""")
                    aperturas += entra
                    abrir(entra).let { (a, r) -> MockResponse().setBody("""{"success":true,"accessToken":"$a","refreshToken":"$r"}""") }
                }
                else -> { atendidas += "$ruta $quien"; respuesta(ruta, quien, cuerpo) }
            }
        }

        /** Como el SERVIDOR: la sesión de quien sale se cierra, salvo que la caja pida conservarla. */
        private fun conSuPin(ruta: String, sale: String, cuerpo: String): MockResponse {
            val candado = ruta.endsWith("/auth/screen-unlock")
            val entra = pines[Regex(""""pin":"([^"]+)"""").find(cuerpo)!!.groupValues[1]]
                ?: return if (candado) no(422, """{"message":"PIN incorrecto"}""") else no(401, """{"message":"PIN incorrecto"}""")
            val comun = """"pinVersion":"sv-$entra:1"""" + if (deAntes) "" else ""","credencialDeRelevo":"credencial-$entra""""
            if (candado && entra == sale) return MockResponse().setBody("""{"result":"UNLOCKED",$comun}""")
            if (deAntes) salenAlUsarse[entra] = sale else if ("\"conservar\":true" !in cuerpo) cerrarLaDe(sale)
            val (a, r) = abrir(entra)
            val user = NetworkModule.provideJson().encodeToString(UserData.serializer(), persona(entra))
            return MockResponse().setBody("""{"result":"SWITCHED","success":true,"accessToken":"$a","refreshToken":"$r","user":$user,$comun}""")
        }

        private fun conSuCorreo(entra: String): MockResponse {
            val (a, r) = abrir(entra)
            val user = NetworkModule.provideJson().encodeToString(UserData.serializer(), persona(entra))
            return MockResponse().setBody("""{"success":true,"accessToken":"$a","refreshToken":"$r","user":$user}""")
        }

        private fun no(codigo: Int, cuerpo: String) = MockResponse().setResponseCode(codigo).setBody(cuerpo)
    }

    protected fun persona(quien: String) = UserData(
        id = "staff-$quien", email = "$quien@x.com", firstName = quien,
        venues = listOf(VenueData(id = "v1", name = "Local", role = "CASHIER", permissions = listOf("orders:create"), permisosVigentes = true)),
    )

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val ruta = request.path!!.removePrefix("/api/v1")
                if (request.getHeader(com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER) != null) servidor.deFondo += ruta
                val r = servidor.contestar(ruta, request.getHeader("Authorization")?.removePrefix("Bearer "), request.body.readUtf8())
                // Como el SERVIDOR: devuelve el folio de la petición. Sin él, la caja no cree que contestó Avoqado (`soloDeAvoqado`).
                request.getHeader("X-Correlation-ID")?.let { r.setHeader("X-Correlation-ID", it) }
                val espera = retenidas[ruta]
                llego[ruta]?.countDown()
                espera?.await(20, TimeUnit.SECONDS)
                return r
            }
        }
        server.start()
        val (s, v) = VerificadorDePinTest.AlmacenDePrueba.nuevo(fallaElCommit = { fallaElDisco }, comoAndroid = true, applyTambienFalla = { enWindows })
        almacen = s
        valores = v
        val (access, refresh) = servidor.abrir("ana")
        valores["userId"] = "staff-ana"
        valores["venueId"] = "v1"
        valores["accessToken"] = access
        valores["refreshToken"] = refresh
        almacen.venuesList = persona("ana").venues.map { it.toStoredVenue() }
        cliente = clienteDe(almacen)
    }

    @After
    fun tearDown() {
        retenidas.values.forEach { it.countDown() }
        hilos.shutdownNow()
        server.shutdown()
        servidor.atendidas.toList().forEach { linea ->
            val (ruta, quien) = linea.split(" ")
            if (!ruta.startsWith("/mobile/")) assertTrue("Llegó con la llave de otra persona: $linea", ruta.startsWith("/$quien-"))
        }
        assertEquals("Una llave de renovación se usó dos veces", emptyList<String>(), servidor.llavesRepetidas.toList())
    }

    protected fun clienteDe(almacen: SecureStorage) = OkHttpClient.Builder()
        // «localhost» tiene dos direcciones y el de juguete escucha en una: tras una respuesta perdida, OkHttp probaría primero la otra.
        .dns(object : okhttp3.Dns { override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByName(hostname)) })
        .addInterceptor { chain ->
            if (!hayRed) throw java.net.UnknownHostException("sin red")
            // Los repositorios de la app piden a la dirección del SERVIDOR de verdad: aquí, siempre al de juguete.
            val url = chain.request().url
            chain.proceed(chain.request().newBuilder().url(url.newBuilder().scheme("http").host(server.hostName).port(server.port).build()).build())
        }
        .addInterceptor(AuthInterceptor(almacen))
        .authenticator(
            TokenRefreshAuthenticator(almacen, RefrescoExclusivo()).apply {
                refreshBaseUrl = server.url("/api/v1").toString().trimEnd('/')
                reportarFallo = {}
                reloj = { hora }
            },
        )
        .build()

    /** Sin [sello] es algo de la pantalla; con él, algo guardado que sale con la sesión de quien lo hizo. */
    protected fun pedir(ruta: String, sello: Long? = null): Int =
        cliente.newCall(Request.Builder().url(server.url("/api/v1$ruta")).conSello(sello).build()).execute().use { it.code }

    protected fun pedirAparte(ruta: String, sello: Long? = null): Future<Int> = hilos.submit<Int> { pedir(ruta, sello) }

    protected fun Future<Int>.codigo(): Int = get(20, TimeUnit.SECONDS)

    protected fun retener(ruta: String): CountDownLatch {
        retenidas[ruta] = CountDownLatch(1)
        return CountDownLatch(1).also { llego[ruta] = it }
    }

    protected fun esperar(aviso: CountDownLatch) = assertTrue("No llegó al SERVIDOR", aviso.await(10, TimeUnit.SECONDS))

    /** La que ya llegó a [ruta] se queda esperando ([CountDownLatch.countDown] la suelta) y las siguientes se contestan. */
    protected fun soloEsaEspera(ruta: String): CountDownLatch = retenidas.remove(ruta)!!.also { llego.remove(ruta) }

    protected fun soltar(ruta: String) { retenidas.remove(ruta)!!.countDown(); llego.remove(ruta) }

    /** Entra sin internet y devuelve el sello con que queda en la pantalla. */
    protected fun entraSinRed(quien: String): Long {
        assertTrue(almacen.entrarSinRed(almacen.generacion, persona(quien), "credencial-$quien", null))
        return almacen.generacion
    }

    protected val abrirOtra = "/mobile/venues/v1/auth/switch-user"
    protected val renovar = "/mobile/auth/refresh"
}
