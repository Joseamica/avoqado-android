package com.avoqado.pos.core.domain

import com.avoqado.pos.core.data.local.SecureStorage
import kotlinx.serialization.Serializable
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Plan tiers, ranked. Mirrors the backend's base-plan tiers by EXACT name
 * (avoqado-server src/services/access/basePlan.service.ts). A name mismatch
 * fails silently, so never rename these.
 */
enum class PlanTier(val rank: Int, val displayLabel: String) {
    FREE(0, "Free"),
    PRO(1, "Pro"),
    PREMIUM(2, "Premium"),
    ENTERPRISE(3, "Enterprise"),
    ;

    companion object {
        /** Unknown/null raw values map to null → caller fails open. */
        fun fromStorage(raw: String?): PlanTier? {
            val normalized = raw?.trim()?.uppercase() ?: return null
            return entries.firstOrNull { it.name == normalized }
        }
    }
}

/** Server observation persisted as one venue-scoped record, including exact paid capabilities. */
@Serializable
data class PlanSnapshot(
    val tier: String? = null,
    val grandfathered: Boolean = false,
    val exempt: Boolean = false,
    val accessSchemaVersion: Int? = null,
    val accessObservedAt: String? = null,
    val grantedFeatureCodes: List<String>? = null,
    /** Plan más bajo que trae cada función en la versión vigente de los planes; "NONE" = ningún plan. Aditivo. */
    val planFeatureTiers: Map<String, String>? = null,
    /** Nombre de cada plan en la vigente ({"FREE": "Gratis", "PRO": "Pro", "PREMIUM": "Premium"} con la v1). Aditivo. */
    val planNames: Map<String, String>? = null,
    // Planes libres (A7 del SERVIDOR, `getVenuePlanInfo`): sólo llegan con una oferta v2 vigente; con la v1 van null. Aditivos.
    /** El plan de este negocio (id) y su nombre, en la versión de SU contrato. */
    val planId: String? = null,
    val planName: String? = null,
    /** Los planes que se venden (y el del negocio), con su nombre y su orden. */
    val planLadder: List<PlanDeLaEscalera>? = null,
    /** Qué plan (id) trae cada función, como se le vendería a ESTE negocio; "NONE" = ningún plan. */
    val planFeaturePlans: Map<String, String>? = null,
)

/**
 * Un plan de la escalera de planes libres, como lo manda el SERVIDOR (`planLadder`). Su `rango` no se lee a propósito (Codex b3 r1 #3):
 * la app no lo usa, y un número fuera de `Int` tumbaría todos los ajustes del aparato.
 */
@Serializable
data class PlanDeLaEscalera(
    val id: String,
    val nombre: String,
)

/**
 * El texto de un candado con la etiqueta de [PlanManager.requiredTierLabel]: si ningún plan trae la función, dice sólo
 * [PlanManager.NINGUN_PLAN] — nunca recomienda un plan que no la trae.
 */
inline fun textoDePlan(etiqueta: String, conPlan: (String) -> String): String =
    if (etiqueta == PlanManager.NINGUN_PLAN) PlanManager.NINGUN_PLAN else conPlan(etiqueta)

fun retainNewestPlan(previous: PlanSnapshot?, next: PlanSnapshot?): PlanSnapshot? {
    if (next == null || PlanTier.fromStorage(next.tier) == null) return previous
    if (next.accessSchemaVersion == null) return if (previous?.accessSchemaVersion == 1) previous else next
    if (next.accessSchemaVersion != 1) return previous
    val codes = next.grantedFeatureCodes ?: return previous
    if (codes.size > 100 || codes.distinct().size != codes.size || codes.any { !it.matches(Regex("[A-Z][A-Z0-9_]{0,63}")) }) return previous
    val observed = runCatching { Instant.parse(next.accessObservedAt) }.getOrNull() ?: return previous
    val priorTime = runCatching { Instant.parse(previous?.accessObservedAt) }.getOrNull()
    return if (priorTime != null && !observed.isAfter(priorTime)) previous else next
}

/**
 * Client-side plan gating (Phase ① — UI gating with upsell, server enforcement
 * comes later). Reads the plan persisted from the venue-settings response.
 *
 * FAIL-OPEN IS THE LAW: if the plan is absent (old server), unknown, or never
 * fetched, every feature is allowed — exactly today's behavior. A gating bug
 * must never brick a POS during service.
 */
