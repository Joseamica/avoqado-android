package com.avoqado.pos.articles.data.model

import com.avoqado.pos.core.util.Plurales
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.core.util.palabrasDelPaquete
import com.avoqado.pos.core.util.tiposLeidos
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.pos.presentation.product.inicialesDeTile
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonNames
import java.time.format.DateTimeFormatter
import java.util.Locale

// MARK: - Enums

enum class ArticleSection(val label: String, val iconName: String) {
    PRODUCTS("Productos", "inventory_2"),
    CATEGORIES("Categorías", "category"),
    MODIFIERS("Modificadores", "tune"),
    OPTIONS("Opciones", "tune"),
    DISCOUNTS("Descuentos", "local_offer"),
    COUPONS("Cupones", "confirmation_number"),
    CREDIT_PACKS("Paquetes de crédito", "card_giftcard"),
    UNITS("Unidades", "straighten"),
}

enum class ProductType(val label: String) {
    REGULAR("Regular"),
    FOOD_AND_BEV("Alimentos y bebidas"),
    APPOINTMENTS_SERVICE("Servicio de cita"),
    OTHER("Otro"),
}

enum class InventoryMethod(val label: String, val description: String) {
    QUANTITY("Por cantidad", "Controla el inventario por unidades disponibles"),
    RECIPE("Por receta", "Descuenta ingredientes según la receta del producto"),
}

enum class ModifierInventoryMode(val label: String, val description: String) {
    ADDITION("Adición", "Agrega ingredientes al descontar inventario"),
    SUBSTITUTION("Sustitución", "Reemplaza ingredientes al descontar inventario"),
}

enum class MeasurementUnit(val label: String, val abbreviation: String) {
    UNIT("Unidad", "u"),
    PIECE("Pieza", "pza"),
    KILOGRAM("Kilogramo", "kg"),
    GRAM("Gramo", "g"),
    LITER("Litro", "L"),
    MILLILITER("Mililitro", "ml"),
    OUNCE("Onza", "oz"),
    POUND("Libra", "lb"),
    DOZEN("Docena", "doc"),
    ;

    companion object {
        /**
         * "KILOGRAM" → "kg". El server manda el nombre del enum y ponerlo tal cual
         * en pantalla le enseña al usuario un "KILOGRAM" en inglés y a gritos.
         * Devuelve el original si no lo conoce, para no esconder una unidad nueva.
         */
        fun abbreviate(raw: String?): String? {
            val key = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return entries.firstOrNull { it.name.equals(key, ignoreCase = true) }?.abbreviation ?: key
        }
    }
}

enum class DiscountType(val label: String) {
    PERCENTAGE("Porcentaje"),
    FIXED("Monto fijo"),
    COMP("Cortesía"),
}

enum class DiscountScope(val label: String) {
    ORDER("Cuenta"),
    ITEM("Producto"),
    CATEGORY("Categoría"),
    MODIFIER("Modificador"),
    MODIFIER_GROUP("Grupo de modificadores"),
    CUSTOMER_GROUP("Grupo de clientes"),
    QUANTITY("Cantidad"),
}

// MARK: - Category Models

@Serializable
data class ArticleCategory(
    val id: String,
    val name: String = "",
    val color: String? = null,
    val description: String? = null,
    val displayOrder: Int? = null,
    val active: Boolean? = null,
    @SerialName("_count") val count: CategoryCount? = null,
) {
    val productCount: Int get() = count?.products ?: 0
}

@Serializable
data class CategoryCount(
    val products: Int = 0,
)

// MARK: - Product Models

