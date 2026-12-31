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
    /** hz:308c6202:D1. Default para las pruebas que la construyen a mano. */
    private val papel: PapelDeApertura? = null,
) {
    /** Lo que decidió la puerta y la caja del aparato con la que decidió (`cajaDelCobro`: `PRINCIPAL`, `NINGUNA`, el id o null). */
    data class Revision(val cajaDelCobro: String?, val decision: DecisionDeCaja)

    suspend fun revisar(): Revision = decidirCon(runCatching { caja.cajaDelAparato() }.getOrNull(), seAbreAqui = true)

    /**
     * vc-r3-final #7 y #8: la puerta con la caja con que EMPEZÓ el cobro ([cajaDelCobro], congelada), para que la puerta y el envío
     * lean la misma. null = no se conocía: la de hoy, como [revisar] (el envío también usa la de hoy). Si el aparato cambió de caja a
     * media venta: «Ninguna» pasa; otra caja cerrada sólo avisa, porque abrir desde la hoja abre la caja de HOY, no la del cobro.
     */
    suspend fun revisar(cajaDelCobro: String?): Revision {
        val congelada = cajaDelCobro?.takeIf { it.isNotBlank() } ?: return revisar()
        val hoy = runCatching { caja.cajaDelAparato() }.getOrNull()
        if (hoy?.paraElCobro == congelada) return decidirCon(hoy, seAbreAqui = true)
        // ponytail: el aparato sólo conoce el nombre de SU caja de hoy; el de otra caja no se sabe y el aviso dice «del cobro».
        val delCobro = when (congelada) {
            CAJA_NINGUNA -> CajaDelAparato(nombre = "", ninguna = true)
            CAJA_PRINCIPAL -> CajaDelAparato(nombre = "")
            else -> CajaDelAparato(id = congelada, nombre = "del cobro")
        }
        return decidirCon(delCobro, seAbreAqui = false)
    }

    private suspend fun decidirCon(delAparato: CajaDelAparato?, seAbreAqui: Boolean): Revision {
        val abierta = if (delAparato == null || delAparato.ninguna) false else try {
            caja.sesionVigenteDeLaCaja(delAparato.id?.takeIf { it.isNotBlank() }) != null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Room ilegible: no se frena una venta por un fallo interno; el SERVIDOR la ubica con su red de seguridad.
            true
        }
        val puedeAbrir = seAbreAqui && runCatching { roles.canManageCashDrawer }.getOrDefault(false)
        return Revision(delAparato?.paraElCobro, PuertaDeLaCaja.decidir(delAparato, abierta, puedeAbrir))
    }

    /** La gaveta de un cobro por la caja con que empezó (sección 2). null = sin caja abierta: el cobro sale sin gaveta. */
    suspend fun sesionDelCobro(cajaDelCobro: String?): String? = caja.sesionVigenteDelCobro(cajaDelCobro)?.takeIf { it.isNotBlank() }

    suspend fun efectivoAntesDeAbrir(): EfectivoAntesDeAbrir? = caja.efectivoAntesDeAbrir()

    /**
     * Abre la caja del aparato desde el cobro: se guarda y encola en el aparato y regresa sin esperar al SERVIDOR (vc-r3-final #5,
     * [CashDrawerRepository.abrirSinEsperarAlServidor]). La subida la pide quien llama, aparte: [subirLaApertura].
     */
    suspend fun abrir(fondoCents: Int, pedido: PedidoDelPapel) {
        val abierta = caja.abrirSinEsperarAlServidor(fondoCents)
        papel?.alAbrir(abierta, pedido)
    }

    /** Cómo sale el interruptor del papel en la hoja de este cobro. */
    fun imprimeAlAbrir(): Boolean = papel?.prendido() ?: false

    /**
     * vc-r4 #2: ¿el SERVIDOR ya conoce la gaveta de la caja del cobro [cajaDelCobro]? No mientras su apertura siga en la cola (id
     * local sin alias: [CashDrawerRepository.idDeCajaParaElServidor]). Sin gaveta no hay nada que esperar. Sólo lee, no sube nada; un
     * fallo interno no frena la venta, como [decidirCon].
     */
    suspend fun aperturaEnElServidor(cajaDelCobro: String?): Boolean = try {
        val sesion = sesionDelCobro(cajaDelCobro)
        sesion == null || caja.idDeCajaParaElServidor(sesion) != null
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        true
    }

    /** Sube la cola del cajón (la apertura, antes que la venta, por la barrera de siempre). Nunca lanza. */
    suspend fun subirLaApertura() {
        caja.sincronizarCajonPrimero()
    }
}
