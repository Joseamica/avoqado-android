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
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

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
    fun `sesionVigente - manda el sondeo de ESA caja, la apertura local mas nueva gana y sin sondeo manda Room`() {
        val cerrada = principal
        val abiertaS9 = principal.copy(abierta = SesionAbierta("s9"))
        assertNull("el sondeo dice cerrada: la de Room (abierta antes) pierde",
            PuertaDeLaCaja.sesionVigente(null, cerrada, sesionEnRoom = "s1", aperturaLocalGana = false))
        assertEquals("apertura local más nueva que la respuesta", "local-1",
            PuertaDeLaCaja.sesionVigente(null, cerrada, sesionEnRoom = "local-1", aperturaLocalGana = true))
        assertEquals("sondeo sin contestar: Room", "s1", PuertaDeLaCaja.sesionVigente(null, null, "s1", false))
        assertEquals("el sondeo habla de otra caja: Room", "s1", PuertaDeLaCaja.sesionVigente(null, barra.copy(abierta = SesionAbierta("s2")), "s1", false))
        assertEquals("abierta en otro aparato: la del sondeo", "s9", PuertaDeLaCaja.sesionVigente(null, abiertaS9, null, false))
        assertEquals("la de Room si es la misma (su alias)", "local-1",
            PuertaDeLaCaja.sesionVigente(null, abiertaS9, "local-1", false) { it == "s9" })
        assertNull("vc-r3-final #1: un cierre local más nuevo que la respuesta le gana a su «abierta»",
            PuertaDeLaCaja.sesionVigente(null, abiertaS9, null, false, cierreLocalGana = true))
    }

    // MARK: - La línea «antes de abrir»

    @Test
    fun `la linea antes de abrir y el campo del fondo con los textos exactos`() {
        val zona = ZoneId.of("America/Mexico_City")
        val a911 = ZonedDateTime.of(2026, 12, 5, 9, 11, 0, 0, zona).toInstant().toEpochMilli()
        val delServidor = EfectivoAntesDeAbrir(32_600, a911)
        assertEquals(
            "Hoy ya se cobraron \$326.00 en efectivo en esta caja antes de abrir (desde las 9:11). Se suman solos: cuenta el fondo sin esos \$326.00.",
            PuertaDeLaCaja.lineaAntesDeAbrir(delServidor, zona),
        )
        assertEquals("Fondo (sin los \$326.00)", PuertaDeLaCaja.etiquetaDelFondo(delServidor))
        assertNull("sin dato, sin línea", PuertaDeLaCaja.lineaAntesDeAbrir(null, zona))
        assertNull(PuertaDeLaCaja.etiquetaDelFondo(null))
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

        store.delSondeo(VENUE_ID, principal)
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
        store.delSondeo(VENUE_ID, principal)
        val puerta = PuertaDelCobro(repo, roles(true))
        assertEquals(DecisionDeCaja.PedirAbrir("Caja principal"), puerta.revisar().decision)

        val local = repo.openSession(50_000) // sin red: se guarda y se encola

        assertEquals(local.id, repo.sesionVigenteDelCobro("PRINCIPAL"))
        assertEquals(DecisionDeCaja.Pasa, puerta.revisar().decision)
        store.delSondeo(VENUE_ID, principal) // una respuesta «cerrada» mientras la apertura sigue en la cola
        assertEquals("todavía en la cola: sigue ganando", local.id, repo.sesionVigenteDeLaCaja(null))
    }

    /** Y al subirla, gana sólo hasta la siguiente respuesta del sondeo, que vuelve a mandar. */
    @Test
    fun `la apertura recien subida gana hasta la siguiente respuesta del sondeo`() = runTest {
        val dao = FakeCashDrawerDao()
        val store = almacen()
        store.delSondeo(VENUE_ID, principal)
        val repo = repo(dao, store, client = cashDrawerClient("/cash-drawer/open" to sesionJson("srv-1", aperturaDelServer)))

        repo.openSession(FONDO_CENTS)

        assertEquals("srv-1", repo.sesionVigenteDeLaCaja(null))
        store.delSondeo(VENUE_ID, principal.copy(abierta = SesionAbierta("srv-1")))
        assertEquals("srv-1", repo.sesionVigenteDeLaCaja(null))
        store.delSondeo(VENUE_ID, principal) // otro aparato la cerró
        assertNull("la siguiente respuesta manda", repo.sesionVigenteDeLaCaja(null))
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
        store.delSondeo(VENUE_ID, barra.copy(abierta = SesionAbierta("s2")))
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
        store.delSondeo(VENUE_ID, principal.copy(abierta = SesionAbierta("s1")))
        assertEquals("s1", repo.sesionVigenteDelCobro("PRINCIPAL"))

        repo.closeSession("s1", FONDO_CENTS, null)
        assertEquals("CLOSED", dao.sessions.getValue("s1").status)
        assertTrue("el cierre sigue en la cola", repo.tieneCierrePendiente("s1"))

        assertNull(repo.sesionVigenteDelCobro("PRINCIPAL"))
        assertEquals(DecisionDeCaja.PedirAbrir("Caja principal"), PuertaDelCobro(repo, roles(true)).revisar().decision)
        assertEquals(DecisionDeCaja.AvisarCerrada("Caja principal"), PuertaDelCobro(repo, roles(false)).revisar().decision)

        store.delSondeo(VENUE_ID, principal.copy(abierta = SesionAbierta("s1")))
        assertNull("con el cierre en la cola, una respuesta vieja no revive s1", repo.sesionVigenteDelCobro("PRINCIPAL"))

        // Ya subido (sale de la cola) y anotado al subir: gana hasta la siguiente respuesta del sondeo, que vuelve a mandar.
        almacenDelCierre.cola = null
        store.anotarCierreLocal(VENUE_ID, "s1")
        assertNull(repo.sesionVigenteDelCobro("PRINCIPAL"))
        store.delSondeo(VENUE_ID, principal.copy(abierta = SesionAbierta("s1")))
        assertEquals("la siguiente respuesta manda", "s1", repo.sesionVigenteDeLaCaja(null))
    }

    /**
     * vc-r4 #6: una respuesta del sondeo vale por cuándo se PIDIÓ, no por cuándo llegó. El sondeo sale (el SERVIDOR todavía ve s1
     * abierta) → la CAJERA firma el corte de s1 con $5,000 y el cierre sube → llega TARDE esa respuesta, «abierta s1» → la CAJERA
     * toca «Cobrar $80»: le sale «Abrir caja» y el cobro nunca captura s1. Una respuesta pedida después del cierre sí manda.
     */
    @Test
    fun `una respuesta del sondeo pedida antes del cierre no revive la caja aunque llegue despues`() = runTest {
        val dao = FakeCashDrawerDao().apply { sessions["s1"] = sesionLocal("s1", openedAt = haceMinutos(60)) }
        val store = almacen()
        val almacenDelCierre = AlmacenDelCierre()
        val repo = repo(dao, store, almacen = almacenDelCierre)
        store.delSondeo(VENUE_ID, principal.copy(abierta = SesionAbierta("s1")))
        val pedidaAntesDelCierre = store.marcaDelSondeo(VENUE_ID)

        repo.closeSession("s1", FONDO_CENTS, null)
        almacenDelCierre.cola = null // el cierre subió
        store.anotarCierreLocal(VENUE_ID, "s1")

        store.delSondeo(VENUE_ID, principal.copy(abierta = SesionAbierta("s1")), pedidoEn = pedidaAntesDelCierre)
        assertNull("la foto de antes del cierre no revive s1", repo.sesionVigenteDelCobro("PRINCIPAL"))
        assertEquals(DecisionDeCaja.PedirAbrir("Caja principal"), PuertaDelCobro(repo, roles(true)).revisar().decision)

        store.delSondeo(VENUE_ID, principal.copy(abierta = SesionAbierta("s1")))
        assertEquals("una respuesta pedida después del cierre manda", "s1", repo.sesionVigenteDeLaCaja(null))
    }

    /** vc-r4 #6, al revés: una respuesta «cerrada» pedida antes de que subiera la apertura no la esconde aunque llegue después. */
    @Test
    fun `una respuesta del sondeo pedida antes de subir la apertura no la esconde aunque llegue despues`() = runTest {
        val dao = FakeCashDrawerDao()
        val store = almacen()
        store.delSondeo(VENUE_ID, principal)
        val repo = repo(dao, store, client = cashDrawerClient("/cash-drawer/open" to sesionJson("srv-1", aperturaDelServer)))
        val pedidaAntesDeAbrir = store.marcaDelSondeo(VENUE_ID)

        repo.openSession(FONDO_CENTS)

        store.delSondeo(VENUE_ID, principal, pedidoEn = pedidaAntesDeAbrir)
        assertEquals("la foto de antes de abrir no la esconde", "srv-1", repo.sesionVigenteDeLaCaja(null))
        assertEquals(DecisionDeCaja.Pasa, PuertaDelCobro(repo, roles(true)).revisar().decision)
        store.delSondeo(VENUE_ID, principal) // pedida después: otro aparato la cerró
        assertNull("una respuesta pedida después de abrir manda", repo.sesionVigenteDeLaCaja(null))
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
        antes.delSondeo(VENUE_ID, principal.copy(abierta = SesionAbierta("s1")))
        antes.delSondeo(VENUE_ID, principal) // otro aparato la cerró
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
        antes.delSondeo(VENUE_ID, principal)
        val local = repo(dao, antes, almacen = almacenDelCierre).openSession(50_000) // sin red: se guarda y se encola

        val repo = repo(dao, almacenEn(disco), almacen = almacenDelCierre)
        assertEquals(local.id, repo.sesionVigenteDeLaCaja(null))
        assertEquals(DecisionDeCaja.Pasa, PuertaDelCobro(repo, roles(true)).revisar().decision)
    }

    /** Y ya subida (fuera de la cola) antes de otra respuesta del sondeo: tras reiniciar, la apertura propia sigue ganando. */
    @Test
    fun `tras reiniciar la apertura propia ya subida gana al ultimo sondeo pedido antes`() = runTest {
        val disco = mutableMapOf<String, String>()
        val dao = FakeCashDrawerDao()
        val almacenDelCierre = AlmacenDelCierre()
        val antes = almacenEn(disco)
        antes.delSondeo(VENUE_ID, principal)
        repo(dao, antes, client = cashDrawerClient("/cash-drawer/open" to sesionJson("srv-1", aperturaDelServer)), almacen = almacenDelCierre)
            .openSession(FONDO_CENTS)

        val despues = almacenEn(disco)
        val repo = repo(dao, despues, almacen = almacenDelCierre)
        assertEquals("srv-1", repo.sesionVigenteDeLaCaja(null))
        despues.delSondeo(VENUE_ID, principal) // pedida después de reiniciar: otro aparato la cerró
        assertNull("una respuesta pedida después manda", repo.sesionVigenteDeLaCaja(null))
    }

    /** El cierre propio ya subido después del último «abierta s1»: tras reiniciar sin red, s1 no revive. */
    @Test
    fun `tras reiniciar el cierre propio ya subido gana al ultimo abierta del sondeo`() = runTest {
        val disco = mutableMapOf<String, String>()
        val dao = FakeCashDrawerDao().apply { sessions["s1"] = sesionLocal("s1", openedAt = haceMinutos(60)) }
        val almacenDelCierre = AlmacenDelCierre()
        val antes = almacenEn(disco)
        antes.delSondeo(VENUE_ID, principal.copy(abierta = SesionAbierta("s1")))
        repo(dao, antes, almacen = almacenDelCierre).closeSession("s1", FONDO_CENTS, null)
        almacenDelCierre.cola = null // el cierre subió
        antes.anotarCierreLocal(VENUE_ID, "s1")

        val repo = repo(dao, almacenEn(disco), almacen = almacenDelCierre)
        assertNull(repo.sesionVigenteDelCobro("PRINCIPAL"))
        assertEquals(DecisionDeCaja.PedirAbrir("Caja principal"), PuertaDelCobro(repo, roles(true)).revisar().decision)
    }

    // MARK: - vc-r6 #4 y #5 (founder, ronda 7: «A»): un solo dueño de «¿está abierta y en qué gaveta?» en el aparato

    /**
     * vc-r6 #4: la **CAJERA** abre con $500 y la apertura sube → el **GERENTE** la cierra en otro aparato → el POS reinicia con el reloj
     * atrasado → el primer sondeo trae «cerrada» → se va la red → «Cobrar $80» pide «Abrir caja «Caja principal»». El orden lo da un
     * contador que sigue desde lo guardado en el disco, no el reloj, y el primer pedido tras reiniciar se numera después de leerlo.
     */
    @Test
    fun `tras reiniciar con el reloj atrasado el primer sondeo cerrada gana a la apertura ya subida`() = runTest {
        val disco = mutableMapOf<String, String>()
        // Lo numerado antes de reiniciar va una hora adelante del reloj de ahora: el reloj del aparato retrocedió.
        disco["caja_del_aparato_sondeo_$VENUE_ID"] = """{"pedidoEn":${System.currentTimeMillis() + 3_600_000}}"""
        val dao = FakeCashDrawerDao()
        val almacenDelCierre = AlmacenDelCierre()
        val antes = almacenEn(disco)
        antes.delSondeo(VENUE_ID, principal)
        repo(dao, antes, client = cashDrawerClient("/cash-drawer/open" to sesionJson("srv-1", aperturaDelServer)), almacen = almacenDelCierre)
            .openSession(50_000)
        // El GERENTE cierra srv-1 en otro aparato y el POS se reinicia.

        val despues = almacenEn(disco)
        val pedido = despues.marcaDelSondeo(VENUE_ID)
        despues.delSondeo(VENUE_ID, principal, pedidoEn = pedido) // el primer sondeo tras reiniciar: «cerrada»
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
        store.delSondeo(VENUE_ID, principal) // el GERENTE cerró s1 en otro aparato
        val puerta = PuertaDelCobro(repo, roles(true))
        assertEquals(DecisionDeCaja.PedirAbrir("Caja principal"), puerta.revisar().decision)

        puerta.abrir(50_000) // sin red: la gaveta nueva se guarda y se encola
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

    // MARK: - vc-r7 #3 (founder, ronda 8: «A»): el acuse de «Abrir caja» vale por cuándo SALIÓ la apertura, no por cuándo llegó

    /**
     * La **CAJERA** abre con $500 y la respuesta se demora → mientras viaja, el **GERENTE** firma esa gaveta (srv-1) en otro aparato y
     * abre otra con $300 (srv-2) → el sondeo, pedido DESPUÉS de que salió la apertura, ya trae srv-2 → llega la respuesta vieja (srv-1)
     * → se va la red → «Cobrar $80» va a srv-2, la abierta según la respuesta más nueva. No cae en la gaveta firmada ni pide abrir.
     */
    @Test
    fun `la respuesta tardia de abrir caja no revive la gaveta que el sondeo ya cambio`() = runTest {
        val dao = FakeCashDrawerDao()
        val store = almacen().apply { delSondeo(VENUE_ID, principal) }
        val llamadas = mutableListOf<LlamadaCapturada>()
        var demorada = true
        var hayRed = true
        val cliente = clienteDelCierre(llamadas) {
            if (demorada && llamadas.lastOrNull()?.path?.endsWith("/cash-drawer/open") == true) {
                demorada = false
                // La apertura ya salió y su respuesta viaja: el sondeo, pedido ahora, trae la gaveta que abrió el GERENTE.
                kotlinx.coroutines.runBlocking {
                    store.delSondeo(VENUE_ID, principal.copy(abierta = SesionAbierta("srv-2")), pedidoEn = store.marcaDelSondeo(VENUE_ID))
                }
            }
            if (hayRed) mapOf("/cash-drawer/open" to (200 to sesionJson("srv-1", aperturaDelServer))) else emptyMap()
        }
        val repo = repo(dao, store, client = cliente)

        val adoptada = repo.openSession(50_000) // llega la respuesta vieja
        assertEquals("srv-1", adoptada.id)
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

        puerta.abrir(50_000)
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

        store.delSondeo(VENUE_ID, principal)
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

        sinMarca.delSondeo(VENUE_ID, ninguna)
        val trasReiniciar = store()
        assertTrue(repo(FakeCashDrawerDao(), trasReiniciar).aparatoEnNinguna())
        assertTrue(RoleManager(almacen.st, trasReiniciar).aparatoEnNinguna)
    }

    // MARK: - Lo cobrado antes de abrir (la línea de la hoja)

    @Test
    fun `antes de abrir - lo dice el servidor y, si no contesta, sin linea`() = runTest {
        val dao = FakeCashDrawerDao()
        val store = almacen().apply { delSondeo(VENUE_ID, principal) }
        val conServidor = repo(dao, store, client = cashDrawerClient(
            "/cash-drawer/current" to """{"success":true,"data":null,"caja":{"id":null,"nombre":"Caja principal","ninguna":false},""" +
                """"efectivoAntesDeAbrir":{"cents":32600,"desde":"2026-12-05T15:11:00.000Z"},"ultimaCerradaId":null}""",
        ))
        assertEquals(EfectivoAntesDeAbrir(32_600, 1_796_483_460_000L), conServidor.efectivoAntesDeAbrir())

        val sinNada = repo(dao, store, client = cashDrawerClient(
            "/cash-drawer/current" to """{"success":true,"data":null,"efectivoAntesDeAbrir":null}""",
        ))
        assertNull("el servidor dice que nada: sin línea", sinNada.efectivoAntesDeAbrir())

        assertNull("sin respuesta del SERVIDOR, sin línea", repo(dao, store).efectivoAntesDeAbrir())

        val ningunaStore = almacen().apply { delSondeo(VENUE_ID, ninguna) }
        assertNull("«Ninguna» no tiene hoja", repo(dao, ningunaStore, client = cashDrawerClient(
            "/cash-drawer/current" to """{"success":true,"data":null,"efectivoAntesDeAbrir":{"cents":32600,"desde":"2026-12-05T15:11:00.000Z"}}""",
        )).efectivoAntesDeAbrir())
    }

    /**
     * vc-r4 #4 (founder, opción C): **CAJERA** cobró $326 en efectivo con la caja cerrada; el SERVIDOR ya lo tiene y la fila sigue en la
     * cola de este aparato → abre la hoja «Abrir caja» → el SERVIDOR dice $326. La hoja dice $326, no $652: la app nueva no suma lo de
     * su cola (eso lo suma sólo el SERVIDOR). Sin respuesta del SERVIDOR, la hoja va sin línea.
     */
    @Test
    fun `antes de abrir la hoja usa solo lo que dice el servidor aunque la cola tenga lo mismo`() = runTest {
        val dao = FakeCashDrawerDao()
        val store = almacen().apply { delSondeo(VENUE_ID, principal) }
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
