package com.avoqado.pos.core.domain

import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString

class PlanManagerTest {

    private val secureStorage = mockk<SecureStorage>()
    private val planManager = PlanManager(secureStorage)

    init {
        // Las etiquetas leen la foto del plan; sin stub explícito, no hay foto.
        every { secureStorage.planSnapshot } returns null
    }

    private fun stubPlan(tier: String?, exempt: Boolean = false) {
        every { secureStorage.planTier } returns tier
        every { secureStorage.planExempt } returns exempt
        every { secureStorage.planSnapshot } returns null
    }

    @Test
    fun `table service and offline hub respect exact paid access`() {
        stubPlan("PREMIUM")
        every { secureStorage.planSnapshot } returns PlanSnapshot(tier = "PREMIUM", accessSchemaVersion = 1, grantedFeatureCodes = emptyList())
        assertFalse(planManager.hasFeature("TABLE_SERVICE"))
        assertFalse(planManager.hasFeature("OFFLINE_LAN_HUB"))
    }

    @Test fun `GIFT_CARDS is PRO`() {
        stubPlan("FREE"); assertFalse(planManager.hasFeature("GIFT_CARDS"))
        stubPlan("PRO"); assertTrue(planManager.hasFeature("GIFT_CARDS"))
        assertEquals("Pro", planManager.requiredTierLabel("GIFT_CARDS"))
    }

    // MARK: - Fail-open (THE LAW: a gating bug must never brick a POS)

    @Test
    fun `null tier (old server or never fetched) allows everything`() {
        stubPlan(tier = null)
        assertTrue(planManager.hasFeature("RESERVATIONS"))
        assertTrue(planManager.hasFeature("PROMOTIONS"))
        assertTrue(planManager.hasFeature("REFERRAL_PROGRAM"))
        assertTrue(planManager.hasFeature("ADVANCED_REPORTS"))
        assertTrue(planManager.hasFeature("INVENTORY_TRACKING"))
        assertTrue(planManager.hasFeature("CFDI"))
    }

    @Test
    fun `unknown tier string allows everything`() {
        stubPlan(tier = "GOLD_PLATINUM")
        assertTrue(planManager.hasFeature("RESERVATIONS"))
        assertTrue(planManager.hasFeature("INVENTORY_TRACKING"))
    }

    @Test
    fun `blank tier string allows everything`() {
        stubPlan(tier = "   ")
        assertTrue(planManager.hasFeature("RESERVATIONS"))
    }

    @Test
    fun `unknown feature code allows on any tier (default-allow)`() {
        stubPlan(tier = "FREE")
        assertTrue(planManager.hasFeature("ORDERS"))
        assertTrue(planManager.hasFeature("PAYMENTS"))
        assertTrue(planManager.hasFeature("SOME_FUTURE_CODE"))
    }

    @Test
    fun `null tier reports no upgrade needed (no badges on fail-open)`() {
        stubPlan(tier = null)
        assertFalse(planManager.requiresUpgrade("RESERVATIONS"))
        assertFalse(planManager.requiresUpgrade("INVENTORY_TRACKING"))
    }

    // MARK: - Exempt venues (grandfathered legacy / demo) bypass all gates

    @Test
    fun `exempt FREE venue has every feature`() {
        stubPlan(tier = "FREE", exempt = true)
        assertTrue(planManager.hasFeature("RESERVATIONS"))
        assertTrue(planManager.hasFeature("PROMOTIONS"))
        assertTrue(planManager.hasFeature("REFERRAL_PROGRAM"))
        assertTrue(planManager.hasFeature("ADVANCED_REPORTS"))
        assertTrue(planManager.hasFeature("INVENTORY_TRACKING"))
        assertTrue(planManager.hasFeature("CFDI"))
    }

    @Test
    fun `exempt venue shows no badges`() {
        stubPlan(tier = "FREE", exempt = true)
        assertFalse(planManager.requiresUpgrade("RESERVATIONS"))
        assertFalse(planManager.requiresUpgrade("INVENTORY_TRACKING"))
    }

    // MARK: - FREE tier: Pro and Premium features gated

    @Test
    fun `FREE lacks all PRO features`() {
        stubPlan(tier = "FREE")
        assertFalse(planManager.hasFeature("RESERVATIONS"))
        assertFalse(planManager.hasFeature("PROMOTIONS"))
        assertFalse(planManager.hasFeature("REFERRAL_PROGRAM"))
        assertFalse(planManager.hasFeature("ADVANCED_REPORTS"))
    }

