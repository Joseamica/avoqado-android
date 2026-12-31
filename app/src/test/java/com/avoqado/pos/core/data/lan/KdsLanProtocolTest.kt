package com.avoqado.pos.core.data.lan

import com.avoqado.pos.kds.domain.PreparationCounts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * El cable de la operación `comanda` (etapa 3 del KDS, 3.5, D4). Igual que `LeaseProtocolTest`: los JSON literales de
 * abajo son el contrato con avoqado-ios (`KdsLanProtocolTests`). Si un nombre de campo cambia, cambia en los dos.
 */
class KdsLanProtocolTest {

    private val comanda = KdsComanda(
        venueId = "venue-1", deviceId = "tablet-1", sourceKey = "sale:ext-1:st_barra", stationId = "st_barra",
        orderNumber = "1234", orderType = "En tienda", orderId = null, createdAtMillis = 1_700_000_000_000L,
        items = listOf(KdsComandaItem(id = "oi_2", productName = "Café", quantity = 1, modifiers = listOf("Sin azúcar"), notes = null)),
    )

    @Test
    fun `la comanda viaja con los campos exactos que espera Swift - y los nulos van EXPLICITOS`() {
        val encoded = KdsLanProtocol.encode(comanda)
        assertTrue(encoded, encoded.contains("\"v\":1"))
        assertTrue(encoded, encoded.contains("\"op\":\"comanda\""))
        assertTrue(encoded, encoded.contains("\"sourceKey\":\"sale:ext-1:st_barra\""))
        assertTrue(encoded, encoded.contains("\"createdAtMillis\":1700000000000"))
        // 🔴 Asimetría del cable (regla §3.2 del hub): Kotlin manda `null`; Swift tiene que aguantarlo.
        assertTrue(encoded, encoded.contains("\"orderId\":null"))
        assertTrue(encoded, encoded.contains("\"notes\":null"))
    }

    @Test
    fun `decodifica una comanda de Swift, que OMITE los nulos`() {
        val fromIOS = """{"v":1,"op":"comanda","venueId":"venue-1","deviceId":"ipad-1","sourceKey":"round:rk-9:st_barra","stationId":"st_barra","orderNumber":"77","orderType":"Mesa 8 · Aperitivos","createdAtMillis":1700000000000,"items":[{"id":"oi_9","productName":"Café","quantity":2,"modifiers":["Sin azúcar"]}]}"""

        val c = KdsLanProtocol.decodeComanda(fromIOS)

        assertNotNull(c)
        assertEquals("round:rk-9:st_barra", c!!.sourceKey)
        assertEquals("Mesa 8 · Aperitivos", c.orderType)
        assertNull(c.orderId)
        assertNull(c.items.single().notes)
        assertEquals(listOf("Sin azúcar"), c.items.single().modifiers)
    }

    @Test
    fun `KDS 3_6 el tiempo del platillo viaja en cada renglon - explicito aunque sea null`() {
        assertTrue(KdsLanProtocol.encode(comanda).contains("\"course\":null"))
        val conTiempo = comanda.copy(items = comanda.items.map { it.copy(course = "Aperitivos") })
        assertTrue(KdsLanProtocol.encode(conTiempo).contains("\"course\":\"Aperitivos\""))
    }

    @Test
    fun `KDS 3_6 decodifica el tiempo que manda Swift, y sin el campo queda en null`() {
        val fromIOS = """{"v":1,"op":"comanda","venueId":"venue-1","deviceId":"ipad-1","sourceKey":"round:rk-9:st_barra","stationId":"st_barra","orderNumber":"77","orderType":"Mesa 8","createdAtMillis":1700000000000,"items":[{"id":"oi_9","productName":"Guacamole","quantity":2,"modifiers":[],"course":"Aperitivos"},{"id":"oi_10","productName":"Agua","quantity":1,"modifiers":[]}]}"""

        val c = KdsLanProtocol.decodeComanda(fromIOS)!!

        assertEquals("Mesa 8", c.orderType)
        assertEquals(listOf("Aperitivos", null), c.items.map { it.course })
    }

    @Test
    fun `decodifica un acuse de Swift y lo reconoce como acuse de SU folio`() {
        val fromIOS = """{"v":1,"status":"ok","sourceKey":"sale:ext-1:st_barra"}"""
        assertTrue(KdsLanProtocol.esAcuse(fromIOS, "sale:ext-1:st_barra"))
    }

