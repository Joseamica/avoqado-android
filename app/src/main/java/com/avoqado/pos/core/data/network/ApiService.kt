package com.avoqado.pos.core.data.network

import com.avoqado.pos.auth.data.model.LoginRequest
import com.avoqado.pos.auth.data.model.LoginResponse
import com.avoqado.pos.auth.data.model.RefreshRequest
import com.avoqado.pos.auth.data.model.RefreshResponse
import com.avoqado.pos.printing.routing.GatewayHeartbeatRequest
import com.avoqado.pos.printing.routing.GatewayHeartbeatResponse
import com.avoqado.pos.printing.routing.PrintConfigResponse
import com.avoqado.pos.printing.routing.SyncPrintJobsRequest
import com.avoqado.pos.printing.routing.SyncPrintJobsResponse
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.HTTP
import retrofit2.http.Headers
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query

interface ApiService {
    @retrofit2.http.Headers("X-Avoqado-Background: 1")
    @retrofit2.http.POST("mobile/venues/{venueId}/sync/intents")
    fun syncIntentsAdmittedQ16(@retrofit2.http.Path("venueId") venueId: String,
        @retrofit2.http.Body body: com.avoqado.pos.core.data.sync.SyncIntentsRequest,
        @retrofit2.http.Tag priceAdmissionQ16: Any? = null,
        /** D80: la sesión de la pasada que lo manda; `AuthInterceptor` no lo deja salir con la de otra persona. */
        @retrofit2.http.Tag sello: SelloDePeticion? = null): retrofit2.Call<com.avoqado.pos.core.data.sync.SyncIntentsResponse>

    /** Readonly: never runs the reducer or creates an order. */
    @retrofit2.http.Headers("X-Avoqado-Background: 1")
    @retrofit2.http.POST("mobile/venues/{venueId}/sync/recovery")
    suspend fun recoverSyncQ16(@retrofit2.http.Path("venueId") venueId: String,
        @retrofit2.http.Body body: kotlinx.serialization.json.JsonObject,
        @retrofit2.http.Tag sello: SelloDePeticion? = null): kotlinx.serialization.json.JsonObject


    // MARK: - Auth

    /** hz:23ae0a89:D3: el encabezado dice que esta app sabe preguntar a qué sucursal entrar; el SERVIDOR anterior lo ignora. */
    @Headers("X-Puede-Elegir-Sucursal: 1")
    @POST("mobile/auth/login")
    suspend fun login(@Body request: LoginRequest): LoginResponse

    /** hz:6bfcd3a1:D1 — Entrar con Google en el POS. */
    @retrofit2.http.GET("mobile/auth/google/config")
    suspend fun configDeGoogle(): com.avoqado.pos.auth.data.model.GoogleConfigResponse

    @Headers("X-Puede-Elegir-Sucursal: 1")
    @POST("mobile/auth/google")
    suspend fun loginWithGoogleState(@Body request: com.avoqado.pos.auth.data.model.GoogleStateRequest): LoginResponse

    @Headers("X-Puede-Elegir-Sucursal: 1")
    @POST("mobile/auth/google")
    suspend fun loginWithGoogleCode(@Body request: com.avoqado.pos.auth.data.model.GoogleCodeRequest): LoginResponse

    @POST("mobile/auth/refresh")
    suspend fun refreshToken(@Body request: RefreshRequest): RefreshResponse

    /** hz:23ae0a89:D3: la misma renovación, para terminar de entrar a la sucursal elegida. Su 403 lo dice la pregunta, no el aviso global. */
    @Headers("X-Puede-Elegir-Sucursal: 1", "X-Avoqado-Local-Error: 1")
    @POST("mobile/auth/refresh")
    suspend fun entrarALaSucursal(@Body request: RefreshRequest): RefreshResponse

    /** hz:4e87da3e:D7 · «Cerrar sesión»: el SERVIDOR cierra la sesión de esta llave (siempre contesta 200; sin red no pasa nada). */
    @POST("mobile/auth/logout")
    suspend fun cerrarSesionEnElServidor(@Body request: com.avoqado.pos.auth.data.model.CerrarSesionRequest)

    /** «¿Olvidaste tu contraseña?»: el servidor manda el enlace por correo y contesta igual exista o no la cuenta. */
    @POST("mobile/auth/request-reset")
    suspend fun pedirRestablecerContrasena(@Body request: com.avoqado.pos.auth.data.model.RestablecerContrasenaRequest)

    /**
     * Cambiar de usuario con PIN, sin cerrar sesión (Más → Cambiar usuario).
     *
     * 🔑 Devuelve `LoginResponse` a propósito: el servidor responde con LA MISMA forma que el
     * login («es como un logout login pero con pin»), así que aquí no hace falta un DTO nuevo ni
     * un segundo camino de guardado — y son justamente esos segundos caminos los que se quedan
     * con los permisos viejos.
     *
     * hz:45c542ef:D4: se rinde rápido ([RendirseRapido]) porque sin respuesta la caja deja entrar a quien ya conoce: con el SERVIDOR mudo, quien
     * sigue no espera 15 s para nada.
     */
    @Headers("${RendirseRapido.HEADER}: 1")
    @POST("mobile/venues/{venueId}/auth/switch-user")
    suspend fun switchUser(
        @Path("venueId") venueId: String,
        @Body request: com.avoqado.pos.auth.data.model.SwitchUserRequest,
    ): LoginResponse