    @Test
    fun `FREE lacks all PREMIUM features`() {
        stubPlan(tier = "FREE")
        assertFalse(planManager.hasFeature("INVENTORY_TRACKING"))
        assertFalse(planManager.hasFeature("CFDI"))
    }

    @Test
    fun `FREE requires upgrade for gated features`() {
        stubPlan(tier = "FREE")
        assertTrue(planManager.requiresUpgrade("RESERVATIONS"))
        assertTrue(planManager.requiresUpgrade("CFDI"))
        assertFalse(planManager.requiresUpgrade("ORDERS"))
    }

    // MARK: - PRO tier: Pro features yes, Premium features no

    @Test
    fun `PRO has all PRO features`() {
        stubPlan(tier = "PRO")
        assertTrue(planManager.hasFeature("RESERVATIONS"))
        assertTrue(planManager.hasFeature("PROMOTIONS"))
        assertTrue(planManager.hasFeature("REFERRAL_PROGRAM"))
        assertTrue(planManager.hasFeature("ADVANCED_REPORTS"))
    }

    @Test
    fun `PRO lacks PREMIUM features`() {
        stubPlan(tier = "PRO")
        assertFalse(planManager.hasFeature("INVENTORY_TRACKING"))
        assertFalse(planManager.hasFeature("CFDI"))
    }

    // MARK: - PREMIUM tier: everything gated so far

    @Test
    fun `PREMIUM has PRO and PREMIUM features`() {
        stubPlan(tier = "PREMIUM")
        assertTrue(planManager.hasFeature("RESERVATIONS"))
        assertTrue(planManager.hasFeature("PROMOTIONS"))
        assertTrue(planManager.hasFeature("REFERRAL_PROGRAM"))
        assertTrue(planManager.hasFeature("ADVANCED_REPORTS"))
        assertTrue(planManager.hasFeature("INVENTORY_TRACKING"))
        assertTrue(planManager.hasFeature("CFDI"))
    }

    // MARK: - ENTERPRISE tier: superset of everything

    @Test
    fun `ENTERPRISE has every gated feature`() {
        stubPlan(tier = "ENTERPRISE")
        PlanManager.FEATURE_REQUIRED_TIER.keys.forEach { code ->
            assertTrue("ENTERPRISE should have $code", planManager.hasFeature(code))
        }
    }

    // MARK: - Tier parsing

    @Test
    fun `tier parsing is case-insensitive and trimmed`() {
        stubPlan(tier = "  pro ")
        assertEquals(PlanTier.PRO, planManager.tier)
        assertTrue(planManager.hasFeature("RESERVATIONS"))
        assertFalse(planManager.hasFeature("CFDI"))
    }

    @Test
    fun `tier ranks are strictly ordered`() {
        assertTrue(PlanTier.FREE.rank < PlanTier.PRO.rank)
        assertTrue(PlanTier.PRO.rank < PlanTier.PREMIUM.rank)
        assertTrue(PlanTier.PREMIUM.rank < PlanTier.ENTERPRISE.rank)
    }

    // MARK: - requiredTierLabel (for badges / upsell copy)

    @Test
    fun `requiredTierLabel maps gated codes to display labels`() {
        assertEquals("Pro", planManager.requiredTierLabel("RESERVATIONS"))
        assertEquals("Pro", planManager.requiredTierLabel("PROMOTIONS"))
        assertEquals("Pro", planManager.requiredTierLabel("REFERRAL_PROGRAM"))
        assertEquals("Pro", planManager.requiredTierLabel("ADVANCED_REPORTS"))
        assertEquals("Premium", planManager.requiredTierLabel("INVENTORY_TRACKING"))
        assertEquals("Premium", planManager.requiredTierLabel("CFDI"))
    }

    @Test
    fun `requiredTierLabel is null for ungated codes`() {
        assertNull(planManager.requiredTierLabel("ORDERS"))
    }

