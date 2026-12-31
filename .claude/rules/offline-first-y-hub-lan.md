# Offline-first + Hub LAN — lo que hay que saber antes de tocar esto

Aplica a **avoqado-android, avoqado-ios y avoqado-server a la vez**. Los tres
comparten un contrato; romper uno rompe los otros en silencio.


🔴 **Y el criterio de aceptación, que aplica a TODO el workspace y no sólo a este subsistema:**
`.claude/rules/todo-funciona-sin-red.md` en el root — las cuatro preguntas que se responden antes de
dar por terminado cualquier cosa que toque un aparato, y cómo se prueba apagando la red de verdad.

---

## 1. El modelo mental en 60 segundos

Sin internet, cada POS escribe cada mutación como un **intent append-only** en su
outbox local y la reproduce al reconectar (FIFO por dispositivo). El server tiene
un **reducer** que aplica esos intents usando **los mismos servicios que la ruta
online** — sincronizar no es una puerta trasera: el feature gating y la propiedad
de mesa se evalúan igual.

Encima de eso, el **hub LAN** (PREMIUM) hace que los POS se coordinen entre sí
por el WiFi del local para PREVENIR conflictos en vez de detectarlos al
reconectar.

```
POS sin red → outbox (intents) → replay al reconectar → reducer del server
                    ↑
            hub LAN (opcional): leases de mesa entre POS, sin internet
```

---

## 2. Reglas que NO se negocian

### 2.1 El contrato de intents se espeja por nombre EXACTO

`SyncIntentType` en `avoqado-server/src/services/mobile/sync.mobile.service.ts`
es la fuente de verdad. Los 15 tipos actuales:

```
OPEN_TABLE · ADD_ITEMS · PAY_CASH · APPLY_DISCOUNT · APPLY_SERVICE_CHARGE
COMP_ORDER · UPDATE_DETAILS · CANCEL_ORDER · MOVE_ORDER · ASSIGN_ORDER
CLEAR_TABLE · SPLIT_ORDER · SPLIT_BY_SEAT · MERGE_ORDERS · KDS_TICKET_MARK
```

`KDS_TICKET_MARK` (KDS etapa 3): marca pegajosa por folio de la comanda — `FALLBACK_PRINTED` lo produce la caja
cuando una estación «sólo pantalla» salió en papel de respaldo (3.4; desde la 3.5, cuando ninguna pantalla acusó), y
`BUMP` la pantalla de cocina al tocar LISTO sin red (3.5, cierra el folio entero). Siempre ACK: nunca cuarentena ni
bloquea intents de dinero.

Agregar uno = tocar server + Android + el MCP `pos_sync_status`, en el MISMO cambio, y anotarlo en la ficha de iOS
(iOS va después). Nunca se renombra ni se quita uno que iOS ya use.
Un tipo que el server no conoce se rechaza con
`UNKNOWN_INTENT_TYPE` (no se pierde, cae en cuarentena).

### 2.2 Tres estados de ack, y el del medio es el que la gente olvida

- `ACKED` — aplicado, terminal.
- `REJECTED` — rechazo de NEGOCIO permanente → **cuarentena visible**.
- `RETRY` — condición TRANSITORIA (hoy sólo `VERSION_CONFLICT`): el cliente lo
  deja PENDING y **corta el batch** para preservar el FIFO. NO se persiste.

Si conviertes un error transitorio en `REJECTED`, el intent se pierde para
siempre. Ese fue un P1 real.

### 2.3 "Offline es estado normal, no error"

Un fallo de RED se convierte en intent (`orQueueOffline` / `queueOfflineOrRethrow`).
Un rechazo de NEGOCIO (403/409/4xx) se propaga tal cual al usuario. Confundirlos
es el bug clásico: o tragas errores reales, o le dices "error" a algo que salió
bien.

Corolario que costó un bug real: **jamás pintes un éxito encolado como pantalla
de Error.** Ver `avoqado-tpv` (`AngelPayPaymentViewModel.handleRecordFailure`),
que sigue teniendo ese defecto.

### 2.4 Identidad local: `localOrderId` y `externalId`

Un dispositivo sin red no conoce ids del server. Genera UUIDs locales:

- **`localOrderId`** — la orden. `OPEN_TABLE` lo mapea al id real, y los intents
  posteriores lo resuelven vía el mapa del batch o `PosSyncIntent.localRef`.
- **`externalId`** — las LÍNEAS. `ADD_ITEMS` inyecta `sync:<intentId>:<idx>`, que
  es determinista y por tanto el cliente lo puede predecir. Es lo que permite
  separar un cheque que aún no sincroniza.

El `deviceId` se reusa del outbox. **No inventes otro**: si cambia al reiniciar,
el mismo POS se ve como dos peers y la elección de árbitro deja de ser estable.

### 2.5 Dinero: idempotencia y todo-o-nada

- `PAY_CASH` viaja con `idempotencyKey` (= id del intent). El server deduplica
  por `[venueId, idempotencyKey]`. Sin esto, un reintento cobra dos veces.
- `ADD_ITEMS` usa CAS real sobre `version` (no incremento ciego) + `externalId`.
- `SPLIT_ORDER` resuelve las referencias **todo-o-nada**: si UNA no resuelve,
  rechaza. Un cheque partido a medias cobra de menos a un cliente y de más a
  otro, y el mesero no tiene cómo notarlo.
