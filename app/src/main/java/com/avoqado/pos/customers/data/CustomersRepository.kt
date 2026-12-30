package com.avoqado.pos.customers.data

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.AutorizacionDeApertura
import com.avoqado.pos.core.data.network.EnvioConLlave
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.RespuestaProhibida
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.data.network.conSello
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.customers.data.model.CreateCustomerRequest
import com.avoqado.pos.customers.data.model.CreateCustomerResponse
import com.avoqado.pos.customers.data.model.ContactoOculto
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.customers.data.model.CustomersResponse
import com.avoqado.pos.customers.data.model.PaginaDeClientes
import com.avoqado.pos.customers.data.model.UpdateCustomerRequest
import com.avoqado.pos.customers.domain.filtrarClientesLocal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

/**
 * El servidor contestó, y dijo que no ([codigo] = status HTTP). Lo distingue de un fallo de red.
 * [yaNoExiste]: la ficha se eliminó (o no es del negocio); la tablet ya la olvidó y la lista la quita (hz:fee4d2f0:D1).
 */
class RechazoAlEditarCliente(
    val codigo: Int,
    mensaje: String,
    val yaNoExiste: Boolean = false,
    /** hz:e255fb63:D1: ya hay un contacto que esta persona no ve; ningún PIN de «editar» lo arregla y el texto es el del SERVIDOR. */
    val contactoOculto: Boolean = false,
) : Exception(mensaje)

/** hz:a3cf9914:D28: el 403 renovable de `customers:create` con candado. Sólo va del repositorio al ViewModel; la pantalla nunca lo ve. */
data object AltaPinOtraVez : Exception("Se necesita autorización")

/** hz:95925cb6:D3: el alta se mandó y no sabemos si quedó. Nunca «falló»: repetirla contesta lo que ya se hizo ([EnvioConLlave]). */
data object AltaSinConfirmar : Exception(
    "No se pudo confirmar si el cliente se guardó. Inténtalo otra vez: no se va a duplicar.",
)