    @Test
    fun `exact grants survive serialization and ignore missing old and unsupported snapshots`() {
        val json = Json { ignoreUnknownKeys = true }
        val paid = json.decodeFromString<PlanSnapshot>("""{"tier":"FREE","accessSchemaVersion":1,"accessObservedAt":"2026-09-27T10:00:00.000Z","grantedFeatureCodes":["CFDI"]}""")
        val restarted = json.decodeFromString<PlanSnapshot>(json.encodeToString(paid))
        stubPlan("FREE")
        every { secureStorage.planSnapshot } returns restarted
        assertTrue(planManager.hasFeature("CFDI"))
        assertFalse(planManager.hasFeature("INVENTORY_TRACKING"))
        assertTrue(planManager.hasFeature("ORDERS"))
        assertEquals(paid, retainNewestPlan(paid, null))
        assertEquals(paid, retainNewestPlan(paid, PlanSnapshot(tier = "PREMIUM")))
        assertEquals(paid, retainNewestPlan(paid, paid.copy(accessSchemaVersion = 2)))
        assertEquals(paid, retainNewestPlan(paid, paid.copy(accessObservedAt = "2026-09-27T09:00:00.000Z", grantedFeatureCodes = emptyList())))
        assertEquals(paid, retainNewestPlan(paid, paid.copy(accessObservedAt = "invalid")))
        val next = paid.copy(tier = "PREMIUM", accessObservedAt = "2026-09-27T11:00:00.000Z", grantedFeatureCodes = emptyList())
        every { secureStorage.planSnapshot } returns retainNewestPlan(paid, next)
        assertFalse(planManager.hasFeature("CFDI"))
    }

    // MARK: - Mesas y hub LAN (27-sep-2026): no estaban en el mapa y el default-allow
    // los regalaba en cualquier plan. Espejo de basePlan.service.ts por nombre exacto.

    @Test
    fun `TABLE_SERVICE is PRO`() {
        stubPlan(tier = "FREE")
        assertFalse(planManager.hasFeature("TABLE_SERVICE"))
        stubPlan(tier = "PRO")
        assertTrue(planManager.hasFeature("TABLE_SERVICE"))
        stubPlan(tier = "PREMIUM")
        assertTrue(planManager.hasFeature("TABLE_SERVICE"))
        assertEquals("Pro", planManager.requiredTierLabel("TABLE_SERVICE"))
    }

    @Test
    fun `OFFLINE_LAN_HUB is PREMIUM, not PRO`() {
        stubPlan(tier = "FREE")
        assertFalse(planManager.hasFeature("OFFLINE_LAN_HUB"))
        stubPlan(tier = "PRO")
        assertFalse(planManager.hasFeature("OFFLINE_LAN_HUB"))
        stubPlan(tier = "PREMIUM")
        assertTrue(planManager.hasFeature("OFFLINE_LAN_HUB"))
        assertEquals("Premium", planManager.requiredTierLabel("OFFLINE_LAN_HUB"))
    }

    @Test
    fun `exempt venue keeps tables and LAN hub on FREE`() {
        stubPlan(tier = "FREE", exempt = true)
        assertTrue(planManager.hasFeature("TABLE_SERVICE"))
        assertTrue(planManager.hasFeature("OFFLINE_LAN_HUB"))
    }

    @Test
    fun `unknown plan keeps tables and LAN hub (fail-open)`() {
        stubPlan(tier = null)
        assertTrue(planManager.hasFeature("TABLE_SERVICE"))
        assertTrue(planManager.hasFeature("OFFLINE_LAN_HUB"))
    }

    // MARK: - D12 (paso 2): el permiso de OTRA caja para cobrar sin red una cuenta ajena falla CERRADO.
    // Encender el hub sigue con hasFeature (falla abierto, como Mesas).

    @Test
    fun `D12 acreditada falla cerrado con plan desconocido`() {
        stubPlan(tier = null)
        assertTrue(planManager.hasFeature("OFFLINE_LAN_HUB"))
        assertFalse(planManager.tieneAcreditada("OFFLINE_LAN_HUB"))
        stubPlan(tier = "GOLD_PLATINUM")
        assertFalse(planManager.tieneAcreditada("OFFLINE_LAN_HUB"))
        stubPlan(tier = "PREMIUM")
        assertFalse("un código fuera del mapa no se regala", planManager.tieneAcreditada("SOME_FUTURE_CODE"))
    }