    /** hz:45c542ef:D4: de quienes entran aquí sin internet, los que siguen vigentes, con sus permisos de hoy (a lo más 50 por petición). */
    @Headers("X-Avoqado-Local-Error: 1")
    @POST("mobile/venues/{venueId}/auth/relevo/vigentes")
    suspend fun relevoVigentes(
        @Path("venueId") venueId: String,
        @Body request: com.avoqado.pos.auth.data.model.RelevoVigentesRequest,
    ): com.avoqado.pos.auth.data.model.RelevoVigentesResponse

    /**
     * Bloqueo de pantalla con PIN (hz:5e806e4b): destapar. 200 `UNLOCKED` (la titular) o `SWITCHED` (otra persona, con la forma de
     * `switch-user`); 422 `PIN_INCORRECTO`. El 403 lo dice el candado, no el aviso global.
     */
    @Headers("X-Avoqado-Local-Error: 1", "${RendirseRapido.HEADER}: 1")
    @POST("mobile/venues/{venueId}/auth/screen-unlock")
    suspend fun screenUnlock(
        @Path("venueId") venueId: String,
        @Body request: com.avoqado.pos.auth.data.model.ScreenUnlockRequest,
    ): com.avoqado.pos.auth.data.model.ScreenUnlockResponse

    /** Bloqueo de pantalla (hz:5e806e4b): aprender el PIN de quien tiene la sesión. 200 `{pinVersion}` o 422. */
    @Headers("X-Avoqado-Local-Error: 1")
    @POST("mobile/venues/{venueId}/auth/screen-lock/learn")
    suspend fun screenLockLearn(
        @Path("venueId") venueId: String,
        @Body request: com.avoqado.pos.auth.data.model.AprenderPinRequest,
    ): com.avoqado.pos.auth.data.model.AprenderPinResponse

    // MARK: - Tarjeta digital del cliente

    /**
     * Resuelve el QR de la tarjeta de un cliente escaneada en la caja.
     *
     * 🔴 POST y no GET a propósito: el código del QR es un secreto, y en una URL
     * quedaría escrito en los registros del servidor y del proxy.
     */
    @POST("tpv/venues/{venueId}/wallet/scan")
    suspend fun scanWalletPass(
        @Path("venueId") venueId: String,
        @Body request: com.avoqado.pos.loyalty.data.WalletScanRequest,
    ): com.avoqado.pos.loyalty.data.WalletScanResponse

    /** hz:797e1cc9:D2: lo mismo que el escaneo, de una clienta que la caja ya eligió por nombre (sin su nombre: la caja lo tiene). */
    @GET("mobile/venues/{venueId}/customers/{customerId}/stamp-card/checkout")
    suspend fun tarjetaParaCobrar(
        @Path("venueId") venueId: String,
        @Path("customerId") customerId: String,
        @Query("acceptsComboRewards") acceptsComboRewards: Boolean,
    ): com.avoqado.pos.loyalty.data.WalletScanResponse

    // MARK: - Products

    @GET("dashboard/venues/{venueId}/products")
    suspend fun getProducts(@Path("venueId") venueId: String): Any // TODO: typed response

    // MARK: - Discounts

    @GET("dashboard/venues/{venueId}/discounts")
    suspend fun getDiscounts(@Path("venueId") venueId: String): Any // TODO: typed response

    // MARK: - TPV Settings

    @GET("mobile/venues/{venueId}/tpv-settings")
    suspend fun getTpvSettings(@Path("venueId") venueId: String): Any // TODO: typed response

    // MARK: - Orders

    @POST("mobile/venues/{venueId}/orders")
    suspend fun createOrder(
        @Path("venueId") venueId: String,
        @Body request: Any, // TODO: typed request
    ): Any // TODO: typed response

    // MARK: - Area Tickets v7

    @Headers("X-Avoqado-Local-Error: 1")
    @GET("mobile/venues/{venueId}/area-ticket-settings")
    suspend fun getAreaTicketSettings(
        @Path("venueId") venueId: String,
    ): com.avoqado.pos.areatickets.data.AreaTicketEnvelope<com.avoqado.pos.areatickets.data.AreaTicketSettingsData>

    /**
     * D3: el aparato guarda SU papel en los vales (el servidor lo busca por el `x-device-id`). El cuerpo va como objeto a
     * mano: el servidor rechaza cualquier llave de más y el `Json` compartido manda los nulos (`explicitNulls`).
     */
    /** D2: «Manda comanda a cocina» del área que este aparato emite (body `{ sendsComanda }`). */
    @Headers("X-Avoqado-Local-Error: 1")
    @PUT("mobile/venues/{venueId}/fulfillment-areas/{areaId}/comanda")
    suspend fun setAreaComanda(
        @Path("venueId") venueId: String,
        @Path("areaId") areaId: String,
        @Body body: kotlinx.serialization.json.JsonObject,
        /** La sesión de quien tocó (Codex r2 #4): si entró otra persona antes de salir, el interceptor no la manda. */
        @retrofit2.http.Tag sello: SelloDePeticion? = null,
    ): com.avoqado.pos.areatickets.data.AreaTicketEnvelope<com.avoqado.pos.areatickets.data.AreaTicketSettingsData>

    @Headers("X-Avoqado-Local-Error: 1")
    @PUT("mobile/venues/{venueId}/terminals/{terminalId}/area-role")
    suspend fun setAreaTicketRole(
        @Path("venueId") venueId: String,
        @Path("terminalId") terminalId: String,
        @Body body: kotlinx.serialization.json.JsonObject,
    ): com.avoqado.pos.areatickets.data.AreaTicketEnvelope<com.avoqado.pos.areatickets.data.AreaTicketSettingsData>