    @Test
    fun `P1 un acuse con otro folio, un error o basura NO es acuse`() {
        val folio = "sale:ext-1:st_barra"
        assertFalse(KdsLanProtocol.esAcuse("""{"v":1,"status":"ok","sourceKey":"sale:ext-2:st_barra"}""", folio))
        assertFalse(KdsLanProtocol.esAcuse("""{"v":1,"status":"ok"}""", folio))
        // Lo que contesta un Android VIEJO (LeaseResponse con nulos explícitos) y un iPad VIEJO (sin nulos): sin acuse ⇒ papel.
        assertFalse(KdsLanProtocol.esAcuse("""{"v":1,"status":"error","lease":null,"holder":null,"currentEpoch":null,"leases":null,"message":"Operación desconocida: comanda"}""", folio))
        assertFalse(KdsLanProtocol.esAcuse("""{"v":1,"status":"error","message":"Operación desconocida: comanda"}""", folio))
        assertFalse(KdsLanProtocol.esAcuse("""{"v":2,"status":"ok","sourceKey":"$folio"}""", folio))
        assertFalse(KdsLanProtocol.esAcuse("{roto", folio))
        assertFalse(KdsLanProtocol.esAcuse(null, folio))
    }

    @Test
    fun `el acuse y el rechazo que produce esta app se leen igual`() {
        assertTrue(KdsLanProtocol.esAcuse(KdsLanProtocol.encode(KdsLanProtocol.acuse("sale:ext-1:st_barra")), "sale:ext-1:st_barra"))
        val rechazo = KdsLanProtocol.encode(KdsLanProtocol.rechazo("Venue ajeno"))
        assertFalse(KdsLanProtocol.esAcuse(rechazo, "sale:ext-1:st_barra"))
        assertEquals("Venue ajeno", KdsLanProtocol.decodeAck(rechazo)?.message)
    }

    /** Codex r1 #5: una pantalla sin actualizar guarda la comanda, dice «ok» y no enseña la alergia. Su «ok» no basta: sale en papel. */
    @Test
    fun `hz15ec4b14 D25 con nota sólo cuenta el acuse de una pantalla que la enseña`() {
        val folio = comanda.sourceKey
        val conNota = comanda.copy(notaDeLaCuenta = "sin nuez")
        val viejo = """{"v":1,"status":"ok","sourceKey":"$folio"}"""
        assertFalse(KdsLanProtocol.esAcuse(viejo, folio, conNota = conNota.llevaNota))
        assertTrue(KdsLanProtocol.esAcuse(viejo, folio, conNota = comanda.llevaNota))
        assertTrue(KdsLanProtocol.esAcuse(KdsLanProtocol.encode(KdsLanProtocol.acuse(folio, conNota = true)), folio, conNota = true))
        // Sin nota, los dos mensajes son los de siempre.
        assertFalse(KdsLanProtocol.encode(comanda).contains("notaDeLaCuenta"))
        assertFalse(KdsLanProtocol.encode(KdsLanProtocol.acuse(folio)).contains("\"nota\""))
        assertEquals(conNota, KdsLanProtocol.decodeComanda(KdsLanProtocol.encode(conNota)))
    }

    /** Codex r2: la nota va una vez por mensaje. Repetida en cada platillo, una ronda grande dejaba de caber y ya no se mandaba. */
    @Test
    fun `hz15ec4b14 D25 una ronda grande con nota larga cabe, y partida la lleva en cada parte`() {
        val nota = "alérgico a la nuez ".repeat(50)
        val ronda = comanda.copy(items = List(100) { i -> comanda.items.single().copy(id = "oi_$i") }, notaDeLaCuenta = nota)
        assertEquals(listOf(ronda), KdsLanProtocol.partesQueCaben(ronda))
        val partes = KdsLanProtocol.partesQueCaben(tardia.copy(items = List(90) { i -> tardia.items.single().copy(id = "oi_$i", notes = "ñ".repeat(700)) }, notaDeLaCuenta = nota))
        assertTrue(partes.size > 1 && partes.all { it.notaDeLaCuenta == nota })
    }

    @Test
    fun `opDe lee solo el op, sin decodificar el resto`() {
        assertEquals("comanda", KdsLanProtocol.opDe(KdsLanProtocol.encode(comanda)))
        assertEquals("list", KdsLanProtocol.opDe("""{"v":1,"op":"list"}"""))
        assertEquals("acquire", KdsLanProtocol.opDe("""  {"op":"acquire","tableId":"m5"}  """))
        assertNull(KdsLanProtocol.opDe("esto no es json"))
        assertNull(KdsLanProtocol.opDe("""{"v":1}"""))
    }

    @Test
    fun `campos desconocidos de un peer mas nuevo no rompen el decode`() {
        val fromNewer = """{"v":1,"op":"comanda","venueId":"v","deviceId":"d","sourceKey":"sale:x:st","stationId":"st","orderNumber":"1","orderType":"En tienda","createdAtMillis":1,"items":[],"futureField":"algo"}"""
        assertNotNull(KdsLanProtocol.decodeComanda(fromNewer))
        assertNotNull(KdsLanProtocol.decodeAck("""{"v":1,"status":"ok","sourceKey":"x","extra":42}"""))
    }

    // MARK: - hz:74e85c6b:D2, la comanda que llega tarde