    @Test
    fun `D12 PREMIUM conocido si`() {
        stubPlan(tier = "PREMIUM")
        assertTrue(planManager.tieneAcreditada("OFFLINE_LAN_HUB"))
        stubPlan(tier = "ENTERPRISE")
        assertTrue(planManager.tieneAcreditada("OFFLINE_LAN_HUB"))
    }

    @Test
    fun `D12 PRO no`() {
        stubPlan(tier = "PRO")
        assertFalse(planManager.tieneAcreditada("OFFLINE_LAN_HUB"))
        stubPlan(tier = "FREE")
        assertFalse(planManager.tieneAcreditada("OFFLINE_LAN_HUB"))
    }

    @Test
    fun `D12 lista del servidor manda`() {
        stubPlan(tier = "FREE")
        every { secureStorage.planSnapshot } returns
            PlanSnapshot(tier = "FREE", accessSchemaVersion = 1, grantedFeatureCodes = listOf("OFFLINE_LAN_HUB"))
        assertTrue(planManager.tieneAcreditada("OFFLINE_LAN_HUB"))
        every { secureStorage.planSnapshot } returns
            PlanSnapshot(tier = "PREMIUM", accessSchemaVersion = 1, grantedFeatureCodes = emptyList())
        assertFalse(planManager.tieneAcreditada("OFFLINE_LAN_HUB"))
    }

    @Test
    fun `D12 exempt si`() {
        stubPlan(tier = null, exempt = true)
        assertTrue(planManager.tieneAcreditada("OFFLINE_LAN_HUB"))
        stubPlan(tier = "FREE")
        every { secureStorage.planSnapshot } returns PlanSnapshot(tier = "FREE", exempt = true)
        assertTrue(planManager.tieneAcreditada("OFFLINE_LAN_HUB"))
    }

    // MARK: - Pantalla de cocina (etapa 3, decisión D-A del 27-sep)

    @Test
    fun `KITCHEN_DISPLAY is PRO`() {
        stubPlan(tier = "FREE")
        assertFalse(planManager.hasFeature("KITCHEN_DISPLAY"))
        stubPlan(tier = "PRO")
        assertTrue(planManager.hasFeature("KITCHEN_DISPLAY"))
        assertEquals("Pro", planManager.requiredTierLabel("KITCHEN_DISPLAY"))
    }

    @Test
    fun `DEVICE_MENUS is PRO in the mirror`() {
        assertEquals(PlanTier.PRO, PlanManager.FEATURE_REQUIRED_TIER["DEVICE_MENUS"])
        assertEquals("Pro", planManager.requiredTierLabel("DEVICE_MENUS"))
    }

    // MARK: - D5 · interruptor del piloto «mesas sin red»: lo concede Avoqado y falla CERRADO (al revés que hasFeature)

    @Test fun `concedidaPorAvoqado sin plan leido esta apagada`() {
        stubPlan(tier = null)
        assertFalse(planManager.concedidaPorAvoqado("MESAS_SIN_RED"))
    }

    @Test fun `concedidaPorAvoqado con snapshot viejo sin lista exacta esta apagada aunque sea Premium o exento`() {
        stubPlan("PREMIUM", exempt = true)
        every { secureStorage.planSnapshot } returns PlanSnapshot(tier = "PREMIUM", exempt = true)
        assertFalse(planManager.concedidaPorAvoqado("MESAS_SIN_RED"))
        every { secureStorage.planSnapshot } returns PlanSnapshot(tier = "PREMIUM", accessSchemaVersion = 2, grantedFeatureCodes = listOf("MESAS_SIN_RED"))
        assertFalse(planManager.concedidaPorAvoqado("MESAS_SIN_RED"))
    }

    @Test fun `concedidaPorAvoqado con el codigo ausente esta apagada aunque el negocio sea exento`() {
        stubPlan("ENTERPRISE", exempt = true)
        every { secureStorage.planSnapshot } returns PlanSnapshot(tier = "ENTERPRISE", exempt = true, accessSchemaVersion = 1,
            grantedFeatureCodes = listOf("TABLE_SERVICE", "OFFLINE_LAN_HUB"))
        assertFalse(planManager.concedidaPorAvoqado("MESAS_SIN_RED"))
        // hasFeature, que falla abierto, sí lo dejaría pasar: por eso el piloto no lo usa.
        assertTrue(planManager.hasFeature("MESAS_SIN_RED"))
    }

