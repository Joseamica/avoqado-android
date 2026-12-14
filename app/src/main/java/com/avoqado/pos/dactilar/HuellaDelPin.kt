package com.avoqado.pos.dactilar

/**
 * De quién es el PIN que la caja manda por un dedo (hz:45c542ef:D1): la persona (`paraStaffVenueId`) y la revisión de su huella
 * (`huellaRevision`). Siempre van juntas: el SERVIDOR rechaza la persona sin revisión, y por eso las rutas con PIN reciben UN valor
 * de éstos (o `null` = el PIN tecleado de siempre) y nunca dos campos sueltos.
 */
data class HuellaDelPin(val paraStaffVenueId: String, val huellaRevision: String)

/** Lo que manda un PIN guardado de esta persona, con la revisión de la huella con que se reconoció. */
fun HuellaDeLaSucursal.paraElPin() = HuellaDelPin(staffVenueId, revision)
