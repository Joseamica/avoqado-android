package com.avoqado.pos.core.di

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.avoqado.pos.cashdrawer.data.CashDrawerDao
import com.avoqado.pos.core.data.local.database.AvoqadoDatabase
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.escritorio.base.migracionesDeAndroid
import com.avoqado.pos.escritorio.base.paraRoom
import com.avoqado.pos.escritorio.base.respaldarSiVaAMigrar
import com.avoqado.pos.escritorio.base.versionDeLaApp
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
import kotlinx.coroutines.Dispatchers

/**
 * Cada commit confirmado va al disco (hz:f04f51bf:D3): en WAL, Room le pide `synchronous = NORMAL` a CADA conexión que abre, y un cobro
 * guardado sin internet se podía perder si se iba la luz. 🔴 El `onOpen` de Android aquí no basta: corre sólo en la primera conexión, y la
 * app abre primero una de lectura (`Arranque.abrir`). Si Room cambia ese texto, `DiscoFirmeDeLaBaseTest` sale en rojo.
 */
private class DriverFirme(private val sqlite: SQLiteDriver) : SQLiteDriver by sqlite {
    override fun open(fileName: String): SQLiteConnection {
        val conexion = sqlite.open(fileName)
        return object : SQLiteConnection by conexion {
            override fun prepare(sql: String) =
                conexion.prepare(if (sql == "PRAGMA synchronous = NORMAL") "PRAGMA synchronous = FULL" else sql)
        }
    }
}

/**
 * Reemplazo de escritorio del DatabaseModule de Android: la MISMA AvoqadoDatabase (mismas entidades y DAOs,
 * generados por KSP), en `<carpeta de datos>/databases/avoqado_db`.
 * Las migraciones son las MISMAS de Android (copia generada de AvoqadoDatabaseMigrations, ver build.gradle.kts).
 * 🔴 SIN fallbackToDestructiveMigration: borraría en silencio los cobros encolados al actualizar.
 */
@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): AvoqadoDatabase {
        val archivo = context.getDatabasePath("avoqado_db")
        // Red extra: Room migra dentro de una transacción, pero si el respaldo falla (disco lleno, permiso) no se frena el arranque.
        runCatching { respaldarSiVaAMigrar(archivo, versionDeLaApp()) }
            .onFailure { Log.w("Base", "No se pudo respaldar la base antes de migrar: ${it.message}") }
        return Room.databaseBuilder<AvoqadoDatabase>(name = archivo.absolutePath)
            .setDriver(DriverFirme(BundledSQLiteDriver()))
            .addMigrations(*migracionesDeAndroid().map { it.paraRoom() }.toTypedArray())
            .setQueryCoroutineContext(Dispatchers.IO)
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
