package com.avoqado.pos.settings.domain

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.pos.data.ActiveCartState
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Tanda B del bloque Rápido (hz:66afeac5): el candado del modo de la caja. */
class CambioDeModoTest {

    private val modo = MutableStateFlow(PosMode.RETAIL)
    private val pos: PosModeManager = mockk(relaxed = true) { every { currentMode } returns modo }
    private val roles: RoleManager = mockk(relaxed = true)
    private val pinPrendido = MutableStateFlow(true)
    private val ajustes: TpvSettingsRepository = mockk(relaxed = true) { every { managerPinOverrideEnabled } returns pinPrendido }
    private val coord: ManagerOverrideCoordinator = mockk(relaxed = true)
    private val carrito = ActiveCartState()
    private val dueñoDeCobrar = Any()
    private var sucursal: String? = "v1"
    private var generacion = 5L
    private val storage: SecureStorage = mockk(relaxed = true) {
        every { venueId } answers { sucursal }
        every { generacion } answers { this@CambioDeModoTest.generacion }
        // El candado de verdad: corre la escritura sólo si sigue la misma sesión.
        every { siSigueLaGeneracion(any(), any()) } answers {
            if (firstArg<Long>() == this@CambioDeModoTest.generacion) { secondArg<() -> Unit>()(); true } else false
        }
    }
    private val cambio = CambioDeModo(pos, roles, ajustes, coord, carrito, storage)

    private fun conPermiso(si: Boolean) = every { roles.canChangeDeviceMode } returns si

    @Test fun `P1 con el permiso cambia directo, sin PIN`() = runTest {
        conPermiso(true)
        assertEquals(ResultadoDelCambio.Cambiado, cambio.cambiar(PosMode.RESTAURANT))
        verify { pos.switchMode(PosMode.RESTAURANT, "v1") }
        coVerify(exactly = 0) { coord.preauthorize(any(), any(), any()) }
    }

    @Test fun `P1 sin permiso y con PIN prendido - autoriza, cambia y tira el token`() = runTest {
        conPermiso(false)
        coEvery { coord.preauthorize(PERMISO_CAMBIAR_MODO, any(), any()) } returns true
        assertEquals(ResultadoDelCambio.Cambiado, cambio.cambiar(PosMode.RESTAURANT))
        verifyOrder { pos.switchMode(PosMode.RESTAURANT, "v1"); coord.descartarPreautorizado(PERMISO_CAMBIAR_MODO) }
    }

    @Test fun `P1 canceló o sin internet - no cambia y no queda token`() = runTest {
        conPermiso(false)
        coEvery { coord.preauthorize(any(), any(), any()) } returns false
        assertEquals(ResultadoDelCambio.Cancelado, cambio.cambiar(PosMode.RESTAURANT))
        verify(exactly = 0) { pos.switchMode(any(), any()) }
        verify { coord.descartarPreautorizado(PERMISO_CAMBIAR_MODO) }
    }

    @Test fun `P1 si mientras se pide el PIN cambia la sucursal, no cambia el modo`() = runTest {
        conPermiso(false)
        coEvery { coord.preauthorize(any(), any(), any()) } answers { sucursal = "v2"; true }
        assertEquals(ResultadoDelCambio.Cancelado, cambio.cambiar(PosMode.RESTAURANT))
        verify(exactly = 0) { pos.switchMode(any(), any()) }
    }

    @Test fun `P1 si mientras se pide el PIN entra otra persona en la misma sucursal, no cambia el modo`() = runTest {
        conPermiso(false)
        coEvery { coord.preauthorize(any(), any(), any()) } answers { generacion = 6L; true }
        assertEquals(ResultadoDelCambio.Cancelado, cambio.cambiar(PosMode.RESTAURANT))
        verify(exactly = 0) { pos.switchMode(any(), any()) }
    }

    @Test fun `P1 si mientras se pide el PIN otro cambia el modo, no lo pisa`() = runTest {
        conPermiso(false)
        coEvery { coord.preauthorize(any(), any(), any()) } answers { modo.value = PosMode.RESERVATIONS; true }
        assertEquals(ResultadoDelCambio.Cancelado, cambio.cambiar(PosMode.RESTAURANT))
        verify(exactly = 0) { pos.switchMode(any(), any()) }
    }

    @Test fun `P1 si mientras se pide el PIN entra un producto al carrito de Cobrar, no cambia`() = runTest {
        conPermiso(false)
        coEvery { coord.preauthorize(any(), any(), any()) } answers { carrito.reclamarCobrar(dueñoDeCobrar, 1); true }
        assertEquals(ResultadoDelCambio.Aviso(AVISO_VENTA_EN_CURSO_CAMBIAR_MODO), cambio.cambiar(PosMode.RESTAURANT))
        verify(exactly = 0) { pos.switchMode(any(), any()) }
    }

    @Test fun `sin permiso y con el PIN apagado - le dice a quién pedírselo`() = runTest {
        conPermiso(false)
        pinPrendido.value = false
        assertEquals(ResultadoDelCambio.Aviso(AVISO_SIN_PERMISO_CAMBIAR_MODO), cambio.cambiar(PosMode.RESTAURANT))
        coVerify(exactly = 0) { coord.preauthorize(any(), any(), any()) }
    }

