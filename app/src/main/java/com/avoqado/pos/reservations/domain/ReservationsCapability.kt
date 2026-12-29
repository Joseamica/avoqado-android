package com.avoqado.pos.reservations.domain

data class ReservationsCapability(
    val canRead: Boolean,
    val canCreate: Boolean,
    val canUpdate: Boolean,
    val canCancel: Boolean,
    /** hz:0e9fdf20:D24: `payments:create`. Recibe un anticipo quien cobra, aunque no pueda editar citas. */
    val canCharge: Boolean = false,
) {
    val any: Boolean get() = canRead || canCreate || canUpdate || canCancel

    companion object {
        fun fromPermissions(perms: List<String>): ReservationsCapability {
            val set = perms.toSet()
            // Server emits "*:*" for SUPERADMIN; legacy clients also accept bare "*".
            // "reservations:*" is the resource-scoped wildcard.
            val wildcard = "*:*" in set || "*" in set || "reservations:*" in set
            return ReservationsCapability(
                canRead = wildcard || "reservations:read" in set,
                canCreate = wildcard || "reservations:create" in set,
                canUpdate = wildcard || "reservations:update" in set,
                canCancel = wildcard || "reservations:cancel" in set,
                canCharge = "*:*" in set || "*" in set || "payments:*" in set || "payments:create" in set,
            )
        }
    }
}
