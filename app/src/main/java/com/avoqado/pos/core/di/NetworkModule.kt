package com.avoqado.pos.core.di

import com.avoqado.pos.BuildConfig
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.AuthInterceptor
import com.avoqado.pos.core.data.network.ConnectivityInterceptor
import com.avoqado.pos.core.data.network.DeviceHeadersInterceptor
import com.avoqado.pos.core.data.network.ErrorNotifier
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.network.TokenRefreshAuthenticator
import com.avoqado.pos.core.util.ConnectivityMonitor
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    @Provides
    @Singleton
    fun provideJson(): Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        // 🔴 `explicitNulls` SE QUEDA EN true AQUÍ, Y ES UNA DECISIÓN, NO UN DESCUIDO.
        //
        // Este `Json` es el del converter compartido de Retrofit: arma los 36 `@Body` de
        // `ApiService`. El 2026-09-12 se probó ponerle `explicitNulls = false` —el arreglo
        // que sí corresponde al reembolso, ver `RefundRepository.jsonReembolsos`— y una
        // auditoría adversarial (Codex gpt-6-astra, xhigh) demostró que ROMPE una señal viva:
        // el servidor usa `PrintJob.error: null` como «borra el error viejo»
        // (`print.mobile.service.ts:75`, con ese comentario textual) y `ReporteDeComandas`
        // lo manda al recuperarse una comanda. Omitir la llave dejaba el fallo pegado y una
        // comanda que SÍ salió seguía figurando como fallida.
        //
        // O sea: en este carril `null` y «llave ausente» NO son lo mismo, así que el arreglo
        // va por cuerpo —el `Json` propio del reembolso— y no de golpe. Lo fija
        // `NetworkJsonNullsTest`, que exige que el nulo siga viajando.
    }

    @Provides
    @Singleton
    fun provideOkHttpClient(
        authInterceptor: AuthInterceptor,
        deviceHeadersInterceptor: DeviceHeadersInterceptor,
        tokenRefreshAuthenticator: TokenRefreshAuthenticator,
        errorNotifier: ErrorNotifier,
        connectivityMonitor: ConnectivityMonitor,
        // No hay ciclo: ManagerOverrideCoordinator → PermissionOverrideRepository
        // → SecureStorage, y el repositorio construye su PROPIO OkHttpClient.
        managerOverrideCoordinator: ManagerOverrideCoordinator,
        secureStorage: com.avoqado.pos.core.data.local.SecureStorage,
        /** D5 · B2b (piloto): las fotos de mesas que borra el punto de paso ①. Sin fotos ni lecturas, no hace nada. */
        fotosDeMesas: com.avoqado.pos.core.data.sync.FotosDeMesas,
    ): OkHttpClient {
        val logging = registroDeRed(BuildConfig.DEBUG)
        tokenRefreshAuthenticator.encabezadosDelAparato = deviceHeadersInterceptor // la liga a otra sucursal registra el aparato

        // Nace del cliente base compartido (ver ConexionesCompartidas): el refresco de sesión reusa estas conexiones.
        return com.avoqado.pos.core.data.network.ConexionesCompartidas.base.newBuilder()
            // D5 · B2b, punto de paso ①: el PRIMERO, para ver cada petición una vez y su respuesta final (reintentos y PIN de
            // gerente incluidos). Los clientes derivados (`newBuilder()`) lo heredan; `RedSoloPorElClientePrincipalTest` lo vigila.
            .addInterceptor(com.avoqado.pos.core.data.network.PuertaDeLaFoto(fotosDeMesas))
            .addInterceptor(com.avoqado.pos.core.data.network.EnCamino.escrituras)
            // D12 (hz:e5ee98bc): la ruta del dinero y abrir mesa se rinden rápido y recuerdan que nadie contesta (sólo las marcadas).
            .addInterceptor(com.avoqado.pos.core.data.network.RendirseRapido(connectivityMonitor))
            .addInterceptor(authInterceptor)
            // Registro pasivo de dispositivos (estilo Square Device Management): manda
            // los headers X-Device-* para que el server registre este aparato en el
            // venue. Si falla, el request sigue sin ellos — nunca bloquea un cobro.
            .addInterceptor(deviceHeadersInterceptor)
            .addInterceptor(ForbiddenInterceptor(errorNotifier, managerOverrideCoordinator, secureStorage::sucursalPorLigar) { secureStorage.siSigueLaGeneracion(it) })
            .addInterceptor(ConnectivityInterceptor(connectivityMonitor))
            .addInterceptor(logging)
            .addNetworkInterceptor(com.avoqado.pos.core.data.sync.InterceptorDePrecioQ16)
            .addNetworkInterceptor(com.avoqado.pos.core.data.network.InterceptorDeHoraDelAparato())
            .authenticator(tokenRefreshAuthenticator)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @Provides
    @Singleton
    fun provideRetrofit(client: OkHttpClient, json: Json): Retrofit {
        return Retrofit.Builder()
            .baseUrl(ApiConstants.BASE_URL + "/")
            .client(client)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
    }

    @Provides
    @Singleton
    fun provideApiService(retrofit: Retrofit): ApiService {
        return retrofit.create(ApiService::class.java)
    }
}