- **Rendirse rápido ES el diseño en la ruta del dinero** (crear orden, cobrar
  efectivo, fast): timeouts cortos (5 s conectar / 15 s total) y a la cola. El
  default (30 s Android / 60 s iOS) congelaba al cajero con fila cuando el WiFi
  seguía "bien" pero sin internet. NO aplicar al resto: la terminal espera 310 s
  a propósito (alguien tiene que pasar la tarjeta) y el catálogo en red lenta sí
  tarda y no tiene cola que lo salve.
  Android (D12, 12-nov): abrir mesa también, y `RendirseRapido` recuerda que la
  última marcada se quedó SIN respuesta: con el servidor sin contestar, la siguiente
  no toca la red y sale como `ConnectException` (directo a la cola, con su llave). Las peticiones de la venta cuya cajera tocó
  «Reintentar» sí la tocan (D9, 4-dic: van con su llave; si no, con el SERVIDOR ya de vuelta seguía diciendo «Sin conexión» hasta
  el siguiente ping). Abrir mesa y las otras ventas siguen rindiéndose rápido.
- La creación EN LÍNEA también viaja con `externalId` (Android
  `sessionIdempotencyKey()`, iOS `sessionOrderExternalId()`): si el intento
  lento SÍ aterrizó, el reintento — vivo o del outbox — deduplica en vez de
  duplicar la orden. La llave es POR VENTA: se limpia al crear, al encolar y en
  reset, porque reusarla entre dos ventas devolvería la orden de la anterior.

---

## 3. Hub LAN (PREMIUM `OFFLINE_LAN_HUB`)

Código: `core/data/lan/` (Android) · `Services/LAN/` (iOS). **UN transporte por aparato** (`TransporteLan`, KDS 3.5):
UN `ServerSocket`, UN anuncio `_avoqado-pos._tcp` y UN buscador. Rutea cada línea por `op` (`EnrutadorLan`):
`estado|acquire|renew|release|list` al hub de mesas (sólo si está encendido en ESE aparato) y `comanda` al receptor de cocina
(sólo con un Tablero a la vista); lo demás, «Operación desconocida». TXT: `did`, `wired`, `boot`, `venue`, `kds=<estaciones
en pantalla>`, `hub=1|0` — un aparato con `hub=0` no entra a la elección del árbitro —, y `pm=1` si habla `estado`
(§3.1b). Líneas de ≤ 64 KiB con plazo de 3 s para la línea entera (`LineaAcotada`). Las capas del hub de mesas:

1. **Núcleo** (`TableLease`, `LeaseRegistry`, `ArbiterElection`) — lógica PURA,
   sin red y con el reloj por parámetro. Toda la corrección vive aquí.
2. **Protocolo** (`LeaseProtocol`) — JSON por línea sobre TCP crudo.
3. **Transporte + descubrimiento** (`TransporteLan` es dueño del socket y del anuncio;
   `LanDiscovery`, `LeaseClient`; `LeaseServer` sólo contesta líneas).
4. **Coordinador + wiring** (`LanHubCoordinator`, `LanHubService`): consume los
   peers del transporte y registra sus ops en él; no abre nada propio.

### 3.1 Lo que hay que entender antes de tocarlo

- **LEASE, no candado.** Un candado sin caducidad deja la mesa muerta si la
  tablet se apaga. TTL 30s, renovación a 1/3. Desde el Hub D3 el permiso por mesa
  sólo lo usan las apps viejas y el modo compatible; las cajas nuevas declaran
  dónde están (§3.1b).
- **ÉPOCA (fencing token).** Sube SIEMPRE — ni al caducar ni al soltar la mesa se
  reinicia. Si la reinicias, un dispositivo zombi con la época vieja vuelve a
  parecer válido y pisa el trabajo de otro.
- **Elección determinista:** cableado > mayor uptime > `deviceId`. El desempate
  por deviceId NO es cosmético: sin él, dos equipos idénticos pueden elegirse
  distinto y habría DOS árbitros.
- **El árbitro NO es fuente de verdad.** Lo sigue siendo el server. Si el árbitro
  se equivoca, el server rechaza al reconectar y cae en cuarentena. Por eso NO
  hace falta consenso tipo Raft.
- 🔴 **DEGRADAR, NUNCA BLOQUEAR.** Sin hub, con el árbitro caído, con permiso de
  red denegado o con error de protocolo → `NoHub` y el POS sigue como isla. El
  hub PREVIENE conflictos, no autoriza ventas: **jamás puede impedir un cobro.**

### 3.1b La caja dice dónde está (presencia declarada, Hub D3, nov-2026)

Antes cada caja pedía, renovaba y soltaba un permiso por mesa, y ninguna salida lo soltaba (la flecha, «Descartar y salir»,
el cobro en otra caja): la mesa quedaba «ocupada» para siempre. Ahora cada caja le **declara** al árbitro dónde está y el
árbitro le cree al aviso más nuevo. Una mesa está ocupada si OTRA caja viva (menos de 30 s desde su último aviso aceptado)
la declara; salir es simplemente dejar de declararla.

- **Qué declara:** la mesa donde está (también si entró a una ya ocupada) y sus **aperturas**: cada intento de abrir una mesa
  LIBRE es un ticket con id que sólo su dueño (la pantalla de mesas) termina, en toda salida; en el éxito, primero se activa la
  sesión y después se termina el ticket, sin hueco. Lo manda UN reconciliador serial por caja (nunca dos mensajes en vuelo,
  siempre lo más nuevo) al cambiar algo, cada 10 s y al cambiar de árbitro, con plazo total de 3 s por mensaje.
- **El orden `(gen, seq)`:** `gen` es el número de vida del proceso, guardado en disco ANTES del primer mensaje (si no se puede
  guardar, esa caja trabaja en isla); `seq` sube con cada mensaje. El árbitro sólo acepta un `(gen, seq)` mayor que el último de
  esa caja; lo demás es `stale` y no cambia nada. La caja aplica una respuesta sólo si el árbitro y su época local siguen siendo
  los de cuando la mandó.
