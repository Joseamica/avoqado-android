package com.avoqado.pos.orders.di

import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.orders.data.PedidosDeLaSesion
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
object PedidosModule {

    /**
     * SIN `@Singleton`, a propósito: cada modelo de pantalla recibe, al nacer, el «Pedidos» de la sesión que está adentro
     * ([PedidosDeLaSesion]). Con `@Singleton` todas las personas volverían a compartir la misma lista.
     */
    @Provides
    fun provideOrdersRepository(pedidos: PedidosDeLaSesion): OrdersRepository = pedidos.actual()
}
