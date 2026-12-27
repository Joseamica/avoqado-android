package com.avoqado.pos.timeclock.di

import com.avoqado.pos.timeclock.data.TransporteDeChecadas
import com.avoqado.pos.timeclock.data.TransporteHttpDeChecadas
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class TimeClockModule {
    @Binds
    abstract fun transporteDeChecadas(impl: TransporteHttpDeChecadas): TransporteDeChecadas
}