- **El calentamiento:** un árbitro nuevo (relevo o reinicio) no sabe nada. Durante 12 s, o hasta oír a cada caja que anuncia
  `pm=1`, contesta «esperar» y la pantalla dice «Revisando con las otras cajas…». Abrir una mesa espera como mucho **15 s
  contados desde el toque**, aunque el árbitro cambie dos veces.
- **Apps viejas:** contra un árbitro sin `pm=1` (ANDROID viejo o iOS), el mismo reconciliador entra en **modo compatible** y
  traduce lo que declara a `acquire`/`renew`/`release`, uno a la vez. Un árbitro nuevo atiende las ops viejas de las apps viejas,
  les niega la mesa que declara una caja nueva viva y borra los permisos viejos de una caja en cuanto ésta declara. El protocolo
  sigue en la versión 1 y las ops viejas salen por el cable byte por byte igual.
- **Pregunta directa (Hub D6 bandas, 16-nov, hz:033d44ca:D6):** cada caja elige árbitro con SUS peers, y un WiFi que aísla una banda
  (5 GHz) rompe la elección: en el ensayo la N86 (2.4 GHz) le declaraba a la SAMSUNG y la D3 (5 GHz, no ve a la SAMSUNG) se
  preguntaba a sí misma, y abrió la mesa del mesero. Por eso cada apertura también manda `en_mesa` (protocolo v1) a cada peer `pm=1`,
  `hub=1` y de la sucursal en su anuncio, en paralelo, ≤ 1.5 s; cada caja contesta SÓLO de sí misma (su mesa actual o una apertura
  ya concedida o en isla). Una «ocupada» (directa o del árbitro) gana en cuanto llega; «concedida» o «isla» esperan a que la pregunta
  termine. Sin respuesta, error o app vieja ⇒ «no sé» de esa caja. La contesta el coordinador (`LanHubCoordinator.responder` envuelve
  al `LeaseServer`); `TransporteLan` y `EnrutadorLan` no cambian. Dos cajas que no se alcanzan siguen en isla entre sí.
- 🔴 **Ante cualquier duda, isla:** sin árbitro, sin respuesta, `stale`, `error` o el plazo vencido ⇒ se abre como siempre. Los
  límites declarados (dos cuentas que el SERVIDOR junta al volver la red, árbitro apagado que NSD sigue listando ~108 s, plan
  guardado al abrir la app, bandas del WiFi) están en el §4 del spec:
  `../docs/superpowers/specs/2026-11-12-mesa-del-hub-declarativa-design.md` (en el workspace). Pruebas: `p01`–`p35` en las de
  `core/data/lan/` y `tables/presentation/`, y el recorrido de tres aparatos `RecorridoDeDosCajasTest`.

### 3.2 Asimetría de cable Kotlin ↔ Swift (real, silenciosa)

- Kotlin serializa con `encodeDefaults = true` → manda `"lease":null` EXPLÍCITO.
- Swift (`JSONEncoder`) **omite** los opcionales nil.

Ambos lados tienen un test con el JSON literal que produce el otro. Si cambias
`decodeIfPresent` por `decode`, o quitas un default, truena en el test — no en un
salón con un iPad y una tablet.

### 3.3 Trampas de plataforma

- **Android — MulticastLock:** sin él, muchos equipos tiran el multicast al
  apagarse la pantalla. "Funciona en el escritorio y falla en el salón".
- **Android — resolves EN SERIE:** `resolveService` revienta con
  `FAILURE_ALREADY_ACTIVE` si hay otro en curso.
- **iOS — `NSBonjourServices`:** `_avoqado-pos._tcp` DEBE estar en el Info.plist.
  iOS no permite descubrir un servicio no declarado y **falla en silencio**.
- **iOS — permiso de red local:** en dispositivo real sale un diálogo que alguien
  tiene que aceptar. En simulador no aparece.
- **Filtro por venue en el TXT:** plazas y food courts comparten WiFi. Un peer de
  otro negocio se ignora; arbitrar mesas ajenas sería catastrófico y silencioso.
- El propio anuncio se filtra por `deviceId`, **no por nombre** (el SO renombra a
  "(2)" si hay colisión).

### 3.4 Comandas a la pantalla de cocina por el WiFi del local (KDS etapa 3, fase 3.5)

No depende del hub Premium: viaja por el MISMO transporte. Espejo en iOS con los mismos umbrales y textos.

- **La caja** (`ComandaDispatcher` + `printing/data/EntregaPorWifi`): si quien llama reparte por pantalla (mostrador y
  rondas; Uber, vales y reimpresiones no) empuja cada plan con pantalla a TODAS las pantallas que anuncian esa estación,
  en paralelo (conectar ≤ 1 s, total ≤ 1.5 s). 🔴 El `kds=` de una pantalla CAMBIA (sólo lo anuncia con el Tablero a
  la vista) y Android NSD **no avisa** un cambio de TXT de un servicio ya conocido (QA 29-sep: la caja se quedaba con
  `kds=[]` y todo salía en papel hasta reiniciarla). Por eso `LanDiscovery.refrescar()` re-resuelve los conocidos en cada
  revisión (60 s) y cuando una entrega no encuentra pantalla (espera ≤ 1 s dentro del presupuesto). Abajo de Android 14
  un resolve colgado no se puede cancelar y un aparato ido trabaría el resolver del sistema: ahí sólo se re-resuelve a
  quien ya se resolvió y ACEPTA un TCP en 300 ms (sondeo en su hilo, nunca en quien llama; QA 3.6 con la N86 en Android 9:
  sin esto la caja se quedaba con `kds=[]` hasta reiniciarse). El anuncio propio no
  cuenta como conocido. Acuse estricto `{"v":1,"status":"ok","sourceKey":<el mismo>}`; cualquier
  otra cosa = sin acuse. El acuse decide el papel de las «sólo pantalla»: sin acuse ⇒ papel de respaldo + marca
  `FALLBACK_PRINTED`, con o sin internet. «Impresora + pantalla» imprime siempre.