    @Headers("X-Avoqado-Local-Error: 1")
    @GET("mobile/venues/{venueId}/scale-settings")
    suspend fun getScaleSettings(
        @Path("venueId") venueId: String,
    ): com.avoqado.pos.areatickets.data.AreaTicketEnvelope<com.avoqado.pos.areatickets.data.ScaleIntegrationSettings>

    @Headers("X-Avoqado-Local-Error: 1")
    @POST("mobile/venues/{venueId}/scans/resolve")
    suspend fun resolveAreaTicketScan(
        @Path("venueId") venueId: String,
        @Body request: com.avoqado.pos.areatickets.data.ScanRequest,
    ): com.avoqado.pos.areatickets.data.AreaTicketEnvelope<com.avoqado.pos.areatickets.data.AreaTicketScanData>

    @Headers("X-Avoqado-Local-Error: 1")
    @POST("mobile/venues/{venueId}/area-ticket-checkouts")
    suspend fun createAreaTicketCheckout(
        @Path("venueId") venueId: String,
        @Body request: com.avoqado.pos.areatickets.data.IdempotentRequest,
    ): com.avoqado.pos.areatickets.data.AreaTicketEnvelope<com.avoqado.pos.areatickets.data.CheckoutData>

    @Headers("X-Avoqado-Local-Error: 1")
    @POST("mobile/venues/{venueId}/area-ticket-checkouts/{sessionId}/tickets")
    suspend fun addAreaTicketToCheckout(
        @Path("venueId") venueId: String,
        @Path("sessionId") sessionId: String,
        @Body request: com.avoqado.pos.areatickets.data.AddTicketRequest,
    ): com.avoqado.pos.areatickets.data.AreaTicketEnvelope<com.avoqado.pos.areatickets.data.CheckoutData>

    @Headers("X-Avoqado-Local-Error: 1")
    @HTTP(
        method = "DELETE",
        path = "mobile/venues/{venueId}/area-ticket-checkouts/{sessionId}/tickets/{ticketId}",
        hasBody = true,
    )
    suspend fun removeAreaTicketFromCheckout(
        @Path("venueId") venueId: String,
        @Path("sessionId") sessionId: String,
        @Path("ticketId") ticketId: String,
        @Body request: com.avoqado.pos.areatickets.data.IdempotentRequest,
    ): com.avoqado.pos.areatickets.data.AreaTicketEnvelope<com.avoqado.pos.areatickets.data.CheckoutData>

    /** hz:310453f8:D2: deja N piezas en un renglón del vale (0 = quitarlo) sin llevarse el vale completo. */
    @Headers("X-Avoqado-Local-Error: 1")
    @PATCH("mobile/venues/{venueId}/area-ticket-checkouts/{sessionId}/tickets/{ticketId}/lines/{lineId}")
    suspend fun setAreaTicketLineQuantity(
        @Path("venueId") venueId: String,
        @Path("sessionId") sessionId: String,
        @Path("ticketId") ticketId: String,
        @Path("lineId") lineId: String,
        @Body request: com.avoqado.pos.areatickets.data.PiezasDelRenglonRequest,
    ): com.avoqado.pos.areatickets.data.AreaTicketEnvelope<com.avoqado.pos.areatickets.data.CheckoutData>

    @Headers("X-Avoqado-Local-Error: 1")
    @POST("mobile/venues/{venueId}/area-ticket-checkouts/{sessionId}/materialize-order")
    suspend fun materializeAreaTicketCheckout(
        @Path("venueId") venueId: String,
        @Path("sessionId") sessionId: String,
        @Body request: com.avoqado.pos.areatickets.data.MaterializeCheckoutRequest,
    ): com.avoqado.pos.areatickets.data.AreaTicketEnvelope<com.avoqado.pos.areatickets.data.CheckoutData>

    @Headers("X-Avoqado-Local-Error: 1")
    @POST("mobile/venues/{venueId}/area-ticket-checkouts/{sessionId}/heartbeat")
    suspend fun heartbeatAreaTicketCheckout(
        @Path("venueId") venueId: String,
        @Path("sessionId") sessionId: String,
        @Body request: com.avoqado.pos.areatickets.data.IdempotentRequest,
    ): com.avoqado.pos.areatickets.data.AreaTicketEnvelope<com.avoqado.pos.areatickets.data.CheckoutData>

    @Headers("X-Avoqado-Local-Error: 1")
    @GET("mobile/venues/{venueId}/area-ticket-checkouts/{sessionId}")
    suspend fun getAreaTicketCheckout(
        @Path("venueId") venueId: String,
        @Path("sessionId") sessionId: String,
    ): com.avoqado.pos.areatickets.data.AreaTicketEnvelope<com.avoqado.pos.areatickets.data.CheckoutData>

    @Headers("X-Avoqado-Local-Error: 1")
    @POST("mobile/venues/{venueId}/area-ticket-checkouts/{sessionId}/cancel")
    suspend fun cancelAreaTicketCheckout(
        @Path("venueId") venueId: String,
        @Path("sessionId") sessionId: String,
        @Body request: com.avoqado.pos.areatickets.data.IdempotentRequest,
    ): com.avoqado.pos.areatickets.data.AreaTicketEnvelope<com.avoqado.pos.areatickets.data.CheckoutData>

