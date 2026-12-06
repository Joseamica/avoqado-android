package com.avoqado.pos.cashdrawer.data

import com.avoqado.pos.cashdrawer.domain.DecisionDeCaja
import com.avoqado.pos.cashdrawer.domain.EfectivoAntesDeAbrir
import com.avoqado.pos.cashdrawer.domain.PuertaDeLaCaja
import com.avoqado.pos.core.domain.RoleManager
import kotlinx.coroutines.CancellationException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 🔴 La puerta del cobro (Task 16, hz:de3ca3e4:D1): antes de crear orden o pago, ¿la caja de este aparato está abierta? La usan
 * «Cobrar» (`PaymentFlowViewModel`), el «Cambio» y «Vender tarjeta». Decide con lo que el aparato ya tiene (sondeo, caja guardada,
 * Room): nunca espera a la red. Los ViewModels la reciben con default null (pruebas viejas = sin puerta, como antes); Hilt y Guice
 * inyectan siempre ésta.
 */
@Singleton
class PuertaDelCobro @Inject constructor(
    private val caja: CashDrawerRepository,
    private val roles: RoleManager,
) {
    /** Lo que decidió la puerta y la caja del aparato con la que decidió (`cajaDelCobro`: `PRINCIPAL`, `NINGUNA`, el id o null). */
    data class Revision(val cajaDelCobro: String?, val decision: DecisionDeCaja)

    suspend fun revisar(): Revision {
        val delAparato = runCatching { caja.cajaDelAparato() }.getOrNull()
        val abierta = if (delAparato == null || delAparato.ninguna) false else try {
            caja.sesionVigenteDeLaCaja(delAparato.id?.takeIf { it.isNotBlank() }) != null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Room ilegible: no se frena una venta por un fallo interno; el SERVIDOR la ubica con su red de seguridad.
            true
        }
        val puedeAbrir = runCatching { roles.canManageCashDrawer }.getOrDefault(false)
        return Revision(delAparato?.paraElCobro, PuertaDeLaCaja.decidir(delAparato, abierta, puedeAbrir))
    }

    /** La gaveta de un cobro por la caja con que empezó (sección 2). null = sin caja abierta: el cobro sale sin gaveta. */
    suspend fun sesionDelCobro(cajaDelCobro: String?): String? = caja.sesionVigenteDelCobro(cajaDelCobro)?.takeIf { it.isNotBlank() }

    suspend fun efectivoAntesDeAbrir(): EfectivoAntesDeAbrir? = caja.efectivoAntesDeAbrir()

    /**
     * Abre la caja del aparato desde el cobro: se guarda y encola en el aparato y regresa sin esperar al SERVIDOR (vc-r3-final #5,
     * [CashDrawerRepository.abrirSinEsperarAlServidor]). La subida la pide quien llama, aparte: [subirLaApertura].
     */
    suspend fun abrir(fondoCents: Int) {
        caja.abrirSinEsperarAlServidor(fondoCents)
    }

    /** Sube la cola del cajón (la apertura, antes que la venta, por la barrera de siempre). Nunca lanza. */
    suspend fun subirLaApertura() {
        caja.sincronizarCajonPrimero()
    }
}
