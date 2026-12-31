package com.avoqado.pos.core.domain

import com.avoqado.pos.core.data.local.SecureStorage
import javax.inject.Inject
import javax.inject.Singleton

/** El permiso de «Abrir cajón» sin una venta (hz:e255fb63:D1). */
internal const val ABRIR_CAJON_SIN_VENTA = "cash-drawer:open-no-sale"

@Singleton
class RoleManager internal constructor(
    private val secureStorage: SecureStorage,
    /**
     * Varias cajas (hz:de3ca3e4:D1, Task 17): ¿este aparato está en «Ninguna»? Lo lee [canManageCashDrawer]. Las pruebas que construyen
     * `RoleManager(storage)` no tienen caja: nunca «Ninguna», como hoy.
     */
    private val aparatoEnNingunaDe: () -> Boolean,
) {
    /** Para las pruebas (y quien no tiene caja del aparato): el aparato nunca está en «Ninguna». */
    constructor(secureStorage: SecureStorage) : this(secureStorage, { false })

    /** Hilt y Guice: la caja del aparato sale del almacén de la sucursal de la sesión. */
    @Inject
    constructor(secureStorage: SecureStorage, cajas: com.avoqado.pos.cashdrawer.data.CajaDelAparatoStore) :
        this(secureStorage, { cajas.confirmadaDe(secureStorage.venueId ?: "")?.ninguna == true })

    val role: String
        get() = secureStorage.userRole?.uppercase() ?: "VIEWER"

    /** Histórico: piso gerencial Y permiso efectivo; no permite autorización por PIN ni respaldo con cache vacía. */
    val canAttachCustomer: Boolean
        get() = role in MANAGER_UP && hasVenuePermission("orders:attach-customer")

    // MARK: - Feature Access
    //
    // 🔴 La regla: un gate del cliente ESPEJA un permiso del server por nombre
    // EXACTO (`hasVenuePermission(..., fallbackRoles = ...)`). Los que siguen
    // decidiendo por LISTA DE ROLES están marcados abajo con "⚠️ DIVERGE": no es
    // olvido, es que elegir su permiso es una decisión de producto pendiente.
    // Ninguno se cambia a ciegas: el que se equivoque esconde trabajo que el
    // server sí permite, o promete permiso que el server niega.
    //
    // 🔴 Y ANTES DE ESPEJAR UNO NUEVO, DOS INVENTARIOS. Espejar no cambia un
    // valor: cambia la REGLA, y su radio es el conjunto de sus consumidores.
    //
    //   1. TODOS los consumidores del gate, buscados por FIRMA del símbolo
    //      (`grep -rn '\bcanX\b'`), no por substring. Un gate reusado por una
    //      pantalla ajena convierte un arreglo en una concesión silenciosa:
    //      `canIssueRefund` gobernaba también las 4 acciones de la CUARENTENA
    //      (ver `canResolveQuarantine`), y espejarlo se las regaló al cajero.
    //   2. La tabla rol × antes/después calculada con la lista EFECTIVA que el
    //      server manda de verdad — `getEffectiveRolePermissions()` EXPANDE
    //      dependencias implícitas antes de mandarla. `orders:update` arrastra
    //      `inventory:read`, así que espejar inventario le encendía una pestaña
    //      entera de la barra a COCINA, MESERO y CAJERO. El fixture de los tests
    //      vive en `PermisosRealesDelServer` justo para que esa tabla no se
    //      adivine.
    //
    // Cualquier celda que cambie y que gobierne NAVEGACIÓN o una acción
    // DESTRUCTIVA se declara como decisión de producto y no se toca de paso.

    /**
     * POS checkout: WAITER, CASHIER, MANAGER, ADMIN, OWNER, SUPERADMIN
     *
     * ⚠️ DIVERGE (decisión de producto pendiente): no hay UN permiso que
     * signifique "puede usar el POS". `orders:create` lo tiene el WAITER pero NO
     * el CASHIER (que sólo trae `orders:read|update` + `payments:create`), así
     * que espejarlo dejaría al cajero sin la pestaña de cobro. Falta decidir cuál
     * permiso —o qué combinación— gobierna esta pestaña.
     */
    val canAccessPOS: Boolean
        get() = role in setOf("WAITER", "CASHIER", "MANAGER", "ADMIN", "OWNER", "SUPERADMIN")

    /**
     * Inventario (la pestaña, sus rutas del `NavGraph` y Traslados, que vive dentro): la casilla «Entrar a Inventario en el
     * punto de venta» (`inventory:pos-section`), hz:a3cf9914:D28 (4c). No es `inventory:read`: ése lo arrastran `orders:create`
     * y `orders:update` para CONSULTAR existencias al tomar una orden, y le abría el módulo a la cocina y al piso (se revirtió
     * el 17-ago). De fábrica la traen gerente, administrador y dueño, los mismos que entraban; el dueño la da o la quita en
     * «Roles y permisos». Fijado en `SeccionesDelPosTest` y `navigation/InventarioTabPermisoTest`.
     */
    val canAccessInventory: Boolean
        get() = seccion("inventory:pos-section", requiere = listOf("inventory:read"), antes = MANAGER_UP)

    /**
     * Registrar merma — espejo EXACTO de `inventory:log-waste`.
     *
     * 🔴 SIN respaldo por rol, a propósito (spec §5): con la lista de permisos
     * vacía queda APAGADO. Es un permiso NUEVO y limitado que el dueño enciende
     * (de fábrica: WAITER, CASHIER, MANAGER), y adivinarlo por rol prometería una
     * autorización que el server no dio — el mismo defecto que dejó pasar un
     * reembolso sin PIN en la D3 el 2026-08-17. Aquí el error cae del lado de
     * negar de más, que es el lado seguro.
     *
     * 🔴 NO cuelga de `canAccessInventory`: ese gate es por ROL (MANAGER_UP) y
     * dejaría fuera al mesero y al cajero, que es justo a quienes el server SÍ
     * les da este permiso. Tampoco cuelga de `inventory:adjust`: son permisos
     * distintos y el server los separa a propósito (spec D1).
     */
    val canLogWaste: Boolean
        get() = hasVenuePermission("inventory:log-waste")

    /** Ajustar a mano los sellos de un cliente — espejo EXACTO de `loyalty:adjust`, sin respaldo por rol. */
    val canAdjustLoyalty: Boolean
        get() = hasVenuePermission("loyalty:adjust")

    /** «Mermas por subir»: cada quien ve lo suyo; MANAGER+ ve lo de todos en el aparato (spec §5). */
    val veMermasDeTodos: Boolean
        get() = role in MANAGER_UP

    /**
     * «Ventas» (la pestaña TRANSACTIONS, «Ver venta» al terminar un cobro y las ventas pendientes): la casilla «Entrar a Ventas
     * en el punto de venta» (`payments:pos-section`), hz:a3cf9914:D28 (4c). No es `payments:read`: el servidor se lo da también
     * al mesero y al observador, y la pestaña enseña TODAS las ventas del negocio. De fábrica la traen cajero, gerente,
     * administrador y dueño, los mismos que entraban.
     */
    val canAccessTransactions: Boolean
        get() = seccion("payments:pos-section", requiere = listOf("payments:read"), antes = CAJERO_UP)

    /**
     * «Crear producto» desde el cobro: `tpv-products:write`, el permiso que el SERVIDOR pide en
     * `POST /mobile/venues/:venueId/products` (`mobile.routes.ts`). hz:a3cf9914:D28 (4c) quitó el piso gerencial: lo que
     * el dueño marca es lo que el POS hace (el editor del panel obliga `menu:read` con él). Sin lista, por puesto (MANAGER+).
     *
     * hz:5fad4f26:D3 (1-dic-2026): decidía sólo por PUESTO, así que un gerente al que el dueño le apagó el permiso en
     * «Roles y permisos» seguía viendo el mosaico. El permiso sólo QUITA: el piso por puesto se conserva a propósito
     * (Codex r1): abrirle esto a un cajero con un conjunto a la medida lo deja ante un formulario que pide categorías
     * (`menu:read`) y ante listas que dejó en memoria quien salió con «Cambiar usuario». Desde 4c ese piso sólo queda con
     * la lista de antes ([articulos]). Con la lista de fábrica la tabla por puesto queda igual (`ArticulosPorPermisoTest`).
     */
    val canCreateProducts: Boolean
        get() = articulos(listOf("tpv-products:write"))

    /**
     * La fila «Artículos» de «Más»: piso gerencial (MANAGER+) Y poder cambiar ALGO de lo que vive ahí dentro — los
     * mismos permisos que el SERVIDOR pide en `/mobile/venues/:venueId/…` para productos, categorías, modificadores,
     * descuentos, cupones y paquetes de créditos ([PERMISOS_DE_ARTICULOS]). Leer no basta: es una pantalla de edición.
     *
     * Antes colgaba de `canCreateProducts` (sólo por puesto). Desde 4c decide el permiso, sin piso ([articulos]).
     */
    val canAccessArticles: Boolean
        get() = articulos(PERMISOS_DE_ARTICULOS)

    /**
     * Un botón de DENTRO de «Artículos» («+», «Editar», «Eliminar»…): el mismo piso gerencial que la fila Y el permiso
     * exacto que el SERVIDOR pide en esa llamada (`AccionDeArticulos`). hz:5fad4f26:D4: la pantalla los ofrecía todos y
     * el 403 llegaba al confirmar. Desde 4c decide el permiso, sin piso ([articulos]).
     */
    fun puedeEnArticulos(permiso: String): Boolean =
        articulos(listOf(permiso))

    /**
     * Artículos (hz:a3cf9914:D28, 4c, Codex r1 #6): con la lista del SERVIDOR de 4c decide el permiso, sin el piso de gerente.
     * Con una lista de antes ([SecureStorage.listaConSecciones] en false: el SERVIDOR todavía no se publica, o la app arrancó
     * sin red con la lista vieja) decide como antes de 4c, piso de gerente Y el permiso, para que nadie gane un botón al
     * actualizar la app antes que el SERVIDOR (lo mismo que hacen las secciones con [seccion]).
     */
    private fun articulos(permisos: List<String>): Boolean =
        if (!secureStorage.listaConSecciones) {
            role in MANAGER_UP && tieneAlgunoVigente(permisos)
        } else {
            porLista(permisos, antes = MANAGER_UP)
        }

    /**
     * ¿Trae alguno de [permisos]? Sin lista (sesión anterior al campo) devuelve `true`: quien llama ya aplicó su piso
     * por puesto, que es el respaldo de siempre. Una lista VIGENTE y vacía —el rol quedó sin permisos— sí es un «no».
     */
    private fun tieneAlgunoVigente(permisos: List<String>): Boolean =
        if (secureStorage.venuePermissions.isEmpty() && !secureStorage.listaDePermisosVigente) {
            true
        } else {
            permisos.any { hasVenuePermission(it) }
        }

    /** ¿Trae alguno de [permisos]? Sin lista (sesión anterior al campo) decide el puesto, con [antes]. */
    private fun porLista(permisos: List<String>, antes: Set<String>): Boolean =
        if (secureStorage.venuePermissions.isEmpty() && !secureStorage.listaDePermisosVigente) {
            role in antes
        } else {
            permisos.any { hasVenuePermission(it) }
        }

    /**
     * hz:a3cf9914:D28 (4c): una sección del POS se abre con su casilla «Entrar a … en el punto de venta». Una lista guardada por
     * la app de antes no la trae aunque nadie la haya quitado: sin [SecureStorage.listaConSecciones] decide el puesto que
     * entraba antes ([antes]), igual que hasta hoy.
     *
     * Con la casilla no basta: también pide [requiere], lo que la sección usa (la dependencia que el editor del panel enseña).
     * Un conjunto de permisos no obliga dependencias, y sin ellas la sección abría vacía o, en «Caja», abría la caja en el
     * aparato y el SERVIDOR la rechazaba al sincronizar (Codex 4c r2 #1 y #8).
     */
    private fun seccion(casilla: String, requiere: List<String>, antes: Set<String>): Boolean =
        if (!secureStorage.listaConSecciones) {
            role in antes
        } else {
            porLista(listOf(casilla), antes) && requiere.all { porLista(listOf(it), antes) }
        }

    /**
     * Los atajos al panel web marcados «sólo para quien administra» (`EnElPanelWeb.soloAdministradores`): suscripción,
     * datos fiscales… Siguen por PUESTO a propósito: no son catálogo y el panel web tiene sus propios candados. Antes
     * reusaban `canCreateProducts`; se separó para que espejar aquel permiso no los moviera de paso.
     */
    val seesAdminPanelLinks: Boolean
        get() = role in MANAGER_UP

    /**
     * «Crear cliente» en «Clientes» y en el cobro: `customers:create`, el permiso que el SERVIDOR pide al dar de alta un cliente.
     * hz:a3cf9914:D28 (4c, founder 15-dic «A»): lo que el dueño marca es lo que el POS hace. De fábrica lo traen mesero, cajero,
     * recepción y de gerente para arriba («sin esto la venta queda anónima», 16-ago); antes la pantalla se lo escondía a los
     * tres primeros aunque el SERVIDOR los dejaba. Sin lista (sesión anterior al campo), por puesto como antes (MANAGER+).
     * Editar es [canEditCustomers] (`customers:update`); vender o usar membresías, [canVenderPaquetes] y [canUsarPaquetes].
     */
    val canManageCustomers: Boolean
        get() = porLista(listOf("customers:create"), antes = MANAGER_UP)

    /**
     * «Vender paquete» en la ficha del cliente: `creditPacks:sell`, lo que pide `POST /mobile/.../credit-packs/:packId/sell`.
     * hz:1c2e2347:D2: de fábrica lo traen mesero y cajero (founder, 16-ago: «el mostrador vende y canjea paquetes»); antes la app
     * lo dejaba sólo a gerente para arriba. Sin lista (sesión anterior al campo), por puesto como antes (MANAGER+).
     */
    val canVenderPaquetes: Boolean
        get() = porLista(listOf("creditPacks:sell"), antes = MANAGER_UP)

    /** «Usar» una clase o sesión ya pagada de la ficha del cliente: `creditPacks:redeem` (`POST /mobile/.../credit-balances/:id/redeem`). */
    val canUsarPaquetes: Boolean
        get() = porLista(listOf("creditPacks:redeem"), antes = MANAGER_UP)

    /**
     * Editar cliente — espejo de `customers:update` (`PUT /mobile/venues/:id/customers/:customerId`, 26-oct-2026).
     *
     * Lee el permiso EFECTIVO: si el dueño se lo dio al cajero en Roles y permisos, aquí ya dice que sí. El respaldo
     * por rol es el default del server (MANAGER para arriba). Quien no lo tiene ve «Editar» igual y se le pide el PIN
     * de un gerente (`EdicionDeCliente.kt`).
     */
    val canEditCustomers: Boolean
        get() = hasVenuePermission("customers:update", fallbackRoles = MANAGER_UP)

    /**
     * Ver clientes — espejo de `customers:read` (`GET /mobile/venues/:id/customers`).
     *
     * Cambia de tabla y se queda a propósito: el server le da `customers:read`
     * también a VIEWER y a HOST, que el respaldo `FLOOR` les negaba, y NO se lo
     * da a KITCHEN. **No cambia nada visible: este gate no tiene un solo
     * consumidor en la app** (la pantalla de Clientes cuelga del menú "Más" sin
     * gate). Queda espejado para que el día que se use ya diga la verdad.
     */
    val canViewCustomers: Boolean
        get() = hasVenuePermission("customers:read", fallbackRoles = FLOOR)

    /** Agregar productos a una cuenta que ya existe: `orders:create`, el que pide el SERVIDOR en esa ruta. */
    val canAddToOrders: Boolean
        get() = hasVenuePermission("orders:create", fallbackRoles = FLOOR)

    /** «Pedidos en línea» (bandeja y vigilante): `orders:read`, nombre EXACTO del servidor. Con o sin plan (R14). */
    val canReadOnlineOrders: Boolean
        get() = hasVenuePermission("orders:read", fallbackRoles = FLOOR)

    /**
     * Aceptar, rechazar, «Listo», «Entregado» y cobrar un pedido en línea — espejo EXACTO de `orders:update`. Sin él la bandeja se
     * ve (leer es `orders:read`), pero no se muestra ni un botón de acción. Con la lista real: WAITER, CASHIER, KITCHEN, MANAGER,
     * ADMIN, OWNER; VIEWER y HOST no. Espejo de iOS.
     */
    val canOperateOnlineOrders: Boolean
        get() = hasVenuePermission("orders:update", fallbackRoles = KDS_RESPALDO)

    /**
     * Poner un cobro por servicio en la cuenta — espejo EXACTO de `orders:update` (`POST …/orders/:orderId/service-charges`). Quien no
     * lo trae lo pone con el PIN de un gerente (permisos 4e-5, hz:1c2e2347:D7). El respaldo son los puestos que lo traen de fábrica.
     */
    val canApplyServiceCharge: Boolean
        get() = hasVenuePermission("orders:update", fallbackRoles = KDS_RESPALDO)

    /** Quitar un descuento ya puesto en la cuenta — espejo EXACTO de `orders:update` (`DELETE …/orders/:orderId/discounts/:orderDiscountId`). */
    val canRemoveOrderDiscounts: Boolean
        get() = hasVenuePermission("orders:update", fallbackRoles = KDS_RESPALDO)

    /**
     * Cancelar un pedido en línea que aún no tiene dinero — espejo EXACTO de `orders:cancel-unpaid`. Con la lista real: WAITER,
     * CASHIER, MANAGER (ADMIN y OWNER por `*:*`). Sin lista, el respaldo es el piso completo. Espejo de iOS.
     */
    val canCancelOnlineOrders: Boolean
        get() = hasVenuePermission("orders:cancel-unpaid", fallbackRoles = FLOOR)

    /**
     * Pausar o reanudar la tienda en línea — espejo EXACTO de `online-orders:pause` (MANAGER, ADMIN, OWNER). La bandeja deja el
     * botón a la vista aun sin él: el 403 `overridable` del servidor pide el PIN de un gerente. Espejo de iOS.
     */
    val canPauseOnlineOrders: Boolean
        get() = hasVenuePermission("online-orders:pause", fallbackRoles = MANAGER_UP)

    /**
     * Reportes — espejo de `reports:read` (las rutas `/mobile/venues/:id/reports`).
     *
     * Espejo SIN cambio de tabla: `reports:read` lo tienen exactamente
     * MANAGER, ADMIN, OWNER y SUPERADMIN, los mismos del respaldo. Gobierna una
     * fila del menú "Más" ("Informes"), no navegación.
     */
    val canAccessReports: Boolean
        get() = hasVenuePermission("reports:read", fallbackRoles = MANAGER_UP)

    /** Sólo las ventas de hoy (hz:e255fb63:D1). Sin respaldo por puesto: sin lista de permisos no sale. */
    val puedeVerVentasDeHoy: Boolean
        get() = hasVenuePermission("sales:view-today")

    /**
     * Reembolsar — espejo EXACTO de `payments:refund`.
     *
     * 🔴 Medido en la D3 el 2026-08-17: esto decidía por una LISTA DE ROLES, así
     * que a un CAJERO se le pintaba el candado… y el reembolso pasaba sin PIN
     * (quedó un `Payment` de CASH -50.00). El server SÍ le da `payments:refund`
     * al CASHIER, o sea que la app prometía una autorización que el server no
     * exigía. Un gate por rol no es un espejo del permiso: es una SEGUNDA fuente
     * de verdad, y se desincroniza sola en cuanto el server mueve un permiso o
     * el negocio usa un Permission Set.
     *
     * 🔴 Este gate significa REEMBOLSAR y nada más. La pantalla de cuarentena
     * colgaba de él por reuso y se llevó de regalo al cajero: ya tiene el suyo
     * (`canResolveQuarantine`). No le vuelvas a colgar nada que no sea devolver
     * dinero al cliente.
     */
    val canIssueRefund: Boolean
        get() = hasVenuePermission("payments:refund", fallbackRoles = MANAGER_UP)

    /**
     * Devolver en EFECTIVO un cobro que no fue en efectivo — espejo EXACTO de `payments:refund-to-cash`
     * (founder, 1-oct-2026). De fábrica MANAGER+; el cajero reembolsa pero esto no.
     *
     * NO bloquea: sin el permiso la hoja sólo avisa que un encargado lo autoriza con su código; el 403 del
     * servidor abre el teclado. Decide quien inició sesión, nunca el «Vendiendo» de Cobrar.
     */
    val canRefundToCash: Boolean
        get() = hasVenuePermission("payments:refund-to-cash", fallbackRoles = MANAGER_UP)

    /**
     * Liquidar el cheque de OTRO mesero — espejo EXACTO de `tables:pay-any`.
     *
     * 🔴 Es el gate que dejaba al CAJERO sin hacer su trabajo. Con la propiedad de
     * mesa encendida, la app decidía con `tables:manage-all` (que es EDITAR) y le
     * negaba también cobrar: tocaba "Pagar" y salía "Mesa de {mesero} — solo
     * lectura". El server ya no piensa eso: su ruta de cobro
     * (`POST /mobile/venues/:id/orders/:orderId/pay`) exime la propiedad con
     * `PAYMENT_OWNERSHIP_OVERRIDES = ['tables:manage-all', 'tables:pay-any']`, y el
     * CASHIER es justo el único rol que estrena `tables:pay-any`. El cliente era lo
     * ÚNICO que bloqueaba.
     *
     * 🔴 Y significa cobrar, NADA más. `tables:manage-all` habría "arreglado" el
     * síntoma regalándole editar, descontar, cortesiar, cancelar, mover y fusionar
     * CUALQUIER mesa — el permiso se elige por SIGNIFICADO, no por la tabla que
     * produzca. Toast y Square resuelven igual: hay dueño de mesa para EDITAR el
     * cheque, y la caja lo liquida.
     *
     * El respaldo es MANAGER_UP porque es lo que hacía la app cuando la lista
     * efectiva venía vacía: sólo quien tenía `tables:manage-all` se saltaba el
     * candado. Con lista, manda la lista.
     */
    val canSettleAnyTable: Boolean
        get() = hasVenuePermission("tables:pay-any", fallbackRoles = MANAGER_UP)

    /**
     * Configurar el plano de mesas — espejo EXACTO de `tables:configure` del server (`permissions.ts`, 2026-10-08).
     * En el POS hoy sólo decide si se ve el aviso «Arma el plano en tu computadora…» (spec 2026-10-09 §4.2); editar
     * desde el POS es la fase siguiente. Respaldo MANAGER+, el mismo default del server. Paridad: iOS `canConfigureTables`.
     */
    val canConfigureTables: Boolean
        get() = hasVenuePermission("tables:configure", fallbackRoles = MANAGER_UP)

    /**
     * Abrir y liberar mesa — espejo EXACTO de `tables:update` (la ruta en línea y el `OPEN_TABLE` de la cola piden el mismo, con y sin
     * WiFi). Lo usa «+ Abrir cuenta» (Codex r5 #4): la cuenta sin mesa va siempre por la cola, así que sin esta revisión el aparato
     * dejaba trabajar en una cuenta que el SERVIDOR rechaza después. De fábrica: anfitrión, mesero, cajero (implícito) y gerente para arriba.
     */
    val canUpdateTables: Boolean
        get() = hasVenuePermission("tables:update", fallbackRoles = FLOOR + "HOST")

    val canReadGiftCards: Boolean get() = hasVenuePermission("giftCards:read", GIFT_CARDS_PISO)
    val canSellGiftCards: Boolean get() = hasVenuePermission("giftCards:sell", GIFT_CARDS_PISO)
    val canRedeemGiftCards: Boolean get() = hasVenuePermission("giftCards:redeem", GIFT_CARDS_PISO)
    val canManageGiftCards: Boolean get() = hasVenuePermission("giftCards:manage", MANAGER_UP)

    /**
     * Prender las tarjetas de regalo: administrador para arriba (founder, 3-nov-2026), o quien tenga el permiso dado en el editor.
     * El rol cuenta además de la lista porque ésta se toma al entrar: la sesión de un administrador de antes de este permiso no lo
     * trae. El servidor decide de todos modos; si le quitaron el permiso, le contesta 403 y el POS se lo dice.
     */
    val canEnableGiftCards: Boolean get() = hasVenuePermission("giftCards:enable") || role in ADMIN_UP

    /**
     * Bloqueo de pantalla con PIN (hz:5e806e4b): sólo OWNER/ADMIN/SUPERADMIN lo cambian (la misma regla que el SERVIDOR aplica en las
     * tres puertas). Los demás lo ven en gris. El SERVIDOR decide de todos modos: un 403 se dice con su mensaje.
     */
    val canChangeScreenLock: Boolean get() = role in ADMIN_UP

    /**
     * Resolver la CUARENTENA de sincronización: MANAGER, ADMIN, OWNER, SUPERADMIN
     *
     * ⚠️ DIVERGE, y **NO hay permiso que espejar — ni lo habrá mientras estas
     * acciones no toquen el server**. Las cuatro que gobierna —descartar una
     * operación rechazada, reintentar un cobro fallido, descartarlo, y descartar
     * una acción de reserva— terminan en un DELETE de la base LOCAL
     * (`SyncOutbox.dismissRejected` → `dao.dismiss`,
     * `PaymentSyncService.dismissFailedPayment` → `dao.deleteFailed`,
     * `ReservationRepository.dismissQuarantined` → `pendingDao.delete`). No hay
     * endpoint, así que no hay `checkPermission` que las juzgue.
     *
     * 🔴 CONSECUENCIA QUE HAY QUE TENER PRESENTE: **este gate del cliente es el
     * ÚNICO gate que existe.** En el resto de la app equivocarse cuesta una UI
     * inconsistente y el server corrige con un 403; aquí no hay red abajo. Por
     * eso se queda por ROL, que es lo conservador, y por eso no se espeja "el
     * permiso más parecido": ninguno significa esto. `payments:refund` es
     * devolver dinero (era el bug), `accounting:reconcile` es la conciliación
     * bancaria del módulo contable, `shifts:close` es cerrar un turno. Elegir
     * cualquiera sería INVENTARLE una regla al server, no espejarla.
     *
     * 📌 LO QUE EL SERVER DEBERÍA TENER, declarado para cuando se decida:
     * `pos-sync:resolve` — "descartar/reintentar operaciones en cuarentena de un
     * dispositivo" (namespace `pos-sync`, el del `PosSyncIntent` y del MCP
     * `pos_sync_status`). El día que exista, este gate se espeja de él con
     * `fallbackRoles = MANAGER_UP` y este comentario se borra.
     *
     * Paridad: iOS lo tiene igual de rol (`QuarantineView.swift` →
     * `canIssueRefund`, que allá sigue siendo lista de roles MANAGER+), así que
     * esto RESTAURA la paridad en vez de romperla.
     */
    val canResolveQuarantine: Boolean
        get() = role in MANAGER_UP

    /**
     * Cash-drawer ops (open/close/pay-in-out): CASHIER, MANAGER, ADMIN, OWNER, SUPERADMIN, y el aparato NO está en «Ninguna»
     * (varias cajas, Task 17: en «Ninguna» no hay caja que operar; la puerta del cobro ya deja pasar antes de mirar esto).
     *
     * ⚠️ DIVERGE (E5): el server gobierna el cajón con `payments:create` (abrir,
     * ingreso, retiro, cerrar) y `payments:read` (ver) — y el WAITER tiene los
     * dos, o sea que el server SÍ le deja operar el cajón y Android lo esconde.
     * NO se espeja a ciegas: quién puede abrir y cerrar el cajón es justo la
     * pregunta abierta de "turno vs caja" (a quién se le cuadra el efectivo), y
     * es dinero. Decisión del founder.
     */
    val canManageCashDrawer: Boolean
        get() = puedeOperarCajon && !aparatoEnNinguna

    /**
     * «Abrir cajón» sin una venta (hz:e255fb63:D1): su casilla. Una lista que guardó la app de antes no la trae aunque nadie la haya
     * quitado: sin [SecureStorage.listaConCajon] decide el puesto que la trae de fábrica. Quien no puede, pide el PIN de un gerente.
     */
    val canOpenDrawerWithoutSale: Boolean
        get() = if (secureStorage.listaConCajon) porLista(listOf(ABRIR_CAJON_SIN_VENTA), antes = CAJERO_UP) else role in CAJERO_UP

    /**
     * Quien opera el cajón, sin mirar la caja del aparato (lo de [canManageCashDrawer] antes de varias cajas). Lo usa «Más»
     * para dejar «Caja» a la vista en «Ninguna» mientras quede abierta la caja que se abrió antes de pasar a «Ninguna».
     * hz:a3cf9914:D28 (4c): la casilla «Usar Caja y Cierre del día en el punto de venta» (`cash-drawer:pos-section`), que
     * también decide «Abrir caja» desde el cobro. De fábrica: cajero, gerente, administrador y dueño, los que entraban.
     */
    val puedeOperarCajon: Boolean
        get() = seccion("cash-drawer:pos-section", requiere = listOf("payments:read", "payments:create"), antes = CAJERO_UP)

    /**
     * Varias cajas (hz:de3ca3e4:D1, Task 17): el aparato está en «Ninguna» (no lleva caja). Ahí no hay «Caja» en «Más» ni «Abrir caja»;
     * la puerta del cobro deja pasar sin mirar [canManageCashDrawer]. Si no se puede leer, como hoy: no está en «Ninguna».
     */
    val aparatoEnNinguna: Boolean
        get() = runCatching { aparatoEnNingunaDe() }.getOrDefault(false)

    /**
     * Pantalla de cocina — espejo EXACTO de `orders:update`, el permiso de las rutas que la OPERAN (LISTO, deshacer,
     * «marcar todas»; `mobile.routes.ts`, etapa 3). Leer el tablero es `orders:read` y lo tienen los 9 roles, pero una
     * entrada al menú desde la que no se puede marcar nada sería mentir. Con la lista real entran WAITER, CASHIER,
     * KITCHEN (la que le da nombre, antes fuera), MANAGER, ADMIN, OWNER y SUPERADMIN; VIEWER y HOST no. Espejo de iOS.
     */
    val canAccessKDS: Boolean
        get() = hasVenuePermission("orders:update", fallbackRoles = KDS_RESPALDO)

    /**
     * Prender o apagar la pantalla de una estación desde la tablet — espejo EXACTO de `printers:manage` (decisión D-B
     * del 27-sep): gerente explícito, admin y dueño por `printers:*`, superadmin por `*:*`. Espejo de iOS.
     */
    val canManagePrinters: Boolean
        get() = hasVenuePermission("printers:manage", fallbackRoles = MANAGER_UP)

    // MARK: - Effective venue permissions

    /**
     * ¿El permiso efectivo está concedido, con respaldo por rol si no se sabe?
     *
     * 🔴 Espejo EXACTO de `hasVenuePermission(_:fallbackRoles:)` de
     * `avoqado-ios/Services/RoleManager.swift`.
     *
     * La lista efectiva del venue es la autoridad. Pero puede llegar VACÍA —una
     * sesión anterior al campo, o un server que no la manda— y ahí no se sabe
     * nada: negar a ciegas escondería el reembolso hasta al dueño, así que se
     * cae al comportamiento de siempre (la lista de roles).
     */
    fun hasVenuePermission(requiredPermission: String, fallbackRoles: Set<String>): Boolean =
        if (secureStorage.venuePermissions.isEmpty()) {
            role in fallbackRoles
        } else {
            hasVenuePermission(requiredPermission)
        }

    /**
     * Permission checks for optional UI affordances must use the effective list
     * returned by the server for this venue, not a local role guess. That keeps
     * custom role permissions and Permission Sets authoritative.
     *
     * Sin respaldo: con la lista vacía devuelve `false`. Úsalo sólo donde negar
     * de más es inofensivo (un mosaico opcional). Para un gate que puede ESCONDER
     * trabajo, usa la sobrecarga con `fallbackRoles`.
     */
    fun hasVenuePermission(requiredPermission: String): Boolean {
        val (requiredResource, requiredAction) = requiredPermission.split(':', limit = 2)
            .let { parts -> parts.firstOrNull().orEmpty() to parts.getOrNull(1).orEmpty() }

        return secureStorage.venuePermissions.any { granted ->
            granted == "*:*" ||
                granted == requiredPermission ||
                granted == "$requiredResource:*" ||
                granted == "*:$requiredAction"
        }
    }

    /** hz:e255fb63:D1: quien está adentro no ve lo que cuestan los productos ni las compras (`conMarcaDeCostos`). */
    val ocultaCostos: Boolean
        get() = MARCA_COSTOS_OCULTOS in secureStorage.venuePermissions

    /**
     * hz:e0b12f00:D2: dar una cortesía (`orders:comp`; de fábrica gerente, admin y dueño). Lo pide un «Descuento de la cuenta» que deja
     * los productos en $0. Sin él la app pide el PIN de un gerente ANTES de mandar la venta; el juez sigue siendo el SERVIDOR.
     */
    val canCompOrders: Boolean
        get() = hasVenuePermission("orders:comp", fallbackRoles = MANAGER_UP)

    /**
     * Máquina de efectivo (R5#10): configurarla en esta PC (`cash-machine:configure`; de fábrica gerente, admin y dueño). Es de la
     * SESIÓN: un gerente entra con su PIN (cambio de usuario); no hay override de PIN para esto. El juez sigue siendo el SERVIDOR.
     */
    val canConfigureCashMachine: Boolean
        get() = hasVenuePermission("cash-machine:configure", fallbackRoles = MANAGER_UP)

    /**
     * Cambiar el modo de ESTA caja (Mostrador, Mesas, Citas) directo: «cambiar los ajustes de esta terminal» (`tpv-terminal:settings`; de
     * fábrica administrador y dueño). Sin él, `CambioDeModo` pide el PIN de gerente o dice a quién pedírselo (hz:66afeac5, Tanda B).
     */
    val canChangeDeviceMode: Boolean
        get() = if (secureStorage.venuePermissions.isEmpty() && !secureStorage.listaDePermisosVigente) {
            role in ADMIN_UP // sin lista (sesión o SERVIDOR viejos): el respaldo por puesto de siempre
        } else {
            // Una lista VIGENTE y vacía (membresía dada de baja con la sesión viva) es un «no», como `tieneAlgunoVigente` (Codex b5 #3).
            hasVenuePermission(com.avoqado.pos.settings.domain.PERMISO_CAMBIAR_MODO)
        }

    /**
     * Varias cajas (hz:de3ca3e4:D1): administrar las cajas de la sucursal y cambiar de caja a un aparato (`cash-registers:manage`; de
     * fábrica gerente, admin y dueño). Espejo por nombre EXACTO del SERVIDOR; el juez sigue siendo él. Lo usan «Más» y la puerta.
     */
    val canManageCashRegisters: Boolean
        get() = hasVenuePermission("cash-registers:manage", fallbackRoles = MANAGER_UP)

    /**
     * D2: aplicar un descuento a la cuenta (`discounts:apply`; de fábrica mesero, cajero y gerente para arriba). Lo pide el descuento
     * que el negocio le asignó al cliente: sin él, el carrito avisa y pide el PIN de un gerente. El juez sigue siendo el SERVIDOR.
     */
    val canApplyDiscounts: Boolean
        get() = hasVenuePermission("discounts:apply", fallbackRoles = PISO_DE_DESCUENTOS)

    /**
     * D4 (hz:f34960c5:D4): aprobar un % o fijo con «Requiere aprobación» (`tpv-orders:discount`, «Aplicar descuentos en TPV»; de
     * fábrica gerente, admin y dueño). Sin él la app pide el PIN de un gerente; el juez sigue siendo el SERVIDOR.
     */
    val canApproveDiscounts: Boolean
        get() = hasVenuePermission("tpv-orders:discount", fallbackRoles = MANAGER_UP)

    /** Membership tiles are optional and must not trigger a forbidden request. Sin lista guardada: no (abre la VENTA; Codex r2 de D3). */
    val canReadCreditPacks: Boolean
        get() = hasVenuePermission("creditPacks:read")

    /**
     * Sólo VER el saldo de membresías de una clienta (ficha y carrito): `creditPacks:read` (`GET /mobile/.../credit-balance`). Sin
     * lista (sesión anterior al campo) decide el puesto que lo trae de fábrica en el SERVIDOR: mesero, cajero y de gerente para
     * arriba (hz:b81d3c03:D3, Codex r1 #1). No abre ninguna venta: para vender sigue [canReadCreditPacks] + [canVenderPaquetes].
     */
    val canVerSaldoDePaquetes: Boolean
        get() = porLista(listOf("creditPacks:read"), antes = setOf("WAITER", "CASHIER") + MANAGER_UP)

    /**
     * hz:5fad4f26:D7: leer el menú — espejo EXACTO de `menu:read`, lo que el SERVIDOR pide en `GET /mobile/venues/:venueId/products`
     * y `/categories`. Un puesto a la medida puede crear descuentos sin él, así que la hoja de descuento sólo pide esas listas con
     * este permiso. Sin lista (sesión anterior al campo) decide el puesto: de fábrica el servidor se lo da a los 9
     * (`PermisosRealesDelServer`). Una lista vigente sin él es un «no».
     */
    val canReadMenu: Boolean
        get() = tieneAlgunoVigente(listOf("menu:read"))

    // MARK: - Traslados entre sucursales (CEDIS)
    // Espejo de DEFAULT_PERMISSIONS del server (avoqado-server/src/lib/permissions.ts):
    // MANAGER tiene los 5 permisos inventory-transfers:* explícitos; ADMIN y OWNER
    // llevan el wildcard inventory-transfers:*. Espejo también de iOS, que ya los
    // leía por permiso (`canReadInterVenueTransfers` / `canApproveInterVenueTransfers`).
    //
    // Espejo SIN cambio de tabla: los dos permisos los tienen exactamente
    // MANAGER+, los mismos del respaldo. Y no gobiernan navegación: la única
    // puerta a esta pantalla es `canAccessInventory`, porque
    // `InterVenueTransfersView` vive dentro de `InventoryScreen`.

    /** Ver traslados — espejo de `inventory-transfers:read`. */
    val canViewInventoryTransfers: Boolean
        get() = hasVenuePermission("inventory-transfers:read", fallbackRoles = MANAGER_UP)

    /** Aprobar o rechazar traslados — espejo de `inventory-transfers:approve`. */
    val canDecideInventoryTransfers: Boolean
        get() = hasVenuePermission("inventory-transfers:approve", fallbackRoles = MANAGER_UP)

    /** hz:def4cf7a:D2: un botón del detalle del traslado, con el permiso exacto de su ruta (`transferActionPermission`). */
    fun canDoInventoryTransfer(permission: String): Boolean =
        hasVenuePermission(permission, fallbackRoles = MANAGER_UP)

    // MARK: - PIN de autorización de gerente

    /**
     * Cómo pintar una acción según si el rol la tiene y si el local activó el
     * PIN de autorización.
     *
     * 🔴 NO es lógica nueva de permisos: el juez sigue siendo el server. Esto
     * sólo decide si el control se ve. Con candado se toca igual, sale la
     * llamada, el server responde 403 `overridable` y el teclado aparece solo.
     */
    fun visibilityOf(allowed: Boolean, overrideEnabled: Boolean): ActionVisibility = when {
        allowed -> ActionVisibility.ALLOWED
        overrideEnabled -> ActionVisibility.LOCKED
        else -> ActionVisibility.HIDDEN
    }

    private companion object {
        val GIFT_CARDS_PISO = setOf("CASHIER", "MANAGER", "ADMIN", "OWNER", "SUPERADMIN")
        /** El respaldo histórico de todo lo administrativo. */
        val MANAGER_UP = setOf("MANAGER", "ADMIN", "OWNER", "SUPERADMIN")

        /** Quienes entraban a Transacciones y Caja antes de 4c. */
        val CAJERO_UP = setOf("CASHIER", "MANAGER", "ADMIN", "OWNER", "SUPERADMIN")

        /** Lo que deja cambiar algo desde «Artículos» (ver [canAccessArticles]). */
        val PERMISOS_DE_ARTICULOS = listOf(
            "tpv-products:write", "menu:create", "menu:update", "menu:delete",
            "discounts:create", "discounts:update", "discounts:delete",
            "coupons:create", "coupons:update", "coupons:delete",
            "creditPacks:create", "creditPacks:update", "creditPacks:delete",
        )
        val ADMIN_UP = setOf("ADMIN", "OWNER", "SUPERADMIN")
        /** Quien trae `discounts:apply` de fábrica en el SERVIDOR (`permissions.ts`). */
        val PISO_DE_DESCUENTOS = setOf("WAITER", "CASHIER", "MANAGER", "ADMIN", "OWNER", "SUPERADMIN")

        /** El respaldo histórico de lo que se usa desde el piso. */
        val FLOOR = setOf("WAITER", "CASHIER", "MANAGER", "ADMIN", "OWNER", "SUPERADMIN")

        /** El respaldo de la pantalla de cocina: el piso más la cocina. */
        val KDS_RESPALDO = FLOOR + "KITCHEN"
    }
}

/**
 * Cómo se pinta una acción que el rol no tiene.
 *
 * 🔴 Espejo EXACTO de `ActionVisibility` en avoqado-ios/Services/RoleManager.swift.
 *
 * Esconder un botón parece limpio, pero deja al piso sin salida: sin botón no
 * hay 403, y sin 403 no hay a quién pedirle autorización. Con el PIN de gerente
 * encendido, la acción se VE con un candado y el "no" llega con una puerta.
 */
enum class ActionVisibility { ALLOWED, LOCKED, HIDDEN }