@Serializable
data class ArticleProduct(
    val id: String,
    val name: String = "",
    val description: String? = null,
    val type: String? = null,
    val sku: String? = null,
    val gtin: String? = null,
    val price: Double? = null,
    val cost: Double? = null,
    val taxRate: Double? = null,
    /** IVA del producto (IVA por producto). Sólo se MUESTRA (plan 7, D2): se cambia en el dashboard. */
    val ivaTratamiento: String? = null,
    /** Vino del catálogo guardado (sin red): su ficha es de sólo lectura (plan 7, r2 R2-14). No viaja. */
    @kotlinx.serialization.Transient val desdeCatalogoGuardado: Boolean = false,
    val active: Boolean? = null,
    val trackInventory: Boolean? = null,
    val inventoryMethod: String? = null,
    val unit: String? = null,
    /** `price` y `cost` son por kilo. `null`: el SERVIDOR no lo dijo. */
    val soldByWeight: Boolean? = null,
    val categoryId: String? = null,
    val category: ArticleCategory? = null,
    val modifierGroups: List<ProductModifierGroupJoin>? = null,
    val durationMinutes: Int? = null,
) {
    /** Las mismas iniciales que las tarjetas del POS («Agua mineral» → «AM»; antes «AG»): una sola regla en ANDROID (D16, 3-nov). */
    val initials: String
        get() = inicialesDeTile(name)

    val displayPrice: String
        get() = when {
            price != null -> formatMoney(price)
            else -> "—"
        }

    val displayDuration: String?
        get() = durationMinutes?.let { mins ->
            if (mins >= 60) {
                val hours = mins / 60
                val remainder = mins % 60
                if (remainder > 0) "${hours}h ${remainder}min" else "${hours}h"
            } else {
                "${mins}min"
            }
        }

    val isService: Boolean
        get() = type == "APPOINTMENTS_SERVICE"

    val productType: ProductType
        get() = when (type) {
            "REGULAR" -> ProductType.REGULAR
            "FOOD_AND_BEV" -> ProductType.FOOD_AND_BEV
            "APPOINTMENTS_SERVICE" -> ProductType.APPOINTMENTS_SERVICE
            "OTHER" -> ProductType.OTHER
            else -> ProductType.REGULAR
        }
}

@Serializable
data class ProductModifierGroupJoin(
    val id: String,
    val groupId: String? = null,
    val displayOrder: Int? = null,
    val group: ModifierGroup? = null,
)

// MARK: - Modifier Group & Modifier Models

@Serializable
data class ModifierGroup(
    val id: String,
    val name: String = "",
    val required: Boolean = false,
    val allowMultiple: Boolean = false,
    val minSelections: Int? = null,
    val maxSelections: Int? = null,
    val active: Boolean? = null,
    val modifiers: List<ArticleModifier>? = null,
) {
    val modifierCount: Int get() = modificadoresEditables().size

    /** Lo que se ofrece y se edita en la hoja del grupo: los archivados no cuentan. */
    fun modificadoresEditables(): List<ArticleModifier> = modifiers.orEmpty().filter { it.active != false }
}

/**
 * Named ArticleModifier (NOT Modifier) to avoid collision with androidx.compose.ui.Modifier.
 */
@Serializable
data class ArticleModifier(
    val id: String,
    val name: String = "",
    val price: Double? = null,
    val active: Boolean? = null,
    val rawMaterialId: String? = null,
    val inventoryMode: String? = null,
    val quantityPerUnit: Double? = null,
    val unit: String? = null,
    /** El insumo ligado (nombre, unidad y existencia), como viene en `modifier-groups`. */
    val rawMaterial: RawMaterial? = null,
) {
    val displayPrice: String
        get() = if (price != null && price != 0.0) {
            "+${formatMoney(price)}"
        } else {
            ""
        }
}

// MARK: - Discount Models

@Serializable
data class AdminDiscount(
    val id: String,
    val name: String = "",
    val type: String = "PERCENTAGE",
    val value: Double = 0.0,
    val scope: String = "ORDER",
    val active: Boolean? = null,
    val requiresApproval: Boolean? = null,
    val targetItemIds: List<String>? = null,
    val targetCategoryIds: List<String>? = null,
) {
    val discountType: DiscountType
        get() = when (type) {
            "PERCENTAGE" -> DiscountType.PERCENTAGE
            "FIXED_AMOUNT" -> DiscountType.FIXED
            "COMP" -> DiscountType.COMP
            else -> DiscountType.PERCENTAGE
        }

    val discountScope: DiscountScope
        get() = when (scope) {
            "ORDER" -> DiscountScope.ORDER
            "ITEM" -> DiscountScope.ITEM
            "CATEGORY" -> DiscountScope.CATEGORY
            "MODIFIER" -> DiscountScope.MODIFIER
            "MODIFIER_GROUP" -> DiscountScope.MODIFIER_GROUP
            "CUSTOMER_GROUP" -> DiscountScope.CUSTOMER_GROUP
            "QUANTITY" -> DiscountScope.QUANTITY
            else -> DiscountScope.ORDER
        }

    /** hz:2eb4740a:D14: «por producto» sin ninguno elegido = TODOS, como lo crea el DASHBOARD y lo lee el SERVIDOR. */
    val esDeTodosLosProductos: Boolean get() = discountScope == DiscountScope.ITEM && targetItemIds.isNullOrEmpty()

    val alcanceEnTexto: String get() = if (esDeTodosLosProductos) "Todos los productos" else discountScope.label

    val formattedValue: String
        get() = when (discountType) {
            // hz:9520ac8a:D4 · B (Codex B r4 #5): con sus decimales (12.5 %, no 13 %); un entero se ve igual que antes.
            DiscountType.PERCENTAGE ->
                "${java.math.BigDecimal.valueOf(value).setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()}%"
            DiscountType.FIXED -> formatMoney(value)
            DiscountType.COMP -> "Cortesía"
        }

    val emoji: String
        get() {
            val lower = name.lowercase(Locale.US)
            return when {
                lower.contains("cumpleaños") || lower.contains("birthday") -> "🎂"
                lower.contains("empleado") || lower.contains("staff") -> "👤"
                lower.contains("vip") || lower.contains("cliente") -> "⭐"
                lower.contains("happy hour") || lower.contains("hora feliz") -> "🍹"
                lower.contains("cortesía") || lower.contains("cortesia") || discountType == DiscountType.COMP -> "🎁"
                lower.contains("promo") || lower.contains("oferta") -> "🏷️"
                else -> "💰"
            }
        }
}

