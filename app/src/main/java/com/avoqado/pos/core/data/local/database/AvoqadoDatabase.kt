package com.avoqado.pos.core.data.local.database

import androidx.room.Database
import androidx.room.RoomDatabase
import com.avoqado.pos.cashdrawer.data.CashDrawerDao
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.inventory.data.local.InventoryTransferDao
import com.avoqado.pos.inventory.data.local.InventoryTransferEntity
import com.avoqado.pos.inventory.data.local.PurchaseOrderDao
import com.avoqado.pos.inventory.data.local.PurchaseOrderEntity
import com.avoqado.pos.kds.data.local.EntregaKdsPendienteEntity
import com.avoqado.pos.kds.data.local.EntregasKdsPendientesDao
import com.avoqado.pos.kds.data.local.KdsTicketLocalEntity
import com.avoqado.pos.kds.data.local.KdsTicketsLocalesDao
import com.avoqado.pos.reservations.data.PendingReservationActionDao
import com.avoqado.pos.inventory.waste.data.PendingWasteDao
import com.avoqado.pos.inventory.waste.data.PendingWasteEntity
import com.avoqado.pos.inventory.waste.data.WasteCatalogDao
import com.avoqado.pos.inventory.waste.data.WasteCatalogEntity
import com.avoqado.pos.reservations.data.PendingReservationActionEntity

@Database(
    entities = [
        PendingPaymentEntity::class,
        com.avoqado.pos.sync.data.SalesNoticeAcknowledgementEntity::class,
        CashDrawerSessionEntity::class,
        CashDrawerEventEntity::class,
        PurchaseOrderEntity::class,
        InventoryTransferEntity::class,
        PendingReservationActionEntity::class,
        // v5 — offline-first Corte A: espejo en disco de payloads de lectura
        CachedPayloadEntity::class,
        // v6 — offline-first Corte B: outbox de intents (comandas/mesas offline)
        SyncIntentEntity::class,
        SyncSequenceStateEntity::class,
        // v11 — catálogo de artículos para declarar merma, por sucursal
        WasteCatalogEntity::class,
        // v12 — la cola durable de mermas por subir (folio = llave)
        PendingWasteEntity::class,
        // v13 — etapa 3 del KDS (3.5): entregas por WiFi que la caja guarda ANTES de conectar, y comandas que la pantalla guarda ANTES de acusar
        EntregaKdsPendienteEntity::class,
        KdsTicketLocalEntity::class,
        // v20 — máquina de efectivo (fase 1a): los intentos de cobro en la QuickPay; la tabla ES su cola (R4-1)
        com.avoqado.pos.maquina.CobroEnMaquinaEntity::class,
        // v29 — las checadas guardadas sin internet (hz:45c542ef:D4); la tabla ES su cola
        com.avoqado.pos.timeclock.data.ChecadaPendienteEntity::class,
        // v31 — quién abrió el cajón sin una venta (hz:e255fb63:D1); la tabla ES su cola
        com.avoqado.pos.cashdrawer.sinventa.AperturaSinVentaEntity::class,
    ],
    version = 31,
    exportSchema = true,
)
abstract class AvoqadoDatabase : RoomDatabase() {
    abstract fun salesNoticeDao(): com.avoqado.pos.sync.data.SalesNoticeDao
    abstract fun pendingPaymentDao(): PendingPaymentDao
    abstract fun cashDrawerDao(): CashDrawerDao
    abstract fun purchaseOrderDao(): PurchaseOrderDao
    abstract fun inventoryTransferDao(): InventoryTransferDao
    abstract fun pendingReservationActionDao(): PendingReservationActionDao
    abstract fun cachedPayloadDao(): CachedPayloadDao
    abstract fun syncIntentDao(): SyncIntentDao
    abstract fun wasteCatalogDao(): WasteCatalogDao
    abstract fun pendingWasteDao(): PendingWasteDao
    abstract fun entregasKdsPendientesDao(): EntregasKdsPendientesDao
    abstract fun kdsTicketsLocalesDao(): KdsTicketsLocalesDao
    abstract fun cobrosEnMaquinaDao(): com.avoqado.pos.maquina.CobroEnMaquinaDao
    abstract fun checadasPendientesDao(): com.avoqado.pos.timeclock.data.ChecadasPendientesDao
    abstract fun aperturasSinVentaDao(): com.avoqado.pos.cashdrawer.sinventa.AperturasSinVentaDao
}
