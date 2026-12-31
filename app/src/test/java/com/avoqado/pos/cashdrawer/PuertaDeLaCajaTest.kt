package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.CajaDelAparato
import com.avoqado.pos.cashdrawer.data.CajaDelAparatoStore
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.PendingCashSales
import com.avoqado.pos.cashdrawer.data.PuertaDelCobro
import com.avoqado.pos.cashdrawer.data.SesionAbierta
import com.avoqado.pos.cashdrawer.domain.DecisionDeCaja
import com.avoqado.pos.cashdrawer.domain.EfectivoAntesDeAbrir
import com.avoqado.pos.cashdrawer.domain.PuertaDeLaCaja
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.local.database.SyncIntentPayload
import com.avoqado.pos.core.domain.RoleManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import com.avoqado.pos.cashdrawer.data.AliasDeCaja
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Task 16 (hz:de3ca3e4:D1): la puerta del cobro. Decide con lo que el aparato tiene (sondeo, caja guardada, Room) y nunca espera a
 * la red; la gaveta de un cobro es la de la caja con que EMPEZÓ.
 */
class PuertaDeLaCajaTest {

    private val principal = CajaDelAparato(id = null, nombre = "Caja principal")
    private val barra = CajaDelAparato(id = "caja-barra", nombre = "Barra")
    private val ninguna = CajaDelAparato(nombre = "Ninguna", ninguna = true)

    // MARK: - decidir (pura)

    @Test
    fun `decidir - Ninguna, abierta y sin dato pasan, cerrada pide abrir o avisa segun el permiso`() {
        assertEquals(DecisionDeCaja.Pasa, PuertaDeLaCaja.decidir(ninguna, abierta = false, puedeAbrir = false))
        assertEquals(DecisionDeCaja.Pasa, PuertaDeLaCaja.decidir(barra, abierta = true, puedeAbrir = false))
        assertEquals("sin dato de caja (SERVIDOR viejo, sin caché): como hoy", DecisionDeCaja.Pasa,
            PuertaDeLaCaja.decidir(null, abierta = false, puedeAbrir = false))
        assertEquals(DecisionDeCaja.PedirAbrir("Barra", null), PuertaDeLaCaja.decidir(barra, abierta = false, puedeAbrir = true))
        val aviso = PuertaDeLaCaja.decidir(barra, abierta = false, puedeAbrir = false)
        assertEquals(DecisionDeCaja.AvisarCerrada("Barra"), aviso)
        assertEquals("La caja «Barra» está cerrada. Pide a un gerente o a la cajera que la abra.", (aviso as DecisionDeCaja.AvisarCerrada).texto)
        assertEquals("Abrir caja «Caja principal»", PuertaDeLaCaja.tituloAbrir("Caja principal"))
    }

    // MARK: - sesionVigente (pura)

    @Test
    fun `sesionVigente - manda la foto de ESA caja, lo propio sin confirmar gana y sin foto manda Room`() {
        val cerrada = principal
        val abiertaS9 = principal.copy(abierta = SesionAbierta("s9"))
        assertNull("el sondeo dice cerrada: la de Room (abierta antes) pierde",
            PuertaDeLaCaja.sesionVigente(null, cerrada, sesionEnRoom = "s1", propiaGana = false))
        assertEquals("apertura local más nueva que la respuesta", "local-1",
            PuertaDeLaCaja.sesionVigente(null, cerrada, sesionEnRoom = "local-1", propiaGana = true))
        assertEquals("sondeo sin contestar: Room", "s1", PuertaDeLaCaja.sesionVigente(null, null, "s1", false))
        assertEquals("el sondeo habla de otra caja: Room", "s1", PuertaDeLaCaja.sesionVigente(null, barra.copy(abierta = SesionAbierta("s2")), "s1", false))
        assertEquals("abierta en otro aparato: la del sondeo", "s9", PuertaDeLaCaja.sesionVigente(null, abiertaS9, null, false))
        assertEquals("la de Room si es la misma (su alias)", "local-1",
            PuertaDeLaCaja.sesionVigente(null, abiertaS9, "local-1", false) { it == "s9" })
        assertNull("un cierre propio todavía en la cola le gana a su «abierta»",
            PuertaDeLaCaja.sesionVigente(null, abiertaS9, null, false, cierrePropioGana = true))
    }

    // MARK: - La línea «antes de abrir»

    @Test
    fun `la linea antes de abrir y el campo del fondo con los textos exactos`() {
        val zona = ZoneId.of("America/Mexico_City")
        val a911 = ZonedDateTime.of(2026, 12, 5, 9, 11, 0, 0, zona).toInstant().toEpochMilli()
        val delServidor = EfectivoAntesDeAbrir(32_600, a911, a911 + 29 * 60_000)
        assertEquals(
            "Hoy ya se cobraron \$326.00 en efectivo en esta caja antes de abrir (de 9:11 a 9:40). Se suman solos: cuenta el fondo sin esos \$326.00.",
            PuertaDeLaCaja.lineaAntesDeAbrir(delServidor, zona),
        )
        assertEquals("Fondo (sin los \$326.00)", PuertaDeLaCaja.etiquetaDelFondo(delServidor))
        assertNull("sin dato, sin línea", PuertaDeLaCaja.lineaAntesDeAbrir(null, zona))
        assertNull(PuertaDeLaCaja.etiquetaDelFondo(null))
    }

    /** hz:nube0000:nadb8e1e: la cuenta que deja ver a quien metió todo el cajón en el fondo que se pasó. */
    @Test
    fun `con cuanto empieza la caja - fondo mas lo de antes, sólo si hay algo de antes`() {
        val antes = EfectivoAntesDeAbrir(46_101, 0, 0)
        assertEquals("Con esos \$461.01, la caja empieza con \$1,461.01.", PuertaDeLaCaja.conCuantoEmpieza(100_000, antes))
        assertEquals("sin fondo", "Con esos \$461.01, la caja empieza con \$461.01.", PuertaDeLaCaja.conCuantoEmpieza(0, antes))
        assertNull("sin dato", PuertaDeLaCaja.conCuantoEmpieza(100_000, null))
        assertNull("nada que sumar", PuertaDeLaCaja.conCuantoEmpieza(100_000, EfectivoAntesDeAbrir(0, 0, 0)))
        assertEquals("un importe enorme no da la vuelta", "Con esos \$461.01, la caja empieza con \$21,475,297.48.", PuertaDeLaCaja.conCuantoEmpieza(Int.MAX_VALUE, antes))
    }