// MARK: - Coupon Models

@Serializable
data class AdminCoupon(
    val id: String,
    val discountId: String = "",
    val code: String = "",
    val maxUses: Int? = null,
    val maxUsesPerCustomer: Int? = null,
    val currentUses: Int? = null,
    val minPurchaseAmount: Double? = null,
    val validFrom: String? = null,
    val validUntil: String? = null,
    val active: Boolean? = null,
    val discount: AdminDiscount? = null,
) {
    val isExpired: Boolean
        get() {
            val until = validUntil ?: return false
            val expiry = com.avoqado.pos.core.util.VenueDateTimeFormatter.parseIso(until)
                ?: return false
            return expiry.isBefore(java.time.Instant.now())
        }

    val usageText: String
        get() {
            val uses = currentUses ?: 0
            return if (maxUses != null) {
                "$uses / $maxUses usos"
            } else {
                "$uses usos"
            }
        }
}

// MARK: - Credit Pack Models

@Serializable
data class CreditPack(
    val id: String,
    val name: String = "",
    val description: String? = null,
    val price: Double = 0.0,
    val currency: String? = null,
    val validityDays: Int? = null,
    /** hz:79185340:D6: los días de [validityDays] corren desde la primera clase reservada. Servidor viejo = sin la llave = normal. Se cambia en el DASHBOARD. */
    val validityStartsOnFirstClass: Boolean = false,
    val maxPerCustomer: Int? = null,
    val active: Boolean? = null,
    val displayOrder: Int? = null,
    val items: List<CreditPackItem>? = null,
    /**
     * La foto de este paquete firmada por el servidor (D4). Es opaca para la app: se guarda con la venta y se devuelve al entregar,
     * para que se entregue lo vendido aunque el paquete cambie. Null = servidor viejo o paquete sin foto: se entrega el vigente.
     */
    val saleProof: String? = null,
    /**
     * hz:3a184f5b:D5: clases o servicios del paquete que hoy impiden venderlo (sin «Acepta paquetes de créditos» o
     * borrados). Lleno = el servidor no lo vende; null o vacío = se vende (null también es un servidor viejo que no lo manda).
     */
    val clasesSinPaquetes: List<String>? = null,
) {
    val displayPrice: String
        get() = formatMoney(price)

    /** hz:05efe1a4:D3: los tipos de todo lo que trae (un renglón que sirve para varias los manda en `covers`); null = servidor viejo. */
    private val productTypes: List<String?>?
        get() = tiposLeidos(items.orEmpty().flatMap { i -> i.covers?.map { it.type } ?: listOf(i.product?.type) })

    /** La vigencia en la lista del POS: «30 días», «∞ días» o, hz:79185340:D6, «30 días desde la primera clase» (o «cita»). */
    val validityLabel: String
        get() = if (validityStartsOnFirstClass && validityDays != null) {
            "${Plurales.contar(validityDays, "día")} desde la primera ${palabrasDelPaquete(productTypes).reserva}"
        } else {
            "${validityDays ?: "∞"} días"
        }

    /** Number of distinct products in the pack. */
    val itemCount: Int
        get() = items?.size ?: 0

    /** Total prepaid credits across all items (sum of quantities). Con un Ilimitado suma su 99,999: no se enseña, usa [creditsLabel]. */
    val creditCount: Int
        get() = items?.sumOf { it.quantity } ?: 0

    /** D679: algún renglón es Ilimitado (por dentro 99,999 con su marca, como Mindbody). */
    val isUnlimited: Boolean
        get() = items?.any { it.unlimited } == true

    /** Lo que se enseña al vender (cuadrícula, carrito, ficha del cliente): «Ilimitado» o «5 créditos», nunca 99,999. */
    val creditsLabel: String
        get() = if (isUnlimited) "Ilimitado" else "$creditCount créditos"
}