- 🔴 **El papel de UN tiempo no marca la ronda (Codex 3.6 #1):** la marca esconde el folio ENTERO y los tiempos lo
  comparten. Si el folio va en más de un tiempo (se cuenta con las entregas guardadas de antemano), su papel sale SIN marca;
  sin guardado previo y con más de un tiempo, ninguno marca; el replay no marca filas `round:`. Costo aceptado: ese tiempo
  se ve en papel Y en la pantalla (duplicado, nunca pérdida). Mostrador (`sale:`) y ronda de un tiempo marcan como siempre.
  Todo eso es de un solo «Listo». **Por producto** (`preparationVersion` 1; hz:nube0000:na45839e) la marca no esconde nada, sólo le da su
  hora al historial de cocina («En papel»): ahí toda hoja de RESPALDO avisa al salir. La que sale después (la libreta, «Volver a imprimir», el
  replay) avisa una vez, en `ComandaDispatcher.cerrarPapelQueSalio`, con el folio y la estación de su fila; la de un tiempo LIBERADO, en
  `PreparationDeliveryService.avisarPapel`, con los de sus renglones. Se encola sólo en `SyncOutbox.encolarMarcas`.
- **Se guarda ANTES de tocar la red:** cada entrega «sólo pantalla» va a `entregas_kds_pendientes` (una fila por plan:
  `<folio>|<orderItemIds>`). 🔴 **Papel y pantalla son DOS obligaciones de la misma fila** (hz:74e85c6b:D2): decidido el papel (salió, o
  la estación no tiene impresora), la fila se queda sin él (`planes` vacíos) para la pantalla que no la ha recibido; y si la pantalla acusa
  antes, se queda sin mensaje (`mensajeJson` vacío) como prueba de que su hoja de respaldo ya no hace falta: se pregunta justo antes de mandar
  CADA hoja de respaldo, en cada intento (`ReintentoDeComanda.insistir`, `yaEnSuPantalla`). 🔴 Esa prueba (`respaldoQueSobra`) dura lo que la hoja:
  8 h, o lo que la deba la libreta; nadie la borra antes («Ya la canté», la venta en vivo y descartar la ronda tampoco), porque otro puede
  estar por imprimirla. Si
  quitaron la estación, también se pregunta; ante la duda, la hoja sale. Una hoja son todas sus copias: si ya empezó, terminan. La hoja que se
  rescata de una estación con impresora Y pantalla sale en SU impresora, sin «RESPALDO». La copia de una ronda que ya se dio por resuelta no se
  escribe (se revisa antes y después). Se borra cuando no debe
  ninguna, a las 8 h, si es ilegible, o si es de un solo «Listo» y su hoja salió (su marca esconde el folio en la cocina). El papel se
  anota en cuanto sale, no al terminar de insistir con las demás impresoras (hz:ffa5d034:D7: un reinicio en ese minuto repetía la hoja).
  Si el despacho truena o se cancela —también a media entrega—, sus filas se SUELTAN (`soltadaEnMillis`, bajo `NonCancellable`).
- **Un solo reloj** (`ReplayDeEntregasKds.iniciar`: un tic al abrir y otro cada 10 s), en este orden: las pantallas
  (`PantallasAlDia`), los avisos de lo que ya les llegó y, cada 6 tics (~1 min), EMPIEZA el papel que sigue debiéndose. El papel va aparte y de a
  una pasada: una impresora apagada tarda minutos y las pantallas no la esperan. Si a una estación le falta su
  pantalla, el tic la busca hasta 3 s y le manda en ESE mismo tic (buscarla en uno y mandarle en el siguiente: 22 s medidos). Toma filas de un
  proceso muerto o ya soltadas. Una de este proceso sin soltar es de un despacho vivo: el papel no la toca, y a su pantalla se le ofrece a los
  15 s, porque el despacho puede seguir insistiendo con la impresora ~1 min. Revalida la sucursal por fila.
- 🔴 **La pantalla que se prende tarde se pone al día sola** (`PantallasAlDia`, hz:74e85c6b:D2), de lo más viejo a lo más nuevo, hasta 8 h:
  - Lo que viaja es lo que HOY sabe la caja (`KitchenPreparationRepository.paraPantalla`): cada producto con su estado y su revisión
    CONFIRMADOS (el servidor sólo acepta un avance sobre el anterior: confirmado uno, lo están los que le preceden), primero los avances de otros aparatos que el servidor no ha confirmado (también los que ya rechazó: la vez anterior pudo
    llegarle el avance y cortarse antes de la comanda), y sin lo quitado de la cuenta. La de una cuenta
    cancelada o una ronda rechazada no se manda (`SyncOutbox.sigueEnPie`; lo cancelado o separado en línea lo apunta `anotarHechoEnLinea`),
    pero se queda en disco: una cancelación hecha sin red todavía puede acabar rechazada. Si esa cuenta además se separó, sí se manda:
    parte de la ronda vive en la otra.
  - `haceMillis` es la EDAD de la comanda, no una hora: los relojes de los aparatos no coinciden. Sólo una tardía lo lleva. Una comanda que
    no cabe en 64 KiB va en partes; cada parte espera el acuse de la anterior. La de un solo «Listo» no se parte: si no cabe, ni se ofrece ni se
    promete (`leLlegaSola`), y sin impresora la caja dice que a la estación le falta.
  - Las estaciones van en paralelo, ≤ 8 s por pasada. Un silencio termina el turno de esa estación y la siguiente pasada empieza en la que
    sigue: una comanda que nunca pasa no estorba a las demás. Basta el acuse de UNA pantalla de la estación.
  - La pantalla concilia con lo suyo y guarda el estado ANTES que la tarjeta y que el acuse (`recibirDeLaCaja`). Guarda lo CONFIRMADO, nunca
    la suma con lo pendiente: un avance rechazado después tiene que poder deshacerse.
  - La cocina la ve en su lugar por la hora en que se mandó, con «Llegó tarde · revisa si ya se preparó» mientras falte prepararla (pudo
    haberse hecho con el papel), y suena una vez por montón (10 s). No se enseña ni suena hasta leer qué le falta AQUÍ (`porLeer`): su cancelación
    pudo llegar antes que ella. Y la que ya se ve se queda como está mientras se vuelve a leer: lo que dicen el servidor o la caja puede ir
    atrás de lo guardado aquí (ni la quita una copia de ellos que la da por terminada: aquí la pudieron reabrir). Si no se puede leer, se enseña lo de ellos con el aviso. Ésas, y sólo ésas, se pueden terminar enteras sin internet: son los
    mismos avances de siempre, producto por producto, sin tocar lo retenido. Al volver internet conserva su hora y su letrero (`comoLlegoTarde`).
  - Sin impresora, la caja dice «Su pantalla no contesta. En cuanto la prendan, la comanda le llega sola.» y el aviso se quita solo al llegar.
    Al liberar un tiempo, igual (`PreparationDeliveryService`): se le sigue mandando hasta que su pantalla lo ENSEÑE (la tarjeta ya pintada con lo
    guardado aquí Y ESE avance puesto en el producto, `aplicado`: volver a aplicarlo no cambia nada y lo que se pinta llega hasta él); el acuse
    solo no basta, porque un aparato guarda el avance de un producto que todavía no tiene, el que contradice al que quedó y el que perdió a su
    anterior. Si el producto va también a una impresora, sólo
    cuenta la estación que no tuvo en qué (`esperaPantalla`). De vuelta el internet, el
    aviso se quita cuando el SERVIDOR ya la tiene y esa estación es pantalla (la regla de D16).
  - Un avance por WiFi de una revisión que el SERVIDOR ya pasó en ese aparato (lo leyó antes de que le llegara) se da por recibido, sin «no
    coincide» (hz:fb02e3e1:D8). Si además lo confirmado ahí es justo lo que ese avance deja, contesta que ya lo enseña y no sale hoja. Si la cocina
    ya lo movió otra vez, o era «Liberar» sólo una parte (dos cajas pudieron liberar la suya), no se sabe si es ése: la hoja de respaldo sale
    (duplicado, nunca pérdida).
  - 🔴 Un avance RECHAZADO se le dice a todo aparato que lo pudo guardar. Al que se le mandó y no contestó (`ENVIADO`, anotado ANTES de
    mandárselo: pudo guardarlo y perderse la respuesta) se le espera; si se confirmó, no: lo que guardó está bien. Por eso «Marcar resuelta» no
    borra el intent de un avance: lo ESCONDE (`STATUS_DISMISSED`: no se ve ni cuenta, y para la cocina sigue rechazado) hasta que se limpia con
    los confirmados. Que el intent falte NO prueba un rechazo (uno confirmado también se limpia): sin haberlo visto, no se le dice a nadie. A los
    7 días de hecho el avance se acaba la espera, sea de quien sea: ya nadie guarda su recibo, y un aparato que ya no existe no la tiene abierta.
- **La pantalla** (`kds/data/ReceptorDeComandas` + `KdsTicketsLocalesStore`): el receptor vive SÓLO con el Tablero a la
  vista (se apaga en `ON_STOP`, al cambiar de estación y si la observación de lo guardado se cae). Guarda en
  `kds_tickets_locales` ANTES de acusar, y acusa sólo si el mismo receptor sigue enganchado con esa estación (la
  GENERACIÓN del transporte sube al soltar el receptor, al cambiar de estación y al reiniciar el transporte). El mismo
  folio UNE renglones por id; un curso con renglones NUEVOS sobre una fila ya LISTA no se guarda ni se acusa ⇒ papel.
- **La mesa y los tiempos (3.6):** una ronda manda a la pantalla `orderType` = «Mesa 8» (no el «Mesa 8 · Aperitivos» del
  papel, que sigue igual) y el tiempo en cada renglón (`course`); el servidor devuelve lo mismo (`tableNumber` y
  `items[].course`, leídos de la cuenta al consultar: si la mueven de mesa, la cocina ve la nueva). La tarjeta agrupa
  por tiempo: «Inmediato» (sin tiempo) primero y los demás en orden de aparición; sin ningún tiempo se ve como siempre.
- **Mezcla por folio** (`juntarPorFolio`): la copia del servidor gana; una local sin copia se ve como `lan:<folio>`; un
  folio LISTO local esconde la copia del servidor hasta 12 h (o hasta que el servidor deje de mandarlo).
- **Foto del servidor al reabrir sin red (Codex 3.6 #2):** cada lectura buena guarda la lista en el aparato (`KdsPrefs`, por
  sucursal + estación, con su hora). Si la lectura falla y este ViewModel aún no tiene nada de la estación (tablet
  reiniciada), el tablero arranca con esa foto si tiene < 12 h: lo que la copia local ya retiró no desaparece de la cocina.
  Lo terminado en línea sale de la foto; el retiro de la copia local no cambió.
- **LISTO sin red:** `KDS_TICKET_MARK BUMP` por la cola PRIMERO y DESPUÉS `listaEnMillis`, en UNA transacción del DAO
  (`marcarListaOCrear`: marca la fila pendiente o, si no hay ninguna, inserta la sombra LISTA; nunca reemplaza una fila).
  La sombra va con la estación del TABLERO donde se tocó; el BUMP, con la de la comanda.
- **Banda de la caja:** «Las comandas de Barra salen en papel si la pantalla no contesta», sólo si hay en qué imprimirlas; tras 3 entregas seguidas sin
  acuse a la misma estación, fija «La pantalla de Barra no se alcanza por el WiFi» (la limpia el primer acuse). Nada de
  eso en la tablet que ES la pantalla. Pantalla sin internet con receptor vivo: «Sin internet: recibiendo por el WiFi del
  local».

🔴 **Invariante: la fila local de un folio ⊆ la copia del servidor de ese folio.** El folio (`round:<roundKey>:<estación>`
o `sale:<externalId>:<estación>`) lo arma el servidor DE UNA VEZ con todos sus renglones, y la caja empuja exactamente los
renglones que ruteó de esa misma ronda o venta. Por eso marcar LISTO el folio entero es correcto (esconde lo mismo que la
cocina tocó), y NO hay que comparar renglones entre la copia local y la del servidor (son dos espacios de ids). Sólo una
config de ruteo distinta en caja y servidor la rompe, y ese renglón aparece en la estación a la que el servidor lo mandó.

🔴 **Regla de los cursos:** las entregas de TODOS los cursos de una ronda quedan en disco ANTES de que el primero toque la
red (`despacharEnFondo` refresca la config una vez, rutea todos y los guarda; cada curso se despacha sin volver a
refrescar). Si el proceso muere entre dos cursos, el replay empuja o imprime el que faltaba. Sin esto el curso 2 no existía
en ningún lado, y un LISTO sin red sobre el curso 1 cerraba el folio entero en el servidor: pérdida, no duplicado.

🔴 **Los tiempos en papel (hz:d97109a2:D6):** primero UN intento de todos los tiempos, en orden, y después se insiste con lo que
tronó, también en orden (`TurnoDeTiempo`). Así una impresora apagada no retrasa ~50 s el siguiente tiempo de las que sí sirven. La
impresora que tronó con un tiempo no recibe los siguientes hasta que aquél salga o se rinda (`Result.detenidos`): si revive en
medio, nunca salen al revés. Se reconoce por su dirección o su registro, no por la estación. Nunca hay dos tiempos imprimiendo a la vez.

---

## 4. Impresión offline (varios bugs reales)

`PrintConfigRepository` **debe ser cache-first y NUNCA borrar una config buena en
un refresh fallido.**

Antes lo hacía: al fallar, la pisaba con `PrintConfig()` vacío → cero estaciones
→ cero ruteo → **la comanda no se imprimía sin internet**, aunque las impresoras
estuvieran en la misma LAN. Y peor: un bache de WiFi a media comida dejaba al
local sin imprimir hasta reiniciar la app.

El razonamiento original ("fail-safe over stale") es equivocado en este dominio:
el "fail-safe" era **no imprimir nada**, o sea que la cocina nunca se entera del
pedido. Una IP de impresora ligeramente vieja es muchísimo menos dañina.

> **Consecuencia operativa:** un POS recién instalado que NUNCA se conectó con
> internet no tiene config de impresoras y no imprimirá offline. Hay que abrir la
> app con internet una vez. Está en `docs/INSTALACION-HUB-LAN.md`.

---

### 4.1 Tres trampas más, encontradas tocando el hardware (2026-07-28)

**a) Sin estaciones configuradas NO se imprimía NADA.** `printRoundComandas`
exigía al menos una estación activa antes de intentar. Un local sin estaciones,
o un POS recién instalado que nunca pudo bajarlas, se quedaba sin comandas
**aunque tuviera su impresora de cocina conectada y con rol**. Contradecía al
propio motor, que es fail-open ("SIN ESTACIÓN") y cae a la impresora KITCHEN
local. El guard impedía llegar ahí. Nunca vuelvas a poner un guard de
configuración delante de la impresión: en este dominio el fail-safe no puede ser
no imprimir.