    @Test fun `sin pedir PIN (activar reservas) y sin permiso - no abre el teclado aunque el PIN esté prendido`() = runTest {
        conPermiso(false)
        assertEquals(ResultadoDelCambio.Aviso(AVISO_SIN_PERMISO_CAMBIAR_MODO), cambio.cambiar(PosMode.RESERVATIONS, pedirPin = false))
        coVerify(exactly = 0) { coord.preauthorize(any(), any(), any()) }
        verify(exactly = 0) { pos.switchMode(any(), any()) }
    }

    @Test fun `P1 con una venta a medias en Cobrar no cambia aunque tenga el permiso`() = runTest {
        conPermiso(true)
        carrito.reclamarCobrar(dueñoDeCobrar, 2)
        assertEquals(ResultadoDelCambio.Aviso(AVISO_VENTA_EN_CURSO_CAMBIAR_MODO), cambio.cambiar(PosMode.RESTAURANT))
        verify(exactly = 0) { pos.switchMode(any(), any()) }
    }

    @Test fun `P1 el carrito de otra pantalla (catálogo de la mesa) no tapa ni inventa la venta de Cobrar`() = runTest {
        conPermiso(true)
        carrito.reclamarCobrar(dueñoDeCobrar, 2)
        carrito.update(0, "$0.00") // otra copia del carrito (la de la mesa) escribe el espejo viejo
        assertEquals(ResultadoDelCambio.Aviso(AVISO_VENTA_EN_CURSO_CAMBIAR_MODO), cambio.cambiar(PosMode.RESTAURANT))
        carrito.soltarCobrar(Any()) // otro dueño no la suelta
        assertEquals(ResultadoDelCambio.Aviso(AVISO_VENTA_EN_CURSO_CAMBIAR_MODO), cambio.cambiar(PosMode.RESTAURANT))
        carrito.soltarCobrar(dueñoDeCobrar)
        assertEquals(ResultadoDelCambio.Cambiado, cambio.cambiar(PosMode.RESTAURANT))
    }

    @Test fun `P1 una copia vieja del carrito que sigue viva tras recrearse la navegación no cuenta (Codex b1 #1)`() = runTest {
        conPermiso(true)
        val vieja = Any()
        carrito.navegacionActual("v1:retail")
        carrito.reclamarCobrar(vieja, 2)
        carrito.navegacionActual("v1:retail+reservas") // cambió el modo o se activaron las reservas: la navegación se recreó
        carrito.publicarCobrar(vieja, 3)     // la copia vieja publica tarde (llegó la lista de vendedores)
        assertEquals(ResultadoDelCambio.Cambiado, cambio.cambiar(PosMode.RESTAURANT))

        val nueva = Any()
        carrito.reclamarCobrar(nueva, 1)     // la pestaña Cobrar nueva se pinta con su venta
        carrito.publicarCobrar(vieja, 0)     // y la vieja no la tapa
        modo.value = PosMode.RETAIL
        assertEquals(ResultadoDelCambio.Aviso(AVISO_VENTA_EN_CURSO_CAMBIAR_MODO), cambio.cambiar(PosMode.RESTAURANT))
    }

    @Test fun `P1 girar la tablet no borra la venta de Cobrar (Codex b2 #1)`() = runTest {
        conPermiso(true)
        carrito.navegacionActual("v1:retail")
        carrito.reclamarCobrar(dueñoDeCobrar, 2)
        carrito.navegacionActual("v1:retail")  // la pantalla se recrea con la misma llave; Cobrar no se pinta (está en Más)
        assertEquals(ResultadoDelCambio.Aviso(AVISO_VENTA_EN_CURSO_CAMBIAR_MODO), cambio.cambiar(PosMode.RESTAURANT))
    }

    @Test fun `P1 si la sesión se cierra justo antes de escribir, no guarda el modo (Codex b2 #2)`() = runTest {
        conPermiso(true)
        every { storage.siSigueLaGeneracion(any(), any()) } returns false
        assertEquals(ResultadoDelCambio.Cancelado, cambio.cambiar(PosMode.RESTAURANT))
        verify(exactly = 0) { pos.switchMode(any(), any()) }
    }

    @Test fun `P1 el modo se guarda en la sucursal donde se pidió aunque la sesión se cierre durante el PIN (Codex b1 #2)`() = runTest {
        conPermiso(false)
        coEvery { coord.preauthorize(any(), any(), any()) } returns true
        assertEquals(ResultadoDelCambio.Cambiado, cambio.cambiar(PosMode.RESTAURANT))
        verify { pos.switchMode(PosMode.RESTAURANT, "v1") }
    }

    @Test fun `sin sucursal (sin sesión) no cambia el modo`() = runTest {
        conPermiso(true)
        sucursal = null
        assertEquals(ResultadoDelCambio.Cancelado, cambio.cambiar(PosMode.RESTAURANT))
        verify(exactly = 0) { pos.switchMode(any(), any()) }
    }

    @Test fun `tocar el modo que ya está no pide nada`() = runTest {
        conPermiso(false)
        assertEquals(ResultadoDelCambio.Cambiado, cambio.cambiar(PosMode.RETAIL))
        coVerify(exactly = 0) { coord.preauthorize(any(), any(), any()) }
        verify(exactly = 0) { pos.switchMode(any(), any()) }
    }
}
