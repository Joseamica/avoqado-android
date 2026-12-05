package com.avoqado.pos.tables

import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.tables.data.TableServiceRepository
import io.mockk.coEvery

/**
 * D16 (hz:0c7658c1:D16): con un repositorio de mentira, `markTableOccupiedLocally` corre la escritura de la cola (`encolarCon`) como
 * el de verdad, dentro de su misma escritura. Sin esto, la apertura sin red nunca llegaría al `OPEN_TABLE` en estas pruebas.
 */
fun TableServiceRepository.escribeConLaCola(): TableServiceRepository = also { repo ->
    coEvery { repo.markTableOccupiedLocally(any(), any(), any(), any(), any(), any()) } coAnswers {
        arg<(suspend (CachedPayloadEntity) -> Unit)?>(5)?.invoke(CachedPayloadEntity("tables:prueba", "prueba", "{}", 0L))
    }
}