**b) Los resolves de mDNS deben ir EN SERIE.** `NsdManager.resolveService` mata
todo lo que no sea el primero con `FAILURE_ALREADY_ACTIVE` (3), y el fallo es
SILENCIOSO: la impresora simplemente no aparece. Medido: de 4 anuncios, 3
fallaban y sólo 1 llegaba a la lista. Un local con cocina + barra + caja vería
UNA. Es el MISMO tropiezo que el hub LAN — el fix nunca se había portado al
descubrimiento de impresoras. Deduplica por DIRECCIÓN: la misma impresora se
anuncia en `_printer`, `_pdl-datastream` e `_ipp`.

**c) La impresora fantasma entra por DOS puertas.** Sunmi preinstala el servicio
AIDL en toda su gama Y anuncia la interna por Bluetooth como "InnerPrinter". En
una T3 Pro (sin cabezal) ambas mienten. Cerrar sólo la puerta AIDL no basta —
por BT ya estaba configurada como impresora de recibos diciendo "Conectada".
Detalle: `updatePrinterState()` devuelve **505** ("no printer detected") con
modal/serial vacíos; `printerPaper` devuelve 1 igual, o sea que MIENTE.

**Alta manual de impresora por IP: YA EXISTE en las dos** (ios `62dc231`,
android `c97ae22`). Está al final del buscador de impresoras, bajo "¿No aparece
tu impresora?". Es la salida cuando no se anuncia por mDNS —VLAN, aislamiento
de cliente en el WiFi, IP fija sin anuncio—, que antes dejaba al local sin
comandas con la impresora encendida y en la misma red.