    @Test
    fun `P1 una comanda en vivo se escribe byte por byte igual que antes`() {
        assertEquals(
            """{"v":1,"op":"comanda","venueId":"venue-1","deviceId":"tablet-1","sourceKey":"sale:ext-1:st_barra","stationId":"st_barra",""" +
                """"orderNumber":"1234","orderType":"En tienda","orderId":null,"createdAtMillis":1700000000000,"items":[{"id":"oi_2",""" +
                """"productName":"Café","quantity":1,"modifiers":["Sin azúcar"],"notes":null,"course":null}]}""",
            KdsLanProtocol.encode(comanda),
        )
    }

    private val tardia = comanda.copy(
        haceMillis = 5_400_000, preparationVersion = 1,
        items = comanda.items.map { it.copy(externalId = "sync:r:0", preparation = PreparationCounts(PENDING = 1), preparationRevision = 2) },
    )

    @Test
    fun `una comanda tardia va y vuelve con su hora y su revision`() {
        val linea = KdsLanProtocol.encode(tardia)
        assertTrue(linea, linea.contains("\"haceMillis\":5400000"))
        assertTrue(linea, linea.contains("\"preparationRevision\":2"))
        assertEquals(tardia, KdsLanProtocol.decodeComanda(linea))
    }

    @Test
    fun `la comanda de una caja vieja se lee sin hora y en revision 0`() {
        val c = KdsLanProtocol.decodeComanda(KdsLanProtocol.encode(comanda))!!
        assertNull(c.haceMillis)
        assertEquals(0, c.items.single().preparationRevision)
        assertFalse(c.items.single().tardia)
    }

    @Test
    fun `una comanda que no cabe en una linea se parte con el mismo folio, en orden y sin perder ni repetir productos`() {
        assertEquals(listOf(tardia), KdsLanProtocol.partesQueCaben(tardia))
        val grande = tardia.copy(items = List(90) { i -> tardia.items.single().copy(id = "oi_$i", notes = "ñ".repeat(700)) })
        assertTrue(KdsLanProtocol.encode(grande).toByteArray().size > LineaAcotada.MAX_BYTES)

        val partes = KdsLanProtocol.partesQueCaben(grande)

        assertTrue(partes.size > 1)
        assertTrue(partes.all { KdsLanProtocol.encode(it).toByteArray().size < LineaAcotada.MAX_BYTES })
        assertEquals(grande.items, partes.flatMap { it.items })
        assertTrue(partes.all { it.copy(items = emptyList()) == grande.copy(items = emptyList()) })
    }

    // Codex plan r1 #1: su «Listo» cierra el folio entero; con la mitad en la pantalla, la otra mitad quedaría escondida.
    @Test
    fun `P1 una comanda de un solo Listo que no cabe no se parte`() {
        val grande = comanda.copy(items = List(90) { i -> comanda.items.single().copy(id = "oi_$i", notes = "x".repeat(900)) })
        assertTrue(KdsLanProtocol.encode(grande).toByteArray().size > LineaAcotada.MAX_BYTES)
        assertEquals(listOf(grande), KdsLanProtocol.partesQueCaben(grande))
    }

    // Codex plan r2 H10: la caja la guardó porque cabía; la hora que se le agrega al reenviarla no puede volverla imposible de mandar.
    @Test
    fun `una de un solo Listo que cabia justo va sin la hora`() {
        val tope = LineaAcotada.MAX_BYTES - 1
        val relleno = tope - KdsLanProtocol.encode(comanda.copy(orderNumber = "")).toByteArray().size
        val justa = comanda.copy(orderNumber = "x".repeat(relleno))
        assertEquals(tope, KdsLanProtocol.encode(justa).toByteArray().size)
        assertEquals(listOf(justa), KdsLanProtocol.partesQueCaben(justa.copy(haceMillis = 5_400_000)))
    }

    /** Lo que decide es el lector de la pantalla: pasado el tope corta sin contestar, y la caja lo volvería a mandar para siempre. */
    @Test
    fun `cabe es lo que el lector de la pantalla acepta`() {
        fun de(bytes: Int) = comanda.copy(orderNumber = "x".repeat(bytes - KdsLanProtocol.encode(comanda.copy(orderNumber = "")).toByteArray().size))
        fun laLee(c: KdsComanda) = LineaAcotada.leer((KdsLanProtocol.encode(c) + "\n").byteInputStream()) != null
        for (bytes in listOf(LineaAcotada.MAX_BYTES - 1, LineaAcotada.MAX_BYTES + 1)) assertEquals("$bytes bytes", laLee(de(bytes)), KdsLanProtocol.cabe(de(bytes)))
        assertTrue(KdsLanProtocol.cabe(de(LineaAcotada.MAX_BYTES - 1)))
    }

    @Test
    fun `un solo producto que no cabe ya no se parte`() {
        val enorme = tardia.copy(items = tardia.items.map { it.copy(notes = "x".repeat(70_000)) })
        assertEquals(listOf(enorme), KdsLanProtocol.partesQueCaben(enorme))
    }
}