    @Test fun `concedidaPorAvoqado prendida solo con el codigo concedido en la lista exacta`() {
        stubPlan("FREE")
        every { secureStorage.planSnapshot } returns PlanSnapshot(tier = "FREE", accessSchemaVersion = 1, grantedFeatureCodes = listOf("MESAS_SIN_RED"))
        assertTrue(planManager.concedidaPorAvoqado("MESAS_SIN_RED"))
    }

    // MARK: - Planes editables (fase 2): el plan y el nombre salen del servidor

    private fun foto(
        tier: String = "FREE",
        tiers: Map<String, String>? = null,
        nombres: Map<String, String>? = null,
        concedidas: List<String>? = null,
    ) {
        stubPlan(tier)
        every { secureStorage.planSnapshot } returns PlanSnapshot(
            tier = tier,
            accessSchemaVersion = concedidas?.let { 1 },
            grantedFeatureCodes = concedidas,
            planFeatureTiers = tiers,
            planNames = nombres,
        )
    }

    @Test fun `el plan de cada funcion sale del servidor primero`() {
        foto(tiers = mapOf("RESERVATIONS" to "FREE"))
        assertEquals(PlanTier.FREE, planManager.requiredTier("RESERVATIONS"))
        // Lo que el servidor no menciona sigue con el mapa fijo.
        assertEquals(PlanTier.PREMIUM, planManager.requiredTier("CFDI"))
    }

    @Test fun `la etiqueta lleva el nombre que el servidor le da al plan`() {
        foto(nombres = mapOf("FREE" to "Gratis", "PRO" to "Plus", "PREMIUM" to "Premium"))
        assertEquals("Plus", planManager.requiredTierLabel("PROMOTIONS"))
        assertEquals("Premium", planManager.requiredTierLabel("CFDI"))
    }

    @Test fun `un nombre vacio cae al nombre de siempre`() {
        foto(nombres = mapOf("PRO" to "  "))
        assertEquals("Pro", planManager.requiredTierLabel("PROMOTIONS"))
    }

    @Test fun `una foto sin los campos nuevos deja las etiquetas de hoy`() {
        foto()
        PlanManager.FEATURE_REQUIRED_TIER.forEach { (code, tier) ->
            assertEquals(code, tier, planManager.requiredTier(code))
            assertEquals(code, tier.displayLabel, planManager.requiredTierLabel(code))
        }
        assertNull(planManager.requiredTier("ORDERS"))
        assertNull(planManager.requiredTierLabel("ORDERS"))
    }

    /** Lo que manda HOY producción (versión 1): el reparto v1 del servidor y sus nombres. Nada visible puede cambiar. */
    @Test fun `con la version 1 del servidor ninguna etiqueta ni candado cambia`() {
        val premiumSolo = setOf("CFDI", "INVENTORY_TRACKING", "SCALE_INTEGRATION", "OFFLINE_LAN_HUB", "DELIVERY_CHANNELS")
        val v1 = PlanManager.FEATURE_REQUIRED_TIER.keys.associateWith { if (it in premiumSolo) "PREMIUM" else "PRO" }
        val nombresV1 = mapOf("FREE" to "Gratis", "PRO" to "Pro", "PREMIUM" to "Premium")
        for (tier in listOf("FREE", "PRO", "PREMIUM")) {
            foto(tier = tier)
            val hoy = PlanManager.FEATURE_REQUIRED_TIER.keys.associateWith {
                Triple(planManager.requiredTier(it), planManager.requiredTierLabel(it), planManager.hasFeature(it))
            }
            foto(tier = tier, tiers = v1, nombres = nombresV1)
            val conV1 = PlanManager.FEATURE_REQUIRED_TIER.keys.associateWith {
                Triple(planManager.requiredTier(it), planManager.requiredTierLabel(it), planManager.hasFeature(it))
            }
            assertEquals("plan $tier", hoy, conV1)
        }
    }

    @Test fun `un plan que no se entiende cae al mapa fijo`() {
        foto(tiers = mapOf("PROMOTIONS" to "ORO"))
        assertEquals(PlanTier.PRO, planManager.requiredTier("PROMOTIONS"))
        assertEquals("Pro", planManager.requiredTierLabel("PROMOTIONS"))
    }