🔴 **Prueba la conexión ANTES de guardar, y si falla no guarda nada.** Guardar
sin probar deja una entrada que dice "Conectada" y nunca imprime — el mismo
daño que la impresora fantasma de las Sunmi. No lo quites.

**El permiso de "dispositivos cercanos"** (Android 13+) es obligatorio para
descubrir impresoras: si alguien lo rechaza en la instalación, la lista sale
vacía y —sin alta manual— el local se queda sin imprimir.


### 4.2 La impresora que se encuentra sola (Testarudo, 2-oct-2026)

La ticketera de cocina tiene DHCP: el módem le cambió la IP y le dio la vieja (.64) a la tablet. Nadie del local
tiene que fijar IPs ni tocar el módem; la app lo resuelve sola, sin internet (todo pasa en el WiFi del local):

- **Al fallar una comanda** (o si la IP guardada es la de la propia tablet) se busca la impresora: por su
  **identidad** si ya se conoce, luego por su **nombre de Bonjour**, y al final barriendo la red. Sólo se adopta
  una dirección sin identidad si hay **una sola** ticketera libre; con dos, se pregunta.
- **Identidad** (`Printer.stableKey`): `mac:…` de las genéricas con chip W5500 (su página `/w5500.js`, sólo
  lectura) o `mdns:<nombre>` de las de marca. Es lo único que distingue dos ticketeras que se **intercambian**
  la IP. Se aprende sola y se avisa al servidor.