@Singleton
class PlanManager @Inject constructor(
    private val secureStorage: SecureStorage,
) {
    /** Current venue's plan tier, or null when unknown (→ fail-open). */
    val tier: PlanTier?
        get() = PlanTier.fromStorage(secureStorage.planTier)

    /** La revisión de la foto del plan: llave de lo que memoriza un candado (Codex b3 r2 #2, «Cobrar»). */
    val revision: Int
        get() = secureStorage.revisionDelPlan

    /** Grandfathered legacy or demo venues bypass ALL gates and badges. */
    val isExempt: Boolean
        get() = secureStorage.planExempt

    /**
     * True when [featureCode] is available on the current plan.
     *
     * - exempt venue → true
     * - plan unknown/absent → true (fail-open)
     * - feature code not in the gated map → true (default-allow: orders,
     *   payments, menu, basic stock view, cash drawer, time clock, customers
     *   are FREE and never gated)
     * - otherwise → tier rank comparison (FREE < PRO < PREMIUM < ENTERPRISE)
     */
    fun hasFeature(code: String): Boolean {
        if (code !in FEATURE_REQUIRED_TIER) return true
        val snapshot = secureStorage.planSnapshot
        if (snapshot?.exempt ?: isExempt) return true
        snapshot?.takeIf { it.accessSchemaVersion == 1 }?.let {
            return code in it.grantedFeatureCodes.orEmpty()
        }
        // Sin la lista exacta (servidor viejo): el plan que dice el servidor y, si no lo dice, el mapa fijo.
        val currentTier = PlanTier.fromStorage(snapshot?.tier) ?: tier ?: return true
        val requiredTier = requiredTier(code) ?: return false // "NONE": ningún plan la trae
        return currentTier.rank >= requiredTier.rank
    }

    /**
     * True when the feature should render a tier badge / upsell teaser:
     * the feature is gated AND this venue's plan lacks it. Exempt venues
     * never see badges.
     */
    fun requiresUpgrade(code: String): Boolean = !hasFeature(code)

    /**
     * D12 (paso 2): como [hasFeature] pero falla CERRADO — un plan desconocido, sin observar o un código fuera del mapa NO
     * dan el permiso. Sólo para dejar que OTRA caja cobre sin red una cuenta ajena; encender el hub sigue con
     * [hasFeature] (falla abierto, como Mesas).
     */
    fun tieneAcreditada(code: String): Boolean {
        val snapshot = secureStorage.planSnapshot
        if (snapshot?.exempt ?: isExempt) return true
        snapshot?.takeIf { it.accessSchemaVersion == 1 }?.let {
            return code in it.grantedFeatureCodes.orEmpty()
        }
        val requiredTier = FEATURE_REQUIRED_TIER[code] ?: return false
        val currentTier = PlanTier.fromStorage(snapshot?.tier) ?: tier ?: return false
        return currentTier.rank >= requiredTier.rank
    }

    /**
     * D5 · interruptor de un PILOTO que concede Avoqado negocio por negocio (no se vende ni lo trae un plan): sólo la lista
     * EXACTA que confirmó el servidor. Falla CERRADO, al revés que [hasFeature]: sin plan leído, con una lectura vieja, exento
     * o demo, está apagado. Al terminar el piloto se quita la lectura (y su código) en el mismo cambio.
     */
    fun concedidaPorAvoqado(code: String): Boolean =
        secureStorage.planSnapshot?.takeIf { it.accessSchemaVersion == 1 }?.grantedFeatureCodes.orEmpty().contains(code)

    /**
     * El plan más bajo que trae [code]: primero el que manda el servidor (`planFeatureTiers`, la versión vigente de los
     * planes) y, si no lo trae o no se entiende, [FEATURE_REQUIRED_TIER]. `null` si nada la cobra o si el servidor dice
     * "NONE" (ningún plan la trae): ahí nunca cae al mapa fijo.
     */
    fun requiredTier(code: String): PlanTier? {
        val delServidor = secureStorage.planSnapshot?.planFeatureTiers?.get(code)
        if (delServidor == NINGUNO) return null
        return PlanTier.fromStorage(delServidor) ?: FEATURE_REQUIRED_TIER[code]
    }

    /**
     * Nombre del plan que trae [code] («Pro», o el que le puso el editor de planes), [NINGUN_PLAN] si ningún plan la trae,
     * o null si nada la cobra.
     */
    fun requiredTierLabel(code: String): String? {
        val snapshot = secureStorage.planSnapshot
        // Planes libres B3: con una oferta v2, el plan nuevo que trae la función y su nombre (el «Básico» de la escalera, no el
        // tier clásico). Un id que no está en la escalera, o sin nombre, cae a lo de hoy.
        snapshot?.planFeaturePlans?.get(code)?.let { id ->
            if (id == NINGUNO) return NINGUN_PLAN
            snapshot.planLadder?.firstOrNull { it.id == id }?.nombre?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        if (snapshot?.planFeatureTiers?.get(code) == NINGUNO) return NINGUN_PLAN
        val tier = requiredTier(code) ?: return null
        return snapshot?.planNames?.get(tier.name)?.trim()?.takeIf { it.isNotEmpty() } ?: tier.displayLabel
    }

    companion object {
        private const val NINGUNO = "NONE"

        /** Lo que dice el candado cuando ningún plan trae la función: sin botón ni texto de «mejora tu plan». */
        const val NINGUN_PLAN = "No se incluye en los planes"

        // Mirror of the backend feature→tier map by EXACT code name.
        // Todo código que la app consulte con hasFeature() TIENE que estar aquí: uno ausente
        // se permite en cualquier plan. PlanManagerTest barre el código fuente y lo exige.
        val FEATURE_REQUIRED_TIER: Map<String, PlanTier> = mapOf(
            // Sólo para la etiqueta Pro: quién vende lo decide settings.sale del servidor.
            "GIFT_CARDS" to PlanTier.PRO,
            "RESERVATIONS" to PlanTier.PRO,
            "PROMOTIONS" to PlanTier.PRO,
            "REFERRAL_PROGRAM" to PlanTier.PRO,
            "ADVANCED_REPORTS" to PlanTier.PRO,
            "AREA_TICKETS" to PlanTier.PRO,
            "VARIABLE_WEIGHT_BARCODE" to PlanTier.PRO,
            // Etiquetas de precio para el anaquel (2026-09-23). Sin endpoint: se imprime en la
            // impresora del local, así que el candado vive sólo en el cliente. Espejo en iOS.
            "PRICE_LABELS" to PlanTier.PRO,
            // Plano de mesas (2026-09-27). Faltaba aquí y el default-allow lo regalaba a FREE;
            // el server sí lo cobra en sus rutas (`checkFeatureAccess('TABLE_SERVICE')`).
            "TABLE_SERVICE" to PlanTier.PRO,
            // Pantalla de cocina por estación (etapa 3, decisión D-A del 27-sep: Pro con lo de sin internet incluido).
            // Gobierna PRENDERLA y lo que ve la tablet; el servidor arma la comanda por la casilla. Espejo en iOS.
            "KITCHEN_DISPLAY" to PlanTier.PRO,
            // Menú del aparato (Pro). Sólo espejo: la app no esconde ni bloquea nada por plan; el SERVIDOR manda
            // `null` (= todo) a un negocio sin Pro. Espejo en iOS.
            "DEVICE_MENUS" to PlanTier.PRO,
            "INVENTORY_TRACKING" to PlanTier.PREMIUM,
            "CFDI" to PlanTier.PREMIUM,
            "SCALE_INTEGRATION" to PlanTier.PREMIUM,
            // Hub LAN sin internet (2026-09-27). PREMIUM_ONLY_CODES en el server, pero no tiene
            // ruta allá: este mapa es su ÚNICO candado. Faltaba y se regalaba en todo plan.
            // Una función comprada suelta SÍ llega: con `accessSchemaVersion == 1` la app obedece la lista
            // `grantedFeatureCodes` que confirma el servidor, no este mapa (ver hasFeature).
            "OFFLINE_LAN_HUB" to PlanTier.PREMIUM,
            // Pedidos en línea (la tienda web del negocio, 1c). El servidor deja ATENDER los pedidos que ya existen aunque el plan
            // venza (R14): este mapa sólo manda sobre el teaser y el candado de la entrada. Espejo en iOS.
            "ONLINE_ORDERING" to PlanTier.PRO,
            // Canales de reparto (Rappi, 2b): mismo tier que `featureCatalog.ts` del servidor. Sólo abre la entrada «Pedidos en línea»
            // para la sección «Rappi · por cobrar»; los pedidos ya por cobrar se atienden aunque el plan venza (R14). Espejo en iOS.
            "DELIVERY_CHANNELS" to PlanTier.PREMIUM,
        )
    }
}