    @Headers("X-Avoqado-Local-Error: 1")
    @POST("mobile/venues/{venueId}/area-tickets")
    suspend fun issueAreaTicket(
        @Path("venueId") venueId: String,
        @Body request: com.avoqado.pos.areatickets.data.IssueAreaTicketRequest,
    ): com.avoqado.pos.areatickets.data.AreaTicketEnvelope<com.avoqado.pos.areatickets.data.IssuedTicketData>

    @Headers("X-Avoqado-Local-Error: 1")
    @POST("mobile/venues/{venueId}/area-tickets/{ticketId}/print-attempts")
    suspend fun recordAreaTicketPrintAttempt(
        @Path("venueId") venueId: String,
        @Path("ticketId") ticketId: String,
        @Body request: com.avoqado.pos.areatickets.data.PrintAttemptRequest,
    ): com.avoqado.pos.areatickets.data.AreaTicketEnvelope<kotlinx.serialization.json.JsonObject>

    @Headers("X-Avoqado-Local-Error: 1")
    @GET("mobile/venues/{venueId}/area-ticket-fulfillment/pending")
    suspend fun getPendingAreaTicketFulfillment(
        @Path("venueId") venueId: String,
        @Query("cursor") cursor: String? = null,
        @Query("limit") limit: Int = 50,
    ): com.avoqado.pos.areatickets.data.AreaTicketEnvelope<com.avoqado.pos.areatickets.data.PendingFulfillmentData>

    @Headers("X-Avoqado-Local-Error: 1")
    @POST("mobile/venues/{venueId}/area-ticket-fulfillment/resolve")
    suspend fun resolveAreaTicketFulfillment(
        @Path("venueId") venueId: String,
        @Body request: com.avoqado.pos.areatickets.data.ScanRequest,
    ): com.avoqado.pos.areatickets.data.AreaTicketEnvelope<com.avoqado.pos.areatickets.data.DeliveryResolutionData>

    @Headers("X-Avoqado-Local-Error: 1")
    @POST("mobile/venues/{venueId}/area-tickets/{ticketId}/fulfill")
    suspend fun fulfillAreaTicket(
        @Path("venueId") venueId: String,
        @Path("ticketId") ticketId: String,
        @Body request: com.avoqado.pos.areatickets.data.FulfillAreaTicketRequest,
    ): com.avoqado.pos.areatickets.data.AreaTicketEnvelope<com.avoqado.pos.areatickets.data.AreaTicketFulfillmentResult>

    // MARK: - Print Stations (PRINT_STATIONS)

    /** Nadie la pide: se baja sola antes de imprimir y, si no llega, sale con la guardada. De fondo: un 403 no abre el PIN (hz:7f6c365e:D4). */
    @Headers("${com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER}: 1")
    @GET("mobile/venues/{venueId}/print-config")
    suspend fun getPrintConfig(@Path("venueId") venueId: String): PrintConfigResponse

    /**
     * D6 de Flautas (opción B): las pantallas de cocina del negocio que NO están conectadas a internet, decidido por el
     * servidor (`kitchenDisplayStations.ts` → `pantallasDesconectadas`). Va como petición de FONDO (Codex r6 #3): un 403 (sin
     * `orders:read`) no abre el diálogo global ni pide PIN en cada sondeo.
     */
    @Headers("${com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER}: 1")
    @GET("mobile/venues/{venueId}/kds/pantallas-desconectadas")
    suspend fun pantallasDesconectadas(
        @Path("venueId") venueId: String,
    ): com.avoqado.pos.kds.data.PantallasDesconectadasResponse

    /** De FONDO (hz:2eb4740a:D9): la caja lo manda sola tras cada comanda; un 403 no abre «No tienes permiso» ni pide PIN. */
    @Headers("${com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER}: 1")
    @POST("mobile/venues/{venueId}/print-jobs/sync")
    suspend fun syncPrintJobs(
        @Path("venueId") venueId: String,
        @Body request: SyncPrintJobsRequest,
    ): SyncPrintJobsResponse // { success, data: { upserted, errors, newlyFailed, registered } }

    /** hz:ffa5d034:D3: la lista completa de comandas que este aparato debe. De FONDO: un 403 no abre el diálogo ni pide PIN, y su 500 no
     * pone toda la caja «Sin conexión». */
    @Headers("${com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER}: 1")
    @PUT("mobile/venues/{venueId}/kitchen-pending")
    suspend fun reportarComandasPendientes(
        @Path("venueId") venueId: String,
        @Body request: com.avoqado.pos.printing.routing.ComandasPendientesRequest,
        @retrofit2.http.Tag cola: com.avoqado.pos.core.data.network.ColaConReloj = com.avoqado.pos.core.data.network.ColaConReloj,
    ): com.avoqado.pos.printing.routing.ComandasPendientesResponse

    /** La tablet encontró una impresora de red en otra dirección (DHCP) o aprendió su identidad. */
    @POST("mobile/venues/{venueId}/printers/{printerId}/observed")
    suspend fun reportarImpresoraObservada(
        @Path("venueId") venueId: String,
        @Path("printerId") printerId: String,
        @Body request: com.avoqado.pos.printing.routing.ImpresoraObservadaRequest,
    ): com.avoqado.pos.printing.routing.ImpresoraObservadaResponse