    @Test fun `la lista exacta deja entrar aunque el mapa fijo pida Pro`() {
        foto(tier = "FREE", concedidas = listOf("RESERVATIONS"))
        assertTrue(planManager.hasFeature("RESERVATIONS"))
        assertFalse(planManager.hasFeature("PROMOTIONS"))
    }

    @Test fun `NONE es ningun plan y nunca cae al mapa fijo`() {
        foto(tier = "PREMIUM", tiers = mapOf("PROMOTIONS" to "NONE"), nombres = mapOf("PRO" to "Plus"))
        assertNull(planManager.requiredTier("PROMOTIONS"))
        assertEquals(PlanManager.NINGUN_PLAN, planManager.requiredTierLabel("PROMOTIONS"))
        // Sin la lista exacta, ni Premium la tiene: ningún plan la trae.
        assertFalse(planManager.hasFeature("PROMOTIONS"))
        assertTrue(planManager.requiresUpgrade("PROMOTIONS"))
        // Con la lista exacta manda la lista (una suelta o lo que conserva quien paga).
        foto(tier = "FREE", tiers = mapOf("PROMOTIONS" to "NONE"), concedidas = listOf("PROMOTIONS"))
        assertTrue(planManager.hasFeature("PROMOTIONS"))
    }

    @Test fun `el plan del servidor tambien decide sin la lista exacta`() {
        foto(tier = "FREE", tiers = mapOf("RESERVATIONS" to "FREE", "PROMOTIONS" to "PREMIUM"))
        assertTrue(planManager.hasFeature("RESERVATIONS"))
        foto(tier = "PRO", tiers = mapOf("RESERVATIONS" to "FREE", "PROMOTIONS" to "PREMIUM"))
        assertFalse(planManager.hasFeature("PROMOTIONS"))
    }

    @Test fun `textoDePlan nunca recomienda un plan que no la trae`() {
        assertEquals("Incluido en el Plan Plus", textoDePlan("Plus") { "Incluido en el Plan $it" })
        assertEquals(PlanManager.NINGUN_PLAN, textoDePlan(PlanManager.NINGUN_PLAN) { "Incluido en el Plan $it" })
    }

    @Test fun `la foto guarda los campos nuevos y lee una vieja sin ellos`() {
        val json = Json { ignoreUnknownKeys = true }
        val nueva = PlanSnapshot(tier = "PRO", planFeatureTiers = mapOf("CFDI" to "NONE"), planNames = mapOf("PRO" to "Plus"))
        assertEquals(nueva, json.decodeFromString<PlanSnapshot>(json.encodeToString(nueva)))
        val vieja = json.decodeFromString<PlanSnapshot>("""{"tier":"PRO","grandfathered":false,"exempt":false}""")
        assertNull(vieja.planFeatureTiers)
        assertNull(vieja.planNames)
    }

    // MARK: - Planes libres B3 (hz:e5b93316:D6): con una oferta v2, el SERVIDOR manda el plan de cada función por id
    // (`planFeaturePlans`, "NONE" = ninguno) y el nombre de cada plan (`planLadder`). La etiqueta del candado los usa.

    private val escaleraV2 = listOf(
        PlanDeLaEscalera(id = "FREE", nombre = "Gratis"),
        PlanDeLaEscalera(id = "BASICO_2", nombre = "Básico"),
        PlanDeLaEscalera(id = "PRO", nombre = "Pro"),
        PlanDeLaEscalera(id = "PREMIUM", nombre = "Premium"),
    )

    @Test fun `con planes libres la etiqueta nombra el plan nuevo que trae la funcion`() {
        every { secureStorage.planSnapshot } returns PlanSnapshot(
            tier = "FREE",
            planFeatureTiers = mapOf("RESERVATIONS" to "PRO", "CFDI" to "PREMIUM"),
            planNames = mapOf("FREE" to "Gratis", "PRO" to "Pro", "PREMIUM" to "Premium"),
            planLadder = escaleraV2,
            planFeaturePlans = mapOf("RESERVATIONS" to "BASICO_2", "CFDI" to "NONE"),
        )
        assertEquals("Básico", planManager.requiredTierLabel("RESERVATIONS"))
        assertEquals(PlanManager.NINGUN_PLAN, planManager.requiredTierLabel("CFDI"))
        // Lo que la lista de planes libres no menciona sigue como hoy.
        assertEquals("Premium", planManager.requiredTierLabel("INVENTORY_TRACKING"))
        assertNull(planManager.requiredTierLabel("ORDERS"))
    }

