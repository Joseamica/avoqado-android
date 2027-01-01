package com.avoqado.pos.pos.data

import com.avoqado.pos.cashdrawer.data.InstanteMonotonico
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.pos.data.model.ReglaAutomatica
import com.avoqado.pos.pos.domain.horaDelServidor
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * hz:3d4be3d8:D3: los descuentos que la caja pone sola bajan en la respuesta del catálogo y se guardan aparte, por sucursal, con la hora
 * del SERVIDOR. Sin internet y tras reiniciar siguen ahí; los de otra sucursal nunca se usan aquí.
 */
class ProductsRepositoryAutomaticosTest {

    private val servidor = MockWebServer()
    private var sucursal = "venue-a"
    private var sesion = 0L
    private var sinRed = false

    /** Lo que pasa en el aparato mientras la petición va en camino. */
    private var enCamino: () -> Unit = {}
    private var respuesta: Response? = null

    private val almacen = mockk<SecureStorage> {
        every { venueId } answers { sucursal }
        every { accessToken } returns "token"
        every { generacion } answers { sesion }
        every { siSigueLaGeneracion(any(), any()) } answers { (firstArg<Long>() == sesion).also { if (it) secondArg<() -> Unit>()() } }
    }

    /** El disco del aparato: sobrevive a [reiniciar]. */
    private val disco = mutableMapOf<String, CachedPayloadEntity>()
    private val dao = mockk<CachedPayloadDao> {
        coEvery { this@mockk.get(any()) } answers { disco[firstArg<String>()].also { alLeer(firstArg()) } }
        coEvery { upsert(any()) } answers { firstArg<CachedPayloadEntity>().let { disco[it.cacheKey] = it } }
    }
    private val llaveDeA = "${PayloadCache.TYPE_AUTOMATICOS}:venue-a"
    private val enDisco get() = disco[llaveDeA]?.json

    /** Lo que pasa en el aparato mientras se lee esa llave del disco (lo leído ya es lo de antes). */
    private var alLeer: (String) -> Unit = {}

    private val cliente = OkHttpClient.Builder().addInterceptor { cadena ->
        if (sinRed) throw IOException("sin red")
        val pedida = cadena.request()
        cadena.proceed(pedida.newBuilder().url(servidor.url(pedida.url.encodedPath)).build()).also {
            respuesta = it
            enCamino()
        }
    }.build()

    private fun reiniciar() = ProductsRepository(almacen, cliente, PayloadCache(dao))

    @Before
    fun prender() = servidor.start()

    @After
    fun apagar() = servidor.shutdown()

    private val hora = "2026-12-28T18:00:00.000Z"
    private val panes = """{"id":"r1","name":"Hora feliz","value":20,"priority":3,"scope":"ITEM","productIds":["pa"],"categoryIds":[],
        "validFrom":"2026-12-01T06:00:00.000Z","validUntil":null,"daysOfWeek":[1,2],"timeFrom":"17:00","timeUntil":"19:00","firma":"f1"}"""
    private val cafes = """{"id":"r2","name":"Martes de café","value":12.5,"scope":"CATEGORY","categoryIds":["cat-a"],"firma":"f2"}"""

    /** [automaticos] null = un SERVIDOR anterior, que no manda el campo. */
    private fun contesta(automaticos: String?, catalogAt: String? = hora) {
        val campo = automaticos?.let { ""","automaticos":$it""" }.orEmpty()
        servidor.enqueue(MockResponse().setBody("""{"catalogAt":${catalogAt?.let { "\"$it\"" }},"data":[{"id":"pa","name":"Pan","price":10,"trackInventory":true,"availableQuantity":5}]$campo}"""))
    }

    private fun ProductsRepository.reglas() = automaticos.value?.reglas.orEmpty().map { it.id }

    /** Una caja que ya bajó las dos reglas. */
    private suspend fun conDosReglas(): ProductsRepository {
        contesta("[$panes,$cafes]")
        return reiniciar().also { it.fetchProducts() }
    }

    /** hz:2eb4740a:D14: como baja una de un grupo de clientes. */
    private fun deGrupo(id: String, campos: String) =
        """{"id":"$id","name":"Empleados",$campos,"priority":9,"scope":"ITEM","productIds":[],"firma":"f"}"""