    @POST("mobile/venues/{venueId}/print-gateway/heartbeat")
    suspend fun gatewayHeartbeat(
        @Path("venueId") venueId: String,
        @Body request: GatewayHeartbeatRequest,
    ): GatewayHeartbeatResponse

    // MARK: - Time Clock

    @POST("mobile/venues/{venueId}/time-clock/identify")
    suspend fun identifyStaff(
        @Path("venueId") venueId: String,
        @Body request: Any,
    ): Any

    // MARK: - Device Registration

    @POST("mobile/venues/{venueId}/devices/register")
    suspend fun registerDevice(
        @Path("venueId") venueId: String,
        @Body request: Any,
    ): Any

    @POST("mobile/venues/{venueId}/devices/unregister")
    suspend fun unregisterDevice(
        @Path("venueId") venueId: String,
        @Body request: Any,
    ): Any

    // MARK: - Offline-first sync (Corte B/D)

    // hz:ffa5d034:D6: la pregunta sola el reintento de comandas, así que un 403 no abre el PIN de gerente.
    @Headers("X-Avoqado-Background: 1")
    @POST("mobile/venues/{venueId}/comandas/canceladas")
    suspend fun comandasCanceladas(
        @Path("venueId") venueId: String,
        @Body request: com.avoqado.pos.printing.data.ComandasCanceladasRequest,
    ): com.avoqado.pos.printing.data.ComandasCanceladasResponse

    // Corre sola al reconectar: su rechazo va a cuarentena, no a un diálogo
    // encima de la pantalla del mesero.
    @Headers("X-Avoqado-Background: 1")
    @POST("mobile/venues/{venueId}/sync/intents")
    suspend fun syncIntents(
        @Path("venueId") venueId: String,
        @Body request: com.avoqado.pos.core.data.sync.SyncIntentsRequest,
        /** D80: la sesión de la pasada que lo manda; `AuthInterceptor` no lo deja salir con la de otra persona. */
        @retrofit2.http.Tag sello: SelloDePeticion? = null,
    ): com.avoqado.pos.core.data.sync.SyncIntentsResponse

    // MARK: - Table Service (TABLE_SERVICE, PRO)

    @GET("mobile/venues/{venueId}/tables")
    suspend fun getTables(
        @Path("venueId") venueId: String,
        // Como en [getMenus]: "1" = de fondo.
        @retrofit2.http.Header(ForbiddenInterceptor.BACKGROUND_HEADER) enFondo: String? = null,
    ): com.avoqado.pos.tables.data.TablesResponse

    /** Plano en el POS (spec 2026-10-09 §3.2): la pregunta barata de cada 10 s. 404 = servidor viejo. */
    @GET("mobile/venues/{venueId}/tables/version")
    suspend fun getTablesVersion(@Path("venueId") venueId: String): com.avoqado.pos.tables.data.TablesVersionResponse

    /** Plano en el POS: áreas + elementos activos (las mesas viajan en /tables). */
    @GET("mobile/venues/{venueId}/floor-plan")
    suspend fun getFloorPlan(@Path("venueId") venueId: String): com.avoqado.pos.tables.data.FloorPlanResponse

    /** D12: plazo corto y directo a la apertura sin red si nadie contesta (`RendirseRapido`); antes congelaba ~35 s. */
    @Headers("${RendirseRapido.HEADER}: 1")
    @POST("mobile/venues/{venueId}/tables/{tableId}/open")
    suspend fun openTable(
        @Path("venueId") venueId: String,
        @Path("tableId") tableId: String,
        @Body request: com.avoqado.pos.tables.data.OpenTableRequest,
    ): com.avoqado.pos.tables.data.OpenTableResponse

    /** Cuenta con nombre: el SERVIDOR crea fichas de barra hasta tener libres (TABLE_SERVICE + tables:update). */
    @Headers("${RendirseRapido.HEADER}: 1") // como abrir mesa (D12): sin respuesta, rápido al aviso sin red
    @POST("mobile/venues/{venueId}/tab-slots/ensure")
    suspend fun ensureTabSlots(@Path("venueId") venueId: String): com.avoqado.pos.tables.data.SimpleSuccessResponse

    /**
     * Permisos 4e-5 (hz:1c2e2347:D7): las mismas fichas con el PIN del gerente. SIN la marca de rendirse rápido, como
     * [cancelOrderEsperando]: no hay cola que la rescate y con el plazo corto diría «no se pudo» de una que sí entró. Su 403 vuelve como
     * respuesta.
     */
    @Headers("${ForbiddenInterceptor.LOCAL_ERROR_HEADER}: 1")
    @POST("mobile/venues/{venueId}/tab-slots/ensure")
    suspend fun ensureTabSlotsEsperando(
        @Path("venueId") venueId: String,
        @Body request: com.avoqado.pos.tables.data.EnsureTabSlotsRequest,
        @retrofit2.http.Tag sello: SelloDePeticion,
    ): com.avoqado.pos.tables.data.SimpleSuccessResponse

    @POST("mobile/venues/{venueId}/tables/{tableId}/clear")
    suspend fun clearTable(
        @Path("venueId") venueId: String,
        @Path("tableId") tableId: String,
    ): com.avoqado.pos.tables.data.SimpleSuccessResponse

    // Full check for the table panel: items with modifiers, course and
    // createdAt (== send time), ordered by createdAt. Headers: `conPagadosAlLlegar`.
    @Headers("x-online-orders-al-llegar: 1", "x-online-orders-pagados-al-llegar: 1")
    @GET("mobile/venues/{venueId}/orders/{orderId}")
    suspend fun getOrderDetail(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
    ): com.avoqado.pos.tables.data.OrderDetailResponse