    @Test fun `un plan que no esta en la escalera o sin nombre cae a la etiqueta de hoy`() {
        every { secureStorage.planSnapshot } returns PlanSnapshot(
            tier = "FREE",
            planLadder = escaleraV2 + PlanDeLaEscalera(id = "SIN_NOMBRE", nombre = "  "),
            planFeaturePlans = mapOf("RESERVATIONS" to "OTRO_7", "CFDI" to "SIN_NOMBRE"),
        )
        assertEquals("Pro", planManager.requiredTierLabel("RESERVATIONS"))
        assertEquals("Premium", planManager.requiredTierLabel("CFDI"))
    }

    // Codex b3 r2 #2: «Cobrar» memoriza el candado de Promociones; la revisión de la foto es su llave para no quedarse con el plan viejo.
    @Test fun `la revision del plan es la de la foto guardada`() {
        every { secureStorage.revisionDelPlan } returnsMany listOf(3, 4)
        assertEquals(3, planManager.revision)
        assertEquals(4, planManager.revision)
    }

    @Test fun `la foto lee el plan nuevo como lo manda el SERVIDOR y una vieja sin el`() {
        val json = Json { ignoreUnknownKeys = true }
        // El JSON literal de `getVenuePlanInfo` (A7) con una v2 vigente. Un `rango` fuera de `Int` no la tumba (Codex b3 r1 #3).
        val delServidor = json.decodeFromString<PlanSnapshot>(
            """{"tier":"FREE","accessSchemaVersion":1,"accessObservedAt":"2026-12-20T18:00:00.000Z","grantedFeatureCodes":[],"planId":"FREE","planName":"Gratis","planLadder":[{"id":"FREE","nombre":"Gratis","rango":0},{"id":"BASICO_2","nombre":"Básico","rango":99999999999}],"planFeaturePlans":{"RESERVATIONS":"BASICO_2"}}""",
        )
        assertEquals("FREE", delServidor.planId)
        assertEquals("Gratis", delServidor.planName)
        assertEquals(listOf(escaleraV2[0], escaleraV2[1]), delServidor.planLadder)
        assertEquals(mapOf("RESERVATIONS" to "BASICO_2"), delServidor.planFeaturePlans)
        assertEquals(delServidor, json.decodeFromString<PlanSnapshot>(json.encodeToString(delServidor)))
        val vieja = json.decodeFromString<PlanSnapshot>("""{"tier":"PRO","grandfathered":false,"exempt":false}""")
        assertNull(vieja.planLadder)
        assertNull(vieja.planFeaturePlans)
    }

    /**
     * Candado estructural: TODO código que la app consulta al plan tiene que estar en el mapa.
     * Un código que falte no truena — `hasFeature` lo deja pasar en cualquier plan (así se
     * regalaron `TABLE_SERVICE` y `OFFLINE_LAN_HUB`). Si agregas un gate nuevo, agrega su
     * código al mapa con el MISMO tier que `avoqado-server` `basePlan.service.ts`.
     */
    @Test
    fun `every feature code the app gates on is in the tier map`() {
        val root = listOf(java.io.File("src/main/java"), java.io.File("app/src/main/java"))
            .firstOrNull { it.isDirectory }
            ?: error("No encontré src/main/java desde ${java.io.File(".").absolutePath}")
        val patterns = listOf(
            Regex("""hasFeature\("([A-Z0-9_]+)"\)"""),
            Regex("""requiresUpgrade\("([A-Z0-9_]+)"\)"""),
            Regex("""requiredTierLabel\("([A-Z0-9_]+)"\)"""),
            Regex("""requiredTier\("([A-Z0-9_]+)"\)"""),
            Regex("""FEATURE_CODE\s*=\s*"([A-Z0-9_]+)""""),
        )
        val used = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file -> patterns.flatMap { p -> p.findAll(file.readText()).map { it.groupValues[1] }.toList() } }
            .toSet()
        assertTrue("El barrido no encontró ningún código: la regex se rompió", used.size >= 5)
        val missing = used - PlanManager.FEATURE_REQUIRED_TIER.keys
        assertTrue("Códigos consultados al plan que NO están en el mapa (se regalan): $missing", missing.isEmpty())
    }
}
