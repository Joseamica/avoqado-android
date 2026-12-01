package com.avoqado.pos.escritorio

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.escritorio.Bitacora
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertSame

/**
 * hz:52819893:D4 en WINDOWS: cada pantalla de cobro es un hijo del inyector (HiltViewModelEscritorio), y el plano la destruye. El aviso
 * del cambio tiene que ser el MISMO para la pantalla nueva: Guice crea el @Singleton en el inyector raíz, no en el hijo.
 */
class AvisoDelCambioUnoPorAppTest {
    @Test fun `dos pantallas de cobro comparten el aviso del cambio`() {
        val carpeta = Files.createTempDirectory("Avoqado POS aviso del cambio")
        Bitacora.iniciar(carpeta)
        val actividad = ActividadDeEscritorio(carpeta)
        Escritorio.instalar(actividad, Inyector.crear(actividad))
        val almacen = ViewModelStore()
        fun avisosDeUnaPantalla(nombre: String): Any {
            val vm = Escritorio.crearViewModel(PaymentFlowViewModel::class.java, SavedStateHandle()).also { almacen.put(nombre, it) }
            return PaymentFlowViewModel::class.java.getDeclaredField("avisosDeCambio").apply { isAccessible = true }.get(vm)
        }
        try {
            assertSame(avisosDeUnaPantalla("antes-del-plano"), avisosDeUnaPantalla("despues-del-plano"))
        } finally {
            almacen.clear()
        }
    }
}
