package com.avoqado.pos.dactilar.di

import com.avoqado.pos.dactilar.ComparadorDeHuellas
import com.avoqado.pos.dactilar.EstadoDelLector
import com.avoqado.pos.dactilar.ImagenDeHuella
import com.avoqado.pos.dactilar.LectorDeHuellas
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Singleton

/**
 * La huella en ANDROID todavía no tiene lector (la fase 1 es WINDOWS; hz:45c542ef:D1): dice SinLector y nada se pinta. En
 * WINDOWS este archivo se REEMPLAZA (`desktop/pos/excluidos.txt`) por el lector 4500 por USB y SourceAFIS.
 */
@Module
@InstallIn(SingletonComponent::class)
object DactilarModule {
    @Provides
    @Singleton
    fun provideLectorDeHuellas(): LectorDeHuellas = SinLectorDeHuellas

    @Provides
    @Singleton
    fun provideComparadorDeHuellas(): ComparadorDeHuellas = SinComparador
}

private object SinLectorDeHuellas : LectorDeHuellas {
    override val estado: StateFlow<EstadoDelLector> = MutableStateFlow(EstadoDelLector.SinLector)

    override suspend fun capturar(timeoutMs: Long): ImagenDeHuella? = null
}

/** Sin lector no hay tomas que comparar: si alguien lo llama es un error de programación, no algo que pasa en la caja. */
private object SinComparador : ComparadorDeHuellas {
    override fun plantilla(img: ImagenDeHuella): ByteArray = error("En ANDROID no hay lector de huellas")

    override fun puntaje(a: ByteArray, b: ByteArray): Double = error("En ANDROID no hay lector de huellas")
}