@Singleton
class CustomersRepository @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val envio = EnvioConLlave(client)

    /** Seam de pruebas: apuntar a un MockWebServer. En producción es [ApiConstants.BASE_URL]. */
    @androidx.annotation.VisibleForTesting
    internal var baseUrl: String = ApiConstants.BASE_URL

    /**
     * Los clientes que esta tablet ya recibió del servidor, del negocio ACTIVO: la base de la búsqueda sin red
     * (`filtrarClientesLocal`). Sólo en memoria a propósito —son datos personales y esta función no los escribe a
     * disco— y con tope ([TOPE_GUARDADOS]).
     */
    private val guardados = LinkedHashMap<String, Customer>()
    private var negocioDeGuardados: String? = null

    /** hz:e255fb63:D1: quién estaba cuando llegó lo guardado, y si ya se vio que este SERVIDOR oculta contactos. */
    private var guardadosDe: String? = null
    private var seOcultanContactos = false

    /** Cuenta que sólo sube: cada búsqueda toma la suya al SALIR y cada edición al GUARDAR. */
    private var reloj = 0L

    /**
     * Por id, el [reloj] de su última edición: una búsqueda que salió antes trae el dato viejo y no lo pisa (D4). No se
     * borra al cambiar de sucursal: una búsqueda vieja puede llegar al volver (los ids no se repiten entre sucursales).
     */
    private val editadoEn = HashMap<String, Long>()

    /**
     * Por id, qué tan nuevo es su dato en [guardados]: la [salida] de la búsqueda que lo trajo, o el [reloj] del alta o la edición
     * que lo escribió. Una búsqueda completa sólo olvida lo que ya era así de viejo cuando ella salió (Codex r1 H5).
     */
    private val entroEn = HashMap<String, Long>()

    /**
     * Por id, desde cuándo se sabe que ya no existe: la [salida] de la búsqueda completa que la olvidó, o el [reloj] del 409 al editarla.
     * Una búsqueda que salió ANTES ni la guarda ni la pinta; una que salió DESPUÉS sí (si viene, sigue viva: p. ej. cambió de nombre).
     * Codex r1 H5 y r2 H5/H7.
     */
    private val olvidadoEn = HashMap<String, Long>()

    @Synchronized
    private fun tic(): Long = ++reloj

    /** Sólo la lista: para quien no pinta el total (selectores de cliente de reservas). */
    suspend fun fetchCustomers(search: String? = null, background: Boolean = false): Result<List<Customer>> =
        buscarClientes(search, background).map { it.clientes }

    /**
     * `GET /mobile/venues/:venueId/customers`. 🔴 El servidor lee `pageSize`: la app mandaba `limit`, recibía los 20 de
     * default y filtraba local — «Dany» era el #41 y nunca llegaba (Testarudo, 14-oct). [search] lo resuelve el servidor
     * sobre TODO el negocio (teléfono por dígitos, nombre sin acentos). Devuelve también cuántos cumplen en TODO el negocio
     * y si el servidor topó la búsqueda (auditoría A #10 y B3): antes ese total se tiraba.
     */
    suspend fun buscarClientes(search: String? = null, background: Boolean = false): Result<PaginaDeClientes> {
        val venueId = secureStorage.venueId ?: return Result.failure(Exception("No venue selected"))

        val salida = tic()
        val quienPregunto = secureStorage.userId
        return try {
            val url = "$baseUrl/mobile/venues/$venueId/customers".toHttpUrl().newBuilder()
                .addQueryParameter("pageSize", PAGE_SIZE.toString())
                .addQueryParameter("sortBy", "createdAt")
                .addQueryParameter("sortOrder", "desc")
                .apply { search?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("search", it) } }
                .build()
            // [background]: nadie la pidió con un toque (D3), así que un 403 no abre el PIN de gerente.
            val request = Request.Builder().url(url).get()
                .apply { if (background) header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER, "1") }
                .build()

            val (code, body) = withContext(Dispatchers.IO) {
                client.newCall(request).execute().use { response -> response.code to (response.body?.string() ?: "") }
            }

            if (code in 200..299) {
                val decoded = json.decodeFromString<CustomersResponse>(body)
                Log.d("👤", "Fetched ${decoded.data.size} of ${decoded.totalDelServidor ?: "?"} customers")
                // Lo que pidió la gerente y llega con la mesera ya adentro no se guarda: trae contactos que ella no ve.
                if (quienPregunto == secureStorage.userId) guardar(venueId, decoded.data, salida)
                val total = decoded.totalDelServidor
                if (decoded.meta?.searchCapped != true && total != null && decoded.data.size >= total) {
                    olvidarLosQueYaNoCumplen(venueId, search?.trim().orEmpty(), decoded.data.mapTo(HashSet()) { it.id }, salida)
                }
                val vigentes = synchronized(this) { decoded.data.filterNot { (olvidadoEn[it.id] ?: Long.MIN_VALUE) > salida } }
                Result.success(
                    PaginaDeClientes(
                        clientes = vigentes,
                        // Lo que no se pinta tampoco se cuenta: nunca «0 de 1» con la lista vacía (Codex r3 H8).
                        total = decoded.totalDelServidor?.let { (it - (decoded.data.size - vigentes.size)).coerceAtLeast(vigentes.size) },
                        busquedaTopada = decoded.meta?.searchCapped == true,
                    ),
                )
            } else {
                Log.e("👤", "Fetch customers failed: $code - $body")
                Result.failure(Exception("Error al cargar clientes ($code)"))
            }
        } catch (e: CancellationException) {
            // 🔴 Se relanza. Tragársela como `Result.failure` hacía que una búsqueda CANCELADA (el cajero siguió
            // tecleando) se leyera como un fallo y pintara la lista equivocada.
            throw e
        } catch (e: Exception) {
            Log.e("👤", "Fetch customers error: ${e.message}")
            Result.failure(e)
        }
    }

    /** Lo guardado del negocio ACTIVO; vacío si se cambió de sucursal desde la última respuesta. */
    @Synchronized
    fun clientesGuardados(): List<Customer> {
        val venueId = secureStorage.venueId ?: return emptyList()
        taparSiEntroOtraPersona()
        return if (venueId == negocioDeGuardados) guardados.values.toList() else emptyList()
    }

    /**
     * hz:e255fb63:D1: los guardados sobreviven al cambio de persona, y los pudo haber bajado quien sí ve los contactos. A quien no los ve se
     * le quitan (el nombre se queda, para buscar sin red). Sólo si este SERVIDOR oculta: con uno anterior nadie tiene `view-contact` en su
     * lista y taparlos sería quitarles algo que hoy ven.
     */
    private fun taparSiEntroOtraPersona() {
        val quien = secureStorage.userId
        if (!seOcultanContactos || quien == guardadosDe) return
        guardadosDe = quien
        if (RoleManager(secureStorage).hasVenuePermission(PERMISO_VER_CONTACTO)) return
        guardados.entries.forEach { (_, c) ->
            guardados[c.id] = c.copy(
                phone = null,
                email = null,
                contactoOculto = ContactoOculto(telefono = c.telefonoVisible != null, correo = c.correoVisible != null)
                    .takeIf { it.telefono || it.correo },
            )
        }
    }

    /** Lo que esta persona no ve de [id]; null = nada, o no se encontró su ficha. [nombre]: con qué buscarla si no está guardada. */
    suspend fun contactoOcultoDe(id: String, nombre: String?): ContactoOculto? {
        clientesGuardados().firstOrNull { it.id == id }?.let { return it.contactoOculto }
        if (nombre.isNullOrBlank()) return null
        return buscarClientes(nombre, background = true).getOrNull()?.clientes?.firstOrNull { it.id == id }?.contactoOculto
    }

    /**
     * [salida]: el [reloj] con que salió la petición; `null` = una edición (manda siempre; lleno, saca al más viejo).
     * Un alta manda 0: si su respuesta llega tarde, una edición del mismo cliente ya es más nueva.
     */
    @Synchronized
    private fun guardar(venueId: String, lista: List<Customer>, salida: Long?) {
        // Una respuesta que llega después de cambiar de sucursal no se mezcla con la sucursal nueva.
        if (venueId != secureStorage.venueId) return
        if (venueId != negocioDeGuardados) {
            guardados.clear()
            entroEn.clear()
            negocioDeGuardados = venueId
            guardadosDe = secureStorage.userId
        }
        if (lista.any { it.contactoOculto != null } || PERMISO_VER_CONTACTO in secureStorage.venuePermissions) seOcultanContactos = true
        taparSiEntroOtraPersona()
        lista.forEach { cliente ->
            if (salida != null && (editadoEn[cliente.id] ?: Long.MIN_VALUE) > salida) return@forEach
            if (salida != null && (olvidadoEn[cliente.id] ?: Long.MIN_VALUE) > salida) return@forEach
            if (!guardados.containsKey(cliente.id) && guardados.size >= TOPE_GUARDADOS) {
                if (salida != null) return@forEach
                entroEn.remove(guardados.keys.first())
                guardados.remove(guardados.keys.first()) // la edición entra; sale el más viejo (sigue el tope)
            }
            guardados[cliente.id] = cliente
            entroEn[cliente.id] = if (salida != null && salida > 0) salida else tic()
        }
    }

    /**
     * hz:fee4d2f0:D1: el servidor contestó TODOS los que cumplen [texto] (ni topado ni a medias) y uno guardado que también lo cumple
     * no vino: ya no existe para el negocio (se eliminó, se juntó con otra o cambió su nombre o teléfono). Se olvida, para que no salga
     * sin red ni en la lista instantánea mientras contesta el servidor. El filtro es la misma regla que el servidor
     * ([filtrarClientesLocal]); lo que entró después de que salió esta búsqueda (un alta, una edición) no se toca.
     */
    @Synchronized
    private fun olvidarLosQueYaNoCumplen(venueId: String, texto: String, recibidos: Set<String>, salida: Long) {
        if (venueId != secureStorage.venueId || venueId != negocioDeGuardados) return
        filtrarClientesLocal(guardados.values.toList(), texto)
            .filter { it.id !in recibidos && (entroEn[it.id] ?: Long.MAX_VALUE) < salida }
            .forEach { olvidar(it.id, desde = salida) }
    }

    /** [desde]: ver [olvidadoEn]. */
    @Synchronized
    private fun olvidar(id: String, desde: Long) {
        guardados.remove(id)
        entroEn.remove(id)
        olvidadoEn[id] = maxOf(olvidadoEn[id] ?: Long.MIN_VALUE, desde)
    }

    /**
     * @param autorizacion hz:a3cf9914:D28: la de un «Crear cliente» con candado. Con ella la petición sale con el sello de la
     *   apertura, su token y `LOCAL_ERROR` (el interceptor no abre su teclado) y el 403 se clasifica aquí. Sin ella, como siempre.
     */
    suspend fun createCustomer(request: CreateCustomerRequest, autorizacion: AutorizacionDeApertura? = null): Result<Customer> {
        val venueId = secureStorage.venueId ?: return Result.failure(Exception("No venue selected"))

        return try {
            val cuerpo = json.encodeToString(CreateCustomerRequest.serializer(), request)
            val desenlace = envio.post("$baseUrl/mobile/venues/$venueId/customers", cuerpo, confirma = { clienteCreado(it) != null }) {
                // hz:95925cb6:D3: la repetición también sale sólo con la sesión de quien tocó «Guardar».
                conSello(autorizacion?.sello ?: secureStorage.generacion)
                if (autorizacion != null) header(ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1")
                autorizacion?.token?.let { header(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER, it) }
            }
            when (desenlace) {
                EnvioConLlave.Desenlace.SinConfirmar -> Result.failure(AltaSinConfirmar)
                is EnvioConLlave.Desenlace.NuncaSalio ->
                    Result.failure(Exception("Sin conexión: para crear al cliente necesitas internet."))
                is EnvioConLlave.Desenlace.Respondio -> altaContestada(venueId, desenlace.codigo, desenlace.cuerpo, autorizacion != null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("👤", "Create customer error: ${e.message}")
            Result.failure(e)
        }
    }

    private fun clienteCreado(body: String): Customer? =
        runCatching { json.decodeFromString<CreateCustomerResponse>(body).customer }.getOrNull()

    private fun altaContestada(venueId: String, code: Int, body: String, conCandado: Boolean): Result<Customer> {
        if (code in 200..299) {
            val customer = clienteCreado(body) ?: return Result.failure(AltaSinConfirmar)
            Log.d("👤", "Customer created: ${customer.id}")
            guardar(venueId, listOf(customer), salida = 0L)
            return Result.success(customer)
        }
        Log.e("👤", "Create customer failed: $code")
        // Con candado el 403 no pasa por el teclado del interceptor: el renovable de ESTE permiso pide el PIN otra vez. Lo demás
        // (ya existe, plan, acceso) es el rojo del formulario, con el texto del SERVIDOR.
        return if (code == 403 && conCandado && RespuestaProhibida.esRenovable(body, PERMISO_CREAR)) {
            Result.failure(AltaPinOtraVez)
        } else {
            Result.failure(Exception(ServerErrorText.fromResponseBody(body, "Error al crear cliente")))
        }
    }

    /**
     * Editar cliente (26-oct-2026). Online-only: un fallo de red sale tal cual (el ViewModel lo dice como «Sin conexión»).
     * El servidor responde sólo los datos de contacto; se fusionan sobre [original] (lo que la tablet ya tenía: visitas,
     * gasto…) y eso se devuelve y se guarda para buscar sin red.
     * Va por el cliente compartido: si el servidor dice 403 con PIN de gerente prendido, `ForbiddenInterceptor` abre el
     * teclado y reintenta solo.
     */
    suspend fun updateCustomer(original: Customer, request: UpdateCustomerRequest): Result<Customer> {
        val venueId = secureStorage.venueId ?: return Result.failure(Exception("No hay sucursal activa"))
        return try {
            val requestBody = json.encodeToString(UpdateCustomerRequest.serializer(), request)
                .toRequestBody("application/json".toMediaType())
            val httpRequest = Request.Builder()
                .url("$baseUrl/mobile/venues/$venueId/customers/${original.id}")
                .put(requestBody)
                .build()

            val (code, body) = withContext(Dispatchers.IO) {
                client.newCall(httpRequest).execute().use { response -> response.code to (response.body?.string() ?: "") }
            }

            if (code in 200..299) {
                val contacto = json.decodeFromString<CreateCustomerResponse>(body).customer
                    ?: return Result.failure(Exception("Respuesta inválida del servidor"))
                val actualizado = original.copy(
                    firstName = contacto.firstName,
                    lastName = contacto.lastName,
                    phone = contacto.phone,
                    email = contacto.email,
                    // Lo recién guardado puede volver oculto: sin copiarlo se leería como «no tiene» y se volvería a pedir.
                    contactoOculto = contacto.contactoOculto,
                )
                Log.d("👤", "Customer updated: ${actualizado.id}")
                synchronized(this) {
                    guardar(venueId, listOf(actualizado), salida = null)
                    editadoEn[actualizado.id] = tic()
                }
                Result.success(actualizado)
            } else {
                Log.e("👤", "Update customer failed: $code - $body")
                val yaNoExiste = code == 404 || codigoDelServidor(body) == CLIENTE_ELIMINADO
                if (yaNoExiste) olvidar(original.id, desde = tic())
                Result.failure(RechazoAlEditarCliente(code, errorAlEditar(code, body), yaNoExiste,
                    contactoOculto = codigoDelServidor(body) == RespuestaProhibida.CONTACTO_OCULTO))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("👤", "Update customer error: ${e.message}")
            Result.failure(e)
        }
    }

    /** Por CÓDIGO del servidor, no por su texto en inglés (Codex r1 #6). */
    internal fun errorAlEditar(code: Int, body: String): String {
        val error = runCatching { json.decodeFromString<ErrorDelServidor>(body) }.getOrNull()
        // Un 400 de validación ya trae el motivo en español: «Error de validación: email: El correo no es válido».
        val motivo = error?.message?.takeIf { it.startsWith("Error de validación:") }?.substringAfterLast(": ")
        return when {
            error?.code == CLIENTE_ELIMINADO -> "Este cliente fue eliminado."
            error?.code == "CUSTOMER_PHONE_TAKEN" -> "Ese teléfono ya es de otro cliente."
            error?.code == "CUSTOMER_EMAIL_TAKEN" -> "Ese correo ya es de otro cliente."
            code == 400 && !motivo.isNullOrBlank() -> motivo
            error?.code == RespuestaProhibida.CONTACTO_OCULTO && !error.message.isNullOrBlank() -> error.message
            code == 403 -> "No tienes permiso para editar clientes."
            code == 404 -> "Este cliente ya no existe en el negocio."
            else -> "No se pudo guardar el cliente. Intenta de nuevo."
        }
    }

    private fun codigoDelServidor(body: String): String? =
        runCatching { json.decodeFromString<ErrorDelServidor>(body) }.getOrNull()?.code

    @kotlinx.serialization.Serializable
    private data class ErrorDelServidor(val code: String? = null, val message: String? = null)

    companion object {
        /** El permiso de dar de alta un cliente (`mobile.routes.ts`, `checkPermission('customers:create')`). */
        const val PERMISO_CREAR = "customers:create"

        /** Ver el teléfono y el correo de los clientes (hz:e255fb63:D1). Lo decide el SERVIDOR; aquí sólo tapa lo ya guardado. */
        const val PERMISO_VER_CONTACTO = "customers:view-contact"

        /** 409 del SERVIDOR al tocar una ficha que el dueño eliminó en el panel (hz:575c6f3a:D1). */
        const val CLIENTE_ELIMINADO = "CUSTOMER_DELETED"

        /** Lo que pide cada búsqueda. El servidor topa en 100. */
        const val PAGE_SIZE = 50

        /** Tope de lo guardado en memoria para buscar sin red. */
        const val TOPE_GUARDADOS = 500
    }
}