/**
 * El log de red de depuración (en release no registra nada). 🔴 Tapa los headers que valen algo por sí solos: la sesión, la
 * autorización del gerente, que en un retiro vive 7 días (Codex r3 #11), también la atada a una operación (hz:1c2e2347:D7), la
 * credencial de la máquina de efectivo (Codex código r1 #18: una copia del registro no puede llevarse lo que DPAPI guarda cifrado) y el
 * secreto de la caja para las huellas (hz:45c542ef:D1). Y lo que viaja en el CUERPO: la autorización del descuento del cliente (vive 7
 * días, D2), la del gerente y la credencial que entrega el emparejamiento de la máquina. Se tapa en el texto que se registra, así vale
 * para todo cliente que nace del compartido.
 */
internal fun registroDeRed(
    depuracion: Boolean,
    logger: HttpLoggingInterceptor.Logger = HttpLoggingInterceptor.Logger.DEFAULT,
): RegistroDeRed {
    fun nuevo(nivel: HttpLoggingInterceptor.Level) = HttpLoggingInterceptor { linea -> logger.log(taparSecretosDelCuerpo(linea)) }.apply {
        redactHeader("Authorization")
        redactHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER)
        redactHeader(ForbiddenInterceptor.AUTORIZACION_ATADA_HEADER)
        redactHeader(com.avoqado.pos.maquina.CierresDeLaMaquinaApi.CREDENCIAL)
        redactHeader(com.avoqado.pos.dactilar.DactilarRepository.ENCABEZADO_CAJA)
        level = nivel
    }
    val conCuerpo = nuevo(HttpLoggingInterceptor.Level.BODY)
    val soloEncabezados = nuevo(HttpLoggingInterceptor.Level.HEADERS)
    val apagado = nuevo(HttpLoggingInterceptor.Level.NONE)
    return RegistroDeRed { chain ->
        when (nivelDeRegistro(chain.request().url.encodedPath, depuracion)) {
            HttpLoggingInterceptor.Level.BODY -> conCuerpo.intercept(chain)
            HttpLoggingInterceptor.Level.HEADERS -> soloEncabezados.intercept(chain)
            else -> apagado.intercept(chain)
        }
    }
}

/** El registro compartido, con nombre propio para que los clientes con PIN en el cuerpo puedan quitarlo POR TIPO. */
internal class RegistroDeRed(private val alPasar: (okhttp3.Interceptor.Chain) -> okhttp3.Response) : okhttp3.Interceptor {
    override fun intercept(chain: okhttp3.Interceptor.Chain): okhttp3.Response = alPasar(chain)
}

/** Lo que los clientes que llevan un PIN en el cuerpo quitan del cliente compartido. */
internal fun esRegistroDeRed(i: okhttp3.Interceptor): Boolean = i is HttpLoggingInterceptor || i is RegistroDeRed

/**
 * Las rutas de entrar (`/mobile/auth/`) y las del pago de paquetes del kiosco (`/kiosk/pack-checkout`) llevan contraseña, el pase de Google o los tokens en el cuerpo, de ida o de vuelta:
 * ni en depuración se registra. (hz:6bfcd3a1:D1) Tampoco las de la sesión dentro de una sucursal (`/mobile/venues/{id}/auth/`):
 * `switch-user`, `screen-unlock` y `screen-lock/learn` llevan un PIN de ida y tokens de vuelta (bloqueo de pantalla, hz:5e806e4b). PURA.
 */
internal fun nivelDeRegistro(ruta: String, debug: Boolean): HttpLoggingInterceptor.Level = when {
    !debug -> HttpLoggingInterceptor.Level.NONE
    "/mobile/auth/" in ruta -> HttpLoggingInterceptor.Level.HEADERS
    RUTA_DE_SESION_EN_SUCURSAL.containsMatchIn(ruta) -> HttpLoggingInterceptor.Level.HEADERS
    // Kiosco: el teléfono que tecleó la clienta (ida) no se registra, y la vuelta tampoco (Codex contacto r1 #3).
    "/kiosk/pack-checkout" in ruta -> HttpLoggingInterceptor.Level.HEADERS
    // Huella (hz:45c542ef:D1): plantillas, PINs, la llave del alta y el secreto de la caja (éste además se tapa en el encabezado).
    RUTA_DE_HUELLAS.containsMatchIn(ruta) -> HttpLoggingInterceptor.Level.HEADERS
    else -> HttpLoggingInterceptor.Level.BODY
}

private val RUTA_DE_SESION_EN_SUCURSAL = Regex("/mobile/venues/[^/]+/auth/")
private val RUTA_DE_HUELLAS = Regex("/mobile/venues/[^/]+/dactilar")

/** Los campos del cuerpo que no se registran nunca (su valor de texto se tapa). */
private val SECRETOS_DEL_CUERPO = listOf("autorizacionDelDescuento", "autorizacion", "credential")
private val SECRETO_DEL_CUERPO =
    Regex("(\"(?:${SECRETOS_DEL_CUERPO.joinToString("|")})\"\\s*:\\s*)\"(?:[^\"\\\\]|\\\\.)*\"")

private fun taparSecretosDelCuerpo(linea: String): String =
    if (SECRETOS_DEL_CUERPO.none { it in linea }) linea else SECRETO_DEL_CUERPO.replace(linea, "$1\"██\"")