    // La misma cuenta, pedida sola por el plano (¿ya se cobró?): nadie la pidió, así que un 403 no abre el PIN de gerente.
    @Headers("X-Avoqado-Background: 1", "x-online-orders-al-llegar: 1", "x-online-orders-pagados-al-llegar: 1")
    @GET("mobile/venues/{venueId}/orders/{orderId}")
    suspend fun getOrderDetailEnSegundoPlano(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
    ): com.avoqado.pos.tables.data.OrderDetailResponse

    @POST("mobile/venues/{venueId}/orders/{orderId}/items")
    suspend fun addOrderItems(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Body request: com.avoqado.pos.tables.data.AddItemsRequest,
    ): com.avoqado.pos.tables.data.AddItemsResponse

    @POST("mobile/venues/{venueId}/orders/{orderId}/pay")
    suspend fun payOrderCash(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Body request: com.avoqado.pos.tables.data.PayCashRequest,
    ): com.avoqado.pos.tables.data.SimpleSuccessResponse

    // "Mover" (TABLE_SERVICE) — moves the OPEN check to another table.
    @POST("mobile/venues/{venueId}/orders/{orderId}/move")
    suspend fun moveOrder(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Body request: com.avoqado.pos.tables.data.MoveOrderRequest,
    ): com.avoqado.pos.tables.data.SimpleSuccessResponse

    // "Asignar" (TABLE_SERVICE) — reassigns the OPEN check to another waiter.
    @Headers("${RendirseRapido.HEADER}: 1") // hz:95925cb6:D16: sin respuesta, rápido a la cola (en lote, las demás ni esperan)
    @POST("mobile/venues/{venueId}/orders/{orderId}/assign")
    suspend fun assignOrder(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Body request: com.avoqado.pos.tables.data.AssignOrderRequest,
    ): com.avoqado.pos.tables.data.SimpleSuccessResponse

