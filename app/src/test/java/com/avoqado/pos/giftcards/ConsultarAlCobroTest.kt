package com.avoqado.pos.giftcards

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.payment.PaymentFlowConSaldoTest
import com.avoqado.pos.giftcards.domain.*
import kotlinx.coroutines.test.runTest
import org.junit.*
import org.junit.Assert.*

class ConsultarAlCobroTest {
    @get:Rule val main=MainDispatcherRule()
    private val f=PaymentFlowConSaldoTest()
    @Before fun preparar()=f.setUp()
    @After fun cerrar()=f.tearDown()
    @Test fun pruebaPreseleccionadaNoSaltaT4NiT6()=runTest {
        var aperturas=0
        val vm=f.vm()
        assertTrue(vm.abrirSaldoDesdeConsultar(f.identified,vm.toqueActual){aperturas++})
        assertEquals(1,aperturas)
        f.cart=f.cart.copy(creacionIncierta="x")
        assertFalse(vm.abrirSaldoDesdeConsultar(f.identified,vm.toqueActual){aperturas++})
        f.cart=f.cart.copy(creacionIncierta=null,vinoDeCarritoGuardado=true)
        assertFalse(vm.abrirSaldoDesdeConsultar(f.identified,vm.toqueActual){aperturas++})
        f.cart=f.cart.copy(vinoDeCarritoGuardado=false)
        f.connected.value=false
        assertFalse(vm.abrirSaldoDesdeConsultar(f.identified,vm.toqueActual){aperturas++})
        assertEquals(1,aperturas)
    }

    /** D7 A-T0.27 (hz:ca384958:D7): la cajera toca otra forma de pago mientras se refresca la fila del saldo: la preselección ya no abre. */
    @Test fun `D7 A-T0_27 un toque durante el refresco gana a la preseleccion`()=runTest {
        val vm=f.vm()
        val desde=vm.toqueActual
        vm.anularToquesPendientes() // p. ej. abrió «Personalizado» mientras se refrescaba la fila
        assertFalse(vm.abrirSaldoDesdeConsultar(f.identified,desde){fail("no abre la hoja del saldo")})
        assertTrue(vm.abrirSaldoDesdeConsultar(f.identified,vm.toqueActual){})
    }
}