    /** hz:nube0000:nadb8e1e: la hora es la del negocio, no la del aparato (las Sunmi llegan de fábrica en hora de China). */
    @Test
    fun `la hora de la linea sale en la zona del negocio`() {
        val deAntes = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
            val a911 = ZonedDateTime.of(2026, 12, 5, 9, 11, 0, 0, com.avoqado.pos.core.util.VenueTimeZone.zoneId()).toInstant().toEpochMilli()
            assertTrue(PuertaDeLaCaja.lineaAntesDeAbrir(EfectivoAntesDeAbrir(32_600, a911, a911 + 29 * 60_000))!!.contains("(de 9:11 a 9:40)"))
        } finally {
            java.util.TimeZone.setDefault(deAntes)
        }
    }

    // MARK: - Con el repositorio de verdad

    private fun almacen() = CajaDelAparatoStore(leer = { null }, escribir = { _, _ -> })

    /** vc-r5 #5: un almacén sobre un «disco» que sobrevive: otro almacén sobre el mismo mapa es el POS que reinició. */
    private fun almacenEn(disco: MutableMap<String, String>) = CajaDelAparatoStore(leer = { disco[it] }, escribir = { k, v -> disco[k] = v })

    private fun repo(
        dao: FakeCashDrawerDao,
        store: CajaDelAparatoStore,
        client: OkHttpClient = cashDrawerClient(),
        almacen: AlmacenDelCierre = AlmacenDelCierre(),
        pendientes: PendingCashSales = sinCobrosEnCola(),
    ) = CashDrawerRepository(dao = dao, secureStorage = almacen.st, client = client, pendingCashSales = pendientes,
        conectividad = conectividadDePrueba(), cajaDelAparatoStore = store)

    private fun roles(puede: Boolean) = mockk<RoleManager> { every { canManageCashDrawer } returns puede }

    /** Salida A: la foto de la principal con su n.º. */
    private fun foto(abierta: String?, version: Long) = principal.copy(abierta = abierta?.let { SesionAbierta(it) }, version = version.toString())

    /** Salida A: el cuerpo de un acuse con su foto (`fotoDeLaCaja`) y el n.º de la operación (`versionDeLaOperacion`). */
    private fun conFoto(cuerpo: String, abierta: String?, version: Long, n: Long? = version): String {
        val raiz = Json.parseToJsonElement(cuerpo).jsonObject
        val laFoto = buildJsonObject {
            put("id", JsonNull)
            put("nombre", "Caja principal")
            put("ninguna", false)
            if (abierta == null) put("abierta", JsonNull) else putJsonObject("abierta") { put("sesionId", abierta) }
            put("version", version.toString())
        }
        val numero = n?.let { mapOf("versionDeLaOperacion" to JsonPrimitive(it.toString())) } ?: emptyMap()
        return JsonObject(raiz + ("fotoDeLaCaja" to laFoto) + numero).toString()
    }

    /** Salida A: un acuse SIN foto pero con su n.º (SERVIDOR cuya foto falló). */
    private fun sinFotoConNumero(cuerpo: String, n: Long): String =
        JsonObject(Json.parseToJsonElement(cuerpo).jsonObject + ("versionDeLaOperacion" to JsonPrimitive(n.toString()))).toString()

    /**
     * vc-r2 #8: la CAJERA A tiene en Room la s1 abierta; el GERENTE B la cierra en otro aparato y el sondeo de A trae `abierta: null`.
     * La CAJERA toca «Cobrar»: la puerta pide abrir (el MESERO recibe el aviso) y la gaveta del cobro NO es s1. Room no cambia.
     */
    @Test
    fun `manda el sondeo - la caja que cerro otro aparato ya no deja cobrar contra s1`() = runTest {
        val dao = FakeCashDrawerDao().apply { sessions["s1"] = sesionLocal("s1", openedAt = haceMinutos(60)) }
        val store = almacen()
        val repo = repo(dao, store)

        assertEquals("sin sondeo todavía: Room, como hoy", "s1", repo.sesionVigenteDeLaCaja(null))
        assertEquals(DecisionDeCaja.Pasa, PuertaDelCobro(repo, roles(true)).revisar().decision)

        store.aplicarFoto(VENUE_ID, principal)
        assertNull(repo.sesionVigenteDeLaCaja(null))
        assertNull(repo.sesionVigenteDelCobro("PRINCIPAL"))
        assertEquals(DecisionDeCaja.PedirAbrir("Caja principal"), PuertaDelCobro(repo, roles(true)).revisar().decision)
        assertEquals(DecisionDeCaja.AvisarCerrada("Caja principal"), PuertaDelCobro(repo, roles(false)).revisar().decision)
        assertEquals("Room sigue igual hasta entrar a «Caja»", "OPEN", dao.sessions.getValue("s1").status)
    }

    /**
     * vc-r3 #6: el sondeo contestó «cerrada» → se cae la red → la CAJERA abre desde la hoja → el cobro captura esa apertura local y el
     * siguiente «Cobrar» pasa sin pedir abrir, aunque llegue otra respuesta vieja mientras la apertura sigue en la cola.
     */
    @Test
    fun `la apertura sin red gana al ultimo sondeo mientras no sube`() = runTest {
        val dao = FakeCashDrawerDao()
        val store = almacen()
        val repo = repo(dao, store)
        store.aplicarFoto(VENUE_ID, principal)
        val puerta = PuertaDelCobro(repo, roles(true))
        assertEquals(DecisionDeCaja.PedirAbrir("Caja principal"), puerta.revisar().decision)

        val local = repo.openSession(50_000) // sin red: se guarda y se encola

        assertEquals(local.id, repo.sesionVigenteDelCobro("PRINCIPAL"))
        assertEquals(DecisionDeCaja.Pasa, puerta.revisar().decision)
        store.aplicarFoto(VENUE_ID, principal) // una respuesta «cerrada» mientras la apertura sigue en la cola
        assertEquals("todavía en la cola: sigue ganando", local.id, repo.sesionVigenteDeLaCaja(null))
    }

    /**
     * A1: el sondeo n.º 5 dice «cerrada» → la **CAJERA** abre con $500 y el acuse trae la foto n.º 6 «abierta srv-1» → una respuesta
     * del sondeo n.º 5 que llega tarde («cerrada») se ignora: «Cobrar» pasa → la n.º 7 («cerrada», otro aparato la cerró) sí manda.
     */
    @Test
    fun `A1 el acuse con foto gana a un sondeo con numero menor y pierde con uno mayor`() = runTest {
        val dao = FakeCashDrawerDao()
        val store = almacen()
        store.aplicarFoto(VENUE_ID, foto(null, 5))
        val repo = repo(dao, store, client = cashDrawerClient("/cash-drawer/open" to conFoto(sesionJson("srv-1", aperturaDelServer), "srv-1", 6)))

        repo.openSession(FONDO_CENTS)

        assertEquals("srv-1", repo.sesionVigenteDeLaCaja(null))
        store.aplicarFoto(VENUE_ID, foto(null, 5)) // tarde: pedida antes de abrir
        assertEquals("la foto vieja se ignora", "srv-1", repo.sesionVigenteDeLaCaja(null))
        assertEquals(DecisionDeCaja.Pasa, PuertaDelCobro(repo, roles(true)).revisar().decision)
        store.aplicarFoto(VENUE_ID, foto(null, 7)) // otro aparato la cerró
        assertNull("una foto con n.º mayor manda", repo.sesionVigenteDeLaCaja(null))
    }

    /**
     * A1 (v4, r3 #2): el acuse llega SIN foto pero con su n.º 6 → queda «confirmada n.º 6» y gana a un sondeo n.º 5 «cerrada» que llega
     * tarde → la n.º 6 «cerrada» (pedida después) ya manda.
     */
    @Test
    fun `A1 el acuse sin foto gana hasta un sondeo con numero mayor o igual`() = runTest {
        val dao = FakeCashDrawerDao()
        val store = almacen()
        store.aplicarFoto(VENUE_ID, foto(null, 4))
        val repo = repo(dao, store, client = cashDrawerClient("/cash-drawer/open" to sinFotoConNumero(sesionJson("srv-1", aperturaDelServer), 6)))

        repo.openSession(FONDO_CENTS)

        assertEquals("sale de la cola", 0, repo.operacionesVivasDelCajon())
        store.aplicarFoto(VENUE_ID, foto(null, 5))
        assertEquals("confirmada n.º 6 gana a la n.º 5", "srv-1", repo.sesionVigenteDeLaCaja(null))
        store.aplicarFoto(VENUE_ID, foto(null, 6))
        assertNull("la n.º 6 ya manda", repo.sesionVigenteDeLaCaja(null))
    }

    /**
     * A1 (v6, r5 #2): la **CAJERA** abre y, mientras viaja, el **DUEÑO** le cambia la caja al aparato: el acuse trae la foto de OTRA caja.
     * La foto no aplica, pero la apertura sale de la cola igual: el acuse la confirma por su llave.
     */
    @Test
    fun `A1 un acuse con la foto de otra caja no frena la apertura`() = runTest {
        val dao = FakeCashDrawerDao()
        val store = almacen()
        store.aplicarFoto(VENUE_ID, foto(null, 5))
        val otraCaja = JsonObject(Json.parseToJsonElement(conFoto(sesionJson("srv-1", aperturaDelServer), "srv-9", 6)).jsonObject.let { r ->
            r + ("fotoDeLaCaja" to JsonObject(r.getValue("fotoDeLaCaja").jsonObject + ("id" to JsonPrimitive("caja-barra"))))
        }).toString()
        val repo = repo(dao, store, client = cashDrawerClient("/cash-drawer/open" to otraCaja))

        repo.openSession(FONDO_CENTS)

        assertEquals("la apertura sale de la cola", 0, repo.operacionesVivasDelCajon())
        assertNull("la foto de otra caja no se aplicó", store.fotoContestada(VENUE_ID)?.abierta)
    }

    /**
     * A1 (v6, r5, extremadamente raro): un SERVIDOR nuevo contesta la apertura SIN foto ni número (`versionDeLaOperacion: null`) ⇒ se
     * pide `/current`. Un SERVIDOR viejo (sin la llave) no: como hoy.
     */
    @Test
    fun `A1 un acuse sin foto ni numero pide la caja al servidor`() = runTest {
        val sinNumero = JsonObject(Json.parseToJsonElement(sesionJson("srv-1", aperturaDelServer)).jsonObject + ("versionDeLaOperacion" to JsonNull)).toString()
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(FakeCashDrawerDao(), almacen(), client = cashDrawerClient("/cash-drawer/open" to sinNumero, capturadas = llamadas))

        repo.openSession(FONDO_CENTS)

        assertEquals("la apertura sale de la cola", 0, repo.operacionesVivasDelCajon())
        assertTrue("pidió /current: ${llamadas.map { it.path }}", llamadas.any { it.path.endsWith("/cash-drawer/current") })

        val viejas = mutableListOf<LlamadaCapturada>()
        repo(FakeCashDrawerDao(), almacen(), client = cashDrawerClient("/cash-drawer/open" to sesionJson("srv-2", aperturaDelServer), capturadas = viejas))
            .openSession(FONDO_CENTS)
        assertFalse("SERVIDOR viejo: como hoy", viejas.any { it.path.endsWith("/cash-drawer/current") })
    }

    /**
     * A1: el sondeo ya trajo la foto n.º 9 («abierta s1») → una respuesta de `/current` con la foto n.º 5 («cerrada») llega tarde →
     * no se toca la caja del aparato: s1 sigue abierta en Room. Con la n.º 10 sí manda.
     */
    @Test
    fun `A1 una foto vieja de current no toca la caja del aparato`() = runTest {
        val dao = FakeCashDrawerDao().apply { sessions["s1"] = sesionLocal("s1", openedAt = haceMinutos(60)) }
        val store = almacen()
        store.aplicarFoto(VENUE_ID, foto("s1", 9))
        var n = 5L
        val cliente = clienteDelCierre(mutableListOf()) {
            mapOf("/cash-drawer/current" to (200 to conFoto("""{"success":true,"data":null}""", null, n, n = null)))
        }
        val repo = repo(dao, store, client = cliente)

        assertEquals("vieja: no se supo", "NoSeSupo", repo.syncCurrentSession(null)::class.simpleName)
        assertEquals("OPEN", dao.getSession("s1")?.status)
        assertEquals("s1", store.fotoContestada(VENUE_ID)?.abierta?.sesionId)

        n = 10L
        assertEquals("NoHayNinguna", repo.syncCurrentSession(null)::class.simpleName)
        assertNull(store.fotoContestada(VENUE_ID)?.abierta)
    }

    /**
     * A2: la **CAJERA** abre sin red y cobra $80 en efectivo: el cobro viaja con la llave de su apertura (el SERVIDOR la resuelve a su
     * gaveta) → la apertura sube: viaja con el id del SERVIDOR → una gaveta que el aparato no conoce viaja tal cual.
     */
    @Test
    fun `A2 el cobro viaja con la llave de la apertura y despues con el id del servidor`() = runTest {
        val dao = FakeCashDrawerDao()
        var hayRed = false
        val cliente = clienteDelCierre(mutableListOf()) {
            if (hayRed) mapOf("/cash-drawer/open" to (200 to sinFotoConNumero(sesionJson("srv-1", aperturaDelServer), 3))) else emptyMap()
        }
        val repo = repo(dao, almacen(), client = cliente)

        val local = repo.abrirSinEsperarAlServidor(FONDO_CENTS)
        val llave = dao.events.values.single { it.sessionId == local.id && it.type == "OPEN" }.id
        assertEquals("antes de subir: la llave de su apertura", llave, repo.cajaDelCobroParaElServidor(local.id))

        hayRed = true
        repo.reproducirPendientes()
        assertEquals("ya subida: el id del SERVIDOR", "srv-1", repo.cajaDelCobroParaElServidor(local.id))
        assertEquals("una gaveta que no es de aquí viaja tal cual", "otra", repo.cajaDelCobroParaElServidor("otra"))
        assertNull(repo.cajaDelCobroParaElServidor(null))
    }

    /**
     * Codex a-codigo r1 #4: la CAJERA abrió A sin red con la app anterior (su alias no guarda la llave del `OPEN`), actualizó, y al volver
     * la red el SERVIDOR liga A a la gaveta X que abrió el GERENTE. El `OPEN` sale de la cola y sus cobros siguen viajando con la llave
     * (el SERVIDOR la resuelve a X), no con el id local que el SERVIDOR no conoce.
     */
    @Test
    fun `A2 una apertura de la app anterior ligada a otra gaveta conserva la llave de sus cobros`() = runTest {
        val dao = FakeCashDrawerDao()
        val cierre = AlmacenDelCierre()
        var hayRed = false
        val cliente = clienteDelCierre(mutableListOf()) {
            if (hayRed) mapOf("/cash-drawer/open" to (200 to sinFotoConNumero(sesionJson("srv-x", aperturaDelServer, cajaCreada = false), 3)))
            else emptyMap()
        }
        val repo = repo(dao, almacen(), client = cliente, almacen = cierre)

        val local = repo.abrirSinEsperarAlServidor(FONDO_CENTS)
        val llave = dao.events.values.single { it.sessionId == local.id && it.type == "OPEN" }.id
        cierre.alias = null // la app anterior no guardaba la llave de su apertura

        hayRed = true
        repo.reproducirPendientes()
        assertTrue("el OPEN salio de la cola", cierre.laCola().none { it.kind == "OPEN" })
        assertEquals("sus cobros viajan con la llave de su apertura", llave, repo.cajaDelCobroParaElServidor(local.id))
        // r2 #2: la gaveta a la que la ligó queda anotada (sólo para que su cierre espere estos cobros), sin volverla su id del SERVIDOR.
        val alias = Json { ignoreUnknownKeys = true }
            .decodeFromString(ListSerializer(AliasDeCaja.serializer()), requireNotNull(cierre.alias)).single { it.local == local.id }
        assertEquals("srv-x", alias.ligada)
        assertNull("no viaja como si fuera suya", alias.servidor)
    }

    /**
     * Codex a-codigo r1 (pruebas): el eslabón que la prueba de la hoja no cubría. La CAJERA toca «Cobrar $80» con la foto «cerrada» → la
     * puerta pide «Abrir caja» → la hoja consulta `/current`, que trae que el GERENTE ya abrió srv-1 en otro aparato → la puerta ya dice
     * que pasa (y la hoja, al volver a preguntarle, se cierra sola: `HojaDeAbrirCajaRevisandoTest`).
     */
    @Test
    fun `la foto que trae current cambia la decision de la puerta a pasa`() = runTest {
        val store = almacen()
        store.aplicarFoto(VENUE_ID, foto(abierta = null, version = 1))
        val repo = repo(FakeCashDrawerDao(), store, client = cashDrawerClient(
            "/cash-drawer/current" to conFoto(sesionJson("srv-1", aperturaDelServer), abierta = "srv-1", version = 2, n = null),
        ))
        val puerta = PuertaDelCobro(repo, roles(true))
        assertEquals(DecisionDeCaja.PedirAbrir("Caja principal"), puerta.revisar().decision)

        puerta.efectivoAntesDeAbrir()

        assertEquals(DecisionDeCaja.Pasa, puerta.revisar().decision)
    }

    /** A1: con un número, el acuse ya no pide `/current` (no hace falta). */
    @Test
    fun `A1 un acuse con numero no pide la caja al servidor`() = runTest {
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(FakeCashDrawerDao(), almacen(), client = cashDrawerClient(
            "/cash-drawer/open" to sinFotoConNumero(sesionJson("srv-1", aperturaDelServer), 3), capturadas = llamadas,
        ))

        repo.openSession(FONDO_CENTS)

        assertFalse(llamadas.any { it.path.endsWith("/cash-drawer/current") })
    }

    /**
     * vc-r3 #1: la venta empezó en la principal (s1) y el aparato ya está en Barra (s2, según el sondeo): la gaveta del cobro es s1.
     * Si s1 ya se cerró en Room, el cobro no captura s2.
     */
    @Test
    fun `la gaveta del cobro es la de la caja con que empezo, nunca la actual`() = runTest {
        val dao = FakeCashDrawerDao().apply {
            sessions["s1"] = sesionLocal("s1", openedAt = haceMinutos(90))
            sessions["s2"] = sesionLocal("s2", openedAt = haceMinutos(30), cajaId = "caja-barra")
        }
        val store = almacen()
        store.aplicarFoto(VENUE_ID, barra.copy(abierta = SesionAbierta("s2")))
        val repo = repo(dao, store)

        assertEquals("s1", repo.sesionVigenteDelCobro("PRINCIPAL"))
        assertEquals("s2", repo.sesionVigenteDelCobro("caja-barra"))
        assertNull(repo.sesionVigenteDelCobro("NINGUNA"))

        dao.sessions["s1"] = dao.sessions.getValue("s1").copy(status = "CLOSED")
        assertNull("s1 cerrada: no se cuelga de s2", repo.sesionVigenteDelCobro("PRINCIPAL"))
    }

    // MARK: - vc-r3-final #1: el cierre local gana al último «abierta» del sondeo

    /**
     * El sondeo dice «abierta s1». La CAJERA hace el corte de s1 en este aparato (sin red: el cierre queda en la cola) y vuelve a
     * «Cobrar» antes de otra respuesta: la puerta pide abrir (el MESERO recibe el aviso) y el cobro nunca captura s1. Una respuesta
     * vieja «abierta s1» mientras el cierre sigue en la cola no lo cambia. Ya subido, gana sólo hasta la siguiente respuesta.
     */
    @Test
    fun `tras cerrar su caja el ultimo sondeo abierta no deja cobrar contra ella`() = runTest {
        val dao = FakeCashDrawerDao().apply { sessions["s1"] = sesionLocal("s1", openedAt = haceMinutos(60)) }
        val store = almacen()
        val almacenDelCierre = AlmacenDelCierre()
        val repo = repo(dao, store, almacen = almacenDelCierre)
        store.aplicarFoto(VENUE_ID, principal.copy(abierta = SesionAbierta("s1")))
        assertEquals("s1", repo.sesionVigenteDelCobro("PRINCIPAL"))

        repo.closeSession("s1", FONDO_CENTS, null)
        assertEquals("CLOSED", dao.sessions.getValue("s1").status)
        assertTrue("el cierre sigue en la cola", repo.tieneCierrePendiente("s1"))

        assertNull(repo.sesionVigenteDelCobro("PRINCIPAL"))
        assertEquals(DecisionDeCaja.PedirAbrir("Caja principal"), PuertaDelCobro(repo, roles(true)).revisar().decision)
        assertEquals(DecisionDeCaja.AvisarCerrada("Caja principal"), PuertaDelCobro(repo, roles(false)).revisar().decision)

        store.aplicarFoto(VENUE_ID, principal.copy(abierta = SesionAbierta("s1")))
        assertNull("con el cierre en la cola, una respuesta vieja no revive s1", repo.sesionVigenteDelCobro("PRINCIPAL"))

        // Ya subido (sale de la cola) y anotada «gaveta s1 cerrada» antes de sacarlo (v5, r4 #1): ninguna foto la vuelve a abrir.
        almacenDelCierre.cola = null
        store.anotarCerrada(VENUE_ID, setOf("s1"))
        assertNull(repo.sesionVigenteDelCobro("PRINCIPAL"))
        store.aplicarFoto(VENUE_ID, foto("s1", 9))
        assertNull("una gaveta cerrada no revive", repo.sesionVigenteDeLaCaja(null))
    }

    /**
     * A1 (v5, r4 #1): el sondeo n.º 5 sale (el SERVIDOR todavía ve s1 abierta) → la **CAJERA** firma el corte de s1 con $5,000 y el
     * cierre sube con su acuse n.º 7 → llega TARDE la n.º 5, «abierta s1» → «Cobrar $80»: le sale «Abrir caja» y el cobro nunca
     * captura s1. Ni siquiera una foto más nueva que diga «abierta s1» la revive: en el SERVIDOR una gaveta cerrada no se reabre.
     */
    @Test
    fun `A1 una foto que llega tarde no revive la gaveta que se cerro aqui`() = runTest {
        val dao = FakeCashDrawerDao().apply { sessions["s1"] = sesionLocal("s1", openedAt = haceMinutos(60)) }
        val store = almacen()
        val repo = repo(dao, store, client = cashDrawerClient("/cash-drawer/close" to conFoto("""{"success":true}""", null, 7)))
        store.aplicarFoto(VENUE_ID, foto("s1", 4))

        repo.closeSession("s1", FONDO_CENTS, null) // con red: sube y su acuse trae la n.º 7

        assertFalse("el cierre subió", repo.tieneCierrePendiente("s1"))
        store.aplicarFoto(VENUE_ID, foto("s1", 5))
        assertNull("la foto de antes del cierre no revive s1", repo.sesionVigenteDelCobro("PRINCIPAL"))
        assertEquals(DecisionDeCaja.PedirAbrir("Caja principal"), PuertaDelCobro(repo, roles(true)).revisar().decision)
        store.aplicarFoto(VENUE_ID, foto("s1", 9))
        assertNull("ninguna foto la revive", repo.sesionVigenteDeLaCaja(null))
    }

    // MARK: - vc-r5 #5: tras reiniciar sin red, lo último que dijo el SERVIDOR sigue mandando

    /**
     * La CAJERA tiene su gaveta s1 abierta con $500 → el GERENTE la cierra en otro aparato y el sondeo de este POS guarda «cerrada» →
     * se cae la red y el POS se reinicia → «Cobrar $80» no entra a «Efectivo»: pide «Abrir caja «Caja principal»» (el MESERO, el aviso).
     */
    @Test
    fun `tras reiniciar sin red la caja que cerro otro aparato pide abrir`() = runTest {
        val disco = mutableMapOf<String, String>()
        val dao = FakeCashDrawerDao().apply { sessions["s1"] = sesionLocal("s1", openedAt = haceMinutos(60), startingAmountCents = 50_000) }
        val almacenDelCierre = AlmacenDelCierre()
        val antes = almacenEn(disco)
        antes.aplicarFoto(VENUE_ID, principal.copy(abierta = SesionAbierta("s1")))
        antes.aplicarFoto(VENUE_ID, principal) // otro aparato la cerró
        assertNull(repo(dao, antes, almacen = almacenDelCierre).sesionVigenteDeLaCaja(null))

        val repo = repo(dao, almacenEn(disco), almacen = almacenDelCierre) // reinició sin red: nada en memoria
        assertNull(repo.sesionVigenteDeLaCaja(null))
        assertNull(repo.sesionVigenteDelCobro("PRINCIPAL"))
        assertEquals(DecisionDeCaja.PedirAbrir("Caja principal"), PuertaDelCobro(repo, roles(true)).revisar().decision)
        assertEquals(DecisionDeCaja.AvisarCerrada("Caja principal"), PuertaDelCobro(repo, roles(false)).revisar().decision)
        assertEquals("Room sigue igual hasta entrar a «Caja»", "OPEN", dao.sessions.getValue("s1").status)
    }

    /** Al revés: la CAJERA abre sin red DESPUÉS del último «cerrada» del sondeo y el POS se reinicia → la caja sigue abierta. */
    @Test
    fun `tras reiniciar sin red la apertura propia hecha despues del ultimo sondeo sigue abierta`() = runTest {
        val disco = mutableMapOf<String, String>()
        val dao = FakeCashDrawerDao()
        val almacenDelCierre = AlmacenDelCierre()
        val antes = almacenEn(disco)
        antes.aplicarFoto(VENUE_ID, principal)
        val local = repo(dao, antes, almacen = almacenDelCierre).openSession(50_000) // sin red: se guarda y se encola

        val repo = repo(dao, almacenEn(disco), almacen = almacenDelCierre)
        assertEquals(local.id, repo.sesionVigenteDeLaCaja(null))
        assertEquals(DecisionDeCaja.Pasa, PuertaDelCobro(repo, roles(true)).revisar().decision)
    }

    /**
     * Y ya subida, con su acuse sin foto n.º 6 («confirmada n.º 6», guardada en el disco): tras reiniciar sigue ganando a la foto
     * guardada de antes; una foto pedida después de reiniciar que diga «cerrada» manda.
     */
    @Test
    fun `tras reiniciar la apertura propia ya subida gana al ultimo sondeo pedido antes`() = runTest {
        val disco = mutableMapOf<String, String>()
        val dao = FakeCashDrawerDao()
        val almacenDelCierre = AlmacenDelCierre()
        val antes = almacenEn(disco)
        antes.aplicarFoto(VENUE_ID, foto(null, 5))
        repo(dao, antes, client = cashDrawerClient("/cash-drawer/open" to sinFotoConNumero(sesionJson("srv-1", aperturaDelServer), 6)), almacen = almacenDelCierre)
            .openSession(FONDO_CENTS)

        val despues = almacenEn(disco)
        val repo = repo(dao, despues, almacen = almacenDelCierre)
        assertEquals("srv-1", repo.sesionVigenteDeLaCaja(null))
        despues.aplicarFoto(VENUE_ID, foto(null, 7)) // pedida después de reiniciar: otro aparato la cerró
        assertNull("una respuesta pedida después manda", repo.sesionVigenteDeLaCaja(null))
    }

    /** El cierre propio ya subido después del último «abierta s1»: tras reiniciar sin red, s1 no revive. */
    @Test
    fun `tras reiniciar el cierre propio ya subido gana al ultimo abierta del sondeo`() = runTest {
        val disco = mutableMapOf<String, String>()
        val dao = FakeCashDrawerDao().apply { sessions["s1"] = sesionLocal("s1", openedAt = haceMinutos(60)) }
        val almacenDelCierre = AlmacenDelCierre()
        val antes = almacenEn(disco)
        antes.aplicarFoto(VENUE_ID, principal.copy(abierta = SesionAbierta("s1")))
        repo(dao, antes, almacen = almacenDelCierre).closeSession("s1", FONDO_CENTS, null)
        almacenDelCierre.cola = null // el cierre subió, con «gaveta s1 cerrada» anotada antes de sacarlo
        antes.anotarCerrada(VENUE_ID, setOf("s1"))

        val repo = repo(dao, almacenEn(disco), almacen = almacenDelCierre)
        assertNull(repo.sesionVigenteDelCobro("PRINCIPAL"))
        assertEquals(DecisionDeCaja.PedirAbrir("Caja principal"), PuertaDelCobro(repo, roles(true)).revisar().decision)
    }

    // MARK: - vc-r6 #4 y #5 (founder, ronda 7: «A»): un solo dueño de «¿está abierta y en qué gaveta?» en el aparato

    /**
     * vc-r6 #4 con la salida A: la **CAJERA** abre con $500 y la apertura sube con su foto n.º 6 → el **GERENTE** la cierra en otro
     * aparato → el POS reinicia (con el reloj atrasado: ya no importa, ordena el n.º del SERVIDOR) → el primer sondeo trae la n.º 7
     * «cerrada» → se va la red → «Cobrar $80» pide «Abrir caja «Caja principal»».
     */
    @Test
    fun `tras reiniciar el primer sondeo cerrada con numero mayor gana a la apertura ya subida`() = runTest {
        val disco = mutableMapOf<String, String>()
        val dao = FakeCashDrawerDao()
        val almacenDelCierre = AlmacenDelCierre()
        val antes = almacenEn(disco)
        antes.aplicarFoto(VENUE_ID, foto(null, 5))
        repo(dao, antes, client = cashDrawerClient("/cash-drawer/open" to conFoto(sesionJson("srv-1", aperturaDelServer), "srv-1", 6)), almacen = almacenDelCierre)
            .openSession(50_000)
        // El GERENTE cierra srv-1 en otro aparato y el POS se reinicia.

        val despues = almacenEn(disco)
        despues.aplicarFoto(VENUE_ID, foto(null, 7)) // el primer sondeo tras reiniciar: «cerrada»
        val repo = repo(dao, despues, almacen = almacenDelCierre) // y se va la red

        assertNull(repo.sesionVigenteDeLaCaja(null))
        assertNull(repo.sesionVigenteDelCobro("PRINCIPAL"))
        assertEquals(DecisionDeCaja.PedirAbrir("Caja principal"), PuertaDelCobro(repo, roles(true)).revisar().decision)
    }

    /**
     * vc-r6 #5: el **GERENTE** cierra s1 en otro aparato y el sondeo dice «cerrada», con s1 todavía abierta en Room → sin red, la
     * **CAJERA** abre con $500 desde «Cobrar» y luego cierra esa gaveta nueva en «Caja» → el siguiente «Cobrar $80» pide «Abrir caja
     * «Caja principal»»: s1 no hereda la apertura de la gaveta nueva. Tampoco tras reiniciar.
     */
    @Test
    fun `abrir y cerrar sin red no revive la gaveta anterior que el sondeo dio por cerrada`() = runTest {
        val disco = mutableMapOf<String, String>()
        val dao = FakeCashDrawerDao().apply { sessions["s1"] = sesionLocal("s1", openedAt = haceMinutos(60), startingAmountCents = 50_000) }
        val almacenDelCierre = AlmacenDelCierre()
        val store = almacenEn(disco)
        val repo = repo(dao, store, almacen = almacenDelCierre)
        store.aplicarFoto(VENUE_ID, principal) // el GERENTE cerró s1 en otro aparato
        val puerta = PuertaDelCobro(repo, roles(true))
        assertEquals(DecisionDeCaja.PedirAbrir("Caja principal"), puerta.revisar().decision)

        puerta.abrir(50_000, SIN_PAPEL) // sin red: la gaveta nueva se guarda y se encola
        val nueva = repo.sesionVigenteDelCobro("PRINCIPAL")
        assertTrue("la gaveta nueva no es s1: $nueva", nueva != null && nueva != "s1")
        repo.closeSession(nueva!!, 50_000, null) // sin red: su cierre queda en la cola

        assertNull("s1 no hereda la apertura de la gaveta nueva", repo.sesionVigenteDelCobro("PRINCIPAL"))
        assertEquals(DecisionDeCaja.PedirAbrir("Caja principal"), puerta.revisar().decision)
        assertEquals("Room sigue igual hasta entrar a «Caja»", "OPEN", dao.sessions.getValue("s1").status)

        val trasReiniciar = repo(dao, almacenEn(disco), almacen = almacenDelCierre)
        assertNull("tampoco tras reiniciar", trasReiniciar.sesionVigenteDelCobro("PRINCIPAL"))
        assertEquals(DecisionDeCaja.PedirAbrir("Caja principal"), PuertaDelCobro(trasReiniciar, roles(true)).revisar().decision)
    }

    // MARK: - vc-r7 #3 con la salida A: el acuse de «Abrir caja» vale por su n.º, no por cuándo llegó

    /**
     * La **CAJERA** abre con $500 y la respuesta (foto n.º 6, srv-1) se demora → mientras viaja, el **GERENTE** firma esa gaveta (srv-1)
     * en otro aparato y abre otra con $300 (srv-2) → el sondeo trae la n.º 8 con srv-2 → llega la respuesta vieja → se va la red →
     * «Cobrar $80» va a srv-2. No cae en la gaveta firmada ni pide abrir, y la apertura sale de la cola igual (v6, r5 #2).
     */
    @Test
    fun `la respuesta tardia de abrir caja no revive la gaveta que el sondeo ya cambio`() = runTest {
        val dao = FakeCashDrawerDao()
        val store = almacen().apply { aplicarFoto(VENUE_ID, principal) }
        val llamadas = mutableListOf<LlamadaCapturada>()
        var demorada = true
        var hayRed = true
        val cliente = clienteDelCierre(llamadas) {
            if (demorada && llamadas.lastOrNull()?.path?.endsWith("/cash-drawer/open") == true) {
                demorada = false
                // La apertura ya salió y su respuesta viaja: el sondeo, pedido ahora, trae la gaveta que abrió el GERENTE.
                kotlinx.coroutines.runBlocking {
                    store.aplicarFoto(VENUE_ID, foto("srv-2", 8))
                }
            }
            if (hayRed) mapOf("/cash-drawer/open" to (200 to conFoto(sesionJson("srv-1", aperturaDelServer), "srv-1", 6))) else emptyMap()
        }
        val repo = repo(dao, store, client = cliente)

        val adoptada = repo.openSession(50_000) // llega la respuesta vieja
        assertEquals("srv-1", adoptada.id)
        assertEquals("la foto vieja no frena la apertura", 0, repo.operacionesVivasDelCajon())
        hayRed = false

        assertEquals("el cobro va a la gaveta del sondeo, no a la firmada", "srv-2", repo.sesionVigenteDelCobro("PRINCIPAL"))
        assertEquals(DecisionDeCaja.Pasa, PuertaDelCobro(repo, roles(true)).revisar().decision)
    }

    /**
     * vc-r4 #2: ¿la gaveta del cobro ya la conoce el SERVIDOR? La CAJERA abre la principal con $500 desde la hoja sin que el SERVIDOR
     * conteste (la apertura queda en la cola con su id local) → no. Al subirla y adoptar la del SERVIDOR → sí. Sin gaveta → nada que
     * esperar.
     */
    @Test
    fun `la apertura en el servidor se sabe por la gaveta del cobro`() = runTest {
        val dao = FakeCashDrawerDao()
        val store = almacen()
        var servidorContesta = false
        val cliente = clienteDelCierre(mutableListOf()) {
            if (servidorContesta) mapOf("/cash-drawer/open" to (200 to sesionJson("c123456789012345678901234", aperturaDelServer))) else emptyMap()
        }
        val repo = repo(dao, store, client = cliente)
        val puerta = PuertaDelCobro(repo, roles(true))
        assertTrue("sin gaveta no hay nada que esperar", puerta.aperturaEnElServidor("PRINCIPAL"))

        puerta.abrir(50_000, SIN_PAPEL)
        assertTrue("la apertura sigue en la cola", repo.sesionVigenteDelCobro("PRINCIPAL") != null)
        assertFalse(puerta.aperturaEnElServidor("PRINCIPAL"))

        servidorContesta = true
        puerta.subirLaApertura()
        assertTrue(puerta.aperturaEnElServidor("PRINCIPAL"))
    }

    // MARK: - vc-r3-final #3: la puerta sólo actúa cuando el SERVIDOR confirma «varias cajas»

    /**
     * Con la versión mínima en null el SERVIDOR manda «Caja principal» en los ajustes y el sondeo no manda la caja. El GERENTE abrió
     * la principal en OTRO aparato; el MESERO toca «Cobrar» en esta tablet sin esa gaveta en Room: pasa, como hoy. Con una gaveta en
     * Room, el cobro la captura (como hoy). Cuando el sondeo ya confirma «varias cajas», la puerta sí actúa.
     */
    @Test
    fun `sin varias cajas confirmadas la puerta pasa como hoy aunque Room no tenga la gaveta`() = runTest {
        val dao = FakeCashDrawerDao()
        val store = almacen()
        val repo = repo(dao, store)

        store.deAjustes(VENUE_ID, null, "Caja principal", ninguna = false, efectiva = true)
        val revision = PuertaDelCobro(repo, roles(false)).revisar()
        assertEquals("la principal de los ajustes no confirma nada", DecisionDeCaja.Pasa, revision.decision)
        assertNull("sin caja confirmada el cobro no la manda, como hoy", revision.cajaDelCobro)

        store.deAjustes(VENUE_ID, null, "Caja principal", ninguna = false, efectiva = false)
        assertEquals(DecisionDeCaja.Pasa, PuertaDelCobro(repo, roles(true)).revisar().decision)

        dao.sessions["s1"] = sesionLocal("s1", openedAt = haceMinutos(60))
        assertEquals("la gaveta de Room, como hoy", "s1", repo.sesionVigenteDelCobro(null))
        dao.sessions.clear()

        store.aplicarFoto(VENUE_ID, principal)
        assertEquals(DecisionDeCaja.AvisarCerrada("Caja principal"), PuertaDelCobro(repo, roles(false)).revisar().decision)
    }

    /** Una caja extra o «Ninguna» como la efectiva de los ajustes sí confirma: sólo llegan así con varias cajas. */
    @Test
    fun `una caja extra o Ninguna efectivas en los ajustes confirman varias cajas`() = runTest {
        val store = almacen()
        val repo = repo(FakeCashDrawerDao(), store)
        store.deAjustes(VENUE_ID, "caja-barra", "Barra", ninguna = false, efectiva = true)
        assertEquals(DecisionDeCaja.PedirAbrir("Barra"), PuertaDelCobro(repo, roles(true)).revisar().decision)

        store.deAjustes(VENUE_ID, null, "Ninguna", ninguna = true, efectiva = true)
        assertTrue(repo.aparatoEnNinguna())
        assertEquals(DecisionDeCaja.Pasa, PuertaDelCobro(repo, roles(true)).revisar().decision)

        store.deAjustes(VENUE_ID, null, "Caja principal", ninguna = false, efectiva = false)
        assertFalse("la ficha dice otra caja que el servidor no le aplica: como hoy", repo.aparatoEnNinguna())
        assertNull(PuertaDelCobro(repo, roles(true)).revisar().cajaDelCobro)
    }

    /** «Ninguna» guardada en el disco sin la marca (de antes) se porta como la principal; la confirmada sobrevive a reiniciar. */
    @Test
    fun `Ninguna guardada sin confirmar se porta como la principal en Mas y en el cobro`() = runTest {
        val disco = mutableMapOf("caja_del_aparato_$VENUE_ID" to """{"id":null,"nombre":"Ninguna","ninguna":true}""")
        fun store() = CajaDelAparatoStore(leer = { disco[it] }, escribir = { k, v -> disco[k] = v })
        val almacen = AlmacenDelCierre()
        val sinMarca = store()
        assertFalse(repo(FakeCashDrawerDao(), sinMarca).aparatoEnNinguna())
        assertFalse("«Más» enseña «Caja» como hoy", RoleManager(almacen.st, sinMarca).aparatoEnNinguna)

        sinMarca.aplicarFoto(VENUE_ID, ninguna)
        val trasReiniciar = store()
        assertTrue(repo(FakeCashDrawerDao(), trasReiniciar).aparatoEnNinguna())
        assertTrue(RoleManager(almacen.st, trasReiniciar).aparatoEnNinguna)
    }

    // MARK: - Lo cobrado antes de abrir (la línea de la hoja)

    @Test
    fun `antes de abrir - lo dice el servidor y, si no contesta, sin linea`() = runTest {
        val dao = FakeCashDrawerDao()
        val store = almacen().apply { aplicarFoto(VENUE_ID, principal) }
        val conServidor = repo(dao, store, client = cashDrawerClient(
            "/cash-drawer/current" to """{"success":true,"data":null,"caja":{"id":null,"nombre":"Caja principal","ninguna":false},""" +
                """"efectivoAntesDeAbrir":{"cents":32600,"desde":"2026-12-05T15:11:00.000Z"},"ultimaCerradaId":null}""",
        )).also { it.reloj = { 1_796_485_200_000L } }
        assertEquals("con la hora del aparato al preguntar", EfectivoAntesDeAbrir(32_600, 1_796_483_460_000L, 1_796_485_200_000L), conServidor.efectivoAntesDeAbrir())

        val sinNada = repo(dao, store, client = cashDrawerClient(
            "/cash-drawer/current" to """{"success":true,"data":null,"efectivoAntesDeAbrir":null}""",
        ))
        // «Contestó que nada» no es lo mismo que «no contestó»: sólo lo primero quita un importe que la hoja ya enseñaba (Codex r1 #1).
        val nada = sinNada.efectivoAntesDeAbrir()
        assertEquals("el servidor dice que nada", 0, nada?.cents)
        assertNull("y la hoja va sin línea", PuertaDeLaCaja.lineaAntesDeAbrir(nada))

        assertNull("sin respuesta del SERVIDOR, sin línea", repo(dao, store).efectivoAntesDeAbrir())

        val ningunaStore = almacen().apply { aplicarFoto(VENUE_ID, ninguna) }
        assertNull("«Ninguna» no tiene hoja", repo(dao, ningunaStore, client = cashDrawerClient(
            "/cash-drawer/current" to """{"success":true,"data":null,"efectivoAntesDeAbrir":{"cents":32600,"desde":"2026-12-05T15:11:00.000Z"}}""",
        )).efectivoAntesDeAbrir())
    }

    /** hz:0e9fdf20:D24 (tableta, 28-dic): recién entrado, el aparato no sabía que otra caja ya la había abierto y mandaba a abrirla. */
    @Test
    fun `P1 el anticipo de una cita - antes de decir que falta abrir la caja se le pregunta al SERVIDOR`() = runTest {
        val vacio = """{"success":true,"data":null}"""
        // Como al entrar: los ajustes ya dijeron cuál es su caja, y ninguna foto dice si está abierta.
        suspend fun recienEntrado() = almacen().apply { deAjustes(VENUE_ID, null, "Caja principal", ninguna = false, efectiva = true) }
        suspend fun caja(client: OkHttpClient, preguntando: Boolean = true) =
            repo(FakeCashDrawerDao(), recienEntrado(), client = client).cajaParaElServidor(preguntando)
        val abierta = cashDrawerClient("/cash-drawer/current" to conFoto(vacio, "srv-1", 5))
        assertEquals(CashDrawerRepository.CajaParaElServidor.Abierta("srv-1"), caja(abierta))
        assertEquals("quien no mueve efectivo no pregunta", CashDrawerRepository.CajaParaElServidor.Cerrada, caja(abierta, preguntando = false))
        assertEquals(CashDrawerRepository.CajaParaElServidor.Cerrada, caja(cashDrawerClient("/cash-drawer/current" to conFoto(vacio, null, 5))))
        assertEquals("sin respuesta, lo que sabe el aparato", CashDrawerRepository.CajaParaElServidor.Cerrada, caja(cashDrawerClient()))
    }

    /** Codex r6 #1: abrió y cerró sin internet y eso no ha subido. Contesta igual: no se queda en «Revisando la caja…». */
    @Test
    fun `el anticipo de una cita - una apertura por subir no lo deja esperando`() = runBlocking<Unit> {
        val dao = FakeCashDrawerDao()
        val cola = AlmacenDelCierre()
        val sinRed = repo(dao, almacen(), almacen = cola)
        sinRed.closeSession(sinRed.openSession(100_000).id, 100_000, null)
        assertTrue("su apertura sigue en la cola", cola.laCola().any { it.kind == "OPEN" })
        val contesta = withTimeoutOrNull(10_000) { repo(dao, almacen(), almacen = cola).cajaParaElServidor(preguntando = true) }
        assertEquals(CashDrawerRepository.CajaParaElServidor.Cerrada, contesta)
    }

    /**
     * hz:nube0000:nadb8e1e: renovar la sesión corre DENTRO de la misma llamada (hasta 15 s) y el tope de la llamada no la corta: la hoja se
     * quedaba en «Revisando…» y nadie podía abrir la caja. A los 4 s se suelta, aunque ese hilo siga atorado.
     */
    @Test
    fun `antes de abrir - un paso intermedio atorado no detiene la hoja mas de 4 s`() = runBlocking<Unit> {
        val sueltalo = CountDownLatch(1)
        val atorado: OkHttpClient = mockk {
            every { newCall(any()) } answers {
                llamadaFalsa().also { call ->
                    every { call.cancel() } returns Unit
                    every { call.execute() } answers { sueltalo.await(12, TimeUnit.SECONDS); throw IOException("tarde") }
                }
            }
        }
        val store = almacen().apply { aplicarFoto(VENUE_ID, principal) }
        val inicio = System.nanoTime()
        try {
            assertNull("sin respuesta, sin línea", repo(FakeCashDrawerDao(), store, client = atorado).efectivoAntesDeAbrir())
            val segundos = (System.nanoTime() - inicio) / 1_000_000_000.0
            assertTrue("se soltó a los $segundos s; tenía que ser ≈4", segundos in 3.5..6.0)
        } finally {
            sueltalo.countDown()
        }
    }

    /**
     * vc-r4 #4 (founder, opción C): **CAJERA** cobró $326 en efectivo con la caja cerrada; el SERVIDOR ya lo tiene y la fila sigue en la
     * cola de este aparato → abre la hoja «Abrir caja» → el SERVIDOR dice $326. La hoja dice $326, no $652: la app nueva no suma lo de
     * su cola (eso lo suma sólo el SERVIDOR). Sin respuesta del SERVIDOR, la hoja va sin línea.
     */
    @Test
    fun `antes de abrir la hoja usa solo lo que dice el servidor aunque la cola tenga lo mismo`() = runTest {
        val dao = FakeCashDrawerDao()
        val store = almacen().apply { aplicarFoto(VENUE_ID, principal) }
        val cola = colaDeCobros(cobros = listOf(
            cobroEncolado("antes", 32_600, createdAt = System.currentTimeMillis() - 1_000).copy(cajaDelCobro = "PRINCIPAL"),
        ))
        val conServidor = repo(dao, store, pendientes = cola, client = cashDrawerClient(
            "/cash-drawer/current" to """{"success":true,"data":null,"caja":{"id":null,"nombre":"Caja principal","ninguna":false},""" +
                """"efectivoAntesDeAbrir":{"cents":32600,"desde":"2026-12-05T15:11:00.000Z"},"ultimaCerradaId":null}""",
        ))
        assertEquals("la hoja dice \$326, no \$652", 32_600, conServidor.efectivoAntesDeAbrir()?.cents)
        assertNull("sin respuesta del SERVIDOR, sin línea", repo(dao, store, pendientes = cola).efectivoAntesDeAbrir())
    }
}