- 🔴 **Nunca se le manda un byte al 9100 de un aparato con 631 o 515 abiertos** (impresoras de oficina: imprimen
  basura). Una Epson TM también los tiene: por eso a las de marca se les busca por su nombre.
- **El vigilante** (`VigilanteDeImpresoras`) revisa al abrir la app, cuando vuelve la red y cada 10 min que cada
  impresora siga siendo la misma en su dirección; si otra ocupó su lugar, busca la suya por identidad. Si la suya
  no aparece en ningún lado, la de su dirección es su reemplazo (adopta su identidad en vez de dejar de imprimir).
- **El aviso al servidor** (`POST /mobile/venues/:id/printers/:printerId/observed`) se guarda en el aparato ANTES
  de tocar la red; el servidor sólo acepta si su dirección sigue siendo la que la tablet vio (CAS) y audita
  `PRINTER_ADDRESS_AUTO_UPDATED`. La mudanza se ancla a la dirección CONFIGURADA, no a la intermedia.
- La pantalla de Impresoras enseña también las **impresoras del panel** (las de las estaciones), con su dirección
  real: antes el local creía que «Cocina no está conectada» mientras imprimía.
- El **gateway** de impresión (`PrintGateway.address`) NO se usa para imprimir: cada aparato imprime directo.

## 5. Qué es online-only A PROPÓSITO

No "se nos olvidó": quitar descuento/cargo ya aplicado, cortesía de UN item ya
enviado, canje de lealtad, pago con TARJETA (Blumon necesita red), turnos,
entrar con correo y cerrar sesión.

**Cambiar de persona con PIN SÍ funciona sin red** (hz:45c542ef:D4) para quien ya entró con su PIN en ese aparato. Cada persona conserva
su propia sesión y lo suyo sube con ELLA, no con la de quien está en la pantalla. Las guardadas viven en `SecureStorage.sesionesGuardadas`;
la de quien entró sin red se abre al volver, en `TokenRefreshAuthenticator.abrirLaDe`.
- 🔴 Quién está en la pantalla y de quién son las llaves son dos cosas distintas. Una cola nueva guarda a su autor y pide la sesión de ESE
  autor; nunca la actual a secas.
- Una lista de permisos nueva de la sesión se guarda y se regresa junto con las demás banderas (`conQuienEntra`, `escribirOTodoIgual`), o al
  cambiar de persona queda la de la anterior.
- «Cerrar sesión» olvida a propósito a quienes el aparato conocía.

**El reloj checador SÍ funciona sin red** (hz:45c542ef:D4) para quien ya se identificó una vez en ese aparato. No va por el
outbox de intents: tiene su cola, `timeclock/data/ColaDeChecadas` (Room, `checadas_pendientes`), que guarda ANTES de tocar la red y
sube a `POST /mobile/venues/:venueId/time-clock/registrar-juntas` con su llave, su hora y la firma de quien checó (nunca su PIN). Una checada
no depende de la venta ni de la sesión: por eso no frena ni espera a las demás colas. Lo que el SERVIDOR rechaza va a
«Operaciones por revisar».
🔴 Los cuatro toques van por ahí, también «Iniciar descanso» (hz:47a60776:D7). La caja no arma descansos: manda cada inicio y cada regreso
con su hora y `sinEsperar`, y el SERVIDOR los rehace en el orden en que pasaron. No juntes, emparejes ni hagas esperar uno por otro aquí.
🔴 Un solo camino de subida: al tocar, al poner el PIN y sola, la caja manda JUNTAS y en orden las pendientes de una persona (`subirLoDe`). Cómo quedó
ella no lo deduce la caja: lo copia de `ahora` (en cada respuesta) y de `identify`; de dos respuestas vale la de `leidoEn` mayor. En la misma escritura
guarda `hasta`, el orden del último toque de aquí que él ya cuenta: la hoja es ese turno más los toques posteriores, en el orden en que se tocaron. Nunca
por hora ni con listas de llaves (se intentaron las dos). La excepción es `salidas`, en esa misma escritura: las que él no ha aceptado, que cuentan siempre. Lo
cuida `ChecadorAlAzarTest`.
🔴 El reloj de la caja no se compara con el del SERVIDOR (Codex r7 y r8; tampoco sirvió el monotónico: WINDOWS, un reinicio o una respuesta lenta lo rompen).
Lo dice él: `details.hora` es a qué hora se tocó lo que rechaza, y `vigenteHasta` cuándo dará el turno abierto por olvidado (`null`: nunca).
De ese corte se guarda lo que FALTA, contado con dos horas suyas (`vigenteHasta − leidoEn`). Y una respuesta al PIN que todavía no cuenta todo lo de
aquí se anota igual: otra leída antes puede llegar después (Codex r9). El SERVIDOR contesta todo eso junto o no contesta (r10): no le inventes a la caja
qué hacer con una respuesta a medias; si le falta algo, es que no contestó y se repite con la misma llave.

