package com.avoqado.pos.tables.data

import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk

/** Colores de mesa por tiempo: el disco del ajuste en memoria. Uno por prueba, compartido por sus arranques en frío. */
internal fun coloresDeMesaEnMemoria(datos: MutableMap<String, String> = mutableMapOf()): SecureStorage =
    mockk<SecureStorage>(relaxed = true).also { s ->
        every { s.coloresDeMesa(any()) } answers { datos[firstArg()] }
        every { s.guardarColoresDeMesa(any(), any()) } answers { datos[firstArg()] = secondArg() }
    }
