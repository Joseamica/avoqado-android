package com.avoqado.pos.timeclock

import com.avoqado.pos.inventory.data.RespuestaHttp
import com.avoqado.pos.timeclock.data.ChecadaPendienteEntity
import com.avoqado.pos.timeclock.data.ChecadasPendientesDao
import com.avoqado.pos.timeclock.data.ChecadasPendientesSql
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet

/**
 * La cola de checadas con su SQL REAL ([ChecadasPendientesSql]) sobre SQLite en memoria, como `ColaDeMermaSobreSqlite`. El `INSERT` lo
 * genera Room en el aparato; aquí se escribe a mano.
 */
internal class ChecadasSobreSqlite : ChecadasPendientesDao {
    /** El disco que se niega (lleno o dañado). */
    var guarda = true

    /** `false`: la app muere justo antes de borrar una fila. */
    var borra = true

    /** Corre una vez, justo antes de leer lo de una persona. */
    var antesDeLeer: (() -> Unit)? = null

    private val db: Connection = DriverManager.getConnection("jdbc:sqlite::memory:").apply {
        createStatement().use {
            it.executeUpdate(ChecadasPendientesSql.CREAR_TABLA)
            it.executeUpdate(ChecadasPendientesSql.CREAR_INDICE)
        }
    }
    private val parametro = Regex(":([A-Za-z]+)")
    private val version = MutableStateFlow(0)

    private fun preparar(sql: String, valores: Map<String, Any?>): PreparedStatement {
        val st = db.prepareStatement(parametro.replace(sql, "?"))
        parametro.findAll(sql).forEachIndexed { i, m -> st.setObject(i + 1, valores.getValue(m.groupValues[1])) }
        return st
    }

    @Synchronized
    private fun <T> conBase(bloque: () -> T): T = bloque()

    private fun actualizar(sql: String, vararg valores: Pair<String, Any?>): Int =
        conBase { preparar(sql, valores.toMap()).use { it.executeUpdate() } }.also { if (it > 0) version.value++ }

    private fun <T> leer(sql: String, vararg valores: Pair<String, Any?>, fila: (ResultSet) -> T): List<T> = conBase {
        preparar(sql, valores.toMap()).use { st -> st.executeQuery().let { rs -> buildList { while (rs.next()) add(fila(rs)) } } }
    }

    private fun ResultSet.largo(columna: String): Long? = getObject(columna)?.let { (it as Number).toLong() }

    private fun aFila(rs: ResultSet) = ChecadaPendienteEntity(
        orden = rs.getLong("orden"), llave = rs.getString("llave"), venueId = rs.getString("venueId"), staffId = rs.getString("staffId"),
        nombre = rs.getString("nombre"), tipo = rs.getString("tipo"), ocurrioAt = rs.getLong("ocurrioAt"), arranque = rs.getString("arranque"),
        instanteMs = rs.largo("instanteMs"), firma = rs.getString("firma"), timeEntryId = rs.getString("timeEntryId"),
        llaveEntrada = rs.getString("llaveEntrada"), descanso = rs.getString("descanso"), nota = rs.getString("nota"),
        foto = rs.getBytes("foto"), estado = rs.getString("estado"), intentos = rs.getInt("intentos"),
        proximoIntentoEn = rs.getLong("proximoIntentoEn"), primerChoqueEn = rs.largo("primerChoqueEn"),
        ultimoCodigo = rs.getString("ultimoCodigo"), ultimoMensaje = rs.getString("ultimoMensaje"),
    )

    override suspend fun guardar(fila: ChecadaPendienteEntity): Long {
        if (!guarda) throw IllegalStateException("database or disk is full")
        return conBase {
            db.prepareStatement(
                "INSERT INTO checadas_pendientes (llave, venueId, staffId, nombre, tipo, ocurrioAt, arranque, instanteMs, firma, timeEntryId, " +
                    "llaveEntrada, descanso, nota, foto, estado, intentos, proximoIntentoEn, primerChoqueEn, ultimoCodigo, ultimoMensaje) " +
                    "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            ).use { st ->
                listOf(
                    fila.llave, fila.venueId, fila.staffId, fila.nombre, fila.tipo, fila.ocurrioAt, fila.arranque, fila.instanteMs, fila.firma,
                    fila.timeEntryId, fila.llaveEntrada, fila.descanso, fila.nota, fila.foto, fila.estado, fila.intentos, fila.proximoIntentoEn,
                    fila.primerChoqueEn, fila.ultimoCodigo, fila.ultimoMensaje,
                ).forEachIndexed { i, v -> st.setObject(i + 1, v) }
                st.executeUpdate().toLong()
            }
        }.also { version.value++ }
    }

