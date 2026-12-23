package com.avoqado.pos.dactilar.di

import android.content.Context
import com.avoqado.pos.dactilar.AlmacenDactilar
import com.avoqado.pos.dactilar.AlmacenDactilarCifrado
import com.avoqado.pos.dactilar.ComparadorDeHuellas
import com.avoqado.pos.dactilar.ComparadorSourceAfis
import com.avoqado.pos.dactilar.LectorDeHuellas
import com.avoqado.pos.dactilar.LectorUsb
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Singleton

/** Reemplazo de escritorio del DactilarModule de ANDROID: el lector U.are.U 4500 por USB y SourceAFIS (hz:45c542ef:D1). */
@Module
@InstallIn(SingletonComponent::class)
object DactilarModule {
    @Provides
    @Singleton
    fun provideLectorDeHuellas(almacen: AlmacenDactilar): LectorDeHuellas =
        LectorUsb(almacen = almacen, reloj = CoroutineScope(SupervisorJob() + Dispatchers.IO))

    @Provides
    @Singleton
    fun provideComparadorDeHuellas(): ComparadorDeHuellas = ComparadorSourceAfis()

    /** Igual que en ANDROID: su propio archivo cifrado, que en WINDOWS es `avoqado_dactilar.cifrado` con DPAPI del usuario. */
    @Provides
    @Singleton
    fun provideAlmacenDactilar(@ApplicationContext context: Context): AlmacenDactilar = AlmacenDactilarCifrado.deContexto(context)
}
