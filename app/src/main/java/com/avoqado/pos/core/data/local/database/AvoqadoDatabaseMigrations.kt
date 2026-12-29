package com.avoqado.pos.core.data.local.database

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.avoqado.pos.inventory.waste.data.PendingWasteSql
import com.avoqado.pos.inventory.waste.data.WasteSql
import com.avoqado.pos.kds.data.local.KdsLanSql
import com.avoqado.pos.maquina.CobroEnMaquinaSql

object AvoqadoDatabaseMigrations {
    // v1 only persisted pending payments. v2 added cash drawer offline state.
    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `cash_drawer_sessions` (
                    `id` TEXT NOT NULL,
                    `venueId` TEXT NOT NULL,
                    `deviceName` TEXT,
                    `openedByStaffId` TEXT NOT NULL,
                    `openedByName` TEXT NOT NULL,
                    `openedAt` INTEGER NOT NULL,
                    `startingAmountCents` INTEGER NOT NULL,
                    `closedByStaffId` TEXT,
                    `closedByName` TEXT,
                    `closedAt` INTEGER,
                    `actualAmountCents` INTEGER,
                    `overShortCents` INTEGER,
                    `closingNote` TEXT,
                    `status` TEXT NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent(),
            )

            database.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `cash_drawer_events` (
                    `id` TEXT NOT NULL,
                    `sessionId` TEXT NOT NULL,
                    `venueId` TEXT NOT NULL,
                    `type` TEXT NOT NULL,
                    `amountCents` INTEGER NOT NULL,
                    `note` TEXT,
                    `staffId` TEXT NOT NULL,
                    `staffName` TEXT NOT NULL,
                    `orderId` TEXT,
                    `createdAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent(),
            )
        }
    }

    // v4 added pending reservation action queue for offline state transitions.
    val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `pending_reservation_action` (
                    `rowId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `reservationId` TEXT NOT NULL,
                    `action` TEXT NOT NULL,
                    `payloadJson` TEXT,
                    `attemptCount` INTEGER NOT NULL DEFAULT 0,
                    `createdAt` INTEGER NOT NULL
                )
                """.trimIndent(),
            )
        }
    }

    // v3 added inventory purchase orders and transfer drafts for offline workflows.
    val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `purchase_orders` (
                    `id` TEXT NOT NULL,
                    `venueId` TEXT NOT NULL,
                    `supplierName` TEXT NOT NULL,
                    `status` TEXT NOT NULL,
                    `notes` TEXT,
                    `expectedDate` TEXT,
                    `itemsJson` TEXT,
                    `createdAt` TEXT NOT NULL,
                    `createdByName` TEXT NOT NULL,
                    `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent(),
            )

            database.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `inventory_transfers` (
                    `id` TEXT NOT NULL,
                    `venueId` TEXT NOT NULL,
                    `fromLocationName` TEXT NOT NULL,
                    `toLocationName` TEXT NOT NULL,
                    `status` TEXT NOT NULL,
                    `notes` TEXT,
                    `itemsJson` TEXT,
                    `createdAt` TEXT NOT NULL,
                    `createdByName` TEXT NOT NULL,
                    `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent(),
            )
        }
    }

    // v5 — offline-first Corte A: espejo en disco de payloads de solo-lectura
    // (catálogo, mesas, menús) para que un reinicio en modo avión cargue todo.
    val MIGRATION_4_5 = object : Migration(4, 5) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `cached_payloads` (
                    `cache_key` TEXT NOT NULL,
                    `venue_id` TEXT NOT NULL,
                    `json` TEXT NOT NULL,
                    `updated_at` INTEGER NOT NULL,
                    PRIMARY KEY(`cache_key`)
                )
                """.trimIndent(),
            )
        }
    }

    // v6 — offline-first Corte B: outbox de intents (comandas/mesas offline)
    // reproducido contra POST /mobile/venues/:id/sync/intents al reconectar.
    val MIGRATION_5_6 = object : Migration(5, 6) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `pos_sync_intents` (
                    `id` TEXT NOT NULL,
                    `venue_id` TEXT NOT NULL,
                    `seq` INTEGER NOT NULL,
                    `type` TEXT NOT NULL,
                    `payload_json` TEXT NOT NULL,
                    `status` TEXT NOT NULL,
                    `error_code` TEXT,
                    `message` TEXT,
                    `result_json` TEXT,
                    `created_at` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent(),
            )
        }
    }

    // v7 — fija el actor original de cada intent para que un replay posterior
    // nunca quede atribuido a otra sesión del mismo dispositivo.
    val MIGRATION_6_7 = object : Migration(6, 7) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL("ALTER TABLE `pos_sync_intents` ADD COLUMN `staff_id` TEXT")
        }
    }

    /**
     * Guarda POR QUÉ el server rechazó una acción de reserva encolada.
     *
     * La cuarentena sólo podía enseñar una guía genérica por tipo de acción. El
     * motivo real —medido en la tablet: "Esta reservación requiere al menos 60
     * minutos de anticipación"— se quedaba en un log que nadie lee, y quien
     * tiene que resolverlo se quedaba adivinando. iOS ya lo guardaba.
     */
    val MIGRATION_7_8 = object : Migration(7, 8) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL("ALTER TABLE `pending_reservation_action` ADD COLUMN `lastError` TEXT")
        }
    }

    /**
     * La cola de pagos conserva el TIPO DE PAGO del catálogo.
     *
     * Antes sólo guardaba `method`, así que una venta con "Uber Eats" cobrada sin
     * red se reproducía como EFECTIVO —callada— y la protección anti-duplicados
     * impedía corregirla después. Aditiva y nullable: los pagos ya encolados
     * siguen subiendo igual.
     */
    val MIGRATION_8_9 = object : Migration(8, 9) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL("ALTER TABLE `pending_payments` ADD COLUMN `tenderTypeId` TEXT")
            database.execSQL("ALTER TABLE `pending_payments` ADD COLUMN `tenderRevision` INTEGER")
        }
    }

    /**
     * La cola de pagos conserva EL CLIENTE de la venta.
     *
     * Un cobro rápido ("Otro importe") hecho sin red perdía al cliente al
     * reproducirse: el `orderRequestJson` que sí lo llevaba sólo existe cuando la
     * venta tiene productos. La venta aterrizaba anónima —sin historial, sin CFDI y
     * sin atribución— y nadie se enteraba, porque el ticket ya había salido bien.
     * Aditiva y nullable: los pagos ya encolados siguen subiendo igual.
     */
    val MIGRATION_9_10 = object : Migration(9, 10) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL("ALTER TABLE `pending_payments` ADD COLUMN `customerId` TEXT")
        }
    }

    /**
     * v11 — el catálogo de artículos que se pueden declarar como merma, por sucursal.
     *
     * Aditiva: una tabla nueva, nada que migrar. Hoy el inventario de la app vive EN
     * MEMORIA, así que sin esto buscar un artículo para declarar una merma sería
     * online-only — lo contrario de lo que pide `todo-funciona-sin-red.md`.
     *
     * 🔴 El `CREATE TABLE` sale de [WasteSql], la MISMA constante que ejecuta
     * `WasteCatalogSqlTest` contra SQLite de verdad: no hay dos cadenas que se puedan
     * desincronizar.
     */
    val MIGRATION_10_11 = object : Migration(10, 11) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL(WasteSql.CREAR_TABLA_CATALOGO)
        }
    }

    /**
     * v12 — la cola durable de mermas por subir, con el folio como llave.
     *
     * Aditiva: una tabla nueva, nada que migrar. La merma se escribe aquí ANTES de tocar la red
     * (`todo-funciona-sin-red.md`, pregunta 2), así que un proceso que muere entre el toque y el
     * POST no pierde nada. NO usa `sync_intents`: ese outbox es FIFO de órdenes (spec §5).
     *
     * 🔴 El `CREATE TABLE` es el de la v12, CONGELADO en [PendingWasteSql]: con la tabla de hoy, un aparato que viene de la v11 o
     * antes tronaría en [MIGRATION_27_28] por columna repetida. `WasteMigracionTest` lo compara contra el esquema que Room exportó.
     */
    val MIGRATION_11_12 = object : Migration(11, 12) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL(PendingWasteSql.CREAR_TABLA_V12)
        }
    }

    /**
     * v13 — etapa 3 del KDS (3.5, D7/D8): dos tablas nuevas, nada que migrar. La caja escribe la entrega ANTES de conectar
     * y la pantalla escribe la comanda ANTES de acusar (`todo-funciona-sin-red.md`, pregunta 2).
     *
     * 🔴 El `CREATE TABLE` sale de [KdsLanSql], las MISMAS constantes que ejecuta `KdsLanSqlTest`, y `KdsLanMigracionTest`
     * las compara contra el esquema que Room exporta.
     */
    val MIGRATION_12_13 = object : Migration(12, 13) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL(KdsLanSql.CREAR_ENTREGAS)
            database.execSQL(KdsLanSql.CREAR_TICKETS)
        }
    }

    /** F04: estado de instalación independiente de operaciones eliminables. */
    val MIGRATION_13_14 = object : Migration(13, 14) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(CREATE_SYNC_SEQUENCE_SQL)
            db.execSQL(SEED_SYNC_SEQUENCE_SQL)
        }
    }

    /** H1: preserva la etiqueta del pago parcial; filas anteriores siguen como FULLPAYMENT. */
    val MIGRATION_14_15 = object : Migration(14, 15) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE pending_payments ADD COLUMN splitType TEXT NOT NULL DEFAULT 'FULLPAYMENT'")
        }
    }

    /** Q15 appended after H1 15; legacy evidence remains NULL. */
    val MIGRATION_15_16 = object : Migration(15, 16) {
        override fun migrate(db: SupportSQLiteDatabase) {
            Q15_MIGRATION_SQL.forEach(db::execSQL)
            restaurarReferenciasQ15(db)
        }
    }

    /** Las dos variantes17 conservan su evidencia; se completa sólo la columna o tabla que les falta. */
    val MIGRATION_17_18 = object : Migration(17, 18) {
        override fun migrate(db: SupportSQLiteDatabase) {
            val tieneCaja = db.query("PRAGMA table_info(pending_payments)", emptyArray()).use { columnas ->
                var encontrada = false
                while (columnas.moveToNext()) if (columnas.getString(1) == "cashDrawerSessionId") encontrada = true
                encontrada
            }
            if (!tieneCaja) db.execSQL("ALTER TABLE pending_payments ADD COLUMN cashDrawerSessionId TEXT")
            db.execSQL(com.avoqado.pos.sync.data.SALES_NOTICE_CREATE_SQL)
        }
    }

    /**
     * v19 — D1 «fotocopia del ticket» (28-oct): la copia de los renglones del papel de una parte, en columna propia y nula. Nada que
     * migrar: una fila vieja no recibe una copia inventada y sube como hoy.
     */
    val MIGRATION_18_19 = object : Migration(18, 19) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE pending_payments ADD COLUMN lineasDelTicketJson TEXT")
        }
    }

    /**
     * v20 — máquina de efectivo (fase 1a, R4-1): una tabla nueva, nada que migrar. Cada intento de cobro en la QuickPay se
     * guarda ANTES del `paycash`, y su desenlace con `subido = false` en un solo `UPDATE`: la tabla es la cola propia de la
     * máquina (no toca `pending_payments`).
     *
     * 🔴 El `CREATE TABLE` sale de [CobroEnMaquinaSql], la MISMA constante que ejecutan las pruebas contra SQLite de verdad, y
     * `CobroEnMaquinaMigracionTest` la compara contra el esquema que Room exporta. Sin índices: el «un intento abierto por
     * venta» lo cuida `CobroEnMaquinaDao.abrirIntento` en una transacción.
     */
    val MIGRATION_19_20 = object : Migration(19, 20) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(CobroEnMaquinaSql.CREAR_TABLA_V20)
        }
    }

    /**
     * v21 — máquina de efectivo (C4): `cobros_en_maquina.respuestaServidor`, la última respuesta final del SERVIDOR (el eco del
     * cierre, la decisión del gerente o el 409/422 con su incidencia). Columna nula: una fila vieja no la tiene y nada se migra.
     * Deja de sobrecargar `cancelPedido`, que vuelve a ser sólo lo que pidió la PC.
     */
    val MIGRATION_20_21 = object : Migration(20, 21) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(CobroEnMaquinaSql.MIGRAR_20_21)
        }
    }

    /**
     * v22 — máquina de efectivo (Codex código r1 y la adaptación al rediseño del SERVIDOR): seis columnas en `cobros_en_maquina`
     * (emparejamiento del intento, renglones congelados, desenlace del SERVIDOR, cierre tardío, lo que se le debe al cliente y la
     * versión de la duda). El SQL sale de [CobroEnMaquinaSql.MIGRAR_21_22]; `CobroEnMaquinaMigracionTest` lo corre sobre SQLite.
     */
    val MIGRATION_21_22 = object : Migration(21, 22) {
        override fun migrate(db: SupportSQLiteDatabase) {
            CobroEnMaquinaSql.MIGRAR_21_22.forEach(db::execSQL)
        }
    }

    /**
     * v23 — máquina de efectivo (Codex código r3 #13 y #6): dos columnas en `cobros_en_maquina`, las huellas de TODO lo que llegó de
     * cada folio (el texto del diario se recorta; esto no) y la comanda de cocina congelada al empezar. El SQL sale de
     * [CobroEnMaquinaSql.MIGRAR_22_23]; `CobroEnMaquinaMigracionTest` lo corre sobre SQLite.
     */
    val MIGRATION_22_23 = object : Migration(22, 23) {
        override fun migrate(db: SupportSQLiteDatabase) {
            CobroEnMaquinaSql.MIGRAR_22_23.forEach(db::execSQL)
        }
    }

    /**
     * v24 — máquina de efectivo (Codex código POS r7): la evidencia FÍSICA de cada folio en cuatro columnas de `cobros_en_maquina` que sólo
     * crecen (lo más que contó la máquina, su primer cierre, el cambio que confirmó y si alguna vez se contradijo). El papel ya no lee el
     * diario, que se recorta. El SQL sale de [CobroEnMaquinaSql.MIGRAR_23_24]; `CobroEnMaquinaMigracionTest` lo corre sobre SQLite.
     */
    val MIGRATION_23_24 = object : Migration(23, 24) {
        override fun migrate(db: SupportSQLiteDatabase) {
            CobroEnMaquinaSql.MIGRAR_23_24.forEach(db::execSQL)
        }
    }

    /**
     * v25 — redondeo de efectivo (27-nov): el ajuste de caja del cobro y su modo en `pending_payments`, y la parte de ajuste de cada
     * movimiento del cajón. Nada que migrar: una fila vieja queda con 0/NULL y sube exactamente como hoy (sin redondeo). Codex POS r3
     * #2: la llave del cobro de cada movimiento del cajón y si se sabe; una fila vieja queda «no se sabe» y se parea por importe.
     */
    val MIGRATION_24_25 = object : Migration(24, 25) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE pending_payments ADD COLUMN cashRoundingCents INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE pending_payments ADD COLUMN cashRoundingMode TEXT")
            db.execSQL("ALTER TABLE cash_drawer_events ADD COLUMN roundingCents INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE cash_drawer_events ADD COLUMN paymentIdempotencyKey TEXT")
            db.execSQL("ALTER TABLE cash_drawer_events ADD COLUMN paymentKeyKnown INTEGER NOT NULL DEFAULT 0")
        }
    }

    /**
     * v26 — hz:7790b122:D2: los fallos del SERVIDOR (5xx, corte, 409, error) se cuentan aparte de los del camino (408/429). Una
     * venta que ya venía en cola arranca en 0: lo que ya juntó con 429 no cuenta para el tope corto.
     */
    val MIGRATION_25_26 = object : Migration(25, 26) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE pending_payments ADD COLUMN fallosDelServidor INTEGER NOT NULL DEFAULT 0")
        }
    }

    /**
     * v27 — varias cajas por sucursal (hz:de3ca3e4:D1): de qué caja es cada sesión del cajón. Aditiva: una fila vieja queda con
     * `cajaId` NULL, que es la «Caja principal», lo único que existía. Y de qué caja del aparato empezó cada cobro de la cola
     * (`pending_payments.cajaDelCobro`). `MigracionCajaDeLaSesionTest` la corre sobre SQLite.
     */
    val MIGRATION_26_27 = object : Migration(26, 27) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE cash_drawer_sessions ADD COLUMN cajaId TEXT")
            // Task 15: la caja del aparato con la que empezó cada cobro de la cola (NULL = cobro de antes: sube sin el campo).
            db.execSQL("ALTER TABLE pending_payments ADD COLUMN cajaDelCobro TEXT")
        }
    }

    /**
     * v28 — permisos 4e-4 (hz:1c2e2347:D7): el PIN del gerente atado al folio de una merma, guardado con su fila. Aditiva: una fila
     * vieja queda con `autorizacion` NULL y se manda sin el campo, como siempre. `MigracionPinDeLaMermaTest` la corre sobre SQLite.
     */
    val MIGRATION_27_28 = object : Migration(27, 28) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE pending_waste ADD COLUMN autorizacion TEXT")
        }
    }

    /** v29 — las checadas del reloj guardadas sin internet (hz:45c542ef:D4). Tabla nueva: nada que migrar. `MigracionDeLasChecadasTest`. */
    val MIGRATION_28_29 = object : Migration(28, 29) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(com.avoqado.pos.timeclock.data.ChecadasPendientesSql.CREAR_TABLA)
            db.execSQL(com.avoqado.pos.timeclock.data.ChecadasPendientesSql.CREAR_INDICE)
        }
    }

    /** v30 — a qué hora se cobró cada venta del cajón (hz:ddb06eb6:D2). Aditiva: una fila vieja queda NULL y enseña su hora de siempre. */
    val MIGRATION_29_30 = object : Migration(29, 30) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE cash_drawer_events ADD COLUMN horaDelCobro INTEGER")
        }
    }

    /** v31 — quién abrió el cajón sin una venta (hz:e255fb63:D1). Tabla nueva: nada que migrar. `MigracionDelCajonSinVentaTest`. */
    val MIGRATION_30_31 = object : Migration(30, 31) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(com.avoqado.pos.cashdrawer.sinventa.AperturasSinVentaSql.CREAR_TABLA)
        }
    }

    /** Identity-only legacy link, inside the migration transaction. Evidence and monetary fields stay NULL. */
    fun restaurarReferenciasQ15(db: SupportSQLiteDatabase) {
        fun tabla(nombre: String, venueCol: String, originalCol: String, payload: Boolean) {
            var cursor: String? = null
            while (true) {
                val tipo = if (payload) " AND type='PAY_CASH'" else ""
                val rows = db.query("SELECT id,$venueCol,$originalCol FROM $nombre WHERE capturedOrderRef IS NULL$tipo AND (? IS NULL OR id>?) ORDER BY id ASC LIMIT 50", arrayOf(cursor,cursor)).use { result ->
                    buildList {
                        while (result.moveToNext()) add(Triple(result.getString(0),result.getString(1),result.getString(2)))
                    }
                }
                for ((id,venue,original) in rows) {
                    val ref = if (payload) original?.let(::referenciaOriginalDelCobro) else original?.takeIf { it.isNotBlank() }
                    if (ref != null && !venue.isNullOrBlank()) {
                        db.execSQL("UPDATE $nombre SET capturedOrderRef=? WHERE id=? AND $venueCol=? AND capturedOrderRef IS NULL",arrayOf(ref,id,venue))
                    }
                }
                if (rows.size < 50) break
                cursor = rows.last().first
            }
        }
        tabla("pending_payments","venueId","orderId",false)
        tabla("pos_sync_intents","venue_id","payload_json",true)
    }

    val MIGRATION_16_17 = object : Migration(16, 17) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(com.avoqado.pos.sync.data.SALES_NOTICE_CREATE_SQL)
        }
    }

}
