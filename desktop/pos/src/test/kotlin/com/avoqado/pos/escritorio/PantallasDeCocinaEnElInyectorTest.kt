package com.avoqado.pos.escritorio

import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.pos.auth.presentation.AppState
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.kds.data.EstadoDePantallasDeCocina
import com.avoqado.pos.kds.data.PreparationDeliveryService
import com.avoqado.pos.printing.data.EntregaPorWifi
import com.avoqado.pos.printing.data.PantallasAlDia
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.ReplayDeComandasPendientes
import com.avoqado.pos.printing.data.ReplayDeEntregasKds
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain

/**
 * D6 de Flautas (20-nov, opción B): la franja «La pantalla de cocina de X no está conectada a internet» y el silencio del
 * «No salió» por orden salen de [EstadoDePantallasDeCocina] (lo que dice el servidor). Si el inyector de escritorio (Guice)
 * armara el despachador SIN ella, WINDOWS seguiría avisando en cada orden aunque Android no: esta prueba lo arma con el
 * inyector REAL y comprueba que es la misma instancia (@Singleton) que recibe `AppState`.
 */
class PantallasDeCocinaEnElInyectorTest {
    @Test
    fun `el inyector de escritorio arma el despachador con el estado de las pantallas de cocina`() {
        val carpeta = Files.createTempDirectory("Avoqado POS pantallas de cocina")
        try {
            val inyector = Inyector.crear(ActividadDeEscritorio(carpeta))
            val estado = inyector.getInstance(EstadoDePantallasDeCocina::class.java)
            val despachador = inyector.getInstance(ComandaDispatcher::class.java)
            val campo = ComandaDispatcher::class.java.getDeclaredField("estadoDePantallas").apply { isAccessible = true }

            assertSame(estado, campo.get(despachador), "sin ella, WINDOWS nunca callaría el aviso falso")
            assertSame(estado, inyector.getInstance(EstadoDePantallasDeCocina::class.java), "es @Singleton")
        } finally {
            carpeta.toFile().deleteRecursively()
        }
    }

    /**
     * D16 de Flautas: al liberar un tiempo, la caja espera el «sí» del servidor sólo si sabe qué estaciones son pantalla (el
     * mismo estado) y si está conectada, y la cola que la despierta. Sin ellas, WINDOWS seguiría avisando «Esa estación no tiene impresora».
     */
    @Test
    fun `el inyector de escritorio arma la liberacion de tiempos con el estado de las pantallas y la conexion`() {
        val carpeta = Files.createTempDirectory("Avoqado POS liberar tiempo")
        try {
            val inyector = Inyector.crear(ActividadDeEscritorio(carpeta))
            val servicio = inyector.getInstance(PreparationDeliveryService::class.java)
            fun campo(nombre: String) = PreparationDeliveryService::class.java.getDeclaredField(nombre).apply { isAccessible = true }.get(servicio)

            assertSame(inyector.getInstance(EstadoDePantallasDeCocina::class.java), campo("pantallas"))
            assertSame(inyector.getInstance(ConnectivityMonitor::class.java), campo("conexion"))
            // Opción B′: el ACK/REJECT de su intent la despierta. Armarla aquí también prueba que no hay ciclo en Guice.
            assertSame(inyector.getInstance(SyncOutbox::class.java), campo("outbox"))
        } finally {
            carpeta.toFile().deleteRecursively()
        }
    }

    /**
     * hz:74e85c6b:D2: la caja de WINDOWS también le manda sola a la pantalla lo que no recibió. Son parámetros opcionales: si el inyector no los
     * diera, la app abriría igual y nadie lo notaría hasta ver una comanda de más en papel, una ronda descartada en la cocina o la banda vieja.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `el inyector de escritorio arma lo que pone al dia a la pantalla de cocina`() {
        Dispatchers.setMain(StandardTestDispatcher())
        val carpeta = Files.createTempDirectory("Avoqado POS pantalla al dia")
        try {
            val inyector = Inyector.crear(ActividadDeEscritorio(carpeta))
            fun campo(de: Any, nombre: String) = de.javaClass.getDeclaredField(nombre).apply { isAccessible = true }.get(de)

            assertSame(inyector.getInstance(PantallasAlDia::class.java), campo(inyector.getInstance(ReplayDeEntregasKds::class.java), "pantallas"))
            assertSame(inyector.getInstance(EntregaPorWifi::class.java), campo(inyector.getInstance(ReplayDeComandasPendientes::class.java), "entregaPorWifi"))
            assertNotNull(campo(inyector.getInstance(SyncOutbox::class.java), "entregasKds"))
            assertSame(inyector.getInstance(PrinterService::class.java), inyector.getInstance(AppState::class.java).printerService)
        } finally {
            Dispatchers.resetMain()
            carpeta.toFile().deleteRecursively()
        }
    }
}