@Serializable
data class CreditPackItem(
    val id: String,
    val productId: String = "",
    val quantity: Int = 1,
    val product: CreditPackItemProduct? = null,
    /** D679: renglón Ilimitado. Servidor viejo = sin la llave = normal. Se crea y se cambia en el DASHBOARD. */
    val unlimited: Boolean = false,
    /** Sólo si el renglón sirve para varias con una cantidad: todas ellas. */
    val covers: List<CreditPackItemProduct>? = null,
)

@Serializable
data class CreditPackItemProduct(
    val id: String,
    val name: String = "",
    val type: String? = null,
)

// MARK: - Customer credit balance (staff POS: sell in person / redeem)

@Serializable
data class CreditPurchaseBalance(
    val id: String,
    val expiresAt: String? = null,
    /** hz:79185340:D6: con número y sin [expiresAt], la compra espera su primera clase (un Ilimitado sin estrenar). Null = compra normal o servidor viejo. */
    val daysFromFirstClass: Int? = null,
    /** hz:05efe1a4:D3: los tipos de todo lo que trae la compra; sólo llega sin estrenar. Null = servidor viejo. */
    val productTypes: List<String?>? = null,
    val creditPack: CreditPackName? = null,
    val itemBalances: List<CreditBalanceItem> = emptyList(),
) {
    val packName: String get() = creditPack?.name ?: "Paquete"
}

@Serializable
data class CreditPackName(val name: String = "")

@Serializable
data class CreditBalanceItem(
    val id: String,
    val productId: String? = null,
    val originalQuantity: Int = 0,
    val remainingQuantity: Int = 0,
    val product: CreditBalanceProduct? = null,
    /** D679: saldo de un Ilimitado (99,999 por dentro). Copia la marca de lo vendido y nunca cambia. */
    val unlimited: Boolean = false,
) {
    val productName: String get() = product?.name ?: "Servicio"
}

/**
 * D679 (N28): lo que se enseña del saldo de un renglón. Un Ilimitado dice «Ilimitado · vence el 22 de diciembre» (la fecha en la
 * zona del negocio, como el texto del SERVIDOR); uno normal, «3 de 5 disponibles» o, con [conTotal] en `false`, «3 disponibles».
 */
fun CreditPurchaseBalance.textoDelSaldo(item: CreditBalanceItem, conTotal: Boolean = true, timezone: String? = null): String {
    if (!item.unlimited) {
        return if (conTotal) "${item.remainingQuantity} de ${item.originalQuantity} disponibles" else "${item.remainingQuantity} disponibles"
    }
    val vence = VenueDateTimeFormatter.parseIso(expiresAt)
        ?: return if (daysFromFirstClass != null) "Ilimitado · empieza en la primera ${palabrasDelPaquete(productTypes).reserva}" else "Ilimitado"
    val fecha = VenueTimeZone.at(vence, timezone).format(DateTimeFormatter.ofPattern("d 'de' MMMM", VenueDateTimeFormatter.SPANISH_MX))
    return "Ilimitado · vence el $fecha"
}

@Serializable
data class CreditBalanceProduct(
    val id: String = "",
    val name: String = "",
    val type: String? = null,
    val imageUrl: String? = null,
)

// MARK: - Raw Material & Recipe Models

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class RawMaterial(
    val id: String,
    val name: String = "",
    val sku: String? = null,
    val category: String? = null,
    /** `inventory/raw-materials` la manda como `onHand`; `modifier-groups`, como `currentStock`. */
    @JsonNames("onHand") val currentStock: Double? = null,
    val unit: String? = null,
    val costPerUnit: Double? = null,
    val active: Boolean? = null,
)

@Serializable
data class Recipe(
    val id: String,
    val productId: String = "",
    val portionYield: Double? = null,
    val totalCost: Double? = null,
    val prepTime: Int? = null,
    val cookTime: Int? = null,
    val notes: String? = null,
    val lines: List<RecipeLine>? = null,
)

@Serializable
data class RecipeLine(
    val id: String,
    val rawMaterialId: String = "",
    val quantity: Double = 0.0,
    val unit: String? = null,
    val isOptional: Boolean? = null,
    val substituteNotes: String? = null,
    val rawMaterial: RawMaterial? = null,
)