    // Menús por horario: cuál aplica ahora + categorías de cada uno.
    @GET("mobile/venues/{venueId}/menus")
    suspend fun getMenus(
        @Path("venueId") venueId: String,
        // null = no se manda; "1" = petición de fondo (un 403 no abre el aviso global de permisos).
        @retrofit2.http.Header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER) enFondo: String? = null,
    ): com.avoqado.pos.tables.data.MenusResponse

    // Cobros por servicio (TABLE_SERVICE): catálogo del venue.
    @GET("mobile/venues/{venueId}/service-charges")
    suspend fun getServiceCharges(
        @Path("venueId") venueId: String,
        // Como en [getMenus]: "1" = de fondo.
        @retrofit2.http.Header(ForbiddenInterceptor.BACKGROUND_HEADER) enFondo: String? = null,
    ): com.avoqado.pos.tables.data.ServiceChargesResponse

    // Aplica un cobro por servicio a la cuenta (SUMA al total).
    @POST("mobile/venues/{venueId}/orders/{orderId}/service-charges")
    suspend fun applyServiceCharge(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Body request: com.avoqado.pos.tables.data.ApplyServiceChargeRequest,
        /** Permisos 4e-5 (hz:1c2e2347:D7): con el PIN del gerente, como en [cancelOrderEsperando]. null = no viaja. */
        @retrofit2.http.Header(ForbiddenInterceptor.LOCAL_ERROR_HEADER) errorLocal: String? = null,
        @retrofit2.http.Tag sello: SelloDePeticion? = null,
    ): com.avoqado.pos.tables.data.SimpleSuccessResponse

    // Quita un cobro por servicio aplicado.
    @retrofit2.http.DELETE("mobile/venues/{venueId}/orders/{orderId}/service-charges/{orderServiceChargeId}")
    suspend fun removeServiceCharge(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Path("orderServiceChargeId") orderServiceChargeId: String,
    ): com.avoqado.pos.tables.data.SimpleSuccessResponse

    // Recompensas (LOYALTY_PROGRAM): saldo de puntos del cliente del cheque.
    @GET("mobile/venues/{venueId}/customers/{customerId}/loyalty")
    suspend fun getCustomerLoyalty(
        @Path("venueId") venueId: String,
        @Path("customerId") customerId: String,
        @Query("orderId") orderId: String? = null,
    ): com.avoqado.pos.tables.data.CustomerLoyaltyResponse

    // Canjea puntos como descuento en la cuenta abierta (una sola transacción).
    @POST("mobile/venues/{venueId}/orders/{orderId}/loyalty/redeem")
    suspend fun redeemLoyaltyPoints(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Body request: com.avoqado.pos.tables.data.RedeemPointsRequest,
    ): com.avoqado.pos.tables.data.RedeemPointsResponse

    // "Fusionar cuentas": vuelca sourceOrderId en esta cuenta (inverso de dividir).
    @POST("mobile/venues/{venueId}/orders/{orderId}/merge")
    suspend fun mergeOrders(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Body request: com.avoqado.pos.tables.data.MergeOrdersRequest,
    ): com.avoqado.pos.tables.data.SimpleSuccessResponse

    // "Dividir por puesto": un cheque por asiento, en una sola transacción.
    @POST("mobile/venues/{venueId}/orders/{orderId}/split-by-seat")
    suspend fun splitOrderBySeat(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
    ): com.avoqado.pos.tables.data.SimpleSuccessResponse

    // Separar artículos en una cuenta NUEVA de la misma mesa (TABLE_SERVICE).
    @Headers("${RendirseRapido.HEADER}: 1") // hz:14c40593:D4: sin respuesta, rápido a la cola con la misma llave
    @POST("mobile/venues/{venueId}/orders/{orderId}/split")
    suspend fun splitOrder(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Body request: com.avoqado.pos.tables.data.SplitOrderRequest,
    ): com.avoqado.pos.tables.data.SplitOrderResponse

    // Descuentos de orden en el cheque (TABLE_SERVICE).
    @POST("mobile/venues/{venueId}/orders/{orderId}/discounts")
    suspend fun applyOrderDiscount(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Body request: com.avoqado.pos.tables.data.ApplyOrderDiscountRequest,
    ): com.avoqado.pos.tables.data.SimpleSuccessResponse

    // hz:9520ac8a:D2: el cupón (por su código) en la cuenta de MESAS. Sólo en línea: el SERVIDOR lo valida y aparta su uso.
    @POST("mobile/venues/{venueId}/orders/{orderId}/discounts/coupon")
    suspend fun applyOrderCoupon(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Body request: com.avoqado.pos.tables.data.ApplyOrderCouponRequest,
    ): com.avoqado.pos.tables.data.SimpleSuccessResponse

    // 7133e3: «Descuento manual» (% o fijo) de la cuenta de MESAS, con su llave anti-duplicado.
    @POST("mobile/venues/{venueId}/orders/{orderId}/discounts/manual")
    suspend fun applyManualOrderDiscount(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Body request: com.avoqado.pos.tables.data.ApplyManualOrderDiscountRequest,
    ): com.avoqado.pos.tables.data.SimpleSuccessResponse

    @retrofit2.http.DELETE("mobile/venues/{venueId}/orders/{orderId}/discounts/{orderDiscountId}")
    suspend fun removeOrderDiscount(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Path("orderDiscountId") orderDiscountId: String,
        @retrofit2.http.Tag sello: SelloDePeticion? = null,
    ): com.avoqado.pos.tables.data.SimpleSuccessResponse

    // "Cortesía en la cuenta" (TABLE_SERVICE) — comps EVERY line with one reason.
    @Headers("${RendirseRapido.HEADER}: 1") // hz:95925cb6:D16: sin respuesta, rápido a la cola (en lote, las demás ni esperan)
    @POST("mobile/venues/{venueId}/orders/{orderId}/comp")
    suspend fun compWholeOrder(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Body request: com.avoqado.pos.tables.data.CompItemRequest,
    ): com.avoqado.pos.tables.data.SimpleSuccessResponse

    /** Permisos 4e-5 (hz:1c2e2347:D7): la misma cortesía con el PIN del gerente y SIN la marca (ver [ensureTabSlotsEsperando]). */
    @Headers("${ForbiddenInterceptor.LOCAL_ERROR_HEADER}: 1")
    @POST("mobile/venues/{venueId}/orders/{orderId}/comp")
    suspend fun compWholeOrderEsperando(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Body request: com.avoqado.pos.tables.data.CompItemRequest,
        @retrofit2.http.Tag sello: SelloDePeticion,
    ): com.avoqado.pos.tables.data.SimpleSuccessResponse

    // Detalles del cheque (TABLE_SERVICE) — nombre/notas/comensales/cliente.
    // null = sin cambio; string vacío borra (semántica tolerante del server).
    @Headers("${RendirseRapido.HEADER}: 1") // hz:0dc01bdd:D1: sin respuesta, rápido a la cola: mientras viaja, detiene lo de detrás
    @POST("mobile/venues/{venueId}/orders/{orderId}/details")
    suspend fun updateOrderDetails(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Body request: com.avoqado.pos.tables.data.OrderDetailsRequest,
    ): com.avoqado.pos.tables.data.OrderDetailsResponse

    // "Dar de cortesía" (TABLE_SERVICE) — comps one line with a required reason.
    @POST("mobile/venues/{venueId}/orders/{orderId}/items/{itemId}/comp")
    suspend fun compOrderItem(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Path("itemId") itemId: String,
        @Body request: com.avoqado.pos.tables.data.CompItemRequest,
    ): com.avoqado.pos.tables.data.SimpleSuccessResponse

    // «Anular producto» (TABLE_SERVICE, Flautas 20-nov) — quita UN renglón ya enviado; motivo obligatorio. Sin `orders:void`, el
    // 403 `overridable` abre el PIN de gerente (ForbiddenInterceptor), igual que la cortesía.
    @POST("mobile/venues/{venueId}/orders/{orderId}/items/{itemId}/void")
    suspend fun voidOrderItem(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Path("itemId") itemId: String,
        @Body request: com.avoqado.pos.tables.data.VoidItemRequest,
    ): com.avoqado.pos.tables.data.VoidItemResponse

    // "Anular cuenta" (TABLE_SERVICE) — cancels the open order with a required
    // reason; the server releases the bound table (Square's void-check flow).
    @Headers("${RendirseRapido.HEADER}: 1") // hz:95925cb6:D16: sin respuesta, rápido a la cola (en lote, las demás ni esperan)
    @retrofit2.http.HTTP(method = "DELETE", path = "mobile/venues/{venueId}/orders/{orderId}", hasBody = true)
    suspend fun cancelOrder(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Body request: com.avoqado.pos.tables.data.CancelOrderRequest,
    ): com.avoqado.pos.tables.data.SimpleSuccessResponse

    /**
     * La misma anulación SIN la marca: la cuenta de tarjetas de regalo no tiene cola y, si se rinde, dice «la cuenta no se canceló». Con el
     * plazo corto lo diría de una que sí se canceló y tardó más de 10 s en contestar (hz:95925cb6:D16, Codex r1 #4).
     */
    @retrofit2.http.HTTP(method = "DELETE", path = "mobile/venues/{venueId}/orders/{orderId}", hasBody = true)
    suspend fun cancelOrderEsperando(
        @Path("venueId") venueId: String,
        @Path("orderId") orderId: String,
        @Body request: com.avoqado.pos.tables.data.CancelOrderRequest,
        /** Permisos 4e-2 (hz:1c2e2347:D7): con el PIN del gerente, su 403 vuelve como respuesta (sin el teclado viejo). null = no viaja. */
        @retrofit2.http.Header(ForbiddenInterceptor.LOCAL_ERROR_HEADER) errorLocal: String? = null,
        /** La sesión de quien pidió el PIN: si entró otra persona antes de salir, el interceptor no la manda. */
        @retrofit2.http.Tag sello: SelloDePeticion? = null,
    ): com.avoqado.pos.tables.data.CancelacionDeCuenta

    // MARK: - Huella (hz:45c542ef:D1)
    // Las siete rutas presentan su propio error (`X-Avoqado-Local-Error`): un 403 vuelve como respuesta y la página pide la autorización
    // del gerente; nunca un teclado por su cuenta. El secreto de la caja va en `X-Dactilar-Caja` en todas menos al activar (todavía
    // no lo tiene). Un nulo omite el encabezado. Todas devuelven la respuesta cruda: `DactilarRepository` la lee.

    @Headers("X-Avoqado-Local-Error: 1")
    @POST("mobile/venues/{venueId}/dactilar/caja")
    suspend fun activarCajaDactilar(
        @Path("venueId") venueId: String,
        @retrofit2.http.Header(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER) override: String?,
    ): retrofit2.Response<com.avoqado.pos.dactilar.CajaActivada>

    @Headers("X-Avoqado-Local-Error: 1")
    @GET("mobile/venues/{venueId}/dactilar/permiso")
    suspend fun permisoDactilar(
        @Path("venueId") venueId: String,
        @retrofit2.http.Header(com.avoqado.pos.dactilar.DactilarRepository.ENCABEZADO_CAJA) secreto: String?,
        @Query("staffVenueId") staffVenueId: String,
    ): retrofit2.Response<com.avoqado.pos.dactilar.PermisoDeHuella>

    @Headers("X-Avoqado-Local-Error: 1")
    @POST("mobile/venues/{venueId}/dactilar/altas")
    suspend fun empezarAltaDactilar(
        @Path("venueId") venueId: String,
        @retrofit2.http.Header(com.avoqado.pos.dactilar.DactilarRepository.ENCABEZADO_CAJA) secreto: String?,
        @retrofit2.http.Header(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER) override: String?,
        @Body body: com.avoqado.pos.dactilar.EmpezarAltaBody,
    ): retrofit2.Response<com.avoqado.pos.dactilar.AltaEmpezada>

    @Headers("X-Avoqado-Local-Error: 1")
    @POST("mobile/venues/{venueId}/dactilar/altas/guardar")
    suspend fun guardarAltaDactilar(
        @Path("venueId") venueId: String,
        @retrofit2.http.Header(com.avoqado.pos.dactilar.DactilarRepository.ENCABEZADO_CAJA) secreto: String?,
        @Body body: com.avoqado.pos.dactilar.GuardarAltaBody,
    ): retrofit2.Response<com.avoqado.pos.dactilar.AltaGuardada>

    @Headers("X-Avoqado-Local-Error: 1")
    @GET("mobile/venues/{venueId}/dactilar")
    suspend fun huellasDactilares(
        @Path("venueId") venueId: String,
        @retrofit2.http.Header(com.avoqado.pos.dactilar.DactilarRepository.ENCABEZADO_CAJA) secreto: String?,
        @Query("version") version: Int,
    ): retrofit2.Response<com.avoqado.pos.dactilar.ListaDeHuellas>

    @Headers("X-Avoqado-Local-Error: 1")
    @GET("mobile/venues/{venueId}/dactilar/personas")
    suspend fun personasDactilares(
        @Path("venueId") venueId: String,
        @retrofit2.http.Header(com.avoqado.pos.dactilar.DactilarRepository.ENCABEZADO_CAJA) secreto: String?,
        @Query("buscar") buscar: String?,
        @Query("pagina") pagina: Int,
    ): retrofit2.Response<com.avoqado.pos.dactilar.PaginaDePersonas>

    @Headers("X-Avoqado-Local-Error: 1")
    @retrofit2.http.DELETE("mobile/venues/{venueId}/dactilar/{staffVenueId}")
    suspend fun quitarDactilar(
        @Path("venueId") venueId: String,
        @Path("staffVenueId") staffVenueId: String,
        @Query("revision") revision: String,
        @retrofit2.http.Header(com.avoqado.pos.dactilar.DactilarRepository.ENCABEZADO_CAJA) secreto: String?,
        @retrofit2.http.Header(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER) override: String?,
    ): retrofit2.Response<com.avoqado.pos.dactilar.Quitada>
}