---

## 6. Cómo probar esto de verdad

La lógica pura tiene tests; lo demás necesita hardware. Recetas que funcionan:

**Simular "sin internet" con la LAN viva** (lo que pasa en un apagón real):

```bash
./gradlew assembleDebug -Pavoqado.devBaseUrl=http://<ip-del-mac>:3009/api/v1
# nada escuchando en 3009 → la API falla, el WiFi/LAN sigue vivo
```

**Intermitencia** (la prueba de fuego de la idempotencia): `flaky-proxy.mjs` con
modo `DROP_RESPONSE` — reenvía el request (el efecto SÍ ocurre) pero mata la
respuesta, así que el cliente reintenta. Es el escenario del doble-cobro.

**Peer LAN falso** para probar el hub sin un segundo dispositivo:

```bash
dns-sd -R "Avoqado-POS-fake" "_avoqado-pos._tcp" local 9911 \
    did=fake-device wired=1 boot=1000 venue=<venueId>
```

**Impresora ESC/POS falsa:** escuchar en `:9100` y decodificar lo que llega.
Verifica todo el camino menos el papel.

**adb inalámbrico:** si el daemon se reinicia se pierde el dispositivo. Se
recupera con `adb mdns services` (da el puerto real, **cambia cada vez**) y
`adb connect <ip>:<puerto>`. El 5555 NO sirve en Android 11+.

⚠️ Al probar leases a mano: el TTL es 30s. Entre tomar la mesa desde un peer y
tocar en la tablet tienen que pasar MENOS de 30s, o el lease caduca y parece un
bug que no lo es.

---

## 7. Estado y límites honestos (2026-09-29)

**Funciona y está verificado en hardware:** abrir mesa, rondas, efectivo,
descuentos, cargos, cortesías, mover/asignar/anular, liberar, separar y fusionar
cheques, dividir por puesto — todo sin red. Hub LAN previniendo el doble-abre.
Comanda imprimiendo offline **verificada contra un receptor ESC/POS real**, sin
red y sin config de estaciones (2026-07-28). Cuarentena visible para rechazos.

**Mesas del Hub por presencia declarada (D3, §3.1b): construido con pruebas unitarias y el recorrido de tres aparatos
(nov-2026); falta el recorrido en aparato** (D3 + SAMSUNG, mezcla con el APK de `develop`, matar la app dentro de una mesa,
relevo de árbitro).

**KDS por el WiFi del local (3.5, §3.4): construido y con pruebas unitarias (2026-09-29); falta el QA en aparato apagando
la red** (Home con comanda empujada, SIM + WiFi sin internet, pantalla en segundo plano, cambio de estación a
media entrega, WiFi que aísla aparatos). Ponerse al día al prenderse tarde (hz:74e85c6b:D2, dic-2026) tiene su propio recorrido en
aparato. Límites declarados: con un WiFi que aísla aparatos todo lo «sólo pantalla» sale
en papel (sin perder nada, y la caja lo dice); los planes «Sin estación» no se empujan (el servidor los pone en todas las
pantallas); cambiar de sucursal sin red (`switchVenue` NO se aborta sin red) usa la config de impresión GUARDADA de la nueva, o ninguna (ticket legado) si el aparato nunca la vio — nunca la de la anterior (Codex 3.6 #3); una ronda en fondo sale entera con la config con que se ruteó (#4); lo
marcado LISTO sin red no aparece en «Recientes» y «Deshacer» sigue sólo en línea.

**NO está hecho:**
- **Fencing del lado del server** (rechazar intents con época vieja): necesita
  persistir `lastLeaseEpoch` por mesa. Sin eso el sistema ya es seguro
  (ADD_ITEMS fusiona, PAY_CASH es idempotente, la propiedad de mesa rechaza
  cruces), pero es la capa que falta.
- Indicador visual de árbitro en el plano. (El de **isla** ya está: D6, 12-nov-2026, `tables/presentation/AvisoDeIsla.kt`: con
  el Hub, si falta una caja que el aparato recuerda, una línea gris en el plano; nunca bloquea. Desde el 16-nov dice «no ve a las otras
  cajas» si no coordina con ninguna y «no ve a todas las cajas» si coordina con alguna; coordina = la ve con `hub=1` o le declara a
  este aparato como árbitro.)
- El fix de impresión offline de **iOS** se hizo por paridad y lectura de código:
  **no se ha probado con un iPad y una impresora físicos.**
- ~~Alta manual de impresora por IP~~ — HECHO 2026-08-04 en ambas.

**No vender:** "servicio completo offline multi-terminal" hasta que el QA en aparato
de la 3.5 pase.