    /** Todas, en orden: sólo para mirar en las pruebas. */
    fun todas(): List<ChecadaPendienteEntity> = leer("SELECT * FROM checadas_pendientes ORDER BY orden", fila = ::aFila)

    override suspend fun pendientesDe(staffId: String): List<ChecadaPendienteEntity> {
        antesDeLeer?.let { antesDeLeer = null; it() }
        return leer(ChecadasPendientesSql.PENDIENTES_DE, "staffId" to staffId, fila = ::aFila)
    }
    override suspend fun personasConPendientes() = leer(ChecadasPendientesSql.PERSONAS) { it.getString(1) }
    override suspend fun porLlave(llave: String) = leer(ChecadasPendientesSql.POR_LLAVE, "llave" to llave, fila = ::aFila).singleOrNull()
    override suspend fun foto(llave: String) = leer(ChecadasPendientesSql.FOTO, "llave" to llave) { it.getBytes(1) }.singleOrNull()
    override suspend fun borrar(llave: String): Int {
        check(borra) { "la app murió" }
        return actualizar(ChecadasPendientesSql.BORRAR, "llave" to llave)
    }
    override suspend fun aplazar(llave: String, proximoIntentoEn: Long, primerChoqueEn: Long?, codigo: String?, mensaje: String?) = actualizar(
        ChecadasPendientesSql.APLAZAR,
        "llave" to llave, "proximoIntentoEn" to proximoIntentoEn, "primerChoqueEn" to primerChoqueEn, "codigo" to codigo, "mensaje" to mensaje,
    )
    override suspend fun marcarEnRevision(llave: String, codigo: String?, mensaje: String?) =
        actualizar(ChecadasPendientesSql.MARCAR_EN_REVISION, "llave" to llave, "codigo" to codigo, "mensaje" to mensaje)
    override suspend fun soltarEntrada(llave: String) = actualizar(ChecadasPendientesSql.SOLTAR_ENTRADA, "llave" to llave)
    override suspend fun yaEstaSuEntrada(llave: String) = actualizar(ChecadasPendientesSql.YA_ESTA_SU_ENTRADA, "llave" to llave)
    override suspend fun lasDeAntesYaAcabaron(llave: String, venueId: String, staffId: String, timeEntryId: String) = actualizar(
        ChecadasPendientesSql.LAS_DE_ANTES_YA_ACABARON, "llave" to llave, "venueId" to venueId, "staffId" to staffId, "timeEntryId" to timeEntryId,
    )
    override suspend fun entradasSinConfirmar(llave: String, venueId: String, staffId: String) =
        leer(ChecadasPendientesSql.ENTRADAS_SIN_CONFIRMAR, "llave" to llave, "venueId" to venueId, "staffId" to staffId) { it.getString(1) }
    override suspend fun soltarEsperas() = actualizar(ChecadasPendientesSql.SOLTAR_ESPERAS)
    override suspend fun soltarEsperasDe(staffId: String) = actualizar(ChecadasPendientesSql.SOLTAR_ESPERAS_DE, "staffId" to staffId)
    override suspend fun reintentar(llave: String) = actualizar(ChecadasPendientesSql.REINTENTAR, "llave" to llave)
    override fun enRevision(venueId: String): Flow<List<ChecadaPendienteEntity>> =
        version.map { leer(ChecadasPendientesSql.EN_REVISION, "venueId" to venueId, fila = ::aFila) }
}

/** Como `registrar-juntas`: contesta en orden, y se detiene en la primera que no se sabe cómo quedó. Un 0 es la red: no llegó ninguna respuesta. */
internal suspend fun contestaJuntas(filas: List<ChecadaPendienteEntity>, contesta: suspend (ChecadaPendienteEntity) -> RespuestaHttp): RespuestaHttp {
    val dichas = mutableListOf<String>()
    for (f in filas) {
        val r = contesta(f)
        if (r.code == 0) return r
        if (r.code >= 500) break
        dichas += """{"llave":"${f.llave}","status":${r.code},"cuerpo":${r.body}}"""
    }
    return RespuestaHttp(200, """{"success":true,"checadas":[${dichas.joinToString(",")}]}""")
}
