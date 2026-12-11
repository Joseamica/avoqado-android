package com.avoqado.pos.escritorio

import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.pos.bloqueo.CandadoDePantalla
import com.avoqado.pos.bloqueo.FuenteRealDelCandado
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.dactilar.DedoAPin
import java.nio.file.Files
import javax.inject.Provider
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * El dedo (hz:45c542ef:D1) en el inyector REAL de escritorio (Guice): la autorización del gerente lo recibe por un `Provider` (el
 * dedo baja su lista con el cliente HTTP que usa el coordinador: sin él, un ciclo) y el candado lo recibe directo, con la conexión
 * que decide si el dedo pregunta primero al SERVIDOR. Si Guice no los armara, en WINDOWS el dedo no haría nada en esos teclados.
 */
class DedoEnElInyectorTest {
    private fun campo(objeto: Any, tipo: Class<*>, nombre: String): Any? =
        tipo.getDeclaredField(nombre).apply { isAccessible = true }.get(objeto)

    private fun conInyector(prueba: (com.google.inject.Injector) -> Unit) {
        val carpeta = Files.createTempDirectory("Avoqado POS dedo")
        try {
            prueba(Inyector.crear(ActividadDeEscritorio(carpeta)))
        } finally {
            carpeta.toFile().deleteRecursively()
        }
    }

    @Test
    fun `el inyector arma ManagerOverrideCoordinator con su DedoAPin`() = conInyector { inyector ->
        val coordinador = inyector.getInstance(ManagerOverrideCoordinator::class.java)
        val proveedor = campo(coordinador, ManagerOverrideCoordinator::class.java, "dedoAPin")

        assertIs<DedoAPin>(assertIs<Provider<*>>(proveedor).get())
    }

    @Test
    fun `el inyector arma el candado con su DedoAPin y la conexion`() = conInyector { inyector ->
        val candado = inyector.getInstance(CandadoDePantalla::class.java)
        val fuente = assertIs<FuenteRealDelCandado>(campo(candado, CandadoDePantalla::class.java, "fuente"))

        assertIs<DedoAPin>(campo(candado, CandadoDePantalla::class.java, "dedoAPin"))
        assertSame(inyector.getInstance(ConnectivityMonitor::class.java), campo(fuente, FuenteRealDelCandado::class.java, "conexion"))
    }
}
