package com.avoqado.pos.orders.data

import com.avoqado.pos.core.data.local.SecureStorage
import okhttp3.OkHttpClient
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Un «Pedidos» por persona.
 *
 * [OrdersRepository] guarda lo que se VE (la lista, la página, sus avisos y el pedido abierto) y antes era uno solo para toda la
 * app: en una PC compartida, quien entraba con su PIN heredaba la lista y el detalle de quien salió. Con el permiso «Ver el
 * historial de ventas de todo el equipo» eso enseñaba ventas ajenas.
 *
 * Aquí cada sesión ([SecureStorage.generacion]: sube con cada entrada, salida o cambio de usuario) estrena el suyo, igual que
 * un POS recién abierto. Lo que quedó en vuelo de quien salió termina en SU repositorio, que ya nadie mira, y sigue llegando a
 * lo que sí es de la sucursal y de todos: la copia sin red ([CopiaDeCuentas]) y sus avisos de cierre. Por eso
 * `OrdersRepository` no lleva ninguna regla de «relevo»: es el mismo código con o sin cambio de usuario.
 *
 * Quien entra siempre estrena sus modelos de pantalla (la navegación se rehace al cambiar de usuario, después de que la sesión
 * nueva quedó guardada), así que le basta pedir el suyo al nacer: lo entrega `PedidosModule`.
 */
@Singleton
class PedidosDeLaSesion @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
    private val copia: CopiaDeCuentas,
) {
    private var sesion: Long? = null
    private var pedidos: OrdersRepository? = null

    /** El «Pedidos» de quien está adentro ahora; si entró otra persona, uno nuevo. */
    @Synchronized
    fun actual(): OrdersRepository {
        val ahora = secureStorage.generacion
        pedidos?.takeIf { sesion == ahora }?.let { return it }
        return OrdersRepository(secureStorage, client, copia).also {
            sesion = ahora
            pedidos = it
        }
    }
}