    @Test
    fun `la de un grupo de clientes se lee, en porciento o en pesos, y sin ese grupo no se aplica`() = runBlocking {
        val grupo = """"customerGroupId":"g1","requiere":["GRUPO"]"""
        contesta("[${deGrupo("g30", """$grupo,"porcentaje":30""")},$cafes,${deGrupo("g10", """$grupo,"montoCents":1000,"value":null""")}]")
        val repo = reiniciar().also { it.fetchProducts() }

        assertEquals(listOf("g30", "r2", "g10"), repo.reglas())
        assertEquals(1, repo.products.value.size)
        val reglas = repo.automaticos.value!!.reglas
        assertEquals(listOf(30.0 to null, 12.5 to null, null to 1_000), reglas.map { it.porCiento to it.montoCents })
        fun toca(grupoId: String?) =
            com.avoqado.pos.pos.domain.AutomaticosDeCaja.elegir(reglas, "pa", "cat", 5_000, Instant.parse(hora), java.time.ZoneId.of("America/Mexico_City"), grupoId)?.id
        assertEquals(listOf(null, null, "g30"), listOf(toca(null), toca("g2"), toca("g1")))

        sinRed = true
        assertEquals("y vuelven del disco", reglas, reiniciar().also { it.fetchProducts() }.automaticos.value?.reglas)
    }

    /** Nunca se adivina de quién es: la que no dice bien su grupo no se pone, ni a los de ese grupo ni a cualquiera. */
    @Test
    fun `la de un grupo que no se entiende se salta, y las demas y el catalogo entran`() = runBlocking {
        val malas = listOf(
            """"customerGroupId":"g1","requiere":["GRUPO"],"value":30""",
            """"customerGroupId":"g1","requiere":["GRUPO"],"value":30,"porcentaje":30""",
            """"customerGroupId":"g1","requiere":["GRUPO"],"porcentaje":30,"montoCents":1000""",
            """"customerGroupId":"g1","requiere":["GRUPO"]""",
            """"customerGroupId":"g1","requiere":["GRUPO"],"montoCents":0""",
            """"customerGroupId":"g1","porcentaje":30""",
            """"customerGroupId":"g1","value":30""",
            """"customerGroupId":"g1","requiere":[],"montoCents":1000""",
            """"requiere":["GRUPO"],"porcentaje":30""",
            """"requiere":["GRUPO"],"value":30""",
            """"requiere":["GRUPO"],"montoCents":1000""",
            """"customerGroupId":null,"requiere":["GRUPO"],"montoCents":1000""",
            """"customerGroupId":"g1","requiere":["GRUPO","MINIMO"],"porcentaje":30""",
            """"customerGroupId":"g1","requiere":["MINIMO"],"porcentaje":30""",
            """"porcentaje":30""",
        ).map { deGrupo(id = it.replace('"', '\''), campos = it) }
        contesta("[$panes,${malas.joinToString(",")},$cafes]")
        val repo = reiniciar().also { it.fetchProducts() }

        assertEquals(listOf("r1", "r2"), repo.reglas())
        assertEquals(listOf("pa"), repo.products.value.map { it.id })
        assertNull(repo.error.value)

        // Control: un porcentaje suelto en una general no cuenta, como hasta hoy.
        contesta("[${deGrupo("bien", """"montoCents":1000,"porcentaje":30""")}]")
        repo.fetchProducts()
        assertEquals(null to 1_000, repo.automaticos.value?.reglas?.single()?.let { it.porCiento to it.montoCents })
    }

    @Test
    fun `las reglas bajan con el catalogo y quedan guardadas aparte de los productos`() = runBlocking {
        val repo = conDosReglas()

        val bajaron = repo.automaticos.value!!
        assertEquals(hora, bajaron.catalogAt)
        assertEquals("venue-a", bajaron.venueId)
        assertEquals(
            listOf(
                ReglaAutomatica(
                    id = "r1", name = "Hora feliz", value = 20.0, priority = 3, scope = "ITEM", productIds = listOf("pa"),
                    validFrom = "2026-12-01T06:00:00.000Z", daysOfWeek = listOf(1, 2), timeFrom = "17:00", timeUntil = "19:00", firma = "f1",
                ),
                ReglaAutomatica(id = "r2", name = "Martes de café", value = 12.5, scope = "CATEGORY", categoryIds = listOf("cat-a"), firma = "f2"),
            ),
            bajaron.reglas,
        )
        assertNotNull(enDisco)
        assertEquals(listOf("pa"), repo.products.value.map { it.id })
    }

    @Test
    fun `sin internet y con la app recien abierta siguen las mismas reglas y la misma hora`() = runBlocking {
        val antes = conDosReglas().automaticos.value

        sinRed = true
        val reiniciada = reiniciar()
        reiniciada.fetchProducts()

        assertNotNull(antes)
        assertEquals(antes, reiniciada.automaticos.value)
    }

    @Test
    fun `se leen del disco aunque los productos ya esten en pantalla`() = runBlocking {
        conDosReglas()
        val guardadas = disco.remove(llaveDeA)!!
        sinRed = true
        val repo = reiniciar()
        repo.fetchProducts()
        assertEquals(listOf("pa"), repo.products.value.map { it.id })
        assertNull(repo.automaticos.value)

        disco[guardadas.cacheKey] = guardadas
        repo.fetchProducts()
        assertEquals(listOf("r1", "r2"), repo.reglas())
    }

    /** Si el SERVIDOR regresa a una versión anterior, registra esas ventas a precio completo: la caja ya no debe rebajar, ni reiniciada sin red. */
    @Test
    fun `P1 un SERVIDOR anterior que no manda el campo las borra, tambien del disco`() = runBlocking {
        listOf(hora, null).forEach { catalogAt ->
            sinRed = false
            val repo = conDosReglas()
            assertEquals(listOf("r1", "r2"), repo.reglas())

            contesta(automaticos = null, catalogAt = catalogAt)
            repo.fetchProducts()
            assertEquals("catalogAt=$catalogAt", emptyList<String>(), repo.reglas())
            assertEquals(listOf("pa"), repo.products.value.map { it.id })

            sinRed = true
            val reiniciada = reiniciar()
            reiniciada.fetchProducts()
            assertEquals("catalogAt=$catalogAt", emptyList<String>(), reiniciada.reglas())
        }
    }

    /** hz:2eb4740a:D2: con esa hora se decide si un descuento puesto a mano está en su horario. */
    @Test
    fun `un negocio sin ningun descuento automatico tambien guarda la hora del SERVIDOR`() = runBlocking {
        contesta("[]")
        val repo = reiniciar()
        repo.fetchProducts()
        assertEquals(hora, repo.automaticos.value?.catalogAt)

        sinRed = true
        val reiniciada = reiniciar()
        reiniciada.fetchProducts()
        assertEquals(repo.automaticos.value, reiniciada.automaticos.value)
    }

    @Test
    fun `una lista vacia las borra, tambien del disco`() = runBlocking {
        val repo = conDosReglas()
        assertEquals(listOf("r1", "r2"), repo.reglas())

        contesta("[]")
        repo.fetchProducts()
        assertEquals(emptyList<String>(), repo.reglas())

        sinRed = true
        val reiniciada = reiniciar()
        reiniciada.fetchProducts()
        assertEquals(emptyList<String>(), reiniciada.reglas())
    }

    @Test
    fun `un 500 o quedarse sin internet no las toca`() = runBlocking {
        val repo = conDosReglas()
        val antes = repo.automaticos.value to enDisco

        servidor.enqueue(MockResponse().setResponseCode(500))
        repo.fetchProducts()
        assertEquals(listOf("r1", "r2"), repo.reglas())
        assertEquals(antes, repo.automaticos.value to enDisco)

        sinRed = true
        repo.fetchProducts()
        assertEquals(antes, repo.automaticos.value to enDisco)
    }

    @Test
    fun `si cambia la sucursal o la persona mientras bajan, no se publican ni se guardan`() = runBlocking {
        enCamino = { sucursal = "venue-b" }
        assertNull(conDosReglas().automaticos.value)
        assertEquals(emptyMap<String, CachedPayloadEntity>(), disco)

        sucursal = "venue-a"
        enCamino = { sesion++ }
        assertNull(conDosReglas().automaticos.value)
        assertEquals(emptyMap<String, CachedPayloadEntity>(), disco)

        // Control: sin cambios, las mismas respuestas sí se publican.
        enCamino = {}
        assertEquals(listOf("r1", "r2"), conDosReglas().reglas())
    }

    @Test
    fun `al cambiar de sucursal se vacian y al volver son las suyas`() = runBlocking {
        val repo = conDosReglas()

        sucursal = "venue-b"
        repo.clearCache()
        assertNull(repo.automaticos.value)
        repo.hidratarDelDisco("venue-b")
        assertNull(repo.automaticos.value)

        sucursal = "venue-a"
        repo.clearCache()
        repo.hidratarDelDisco("venue-a")
        assertEquals(listOf("r1", "r2"), repo.reglas())
    }

    /** Cerrar sesión y entrar por correo en otra sucursal no pasa por `clearCache()`: las reglas de la anterior tampoco se quedan. */
    @Test
    fun `entrar en otra sucursal sin limpiar tampoco deja las de la anterior`() = runBlocking {
        val repo = conDosReglas()
        assertEquals(listOf("r1", "r2"), repo.reglas())

        sucursal = "venue-b"
        sesion++
        sinRed = true
        repo.fetchProducts()
        assertNull(repo.automaticos.value)

        sinRed = false
        contesta(automaticos = null)
        repo.fetchProducts()
        assertEquals(emptyList<String>(), repo.reglas())
    }

    @Test
    fun `una venta sin internet que reescribe los productos no las pierde`() = runBlocking {
        val repo = conDosReglas()

        sinRed = true
        repo.applyLocalSale(listOf("pa" to 2))
        assertEquals(listOf("r1", "r2"), repo.reglas())

        val reiniciada = reiniciar()
        reiniciada.fetchProducts()
        assertEquals(3, reiniciada.products.value.single().availableQuantity)
        assertEquals(listOf("r1", "r2"), reiniciada.reglas())
    }

    @Test
    fun `una regla ilegible se salta y las demas y el catalogo entran`() = runBlocking {
        val otroTipo = """{"id":"r3","name":"x","value":"mucho","scope":"ITEM","firma":"f3"}"""
        val sinFirma = """{"id":"r4","name":"x","value":10,"scope":"ITEM"}"""
        contesta("""[$otroTipo,$panes,null,7,$sinFirma,$cafes]""")
        val repo = reiniciar()
        repo.fetchProducts()

        assertEquals(listOf("r1", "r2"), repo.reglas())
        assertEquals(listOf("pa"), repo.products.value.map { it.id })
        assertNull(repo.error.value)

        // Algo que ni siquiera es una lista cuenta como que no vino: precio completo, y el catálogo entra.
        contesta("""{"r1":true}""")
        repo.fetchProducts()
        assertEquals(emptyList<String>(), repo.reglas())
        assertNull(repo.error.value)
    }

    @Test
    fun `COMPAT un monto se lee y se pone, toda la cuenta se lee y no se pone, y la de siempre entra`() = runBlocking {
        val monto = """{"id":"m","name":"${'$'}10 menos","montoCents":1000,"priority":9,"scope":"ITEM","productIds":[],"categoryIds":[],"validFrom":null,"validUntil":null,"daysOfWeek":[],"timeFrom":null,"timeUntil":null,"firma":"m"}"""
        val cuenta = """{"id":"c","name":"10 % en todo","value":10,"priority":8,"scope":"ORDER","productIds":[],"categoryIds":[],"validFrom":null,"validUntil":null,"daysOfWeek":[],"timeFrom":null,"timeUntil":null,"firma":"c"}"""
        val siempre = """{"id":"s","name":"20 % en pan","value":20,"priority":0,"scope":"ITEM","productIds":["pa"],"categoryIds":[],"validFrom":null,"validUntil":null,"daysOfWeek":[],"timeFrom":null,"timeUntil":null,"firma":"s"}"""
        contesta("[$monto,$cuenta,$siempre]")
        val repo = reiniciar()
        repo.fetchProducts()

        assertEquals(listOf("m", "c", "s"), repo.reglas())
        assertEquals(listOf("pa"), repo.products.value.map { it.id })
        assertNull(repo.error.value)
        val reglas = repo.automaticos.value!!.reglas
        assertEquals(null to 1_000, reglas.first().let { it.value to it.montoCents })
        val zona = java.time.ZoneId.of("America/Mexico_City")
        fun toca(producto: String, entre: List<ReglaAutomatica>) =
            com.avoqado.pos.pos.domain.AutomaticosDeCaja.elegir(entre, producto, "cat", 5_000, Instant.parse(hora), zona, null)?.id
        assertEquals("m", toca("pa", reglas))
        assertEquals("m", toca("otro", reglas))
        val sinElMonto = reglas.filter { it.id != "m" }
        assertEquals("s", toca("pa", sinElMonto))
        assertNull("toda la cuenta todavía no se pone", toca("otro", sinElMonto))

        sinRed = true
        val reiniciada = reiniciar()
        reiniciada.fetchProducts()
        assertEquals(reglas, reiniciada.automaticos.value?.reglas)
    }

    /** hz:2eb4740a:D14: nunca se adivina una rebaja. */
    @Test
    fun `un monto que no se entiende, o algo que esta version no conoce, se salta y las demas entran`() = runBlocking {
        fun regla(id: String, campos: String) = """{"id":"$id","name":"Cremas","scope":"ITEM","firma":"$id",$campos}"""
        val malas = listOf(
            """"montoCents":0""", """"montoCents":-1""", """"montoCents":10.5""", """"montoCents":"diez"""",
            """"value":20,"montoCents":1000""", """"priority":1""", """"value":null,"montoCents":null""",
            """"value":20,"requiere":["MINIMO"]""", """"montoCents":1000,"requiere":["MINIMO"]""", """"value":20,"requiere":"MINIMO"""",
        ).map { regla(id = it.replace('"', '\''), campos = it) }
        contesta("[$panes,${malas.joinToString(",")},$cafes]")
        val repo = reiniciar()
        repo.fetchProducts()

        assertEquals(listOf("r1", "r2"), repo.reglas())
        assertEquals(listOf("pa"), repo.products.value.map { it.id })
        assertNull(repo.error.value)

        // Control: sin nada más que pedir, vacío o null, son la misma regla y sí entran.
        val iguales = listOf("", ""","requiere":[]""", ""","requiere":null""", ""","value":null""").map { regla("bien", """"montoCents":1$it""") }
        contesta(iguales.toString())
        repo.fetchProducts()
        assertEquals(List(4) { ReglaAutomatica(id = "bien", name = "Cremas", value = null, montoCents = 1, scope = "ITEM", firma = "bien") }, repo.automaticos.value?.reglas)
    }

    /** Actualizar la app sin internet: sigue rebajando con lo que dejó en el disco la versión anterior. */
    @Test
    fun `lo guardado por la version anterior se lee, y un porcentaje se guarda igual que entonces`() = runBlocking {
        val deLaAnterior = """"reglas":[{"id":"r1","name":"Hora feliz","value":20.0,"priority":3,"scope":"ITEM","productIds":["pa"],""" +
            """"validFrom":"2026-12-01T06:00:00.000Z","daysOfWeek":[1,2],"timeFrom":"17:00","timeUntil":"19:00","firma":"f1"},""" +
            """{"id":"r2","name":"Martes de café","value":12.5,"scope":"CATEGORY","categoryIds":["cat-a"],"firma":"f2"}]"""
        val reglas = conDosReglas().automaticos.value!!.reglas
        assertTrue(enDisco, deLaAnterior in enDisco!!)

        val guardado = """{"venueId":"venue-a",$deLaAnterior,"catalogAt":"$hora","arranque":"a","transcurridoAlBajar":0,"relojDelAparatoAlBajar":0}"""
        disco[llaveDeA] = disco.getValue(llaveDeA).copy(json = guardado)
        sinRed = true
        val actualizada = reiniciar()
        actualizada.fetchProducts()
        assertEquals("a", actualizada.automaticos.value?.arranque)
        assertEquals(reglas, actualizada.automaticos.value?.reglas)
    }

    @Test
    fun `si cambia la sucursal mientras se leen del disco no se publican`() = runBlocking {
        conDosReglas()
        val repo = reiniciar()
        alLeer = { llave -> if (llave == llaveDeA) sucursal = "venue-b" }
        repo.hidratarDelDisco("venue-a")
        assertNull(repo.automaticos.value)

        // Control: sin el cambio, la misma lectura sí las publica.
        alLeer = {}
        sucursal = "venue-a"
        repo.hidratarDelDisco("venue-a")
        assertEquals(listOf("r1", "r2"), repo.reglas())
    }

    @Test
    fun `lo que baja mientras se lee el disco no lo pisa lo guardado`() = runBlocking {
        conDosReglas()
        val repo = reiniciar()
        contesta("[$cafes]", catalogAt = "2026-12-28T18:05:00.000Z")
        alLeer = { llave ->
            if (llave == llaveDeA) {
                alLeer = {}
                runBlocking { repo.fetchProducts() }
            }
        }
        repo.hidratarDelDisco("venue-a")

        assertEquals("2026-12-28T18:05:00.000Z", repo.automaticos.value?.catalogAt)
        assertEquals(listOf("r2"), repo.reglas())
    }

    @Test
    fun `del disco salen las reglas antes que los productos`() = runBlocking {
        conDosReglas()
        val repo = reiniciar()
        val pasos = mutableListOf<String>()
        alLeer = { llave -> pasos += "${llave.substringBefore(':')}: ${repo.products.value.size} productos, ${repo.reglas().size} reglas" }
        repo.hidratarDelDisco("venue-a")

        assertEquals(
            listOf("${PayloadCache.TYPE_AUTOMATICOS}: 0 productos, 0 reglas", "${PayloadCache.TYPE_PRODUCTS}: 0 productos, 2 reglas"),
            pasos,
        )
        assertEquals(1, repo.products.value.size)
    }

    @Test
    fun `lo guardado que dice ser de otra sucursal no se usa`() = runBlocking {
        conDosReglas()
        disco[llaveDeA] = disco.getValue(llaveDeA).let { it.copy(json = it.json.replace("venue-a", "venue-b")) }
        val repo = reiniciar()
        repo.hidratarDelDisco("venue-a")
        assertEquals(1, repo.products.value.size)
        assertNull(repo.automaticos.value)
    }

    /** Relojes inyectados: la respuesta llega [tarda] ms después de salir y, en el camino, la hora del aparato se mueve [salto] ms. */
    private fun ProductsRepository.conRelojes(tarda: Long, salto: Long = 0) {
        var monotono = 900_000L
        instante = { InstanteMonotonico("arranque-1", monotono) }
        horaDePared = { respuesta!!.sentRequestAtMillis + tarda + salto }
        enCamino = { monotono += tarda }
    }

    /**
     * El SERVIDOR toma `catalogAt` al recibir la petición. Si la respuesta tarda 5 s, la pareja es con el instante en que SALIÓ: con el de
     * llegada, la caja iría 5 s atrasada. Lo que tardó se prueba con el `sentRequestAtMillis` que pone OkHttp y los relojes inyectados.
     */
    @Test
    fun `una respuesta que tarda 5 segundos no atrasa la hora`() = runBlocking {
        val repo = reiniciar()
        repo.conRelojes(tarda = 5_000)

        contesta("[$panes]")
        repo.fetchProducts()

        val g = repo.automaticos.value!!
        assertEquals("arranque-1", g.arranque)
        assertEquals(900_000, g.transcurridoAlBajar)
        assertEquals(respuesta!!.sentRequestAtMillis, g.relojDelAparatoAlBajar)
        // Al llegar, en el SERVIDOR ya pasaron esos 5 s.
        assertEquals(Instant.parse("2026-12-28T18:00:05Z"), horaDelServidor(g, "arranque-1", 905_000, repo.horaDePared()))
    }

    /** Alguien corrige la hora del aparato con la petición en camino: el error máximo es lo que tardó la respuesta, no las 3 horas. */
    @Test
    fun `mover el reloj del aparato con la peticion en camino no mueve la hora del SERVIDOR`() = runBlocking {
        val tresHoras = Duration.ofHours(3).toMillis()
        val diezMinutos = Duration.ofMinutes(10).toMillis()
        listOf(tresHoras, -tresHoras).forEach { salto ->
            val repo = reiniciar()
            repo.conRelojes(tarda = 5_000, salto = salto)
            contesta("[$panes]")
            repo.fetchProducts()

            val g = repo.automaticos.value!!
            val enElServidor = Instant.parse("2026-12-28T18:10:05Z")
            // En el mismo arranque, y tras reiniciar (WINDOWS siempre va por aquí), cuando cuenta el reloj del aparato ya movido.
            listOf("arranque-1", "arranque-2").forEach { arranque ->
                val calculada = horaDelServidor(g, arranque, 905_000 + diezMinutos, repo.horaDePared() + diezMinutos)
                assertTrue("$arranque, salto $salto: $calculada", calculada in enElServidor.minusSeconds(5)..enElServidor)
            }
        }
    }

    @Test
    fun `un reloj monotono que retrocede en el camino no tumba el catalogo`() = runBlocking {
        val repo = reiniciar()
        repo.conRelojes(tarda = -800_000)
        contesta("[$panes]")
        repo.fetchProducts()

        assertNull(repo.error.value)
        assertEquals(listOf("pa"), repo.products.value.map { it.id })
        assertEquals(100_000L, repo.automaticos.value?.transcurridoAlBajar)
    }
}
