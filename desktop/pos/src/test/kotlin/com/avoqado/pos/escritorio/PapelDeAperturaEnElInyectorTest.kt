package com.avoqado.pos.escritorio

import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.cashdrawer.data.PapelDeApertura
import com.avoqado.pos.cashdrawer.data.PuertaDelCobro
import com.avoqado.pos.cashdrawer.presentation.CashDrawerViewModel
import com.avoqado.pos.navigation.FormatterEntryPoint
import dagger.hilt.android.EntryPointAccessors
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertSame

/**
 * El papel del monto inicial (hz:308c6202:D1) en el inyector REAL de escritorio (Guice): la pantalla Caja, la puerta del cobro y la franja
 * usan el MISMO. Llega con default null: si Guice no lo armara, en WINDOWS el interruptor se vería y no saldría ningún papel.
 */
class PapelDeAperturaEnElInyectorTest {
    private fun campo(objeto: Any, nombre: String): Any? =
        objeto.javaClass.getDeclaredField(nombre).apply { isAccessible = true }.get(objeto)

    @Test
    fun `Caja, la puerta del cobro y la franja comparten el papel`() {
        val carpeta = Files.createTempDirectory("Avoqado POS papel")
        try {
            val actividad = ActividadDeEscritorio(carpeta)
            val inyector = Inyector.crear(actividad).also { Escritorio.instalar(actividad, it) }
            val papel = inyector.getInstance(PapelDeApertura::class.java)

            assertSame(papel, campo(inyector.getInstance(CashDrawerViewModel::class.java), "papelDeApertura"))
            assertSame(papel, campo(inyector.getInstance(PuertaDelCobro::class.java), "papel"))
            assertSame(papel, EntryPointAccessors.fromApplication(actividad, FormatterEntryPoint::class.java).papelDeApertura())
        } finally {
            carpeta.toFile().deleteRecursively()
        }
    }
}
