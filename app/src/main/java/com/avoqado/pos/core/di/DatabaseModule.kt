package com.avoqado.pos.core.di

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.avoqado.pos.cashdrawer.data.CashDrawerDao
import com.avoqado.pos.core.data.local.database.AvoqadoDatabase
import com.avoqado.pos.core.data.local.database.AvoqadoDatabaseMigrations
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.inventory.data.local.InventoryTransferDao
import com.avoqado.pos.inventory.data.local.PurchaseOrderDao
import com.avoqado.pos.inventory.waste.data.PendingWasteDao
import com.avoqado.pos.inventory.waste.data.WasteCatalogDao
import com.avoqado.pos.kds.data.local.EntregasKdsPendientesDao
import com.avoqado.pos.kds.data.local.KdsTicketsLocalesDao
import com.avoqado.pos.reservations.data.PendingReservationActionDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): AvoqadoDatabase {
        return Room.databaseBuilder(
            context,
            AvoqadoDatabase::class.java,
            "avoqado_db",
        ).addMigrations(
            AvoqadoDatabaseMigrations.MIGRATION_1_2,
            AvoqadoDatabaseMigrations.MIGRATION_2_3,
            AvoqadoDatabaseMigrations.MIGRATION_3_4,
            AvoqadoDatabaseMigrations.MIGRATION_4_5,
            AvoqadoDatabaseMigrations.MIGRATION_5_6,
            AvoqadoDatabaseMigrations.MIGRATION_6_7,
            AvoqadoDatabaseMigrations.MIGRATION_7_8,
            AvoqadoDatabaseMigrations.MIGRATION_8_9,
            AvoqadoDatabaseMigrations.MIGRATION_9_10,
            AvoqadoDatabaseMigrations.MIGRATION_10_11,
            AvoqadoDatabaseMigrations.MIGRATION_11_12,
            AvoqadoDatabaseMigrations.MIGRATION_12_13,
            AvoqadoDatabaseMigrations.MIGRATION_13_14,
                AvoqadoDatabaseMigrations.MIGRATION_14_15,
                AvoqadoDatabaseMigrations.MIGRATION_15_16,
                AvoqadoDatabaseMigrations.MIGRATION_16_17,
                AvoqadoDatabaseMigrations.MIGRATION_17_18,
                AvoqadoDatabaseMigrations.MIGRATION_18_19,
                AvoqadoDatabaseMigrations.MIGRATION_19_20,
                AvoqadoDatabaseMigrations.MIGRATION_20_21,
                AvoqadoDatabaseMigrations.MIGRATION_21_22,
                AvoqadoDatabaseMigrations.MIGRATION_22_23,
                AvoqadoDatabaseMigrations.MIGRATION_23_24,
                AvoqadoDatabaseMigrations.MIGRATION_24_25,
                AvoqadoDatabaseMigrations.MIGRATION_25_26,
                AvoqadoDatabaseMigrations.MIGRATION_26_27,
                AvoqadoDatabaseMigrations.MIGRATION_27_28,
                AvoqadoDatabaseMigrations.MIGRATION_28_29,
                AvoqadoDatabaseMigrations.MIGRATION_29_30,
                AvoqadoDatabaseMigrations.MIGRATION_30_31,
        )
            // Cada commit confirmado va al disco: en WAL, Android 9+ usa NORMAL y un cobro guardado sin internet se podía perder si el
            // aparato se apagaba de golpe (hz:f04f51bf:D3). Toda escritura va por esta conexión, así que basta pedirlo al abrir.
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(db: SupportSQLiteDatabase) { db.execSQL("PRAGMA synchronous=FULL") }
            })
            .build()
    }

    @Provides
    fun providePendingPaymentDao(database: AvoqadoDatabase): PendingPaymentDao {
        return database.pendingPaymentDao()
    }

    @Provides
    fun provideWasteCatalogDao(database: AvoqadoDatabase): WasteCatalogDao = database.wasteCatalogDao()

    @Provides
    fun providePendingWasteDao(database: AvoqadoDatabase): PendingWasteDao = database.pendingWasteDao()

    @Provides
    fun provideChecadasPendientesDao(database: AvoqadoDatabase): com.avoqado.pos.timeclock.data.ChecadasPendientesDao =
        database.checadasPendientesDao()

    @Provides
    fun provideAperturasSinVentaDao(database: AvoqadoDatabase): com.avoqado.pos.cashdrawer.sinventa.AperturasSinVentaDao =
        database.aperturasSinVentaDao()

    @Provides
    fun provideEntregasKdsPendientesDao(database: AvoqadoDatabase): EntregasKdsPendientesDao = database.entregasKdsPendientesDao()

    @Provides
    fun provideKdsTicketsLocalesDao(database: AvoqadoDatabase): KdsTicketsLocalesDao = database.kdsTicketsLocalesDao()

    @Provides
    fun provideCashDrawerDao(database: AvoqadoDatabase): CashDrawerDao {
        return database.cashDrawerDao()
    }

    @Provides
    fun providePurchaseOrderDao(database: AvoqadoDatabase): PurchaseOrderDao {
        return database.purchaseOrderDao()
    }

    @Provides
    fun provideInventoryTransferDao(database: AvoqadoDatabase): InventoryTransferDao {
        return database.inventoryTransferDao()
    }

    @Provides
    fun providePendingReservationActionDao(database: AvoqadoDatabase): PendingReservationActionDao {
        return database.pendingReservationActionDao()
    }

    @Provides
    fun provideCachedPayloadDao(database: AvoqadoDatabase): com.avoqado.pos.core.data.local.database.CachedPayloadDao {
        return database.cachedPayloadDao()
    }

    @Provides
    fun provideSyncIntentDao(database: AvoqadoDatabase): com.avoqado.pos.core.data.local.database.SyncIntentDao {
        return database.syncIntentDao()
    }
    @Provides
    fun provideSalesNoticeDao(database: AvoqadoDatabase): com.avoqado.pos.sync.data.SalesNoticeDao = database.salesNoticeDao()

    @Provides
    fun provideCobrosEnMaquinaDao(database: AvoqadoDatabase): com.avoqado.pos.maquina.CobroEnMaquinaDao = database.cobrosEnMaquinaDao()

}
